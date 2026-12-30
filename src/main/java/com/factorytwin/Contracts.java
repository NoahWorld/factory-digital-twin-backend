package com.factorytwin;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.networknt.schema.*;
import java.io.*;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class Contracts {
  private static final Logger log = LoggerFactory.getLogger(Contracts.class);
  final JsonNode root, builtins, builtinImages, minimumSizes, limits, iotBindingLimits, processControlLimits;
  final JsonNode machineLimits = resource("machine-limits.json");
  final JsonNode primitiveLimits = resource("primitive-limits.json");
  final JsonNode widgetLimits = resource("widget-limits.json");
  final Map<String, JsonSchema> validators = new HashMap<>();

  public Contracts() {
    root = resource("configuration.schema.json");
    builtins = resource("builtin-models.json");
    builtinImages = resource("builtin-images.json");
    minimumSizes = resource("canvas-minimum-sizes.json");
    limits = resource("scene-limits.json");
    iotBindingLimits = resource("iot-binding-limits.json");
    processControlLimits = resource("process-control-limits.json");
  }

  private JsonNode resource(String name) {
    try (InputStream in = getClass().getResourceAsStream("/contracts/" + name)) {
      if (in == null) throw new IOException("Missing " + name);
      return Json.M.readTree(in);
    } catch (IOException e) {
      throw new IllegalStateException("Cannot load configuration contract", e);
    }
  }

  public synchronized void validate(String type, JsonNode body) {
    var schema =
        validators.computeIfAbsent(
            type,
            k -> {
              ObjectNode definition = root.deepCopy();
              definition.put("$ref", "#/definitions/" + k);
              return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V7)
                  .getSchema(definition);
            });
    var errors = schema.validate(body);
    if (!errors.isEmpty()) {
      String message =
          errors.stream()
              // Do not return hundreds of allowed icon IDs in a single field error.
              .map(error -> "enum".equals(error.getType()) && error.getInstanceLocation().toString().endsWith(".icon")
                  ? error.getInstanceLocation() + ": Unknown local icon ID."
                  : error.getMessage())
              .distinct()
              .sorted()
              .limit(5)
              .reduce((a, b) -> a + "; " + b)
              .orElseThrow();
      log.warn("schema_validation_failed contract={} details={}", type, message);
      throw new ApiException(400, "schema_validation_failed", message);
    }
  }

  public void normalizeCanvasPatch(ObjectNode patch) {
    JsonNode nodes = patch.path("upsertNodes");
    if (!nodes.isArray()) return; // Structural errors are reported by validate immediately after this.
    for (JsonNode node : nodes) {
      if (!node.path("type").asText().equals("model-3d")
          || !(node.path("props") instanceof ObjectNode props)) continue;
      root.path("definitions").path("Model3DProps").path("properties").fields()
          .forEachRemaining(field -> {
            if (!props.has(field.getKey()) && field.getValue().has("default"))
              props.set(field.getKey(), field.getValue().get("default").deepCopy());
          });
    }
  }

  public ObjectNode normalizeSceneSettings(ObjectNode settings) {
    root.path("definitions").path("StandaloneSceneSettings").path("properties").fields()
        .forEachRemaining(field -> {
          if (!settings.has(field.getKey()) && field.getValue().has("default"))
            settings.set(field.getKey(), field.getValue().get("default").deepCopy());
        });
    return settings;
  }

  public void normalizeScenePatch(ObjectNode patch) {
    if (patch.path("settings") instanceof ObjectNode settings) normalizeSceneSettings(settings);
    if (!patch.has("upsertInstances")) patch.putArray("upsertInstances");
    if (!patch.has("deleteInstanceIds")) patch.putArray("deleteInstanceIds");
    // Non-object settings remain untouched so schema validation reports the actual error.
  }

  /** The generated schema owns every field/range; these are cross-entry geometry constraints. */
  public void fluids(JsonNode fluids) {
    validate("StandaloneScenePatch", Json.obj("expectedRevision", 0, "upsertInstances", java.util.List.of(),
        "deleteInstanceIds", java.util.List.of(), "fluids", fluids));
    Set<String> ids = new HashSet<>();
    for (JsonNode fluid : fluids) {
      String id = fluid.path("id").asText();
      Json.require(ids.add(id), "Duplicate fluid id: " + id);
      JsonNode previous = null;
      int index = 0;
      for (JsonNode point : fluid.path("points")) {
        boolean identical = previous != null;
        for (int axis = 0; axis < 3; axis++) {
          Json.require(Double.isFinite(point.get(axis).asDouble()), "Fluid " + id + " point " + index + " must be finite.");
          if (previous != null && previous.get(axis).asDouble() != point.get(axis).asDouble()) identical = false;
        }
        Json.require(!identical, "Fluid " + id + " point " + index + " must differ from the previous point.");
        previous = point;
        index++;
      }
      for (String field : List.of("radius", "speed", "spread", "opacity"))
        Json.require(Double.isFinite(fluid.path(field).asDouble()), "Fluid " + id + " " + field + " must be finite.");
    }
    ProcessControls.bindings(this, fluids);
  }

  /** Persist fluids in the existing scene settings JSONB, exposing a sibling field over the API. */
  public ObjectNode sceneSettingsFromStorage(ObjectNode stored) {
    ObjectNode settings = stored.deepCopy();
    settings.remove("fluids");
    for (String field : SceneExtensions.FIELDS) settings.remove(field);
    return normalizeSceneSettings(settings);
  }

  public JsonNode sceneFluidsFromStorage(ObjectNode stored) {
    if (!stored.has("fluids")) return Json.M.createArrayNode(); // Only absent legacy data defaults.
    JsonNode fluids = stored.get("fluids");
    try { fluids(fluids); }
    catch (ApiException error) {
      throw new ApiException(500, "invalid_scene_storage", "Stored scene fluids are invalid: " + error.getMessage());
    }
    return fluids.deepCopy();
  }

  public ObjectNode sceneStorageAfterPatch(ObjectNode stored, ObjectNode patch) {
    JsonNode fluids = patch.has("fluids") ? patch.get("fluids") : sceneFluidsFromStorage(stored);
    fluids(fluids);
    ObjectNode next = patch.has("settings")
        ? ((ObjectNode) patch.get("settings")).deepCopy() : sceneSettingsFromStorage(stored);
    next.set("fluids", fluids.deepCopy());
    for (String field : SceneExtensions.FIELDS) {
      JsonNode value = patch.has(field) ? patch.get(field) : SceneExtensions.fromStorage(stored, field);
      SceneExtensions.validate(field, value);
      next.set(field, value.deepCopy());
    }
    Json.require(next.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
        <= SceneExtensions.SETTINGS_BYTES, "Scene settings and extensions exceed 1 MiB.");
    return next;
  }

  public JsonNode builtin(String id) {
    for (JsonNode n : builtins) if (n.path("id").asText().equals(id)) return n;
    return null;
  }

  public JsonNode builtinResource(String kind, String id) {
    if (kind.equals("model")) return builtin(id);
    if (kind.equals("image"))
      for (JsonNode image : builtinImages) if (image.path("id").asText().equals(id)) return image;
    return null;
  }

  public static void number(JsonNode value, double min, double max, String label) {
    Json.require(
        value.isNumber()
            && Double.isFinite(value.asDouble())
            && value.asDouble() >= min
            && value.asDouble() <= max,
        label + " must be between " + min + " and " + max);
  }

  public static void identifier(String s) {
    Json.require(s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,119}"), "Invalid stable identifier.");
  }

  public static void appearance(JsonNode node) {
    if (node.isObject())
      node.fields()
          .forEachRemaining(
              e -> {
                String k = e.getKey();
                JsonNode v = e.getValue();
                if ((k.endsWith("Color") || k.equals("color")) && !v.isNull())
                  Json.require(
                      v.isTextual() && v.asText().matches("#[0-9a-fA-F]{6}"),
                      k + " requires a six-digit hex color.");
                if (k.equals("opacity") || k.equals("backgroundOpacity")) number(v, 0, 1, k);
                if (k.equals("cameraFov")) number(v, 15, 90, k);
                if (k.equals("modelScale")) number(v, .25, 4, k);
                if (k.equals("animationSpeed")) number(v, .1, 3, k);
                if (k.equals("rotationSpeed")) number(v, 0, 5, k);
                if (k.equals("environmentLightIntensity") || k.equals("keyLightIntensity"))
                  number(v, 0, 10, k);
                if (k.equals("href") && !v.asText().isEmpty())
                  Json.require(
                      v.asText().matches("^(https?://|mailto:|tel:|/(?!/)|#).*$"),
                      "Unsafe link protocol.");
                appearance(v);
              });
    else if (node.isArray()) node.forEach(Contracts::appearance);
  }

  // Dispatch by component ID so adding a machine doesn't add another schema branch per canvas node.
  private void machine(JsonNode node, JsonNode spec) {
    JsonNode values = node.path("props").path("values");
    JsonNode fields = spec.path("fields");
    Json.require(values.isObject() && values.size() == fields.size(), "Unexpected machine parameters.");
    fields.fields().forEachRemaining(entry -> {
      var field = entry.getValue();
      var n = values.path(entry.getKey());
      number(n, field.path("min").asDouble(), field.path("max").asDouble(), entry.getKey());
      if (field.path("integer").asBoolean()) {
        Json.require(n.asDouble() == Math.rint(n.asDouble()), entry.getKey() + " must be an integer.");
      }
    });
    for (var rule : spec.path("rules")) {
      double left = values.get(rule.path("left").asText()).asDouble();
      double right = values.get(rule.path("right").asText()).asDouble();
      Json.require(rule.path("op").asText().equals("<") ? left < right : left <= right, rule.path("message").asText());
    }
    Json.require(node.path("resourceRefs").isEmpty() && node.path("dataBindingRefs").isEmpty(),
        "Machine components accept IoT points, not resource or data-binding references.");
  }

  // An embed stores only a reference. Never fetch the address from the API server.
  private static boolean validDashboardTarget(JsonNode props) {
    String target = props.path("target").asText();
    if (target.isEmpty()) return true;
    if (!props.path("source").asText().equals("external"))
      return target.matches("[A-Za-z0-9_-]{1,128}");
    if (target.length() > 2048 || target.indexOf('\ufeff') >= 0) return false;
    try {
      var uri = new java.net.URI(target);
      if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme()))
        return false;
      String authority = uri.getRawAuthority();
      if (authority == null || authority.contains("@") || authority.contains("%")) return false;
      // URI.getHost() cannot read non-ASCII host names directly.
      if (uri.getHost() == null) {
        int port = authority.lastIndexOf(':');
        String host = port < 0 ? authority : authority.substring(0, port);
        String suffix = port < 0 ? "" : authority.substring(port);
        uri = new java.net.URI("https://" + java.net.IDN.toASCII(host) + suffix);
      }
      return uri.getHost() != null && uri.getPort() != 0 && uri.getPort() <= 65535;
    } catch (java.net.URISyntaxException | IllegalArgumentException invalid) {
      return false;
    }
  }

  public void canvasNode(JsonNode n) {
    ProcessControls.node(this, n);
    if (n.has("componentFunction")) {
      // Function bodies are inert, multi-line canvas configuration. Never evaluate them on the server.
      String code = n.at("/componentFunction/code").asText("");
      Json.require(code.length() <= 4096 && !code.isBlank()
          && code.chars().noneMatch(c -> c < 32 && c != '\n' && c != '\r' && c != '\t'),
          "组件函数需填写 1 至 4096 个字符，不得为空或包含无效控制字符。");
    }
    identifier(n.path("id").asText());
    String type = n.path("type").asText();
    if (machineLimits.has(type)) machine(n, machineLimits.get(type));
    if (widgetLimits.has(type)) WidgetContracts.validate(n, widgetLimits.get(type));
    if (type.equals("plant-panel")) {
      var panel = n.path("props");
      Json.require(!(panel.has("chartIndex") || panel.has("chartStyle") || panel.has("chartTitle")) || panel.path("part").asText().equals("trend"), "Chart options require a chart component.");
      boolean parent = panel.path("part").asText().equals("clock");
      Json.require(parent || !panel.has("playback"), "Playback options require the parent panel.");
      Json.require(!panel.has("modelView") || panel.path("part").asText().equals("animation"),
          "Model view options require an animation component.");
      Json.require(parent ? panel.path("ownerId").asText().isEmpty() :
          !panel.path("ownerId").asText().isEmpty() && panel.path("panelId").asText().isEmpty(), "Invalid panel reference.");
    }
    if (type.equals("dashboard-embed"))
      Json.require(validDashboardTarget(n.path("props")), "Invalid embedded dashboard address or identifier.");
    JsonNode size = minimumSizes.path(type);
    Json.require(size.isArray(), "Unsupported canvas node type.");
    number(n.path("x"), -7680, 7680, "x");
    number(n.path("y"), -4320, 4320, "y");
    number(n.path("width"), size.get(0).asDouble(), 3840, "width");
    number(n.path("height"), size.get(1).asDouble(), 2160, "height");
    Json.integer(n, "zIndex", 0, 100000);
    if (Set.of("circle", "icon-background", "vector-icon", "radar-sweep", "energy-core", "pulse-marker")
        .contains(type))
      Json.require(
          Math.abs(n.path("width").asDouble() - n.path("height").asDouble()) <= .001,
          "Square components require equal width and height.");
    Json.require(
        n.path("props").toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
            <= 16384,
        "Node props exceed 16 KiB.");
    appearance(n.path("props"));
    JsonNode primitive = primitiveLimits.path(type);
    boolean pathShape = primitive.path("shape").asBoolean();
    if (pathShape || type.equals("circle") || type.equals("rectangle")) {
      JsonNode props = n.path("props");
      Json.require(!props.has("direction") || primitive.path("direction").asBoolean(),
          "Shape does not support direction.");
      Json.require(!props.has("ratio") || primitive.path("ratio").asBoolean(),
          "Shape does not support ratio.");
      if (primitive.path("open").asBoolean()) {
        Json.require(props.path("borderWidth").asDouble() > 0 && props.path("outlineOnly").asBoolean(true),
            "Open paths require a visible stroke.");
      }
      Json.require(!props.has("outlineOnly") || pathShape, "Shape does not support outline mode.");
      Json.require(!props.path("outlineOnly").asBoolean() || props.path("borderWidth").asDouble() > 0,
          "Outline mode requires a visible border.");
    }
    if (!widgetLimits.has(type) && type.endsWith("-chart")) {
      JsonNode props = n.path("props");
      Json.require(
          props.path("categories").size() == props.path("values").size()
              && props.path("values").size() <= 32,
          "Chart categories and values must match and contain at most 32 points.");
    }
    if (primitiveLimits.has(type) || Set.of(
            "process-pipe",
            "scene-3d",
            "asset-detail",
            "plant-panel", "dashboard-embed",
            "card-title",
            "vector-icon",
            "radar-sweep",
            "data-stream",
            "circuit-pulse",
            "energy-core",
            "industrial-flow",
            "scan-grid")
        .contains(type))
      Json.require(
          n.path("resourceRefs").isEmpty() && n.path("dataBindingRefs").isEmpty(),
          "This component cannot reference external resources or data bindings.");
    Set<String> refs = new HashSet<>();
    for (JsonNode ref : n.path("resourceRefs")) {
      identifier(ref.asText());
      Json.require(refs.add(ref.asText()), "Duplicate resource reference.");
    }
    if (type.equals("image")) Json.require(refs.size() <= 1, "Image accepts one resource.");
    if (type.equals("carousel"))
      Json.require(refs.size() <= 12, "Carousel accepts at most 12 images.");
    if (type.equals("model-3d")) {
      JsonNode instances = n.path("props").path("modelInstances");
      Json.require(instances.size() <= 32, "At most 32 embedded model instances.");
      if (instances.isEmpty())
        Json.require(refs.size() <= 1, "Multiple resources require explicit modelInstances.");
      else {
        Set<String> actual = new HashSet<>();
        Set<String> ids = new HashSet<>();
        for (JsonNode i : instances) {
          actual.add(i.path("assetId").asText());
          Json.require(ids.add(i.path("id").asText()), "Duplicate model instance id.");
          transform(i.path("transform"));
        }
        Json.require(
            actual.equals(refs)
                && instances.get(0).path("assetId").equals(n.path("resourceRefs").get(0)),
            "modelInstances must agree with resourceRefs.");
      }
    }
  }

  /** Validate the resulting canvas, including unchanged nodes in an incremental patch. */
  public void canvasIotBindings(Iterable<JsonNode> nodes) {
    Map<String, String> pointTypes = new HashMap<>();
    for (JsonNode node : nodes) {
      if (!node.has("iotBinding")) continue;
      JsonNode binding = node.get("iotBinding");
      validate("IotBinding", binding);
      String key = binding.path("pointKey").asText();
      // TypeScript bounds string.length (UTF-16); JSON Schema bounds code points.
      if (key.length() > iotBindingLimits.path("maxPointKeyLength").asInt())
        throw new ApiException(400, "invalid_canvas_iot_binding",
            "Node " + node.path("id").asText() + ": IoT point key exceeds the character budget.");
      String type = binding.path("valueType").asText();
      String previous = pointTypes.putIfAbsent(key, type);
      if (previous != null && !previous.equals(type))
        throw new ApiException(400, "invalid_canvas_iot_binding",
            "IoT point " + key + " has conflicting value types in the canvas.");
      if (pointTypes.size() > iotBindingLimits.path("maxPointCount").asInt())
        throw new ApiException(400, "invalid_canvas_iot_binding",
            "Canvas exceeds " + iotBindingLimits.path("maxPointCount").asInt()
                + " distinct IoT points.");
    }
  }

  public void instance(ObjectNode n) {
    identifier(n.path("id").asText());
    identifier(n.path("modelAssetId").asText());
    Json.text(n, "label", 1, 80);
    Json.integer(n, "sortOrder", 0, 100000);
    if (!n.path("assetId").isNull())
      Json.require(
          n.path("assetId").asText().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,79}"),
          "Invalid business asset identifier.");
    if (!n.has("animation")) n.set("animation", Json.obj("enabled", true, "speed", 1));
    if (!n.has("appearance")) n.set("appearance", Json.obj("color", null, "opacity", 1));
    number(n.path("animation").path("speed"), .1, 3, "animation.speed");
    appearance(n.path("appearance"));
    transform(n.path("transform"));
  }

  public static void transform(JsonNode n) {
    for (String k : List.of("position", "rotation", "scale")) {
      JsonNode vector = n.path(k);
      Json.require(vector.isArray() && vector.size() == 3, "Transforms require three coordinates.");
      for (JsonNode x : vector)
        number(
            x,
            k.equals("scale") ? .001 : k.equals("position") ? -1_000_000 : -3600,
            k.equals("scale") ? 1000 : k.equals("position") ? 1_000_000 : 3600,
            k);
    }
  }
}

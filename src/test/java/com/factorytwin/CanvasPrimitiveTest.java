package com.factorytwin;

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CanvasPrimitiveTest {
  private final Contracts contracts = new Contracts();

  private record Primitive(String type, int width, int height) {}

  private static final List<Primitive> PATHS = List.of(
      new Primitive("triangle", 32, 32),
      new Primitive("diamond", 32, 32),
      new Primitive("hexagon", 32, 32),
      new Primitive("trapezoid", 32, 32),
      new Primitive("block-arrow", 32, 32),
      new Primitive("ellipse", 32, 32));
  private static final List<Primitive> ACCENTS = List.of(
      new Primitive("crown-beam", 190, 38),
      new Primitive("tab-index", 84, 28),
      new Primitive("bracket-pair", 96, 42),
      new Primitive("calibration-frame", 128, 86),
      new Primitive("target-lock", 56, 56),
      new Primitive("callout-elbow", 84, 42),
      new Primitive("digital-rain", 138, 80),
      new Primitive("prism-field", 152, 60),
      new Primitive("bubble-lift", 108, 76),
      new Primitive("light-divider", 100, 16),
      new Primitive("focus-corners", 64, 48),
      new Primitive("pulse-marker", 24, 24),
      new Primitive("wave-bars", 84, 32),
      new Primitive("title-wings", 200, 36),
      new Primitive("ribbon-tag", 100, 36),
      new Primitive("side-spine", 24, 110),
      new Primitive("chapter-rail", 140, 28),
      new Primitive("comet-frame", 120, 72),
      new Primitive("beacon-pin", 32, 48),
      new Primitive("orbit-base", 100, 56),
      new Primitive("hazard-band", 110, 24),
      new Primitive("aurora-mist", 160, 80),
      new Primitive("contour-field", 160, 80),
      new Primitive("honeycomb-field", 144, 72),
      new Primitive("orbit-links", 144, 80));
  private static final Set<String> DIRECTIONAL = Set.of("triangle", "hexagon", "trapezoid", "block-arrow");
  private static final Set<String> ADJUSTABLE = Set.of("hexagon", "trapezoid", "block-arrow");

  private ObjectNode node(Primitive p) {
    var props = ACCENTS.stream().anyMatch(a -> a.type().equals(p.type()))
        ? Json.obj("text", "", "subtitle", "", "textColor", "#edfaff", "accentColor", "#50dBff",
            "borderColor", "#34739c", "fillColor", "#0d3c64", "opacity", 1, "align", "center",
            "showDate", true, "showSeconds", true)
        : Json.obj("fillColor", "#1f7390", "borderColor", "#63E1ff", "borderWidth", 2,
            "borderRadius", 0, "opacity", .92);
    return Json.obj("id", "primitive-1", "type", p.type(), "x", 0, "y", 0, "width", p.width(),
        "height", p.height(), "zIndex", 0, "resourceRefs", List.of(), "dataBindingRefs", List.of(),
        "props", props);
  }

  private void validate(ObjectNode node) {
    contracts.validate("CanvasPatch", Json.obj("expectedRevision", 1,
        "upsertNodes", List.of(node), "deleteNodeIds", List.of()));
    contracts.canvasNode(node);
  }

  private void reject(ObjectNode node) {
    assertThrows(ApiException.class, () -> validate(node), node::toString);
  }

  @Test
  void acceptsExactMinimumSizesAndRejectsSmallerNodesAndExternalReferences() {
    for (var group : List.of(PATHS, ACCENTS)) {
      for (var p : group) {
        validate(node(p));
        reject(node(p).put("width", p.width() - 1));
        reject(node(p).put("height", p.height() - 1));
        for (String key : List.of("resourceRefs", "dataBindingRefs")) {
          var linked = node(p);
          linked.putArray(key).add("external-1");
          reject(linked);
        }
      }
    }
  }

  @Test
  void registeredPathsCheckMinimumsAndStrokeRules() {
    contracts.primitiveLimits.fields().forEachRemaining(entry -> {
      String key = entry.getKey();
      var spec = entry.getValue();
      if (!spec.path("shape").asBoolean()) return;
      var item = node(new Primitive(key, 32, 32));
      var props = (ObjectNode) item.get("props");
      if (spec.path("direction").asBoolean()) props.put("direction","right");
      if (spec.path("ratio").asBoolean()) props.put("ratio",42);
      validate(item);
      if (spec.path("open").asBoolean()) {
        props.put("outlineOnly",false);
        reject(item);
        props.put("outlineOnly",true);
        validate(item);
        props.put("borderWidth",0);
        reject(item);
      }
      reject(node(new Primitive(key,31,32)));
    });
  }

  @Test
  void pulseMarkerRequiresEqualSidesEvenAboveMinimumSize() {
    var marker = node(new Primitive("pulse-marker", 24, 24));
    reject(marker.put("width", 23).put("height", 23));
    validate(marker.put("width", 80).put("height", 80));
    reject(marker.put("width", 81));
    reject(marker.put("width", 79));
    validate(node(new Primitive("ellipse", 140, 80)));
  }

  @Test
  void colorsAreSixDigitHexAndOpacityHasVisibleLowerBound() {
    for (var group : List.of(PATHS, ACCENTS)) {
      for (var p : group) {
        var item = node(p);
        var props = (ObjectNode) item.get("props");
        for (String key : List.of("borderColor", "fillColor", "accentColor", "textColor")) {
          if (!props.has(key)) continue;
          for (String invalid : List.of("#123", "#12345g", "FFAA99", "#12345678")) {
            props.put(key, invalid);
            reject(item);
          }
          props.put(key, "#FfA099");
        }
        props.put("opacity", .05);
        validate(item);
        props.put("opacity", .049);
        reject(item);
        props.put("opacity", 1.01);
        reject(item);
      }
    }
  }

  @Test
  void optionalShapeFieldsAreRestrictedToTheRightKinds() {
    for (var group : List.of(PATHS, ACCENTS,
        List.of(new Primitive("rectangle", 240, 160), new Primitive("circle", 240, 240)))) {
      for (var p : group) {
        var item = node(p);
        var props = (ObjectNode) item.get("props");
        validate(item);
        if (DIRECTIONAL.contains(p.type())) {
          for (String direction : List.of("up", "right", "down", "left")) {
            props.put("direction", direction);
            validate(item);
          }
          props.put("direction", "north");
        } else {
          props.put("direction", "up");
        }
        reject(item);
        props.remove("direction");
        if (ADJUSTABLE.contains(p.type())) {
          for (double value : List.of(10.0, 42.5, 90.0)) {
            props.put("ratio", value);
            validate(item);
          }
          for (double value : List.of(9.99, 90.01)) {
            props.put("ratio", value);
            reject(item);
          }
          props.put("ratio", "50");
        } else {
          props.put("ratio", 50);
        }
        reject(item);
        props.remove("ratio");
        props.put("outlineOnly", true);
        if (PATHS.contains(p)) {
          validate(item);
          props.put("borderWidth", 0);
          reject(item);
          props.put("outlineOnly", false);
          validate(item);
          props.put("outlineOnly", "false");
        }
        reject(item);
      }
    }
  }
}

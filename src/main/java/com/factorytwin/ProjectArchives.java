package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** One editable document and its local dependencies. Never import members, releases or telemetry. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class ProjectArchives {
  static final String FORMAT = "dtwin-project-v1";
  private final Projects p;
  private final Documents documents;
  private final DataConfiguration data;
  private final Datasets datasets;
  private final EquipmentLibrary equipment;
  private final ArchiveResources resources;
  private final TwinDriveDocuments drives;

  ProjectArchives(Projects p, Documents documents, DataConfiguration data, Datasets datasets,
      EquipmentLibrary equipment, ArchiveResources resources, TwinDriveDocuments drives) {
    this.p = p;
    this.documents = documents;
    this.data = data;
    this.datasets = datasets;
    this.equipment = equipment;
    this.resources = resources;
    this.drives = drives;
  }

  private ArrayNode records(Auth.User user, String project, String sql) {
    ArrayNode records = Json.M.createArrayNode();
    p.db.query(sql, rs -> {
      Json.require(records.size() < 10000, "单类配置超过 10,000 条，请拆分工程。");
      ObjectNode item = records.addObject().put("id", rs.getString("id"));
      item.set("body", Json.parse(rs.getString("body")));
      String asset = rs.getString("asset");
      if (asset != null) item.put("asset", asset);
      String product = rs.getString("product");
      if (product != null) item.put("product", product);
    }, user.tenant(), project);
    return records;
  }

  // Do not export credential references, subscription payloads or query-string secrets.
  static void sanitize(ObjectNode config, String protocol) {
    config.remove("subscribeMessage");
    String url = config.path("url").asText();
    if (url.contains("?")) config.put("url", url.substring(0, url.indexOf('?')));
    if (IndustrialProfiles.supports(protocol)) config.put("credentialRef", "RECONFIGURE");
    else if (config.has("credentialRef")) config.putNull("credentialRef");
  }

  public ObjectNode snapshot(Auth.User user, String id) {
    p.lock(user, id);
    var project = p.access(user, id, true);
    String type = project.path("projectType").asText();
    boolean canvas = type.equals("2d");
    String kind = canvas ? "canvas" : "scene";
    ObjectNode doc = (ObjectNode) documents.read(user, id, kind).get(kind);
    doc.remove(List.of("projectId", "revision", "updatedAt", "width", "height"));
    var archive = Json.obj("format", FORMAT, "name", project.path("name"), "projectType", type, "id", id);
    archive.set("document", doc);
    var sources = records(user, id, """
        SELECT id,body,NULL AS asset,NULL AS product FROM data_sources
        WHERE tenant_id=? AND project_id=? ORDER BY created_at,id
        """);
    for (var item : sources)
      sanitize((ObjectNode) item.at("/body/config"), item.at("/body/sourceType").asText());
    archive.set("sources", sources);
    archive.set("assets", records(user, id, """
        SELECT a.id,a.body,NULL AS asset,e.product_id AS product FROM assets a
        LEFT JOIN equipment_instances e ON e.tenant_id=a.tenant_id AND e.project_id=a.project_id AND e.asset_id=a.id
        WHERE a.tenant_id=? AND a.project_id=? ORDER BY a.created_at,a.id
        """));
    archive.set("bindings", records(user, id, """
        SELECT id,body,asset_id AS asset,NULL AS product FROM data_bindings
        WHERE tenant_id=? AND project_id=? ORDER BY created_at,id
        """));
    archive.set("datasets", records(user, id, """
        SELECT id,body,NULL AS asset,NULL AS product FROM project_datasets
        WHERE tenant_id=? AND project_id=? ORDER BY id
        """));
    if (!canvas) {
      var drive = drives.read(user, id);
      if (drive.path("revision").asLong() > 0) {
        var config = (ObjectNode) drive.get("config");
        config.put("enabled", false);
        sanitize((ObjectNode) config.get("connection"), config.at("/connection/protocol").asText());
        archive.set("drive", config);
      }
    }
    checkBudget(archive);
    archive.set("files", resources.exportFiles(user, id));
    return archive;
  }

  private static void checkBudget(JsonNode archive) {
    if (archive.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 14 * 1024 * 1024)
      throw new ApiException(413, "archive_config_limit", "工程配置超过 14 MiB，请拆分后再试。");
  }

  private static ArrayNode records(JsonNode archive, String field) {
    var records = archive.path(field);
    Json.require(records.isArray() && records.size() <= 10000, "工程包缺少有效的 " + field + " 配置。");
    Set<String> ids = new HashSet<>();
    for (var entry : records) {
      if (field.equals("assets")) Json.fields(entry, "id", "body", "product");
      else if (field.equals("bindings")) Json.fields(entry, "id", "body", "asset");
      else Json.fields(entry, "id", "body");
      Json.require(entry.path("body").isObject() && ids.add(Json.text(entry, "id", 1, 120)),
          "工程配置无效或编号重复。");
    }
    return (ArrayNode) records;
  }

  private static String mapped(Map<String,String> map, String id) {
    String result = map.get(id);
    Json.require(result != null, "工程中的引用缺失，请从原工程重新导出。");
    return result;
  }

  private Map<String,String> restoreSources(Auth.User user, String project, JsonNode archive) {
    Map<String,String> ids = new HashMap<>();
    for (var row : records(archive, "sources")) {
      ObjectNode body = (ObjectNode) row.get("body");
      p.contracts.validate("DataSourceCreateInput", body);
      String protocol = body.path("sourceType").asText();
      var cfg = (ObjectNode) body.get("config");
      sanitize(cfg, protocol);
      if (IndustrialProfiles.supports(protocol)) {
        // The profile is authorized for a particular project. Enforce the new grant on activation.
        IndustrialProfiles.validate(protocol, cfg);
        Json.text(body, "name", 1, 100);
        Json.integer(cfg, "intervalSeconds", 1, 3600);
        Json.integer(cfg, "timeoutMs", 500, 15000);
        if (cfg.hasNonNull("timestampPath")) SourceClient.pathSyntax(cfg.path("timestampPath").asText());
      } else if ("websocket".equals(protocol)) {
        Json.text(body, "name", 1, 100);
        WebSocketSources.validateSyntax(cfg);
      } else {
        Json.require("rest_polling".equals(protocol), "暂不支持此数据源协议。");
        SourceClient.validateRestSyntax(cfg);
        Json.text(body, "name", 1, 100);
        Json.integer(cfg, "intervalSeconds", 1, 3600);
        Json.integer(cfg, "timeoutMs", 100, 15000);
      }
      String id = Json.id();
      p.db.update("""
          INSERT INTO data_sources(id,tenant_id,project_id,body,needs_review,next_poll_at)
          VALUES(?,?,?,?::jsonb,true,'infinity')
          """, id, user.tenant(), project, body.toString());
      ids.put(row.path("id").asText(), id);
    }
    return ids;
  }

  private Map<String,String> restoreAssets(Auth.User user, String project, JsonNode archive, boolean canvas) {
    Map<String,String> ids = new HashMap<>();
    for (var row : records(archive, "assets")) {
      String id = data.save(user, project, "assets", null, (ObjectNode) row.get("body")).path("id").asText();
      ids.put(row.path("id").asText(), id);
      if (row.has("product")) {
        Json.require(canvas, "设备产品应绑定到二维工程。");
        String product = Json.text(row, "product", 1, 64);
        equipment.requireProduct(user, product);
        p.db.update("INSERT INTO equipment_instances(tenant_id,project_id,asset_id,product_id) VALUES(?,?,?,?)",
            user.tenant(), project, id, product);
      }
    }
    return ids;
  }

  private Map<String,String> restoreMappings(Auth.User user, String project, JsonNode archive,
      Map<String,String> sources, Map<String,String> assets, boolean dataset) {
    Map<String,String> ids = new HashMap<>();
    for (var item : records(archive, dataset ? "datasets" : "bindings")) {
      var body = (ObjectNode) item.get("body");
      body.put("dataSourceId", mapped(sources, body.path("dataSourceId").asText()));
      JsonNode saved = dataset
          ? datasets.save(user, project, null, 0, Datasets.definition(body)).path("dataset")
          : data.saveBinding(user, project, mapped(assets, item.path("asset").asText()), null, body);
      ids.put(item.path("id").asText(), saved.path("id").asText());
    }
    return ids;
  }

  record References(String oldProject, String newProject, Map<String,String> files,
                    Map<String,String> bindings, Map<String,String> datasets, Map<String,String> sources) {
    String binding(String ref) {
      if (!ref.startsWith("dataset:")) return mapped(bindings, ref);
      String[] parts = ref.split(":", -1);
      parts[1] = mapped(datasets, parts[1]);
      return String.join(":", parts);
    }

    void remap(JsonNode node) {
      if (node.isArray()) {
        node.forEach(this::remap);
      } else if (node instanceof ObjectNode obj) {
        for (String field : List.of("resourceRefs", "dataBindingRefs")) {
          if (obj.get(field) instanceof ArrayNode refs) {
            for (int i = 0; i < refs.size(); i++) {
              String value = refs.get(i).asText();
              refs.set(i, TextNode.valueOf(field.equals("resourceRefs")
                  ? files.getOrDefault(value, value) : binding(value)));
            }
          }
        }
        if (obj.get("componentFunction") instanceof ObjectNode function && function.hasNonNull("sourceId"))
          function.put("sourceId", mapped(sources, function.path("sourceId").asText()));
        if (oldProject.equals(obj.path("projectId").textValue())) obj.put("projectId", newProject);
        replaceModel(obj, "modelAssetId");
        for (var item : obj.path("modelInstances"))
          if (item instanceof ObjectNode model) replaceModel(model, "assetId");
        obj.forEach(this::remap);
      }
    }

    private void replaceModel(ObjectNode model, String key) {
      if (model.hasNonNull(key)) {
        String mapped = files.get(model.path(key).asText());
        if (mapped != null) model.put(key, mapped);
      }
    }
  }

  static ObjectNode patch(JsonNode doc, boolean canvas) {
    ObjectNode result = Json.obj("expectedRevision", 0);
    if (canvas) {
      Json.fields(doc, "theme", "nodes");
      Json.require(doc.path("theme").isObject() && doc.path("nodes").isArray(), "二维画布不完整。");
      result.set("theme", doc.get("theme"));
      result.set("upsertNodes", doc.get("nodes"));
      result.putArray("deleteNodeIds");
    } else {
      Json.fields(doc, "settings", "instances", "linked2dProjectId", "fluids", "staticMap", "decorations", "roomAlarms");
      Json.require(doc.path("settings").isObject() && doc.path("instances").isArray(), "三维场景不完整。");
      result.setAll((ObjectNode) doc);
      result.set("upsertInstances", result.remove("instances"));
      result.putArray("deleteInstanceIds");
    }
    return result;
  }

  /** The archive is consumed once, inside the same transaction as project and resource creation. */
  public ObjectNode restore(Auth.User user, String name, JsonNode input) {
    Json.fields(input, "format", "name", "id", "projectType", "document", "sources", "bindings",
        "assets", "datasets", "files", "drive", "requestId");
    Json.require(FORMAT.equals(input.path("format").asText()), "请使用可编辑工程包（.dtproject）。");
    String original = Json.text(input, "id", 1, 120);
    String type = Json.text(input, "projectType", 2, 2);
    boolean canvas = "2d".equals(type);
    ObjectNode archive = (ObjectNode) input;
    JsonNode files = archive.remove("files");
    Json.require(files != null && files.isArray(), "工程包缺少资源清单。");
    checkBudget(archive);
    var doc = patch(input.path("document"), canvas);
    String id = p.create(user, Json.obj("name", name, "projectType", type)).at("/project/id").asText();
    var sources = restoreSources(user, id, input);
    var assets = restoreAssets(user, id, input, canvas);
    var bindings = restoreMappings(user, id, input, sources, assets, false);
    var datasetIds = restoreMappings(user, id, input, sources, assets, true);
    var refs = new References(original, id, resources.importFiles(user, id, files), bindings, datasetIds, sources);
    refs.remap(doc);
    var restored = documents.restore(user, id, canvas ? "canvas" : "scene", doc);
    if (input.has("drive")) {
      Json.require(!canvas && input.at("/drive/connection").isObject(), "三维驱动配置无效。");
      var drive = (ObjectNode) input.get("drive");
      drive.put("enabled", false);
      sanitize((ObjectNode) drive.get("connection"), drive.at("/connection/protocol").asText());
      refs.remap(drive);
      drives.restoreDisabled(user, id, drive);
    }
    p.auth.audit(user, id, "project.restore", Json.obj("type", type, "files", files.size(),
        "assets", assets.size(), "sources", sources.size(), "datasets", datasetIds.size()));
    return Json.obj("project", restored);
  }
}

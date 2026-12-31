package com.factorytwin;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

@Service
public class DataConfiguration {
  final Projects p;
  final Contracts c;
  final SourceClient source;

  DataConfiguration(Projects p, Contracts c, SourceClient source) {
    this.p = p;
    this.c = c;
    this.source = source;
  }

  static final Map<String, String> TYPES =
      Map.of("assets", "assets", "data-sources", "data_sources");

  // Called inside the project lock shared with source edits. One lookup for any number of nodes.
  static void validateFunctionSources(Projects projects, Auth.User user, String project, JsonNode nodes) {
    var ids = new HashSet<String>();
    for (JsonNode node : nodes) {
      var id = node.at("/componentFunction/sourceId");
      if (!id.isMissingNode()) ids.add(id.asText());
    }
    if (ids.isEmpty()) return;
    ids.removeAll(projects.db.queryForList("""
        SELECT id FROM data_sources WHERE tenant_id=? AND project_id=?
          AND body->>'sourceType' IN ('rest_polling','websocket')
        """, String.class, user.tenant(), project));
    if (!ids.isEmpty())
      throw new ApiException(400, "component_source_invalid", "组件函数只能绑定本工程已保存的 HTTP 或 WebSocket 数据源。");
  }

  ObjectNode present(Map<String, Object> row) {
    ObjectNode body = (ObjectNode) Json.parse(row.get("body").toString());
    body.put("id", (String) row.get("id"))
        .put("projectId", (String) row.get("project_id"))
        .put("createdAt", Json.timestamp(row.get("created_at")))
        .put("updatedAt", Json.timestamp(row.get("updated_at")));
    if (Boolean.TRUE.equals(row.get("needs_review"))) body.put("needsReview", true);
    return body;
  }

  static ApiException reviewRequired() {
    return new ApiException(409, "source_review_required", "请先在数据源中核对连接配置并保存，再采集数据。");
  }

  Map<String, Object> row(Auth.User u, String project, String type, String id) {
    String table = TYPES.get(type);
    Json.require(table != null, "Unknown data collection.");
    var rows =
        p.db.queryForList(
            "SELECT * FROM " + table + " WHERE tenant_id=? AND project_id=? AND id=?",
            u.tenant(),
            project,
            id);
    if (rows.isEmpty())
      throw new ApiException(404, "record_not_found", "Record not found in this project.");
    return rows.getFirst();
  }

  void validate(String tenant, String project, String type, ObjectNode body) {
    if (type.equals("assets")) {
      if (!body.has("metadata")) body.set("metadata", Json.obj());
      if (!body.has("modelNode")) body.putNull("modelNode");
      c.validate("AssetCreateInput", body);
      Json.require(
          Json.text(body, "assetId", 1, 80).matches("[A-Za-z0-9][A-Za-z0-9._:-]*"),
          "Invalid business asset identifier.");
      Json.text(body, "name", 1, 120);
      Json.require(
          Json.text(body, "assetType", 1, 64).matches("[A-Za-z0-9][A-Za-z0-9_-]*"),
          "Invalid assetType.");
      Json.require(
          body.path("metadata").toString().length() <= 16384, "Asset metadata exceeds budget.");
    } else {
      c.validate("DataSourceCreateInput", body);
      Json.text(body, "name", 1, 100);
      source.validateSource(tenant, project, body);
      if ("websocket".equals(body.path("sourceType").asText())) return;
      JsonNode cfg = body.path("config");
      Json.integer(cfg, "intervalSeconds", 1, 3600);
      Json.integer(cfg, "timeoutMs", 100, 15000);
    }
  }

  ObjectNode save(Auth.User u, String project, String type, String id, ObjectNode input) {
    p.access(u, project, true);
    return p.tx.execute(
        st -> {
          p.lock(u, project);
          p.access(u, project, true);
          boolean create = id == null;
          String record = create ? Json.id() : id;
          ObjectNode body =
              create
                  ? input.deepCopy()
                  : (ObjectNode) Json.parse(row(u, project, type, id).get("body").toString());
          input.fields().forEachRemaining(e -> body.set(e.getKey(), e.getValue()));
          validate(u.tenant(), project, type, body);
          String table = TYPES.get(type);
          if (type.equals("assets")) {
            if (!create) {
              String previous = (String) row(u, project, type, id).get("asset_key");
              TwinDriveDocuments.guardAssetRename(p, u, project, previous, body.path("assetId").asText());
              if (!previous.equals(body.path("assetId").asText()))
                SceneExtensions.guardSourceChange(p, u, project, previous, null);
            }
            if (create)
              p.db.update(
                  "INSERT INTO assets(id,tenant_id,project_id,asset_key,body)"
                      + " VALUES(?,?,?,?,?::jsonb)",
                  record,
                  u.tenant(),
                  project,
                  body.path("assetId").asText(),
                  body.toString());
            else
              p.db.update(
                  "UPDATE assets SET asset_key=?,body=?::jsonb,updated_at=now() WHERE tenant_id=?"
                      + " AND project_id=? AND id=?",
                  body.path("assetId").asText(),
                  body.toString(),
                  u.tenant(),
                  project,
                  record);
          } else if (create)
            p.db.update(
                "INSERT INTO data_sources(id,tenant_id,project_id,body) VALUES(?,?,?,?::jsonb)",
                record,
                u.tenant(),
                project,
                body.toString());
          else {
            if (!Set.of("rest_polling", "websocket").contains(body.path("sourceType").asText())
                && Boolean.TRUE.equals(p.db.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM project_datasets WHERE tenant_id=? AND project_id=? AND source_id=?)",
                    Boolean.class, u.tenant(), project, record)))
              throw new ApiException(409, "dataset_source_in_use", "已有数据集引用此数据源，请先更换数据集来源。");
            if (!Set.of("rest_polling", "websocket").contains(body.path("sourceType").asText())
                && Boolean.TRUE.equals(p.db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM document_items WHERE tenant_id=? AND project_id=?
                      AND body->'componentFunction'->>'sourceId'=?)
                    """, Boolean.class, u.tenant(), project, record)))
              throw new ApiException(409, "component_source_in_use", "已有组件函数引用此数据源，请先更换组件来源。");
            p.db.update(
                "UPDATE data_sources SET"
                    + " body=?::jsonb,updated_at=now(),needs_review=false,generation=generation+1,lease_owner=NULL,lease_until=NULL,next_poll_at=now()"
                    + " WHERE tenant_id=? AND project_id=? AND id=?",
                body.toString(),
                u.tenant(),
                project,
                record);
          }
          p.auth.audit(u, project, type + ".save", Json.obj("id", record));
          return present(row(u, project, type, record));
        });
  }

  ObjectNode binding(Map<String, Object> row) {
    ObjectNode b = (ObjectNode) Json.parse(row.get("body").toString());
    b.put("id", (String) row.get("id"))
        .put("assetRecordId", (String) row.get("asset_id"))
        .put("createdAt", Json.timestamp(row.get("created_at")))
        .put("updatedAt", Json.timestamp(row.get("updated_at")));
    JsonNode src = Json.parse(row.get("source_body").toString());
    b.set("dataSourceName", src.path("name"));
    b.set("dataSourceType", src.path("sourceType"));
    return b;
  }

  List<Map<String, Object>> bindingRows(Auth.User u, String project, String asset) {
    return p.db.queryForList(
        "SELECT b.*,s.body AS source_body FROM data_bindings b JOIN data_sources s ON"
            + " b.source_id=s.id AND b.tenant_id=s.tenant_id WHERE b.tenant_id=? AND b.project_id=?"
            + " AND b.asset_id=? ORDER BY b.created_at",
        u.tenant(),
        project,
        asset);
  }

  ObjectNode saveBinding(Auth.User u, String project, String asset, String id, ObjectNode input) {
    p.access(u, project, true);
    return p.tx.execute(
        st -> {
          p.lock(u, project);
          p.access(u, project, true);
          row(u, project, "assets", asset);
          boolean create = id == null;
          String record = create ? Json.id() : id;
          ObjectNode body = input.deepCopy();
          if (!create) {
            var rows =
                bindingRows(u, project, asset).stream()
                    .filter(x -> x.get("id").equals(id))
                    .toList();
            if (rows.isEmpty())
              throw new ApiException(404, "binding_not_found", "Binding not found.");
            body = (ObjectNode) Json.parse(rows.getFirst().get("body").toString());
            String priorKey = body.path("metricKey").asText();
            String priorType = body.path("valueType").asText();
            body.setAll(input);
            if (!priorKey.equals(body.path("metricKey").asText())
                || !priorType.equals(body.path("valueType").asText())) {
              String assetKey = (String) row(u, project, "assets", asset).get("asset_key");
              SceneExtensions.guardSourceChange(p, u, project, assetKey, priorKey);
            }
          }
          if (!body.has("unit")) body.putNull("unit");
          c.validate("AssetDataBindingCreateInput", body);
          String sourceId = Json.text(body, "dataSourceId", 1, 100);
          row(u, project, "data-sources", sourceId);
          Json.require(
              Json.text(body, "metricKey", 1, 80).matches("[A-Za-z][A-Za-z0-9._:-]*"),
              "Invalid metric key.");
          SourceClient.pathSyntax(Json.text(body, "sourcePath", 1, 240));
          Json.integer(body, "staleAfterSeconds", 1, 86400);
          p.db.update(
              "INSERT INTO"
                  + " data_bindings(id,tenant_id,project_id,asset_id,source_id,metric_key,body)"
                  + " VALUES(?,?,?,?,?,?,?::jsonb) ON CONFLICT(id) DO UPDATE SET"
                  + " source_id=excluded.source_id,metric_key=excluded.metric_key,body=excluded.body,updated_at=now()",
              record,
              u.tenant(),
              project,
              asset,
              sourceId,
              body.path("metricKey").asText(),
              body.toString());
          return binding(
              bindingRows(u, project, asset).stream()
                  .filter(x -> x.get("id").equals(record))
                  .findFirst()
                  .orElseThrow());
        });
  }
}

@RestController
@RequestMapping("/api/v1/projects/{project}")
class DataController {
  final DataConfiguration d;
  final RuntimeState runtime;

  DataController(DataConfiguration d, RuntimeState runtime) {
    this.d = d;
    this.runtime = runtime;
  }

  @AuditRemark("查看资产或数据源")
  @GetMapping("/{type:assets|data-sources}")
  Object list(
      @PathVariable String project,
      @PathVariable String type,
      HttpServletRequest r,
      @RequestParam(required = false) Integer limit,
      @RequestParam(defaultValue = "0") int offset) {
    var u = d.p.auth.require(r);
    var access = d.p.access(u, project, false);
    boolean hideConnections = type.equals("data-sources") && !Projects.editable(u, access);
    int size = limit == null ? 10000 : limit;
    Json.require(
        size >= 1 && size <= 10000 && offset >= 0, "Invalid pagination; limit must be 1..10000.");
    var rows =
        d.p.db.queryForList(
            "SELECT * FROM "
                + DataConfiguration.TYPES.get(type)
                + " WHERE tenant_id=? AND project_id=? ORDER BY created_at,id LIMIT ? OFFSET ?",
            u.tenant(),
            project,
            size + 1,
            offset);
    boolean more = rows.size() > size;
    if (more && limit == null)
      throw new ApiException(
          413,
          "pagination_required",
          "More than 10000 records; request explicit limit and offset.");
    var records = rows.stream().limit(size).map(d::present).toList();
    if (hideConnections) {
      for (ObjectNode item : records) {
        if ("websocket".equals(item.path("sourceType").asText())) {
          var config = (ObjectNode) item.get("config");
          if (!ApiMotionSources.WS_PATH.equals(config.path("url").asText())) config.put("url", "");
          continue;
        }
        if (!IndustrialProfiles.supports(item.path("sourceType").asText())) continue;
        var config = (ObjectNode) item.get("config");
        config.put("url", "").put("credentialRef", "");
        config.put(item.path("sourceType").asText().equals("mqtt") ? "topic" : "view", "");
      }
    }
    if (type.equals("assets")) EquipmentLibrary.attach(d.p, u, project, records);
    return Json.obj(
        type.equals("assets") ? "assets" : "dataSources",
        records,
        "nextOffset",
        more ? offset + size : null);
  }

  @AuditRemark("新增资产或数据源")
  @PostMapping("/{type:assets|data-sources}")
  @ResponseStatus(HttpStatus.CREATED)
  Object create(
      @PathVariable String project,
      @PathVariable String type,
      @RequestBody ObjectNode b,
      HttpServletRequest r) {
    return Json.obj(
        type.equals("assets") ? "asset" : "dataSource",
        d.save(d.p.auth.require(r), project, type, null, b));
  }

  @AuditRemark("修改资产或数据源")
  @PatchMapping("/{type:assets|data-sources}/{id}")
  Object patch(
      @PathVariable String project,
      @PathVariable String type,
      @PathVariable String id,
      @RequestBody ObjectNode b,
      HttpServletRequest r) {
    return Json.obj(
        type.equals("assets") ? "asset" : "dataSource",
        d.save(d.p.auth.require(r), project, type, id, b));
  }

  @AuditRemark("测试数据源连接")
  @PostMapping({"/data-sources/{id}/probe", "/data-sources/{id}/test"})
  Object probe(@PathVariable String project, @PathVariable String id, HttpServletRequest r) {
    var u = d.p.auth.require(r);
    d.p.access(u, project, true);
    var row = d.row(u, project, "data-sources", id);
    if (Boolean.TRUE.equals(row.get("needs_review"))) throw DataConfiguration.reviewRequired();
    JsonNode src = Json.parse(row.get("body").toString());
    return Json.obj("probe", d.source.probe(u.tenant(), project, id, src));
  }

  // Unlike a dataset projection, a function may need the complete upstream JSON.
  // Restrict this to editors, like the source probe. Share links never grant that right.
  @AuditRemark("获取组件样本")
  @PostMapping("/data-sources/{id}/component-sample")
  ObjectNode componentSample(@PathVariable String project, @PathVariable String id, HttpServletRequest r) {
    var u = d.p.auth.require(r);
    if (u.publicProjectId() != null)
      throw new ApiException(403, "component_source_forbidden", "公开分享不可读取原始数据。");
    var access = d.p.access(u, project, true);
    Json.require("2d".equals(access.path("projectType").asText()), "组件函数仅适用于二维工程。");
    var row = d.row(u, project, "data-sources", id);
    if (Boolean.TRUE.equals(row.get("needs_review"))) throw DataConfiguration.reviewRequired();
    var source = (ObjectNode) Json.parse(row.get("body").toString());
    String protocol = source.path("sourceType").asText();
    if (!Set.of("rest_polling", "websocket").contains(protocol))
      throw new ApiException(400, "component_source_invalid", "请选择 HTTP 或 WebSocket 数据源。");
    source.put("id", id);
    ObjectNode sample;
    try {
      sample = d.source.collect(u.tenant(), project, source);
    } catch (ApiException e) {
      throw new ApiException(e.status, e.code, "组件数据采集失败，请检查已保存的数据源。");
    }
    var result = Json.obj("collectedAt", sample.path("collectedAt"),
        "sourceTimestamp", sample.path("sourceTimestamp"), "sourceType", protocol,
        "intervalSeconds", SourceClient.intervalSeconds(source));
    result.set("data", sample.get("payload"));
    return Json.obj().set("sample", result);
  }

  @AuditRemark("查看数据绑定")
  @GetMapping("/assets/{asset}/data-bindings")
  Object bindings(@PathVariable String project, @PathVariable String asset, HttpServletRequest r) {
    var u = d.p.auth.require(r);
    d.p.access(u, project, false);
    d.row(u, project, "assets", asset);
    return Json.obj(
        "dataBindings", d.bindingRows(u, project, asset).stream().map(d::binding).toList());
  }

  @AuditRemark("创建数据绑定")
  @PostMapping("/assets/{asset}/data-bindings")
  @ResponseStatus(HttpStatus.CREATED)
  Object createBinding(
      @PathVariable String project,
      @PathVariable String asset,
      @RequestBody ObjectNode b,
      HttpServletRequest r) {
    return Json.obj("dataBinding", d.saveBinding(d.p.auth.require(r), project, asset, null, b));
  }

  @AuditRemark("修改数据绑定")
  @PatchMapping("/assets/{asset}/data-bindings/{id}")
  Object updateBinding(
      @PathVariable String project,
      @PathVariable String asset,
      @PathVariable String id,
      @RequestBody ObjectNode b,
      HttpServletRequest r) {
    return Json.obj("dataBinding", d.saveBinding(d.p.auth.require(r), project, asset, id, b));
  }

  @AuditRemark("删除数据绑定")
  @DeleteMapping("/assets/{asset}/data-bindings/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void deleteBinding(
      @PathVariable String project,
      @PathVariable String asset,
      @PathVariable String id,
      HttpServletRequest r) {
    var u = d.p.auth.require(r);
    d.p.tx.executeWithoutResult(st -> {
      d.p.lock(u, project);
      d.p.access(u, project, true);
      var rows = d.p.db.queryForList("SELECT metric_key FROM data_bindings"
          + " WHERE tenant_id=? AND project_id=? AND asset_id=? AND id=?",
          u.tenant(), project, asset, id);
      if (rows.isEmpty()) throw new ApiException(404, "binding_not_found", "Binding not found.");
      String assetKey = (String) d.row(u, project, "assets", asset).get("asset_key");
      SceneExtensions.guardSourceChange(d.p, u, project, assetKey, (String) rows.getFirst().get("metric_key"));
      d.p.db.update("DELETE FROM data_bindings WHERE tenant_id=? AND project_id=? AND asset_id=? AND id=?",
          u.tenant(), project, asset, id);
    });
  }

  @AuditRemark("获取设备状态")
  @GetMapping("/assets/{asset}/runtime-state")
  Object state(@PathVariable String project, @PathVariable String asset, HttpServletRequest r) {
    return Json.obj("runtimeState", runtime.asset(d.p.auth.require(r), project, asset));
  }

  @AuditRemark("获取运行快照")
  @GetMapping("/runtime/snapshot")
  Object snapshot(@PathVariable String project, HttpServletRequest r) {
    var u = d.p.auth.require(r);
    d.p.access(u, project, false);
    return runtime.snapshot(u.tenant(), project);
  }
}

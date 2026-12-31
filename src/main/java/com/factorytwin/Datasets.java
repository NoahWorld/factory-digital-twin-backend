package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.bind.annotation.*;

/** Definitions belong to one canvas project. Only selected cells are returned to readers. */
@RestController
@RequestMapping("/api/v1/projects/{project}/datasets")
class Datasets {
  private static final int MAX_ROWS = 32;
  private static final Set<String> CHARTS = Set.of(
      "line-chart", "bar-chart", "area-chart", "pie-chart", "donut-chart", "radar-chart");
  private static final Set<String> TYPES = Set.of("string", "number", "boolean");
  private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,31}");
  private static final RowMapper<ObjectNode> ROW = (rs, index) ->
      ((ObjectNode) Json.parse(rs.getString("body")))
          .put("id", rs.getString("id")).put("revision", rs.getLong("revision"));

  private final Projects projects;
  private final SourceClient client;

  Datasets(Projects projects, SourceClient client) {
    this.projects = projects;
    this.client = client;
  }

  private Auth.User user(HttpServletRequest request, String project, boolean edit) {
    var user = projects.auth.require(request);
    if (user.publicProjectId() != null)
      throw new ApiException(403, "dataset_forbidden", "请登录后读取项目数据集。");
    checkAccess(user, project, edit);
    return user;
  }

  private void checkAccess(Auth.User user, String project, boolean edit) {
    var access = projects.access(user, project, edit);
    Json.require("2d".equals(access.path("projectType").asText()), "请在二维工程中配置数据集。");
  }

  static ObjectNode definition(JsonNode input) {
    Json.fields(input, "name", "dataSourceId", "arrayPath", "fields");
    String path = Json.text(input, "arrayPath", 1, 240);
    SourceClient.pathSyntax(path);
    ObjectNode result = Json.obj("name", Json.text(input, "name", 1, 60),
        "dataSourceId", Json.text(input, "dataSourceId", 1, 100), "arrayPath", path);
    var columns = input.path("fields");
    Json.require(columns.isArray() && !columns.isEmpty() && columns.size() <= 8, "数据集需要 1 至 8 列。");
    var fields = result.putArray("fields");
    Set<String> keys = new HashSet<>(), labels = new HashSet<>();
    for (var column : columns) {
      Json.fields(column, "key", "label", "type", "path");
      var key = Json.text(column, "key", 1, 32);
      var label = Json.text(column, "label", 1, 32);
      var type = Json.text(column, "type", 1, 7);
      var fieldPath = Json.text(column, "path", 1, 240);
      Json.require(KEY.matcher(key).matches() && keys.add(key), "字段标识必须唯一且以英文字母开头。");
      Json.require(labels.add(label), "列名不能重复。");
      Json.require(TYPES.contains(type), "字段类型仅支持文本、数值或布尔值。");
      SourceClient.pathSyntax(fieldPath);
      fields.add(Json.obj("key", key, "label", label, "type", type, "path", fieldPath));
    }
    return result;
  }

  private JsonNode source(Auth.User user, String project, String sourceId) {
    var rows = projects.db.queryForList("""
        SELECT (CASE WHEN needs_review THEN body || '{"needsReview":true}'::jsonb ELSE body END)::text
        FROM data_sources
        WHERE tenant_id=? AND project_id=? AND id=? AND body->>'sourceType' IN ('rest_polling','websocket')
        """, String.class, user.tenant(), project, sourceId);
    if (rows.isEmpty())
      throw new ApiException(400, "dataset_source_invalid", "请选择本工程已保存的 REST 或 WebSocket 数据源。");
    var saved = (ObjectNode) Json.parse(rows.getFirst());
    if ("websocket".equals(saved.path("sourceType").asText())) saved.put("id", sourceId);
    return saved;
  }

  static ObjectNode read(Projects p, Auth.User user, String project, String id) {
    var rows = p.db.query("""
        SELECT id,revision,body FROM project_datasets WHERE tenant_id=? AND project_id=? AND id=?
        """, ROW, user.tenant(), project, id);
    if (rows.isEmpty()) throw new ApiException(404, "dataset_not_found", "本工程中未找到该数据集。");
    return rows.getFirst();
  }

  // A data-table or chart carries one reference. Count only the current, saved canvas.
  private Map<String, Integer> usages(Auth.User user, String project) {
    Map<String, Integer> counts = new HashMap<>();
    projects.db.query("""
        SELECT split_part(body->'dataBindingRefs'->>0, ':', 2), count(*)
        FROM document_items WHERE tenant_id=? AND project_id=?
          AND body->'dataBindingRefs'->>0 LIKE 'dataset:%' GROUP BY 1
        """, rs -> { counts.put(rs.getString(1), rs.getInt(2)); }, user.tenant(), project);
    return counts;
  }

  @AuditRemark("查看数据集")
  @GetMapping
  ObjectNode list(@PathVariable String project, HttpServletRequest request) {
    var user = user(request, project, true);
    var rows = projects.db.query("""
        SELECT id,revision,body FROM project_datasets
        WHERE tenant_id=? AND project_id=? ORDER BY updated_at DESC,id
        """, ROW, user.tenant(), project);
    var counts = usages(user, project);
    for (var row : rows) row.put("usageCount", counts.getOrDefault(row.path("id").asText(), 0));
    return Json.obj("datasets", rows);
  }

  @AuditRemark("创建数据集")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  ObjectNode create(@PathVariable String project, @RequestBody ObjectNode input, HttpServletRequest r) {
    return save(user(r, project, true), project, null, 0, definition(input));
  }

  @AuditRemark("保存数据集")
  @PatchMapping("/{id}")
  ObjectNode update(@PathVariable String project, @PathVariable String id,
      @RequestBody ObjectNode input, HttpServletRequest r) {
    var user = user(r, project, true);
    long revision = Json.integer(input, "revision", 1, 9_007_199_254_740_990L);
    return save(user, project, id, revision, definition(input.deepCopy().without("revision")));
  }

  private static void checkRevision(JsonNode previous, long expected) {
    if (previous.path("revision").asLong() != expected)
      throw new ApiException(409, "revision_conflict", "数据集已被修改，请刷新后重试。");
  }

  static Map<String, String> fieldTypes(JsonNode dataset) {
    Map<String, String> types = new HashMap<>();
    for (var field : dataset.path("fields"))
      types.put(field.path("key").asText(), field.path("type").asText());
    return types;
  }

  ObjectNode save(Auth.User user, String project, String id, long revision, ObjectNode next) {
    return projects.tx.execute(status -> {
      projects.lock(user, project);
      checkAccess(user, project, true);
      int references = 0;
      if (id != null) {
        var previous = read(projects, user, project, id);
        checkRevision(previous, revision);
        references = usages(user, project).getOrDefault(id, 0);
        var before = fieldTypes(previous);
        var after = fieldTypes(next);
        if (!after.keySet().containsAll(before.keySet())) user.requireDelete();
        if (references > 0 && !after.entrySet().containsAll(before.entrySet()))
          throw new ApiException(409, "dataset_in_use", "已绑定的字段不能移除、更改标识或类型，请先解除引用并保存画布。");
      }
      String sourceId = next.path("dataSourceId").asText();
      source(user, project, sourceId);
      String record = id == null ? Json.id() : id;
      if (Boolean.TRUE.equals(projects.db.queryForObject("""
          SELECT EXISTS(SELECT 1 FROM project_datasets WHERE tenant_id=? AND project_id=?
              AND lower(body->>'name')=lower(?) AND id<>?)
          """, Boolean.class, user.tenant(), project, next.path("name").asText(), record)))
        throw new ApiException(409, "dataset_name_conflict", "本工程中已存在同名数据集。");
      if (id == null) {
        projects.db.update("""
            INSERT INTO project_datasets(id,tenant_id,project_id,source_id,body) VALUES(?,?,?,?,?::jsonb)
            """, record, user.tenant(), project, sourceId, next.toString());
      } else {
        projects.db.update("""
            UPDATE project_datasets SET source_id=?,body=?::jsonb,revision=revision+1,updated_at=now()
            WHERE tenant_id=? AND project_id=? AND id=?
            """, sourceId, next.toString(), user.tenant(), project, id);
      }
      projects.auth.audit(user, project, "dataset.save", Json.obj("id", record, "revision", revision + 1));
      return Json.obj("dataset", next.put("id", record).put("revision", revision + 1)
          .put("usageCount", references));
    });
  }

  @AuditRemark("删除数据集")
  @DeleteMapping("/{id}")
  ObjectNode delete(@PathVariable String project, @PathVariable String id,
      @RequestParam String revision, HttpServletRequest r) {
    var user = user(r, project, true);
    user.requireDelete();
    Json.require(revision.matches("[1-9][0-9]{0,15}"), "请提供有效的数据集版本。");
    return projects.tx.execute(status -> {
      projects.lock(user, project);
      checkAccess(user, project, true);
      checkRevision(read(projects, user, project, id), Long.parseLong(revision));
      if (usages(user, project).containsKey(id))
        throw new ApiException(409, "dataset_in_use", "请先解除所有组件引用并保存画布。");
      projects.db.update("DELETE FROM project_datasets WHERE tenant_id=? AND project_id=? AND id=?",
          user.tenant(), project, id);
      projects.auth.audit(user, project, "dataset.delete", Json.obj("id", id));
      return Json.obj("deleted", true);
    });
  }

  @AuditRemark("预览数据集")
  @PostMapping("/preview")
  ObjectNode preview(@PathVariable String project, @RequestBody ObjectNode input, HttpServletRequest r) {
    return sample(user(r, project, true), project, definition(input));
  }

  @AuditRemark("查询数据集")
  @PostMapping("/{id}/query")
  ObjectNode query(@PathVariable String project, @PathVariable String id, HttpServletRequest r) {
    var user = user(r, project, false);
    return sample(user, project, read(projects, user, project, id));
  }

  private ObjectNode sample(Auth.User user, String project, JsonNode dataset) {
    var src = source(user, project, dataset.path("dataSourceId").asText());
    if (src.path("needsReview").asBoolean()) throw DataConfiguration.reviewRequired();
    ObjectNode collected;
    try {
      collected = client.collect(user.tenant(), project, src);
    } catch (ApiException e) {
      // A reader may query the projected values, but never see the upstream URL or query string.
      throw new ApiException(e.status, e.code, "读取数据源失败，请检查连接和采集设置。");
    }
    return Json.obj("sample", projectRows(dataset, collected, SourceClient.intervalSeconds(src)));
  }

  static ObjectNode projectRows(JsonNode dataset, JsonNode collected, int interval) {
    var data = SourceClient.value(collected.path("payload"), dataset.path("arrayPath").asText());
    if (!data.isArray())
      throw new ApiException(422, "dataset_array_required", "所选路径未返回数组，请检查数据路径。");
    var result = Json.obj("collectedAt", collected.path("collectedAt"),
        "sourceTimestamp", collected.path("sourceTimestamp"), "totalRows", data.size(),
        "truncated", data.size() > MAX_ROWS, "intervalSeconds", interval);
    var columns = result.putArray("fields");
    for (var field : dataset.path("fields")) {
      ObjectNode column = ((ObjectNode) field).deepCopy();
      column.remove("path");
      columns.add(column);
    }
    var rows = result.putArray("rows");
    for (int i = 0; i < Math.min(MAX_ROWS, data.size()); i++) {
      var row = rows.addArray();
      for (var field : dataset.path("fields")) {
        var value = SourceClient.value(data.get(i), field.path("path").asText());
        String position = "第 " + (i + 1) + " 行「" + field.path("label").asText() + "」";
        if (value.isMissingNode())
          throw new ApiException(422, "dataset_field_missing", position + "字段不存在。");
        if (value.isTextual() && value.textValue().length() > 1024)
          throw new ApiException(422, "dataset_cell_too_long", position + "超过 1024 字符。");
        boolean matches = switch (field.path("type").asText()) {
          case "number" -> value.isNumber() && Double.isFinite(value.doubleValue());
          case "boolean" -> value.isBoolean();
          case "string" -> value.isTextual();
          default -> false;
        };
        if (!matches && !value.isNull())
          throw new ApiException(422, "dataset_type_mismatch", position + "与配置的字段类型不符。");
        row.add(value);
      }
    }
    return result;
  }

  // Called under the same project lock used by dataset update/delete.
  static boolean validateReference(Projects p, Auth.User user, String project, JsonNode node) {
    var refs = node.path("dataBindingRefs");
    boolean dataset = false;
    for (var ref : refs) if (ref.asText().startsWith("dataset:")) dataset = true;
    if (!dataset) return false;
    if (refs.size() != 1 || node.has("iotBinding") || node.has("stateBinding"))
      throw new ApiException(400, "dataset_invalid_binding", "数据集不能与其他数据绑定混用。");
    var parts = refs.get(0).asText().split(":", -1);
    if (parts.length < 2 || parts[1].isBlank())
      throw new ApiException(400, "dataset_invalid_binding", "请指定要引用的数据集。");
    var saved = read(p, user, project, parts[1]);
    validateColumns(node.path("type").asText(), parts, saved);
    return true;
  }

  static void validateColumns(String type, String[] parts, JsonNode saved) {
    var fields = fieldTypes(saved);
    if (type.equals("data-table") && parts.length == 2 && fields.size() >= 2) return;
    if (CHARTS.contains(type) && parts.length == 4 && !parts[2].equals(parts[3])
        && fields.containsKey(parts[2]) && "number".equals(fields.get(parts[3]))) return;
    throw new ApiException(400, "dataset_invalid_binding",
        "业务表格至少需要两列，图表需要不同的分类列和数值列。");
  }
}

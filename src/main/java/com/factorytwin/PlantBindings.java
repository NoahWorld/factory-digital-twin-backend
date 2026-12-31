package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

/** Rendering metadata belongs to one immutable import, independently of runs and their parameters. */
@RestController
@RequestMapping("/api/v1/plant-projects/{projectId}/versions/{version}/bindings")
class PlantBindings {
  private final PlantProjects projects;
  private final Auth auth;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;

  PlantBindings(PlantProjects projects, Auth auth, JdbcTemplate db, TransactionTemplate tx) {
    this.projects = projects;
    this.auth = auth;
    this.db = db;
    this.tx = tx;
  }

  private Map<String,Object> current(String projectId, String version, boolean withFrames) {
    Json.require(version.matches("[1-9][0-9]{0,8}"),"版本号无效。");
    var rows = db.queryForList("""
        SELECT v.id,v.status,coalesce(b.revision,0) AS revision,
        """ + (withFrames ? "v.frames::text AS frames,jsonb_array_length(b.bindings) AS previous_count" : "b.bindings::text AS bindings") + """
         FROM plant_versions v LEFT JOIN plant_version_bindings b ON b.version_id=v.id
         WHERE v.project_id=? AND v.version=?
        """,projectId,Integer.parseInt(version));
    if (rows.isEmpty()) throw PlantProjects.missing();
    var row = rows.getFirst();
    if (!"ready".equals(row.get("status")))
      throw new ApiException(409,"plant_version_not_ready","请先完成该版本的模型解析。");
    return row;
  }

  @AuditRemark("查看设备绑定")
  @GetMapping
  ObjectNode get(@PathVariable String projectId, @PathVariable String version, HttpServletRequest request) {
    projects.access(auth.require(request),projectId,false,false);
    var row = current(projectId,version,false);
    return Json.obj("revision",row.get("revision"),"bindings",row.get("bindings") == null
        ? Json.M.createArrayNode() : Json.parse((String)row.get("bindings")));
  }

  @AuditRemark("保存设备绑定")
  @PutMapping
  ObjectNode put(@PathVariable String projectId, @PathVariable String version,
      @RequestBody JsonNode body,HttpServletRequest request) {
    var user = auth.require(request);
    Json.fields(body,"revision","bindings");
    long revision = Json.integer(body,"revision",0,9_007_199_254_740_990L);
    var bindings = body.path("bindings");
    Json.require(bindings.isArray() && bindings.size() <= 128,"每个版本最多允许 128 项动态绑定。");
    return tx.execute(st -> {
      // The project lock also serializes first saves, when no binding row exists yet.
      projects.access(user,projectId,true,true);
      var row = current(projectId,version,true);
      if (((Number)row.get("revision")).longValue() != revision) throw stale();
      var normalized = validate(Json.parse((String)row.get("frames")),bindings);
      int changed = db.update("""
          INSERT INTO plant_version_bindings(version_id,revision,bindings) VALUES(?,?,?::jsonb)
          ON CONFLICT (version_id) DO UPDATE SET
            revision=excluded.revision, bindings=excluded.bindings, updated_at=now()
          WHERE plant_version_bindings.revision=?
          """,row.get("id"),revision+1,normalized.toString(),revision);
      if (changed != 1) throw stale();
      auth.audit(user,projectId,"plant.bindings",Json.obj(
          "version",Integer.parseInt(version),"revision",revision+1,"count",normalized.size(),
          "previousCount",row.get("previous_count")==null ? 0 : row.get("previous_count")));
      return Json.obj("revision",revision+1,"bindings",normalized);
    });
  }

  private static ApiException stale() {
    return new ApiException(409,"plant_bindings_conflict","动态绑定已更新，请重新加载后再保存。");
  }

  private static String text(JsonNode binding, String key, int max) {
    if (!binding.hasNonNull(key)) return "";
    String value = binding.get(key).textValue();
    Json.require(value != null && value.codePointCount(0,value.length()) <= max
        && value.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c)==Character.SURROGATE),
        key + " 应为不含控制字符的短文本。");
    return value;
  }

  private static final Set<String> SCALAR = Set.of("display","variable","chart","count","state","visible");
  private static final Set<String> DIRECT = Set.of("state","count","position","rotation","visible");

  private static ArrayNode validate(JsonNode frames, JsonNode bindings) {
    Map<String,Set<String>> objects = new HashMap<>();
    for (var frame : frames) {
      Set<String> ids = new HashSet<>();
      for (var object : frame.path("objects")) ids.add(object.path("id").textValue());
      objects.put(frame.path("id").textValue(),ids);
    }
    Set<List<String>> targets = new HashSet<>();
    var normalized = Json.M.createArrayNode();
    for (var binding : bindings) {
      Json.fields(binding,"frameId","sourceId","sourceKind","targetId","targetKind","label","unit");
      String frame = PlantRunSpec.identifier(binding,"frameId");
      String source = PlantRunSpec.identifier(binding,"sourceId"), target = PlantRunSpec.identifier(binding,"targetId");
      String from = PlantRunSpec.identifier(binding,"sourceKind"), to = PlantRunSpec.identifier(binding,"targetKind");
      var ids = objects.get(frame);
      Json.require(ids != null && ids.contains(source) && ids.contains(target),"绑定对象必须位于指定版本的同一框架内。");
      Json.require(targets.add(List.of(frame,target,to)),"同一目标的同类动态属性只能绑定一个来源。");
      String label = text(binding,"label",48), unit = text(binding,"unit",16);
      if ("display".equals(to)) {
        Json.require(SCALAR.contains(from),"看板仅支持数值、文本和布尔通道。");
      } else {
        Json.require(DIRECT.contains(to) && to.equals(from),"动态属性只能绑定到相同类型的目标。");
        Json.require(label.isEmpty() && unit.isEmpty(),"仅看板绑定支持标签和单位。");
      }
      normalized.add(((ObjectNode)binding).deepCopy().put("label",label).put("unit",unit));
    }
    return normalized;
  }
}

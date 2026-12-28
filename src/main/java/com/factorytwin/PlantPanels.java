package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/plant-panels")
class PlantPanels {
  private final PlantProjects projects;
  private final Auth auth;
  private final JdbcTemplate db;

  PlantPanels(PlantProjects projects, Auth auth, JdbcTemplate db) {
    this.projects = projects;
    this.auth = auth;
    this.db = db;
  }

  @GetMapping
  Object list(HttpServletRequest request) {
    var user = auth.require(request);
    PlantProjects.requireModule(user);
    var rows = db.query("""
        SELECT t.id,t.name,t.frame_id,t.animation,t.metric_id,t.metric_kind,
               p.id AS project,p.name AS source,v.version,r.id AS run_id
        FROM plant_panels t JOIN plant_runs r ON t.run_id=r.id
        JOIN plant_versions v ON r.version_id=v.id JOIN plant_projects p ON v.project_id=p.id
        LEFT JOIN plant_project_members m ON m.tenant_id=p.tenant_id AND m.project_id=p.id AND m.user_id=?
        WHERE p.tenant_id=? AND (? OR m.user_id IS NOT NULL) AND r.draft_until IS NULL AND r.status='ready'
        ORDER BY t.created_at DESC,t.id
        """, (rs,i)->Json.obj("id",rs.getString("id"),"name",rs.getString("name"),
        "projectId",rs.getString("project"),"source",rs.getString("source"),"version",rs.getInt("version"),
        "runId",rs.getString("run_id"),"frameId",rs.getString("frame_id"),"animation",rs.getBoolean("animation"),
        "metricId",rs.getString("metric_id"),"metricKind",rs.getString("metric_kind")),
        user.id(),user.tenant(),user.admin());
    return Json.obj("panels",rows);
  }

  @PostMapping
  @Transactional
  public Object create(@RequestBody JsonNode body,HttpServletRequest request) {
    var user=auth.require(request);
    String project=Json.text(body,"projectId",1,128);
    projects.access(user,project,true,true);
    String run=Json.text(body,"runId",1,128);
    String name=Json.text(body,"name",1,80).trim();
    String frame=Json.text(body,"frameId",1,128);
    Json.require(!name.isBlank() && body.path("animation").isBoolean(),"请填写面板名称并选择组件。");
    boolean animation=body.path("animation").asBoolean();
    String metric=body.path("metricId").asText("");
    String kind=body.path("metricKind").asText("");
    Json.require(metric.isEmpty() ? animation && kind.isEmpty() :
        metric.length()<=128 && Set.of("count","display","variable").contains(kind),"请选择有效指标。");
    var rows=db.queryForList("""
        SELECT r.result::text AS result FROM plant_runs r JOIN plant_versions v ON v.id=r.version_id
        WHERE r.id=? AND v.project_id=? AND r.status='ready' AND r.draft_until IS NULL
        AND EXISTS(SELECT 1 FROM jsonb_array_elements(v.frames::jsonb) f WHERE f->>'id'=?)
        FOR SHARE OF r
        """,run,project,frame);
    if(rows.isEmpty()) throw PlantProjects.missing();
    boolean found=false, matched=false;
    for(var scope:Json.parse((String)rows.getFirst().get("result")).path("scopes")) {
      if(frame.equals(scope.path("frameId").asText())) found=true;
      for(var c:scope.path("dynamics").path("channels")) {
        if (!frame.equals(c.path("frameId").asText())) continue;
        found=true;
        if(metric.equals(c.path("objectId").asText()) && kind.equals(c.path("kind").asText())
            && c.path("points").path(0).path(1).isNumber()) matched=true;
      }
    }
    Json.require(found && (metric.isEmpty() || matched),"所选记录中没有该框架或数值测点。");
    String id=UUID.randomUUID().toString();
    db.update("INSERT INTO plant_panels(id,run_id,name,frame_id,animation,metric_id,metric_kind) VALUES(?,?,?,?,?,?,?)",
        id,run,name,frame,animation,metric,kind);
    return Json.obj("id",id);
  }
}

package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashSet;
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
        SELECT t.id,t.name,t.frame_id,t.animation,t.charts,t.metric_id,t.metric_kind,
               p.id AS project,p.name AS source,v.version,r.id AS run_id
        FROM plant_panels t JOIN plant_runs r ON t.run_id=r.id
        JOIN plant_versions v ON r.version_id=v.id JOIN plant_projects p ON v.project_id=p.id
        LEFT JOIN plant_project_members m ON m.tenant_id=p.tenant_id AND m.project_id=p.id AND m.user_id=?
        WHERE p.tenant_id=? AND (? OR m.user_id IS NOT NULL) AND r.draft_until IS NULL AND r.status='ready'
        ORDER BY t.created_at DESC,t.id
        """, (rs,i)->Json.obj("id",rs.getString("id"),"name",rs.getString("name"),
        "projectId",rs.getString("project"),"source",rs.getString("source"),"version",rs.getInt("version"),
        "runId",rs.getString("run_id"),"frameId",rs.getString("frame_id"),"animation",rs.getBoolean("animation"),
        "metricId",rs.getString("metric_id"),"metricKind",rs.getString("metric_kind"),"charts",Json.parse(rs.getString("charts"))),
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
    var charts=body.path("charts");
    if(charts.isMissingNode()) {
      var legacy=Json.obj().putArray("charts");
      if(!body.path("metricId").asText().isEmpty()) legacy.add(Json.obj("type","line","title","",
          "metricId",body.path("metricId").asText(),"metricKind",body.path("metricKind").asText()));
      charts=legacy;
    }
    Json.require(charts.isArray() && charts.size()<=24 && (animation || !charts.isEmpty()),"请添加组件，每个面板最多 24 张图表。");
    var rows=db.queryForList("""
        SELECT r.result::text AS result FROM plant_runs r JOIN plant_versions v ON v.id=r.version_id
        WHERE r.id=? AND v.project_id=? AND r.status='ready' AND r.draft_until IS NULL
        AND EXISTS(SELECT 1 FROM jsonb_array_elements(v.frames::jsonb) f WHERE f->>'id'=?)
        FOR SHARE OF r
        """,run,project,frame);
    if(rows.isEmpty()) throw PlantProjects.missing();
    boolean found=false;
    record Point(String id,String kind) {}
    var available=new HashSet<Point>();
    for(var scope:Json.parse((String)rows.getFirst().get("result")).path("scopes")) {
      if(frame.equals(scope.path("frameId").asText())) found=true;
      for(var c:scope.path("dynamics").path("channels")) {
        if (!frame.equals(c.path("frameId").asText())) continue;
        found=true;
        String kind=c.path("kind").asText();
        if(kind.equals("state") ? c.path("points").path(0).path(0).asDouble(-1)==0 :
            c.path("points").path(0).path(1).isNumber())
          available.add(new Point(c.path("objectId").asText(),kind));
      }
    }
    Json.require(found,"所选记录中没有该框架。");
    String metric="",kind="";
    for(var chart:charts){
      String type=Json.text(chart,"type",1,16);
      String object=Json.text(chart,"metricId",1,128);
      String channel=Json.text(chart,"metricKind",1,16);
      Json.require(chart.size()==4 && chart.path("title").isTextual() && chart.path("title").asText().length()<=64,
          "图表配置或标题无效。");
      boolean state=Set.of("states","utilization").contains(type);
      Json.require((state ? channel.equals("state") : Set.of("line","bar","number").contains(type)
            && Set.of("count","display","variable").contains(channel))
          && available.contains(new Point(object,channel)), "图表类型和记录测点不匹配。");
      if(!state && metric.isEmpty()){metric=object;kind=channel;}
    }
    String id=UUID.randomUUID().toString();
    db.update("INSERT INTO plant_panels(id,run_id,name,frame_id,animation,metric_id,metric_kind,charts) VALUES(?,?,?,?,?,?,?,?::jsonb)",
        id,run,name,frame,animation,metric,kind,charts.toString());
    return Json.obj("id",id);
  }
}

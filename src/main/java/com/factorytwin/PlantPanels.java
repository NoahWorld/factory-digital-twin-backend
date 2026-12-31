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
  private final Contracts contracts;

  PlantPanels(PlantProjects projects, Auth auth, JdbcTemplate db, Contracts contracts) {
    this.contracts = contracts;
    this.projects = projects;
    this.auth = auth;
    this.db = db;
  }

  @AuditRemark("查看仿真面板")
  @GetMapping
  Object list(HttpServletRequest request) {
    var user = auth.require(request);
    PlantProjects.requireModule(user);
    var rows = db.query("""
        SELECT t.id,t.name,t.frame_id,t.animation,t.charts,t.metric_id,t.metric_kind,
               p.id AS project,p.name AS source,v.version,r.id AS run_id,m.role,coalesce(r.display_name,'') AS run_name,r.seconds,
               row_number() OVER (PARTITION BY p.id ORDER BY t.created_at DESC,t.id) AS position
        FROM plant_panels t JOIN plant_runs r ON t.run_id=r.id
        JOIN plant_versions v ON r.version_id=v.id JOIN plant_projects p ON v.project_id=p.id
        LEFT JOIN plant_project_members m ON m.tenant_id=p.tenant_id AND m.project_id=p.id AND m.user_id=?
        WHERE p.tenant_id=? AND (? OR m.user_id IS NOT NULL) AND r.draft_until IS NULL AND r.status='ready'
        ORDER BY t.created_at DESC,t.id
        """, (rs,i)->Json.obj("id",rs.getString("id"),"name",rs.getString("name"),
        "legacy",rs.getInt("position")>1,"runName",rs.getString("run_name"),"seconds",rs.getInt("seconds"),
        "canEdit",rs.getInt("position")==1 && (user.admin() || Set.of("owner","editor").contains(user.projectRole(rs.getString("role")))),
        "canDelete",user.canDelete() && (user.admin() || Set.of("owner","editor").contains(user.projectRole(rs.getString("role")))),
        "projectId",rs.getString("project"),"source",rs.getString("source"),"version",rs.getInt("version"),
        "runId",rs.getString("run_id"),"frameId",rs.getString("frame_id"),"animation",rs.getBoolean("animation"),
        "metricId",rs.getString("metric_id"),"metricKind",rs.getString("metric_kind"),"charts",Json.parse(rs.getString("charts"))),
        user.id(),user.tenant(),user.admin());
    return Json.obj("panels",rows);
  }

  @AuditRemark("删除仿真面板")
  @DeleteMapping("/{id}")
  @Transactional
  public Object remove(@PathVariable String id, HttpServletRequest request) {
    var user = auth.require(request);
    user.requireDelete();
    PlantProjects.requireModule(user);
    var sources = db.queryForList("""
        SELECT p.id FROM plant_panels t JOIN plant_runs r ON r.id=t.run_id
        JOIN plant_versions v ON v.id=r.version_id JOIN plant_projects p ON p.id=v.project_id
        WHERE t.id=? AND p.tenant_id=?
        """,String.class,id,user.tenant());
    if (sources.isEmpty()) throw missingPanel();
    String project = sources.getFirst();
    projects.access(user,project,true,true);
    // Serialize with canvas bindings before checking the latest committed references.
    if (db.queryForList("SELECT id FROM plant_panels WHERE id=? FOR UPDATE",String.class,id).isEmpty())
      throw missingPanel();
    if (Boolean.TRUE.equals(db.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM document_items WHERE tenant_id=?
          AND body->>'type'='plant-panel' AND body->'props'->>'panelId'=?)
        """,Boolean.class,user.tenant(),id)))
      throw new ApiException(409,"plant_panel_in_use","请先在引用此面板的 2D 看板中移除面板绑定并保存画布。");
    if (db.update("DELETE FROM plant_panels WHERE id=?",id)!=1) throw missingPanel();
    auth.audit(user,project,"plant.panel.delete",Json.obj("panelId",id));
    return Json.obj("id",id,"deleted",true);
  }

  private static ApiException missingPanel() {
    return new ApiException(404,"plant_panel_missing","SMT 面板不存在或已删除。");
  }

  static void lockBinding(JdbcTemplate db, String tenant, String panel) {
    if (panel.isEmpty()) return;
    if (db.queryForList("""
        SELECT t.id FROM plant_panels t JOIN plant_runs r ON r.id=t.run_id
        JOIN plant_versions v ON v.id=r.version_id JOIN plant_projects p ON p.id=v.project_id
        WHERE t.id=? AND p.tenant_id=? FOR KEY SHARE OF t
        """,String.class,panel,tenant).isEmpty())
      throw missingPanel();
  }

  @AuditRemark("创建仿真面板")
  @PostMapping
  @Transactional
  public Object create(@RequestBody JsonNode body,HttpServletRequest request) {
    return save(null,body,request);
  }

  @AuditRemark("修改仿真面板")
  @PatchMapping("/{id}")
  @Transactional
  public Object update(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest request) {
    return save(id,body,request);
  }

  private Object save(String existing,JsonNode body,HttpServletRequest request) {
    var user=auth.require(request);
    String project=Json.text(body,"projectId",1,128);
    // Serialize creation and updates for the whole line, including across model versions.
    projects.access(user,project,true,true);
    String run=Json.text(body,"runId",1,128);
    String name=Json.text(body,"name",1,120);
    Json.require(!name.isBlank(),"请输入面板名称。");
    String frame=Json.text(body,"frameId",1,128);
    Json.require(body.path("animation").isBoolean(),"请选择是否添加实体播放组件。");
    boolean animation=body.path("animation").asBoolean();
    var charts=body.path("charts");
    if(charts.isMissingNode()) {
      var legacy=Json.obj().putArray("charts");
      if(!body.path("metricId").asText().isEmpty()) legacy.add(Json.obj("type","line","title","",
          "metricId",body.path("metricId").asText(),"metricKind",body.path("metricKind").asText()));
      charts=legacy;
    }
    Json.require(charts.isArray() && charts.size()<=24,"每个面板最多 24 张图表。");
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
    var slots=new HashSet<Integer>();
    for(var chart:charts){
      int slot=chart.has("slot")?(int)Json.integer(chart,"slot",0,23):slots.size();
      Json.require(slots.add(slot),"组件编号重复。");
      String type=Json.text(chart,"type",1,16);
      String object=Json.text(chart,"metricId",1,128);
      String channel=Json.text(chart,"metricKind",1,16);
      Json.fields(chart,"type","title","metricId","metricKind","stat","style","slot");
      if (chart.has("style")) contracts.validate("PlantChartStyle",chart.get("style"));
      Json.require(chart.path("title").isTextual() && chart.path("title").asText().length()<=64,
          "图表配置或标题无效。");
      boolean ring=Set.of("states","utilization").contains(type);
      boolean numeric=Set.of("line","bar","number").contains(type);
      String stat=chart.has("stat")?Json.text(chart,"stat",1,16):"raw";
      boolean valid=channel.equals("state")
          ? (ring && stat.equals("raw")) || (numeric && Set.of("working","blocked","idle","failed","occupied","setup","paused").contains(stat))
          : numeric && Set.of("count","display","variable").contains(channel)
              && Set.of("raw","peak","low","change").contains(stat);
      Json.require(valid && available.contains(new Point(object,channel)), "图表类型和记录测点不匹配。");
      if(!channel.equals("state") && metric.isEmpty()){metric=object;kind=channel;}
    }
    var current=db.queryForList("""
        SELECT t.id FROM plant_panels t JOIN plant_runs r ON t.run_id=r.id
        JOIN plant_versions v ON r.version_id=v.id WHERE v.project_id=?
        AND r.draft_until IS NULL AND r.status='ready'
        ORDER BY t.created_at DESC,t.id LIMIT 1
        """,String.class,project);
    if(existing==null&&!current.isEmpty())
      throw new ApiException(409,"plant_panel_exists","这条产线已有面板，请刷新并打开已有面板。");
    if(existing!=null){
      if(current.isEmpty()||!existing.equals(current.getFirst()))throw missingPanel();
      // Each line keeps one recording/frame. Compare the last loaded snapshot so an
      // edit in another tab cannot silently overwrite newly added components.
      var previous=body.path("previous");
      Json.require(previous.path("charts").isArray() && previous.path("animation").isBoolean(),"缺少该产线的原始组件配置。");
      var stored=db.queryForList("""
          SELECT animation,charts::text AS charts FROM plant_panels
          WHERE id=? AND run_id=? AND frame_id=? AND name=? AND animation=? AND charts=?::jsonb
          FOR UPDATE
          """,existing,run,frame,previous.path("name").asText(),previous.path("animation").asBoolean(),
          previous.path("charts").toString());
      if(stored.isEmpty())throw new ApiException(409,"plant_panel_stale","面板已更改，请重新打开。");
      var old=Json.parse(stored.getFirst().get("charts").toString());
      var removed=new HashSet<Integer>();
      for(int i=0;i<old.size();i++){
        int slot=old.get(i).path("slot").asInt(i);
        if(!slots.contains(slot))removed.add(slot);
      }
      boolean removeAnimation=!animation && Boolean.TRUE.equals(stored.getFirst().get("animation"));
      if(!removed.isEmpty()||removeAnimation){
        user.requireDelete();
        var references=db.queryForList("""
            SELECT child.body->'props'->>'part' AS part,child.body->'props'->>'chartIndex' AS idx
            FROM document_items parent JOIN document_items child
              ON child.tenant_id=parent.tenant_id AND child.project_id=parent.project_id
              AND child.body->'props'->>'ownerId'=parent.id
            WHERE parent.tenant_id=? AND parent.body->>'type'='plant-panel'
              AND parent.body->'props'->>'panelId'=? AND child.body->>'type'='plant-panel'
            """,user.tenant(),existing);
        for(var ref:references){
          var part=ref.get("part");
          int index=ref.get("idx")==null?0:new java.math.BigDecimal(ref.get("idx").toString()).intValueExact();
          if(("animation".equals(part)&&removeAnimation)||("trend".equals(part)&&removed.contains(index)))
            throw new ApiException(409,"plant_chart_in_use","请先在 2D 看板移除该组件并保存。");
        }
      }
      db.update("""
          UPDATE plant_panels SET name=?,animation=?,metric_id=?,metric_kind=?,charts=?::jsonb WHERE id=?
          """,name,animation,metric,kind,charts.toString(),existing);
      auth.audit(user,project,"plant.panel.update",Json.obj("panelId",existing));
      return Json.obj("id",existing);
    }
    String id=UUID.randomUUID().toString();
    db.update("INSERT INTO plant_panels(id,run_id,name,frame_id,animation,metric_id,metric_kind,charts) VALUES(?,?,?,?,?,?,?,?::jsonb)",
        id,run,name,frame,animation,metric,kind,charts.toString());
    return Json.obj("id",id,"canDelete",user.canDelete());
  }
}

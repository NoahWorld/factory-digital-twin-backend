package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

/** Run configurations and results are immutable snapshots, scoped to a single project version. */
@RestController
@RequestMapping("/api/v1/plant-projects/{project}/runs")
class PlantRuns {
  private final PlantProjects projects;
  private final Auth auth;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private static final String COLUMNS = """
      SELECT v.project_id,v.version,r.id,r.display_name,r.record_revision,r.draft_until,r.frame_id,r.seconds,r.changes,r.live,r.live_speed,r.live_paused,r.clock_revision,r.clock_applied,r.status,r.stage,r.message,r.created_at
      """;
  private static final String FROM = """
      FROM plant_runs r JOIN plant_versions v ON v.id=r.version_id WHERE v.project_id=?
      """;

  PlantRuns(PlantProjects projects, Auth auth, JdbcTemplate db, TransactionTemplate tx) {
    this.projects = projects;
    this.auth = auth;
    this.db = db;
    this.tx = tx;
  }

  private ObjectNode run(Map<String,Object> row) {
    var out = Json.obj("id", row.get("id"), "projectId", row.get("project_id"), "version", row.get("version"),
        "frameId", row.get("frame_id"), "seconds", row.get("seconds"), "status", row.get("status"),
        "live", Boolean.TRUE.equals(row.get("live")),
        "stage", row.get("stage"), "message", row.get("message"), "createdAt", Json.timestamp(row.get("created_at")));
    if (row.get("display_name") instanceof String name) out.put("name",name);
    out.put("revision",((Number)row.getOrDefault("record_revision",1)).longValue());
    if ("ready".equals(row.get("status"))) {
      out.put("saved",row.get("draft_until") == null);
      if (row.get("draft_until") != null) out.put("draftUntil",Json.timestamp(row.get("draft_until")));
    }
    if (out.path("live").asBoolean()) {
      out.put("speed", ((Number)row.getOrDefault("live_speed",1)).doubleValue());
      out.put("paused", Boolean.TRUE.equals(row.get("live_paused")));
      out.put("clockRevision", (int)row.getOrDefault("clock_revision",0));
      out.put("clockApplied", (int)row.getOrDefault("clock_applied",-1));
    }
    out.set("changes", Json.parse(row.get("changes").toString()));
    if (row.get("result") != null) out.set("result", Json.parse(row.get("result").toString()));
    return out;
  }

  private ObjectNode detail(String project, String id) {
    var rows = db.queryForList(COLUMNS + ",r.result " + FROM + " AND r.id=? AND (r.draft_until IS NULL OR r.draft_until>now())",project,id);
    if (rows.isEmpty()) throw PlantProjects.missing();
    var out = Json.obj();
    out.set("run",run(rows.getFirst()));
    return out;
  }

  @AuditRemark("查看计算记录列表")
  @GetMapping
  Object list(@PathVariable String project, @RequestParam(required=false) String version,
      @RequestParam(defaultValue="false") boolean includeDrafts, HttpServletRequest request) {
    projects.access(auth.require(request), project, false, false);
    if (version != null) Json.require(version.matches("[1-9][0-9]{0,8}"), "版本号无效。");
    var rows = db.queryForList(COLUMNS + FROM + """
        AND (r.draft_until IS NULL OR (? AND r.status='ready' AND r.draft_until>now()))
        AND (? OR v.version::text=?) ORDER BY r.created_at DESC,r.id DESC LIMIT 100
        """, project, includeDrafts, version == null, version);
    return Json.obj("runs",rows.stream().map(this::run).toList());
  }

  @AuditRemark("查看计算记录详情")
  @GetMapping("/{id}")
  Object get(@PathVariable String project, @PathVariable String id, HttpServletRequest request) {
    projects.access(auth.require(request), project, false, false);
    return detail(project,id);
  }

  private record RunInput(int version, String frameId, int seconds, JsonNode changes, boolean live, double speed) {}

  private static double speed(JsonNode body) {
    var value = body.path("speed");
    Json.require(value.isNumber() && Set.of(0.5,1d,2d,4d,8d,16d,60d,240d).contains(value.doubleValue()), "不支持该实时倍速。");
    return value.doubleValue();
  }

  private static RunInput parse(JsonNode body) {
    Json.fields(body,"version","frameId","seconds","changes","live","speed");
    Json.require(!body.has("speed") || body.path("live").asBoolean(false), "仅实时计算可指定倍速。");
    Json.require(!body.has("live") || body.path("live").isBoolean(), "实时预览开关必须为布尔值。");
    int version = (int)Json.integer(body,"version",1,Integer.MAX_VALUE);
    int seconds = (int)Json.integer(body,"seconds",1,86400);
    String selected = PlantRunSpec.identifier(body,"frameId");
    var changes = body.path("changes");
    return new RunInput(version, selected, seconds, changes, body.path("live").asBoolean(false), body.has("speed") ? speed(body) : 1d);
  }

  // Each change has a unique (frameId, objectId, key). Mutual JSONB containment
  // compares the exact set regardless of edit order or numeric spelling.
  // Live preview only changes how samples are delivered, not the simulated configuration.
  @AuditRemark("匹配已有仿真结果")
  @PostMapping("/match")
  Object match(@PathVariable String project, @RequestBody JsonNode body, HttpServletRequest request) {
    projects.access(auth.require(request), project, false, false);
    var input = parse(body);
    PlantRunSpec.checkChangeShape(input.changes());
    String changes = input.changes().toString();
    var rows = db.queryForList(COLUMNS + ",r.result " + FROM + """
        AND r.draft_until IS NULL AND v.version=? AND r.frame_id=? AND r.seconds=?
        AND r.changes @> ?::jsonb AND r.changes <@ ?::jsonb
        ORDER BY r.created_at DESC,r.id DESC LIMIT 1
        """, project, input.version(), input.frameId(), input.seconds(), changes, changes);
    var out = Json.obj();
    if (rows.isEmpty()) out.putNull("run");
    else out.set("run",run(rows.getFirst()));
    return out;
  }

  // Worker output is a temporary preview until an editor explicitly keeps it.
  // The result itself never makes a round trip through the client on save.
  @AuditRemark("保存计算记录")
  @PostMapping("/{id}/save")
  Object save(@PathVariable String project, @PathVariable String id, HttpServletRequest request) {
    var user = auth.require(request);
    return tx.execute(st -> {
      projects.access(user, project, true, true);
      int changed = db.update("""
          UPDATE plant_runs r SET draft_until=NULL
          FROM plant_versions v WHERE v.id=r.version_id AND v.project_id=? AND r.id=?
            AND r.status='ready' AND r.draft_until>clock_timestamp()
          """,project,id);
      if (changed == 1) auth.audit(user,project,"plant.run.save",Json.obj("runId",id));
      else if (!Boolean.TRUE.equals(db.queryForObject("""
          SELECT EXISTS(SELECT 1 FROM plant_runs r JOIN plant_versions v ON v.id=r.version_id
            WHERE v.project_id=? AND r.id=? AND r.status='ready' AND r.draft_until IS NULL)
          """,Boolean.class,project,id)))
        throw new ApiException(409,"plant_result_unavailable","结果尚未完成或已过期，无法保存。");
      return Json.obj("id",id,"saved",true);
    });
  }

  @Scheduled(fixedDelay = 600000)
  void expireDrafts() {
    db.update("DELETE FROM plant_runs WHERE draft_until<=now()");
  }

  private static ApiException staleRecord() {
    return new ApiException(409,"plant_record_changed","记录仍在计算、已变更或已删除，请刷新后重试。");
  }

  @AuditRemark("修改计算记录名称")
  @PutMapping("/{id}/name")
  Object rename(@PathVariable String project, @PathVariable String id, @RequestBody JsonNode body,
                HttpServletRequest request) {
    var user = auth.require(request);
    Json.fields(body,"name","revision");
    long revision = Json.integer(body,"revision",1,9_007_199_254_740_990L);
    String name = Json.text(body,"name",1,64).strip();
    Json.require(!name.isBlank() && name.codePoints().noneMatch(c -> Character.isISOControl(c)
        || Character.getType(c) == Character.SURROGATE), "请填写有效的记录名称。");
    return tx.execute(st -> {
      projects.access(user,project,true,true);
      var old = db.queryForList("""
          SELECT r.display_name FROM plant_runs r JOIN plant_versions v ON v.id=r.version_id
          WHERE r.id=? AND v.project_id=? FOR UPDATE OF r
          """,String.class,id,project);
      int changed = db.update("""
          UPDATE plant_runs r SET display_name=?,record_revision=record_revision+1
          FROM plant_versions v WHERE v.id=r.version_id AND v.project_id=? AND r.id=?
            AND r.status IN ('ready','failed') AND r.record_revision=?
            AND (r.draft_until IS NULL OR r.draft_until>clock_timestamp())
          """, name,project,id,revision);
      if (changed != 1) throw staleRecord();
      auth.audit(user,project,"plant.run.rename",Json.obj("runId",id,"previousName",old.getFirst(),"name",name,"revision",revision+1));
      return Json.obj("id",id,"name",name,"revision",revision+1);
    });
  }

  @AuditRemark("删除计算记录")
  @DeleteMapping("/{id}")
  Object remove(@PathVariable String project, @PathVariable String id, @RequestParam long revision,
                HttpServletRequest request) {
    var user = auth.require(request);
    user.requireDelete();
    Json.require(revision>0,"记录修订号无效。");
    return tx.execute(st -> {
      projects.access(user,project,true,true);
      int changed = db.update("""
          DELETE FROM plant_runs r USING plant_versions v
          WHERE v.id=r.version_id AND v.project_id=? AND r.id=? AND r.record_revision=?
            AND r.status IN ('ready','failed') AND jsonb_array_length(r.changes)>0
          """,project,id,revision);
      if (changed != 1) {
        if (Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM plant_runs r JOIN plant_versions v ON v.id=r.version_id
              WHERE v.project_id=? AND r.id=? AND r.changes='[]'::jsonb)
            """,Boolean.class,project,id)))
          throw new ApiException(409,"plant_baseline_protected","基线记录不可删除。");
        throw staleRecord();
      }
      auth.audit(user,project,"plant.run.delete",Json.obj("runId",id,"revision",revision));
      return Json.obj("id",id,"deleted",true);
    });
  }

  @AuditRemark("调整仿真时钟")
  @PostMapping("/{id}/clock")
  Object clock(@PathVariable String project, @PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    var user = auth.require(request);
    Json.fields(body,"speed","paused","revision");
    double rate = speed(body);
    Json.require(body.path("paused").isBoolean(), "暂停状态必须为布尔值。");
    int revision = (int)Json.integer(body,"revision",0,Integer.MAX_VALUE-1);
    return tx.execute(st -> {
      projects.access(user, project, true, true);
      int changed = db.update("""
          UPDATE plant_runs r SET live_speed=?,live_paused=?,clock_revision=clock_revision+1
          FROM plant_versions v WHERE v.id=r.version_id AND v.project_id=? AND r.id=?
            AND r.live AND r.status IN ('queued','processing') AND r.clock_revision=?
          """, rate, body.path("paused").booleanValue(), project, id, revision);
      if (changed != 1) throw new ApiException(409,"plant_clock_changed","任务或实时控制状态已变化，请刷新后重试。");
      return detail(project,id);
    });
  }

  @AuditRemark("取消仿真计算")
  @PostMapping("/{id}/cancel")
  Object cancel(@PathVariable String project, @PathVariable String id, HttpServletRequest request) {
    var user = auth.require(request);
    return tx.execute(st -> {
      projects.access(user, project, true, true);
      // Completion and cancellation compete for one pending row. Revoking the
      // lease also fences late heartbeats, live frames, failures and results.
      int changed = db.update("""
          UPDATE plant_runs r SET status='failed',stage='cancelled',message='实时计算已停止',
            lease_owner=NULL,lease_until=NULL
          FROM plant_versions v WHERE v.id=r.version_id AND v.project_id=? AND r.id=?
            AND r.live AND r.status IN ('queued','processing')
          """, project, id);
      if (changed == 1) auth.audit(user, project, "plant.run.cancel", Json.obj("runId",id));
      // Idempotent retries and a concurrent completion return the actual terminal state.
      var response = detail(project, id);
      if (!response.path("run").path("live").asBoolean())
        throw new ApiException(409,"plant_not_live","只能停止实时计算任务。");
      return response;
    });
  }

  @AuditRemark("提交仿真计算")
  @PostMapping
  @ResponseStatus(HttpStatus.ACCEPTED)
  Object create(@PathVariable String project, @RequestBody JsonNode body, HttpServletRequest request) {
    var user = auth.require(request);
    var input = parse(body);
    int version = input.version(), seconds = input.seconds();
    String selected = input.frameId();
    var changes = input.changes();
    return tx.execute(st -> {
      projects.access(user, project, true, true);
      var versions = db.queryForList("SELECT id,status,frames::text FROM plant_versions WHERE project_id=? AND version=?",
          project,version);
      if (versions.isEmpty()) throw PlantProjects.missing();
      var row = versions.getFirst();
      if (!"ready".equals(row.get("status")))
        throw new ApiException(409,"plant_version_not_ready","请先完成该版本的模型解析。");
      var spec = new PlantRunSpec(Json.parse((String)row.get("frames")));
      spec.checkChanges(selected,changes);
      projects.reserve(user);
      String id = "run-" + Json.id();
      db.update("INSERT INTO plant_runs(id,version_id,frame_id,seconds,changes,live,stage,live_speed) VALUES(?,?,?,?,?::jsonb,?,?,?)",
          id, row.get("id"), selected, seconds, changes.toString(), input.live(), projects.queue.stage, input.speed());
      auth.audit(user, project, "plant.run", Json.obj("runId",id,"version",version,"frameId",selected,"live",input.live(),
          "seconds",seconds,"parameters",spec.parameterAudit(changes)));
      return detail(project,id);
    });
  }
}

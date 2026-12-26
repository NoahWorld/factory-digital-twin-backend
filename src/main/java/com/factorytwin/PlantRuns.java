package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.http.HttpStatus;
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
      SELECT v.project_id,v.version,r.id,r.frame_id,r.seconds,r.changes,r.live,r.status,r.stage,r.message,r.created_at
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
    out.set("changes", Json.parse(row.get("changes").toString()));
    if (row.get("result") != null) out.set("result", Json.parse(row.get("result").toString()));
    return out;
  }

  private ObjectNode detail(String project, String id) {
    var rows = db.queryForList(COLUMNS + ",r.result " + FROM + " AND r.id=?",project,id);
    if (rows.isEmpty()) throw PlantProjects.missing();
    var out = Json.obj();
    out.set("run",run(rows.getFirst()));
    return out;
  }

  @GetMapping
  Object list(@PathVariable String project, @RequestParam(required=false) String version, HttpServletRequest request) {
    projects.access(auth.require(request), project, false, false);
    if (version != null) Json.require(version.matches("[1-9][0-9]{0,8}"), "版本号无效。");
    var rows = db.queryForList(COLUMNS + FROM + """
        AND (? OR v.version::text=?) ORDER BY r.created_at DESC,r.id DESC LIMIT 100
        """, project, version == null, version);
    return Json.obj("runs",rows.stream().map(this::run).toList());
  }

  @GetMapping("/{id}")
  Object get(@PathVariable String project, @PathVariable String id, HttpServletRequest request) {
    projects.access(auth.require(request), project, false, false);
    return detail(project,id);
  }

  private record RunInput(int version, String frameId, int seconds, JsonNode changes, boolean live) {}

  private static RunInput parse(JsonNode body) {
    Json.fields(body,"version","frameId","seconds","changes","live");
    Json.require(!body.has("live") || body.path("live").isBoolean(), "实时预览开关必须为布尔值。");
    int version = (int)Json.integer(body,"version",1,Integer.MAX_VALUE);
    int seconds = (int)Json.integer(body,"seconds",1,86400);
    String selected = PlantRunSpec.identifier(body,"frameId");
    var changes = body.path("changes");
    return new RunInput(version, selected, seconds, changes, body.path("live").asBoolean(false));
  }

  // Each change has a unique (frameId, objectId, key). Mutual JSONB containment
  // compares the exact set regardless of edit order or numeric spelling.
  // Live preview only changes how samples are delivered, not the simulated configuration.
  @PostMapping("/match")
  Object match(@PathVariable String project, @RequestBody JsonNode body, HttpServletRequest request) {
    projects.access(auth.require(request), project, false, false);
    var input = parse(body);
    PlantRunSpec.checkChangeShape(input.changes());
    String changes = input.changes().toString();
    var rows = db.queryForList(COLUMNS + ",r.result " + FROM + """
        AND v.version=? AND r.frame_id=? AND r.seconds=?
        AND r.changes @> ?::jsonb AND r.changes <@ ?::jsonb
        ORDER BY r.created_at DESC,r.id DESC LIMIT 1
        """, project, input.version(), input.frameId(), input.seconds(), changes, changes);
    var out = Json.obj();
    if (rows.isEmpty()) out.putNull("run");
    else out.set("run",run(rows.getFirst()));
    return out;
  }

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
      new PlantRunSpec(Json.parse((String)row.get("frames"))).checkChanges(selected, changes);
      projects.reserve(user);
      String id = "run-" + Json.id();
      db.update("INSERT INTO plant_runs(id,version_id,frame_id,seconds,changes,live,stage) VALUES(?,?,?,?,?::jsonb,?,?)",
          id, row.get("id"), selected, seconds, changes.toString(), input.live(), projects.queue.stage);
      auth.audit(user, project, "plant.run", Json.obj("runId",id,"version",version,"frameId",selected,"live",input.live()));
      return detail(project,id);
    });
  }
}

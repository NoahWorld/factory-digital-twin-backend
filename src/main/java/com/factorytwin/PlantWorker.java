package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

/** A dedicated machine-to-machine API. No user credentials, local paths or commands in payloads. */
@RestController
@RequestMapping("/api/v1/plant-worker")
class PlantWorker {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final PlantFiles files;
  private final PlantLive live;
  private final byte[] token;
  private final PlantQueue queue;
  private static final Map<String,String> STAGES = Map.of(
      "simulating", "正在计算仿真结果",
      "reading", "正在读取 Plant 框架与设备参数",
      "converting", "正在转换三维模型",
      "uploading", "正在保存预览模型");

  PlantWorker(JdbcTemplate db, TransactionTemplate tx, PlantFiles files, PlantLive live,
              String token, String mode) {
    this(db, tx, files, live, token, new PlantQueue(mode, ""));
  }

  @org.springframework.beans.factory.annotation.Autowired
  PlantWorker(JdbcTemplate db, TransactionTemplate tx, PlantFiles files, PlantLive live,
              @Value("${TWIN_PLANT_WORKER_TOKEN:}") String token, PlantQueue queue) {
    this.db = db;
    this.tx = tx;
    this.files = files;
    this.live = live;
    this.token = token.getBytes(StandardCharsets.UTF_8);
    this.queue = queue;
  }

  @ModelAttribute
  void authenticate(HttpServletRequest request) {
    if (token.length < 32) throw new ApiException(503, "plant_worker_disabled", "Plant 解析节点未配置。");
    String key = request.getHeader("X-Plant-Worker");
    if (key == null || !MessageDigest.isEqual(token, key.getBytes(StandardCharsets.UTF_8)))
      throw new ApiException(403, "plant_worker_denied", "Plant 节点验证失败。");
  }

  static ApiException expired() {
    return new ApiException(409, "plant_lease_expired", "当前任务已过期或已删除，请停止处理。");
  }

  @Scheduled(fixedDelay = 30000)
  void recover() {
    if (!queue.sharedApi) return;
    tx.executeWithoutResult(st -> {
      for (String table : List.of("plant_versions", "plant_runs")) {
        var ids = db.queryForList("""
            UPDATE %s SET lease_owner=NULL,lease_until=NULL,
              status=CASE WHEN attempts>=3 THEN 'failed' ELSE 'queued' END,
              stage=CASE WHEN attempts>=3 THEN 'failed' ELSE 'queued' END,
              message=CASE WHEN attempts>=3 THEN 'Plant 节点多次中断，请检查节点后重试。' ELSE 'Plant 节点中断，等待重新领取。' END
            WHERE status='processing' AND lease_until<now() RETURNING id
            """.formatted(table), String.class);
        if ("plant_versions".equals(table)) {
          for (String id : ids) db.update("DELETE FROM plant_frame_models WHERE version_id=?", id);
        }
      }
    });
  }

  @AuditRemark("领取计算任务")
  @PostMapping("/claim")
  Object claim(@RequestBody(required=false) JsonNode body) {
    String lease = Json.id();
    if (body != null) {
      Json.fields(body, "runs");
      Json.require(!body.has("runs") || body.path("runs").isBoolean(), "节点能力标记无效。");
    }
    // V12 nodes cannot populate the controller/editability flags required by new projects.
    if (body == null || !body.path("runs").asBoolean(false)) return Json.obj("job", null);
    var claimed = claimRun(lease);
    if (claimed != null) return Json.obj("job", claimed);
    var jobs = db.queryForList("""
        UPDATE plant_versions SET status='processing',stage='reading',message=?,
          lease_owner=?,lease_until=now()+interval '2 minutes',attempts=attempts+1
        WHERE id=(SELECT id FROM plant_versions WHERE status='queued' AND stage=?
          ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED)
        RETURNING id,source_bytes
        """, STAGES.get("reading"), lease, queue.stage);
    if (jobs.isEmpty()) return Json.obj("job", null);
    var job = jobs.getFirst();
    return Json.obj("job", Json.obj("id", job.get("id"), "lease", lease, "bytes", job.get("source_bytes"),
        "acceptsTopology", true, "acceptsLabels", true, "acceptsOrders", true));
  }

  // Prefer whichever queue has waited longer.
  private JsonNode claimRun(String lease) {
    var rows = db.queryForList("""
        WITH claimed AS (
          UPDATE plant_runs SET status='processing',stage='reading',clock_applied=-1,message=?,
            lease_owner=?,lease_until=now()+interval '2 minutes',attempts=attempts+1
          WHERE id=(SELECT id FROM plant_runs r WHERE status='queued' AND r.stage=?
            AND NOT EXISTS (SELECT 1 FROM plant_versions v WHERE v.status='queued' AND v.stage=? AND v.created_at<r.created_at)
            ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED)
          RETURNING id,version_id,frame_id,seconds,changes,live
        )
        SELECT r.*,v.source_bytes,v.frames FROM claimed r JOIN plant_versions v ON v.id=r.version_id
        """, STAGES.get("reading"), lease, queue.stage, queue.stage);
    if (rows.isEmpty()) return null;
    var row = rows.getFirst();
    // Only the original identity and parameters are used for simulation.
    var frames = Json.parse(row.get("frames").toString());
    for (var frame : frames) {
      ((ObjectNode)frame).remove("topology");
      for (var node : frame.path("objects")) ((ObjectNode)node).remove("label");
    }
    return Json.obj("kind", "run", "id", row.get("id"), "lease", lease, "bytes", row.get("source_bytes"),
        "frameId", row.get("frame_id"), "seconds", row.get("seconds"),
        "changes", Json.parse(row.get("changes").toString()), "frames", frames,
        "acceptsReplay", true, "acceptsDynamics", true, "acceptsSmtReport", true, "acceptsSmtCompletion", true, "live", Boolean.TRUE.equals(row.get("live")));
  }

  private static boolean isRun(String id) {
    return id.startsWith("run-");
  }

  private Map<String,Object> current(String id, HttpServletRequest r, boolean lock) {
    String lease = r.getHeader("X-Plant-Lease");
    if (lease == null || lease.isBlank()) throw expired();
    String sql = isRun(id) ? """
        SELECT v.object_key,v.source_bytes,r.frame_id,r.seconds,v.frames,
          r.changes
        FROM plant_runs r JOIN plant_versions v ON v.id=r.version_id
        WHERE r.id=? AND r.status='processing' AND r.lease_owner=? AND r.lease_until>clock_timestamp()
        """ + (lock ? " FOR UPDATE OF r" : "") : """
        SELECT object_key,source_bytes FROM plant_versions
        WHERE id=? AND status='processing' AND lease_owner=? AND lease_until>clock_timestamp()
        """ + (lock ? " FOR UPDATE" : "");
    var rows = db.queryForList(sql, id, lease);
    if (rows.isEmpty()) throw expired();
    return rows.getFirst();
  }

  @AuditRemark("读取仿真源文件")
  @GetMapping("/{id}/source")
  void source(@PathVariable String id, HttpServletRequest r, HttpServletResponse response) throws IOException {
    var row = current(id, r, false);
    files.stream((String) row.get("object_key"), (long) row.get("source_bytes"),
        "application/octet-stream", response);
  }

  @AuditRemark("更新实时仿真状态")
  @PostMapping("/{id}/live")
  Object preview(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest r) {
    Json.require(isRun(id), "仅仿真任务允许实时预览。");
    return Json.obj("accepted", live.publish(id, r.getHeader("X-Plant-Lease"), body));
  }

  @AuditRemark("上报仿真节点心跳")
  @PostMapping("/{id}/heartbeat")
  Object heartbeat(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest r) {
    Json.fields(body, "stage", "applied", "pauseAt");
    Json.require(!body.has("pauseAt")||body.has("applied"),"缺少暂停时钟。");
    String stage = Json.text(body, "stage", 1, 32);
    Json.require(STAGES.containsKey(stage) && (isRun(id)
        ? Set.of("reading", "simulating", "uploading").contains(stage) : !"simulating".equals(stage)),
        "无效的处理阶段。");
    if (body.has("applied")) {
      Json.require(isRun(id) && "simulating".equals(stage), "实时控制仅适用于仿真任务。");
      int applied = (int)Json.integer(body,"applied",-1,Integer.MAX_VALUE);
      int pauseAt=body.has("pauseAt")?(int)Json.integer(body,"pauseAt",0,Integer.MAX_VALUE):-1;
      var rows = db.queryForList("""
          UPDATE plant_runs SET stage=?,message=?,lease_until=now()+interval '2 minutes',
            live_paused=case when clock_revision=? then true else live_paused end,
            clock_revision=case when clock_revision=? then clock_revision+1 else clock_revision end,
            clock_applied=greatest(clock_applied,?)
          WHERE id=? AND live AND status='processing' AND lease_owner=? AND lease_until>clock_timestamp()
            AND clock_revision>=?
          RETURNING live_speed,live_paused,clock_revision
          """,stage,STAGES.get(stage),pauseAt,pauseAt,applied,id,r.getHeader("X-Plant-Lease"),applied);
      if (rows.isEmpty()) throw expired();
      var row = rows.getFirst();
      return Json.obj("ok",true,"speed",row.get("live_speed"),"paused",row.get("live_paused"),"revision",row.get("clock_revision"));
    }
    int updated = db.update("""
        UPDATE %s SET stage=?,message=?,lease_until=now()+interval '2 minutes'
        WHERE id=? AND status='processing' AND lease_owner=? AND lease_until>clock_timestamp()
        """.formatted(isRun(id) ? "plant_runs" : "plant_versions"), stage, STAGES.get(stage), id,
        r.getHeader("X-Plant-Lease"));
    if (updated != 1) throw expired();
    return Json.obj("ok", true);
  }

  @AuditRemark("上传仿真框架")
  @PutMapping(value="/{id}/frames/{frame}", consumes="application/octet-stream")
  Object upload(@PathVariable String id, @PathVariable String frame, HttpServletRequest r) throws IOException {
    Json.require(!isRun(id), "仿真任务不能上传模型。");
    current(id, r, false);
    checkFrameId(frame);
    long size = r.getContentLengthLong();
    String key = files.stage(r.getInputStream(), size, true);
    // Don't hold a DB lock while receiving the model. Re-check the lease before publishing.
    return tx.execute(st -> {
      current(id, r, true);
      db.update("DELETE FROM plant_frame_models WHERE version_id=? AND frame_id=?", id, frame);
      var limits = db.queryForMap("""
          SELECT count(*) AS n, coalesce(sum(model_bytes),0) AS bytes FROM plant_frame_models WHERE version_id=?
          """, id);
      if (((Number)limits.get("n")).longValue() >= 256 ||
          ((Number)limits.get("bytes")).longValue() + size > PlantFiles.TOTAL_LIMIT)
        throw new ApiException(413, "plant_frame_limit", "每版本最多 256 个模型、共计 500 MiB。");
      db.update("INSERT INTO plant_frame_models(version_id,frame_id,object_key,model_bytes) VALUES (?,?,?,?)",
          id, frame, key, size);
      files.attach(key);
      return Json.obj("ok", true);
    });
  }

  static void checkFrameId(String id) {
    Json.require(id.matches("f[1-9][0-9]{0,8}"), "无效的框架编号。");
  }

  // Even with shared object names or IDs across subframes, a connector is local to its frame.
  private static int checkTopology(JsonNode topology, Set<String> objects, int remaining) {
    Json.fields(topology, "nodes", "edges");
    var nodes = topology.path("nodes");
    var edges = topology.path("edges");
    Json.require(nodes.isArray() && nodes.size() <= Math.min(50000, objects.size()),
        "二维节点清单无效或超过框架对象数量。");
    Json.require(edges.isArray() && edges.size() <= remaining, "二维连线清单无效或超过 100000 条。");
    var placed = new HashSet<String>();
    for (var node : nodes) {
      Json.fields(node, "id", "x", "y");
      String id = PlantRunSpec.identifier(node, "id");
      Json.require(objects.contains(id) && placed.add(id), "二维节点不存在于当前框架或编号重复。");
      for (var axis : List.of("x", "y")) {
        var value = node.path(axis);
        Json.require(value.isNumber() && value.doubleValue() >= Integer.MIN_VALUE
            && value.doubleValue() <= Integer.MAX_VALUE, "二维坐标无效。");
      }
    }
    record Connection(String from, String to) {}
    var links = new HashSet<Connection>();
    for (var edge : edges) {
      Json.fields(edge, "from", "to");
      String from = PlantRunSpec.identifier(edge, "from");
      String to = PlantRunSpec.identifier(edge, "to");
      Json.require(placed.contains(from) && placed.contains(to), "二维连线只能关联同一框架内的二维节点。");
      Json.require(links.add(new Connection(from, to)), "同一框架内的二维连线重复。");
    }
    return edges.size();
  }

  // Only an allowlisted, data-only manifest can become visible in the project.
  static Set<String> checkFrames(JsonNode frames) {
    Json.require(frames.isArray() && !frames.isEmpty() && frames.size() <= 256, "需要 1 到 256 个框架。");
    var ids = new HashSet<String>();
    var models = new HashSet<String>();
    int count = 0;
    int remainingEdges = 100000;
    for (var frame : frames) {
      Json.fields(frame, "id", "name", "path", "hasModel", "warning", "objects", "parentId", "controller", "topology");
      if (frame.has("parentId")) checkFrameId(PlantRunSpec.identifier(frame, "parentId"));
      if (frame.has("controller")) Json.require(frame.path("controller").isBoolean(), "控制器标记无效。");
      String id = Json.text(frame, "id", 2, 10);
      checkFrameId(id);
      Json.require(id.equals(frame.path("id").asText()) && ids.add(id), "框架编号重复或无效。");
      Json.text(frame, "name", 1, 256);
      Json.text(frame, "path", 1, 2048);
      Json.require(frame.path("hasModel").isBoolean(), "缺少模型状态。");
      if (frame.has("warning")) Json.text(frame, "warning", 0, 1024);
      if (frame.path("hasModel").asBoolean()) models.add(id);
      var objects = frame.path("objects");
      Json.require(objects.isArray() && (count += objects.size()) <= 100000, "设备清单无效或超过 100000 个。");
      var nodes = new HashSet<String>();
      for (var obj : objects) {
        Json.fields(obj, "id", "name", "label", "type", "position", "parameters");
        String node = PlantRunSpec.identifier(obj, "id");
        Json.require(node.matches("[a-zA-Z0-9_-]+") && nodes.add(node), "对象编号无效或重复。");
        Json.text(obj, "name", 1, 256);
        if (obj.has("label")) {
          String label = Json.text(obj, "label", 1, 256);
          Json.require(!label.isBlank() && label.equals(obj.get("label").textValue()), "设备标签不能为空或含首尾空格。");
        }
        Json.text(obj, "type", 1, 128);
        if (obj.has("position")) {
          var pos = obj.get("position");
          Json.require(pos.isArray() && pos.size() == 3, "无效的三维坐标。");
          for (var value : pos)
            Json.require(value.isNumber() && Double.isFinite(value.doubleValue()), "坐标必须是有限数。");
        }
        var params = obj.path("parameters");
        Json.require(params.isArray() && params.size() <= 256, "参数清单无效或过长。");
        var keys = new HashSet<String>();
        for (var param : params) {
          Json.fields(param, "key", "value", "unit", "editable");
          Json.require(keys.add(Json.text(param, "key", 1, 256)), "同一设备内存在重复的参数名。");
          if (param.has("editable")) Json.require(param.path("editable").isBoolean(), "可编辑标记无效。");
          Json.text(param, "value", 0, 2048);
          if (param.has("unit")) Json.text(param, "unit", 0, 64);
        }
      }
      if (frame.has("topology"))
        remainingEdges -= checkTopology(frame.get("topology"), nodes, remainingEdges);
    }
    new PlantRunSpec(frames); // Reject missing ancestors and cycles before publishing.
    return models;
  }

  private static void checkOrderText(JsonNode object, String key, int limit) {
    var value = Json.text(object, key, 1, limit);
    Json.require(value.equals(object.get(key).textValue()) && !value.isBlank()
        && value.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE),
        "订单来源字段包含空白、控制字符或无效文本。");
  }

  // Import hints only. Never use table paths or row values in simulation requests.
  static void checkOrderSources(JsonNode sources, JsonNode frames) {
    Json.require(sources.isArray() && sources.size() <= 16, "订单来源必须是数组，最多 16 项。");
    var ids = new HashSet<String>();
    for (var frame : frames) ids.add(frame.path("id").asText());
    int remaining = 200;
    for (var source : sources) {
      Json.fields(source, "kind", "path", "frameId", "totalRows", "truncated", "rows");
      Json.require(Set.of("schedule", "dispatch", "feed").contains(source.path("kind").asText()),
          "无法识别订单来源类型。");
      checkOrderText(source, "path", 256);
      if (source.has("frameId"))
        Json.require(ids.contains(PlantRunSpec.identifier(source, "frameId")), "订单来源关联的框架不存在。");
      // A schedule matrix may yield one entry per line from a single physical row.
      Json.integer(source, "totalRows", 0, Integer.MAX_VALUE);
      Json.require(source.path("truncated").isBoolean(), "订单来源截断标记无效。");
      var rows = source.path("rows");
      Json.require(rows.isArray() && rows.size() <= 100 && rows.size() <= remaining,
          "每个订单来源最多 100 条记录，每个版本最多 200 条记录。");
      remaining -= rows.size();
      for (var row : rows) {
        Json.fields(row, "reference", "quantity", "line");
        checkOrderText(row, "reference", 64);
        Json.integer(row, "quantity", 1, 1_000_000_000);
        if (row.has("line")) checkOrderText(row, "line", 64);
      }
    }
  }

  @AuditRemark("提交计算结果")
  @PostMapping("/{id}/complete")
  Object complete(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest r) {
    if (isRun(id)) {
      Json.fields(body, "result");
      var row = current(id, r, false);
      var result = body.path("result");
      new PlantRunSpec(Json.parse(row.get("frames").toString()))
          .checkResult((String)row.get("frame_id"), (int)row.get("seconds"), result,Json.parse(row.get("changes").toString()));
      int n = db.update("""
          UPDATE plant_runs SET status='ready',stage='ready',message='仿真完成',result=?::jsonb,
            draft_until=clock_timestamp()+interval '24 hours',
            lease_owner=NULL,lease_until=NULL
          WHERE id=? AND status='processing' AND lease_owner=? AND lease_until>clock_timestamp()
          """, result.toString(), id, r.getHeader("X-Plant-Lease"));
      if (n != 1) throw expired();
      return Json.obj("ok", true);
    }
    Json.fields(body, "frames", "orderSources");
    var frames = body.path("frames");
    var models = checkFrames(frames);
    boolean scanned = body.has("orderSources");
    var sources = scanned ? body.get("orderSources") : Json.M.createArrayNode();
    checkOrderSources(sources, frames);
    return tx.execute(st -> {
      current(id, r, true);
      var stored = db.queryForList("SELECT frame_id FROM plant_frame_models WHERE version_id=?", String.class, id);
      Json.require(models.equals(new HashSet<>(stored)), "已上传模型与框架清单不一致。");
      String message = models.size() == frames.size() ? "解析完成" : "已解析框架，部分框架没有预览模型。";
      db.update("""
          UPDATE plant_versions SET status='ready',stage='ready',message=?,frames=?::jsonb,
            order_sources=?::jsonb,order_sources_scanned=?,lease_owner=NULL,lease_until=NULL WHERE id=?
          """, message, frames.toString(), sources.toString(), scanned, id);
      return Json.obj("ok", true);
    });
  }

  @AuditRemark("上报计算失败")
  @PostMapping("/{id}/fail")
  Object fail(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest r) {
    Json.fields(body, "message");
    String message = Json.text(body, "message", 1, 512);
    return tx.execute(st -> {
      current(id, r, true);
      if (!isRun(id)) db.update("DELETE FROM plant_frame_models WHERE version_id=?", id);
      db.update("""
          UPDATE %s SET status='failed',stage='failed',message=?,lease_owner=NULL,lease_until=NULL
          WHERE id=?
          """.formatted(isRun(id) ? "plant_runs" : "plant_versions"), message, id);
      return Json.obj("ok", true);
    });
  }
}

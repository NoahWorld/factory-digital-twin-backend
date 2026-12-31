package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/plant-projects/{projectId}/monitor")
class PlantMonitor {
  private static final DateTimeFormatter ISO = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
  private final PlantProjects projects;
  private final Auth auth;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;

  private final TwinProtection protection;

  PlantMonitor(PlantProjects projects, Auth auth, JdbcTemplate db, TransactionTemplate tx, TwinProtection protection) {
    this.protection = protection;
    this.projects = projects;
    this.auth = auth;
    this.db = db;
    this.tx = tx;
  }

  private Map<String,Object> model(Auth.User user,String project,int version,boolean write) {
    var member = projects.access(user,project,write,write);
    var rows = db.queryForList("SELECT id,status" + (write ? ",frames::text AS frames" : "")
        + " FROM plant_versions WHERE project_id=? AND version=?", project, version);
    if (rows.isEmpty()) throw PlantProjects.missing();
    if (!"ready".equals(rows.getFirst().get("status")))
      throw new ApiException(409,"plant_version_not_ready","请先完成该版本的模型解析。");
    var model=new HashMap<>(rows.getFirst());
    model.put("privileged",TwinProtection.privileged(user,member));
    return model;
  }

  static Timestamp time(String value) {
    try {
      Instant at = Instant.parse(value);
      Json.require(at.getNano() % 1_000_000 == 0 && at.compareTo(Instant.EPOCH) >= 0
          && at.isBefore(Instant.parse("+10000-01-01T00:00:00Z")),
          "采集时间应在 1970 至 9999 年之间，精度最多到毫秒。");
      return Timestamp.from(at);
    } catch (DateTimeException ex) {
      throw new ApiException(400,"invalid_time","请提供带时区的 ISO 采集时间。");
    }
  }

  static void validate(JsonNode frames, JsonNode points) {
    Json.require(points.isArray() && !points.isEmpty() && points.size() <= 3000,"每帧须有 1 到 3000 个测点。");
    var objects = new HashMap<String,Set<String>>();
    for (var frame : frames) {
      var ids = new HashSet<String>();
      for (var object : frame.path("objects")) ids.add(object.path("id").asText());
      objects.put(frame.path("id").asText(),ids);
    }
    var seen = new HashSet<List<String>>();
    for (var p : points) {
      Json.fields(p,"frameId","objectId","kind","value","quality");
      String frame = PlantRunSpec.identifier(p,"frameId"), object = PlantRunSpec.identifier(p,"objectId");
      String kind = PlantRunSpec.identifier(p,"kind");
      Json.require(objects.getOrDefault(frame,Set.of()).contains(object),"测点不属于本次导入的模型。");
      Json.require(PlantRunSpec.DYNAMIC_KINDS.contains(kind) && seen.add(List.of(frame,object,kind)),
          "测点类型无效或同一帧内重复。");
      Json.require(!p.has("quality") || Set.of("good","bad","uncertain").contains(p.path("quality").asText()),
          "未知的测点质量。");
      PlantRunSpec.checkSample(kind,p.path("value"));
    }
  }

  private static void source(String source) {
    Json.require("demo".equals(source) || "monitor".equals(source),"请选择监控或演示来源。");
  }

  @AuditRemark("写入监控采样")
  @PostMapping("/samples")
  ObjectNode capture(@PathVariable String projectId,@RequestBody JsonNode body,HttpServletRequest request) {
    var user = auth.require(request);
    Json.fields(body,"version","at","source","points");
    int version = (int)Json.integer(body,"version",1,999999999);
    String source = body.path("source").asText();
    source(source);
    if ("monitor".equals(source) && !user.admin() && !"delivery_manager".equals(user.role()))
      throw new ApiException(403,"monitor_ingest_forbidden","当前账号未取得现场数据写入权限。");
    var at = time(Json.text(body,"at",1,40));
    Json.require(at.toInstant().isBefore(Instant.now().plusSeconds(300)),"采集时间超前过多，请检查时钟。");
    var points = body.path("points");
    return tx.execute(st -> {
      var model = model(user,projectId,version,true);
      validate(Json.parse((String)model.get("frames")),points);
      String payload = points.toString();
      int bytes = payload.getBytes(StandardCharsets.UTF_8).length;
      Json.require(bytes <= 2_097_152,"采样帧超过 2 MiB。");
      var id=model.get("id");
      String scope=TwinProtection.frame(id,source,at);
      byte[] cipher=protection.enabled()?protection.seal(scope,payload):null;
      int written = db.update("""
          INSERT INTO plant_monitor_samples(version_id,source,captured_at,points,payload_bytes,captured_by,received_at,
            sealed_points,key_id) VALUES(?,?,?,?::jsonb,?,?,now(),?,?) ON CONFLICT DO NOTHING
          """,id,source,at,cipher==null?payload:null,bytes,user.id(),cipher,protection.keyId());
      // Random IVs make ciphertext comparison invalid. Compare normalized JSON only on conflict.
      if (written == 0 && !Boolean.TRUE.equals(db.queryForObject("""
          SELECT points::text,sealed_points,key_id FROM plant_monitor_samples
          WHERE version_id=? AND source=? AND captured_at=?
          """,(rs,i)->{
            String stored=rs.getString(1);
            if(stored==null)stored=protection.open(scope,rs.getString(3),rs.getBytes(2));
            return Json.parse(stored).equals((a,b)->a.isNumber()&&b.isNumber()
                ? a.decimalValue().compareTo(b.decimalValue()) : a.equals(b)?0:1,points);
          },id,source,at)))
        throw new ApiException(409,"sample_conflict","此时刻已有不同的采样，未覆盖历史数据。");
      return Json.obj("at",ISO.format(at.toInstant()),"source",source,"count",points.size());
    });
  }

  @AuditRemark("读取监控采样")
  @GetMapping("/samples")
  ObjectNode samples(@PathVariable String projectId,@RequestParam int version,
      @RequestParam(required=false) String source,@RequestParam(required=false) String from,
      @RequestParam(required=false) String to,HttpServletRequest request) {
    var model=model(auth.require(request),projectId,version,false);
    var id=model.get("id");
    boolean full=Boolean.TRUE.equals(model.get("privileged"));
    var params = new ArrayList<>(List.of(id));
    String where = " WHERE version_id=?";
    String selected = source == null ? "monitor" : source;
    source(selected);
    where += " AND source=?";
    params.add(selected);
    boolean latest = from == null && to == null;
    if (!latest) {
      Json.require(from != null && to != null,"请同时指定起止时间。");
      var start = time(from);
      var end = time(to);
      Json.require(!start.after(end),"开始时间不能晚于结束时间。");
      where += " AND captured_at BETWEEN ? AND ?";
      params.add(start);
      params.add(end);
    }
    // Bound both bytes and rows before fetching JSON from Postgres.
    String query = "SELECT captured_at,source,points::text,sealed_points,key_id FROM plant_monitor_samples" + where
        + " ORDER BY captured_at DESC,source DESC LIMIT 1";
    if (!latest) query = """
        WITH batch AS (
          SELECT version_id,source,captured_at,payload_bytes FROM plant_monitor_samples
        """ + where + """
          ORDER BY captured_at,source LIMIT 3602
        ), budget AS (
          SELECT *,sum(payload_bytes) OVER (ORDER BY captured_at,source) AS bytes FROM batch
        )
        SELECT captured_at,source,CASE WHEN bytes <= 16777216 THEN points::text END,
          CASE WHEN bytes <= 16777216 THEN sealed_points END,key_id
        FROM budget JOIN plant_monitor_samples USING(version_id,source,captured_at)
        ORDER BY captured_at,source
        """;
    var result = Json.obj("truncated",false,"restricted",!full);
    var samples = result.putArray("samples");
    db.query(query, rs -> {
      String payload = rs.getString(3);
      var at=rs.getTimestamp(1);
      String sourceName=rs.getString(2);
      byte[] sealed=rs.getBytes(4);
      if ((payload==null && sealed==null) || samples.size()>=3601) {
        result.put("truncated",true);
        return;
      }
      boolean encrypted=payload==null;
      if(encrypted)payload=protection.open(TwinProtection.frame(id,sourceName,at),rs.getString(5),sealed);
      samples.addObject().put("at",ISO.format(at.toInstant())).put("source",sourceName)
          .put("restricted",!full).put("encrypted",encrypted)
          .set("points",TwinProtection.projectPoints(Json.parse(payload),full));
    }, params.toArray());
    return result;
  }

  @AuditRemark("查看孪生数据保护状态")
  @GetMapping("/protection")
  ObjectNode protection(@PathVariable String projectId,@RequestParam int version,HttpServletRequest request) {
    var user=auth.require(request);
    var model=model(user,projectId,version,false);
    var id=model.get("id");
    boolean full=Boolean.TRUE.equals(model.get("privileged"));
    var stats=db.queryForMap("""
        SELECT count(*) AS total, count(*) FILTER(WHERE key_id IS NOT NULL) AS encrypted,
          (SELECT count(note) FROM plant_orders WHERE version_id=?) AS pending_notes,
          (SELECT count(sealed_note) FROM plant_orders WHERE version_id=?) AS protected_notes,
          (SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()) AS db_tls
        FROM plant_monitor_samples WHERE version_id=?
        """,id,id,id);
    // Compare a synthetic fixture only. No client-supplied role or project data in the preview.
    var sample=Json.M.createArrayNode()
        .add(Json.obj("kind","state","value","working"))
        .add(Json.obj("kind","count","value",1280))
        .add(Json.obj("kind","variable","value","218 °C"))
        .add(Json.obj("kind","display","value","LOT-DEMO-26"));
    return Json.obj("stats",stats,"enabled",protection.enabled(),"https",request.isSecure(),
        "strict",TwinTransport.STRICT,"canMigrate",user.admin()&&protection.enabled(),
        "full",full,"current",TwinProtection.projectPoints(sample.deepCopy(),full),
        "viewer",TwinProtection.projectPoints(sample,false));
  }

  @AuditRemark("加密存量孪生数据")
  @PostMapping("/protection/migrate")
  ObjectNode migrate(@PathVariable String projectId,@RequestParam int version,HttpServletRequest request){
    var user=auth.admin(request);
    if(!protection.enabled())throw new ApiException(409,"twin_key_unavailable","请先配置数据密钥。");
    return tx.execute(st->{
      var id=model(user,projectId,version,true).get("id");
      // Small transactions limit peak memory even for 2 MiB frames. Reruns skip sealed rows.
      var rows=db.queryForList("""
          SELECT captured_at,source,points::text AS body FROM plant_monitor_samples
          WHERE version_id=? AND points IS NOT NULL ORDER BY captured_at,source LIMIT 8 FOR UPDATE
          """,id);
      for(var row:rows){
        String source=(String)row.get("source");
        var at=(Timestamp)row.get("captured_at");
        byte[] cipher=protection.seal(TwinProtection.frame(id,source,at),(String)row.get("body"));
        db.update("""
            UPDATE plant_monitor_samples SET sealed_points=?,key_id=?,points=NULL
            WHERE version_id=? AND source=? AND captured_at=? AND points IS NOT NULL
            """,cipher,protection.keyId(),id,source,at);
      }
      var notes=db.queryForList("""
          SELECT id,note FROM plant_orders WHERE version_id=? AND note IS NOT NULL
          ORDER BY id LIMIT 100 FOR UPDATE
          """,id);
      for(var order:notes){
        var key=order.get("id");
        var data=protection.seal(TwinProtection.note(id,key),(String)order.get("note"));
        db.update("UPDATE plant_orders SET sealed_note=?,note_key_id=?,note=NULL WHERE version_id=? AND id=?",
            data,protection.keyId(),id,key);
      }
      auth.audit(user,projectId,"plant.protection.migrate",
          Json.obj("version",version,"frames",rows.size(),"notes",notes.size()));
      return Json.obj("frames",rows.size(),"notes",notes.size(),"more",rows.size()==8||notes.size()==100);
    });
  }

  @AuditRemark("查看监控历史")
  @GetMapping("/records")
  ObjectNode records(@PathVariable String projectId,@RequestParam int version,HttpServletRequest request) {
    var id = model(auth.require(request),projectId,version,false).get("id");
    return Json.obj("records",db.query("""
        SELECT source,date_trunc('hour',captured_at,'UTC') AS bucket,
          min(captured_at),max(captured_at),count(*)
        FROM plant_monitor_samples WHERE version_id=? GROUP BY source,bucket
        ORDER BY max(captured_at) DESC,source
        """,(rs,i) -> Json.obj("id",id+":"+rs.getString(1)+":"+rs.getTimestamp(2).getTime(),
          "source",rs.getString(1),"from",ISO.format(rs.getTimestamp(3).toInstant()),
          "to",ISO.format(rs.getTimestamp(4).toInstant()),"count",rs.getLong(5)),id));
  }
}

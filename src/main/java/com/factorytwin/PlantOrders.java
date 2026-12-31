package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

/** A delivery target uses a snapshot of a trial and one chosen Drain, never a sum of unrelated outputs. */
@RestController
@RequestMapping("/api/v1/plant-projects/{project}/orders")
class PlantOrders {
  private final PlantProjects projects;
  private final Auth auth;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;

  private final TwinProtection protection;

  PlantOrders(PlantProjects projects, Auth auth, JdbcTemplate db, TransactionTemplate tx, TwinProtection protection) {
    this.protection=protection;
    this.projects = projects;
    this.auth = auth;
    this.db = db;
    this.tx = tx;
  }

  // Same matching rule as /runs/match, including pending and failed attempts.
  // Expand each distinct result only once. Replay payloads never leave PostgreSQL.
  private static final String QUERY = """
      WITH targets AS (
        SELECT * FROM plant_orders WHERE version_id=? AND (? OR id=?)
      ), latest AS MATERIALIZED (
        SELECT o.id AS order_id, r.*
        FROM targets o CROSS JOIN LATERAL (
          SELECT id,status,stage,message,created_at,changes @> '[{"key":"SmtTarget"}]'::jsonb AS target_mode,
            changes @> '[{"key":"SmtTarget","value":2}]'::jsonb AS until_complete
          FROM plant_runs
          WHERE version_id=o.version_id AND frame_id=o.frame_id AND seconds=o.seconds AND draft_until IS NULL
            AND changes @> o.changes AND (changes <@ o.changes OR
              (jsonb_array_length(changes)=jsonb_array_length(o.changes)+1
               AND changes @> '[{"key":"SmtTarget"}]'::jsonb))
          ORDER BY created_at DESC,id DESC LIMIT 1
        ) r
      ), scopes AS MATERIALIZED (
        SELECT r.id, s.value->'outputs' AS outputs,
          (s.value->>'completedAt')::double precision AS completed_at,
          bool_and((s.value->'seconds') IS NOT DISTINCT FROM to_jsonb(r.seconds)
            OR COALESCE(s.value->'completedAt'=s.value->'seconds',false))
            OVER (PARTITION BY r.id) AS complete
        FROM plant_runs r CROSS JOIN LATERAL jsonb_array_elements(r.result->'scopes') s
        WHERE r.id IN (SELECT id FROM latest WHERE status='ready')
      ), counts AS (
        SELECT s.id, e.value->>'frameId' AS frame, e.value->>'objectId' AS object,
          (e.value->>'count')::bigint AS quantity
        FROM scopes s CROSS JOIN LATERAL jsonb_array_elements(s.outputs) e
        WHERE s.complete
      )
      SELECT o.*, l.id AS run_id, l.status AS run_status, l.stage AS run_stage, l.message AS run_message,
        l.target_mode,l.until_complete,(SELECT max(completed_at) FROM scopes WHERE id=l.id) AS completed_at,l.created_at AS run_created_at, CASE WHEN p.lines=0 THEN c.quantity
          WHEN p.lines=p.measured THEN p.total END AS production_count
      FROM targets o LEFT JOIN latest l ON l.order_id=o.id
      LEFT JOIN counts c ON c.id=l.id AND c.frame=o.outlet_frame AND c.object=o.outlet_object
      LEFT JOIN LATERAL (
        SELECT count(*) AS lines, count(d.quantity) AS measured, sum(d.quantity) AS total
        FROM (SELECT DISTINCT a->>'frameId' AS fid, a->>'objectId' AS oid
              FROM jsonb_array_elements(o.changes) a WHERE a->>'key' LIKE 'SmtA%') line
        LEFT JOIN counts d ON d.id=l.id AND d.frame=line.fid AND d.object=line.oid
      ) p ON true
      ORDER BY o.updated_at DESC,o.id DESC
      """;

  private ObjectNode order(String project, int version, Map<String,Object> row,boolean full) {
    var out = Json.obj("id",row.get("id"),"projectId",project,"version",version,
        "number",row.get("number"),"quantity",row.get("quantity"),"planName",row.get("plan_name"),
        "frameId",row.get("frame_id"),"seconds",row.get("seconds"),
        "changes",Json.parse(row.get("changes").toString()),
        "outlet",Json.obj("frameId",row.get("outlet_frame"),"objectId",row.get("outlet_object")),
        "revision",row.get("revision"),"createdAt",Json.timestamp(row.get("created_at")),
        "updatedAt",Json.timestamp(row.get("updated_at")));
    if (row.get("due_at") != null) out.put("dueAt", Json.timestamp(row.get("due_at")));
    if (!full) {
      out.put("number",TwinProtection.maskNumber(out.path("number").asText()));
      out.put("planName","已脱敏").put("restricted",true);
    } else if (row.get("sealed_note") instanceof byte[] ciphertext) {
      out.put("note",protection.open(TwinProtection.note(row.get("version_id"),row.get("id")),
          (String)row.get("note_key_id"),ciphertext));
    } else if (row.get("note") != null) out.put("note", (String)row.get("note"));
    if (row.get("run_id") != null) {
      var latest = Json.obj("id",row.get("run_id"),"status",row.get("run_status"),
          "stage",row.get("run_stage"),"message",row.get("run_message"),"createdAt",Json.timestamp(row.get("run_created_at")));
      if (row.get("production_count") instanceof Number count) latest.put("count",count.longValue());
      if (Boolean.TRUE.equals(row.get("target_mode"))) latest.put("targetMode",true);
      if (Boolean.TRUE.equals(row.get("until_complete"))) latest.put("untilComplete",true);
      if (row.get("completed_at") instanceof Number time) latest.put("completedAt",time.doubleValue());
      out.set("latest",latest);
    }
    return out;
  }

  private Map<String,Object> version(String project, int version, boolean withFrames) {
    var rows = db.queryForList("SELECT id,status" + (withFrames ? ",frames::text AS frames" : "") +
        " FROM plant_versions WHERE project_id=? AND version=?", project,version);
    if (rows.isEmpty()) throw PlantProjects.missing();
    var row = rows.getFirst();
    if (!"ready".equals(row.get("status")))
      throw new ApiException(409,"plant_version_not_ready","请先完成该版本的模型解析。");
    return row;
  }

  @AuditRemark("查看生产订单")
  @GetMapping
  ObjectNode list(@PathVariable String project, @RequestParam String version, HttpServletRequest request) {
    var user=auth.require(request);
    var member=projects.access(user,project,false,false);
    // Order editors need the original fields to avoid persisting display masks on edit.
    boolean full=user.admin() || Set.of("editor","owner").contains(user.projectRole((String)member.get("role")));
    Json.require(version.matches("[1-9][0-9]{0,8}"),"版本号无效。");
    int v = Integer.parseInt(version);
    var row = version(project,v,false);
    var rows = db.queryForList(QUERY,row.get("id"),true,"");
    return Json.obj("orders", rows.stream().map(item -> order(project,v,item,full)).toList());
  }

  private static String text(JsonNode body, String key, int max, boolean optional) {
    if (optional && !body.hasNonNull(key)) return null;
    var value = body.path(key).textValue();
    Json.require(value != null && value.codePoints().noneMatch(c -> Character.getType(c) == Character.SURROGATE
        || (Character.isISOControl(c) && !(optional && (c == '\n' || c == '\r')))), "订单文本格式无效。");
    value = value.strip();
    Json.require((optional || !value.isEmpty()) && value.length() <= max,
        "订单编号和方案名称须填写 1 至 64 个字符，备注最多 500 个字符。");
    return value.isEmpty() ? null : value;
  }

  private static OffsetDateTime dueAt(JsonNode body) {
    if (!body.hasNonNull("dueAt")) return null;
    try {
      var time = OffsetDateTime.parse(Json.text(body,"dueAt",1,48));
      Json.require(time.getOffset().equals(ZoneOffset.UTC) && time.getYear() >= 1 && time.getYear() <= 9999,
          "交付时间须使用有效的 UTC 日期时间。");
      return time;
    } catch (DateTimeParseException e) {
      throw new ApiException(400,"invalid_input","交付时间须使用有效的 UTC 日期时间。");
    }
  }

  @AuditRemark("创建生产订单")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  ObjectNode create(@PathVariable String project, @RequestBody JsonNode body, HttpServletRequest request) {
    return save(auth.require(request),project,null,body);
  }

  @AuditRemark("修改生产订单")
  @PutMapping("/{id}")
  ObjectNode update(@PathVariable String project, @PathVariable String id,
      @RequestBody JsonNode body, HttpServletRequest request) {
    return save(auth.require(request),project,id,body);
  }

  private static ApiException stale() {
    return new ApiException(409,"plant_order_conflict","订单已被修改或删除，请刷新后重试。");
  }

  private ObjectNode save(Auth.User user, String project, String existing, JsonNode body) {
    Json.fields(body,"version","number","quantity","dueAt","planName","frameId","seconds",
        "changes","outlet","note","revision");
    boolean create = existing == null;
    Json.require(!create || !body.has("revision"),"新建订单不接受修订号。");
    long revision = create ? 0 : Json.integer(body,"revision",1,9_007_199_254_740_990L);
    int v = (int)Json.integer(body,"version",1,999_999_999);
    String number = text(body,"number",64,false);
    String plan = text(body,"planName",64,false);
    String note = text(body,"note",500,true);
    var due = dueAt(body);
    int quantity = (int)Json.integer(body,"quantity",1,1_000_000_000);
    int seconds = (int)Json.integer(body,"seconds",1,86400);
    String selected = PlantRunSpec.identifier(body,"frameId");
    var changes = body.path("changes");
    var outlet = body.path("outlet");
    Json.fields(outlet,"frameId","objectId");
    String frame = PlantRunSpec.identifier(outlet,"frameId");
    String object = PlantRunSpec.identifier(outlet,"objectId");
    return tx.execute(st -> {
      projects.access(user,project,true,true);
      var row = version(project,v,true);
      var spec = new PlantRunSpec(Json.parse((String)row.get("frames")));
      spec.checkChanges(selected,changes);
      for(var item:changes) Json.require(!"BehaviorFlow".equals(item.path("key").asText()) &&
          !PlantProgram.KEY.equals(item.path("key").asText()),"行为树请在产线内运行。");
      for(var item:changes) Json.require(!"SmtTarget".equals(item.path("key").asText()),"执行模式仅在运行时选择。");
      spec.checkOutlet(selected,frame,object);
      long planned=0;
      boolean included=false;
      for(var item:changes) if(item.path("key").asText().startsWith("SmtA")){
        planned+=item.path("value").longValue();
        included|=frame.equals(item.path("frameId").asText()) && object.equals(item.path("objectId").asText());
      }
      Json.require(planned==0 || (included && planned==quantity),"订单数量和成品出口必须与排产明细一致。");
      var versionId = row.get("id");
      String id = create ? "order-" + Json.id() : existing;
      byte[] sealed=note!=null && protection.enabled()?protection.seal(TwinProtection.note(versionId,id),note):null;
      String noteKey=sealed==null?null:protection.keyId();
      String plain=sealed==null?note:null;
      var previous = create ? List.of() : db.queryForList(
          "SELECT quantity,seconds FROM plant_orders WHERE id=? AND version_id=? FOR UPDATE",id,versionId);
      try {
        if (create) {
          db.update("""
              INSERT INTO plant_orders(id,version_id,number,quantity,due_at,plan_name,frame_id,seconds,
                changes,outlet_frame,outlet_object,note,sealed_note,note_key_id) VALUES (?,?,?,?,?,?,?,?,?::jsonb,?,?,?,?,?)
              """, id,versionId,number,quantity,due,plan,selected,seconds,changes.toString(),frame,object,plain,sealed,noteKey);
        } else {
          int n = db.update("""
              UPDATE plant_orders SET number=?,quantity=?,due_at=?,plan_name=?,frame_id=?,seconds=?,
                changes=?::jsonb,outlet_frame=?,outlet_object=?,note=?,sealed_note=?,note_key_id=?,revision=revision+1,updated_at=now()
              WHERE id=? AND version_id=? AND revision=?
              """,number,quantity,due,plan,selected,seconds,changes.toString(),frame,object,plain,sealed,noteKey,id,versionId,revision);
          if (n != 1) throw stale();
        }
      } catch (DuplicateKeyException e) {
        throw new ApiException(409,"plant_order_duplicate","此版本已有相同订单编号，请更换编号。");
      }
      auth.audit(user,project,create ? "plant.order.create" : "plant.order.update",
          Json.obj("id",id,"orderNumber",TwinProtection.maskNumber(number),"version",v,"revision",revision+1,"before",previous.isEmpty()?null:previous.getFirst(),
              "after",Json.obj("quantity",quantity,"seconds",seconds)));
      return Json.obj("order",order(project,v,db.queryForMap(QUERY,versionId,false,id),true));
    });
  }

  @AuditRemark("删除生产订单")
  @DeleteMapping("/{id}")
  ObjectNode deleteOrder(@PathVariable String project, @PathVariable String id,
      @RequestParam String revision, HttpServletRequest request) {
    var user = auth.require(request);
    user.requireDelete();
    Json.require(revision.matches("[1-9][0-9]{0,15}"),"修订号无效。");
    long expected = Long.parseLong(revision);
    return tx.execute(st -> {
      projects.access(user,project,true,true);
      int n = db.update("""
          DELETE FROM plant_orders o USING plant_versions v
          WHERE v.id=o.version_id AND v.project_id=? AND v.status='ready' AND o.id=? AND o.revision=?
          """,project,id,expected);
      if (n != 1) throw stale();
      auth.audit(user,project,"plant.order.delete",Json.obj("id",id,"revision",expected));
      return Json.obj("ok",true);
    });
  }
}

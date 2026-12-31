package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/audit-events")
class AuditController {
  private final Auth auth;
  private final String key;
  private final String tenant;
  private static final String COLUMNS = """
      SELECT id,user_id AS "userId",project_id AS "projectId",account,category,target,action,
      request_id AS "requestId",created_at AS "createdAt",route,http_status AS status,
      elapsed_ms AS "elapsedMs",peer,remark,operator_name AS "operatorName"
      """;

  AuditController(Auth auth,@Value("${AUDIT_FEED_TOKEN:}") String key,
                  @Value("${twin.default-tenant}") String tenant) {
    this.auth=auth;
    this.key=key;
    this.tenant=tenant;
  }

  private static final String DISPLAY = """
      SELECT e.id,e.user_id AS "userId",e.project_id AS "projectId",coalesce(e.account,d.actor) AS account,
      coalesce(nullif(e.operator_name,''),u.current_name) AS "operatorName",
      (e.operator_name IS NULL AND u.current_name IS NOT NULL) AS "resolvedOperator",
      d.verb AS category,e.target,e.action,e.request_id AS "requestId",e.created_at AS "createdAt",
      e.route,e.http_status AS status,e.elapsed_ms AS "elapsedMs",e.peer,e.details::text,
      d.description,d.subject,e.remark
      """;

  private record Search(String sql,Object[] args) {}
  private Search search(Auth.User user, Map<String,String> filter) {
    var sql = new StringBuilder("""
        FROM audit_events e JOIN audit_display d ON d.event_id=e.id
        LEFT JOIN (SELECT id AS actor_id,tenant_id AS actor_tenant,display_name AS current_name FROM users) u
          ON u.actor_tenant=e.tenant_id AND u.actor_id=e.user_id AND e.operator_name IS NULL
        WHERE e.tenant_id=?
        """);
    List<Object> args = new ArrayList<>(List.of(user.tenant()));
    for (var e : filter.entrySet()) {
      String value=e.getValue().strip();
      if (value.isEmpty() || value.equals("0") && e.getKey().equals("before")) continue;
      Json.require(value.length()<=160,"筛选条件过长");
      try {
        switch (e.getKey()) {
          case "snapshot" -> { sql.append(" AND e.id<=?"); args.add(Long.parseLong(value)); }
          case "before" -> { sql.append(" AND id<?"); args.add(Long.parseLong(value)); }
          case "from", "to" -> {
            sql.append(e.getKey().equals("from") ? " AND created_at>=?" : " AND created_at<?");
            args.add(java.sql.Timestamp.from(Instant.parse(value)));
          }
          case "q" -> {
            sql.append(" AND strpos(lower(concat_ws(' ',d.actor,d.subject,d.description,operator_name,u.current_name,account,user_id,project_id,target,action,request_id,details->>'name')),lower(?))>0");
            args.add(value);
          }
          case "category" -> { sql.append(" AND d.verb=?"); args.add(value); }
          case "result" -> sql.append(switch(value) {
            case "未记录" -> " AND http_status IS NULL";
            case "成功" -> " AND http_status<400";
            case "拒绝" -> " AND http_status IN (401,403)";
            case "失败" -> " AND http_status>=400 AND http_status NOT IN (401,403)";
            default -> throw new IllegalArgumentException();
          });
          default -> throw new IllegalArgumentException();
        }
      } catch (IllegalArgumentException | java.time.DateTimeException ex) {
        throw new ApiException(400,"invalid_filter","无效的审计筛选条件");
      }
    }
    return new Search(sql.toString(),args.toArray());
  }

  private List<Map<String,Object>> rows(Search search,int limit,long offset) {
    return auth.db.queryForList(DISPLAY+search.sql()+" ORDER BY e.id DESC LIMIT "+limit+" OFFSET "+offset,search.args());
  }

  @AuditRemark("查看操作日志")
  @GetMapping
  Object events(@RequestParam Map<String,String> filter,HttpServletRequest r) {
    var user=auth.admin(r);
    var query=new HashMap<>(filter);
    // Keep the original cursor API for existing clients.
    if (!query.containsKey("page")) return Json.obj("events",rows(search(user,query),100,0));
    int page,size;
    try {
      page=Integer.parseInt(query.remove("page"));
      size=Integer.parseInt(query.containsKey("size") ? query.remove("size") : "50");
    } catch (NumberFormatException ex) {
      throw new ApiException(400,"invalid_page","页码无效");
    }
    Json.require(page>=1 && size>=1 && size<=1000,"页码须为正整数，每页可查询 1 至 1000 条");
    // Page reads themselves create audit events. Freeze the upper bound until the next search.
    if (query.getOrDefault("snapshot","").isBlank()) {
      long latest=auth.db.queryForObject("SELECT coalesce(max(id),0) FROM audit_events WHERE tenant_id=?",Long.class,user.tenant());
      query.put("snapshot",Long.toString(latest));
    }
    var search=search(user,query);
    long total=auth.db.queryForObject("SELECT count(*) "+search.sql(),Long.class,search.args());
    long current=Math.min(page,Math.max(1,(total+size-1)/size));
    return Json.obj("events",rows(search,size,(current-1)*size),"page",current,"total",total,"snapshot",query.get("snapshot"));
  }

  private static final Pattern CONTROL=Pattern.compile("\\p{Cntrl}");
  private static String cell(Object value) {
    String text=CONTROL.matcher(Objects.toString(value,"")).replaceAll(" ");
    String start=text.stripLeading();
    if (!start.isEmpty() && "=+@-".indexOf(start.charAt(0))>=0) text="'"+text;
    return "\""+text.replace("\"","\"\"")+"\"";
  }

  private final Semaphore exports=new Semaphore(4);
  private static final int BATCH=500;
  private static final String CSV_COLUMNS="""
      SELECT e.id,e.created_at,coalesce(nullif(e.operator_name,''),u.current_name),
        coalesce(e.account,d.actor),d.subject,d.verb,
        CASE WHEN e.http_status IS NULL THEN '历史记录' WHEN e.http_status<400 THEN '成功'
             WHEN e.http_status IN (401,403) THEN '拒绝' ELSE '失败' END,
        e.http_status,e.request_id,d.description,e.project_id
      """;
  private record Batch(String csv,int count,long last) {}

  // Release the database connection before waiting for a slow browser.
  private Batch batch(Search search,Long before,int size) {
    var args=new ArrayList<>(Arrays.asList(search.args()));
    String sql=CSV_COLUMNS+search.sql();
    if (before!=null) {
      sql+=" AND e.id<?";
      args.add(before);
    }
    args.add(size);
    return auth.db.query(sql+" ORDER BY e.id DESC LIMIT ?",rs->{
      var csv=new StringBuilder();
      int count=0;
      long last=0;
      while(rs.next()) {
        last=rs.getLong(1);
        for(int i=1;i<=11;i++) {
          if(i>1) csv.append(',');
          csv.append(cell(rs.getObject(i)));
        }
        csv.append("\r\n");
        count++;
      }
      return new Batch(csv.toString(),count,last);
    },args.toArray());
  }

  @AuditRemark("导出审计日志")
  @GetMapping("/export")
  void export(@RequestParam Map<String,String> filter,HttpServletRequest r,HttpServletResponse response) throws IOException {
    var user=auth.admin(r);
    var query=new HashMap<>(filter);
    long limit;
    try {
      limit=Long.parseLong(query.containsKey("limit") ? query.remove("limit") : "1000");
      if (limit!=-1 && limit<=0) throw new NumberFormatException();
      if (query.containsKey("from") && query.containsKey("to") &&
          !Instant.parse(query.get("from")).isBefore(Instant.parse(query.get("to"))))
        throw new ApiException(400,"invalid_filter","截止时间须晚于起始时间");
    } catch (NumberFormatException | java.time.DateTimeException ex) {
      throw new ApiException(400,"invalid_filter","请检查导出条数和时间范围");
    }
    var search=search(user,query);
    if (!exports.tryAcquire()) throw new ApiException(429,"export_busy","导出任务较多，请稍后重试");
    try {
      long count=0;
      Long before=null;
      while (limit==-1 || count<limit) {
        int size=limit==-1 ? BATCH : (int)Math.min(BATCH,limit-count);
        Batch batch=batch(search,before,size);
        if (before==null) {
          response.setContentType("text/csv;charset=UTF-8");
          response.setHeader("Cache-Control","private, no-store");
          response.setHeader("X-Accel-Buffering","no");
          response.setHeader("Content-Disposition","attachment; filename=audit.csv; filename*=UTF-8''%E6%93%8D%E4%BD%9C%E5%AE%A1%E8%AE%A1.csv");
          response.getOutputStream().write("\uFEFF编号,时间,操作人,登录账号,对象,动作,结果,HTTP,请求编号,操作备注,项目编号\r\n".getBytes(StandardCharsets.UTF_8));
        }
        response.getOutputStream().write(batch.csv().getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
        count+=batch.count();
        if (batch.count()<size) break;
        before=batch.last();
      }
      auth.audit(user,null,"audit.export",Json.obj("format","CSV","count",count,"limit",limit));
    } finally {
      exports.release();
    }
  }

  @AuditRemark("浏览器触发下载")
  @PostMapping("/client-exports")
  Object client(@RequestBody JsonNode body,HttpServletRequest r) {
    var user=auth.require(r);
    String source=Json.text(body,"source",1,30);
    Json.require(Set.of("设备库","行为树","监控记录","产能瓶颈分析","运行台","离线包","仿真报告","仿真回执").contains(source),"未知来源");
    String format=Json.text(body,"format",1,12);
    Json.require(format.matches("[A-Za-z0-9]+"),"文件类型无效");
    String object=body.path("object").asText("");
    Json.require(object.matches("[a-zA-Z0-9_.:-]{0,150}"),"对象编号无效");
    auth.audit(user,null,"client.export",Json.obj("source",source,"format",format,"object",object));
    return Json.obj("registered",true);
  }

  @AuditRemark("查看审计策略")
  @GetMapping("/policy")
  Object policy(HttpServletRequest r) {
    var u=auth.admin(r);
    return auth.db.queryForMap("""
        SELECT coalesce(months,6) AS months,coalesce(include_polling,false) AS polling,? AS feed
        FROM (SELECT 1) a LEFT JOIN audit_policy ON tenant_id=?
        """,key.length()>=32 && tenant.equals(u.tenant()),u.tenant());
  }

  @AuditRemark("修改审计策略")
  @PutMapping("/policy")
  Object save(@RequestBody JsonNode body,HttpServletRequest r) {
    var u=auth.admin(r);
    int months=(int)Json.integer(body,"months",6,120);
    Json.require(body.path("polling").isBoolean(),"轮询开关无效");
    boolean polling=body.path("polling").booleanValue();
    return auth.tx.execute(st->{
      auth.db.update("""
          INSERT INTO audit_policy(tenant_id,months,include_polling) VALUES(?,?,?)
          ON CONFLICT(tenant_id) DO UPDATE SET months=excluded.months,include_polling=excluded.include_polling
          """,u.tenant(),months,polling);
      auth.audit(u,null,"audit.policy",Json.obj("months",months,"polling",polling));
      return Json.obj("saved",true);
    });
  }

  // Dedicated read-only integration credential, bound to the configured tenant.
  @AuditRemark("采集审计日志")
  @GetMapping("/feed")
  Object feed(@RequestHeader(value="Authorization",defaultValue="") String bearer,
              @RequestParam(defaultValue="0") long after) {
    if (key.length()<32 || !MessageDigest.isEqual(("Bearer "+key).getBytes(StandardCharsets.UTF_8),
        bearer.getBytes(StandardCharsets.UTF_8))) throw new ApiException(403,"forbidden","采集凭据无效");
    Json.require(after>=0,"无效游标");
    return Json.obj("events",auth.db.queryForList(COLUMNS+"""
        FROM audit_events WHERE tenant_id=? AND id>? ORDER BY id LIMIT 100
        """,tenant,after));
  }
}

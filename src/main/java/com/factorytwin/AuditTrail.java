package com.factorytwin;

import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerMapping;

@Component
final class AuditTrail {
  static final String ACTOR = AuditTrail.class.getName();
  private final JdbcTemplate db;

  AuditTrail(JdbcTemplate db) { this.db = db; }

  static String remark(HttpServletRequest request) {
    Object handler=request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE);
    if (!(handler instanceof org.springframework.web.method.HandlerMethod method)) return null;
    var annotation=method.getMethodAnnotation(AuditRemark.class);
    return annotation==null ? null : annotation.value().strip();
  }

  static String category(String method, String path) {
    if (path.endsWith("/export") || path.endsWith("/client-exports")) return "导出";
    if (path.endsWith("/import")) return "导入";
    if (path.endsWith("/login") || path.endsWith("/logout")) return "认证";
    if (path.endsWith("/match") || path.endsWith("/query") || path.endsWith("/preview")) return "查询";
    if (method.equals("POST") && path.startsWith("/equipment/{kind:")) return "新增";
    return switch (method) {
      case "GET", "HEAD" -> "查询";
      case "DELETE" -> "删除";
      case "PUT", "PATCH" -> "修改";
      case "POST" -> path.endsWith("/copy") || path.endsWith("/create")
          || path.matches(".*/(projects|users|orders|project-templates|plant-projects|runs)$") ? "新增" : "执行";
      default -> "执行";
    };
  }

  void finish(HttpServletRequest r, int status, String request, long elapsed) {
    if (!(r.getAttribute(ACTOR) instanceof Auth.User u) || u.publicProjectId()!=null) return;
    var pattern = r.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    if (pattern == null || !pattern.toString().startsWith("/api/v1/")) return;
    String path = pattern.toString().substring(7);
    String method = r.getMethod();
    if (status < 400 && method.equals("GET") && (path.endsWith("/runtime-state")
        || path.endsWith("/runtime/snapshot") || (path.endsWith("/monitor/samples") && r.getParameter("from")==null && r.getParameter("to")==null))
        && !Boolean.TRUE.equals(db.queryForObject(
          "SELECT EXISTS(SELECT 1 FROM audit_policy WHERE tenant_id=? AND include_polling)",Boolean.class,u.tenant()))) return;

    // Only recognised object IDs. Never store a raw URL, query, token or request body.
    Map<?,?> vars = r.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?,?> m ? m : Map.of();
    String target = path;
    if (vars.get("kind") instanceof String kind && Set.of("products","panels").contains(kind))
      target=target.replace("{kind:products|panels}",kind);
    for (String key : List.of("id","project","projectId","userId","runId","assetId","asset","version","frameId")) {
      if (vars.get(key) instanceof String v && v.matches("[a-zA-Z0-9_.-]{1,128}"))
        target = target.replace("{"+key+"}",v);
    }
    String project = target.matches("/(plant-)?projects/[a-zA-Z0-9_.-]+(/.*)?") ? target.split("/")[2] : null;
    String account = u.loginName()==null || u.loginName().isBlank() ? u.email() : u.loginName();
    String kind = category(method,path);
    String route = method+" "+path;
    // Transactional business events are authoritative. A rolled back event leaves no row,
    // so the independent fallback also records denied and failed operations.
    int updated = db.update("""
        UPDATE audit_events SET account=?,category=?,target=?,route=?,http_status=?,peer=?,elapsed_ms=?
        WHERE tenant_id=? AND request_id=? AND user_id=?
        """,account,kind,target,route,status,r.getRemoteAddr(),elapsed,u.tenant(),request,u.id());
    if (updated==0) db.update("""
        INSERT INTO audit_events(tenant_id,user_id,project_id,action,request_id,account,category,target,
          route,http_status,peer,elapsed_ms,remark,operator_name) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """,u.tenant(),u.id(),project,route,request,account,kind,target,route,status,r.getRemoteAddr(),elapsed,remark(r),u.displayName());
  }
}

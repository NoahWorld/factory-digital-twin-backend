package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.*;
import java.io.*;
import java.time.Duration;
import java.util.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth/workbench")
class WorkbenchLogin {
  private static final String STATE_COOKIE = "factory_twin_workbench_state";
  private static final Duration STATE_LIFETIME = Duration.ofMinutes(5);
  private final Auth auth;
  private final WorkbenchOAuth oauth;
  private final StringRedisTemplate redis;
  private final JsonNode projects;

  WorkbenchLogin(Auth auth, WorkbenchOAuth oauth, StringRedisTemplate redis) throws IOException {
    this.auth = auth;
    this.oauth = oauth;
    this.redis = redis;
    try (var input = new ClassPathResource("contracts/workbench-demo.json").getInputStream()) {
      projects = Json.M.readTree(input);
    }
  }

  private String stateKey(String state) {
    return "twin:workbench:" + Auth.hash(oauth.issuer + "|" + oauth.clientId + "|" + oauth.callback()) + ":" + state;
  }

  private void stateCookie(HttpServletResponse res, String nonce, Duration ttl) {
    res.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(STATE_COOKIE, nonce).path("/")
        .sameSite("Lax").secure(auth.secureCookie).httpOnly(true).maxAge(ttl).build().toString());
  }

  private static void noStore(HttpServletResponse res) {
    res.setHeader("Cache-Control", "no-store");
    res.setHeader("Referrer-Policy", "no-referrer");
  }

  @AuditRemark("工作台授权登录")
  @GetMapping("/login")
  void login(HttpServletResponse res) {
    noStore(res);
    oauth.requireEnabled();
    String nonce = Auth.randomToken();
    String state = Auth.hash(nonce);
    redis.opsForValue().set(stateKey(state), "pending", STATE_LIFETIME);
    stateCookie(res, nonce, STATE_LIFETIME);
    res.setStatus(302);
    res.setHeader("Location", oauth.authorize(state));
  }

  @AuditRemark("工作台授权登录")
  @GetMapping("/callback")
  void callback(@RequestParam(defaultValue = "") String state, @RequestParam(defaultValue = "") String code,
      @RequestParam(defaultValue = "") String error, @CookieValue(value=STATE_COOKIE, defaultValue="") String nonce,
      HttpServletResponse res) {
    noStore(res);
    oauth.requireEnabled();
    if (nonce.length() != 43 || !Auth.hash(nonce).equals(state)
        || redis.opsForValue().getAndDelete(stateKey(state)) == null)
      throw new ApiException(400, "invalid_workbench_state", "登录请求已失效，请重新从工作台进入。");
    stateCookie(res, "", Duration.ZERO);
    if (!error.isEmpty()) throw new ApiException(403, "workbench_access_denied", "工作台未授予访问权限。");
    if (code.isBlank() || code.length() > 2048) throw new ApiException(400, "missing_workbench_code", "缺少有效的工作台授权码。");
    String subject = oauth.exchange(code);
    String token = auth.tx.execute(status -> {
      Auth.User viewer = demoViewer();
      String session = auth.createSession(viewer, subject);
      auth.audit(viewer, null, "auth.workbench.login", Json.obj("clientId", oauth.clientId, "subject", subject));
      return session;
    });
    auth.cookie(res, token, Duration.ofHours(24));
    res.setStatus(302);
    res.setHeader("Location", oauth.publicBase.resolve("#/projects?type=3d").toASCIIString());
  }

  private Auth.User demoViewer() {
    if (auth.setupRequired())
      throw new ApiException(409, "setup_required", "请先完成 3D 平台管理员初始化。");
    String issuer = oauth.issuer.toString();
    // Serialize first-use provisioning across API replicas, including the initial membership and data.
    auth.db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", issuer + "|" + oauth.clientId);
    var existing = auth.db.query("""
        SELECT u.* FROM workbench_demo_clients c JOIN users u ON c.tenant_id=u.tenant_id AND c.user_id=u.id
        WHERE c.issuer=? AND c.client_id=?
        """, (r,i) -> {
          if (!r.getBoolean("active") || !"viewer".equals(r.getString("role")))
            throw new ApiException(403, "demo_viewer_unavailable", "演示账号不可用。");
          return Auth.readUser(r);
        }, issuer, oauth.clientId);
    if (!existing.isEmpty()) return existing.getFirst();
    String tenant = "workbench-demo-" + Json.id();
    auth.db.update("INSERT INTO tenants(id,name) VALUES(?,?)", tenant, "工作台演示空间");
    var viewer = auth.create(tenant, Json.obj("email", "viewer@demo.invalid", "displayName", "3D 演示访客",
        "password", Auth.randomToken()), "demo-viewer", "viewer");
    auth.db.update("INSERT INTO workbench_demo_clients(issuer,client_id,tenant_id,user_id) VALUES(?,?,?,?)",
        issuer, oauth.clientId, tenant, viewer.id());
    for (JsonNode project : projects) seedProject(viewer, project);
    return viewer;
  }

  private void seedProject(Auth.User viewer, JsonNode project) {
    String id = Json.id(), tenant = viewer.tenant(), kind = project.required("kind").asText();
    auth.db.update("INSERT INTO projects(id,tenant_id,name,project_type) VALUES(?,?,?,?)",
        id, tenant, project.required("name").asText(), kind.equals("scene") ? "3d" : "2d");
    auth.db.update("INSERT INTO project_members(tenant_id,project_id,user_id,role) VALUES(?,?,?,'viewer')",
        tenant, id, viewer.id());
    auth.db.update("INSERT INTO documents(tenant_id,project_id,kind,revision,settings) VALUES(?,?,?,1,?::jsonb)",
        tenant, id, kind, project.required("settings").toString());
    List<Object[]> rows = new ArrayList<>();
    for (var item : project.required("items"))
      rows.add(new Object[]{tenant, id, item.required("id").textValue(), rows.size(), item.toString()});
    auth.db.batchUpdate("INSERT INTO document_items(tenant_id,project_id,id,sort_order,body) VALUES(?,?,?,?,?::jsonb)", rows);
  }
}

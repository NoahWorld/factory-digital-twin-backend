package com.factorytwin;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@Service
public class Auth {
  static final String COOKIE = "factory_twin_session";
  private static final String GUEST_EDITOR = "guest_editor";
  static final List<String> ASSIGNABLE_ROLES = List.of("viewer", GUEST_EDITOR, "delivery_manager", "platform_admin");

  static ApiException deletionForbidden() {
    return new ApiException(403, "deletion_forbidden", "当前账号不能删除已保存的内容。");
  }

  public record User(
      String id, String tenant, String email, String loginName, String displayName, String role,
      boolean access2d, boolean access3d, String publicProjectId) {
    public User(String id, String tenant, String email, String loginName, String displayName,
        String role, boolean access2d, boolean access3d) {
      this(id, tenant, email, loginName, displayName, role, access2d, access3d, null);
    }

    public static User publicationReader(String tenant, String projectId) {
      return new User("publication", tenant, "", "", "", "viewer", true, true, projectId);
    }
    public boolean admin() {
      return role.equals("platform_admin");
    }

    // A session role only. The shared account and its memberships stay read-only at rest.
    private static final String WORKBENCH_EDITOR = "workbench_editor";

    User asWorkbenchEditor() {
      if (!"viewer".equals(role))
        throw new ApiException(403, "demo_viewer_unavailable", "演示账号不可用。");
      return new User(id, tenant, email, loginName, displayName, WORKBENCH_EDITOR, access2d, access3d);
    }

    Optional<String> newProjectRole() {
      return switch (role) {
        case WORKBENCH_EDITOR -> Optional.of("viewer");
        case GUEST_EDITOR -> Optional.of("editor");
        case "platform_admin", "delivery_manager" -> Optional.of("owner");
        default -> Optional.empty();
      };
    }

    String projectRole(String membership) {
      if (WORKBENCH_EDITOR.equals(role)) return "editor";
      if (GUEST_EDITOR.equals(role) && "owner".equals(membership)) return "editor";
      return membership;
    }

    boolean canDelete() {
      return publicProjectId == null && !WORKBENCH_EDITOR.equals(role) && !GUEST_EDITOR.equals(role);
    }

    void requireDelete() {
      if (!canDelete()) throw deletionForbidden();
    }

    public boolean canAccess(String projectType) {
      return admin() || switch (projectType) {
        case "2d" -> access2d;
        case "3d" -> access3d;
        default -> throw new IllegalArgumentException("Unknown project type: " + projectType);
      };
    }

    public List<String> modules() {
      List<String> granted = new ArrayList<>(2);
      if (canAccess("2d")) granted.add("2d");
      if (canAccess("3d")) granted.add("3d");
      return granted;
    }

    public ObjectNode present() {
      return Json.obj(
          "id",
          id,
          "email",
          email,
          "loginName",
          loginName,
          "displayName",
          displayName,
          "roles",
          List.of(role),
          "modules",
          modules(),
          "capabilities",
          Json.obj("canCreateProject", newProjectRole().isPresent() && !modules().isEmpty(),
              "canDelete", canDelete(), "canManageUsers", admin(), "canAccess2D", canAccess("2d"),
              "canAccess3D", canAccess("3d")));
    }
  }

  final WorkbenchOAuth workbench;
  final JdbcTemplate db;
  final PasswordEncoder passwords;
  final TransactionTemplate tx;
  final String bootstrapToken, defaultTenant;
  final boolean secureCookie;
  final String dummyPassword;

  public Auth(
      JdbcTemplate db,
      PasswordEncoder passwords,
      TransactionTemplate tx,
      @Value("${twin.bootstrap-token}") String token,
      @Value("${twin.default-tenant}") String tenant,
      @Value("${twin.secure-cookie}") boolean secure, WorkbenchOAuth workbench) {
    this.workbench = workbench;
    this.db = db;
    this.passwords = passwords;
    this.tx = tx;
    this.bootstrapToken = token;
    this.defaultTenant = tenant;
    this.secureCookie = secure || TwinTransport.STRICT;
    if (token.length() < 32)
      throw new IllegalStateException(
          "BOOTSTRAP_TOKEN must contain at least 32 random characters.");
    dummyPassword = passwords.encode(randomToken());
  }

  static String randomToken() {
    byte[] b = new byte[32];
    new SecureRandom().nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  public static String hash(String s) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static User readUser(java.sql.ResultSet row) throws java.sql.SQLException {
    return new User(row.getString("id"), row.getString("tenant_id"), row.getString("email"),
        row.getString("login_name"), row.getString("display_name"), row.getString("role"),
        row.getBoolean("can_access_2d"), row.getBoolean("can_access_3d"));
  }

  private record Session(User user, String subject, String issuer, String client, boolean checkDue) {}

  public User fromToken(String token) {
    if (token == null) throw new ApiException(401, "unauthenticated", "Please sign in.");
    String tokenHash = hash(token);
    var rows = db.query("""
        SELECT u.*, s.workbench_subject, c.issuer, c.client_id,
               s.workbench_checked_at <= now() - interval '60 seconds' AS check_due
        FROM sessions s JOIN users u ON u.id=s.user_id AND u.tenant_id=s.tenant_id
        LEFT JOIN workbench_demo_clients c ON c.tenant_id=s.tenant_id AND c.user_id=s.user_id
        WHERE s.token_hash=? AND s.expires_at>now() AND u.active
        """, (r,i) -> new Session(readUser(r), r.getString("workbench_subject"), r.getString("issuer"),
            r.getString("client_id"), r.getBoolean("check_due")), tokenHash);
    if (rows.isEmpty())
      throw new ApiException(401, "unauthenticated", "Session expired or was revoked.");
    var session = rows.getFirst();
    if (session.subject() != null) {
      if (workbench.issuer == null || !workbench.issuer.toString().equals(session.issuer())
          || !workbench.clientId.equals(session.client())
          || (session.checkDue() && !workbench.entitled(session.subject()))) {
        db.update("DELETE FROM sessions WHERE token_hash=?", tokenHash);
        throw new ApiException(401, "workbench_access_revoked", "工作台授权已撤销，请从工作台重新进入。");
      }
      if (session.checkDue())
        db.update("UPDATE sessions SET workbench_checked_at=now() WHERE token_hash=?", tokenHash);
      return session.user().asWorkbenchEditor();
    }
    return session.user();
  }

  // Workbench OAuth grants distinct people sessions on one shared viewer account.
  // Derive the private namespace from the authenticated session, never from the request body.
  static String ownerScope(JdbcTemplate db, Auth.User user, String token) {
    if (!"workbench_editor".equals(user.role())) return "";
    if (token == null) throw new ApiException(401, "unauthenticated", "请重新登录。");
    var scopes = db.queryForList("""
        SELECT json_build_array(c.issuer,c.client_id,s.workbench_subject)::text
        FROM sessions s JOIN workbench_demo_clients c
          ON c.tenant_id=s.tenant_id AND c.user_id=s.user_id
        WHERE s.token_hash=? AND s.tenant_id=? AND s.user_id=?
          AND s.workbench_subject IS NOT NULL AND s.expires_at>now()
        """, String.class, Auth.hash(token), user.tenant(), user.id());
    if (scopes.size() != 1) throw new ApiException(401, "unauthenticated", "工作台会话已失效，请重新登录。");
    return Auth.hash(scopes.getFirst());
  }

  public String token(HttpServletRequest r) {
    if (r.getCookies() != null)
      for (Cookie c : r.getCookies()) if (c.getName().equals(COOKIE)) return c.getValue();
    return null;
  }

  public User require(HttpServletRequest r) {
    var user = fromToken(token(r));
    r.setAttribute(AuditTrail.ACTOR,user);
    if ("DELETE".equals(r.getMethod())) user.requireDelete();
    return user;
  }

  public User admin(HttpServletRequest r) {
    User u = require(r);
    if (!u.admin())
      throw new ApiException(403, "forbidden", "Tenant administrator permission is required.");
    return u;
  }

  public void audit(User u, String project, String action, Object details) {
    String remark = null;
    if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
        instanceof org.springframework.web.context.request.ServletRequestAttributes attrs) {
      attrs.getRequest().setAttribute(AuditTrail.ACTOR,u);
      remark=AuditTrail.remark(attrs.getRequest());
    }
    db.update(
        "INSERT INTO audit_events(tenant_id,user_id,project_id,action,request_id,details,remark,operator_name,account)"
            + " VALUES(?,?,?,?,?,?::jsonb,?,?,?)",
        u.tenant(),
        u.id(),
        project,
        action,
        Optional.ofNullable(org.slf4j.MDC.get("requestId")).orElse("background"),
        Json.M.valueToTree(details).toString(),remark,u.displayName(),
        u.loginName()==null || u.loginName().isBlank() ? u.email() : u.loginName());
  }

  boolean setupRequired() {
    return db.queryForObject("SELECT count(*)=0 FROM users", Boolean.class);
  }

  static List<String> validateModules(JsonNode body) {
    JsonNode modules = body.get("modules");
    Json.require(modules != null && modules.isArray(), "modules must be an array of 2d and/or 3d.");
    LinkedHashSet<String> granted = new LinkedHashSet<>();
    for (JsonNode module : modules) {
      Json.require(module.isTextual() && Set.of("2d", "3d").contains(module.textValue()),
          "modules contains an unknown project type.");
      Json.require(granted.add(module.textValue()), "modules contains a duplicate project type.");
    }
    return List.copyOf(granted);
  }

  static String validateEmail(JsonNode body) {
    String email = Json.text(body, "email", 3, 254).toLowerCase(Locale.ROOT);
    Json.require(email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+"), "Invalid email.");
    return email;
  }

  static String validateLoginName(JsonNode body) {
    String login = Json.text(body, "loginName", 3, 64).toLowerCase(Locale.ROOT);
    Json.require(login.matches("[a-z][a-z0-9._-]{2,63}"), "Invalid loginName.");
    return login;
  }

  static String validateDisplayName(JsonNode body) {
    return Json.text(body, "displayName", 2, 80);
  }

  static String validateRole(JsonNode body) {
    String role = Json.text(body, "role", 1, 40);
    Json.require(ASSIGNABLE_ROLES.contains(role), "Invalid role.");
    return role;
  }

  static String validatePassword(JsonNode body) {
    JsonNode password = body.path("password");
    Json.require(password.isTextual() && password.textValue().length() >= 12
        && password.textValue().length() <= 256, "Password must contain 12–256 characters.");
    return password.textValue();
  }

  User create(String tenant, JsonNode body, String forcedLogin, String forcedRole) {
    String email = validateEmail(body);
    String login = forcedLogin == null ? validateLoginName(body) : forcedLogin;
    String display = validateDisplayName(body);
    String password = validatePassword(body);
    String role = forcedRole == null ? validateRole(body) : forcedRole;
    List<String> modules = forcedRole != null ? List.of("2d", "3d") : validateModules(body);
    Json.require(!role.equals("platform_admin") || modules.containsAll(List.of("2d", "3d")),
        "Platform administrators must have both modules.");
    User u = new User(Json.id(), tenant, email, login, display, role,
        modules.contains("2d"), modules.contains("3d"));
    db.update(
        "INSERT INTO users(id,tenant_id,email,login_name,display_name,password_hash,role,can_access_2d,can_access_3d)"
            + " VALUES(?,?,?,?,?,?,?,?,?)",
        u.id(),
        tenant,
        email,
        login,
        display,
        passwords.encode(password),
        role,
        u.access2d(),
        u.access3d());
    return u;
  }

  void issue(User u, HttpServletResponse s) {
    cookie(s, createSession(u, null), Duration.ofHours(24));
  }

  String createSession(User u, String subject) {
    String token = randomToken();
    db.update("""
        INSERT INTO sessions(token_hash,tenant_id,user_id,expires_at,workbench_subject,workbench_checked_at)
        VALUES(?,?,?,now()+interval '24 hours',?,CASE WHEN ?::text IS NULL THEN NULL ELSE now() END)
        """, hash(token), u.tenant(), u.id(), subject, subject);
    return token;
  }

  void cookie(HttpServletResponse s, String token, Duration age) {
    s.addHeader(
        HttpHeaders.SET_COOKIE,
        ResponseCookie.from(COOKIE, token)
            .httpOnly(true)
            .secure(secureCookie)
            .sameSite("Lax")
            .path("/")
            .maxAge(age)
            .build()
            .toString());
  }
}

@RestController
@RequestMapping("/api/v1")
class AuthController {
  final Auth a;

  AuthController(Auth a) {
    this.a = a;
  }

  private ObjectNode managedUser(Map<String, Object> row) {
    String role = (String) row.get("role");
    boolean active = Boolean.TRUE.equals(row.get("active"));
    return Json.obj("id", row.get("id"), "loginName", row.get("login_name"),
        "email", row.get("email"), "displayName", row.get("display_name"),
        "role", role, "modules", role.equals("platform_admin") ? List.of("2d", "3d")
            : moduleList(Boolean.TRUE.equals(row.get("can_access_2d")),
                Boolean.TRUE.equals(row.get("can_access_3d"))),
        "active", active);
  }

  private Map<String, Object> requireManagedUser(Auth.User actor, String id) {
    var rows = a.db.queryForList("SELECT * FROM users WHERE tenant_id=? AND id=?", actor.tenant(), id);
    if (rows.isEmpty()) throw new ApiException(404, "user_not_found", "User not found.");
    return rows.getFirst();
  }

  private void lockTenant(Auth.User actor) {
    a.db.queryForList("SELECT id FROM tenants WHERE id=? FOR UPDATE", actor.tenant());
  }

  private void requireAnotherActiveAdmin(Auth.User actor) {
    Integer count = a.db.queryForObject(
        "SELECT count(*) FROM users WHERE tenant_id=? AND role='platform_admin' AND active",
        Integer.class, actor.tenant());
    if (count == null || count <= 1)
      throw new ApiException(409, "last_admin_required", "The last active administrator cannot be removed.");
  }

  @AuditRemark("检查初始化状态")
  @GetMapping("/auth/bootstrap-status")
  Object status() {
    return Json.obj("setupRequired", a.setupRequired());
  }

  @AuditRemark("初始化平台")
  @PostMapping("/auth/bootstrap")
  @ResponseStatus(HttpStatus.CREATED)
  Object bootstrap(
      @RequestBody JsonNode body,
      @RequestHeader(value = "X-Bootstrap-Token", defaultValue = "") String token,
      HttpServletResponse s) {
    if (!MessageDigest.isEqual(
        token.getBytes(StandardCharsets.UTF_8), a.bootstrapToken.getBytes(StandardCharsets.UTF_8)))
      throw new ApiException(403, "invalid_bootstrap_token", "Invalid initialization token.");
    return a.tx.execute(
        st -> {
          a.db.execute("SELECT pg_advisory_xact_lock(746391)");
          if (!a.setupRequired())
            throw new ApiException(409, "already_initialized", "Installation already initialized.");
          a.db.update(
              "INSERT INTO tenants(id,name) VALUES(?,?)", a.defaultTenant, "Local installation");
          Auth.User u = a.create(a.defaultTenant, body, "admin", "platform_admin");
          a.issue(u, s);
          a.audit(u, null, "installation.bootstrap", Json.obj());
          return Json.obj("user", u.present());
        });
  }

  @AuditRemark("登录平台")
  @PostMapping("/auth/login")
  Object login(@RequestBody JsonNode body, HttpServletRequest r, HttpServletResponse s) {
    String identifier =
        body.has("identifier")
            ? Json.text(body, "identifier", 1, 254)
            : Json.text(body, "email", 1, 254);
    identifier = identifier.toLowerCase(Locale.ROOT);
    String tenant = body.has("tenant") ? Json.text(body, "tenant", 1, 80) : a.defaultTenant;
    // Persistent, atomic attempt budget across API replicas. No forwarded IP headers are trusted.
    String key = Auth.hash(r.getRemoteAddr() + ":" + tenant + ":" + identifier);
    Integer tries =
        a.db.queryForObject(
            "INSERT INTO login_attempts(key_hash,attempts,resets_at) VALUES(?,1,now()+interval '15"
                + " minutes') ON CONFLICT(key_hash) DO UPDATE SET attempts=CASE WHEN"
                + " login_attempts.resets_at<now() THEN 1 ELSE login_attempts.attempts+1"
                + " END,resets_at=CASE WHEN login_attempts.resets_at<now() THEN now()+interval '15"
                + " minutes' ELSE login_attempts.resets_at END RETURNING attempts",
            Integer.class,
            key);
    if (tries > 20)
      throw new ApiException(
          429, "login_rate_limited", "Too many login attempts; retry after 15 minutes.");
    String password = body.path("password").asText("");
    Json.require(password.length() <= 256, "Password too long.");
    var rows =
        a.db.queryForList(
            "SELECT * FROM users WHERE tenant_id=? AND (login_name=? OR email=?) AND active",
            tenant,
            identifier,
            identifier);
    String hash = rows.isEmpty() ? a.dummyPassword : (String) rows.getFirst().get("password_hash");
    boolean valid = a.passwords.matches(password, hash);
    if (rows.isEmpty() || !valid)
      throw new ApiException(401, "invalid_credentials", "Invalid account or password.");
    var row = rows.getFirst();
    Auth.User u =
        new Auth.User(
            (String) row.get("id"),
            tenant,
            (String) row.get("email"),
            (String) row.get("login_name"),
            (String) row.get("display_name"),
            (String) row.get("role"),
            (Boolean) row.get("can_access_2d"),
            (Boolean) row.get("can_access_3d"));
    a.db.update("DELETE FROM login_attempts WHERE key_hash=?", key);
    a.issue(u, s);
    a.audit(u, null, "auth.login", Json.obj());
    return Json.obj("user", u.present());
  }

  @AuditRemark("查看当前账号")
  @GetMapping("/auth/me")
  Object me(HttpServletRequest r) {
    return Json.obj("user", a.require(r).present());
  }

  @AuditRemark("退出登录")
  @PostMapping("/auth/logout")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void logout(HttpServletRequest r, HttpServletResponse s) {
    String token = a.token(r);
    if (token != null) {
      try { a.require(r); } catch (ApiException ignored) { /* expired session */ }
      a.db.update("DELETE FROM sessions WHERE token_hash=?", Auth.hash(token));
    }
    a.cookie(s, "", Duration.ZERO);
  }

  @AuditRemark("查看用户列表")
  @GetMapping("/users")
  Object users(HttpServletRequest r) {
    Auth.User u = a.admin(r);
    return Json.obj("assignableRoles", Auth.ASSIGNABLE_ROLES, "users", a.db.queryForList(
        "SELECT * FROM users WHERE tenant_id=? ORDER BY created_at", u.tenant())
        .stream().map(this::managedUser).toList());
  }

  @AuditRemark("查看用户资料")
  @GetMapping("/users/{id}")
  Object user(@PathVariable String id, HttpServletRequest r) {
    Auth.User actor = a.admin(r);
    return Json.obj("user", managedUser(requireManagedUser(actor, id)));
  }

  private static List<String> moduleList(boolean access2d, boolean access3d) {
    List<String> modules = new ArrayList<>(2);
    if (access2d) modules.add("2d");
    if (access3d) modules.add("3d");
    return modules;
  }

  @AuditRemark("创建用户")
  @PostMapping("/users")
  @ResponseStatus(HttpStatus.CREATED)
  Object create(@RequestBody JsonNode b, HttpServletRequest r) {
    Auth.User u = a.admin(r);
    return a.tx.execute(
        st -> {
          Auth.User added = a.create(u.tenant(), b, null, null);
          a.audit(u, null, "user.create", Json.obj("userId", added.id()));
          return Json.obj("user", added.present());
        });
  }

  @AuditRemark("修改用户资料及权限")
  @PutMapping("/users/{id}")
  Object update(@PathVariable String id, @RequestBody JsonNode b, HttpServletRequest r) {
    Auth.User actor = a.admin(r);
    String email = Auth.validateEmail(b);
    String login = Auth.validateLoginName(b);
    String display = Auth.validateDisplayName(b);
    String role = Auth.validateRole(b);
    List<String> modules = Auth.validateModules(b);
    Json.require(!role.equals("platform_admin") || modules.containsAll(List.of("2d", "3d")),
        "Platform administrators must have both modules.");
    String password = b.has("password") ? Auth.validatePassword(b) : null;
    return a.tx.execute(st -> {
      lockTenant(actor);
      var rows = a.db.queryForList("SELECT * FROM users WHERE tenant_id=? AND id=? FOR UPDATE",
          actor.tenant(), id);
      if (rows.isEmpty()) throw new ApiException(404, "user_not_found", "User not found.");
      var current = rows.getFirst();
      if (!Boolean.TRUE.equals(current.get("active")))
        throw new ApiException(409, "user_inactive", "Restore the account before editing it.");
      if (actor.id().equals(id) && !role.equals("platform_admin"))
        throw new ApiException(403, "self_admin_required", "You cannot remove your own administrator role.");
      if ("platform_admin".equals(current.get("role")) && !role.equals("platform_admin"))
        requireAnotherActiveAdmin(actor);
      String hash = password == null ? (String) current.get("password_hash") : a.passwords.encode(password);
      a.db.update("UPDATE users SET email=?,login_name=?,display_name=?,role=?,can_access_2d=?,"
              + "can_access_3d=?,password_hash=? WHERE tenant_id=? AND id=?",
          email, login, display, role, modules.contains("2d"), modules.contains("3d"),
          hash, actor.tenant(), id);
      if (password != null)
        a.db.update("DELETE FROM sessions WHERE tenant_id=? AND user_id=?", actor.tenant(), id);
      a.audit(actor, null, "user.updated", Json.obj("userId", id, "previousRole", current.get("role"), "role", role,
          "modules", modules, "passwordReset", password != null));
      return Json.obj("user", managedUser(requireManagedUser(actor, id)));
    });
  }

  @AuditRemark("停用用户")
  @DeleteMapping("/users/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void delete(@PathVariable String id, HttpServletRequest r) {
    Auth.User actor = a.admin(r);
    a.tx.executeWithoutResult(st -> {
      lockTenant(actor);
      var rows = a.db.queryForList("SELECT role,active FROM users WHERE tenant_id=? AND id=? FOR UPDATE",
          actor.tenant(), id);
      if (rows.isEmpty()) throw new ApiException(404, "user_not_found", "User not found.");
      if (actor.id().equals(id))
        throw new ApiException(403, "self_delete_forbidden", "You cannot delete your own account.");
      if (!Boolean.TRUE.equals(rows.getFirst().get("active")))
        throw new ApiException(409, "user_inactive", "The account is already deleted.");
      if ("platform_admin".equals(rows.getFirst().get("role"))) requireAnotherActiveAdmin(actor);
      a.db.update("UPDATE users SET active=false WHERE tenant_id=? AND id=?", actor.tenant(), id);
      a.db.update("DELETE FROM sessions WHERE tenant_id=? AND user_id=?", actor.tenant(), id);
      a.audit(actor, null, "user.deleted", Json.obj("userId", id));
    });
  }

  @AuditRemark("恢复用户")
  @PostMapping("/users/{id}/restore")
  Object restore(@PathVariable String id, HttpServletRequest r) {
    Auth.User actor = a.admin(r);
    return a.tx.execute(st -> {
      var rows = a.db.queryForList("SELECT active FROM users WHERE tenant_id=? AND id=? FOR UPDATE",
          actor.tenant(), id);
      if (rows.isEmpty()) throw new ApiException(404, "user_not_found", "User not found.");
      if (Boolean.TRUE.equals(rows.getFirst().get("active")))
        throw new ApiException(409, "user_active", "The account is already active.");
      a.db.update("UPDATE users SET active=true WHERE tenant_id=? AND id=?", actor.tenant(), id);
      a.audit(actor, null, "user.restored", Json.obj("userId", id));
      return Json.obj("user", managedUser(requireManagedUser(actor, id)));
    });
  }

  @AuditRemark("调整模块权限")
  @PatchMapping("/users/{id}/modules")
  Object modules(@PathVariable String id, @RequestBody JsonNode b, HttpServletRequest r) {
    Auth.User actor = a.admin(r);
    List<String> modules = Auth.validateModules(b);
    return a.tx.execute(st -> {
      var rows = a.db.queryForList(
          "SELECT role,active,can_access_2d,can_access_3d FROM users WHERE tenant_id=? AND id=? FOR UPDATE", actor.tenant(), id);
      if (rows.isEmpty()) throw new ApiException(404, "user_not_found", "User not found.");
      if (!Boolean.TRUE.equals(rows.getFirst().get("active")))
        throw new ApiException(409, "user_inactive", "Restore the account before editing it.");
      if ("platform_admin".equals(rows.getFirst().get("role")))
        throw new ApiException(403, "admin_modules_fixed", "Platform administrators have both modules.");
      a.db.update("UPDATE users SET can_access_2d=?,can_access_3d=? WHERE tenant_id=? AND id=?",
          modules.contains("2d"), modules.contains("3d"), actor.tenant(), id);
      a.audit(actor, null, "user.modules_changed", Json.obj("userId", id, "modules", modules,
          "before",Json.obj("2d",rows.getFirst().get("can_access_2d"),"3d",rows.getFirst().get("can_access_3d"))));
      return Json.obj("userId", id, "modules", modules);
    });
  }

  @AuditRemark("撤销登录会话")
  @PostMapping("/users/{id}/revoke-sessions")
  Object revoke(@PathVariable String id, HttpServletRequest r) {
    Auth.User u = a.admin(r);
    int n = a.db.update("DELETE FROM sessions WHERE tenant_id=? AND user_id=?", u.tenant(), id);
    a.audit(u, null, "user.revoke_sessions", Json.obj("userId", id));
    return Json.obj("revoked", n);
  }
}

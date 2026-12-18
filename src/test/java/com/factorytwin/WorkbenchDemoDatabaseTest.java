package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.core.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import jakarta.servlet.http.Cookie;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

/** Opt in with a fresh, disposable PostgreSQL database, as in SiteCaptureDatabaseTest. */
@EnabledIfEnvironmentVariable(named="TWIN_WORKBENCH_TEST_JDBC_URL", matches=".+")
class WorkbenchDemoDatabaseTest {
  @Test void concurrentAuthorizationsShareOnlyDemoDataAndSessionsRevokeIndividually() throws Exception {
    var source = new DriverManagerDataSource(System.getenv("TWIN_WORKBENCH_TEST_JDBC_URL"));
    var db = new JdbcTemplate(source);
    assertEquals(0, db.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema='public'",
        Integer.class), "Integration database must be empty and disposable.");
    Flyway.configure().dataSource(source).load().migrate();
    var oauth = spy(new WorkbenchOAuth(new MockEnvironment()
        .withProperty("TWIN_WORKBENCH_URL","https://portal.example/")
        .withProperty("TWIN_PUBLIC_URL","https://portal.example/dtwin/")
        .withProperty("TWIN_WORKBENCH_CLIENT_ID","kingdom-dtwin")
        .withProperty("TWIN_WORKBENCH_CLIENT_SECRET","test-instance-secret")));
    doReturn("one").when(oauth).exchange("code-one");
    doReturn("two").when(oauth).exchange("code-two");
    var auth = new Auth(db,new BCryptPasswordEncoder(4),new TransactionTemplate(new DataSourceTransactionManager(source)),
        "x".repeat(32),"normal",false,oauth);
    db.update("INSERT INTO tenants(id,name) VALUES('normal','Normal installation')");
    var admin = auth.create("normal",Json.obj("email","admin@example.invalid","displayName","Admin","password",Auth.randomToken()),
        "admin","platform_admin");
    db.update("INSERT INTO projects(id,tenant_id,name,project_type) VALUES('existing','normal','Customer project','3d')");
    var redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked") ValueOperations<String,String> values = mock(ValueOperations.class);
    when(redis.opsForValue()).thenReturn(values);
    when(values.getAndDelete(anyString())).thenReturn("pending");
    var endpoint = new WorkbenchLogin(auth,oauth,redis);
    String first, second;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a = pool.submit(() -> enter(endpoint, "code-one"));
      var b = pool.submit(() -> enter(endpoint, "code-two"));
      first = a.get(10,TimeUnit.SECONDS);
      second = b.get(10,TimeUnit.SECONDS);
    }
    var editor = auth.fromToken(first);
    assertEquals(editor, auth.fromToken(second));
    var capabilities = editor.present().path("capabilities");
    assertTrue(capabilities.path("canCreateProject").asBoolean());
    assertFalse(capabilities.required("canDelete").asBoolean());
    assertFalse(capabilities.path("canManageUsers").asBoolean());
    assertFalse(editor.admin());
    assertNotEquals(first,second);
    assertNotEquals("normal",editor.tenant());
    assertEquals(Set.of("模拟生产车间","模拟生产运营看板"),new HashSet<>(db.queryForList(
        "SELECT p.name FROM projects p JOIN project_members m ON p.id=m.project_id WHERE m.user_id=? AND m.role='viewer'",
        String.class,editor.id())));
    assertEquals(1,db.queryForObject("SELECT count(*) FROM workbench_demo_clients",Integer.class));
    var projects = new Projects(db,auth,auth.tx,mock(ProjectCovers.class),new Contracts());
    assertEquals(404,assertThrows(ApiException.class, () -> projects.access(editor,"existing",false)).status);
    String scene = db.queryForObject("SELECT id FROM projects WHERE tenant_id=? AND project_type='3d'",String.class,editor.tenant());
    var controller = new ProjectController(projects);
    var request = new MockHttpServletRequest();
    request.setCookies(new Cookie(Auth.COOKIE,first));
    request.setMethod("GET");
    var list = (JsonNode) controller.list(request, null, 0);
    assertEquals(2, list.path("projects").size());
    list.path("projects").forEach(p -> assertEquals("editor",p.path("projectRole").asText()));
    assertEquals("editor", projects.access(editor,scene,true).path("projectRole").asText());
    assertEquals(403,assertThrows(ApiException.class, () -> projects.owner(editor,scene)).status);
    verifySharedEdits(projects, editor, auth.fromToken(second), scene);
    request.setMethod("POST");
    var created = (JsonNode) controller.create(Json.obj("name","New scene","projectType","3d"),request);
    assertEquals("editor",created.path("project").path("projectRole").asText());
    request.setMethod("DELETE");
    assertEquals(403,assertThrows(ApiException.class, () -> auth.require(request)).status);
    var identity = db.query("SELECT * FROM users WHERE id=?", (r,i) -> Auth.readUser(r), editor.id()).getFirst();
    assertEquals(403,assertThrows(ApiException.class, () -> projects.access(identity,scene,true)).status);
    assertFalse(identity.present().path("capabilities").path("canCreateProject").asBoolean());

    db.update("UPDATE sessions SET workbench_checked_at=now()-interval '1 hour' WHERE workbench_subject='one'");
    doReturn(false).when(oauth).entitled("one");
    assertEquals("workbench_access_revoked",assertThrows(ApiException.class, () -> auth.fromToken(first)).code);
    assertEquals(editor,auth.fromToken(second));
    verifyPasswordGuest(projects,admin,scene);
  }

  private void verifyPasswordGuest(Projects projects, Auth.User admin, String workbenchScene) {
    var auth = projects.auth;
    var users = new AuthController(auth);
    var controller = new ProjectController(projects);
    var password = Auth.randomToken();
    var profile = Json.obj("email","guest@example.invalid","loginName","guest",
        "displayName","Guest","role","viewer","modules",List.of("2d","3d"));
    var account = auth.create("normal", profile.deepCopy().put("password",password), null, null);
    var adminRequest = new MockHttpServletRequest();
    adminRequest.setCookies(new Cookie(Auth.COOKIE,auth.createSession(admin,null)));
    var roles = ((JsonNode) users.users(adminRequest)).required("assignableRoles");
    assertEquals(Json.M.valueToTree(Auth.ASSIGNABLE_ROLES),roles);
    assertFalse(Auth.ASSIGNABLE_ROLES.contains("workbench_editor"));
    assertFalse(account.present().path("capabilities").required("canCreateProject").asBoolean());
    users.update(account.id(),profile.put("role","guest_editor"),adminRequest);
    var request = new MockHttpServletRequest();
    var response = new MockHttpServletResponse();
    request.setMethod("POST");
    var login = (JsonNode) users.login(Json.obj("identifier","guest","password",password),request,response);
    request.setCookies(response.getCookie(Auth.COOKIE));
    var guest = auth.require(request);
    assertEquals(account.id(),guest.id());
    assertEquals("guest_editor",guest.role());
    assertEquals(guest.present(),login.path("user"));
    var caps = guest.present().required("capabilities");
    assertTrue(caps.required("canCreateProject").asBoolean());
    assertFalse(caps.required("canDelete").asBoolean());
    assertFalse(caps.required("canManageUsers").asBoolean());
    assertEquals(403,assertThrows(ApiException.class, () -> users.users(request)).status);
    for (var id : List.of("existing",workbenchScene))
      assertEquals(404,assertThrows(ApiException.class, () -> projects.access(guest,id,false)).status);
    for (var type : List.of("2d","3d")) {
      var result = (JsonNode) controller.create(Json.obj("name","Guest "+type,"projectType",type),request);
      String id = result.path("project").required("id").asText();
      assertEquals("editor",projects.access(guest,id,true).required("projectRole").asText());
      assertEquals(403,assertThrows(ApiException.class, () -> projects.owner(guest,id)).status);
      controller.rename(id,Json.obj("name","Edited "+type),request);
      assertEquals("Edited "+type,projects.access(guest,id,false).required("name").asText());
      var docs = new Documents(projects,projects.contracts,projects.covers);
      boolean scene = type.equals("3d");
      var remove = Json.obj("expectedRevision",0,scene ? "deleteInstanceIds" : "deleteNodeIds",List.of("test"),
          scene ? "upsertInstances" : "upsertNodes",List.of());
      assertEquals("deletion_forbidden",assertThrows(ApiException.class,
          () -> docs.patch(guest,id,scene ? "scene" : "canvas",remove)).code);
      projects.db.update("UPDATE project_members SET role='viewer' WHERE project_id=? AND user_id=?",id,guest.id());
      assertEquals("project_write_forbidden", assertThrows(ApiException.class, () -> projects.access(guest,id,true)).code);
      projects.db.update("UPDATE project_members SET role='owner' WHERE project_id=? AND user_id=?",id,guest.id());
      assertEquals("editor",projects.access(guest,id,true).required("projectRole").asText());
    }
    request.setMethod("DELETE");
    assertEquals("deletion_forbidden",assertThrows(ApiException.class, () -> auth.require(request)).code);
    profile.putArray("modules").add("2d");
    users.update(account.id(),profile,adminRequest);
    request.setMethod("POST");
    assertEquals("module_access_denied",assertThrows(ApiException.class, () ->
        controller.create(Json.obj("name","No 3D","projectType","3d"),request)).code);
  }

  private void verifySharedEdits(Projects projects, Auth.User editor, Auth.User other, String scene) {
    var docs = new Documents(projects,projects.contracts,projects.covers);
    var original = docs.read(editor, scene, "scene");
    assertTrue(original.path("editable").asBoolean());
    var model = (ObjectNode)original.path("scene").path("instances").get(0);
    var change = Json.obj("expectedRevision",1,"upsertInstances",List.of(model.put("label","Edited model")),
        "deleteInstanceIds",List.of());
    docs.patch(editor, scene, "scene", change);
    var reloaded = docs.read(other,scene,"scene");
    assertEquals("Edited model",reloaded.path("scene").path("instances").get(0).path("label").asText());
    var remove = Json.obj("expectedRevision",2,"deleteInstanceIds",List.of(model.path("id").asText()),"upsertInstances",List.of());
    assertEquals(403,assertThrows(ApiException.class, () -> docs.patch(editor,scene,"scene",remove)).status);
    var assets = new Resources(projects, mock(ObjectStorage.class), projects.contracts);
    assertEquals(403, assertThrows(ApiException.class, () ->
        assets.delete(editor,scene,model.path("modelAssetId").asText(),true)).status);

    var fixtures = new SceneExtensionsContractTest();
    docs.patch(editor,scene,"scene",Json.obj("expectedRevision",2,
        "decorations",List.of(fixtures.decoration()),"staticMap",fixtures.map()));
    for (var patch : List.of(Json.obj("expectedRevision",3,"decorations",List.of()),
        Json.obj("expectedRevision",3,"staticMap",null))) {
      assertEquals("deletion_forbidden",assertThrows(ApiException.class,
          () -> docs.patch(editor,scene,"scene",patch)).code);
    }
    docs.patch(editor,scene,"scene",Json.obj("expectedRevision",3,
        "decorations",List.of(fixtures.decoration().put("label","Edited tree"))));

    String canvas = projects.db.queryForObject("SELECT id FROM projects WHERE tenant_id=? AND project_type='2d'",String.class, editor.tenant());
    var dashboard = docs.read(editor,canvas,"canvas");
    assertTrue(dashboard.path("editable").asBoolean());
    var nodes = dashboard.path("canvas").path("nodes");
    var node = (ObjectNode)nodes.get(0);
    String nodeId = node.path("id").asText();
    var move = Json.obj("expectedRevision",1,"upsertNodes",List.of(node.put("x",42)),"deleteNodeIds",List.of());
    docs.patch(editor,canvas,"canvas",move);
    assertEquals(42,docs.read(other,canvas,"canvas").path("canvas").path("nodes").get(0).path("x").asInt());
    var clear = Json.obj("expectedRevision",2,"deleteNodeIds",List.of(nodeId),"upsertNodes",List.of());
    assertEquals(403,assertThrows(ApiException.class, () -> docs.patch(editor,canvas,"canvas",clear)).status);
    var replacement = ((ObjectNode)nodes.get(1)).put("id",nodeId);
    var replace = Json.obj("expectedRevision",2,"upsertNodes",List.of(replacement),"deleteNodeIds",List.of());
    assertEquals("deletion_forbidden",assertThrows(ApiException.class,
        () -> docs.patch(editor,canvas,"canvas",replace)).code);
  }

  private String enter(WorkbenchLogin endpoint, String code) {
    String nonce = Auth.randomToken();
    var response = new MockHttpServletResponse();
    endpoint.callback(Auth.hash(nonce),code,"",nonce,response);
    assertEquals(302,response.getStatus());
    return response.getCookie(Auth.COOKIE).getValue();
  }
}

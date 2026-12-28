package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class BehaviorTreesTest {
  private static final String ID = "42501c4d-0f1d-49af-8982-71d023e6b1c4";
  private static final String URL = "/api/v1/behavior-trees";
  private final Auth auth = mock(Auth.class);
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final TransactionTemplate tx = mock(TransactionTemplate.class);
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final BehaviorTrees api = new BehaviorTrees(auth, db, tx);

  private void as(String id, String tenant, String role, boolean access) {
    when(auth.require(any())).thenReturn(new Auth.User(id, tenant, id + "@example.invalid",
        id, id, role, true, access));
  }

  private ObjectNode document() {
    return Json.obj("id", ID, "name", "温度判断", "nodes", List.of(
        Json.obj("id", "n1", "kind", "root", "name", "开始", "x", -3, "y", 1.5, "children", List.of("n2")),
        Json.obj("id", "n2", "kind", "condition", "name", "检查", "x", 100, "y", 0,
            "breakpoint", true, "key", "温度", "op", ">=", "value", 32, "children", List.of()),
        Json.obj("id", "n3", "kind", "subtree", "name", "待连接", "x", 1, "y", 2, "children", List.of()),
        Json.obj("id", "n4", "kind", "device", "name", "设备作业", "x", 5, "y", 6,
            "key", "温度", "children", List.of())),
        "variables", Json.obj("温度", 21.5), "bindings",
        Json.obj("温度", Json.obj("projectId", "p1", "versionId", "v1", "point", ".Frame.传感器")));
  }

  private ObjectNode input(int revision) {
    return Json.obj("revision", revision, "document", document());
  }

  @Test void enforcesAccountModuleAndEditPermissionsBeforeReadingOrWriting() {
    when(auth.require(any())).thenReturn(Auth.User.publicationReader("t", "p"));
    assertEquals(403, assertThrows(ApiException.class, () -> api.list(request)).status);
    as("u", "t", "delivery_manager", false);
    assertEquals(403, assertThrows(ApiException.class, () -> api.list(request)).status);
    as("u", "t", "viewer", true);
    assertEquals(403, assertThrows(ApiException.class, () -> api.save(ID, input(0), request)).status);
    assertEquals(403, assertThrows(ApiException.class, () -> api.delete(ID, "1", request)).status);
    as("guest", "t", "guest_editor", true);
    assertEquals(403, assertThrows(ApiException.class, () -> api.delete(ID, "1", request)).status);
    verifyNoInteractions(db, tx);
  }

  @Test void acceptsDisconnectedDraftsAndRejectsInvalidOrOversizedUserContent() {
    var doc = document();
    assertEquals(doc, Json.parse(BehaviorTrees.validate(ID, doc)));
    assertDoesNotThrow(() -> BehaviorTrees.validate(ID,
        Json.obj("id", ID, "name", "未命名", "nodes", List.of(), "variables", Json.obj())));
    invalid(doc.deepCopy().put("id", Json.id()));
    invalid(doc.deepCopy().put("name", "x".repeat(81)));
    invalid(doc.deepCopy().put("script", "not supported"));
    invalid(doc.deepCopy().set("variables", Json.obj("__proto__", 1)));
    invalid(doc.deepCopy().set("variables", Json.obj("温度", "22")));
    invalid(doc.deepCopy().set("variables", Json.obj("温度", Double.NaN)));
    invalid(doc.deepCopy().set("variables", Json.obj("unbound", 1)));
    invalid(doc.deepCopy().set("bindings", Json.obj("温度", Json.obj("point", "x"))));
    for (var patch : List.of(Json.obj("kind", "execute"), Json.obj("breakpoint", 1),
        Json.obj("id", "n2"), Json.obj("x", "1"), Json.obj("key", "constructor"),
        Json.obj("op", "eval"), Json.obj("children", List.of(1)), Json.obj("unknown", 1))) {
      var bad = doc.deepCopy();
      ((ObjectNode) bad.path("nodes").get(0)).setAll(patch);
      invalid(bad);
    }
    var many = doc.deepCopy();
    var variables = many.putObject("variables");
    for (int i = 0; i < 257; i++) variables.put("v" + i, i);
    invalid(many);
    var nodes = doc.putArray("nodes");
    for (int i = 0; i < 501; i++)
      nodes.add(Json.obj("id", "n" + i, "name", "日志", "x", i, "y", 0, "kind", "log", "children", List.of()));
    invalid(doc);
    nodes.remove(500);
    assertDoesNotThrow(() -> BehaviorTrees.validate(ID, doc));
    nodes.forEach(n -> ((ObjectNode) n).put("message", "字".repeat(200)));
    invalid(doc);
  }

  private static void invalid(ObjectNode doc) {
    assertEquals(400, assertThrows(ApiException.class, () -> BehaviorTrees.validate(ID, doc)).status);
  }

  @Test void httpContractRejectsStaleWritesWithoutAuditingThem() throws Exception {
    as("u", "t", "delivery_manager", true);
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    var mvc = MockMvcBuilders.standaloneSetup(api).setControllerAdvice(new Errors()).build();
    mvc.perform(get(URL)).andExpect(status().isOk()).andExpect(jsonPath("$.trees").isEmpty());
    mvc.perform(put(URL + "/" + ID).contentType("application/json").content(input(-1).toString()))
        .andExpect(status().isBadRequest());
    mvc.perform(put(URL + "/" + ID).contentType("application/json").content(input(2).toString()))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("behavior_tree_conflict"));
    mvc.perform(delete(URL + "/" + ID)).andExpect(status().isBadRequest());
    mvc.perform(delete(URL + "/" + ID + "?revision=2"))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("behavior_tree_conflict"));
    verify(auth, never()).audit(any(), any(), any(), any());
  }

  /** Opt in with an empty, disposable local PostgreSQL database only. */
  @Test
  @EnabledIfEnvironmentVariable(named = "TWIN_BEHAVIOR_TEST_JDBC_URL",
      matches = "jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/behavior_trees_test")
  void migratesAndKeepsDraftsPrivateEvenWhenTwoAccountsUseTheSameTreeId() {
    var source = new DriverManagerDataSource(System.getenv("TWIN_BEHAVIOR_TEST_JDBC_URL"),
        "postgres", System.getenv("TWIN_BEHAVIOR_TEST_PASSWORD"));
    var jdbc = new JdbcTemplate(source);
    assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema='public'",
        Integer.class), "Requires an empty, disposable test database");
    Flyway.configure().dataSource(source).target("19").load().migrate();
    jdbc.update("INSERT INTO tenants(id,name) VALUES('t','one'),('other','two')");
    for (var id : List.of("a", "b", "c"))
      jdbc.update("""
          INSERT INTO users(id,tenant_id,email,login_name,display_name,password_hash,role,can_access_3d)
          VALUES(?,?,?,?,?,'unused','delivery_manager',true)
          """, id, id.equals("c") ? "other" : "t", id + "@example.invalid", id, id);
    var flyway = Flyway.configure().dataSource(source).load();
    flyway.migrate();
    flyway.validate();
    var trees = new BehaviorTrees(auth, jdbc, new TransactionTemplate(new DataSourceTransactionManager(source)));
    as("a", "t", "delivery_manager", true);
    var saved = trees.save(ID, input(0), request).path("tree");
    assertEquals(1, saved.path("revision").asInt());
    assertEquals(document(), saved.path("document"));
    assertFalse(saved.path("updatedAt").asText().isBlank());
    assertEquals(409, assertThrows(ApiException.class, () -> trees.save(ID, input(0), request)).status);
    for (String owner : List.of("b", "c")) {
      as(owner, owner.equals("c") ? "other" : "t", "platform_admin", true);
      assertTrue(trees.list(request).path("trees").isEmpty());
      assertEquals(409, assertThrows(ApiException.class, () -> trees.save(ID, input(1), request)).status);
      assertEquals(409, assertThrows(ApiException.class, () -> trees.delete(ID, "1", request)).status);
      trees.save(ID, input(0).set("document", document().put("name", owner)), request);
    }

    as("a", "t", "delivery_manager", true);
    assertEquals(saved, trees.list(request).path("trees").get(0));
    var edit = input(1);
    ((ObjectNode) edit.path("document")).put("name", "已保存");
    assertEquals(2, trees.save(ID, edit, request).path("tree").path("revision").asInt());
    assertEquals(409, assertThrows(ApiException.class, () -> trees.save(ID, input(1), request)).status);
    assertEquals(409, assertThrows(ApiException.class, () -> trees.delete(ID, "1", request)).status);
    assertEquals(edit.path("document"), trees.list(request).at("/trees/0/document"));
    assertTrue(trees.delete(ID, "2", request).path("deleted").asBoolean());
    assertTrue(trees.list(request).path("trees").isEmpty());
    assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM behavior_trees", Integer.class));

    jdbc.update("""
        INSERT INTO behavior_trees(tenant_id,owner_id,id,document)
        SELECT 't','a',id,jsonb_build_object('id',id) FROM
          (SELECT gen_random_uuid()::text id FROM generate_series(1,50)) AS ids
        """);
    assertEquals("behavior_tree_limit", assertThrows(ApiException.class, () -> trees.save(ID, input(0), request)).code);
    jdbc.update("DELETE FROM users WHERE id='a'");
    assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM behavior_trees", Integer.class));

    // Two OAuth subjects mapped to one viewer must never see or overwrite each other's drafts.
    jdbc.update("INSERT INTO workbench_demo_clients(issuer,client_id,tenant_id,user_id) VALUES('test','client','t','b')");
    jdbc.update("UPDATE users SET role='viewer' WHERE id='b'");
    as("b", "t", "workbench_editor", true);
    when(auth.token(request)).thenReturn("missing");
    assertEquals(401, assertThrows(ApiException.class, () -> trees.list(request)).status);
    for (var token : List.of("first", "second", "renewed")) {
      jdbc.update("""
          INSERT INTO sessions(token_hash,tenant_id,user_id,expires_at,workbench_subject,workbench_checked_at)
          VALUES(?,'t','b',now()+interval '1 hour',?,now())
          """, Auth.hash(token), token.equals("renewed") ? "first" : token);
      when(auth.token(request)).thenReturn(token);
      if (!token.equals("renewed")) {
        assertTrue(trees.list(request).path("trees").isEmpty());
        assertEquals(409, assertThrows(ApiException.class, () -> trees.save(ID, input(1), request)).status);
        trees.save(ID, input(0).set("document", document().put("name", token)), request);
      }
    }
    assertEquals("first", trees.list(request).at("/trees/0/document/name").asText());
    assertEquals(403, assertThrows(ApiException.class, () -> trees.delete(ID, "1", request)).status);
    as("b", "t", "viewer", true);
    assertEquals("b", trees.list(request).at("/trees/0/document/name").asText());
  }
}

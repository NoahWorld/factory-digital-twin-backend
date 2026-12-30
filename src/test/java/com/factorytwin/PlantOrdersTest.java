package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class PlantOrdersTest {
  private final Auth auth = mock(Auth.class);
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final TransactionTemplate tx = mock(TransactionTemplate.class);
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final PlantOrders api = controller(db,tx);
  private final ArrayNode frames = (ArrayNode) Json.parse("""
      [
        {"id":"f1","controller":true,"objects":[{"id":"d","type":"Drain"}]},
        {"id":"line","parentId":"f1","objects":[
          {"id":"d","type":"Drain"},{"id":"spare","type":"Drain"},
          {"id":"work","type":"Station","parameters":[{"key":"ProcTime","value":"30"},{"key":"SetupTime","value":"5"}]}
        ]},
        {"id":"template","objects":[{"id":"d","type":"Drain"}]}
      ]
      """);

  private PlantOrders controller(JdbcTemplate jdbc, TransactionTemplate transactions) {
    return new PlantOrders(new PlantProjects(jdbc,transactions,auth,mock(PlantFiles.class)),auth,jdbc,transactions);
  }

  private void as(String role) {
    when(auth.require(any())).thenReturn(new Auth.User("u","t","u@example.invalid","u","u",role,true,true));
  }

  @BeforeEach void setup() {
    as("delivery_manager");
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    role("editor");
    when(db.queryForList(contains("FROM plant_versions"),eq("p"),eq(1)))
        .thenReturn(List.of(Map.of("id","v","status","ready","frames",frames.toString())));
  }

  private void role(String role) {
    when(db.queryForList(startsWith("SELECT p.id"),eq("u"),eq("t"),eq(false),eq("p")))
        .thenReturn(List.of(Map.of("role",role)));
  }

  private ObjectNode input() {
    return Json.obj("version",1,"frameId","line","changes",List.of(
        Json.obj("frameId","line","objectId","work","key","ProcTime","value",15),
        Json.obj("frameId","line","objectId","work","key","SetupTime","value",2)),
        "seconds",3600,"number","A1","quantity",1000,"planName","试算 A",
        "dueAt","2027-04-01T03:00:00.000Z","note","检查产能",
        "outlet",Json.obj("frameId","line","objectId","d"));
  }

  @Test void requiresProjectAccessAndDeletionRights() {
    role("viewer");
    assertTrue(api.list("p","1",request).path("orders").isEmpty());
    assertEquals(403,assertThrows(ApiException.class,() -> api.create("p",input(),request)).status);
    assertEquals(403,assertThrows(ApiException.class,() -> api.deleteOrder("p","id","1",request)).status);
    assertEquals(404,assertThrows(ApiException.class,() -> api.list("other","1",request)).status);
    role("editor");
    as("guest_editor");
    assertEquals(403,assertThrows(ApiException.class,() -> api.deleteOrder("p","id","1",request)).status);
    when(db.queryForList(contains("FROM plant_versions"),eq("p"),eq(1)))
        .thenReturn(List.of(Map.of("status","processing")));
    assertEquals(409,assertThrows(ApiException.class,() -> api.create("p",input(),request)).status);
    verify(db,never()).update(anyString(),any(Object[].class));
  }

  @Test void rejectsWrongScopeNonDrainAndChangesOutsideManifest() {
    for (var outlet : List.of(Json.obj("frameId","line","objectId","work"),
        Json.obj("frameId","f1","objectId","d"), Json.obj("frameId","line","objectId","missing"))) {
      assertThrows(ApiException.class, () -> api.create("p",input().set("outlet",outlet),request));
    }
    var other = Json.obj("frameId","template","objectId","d");
    assertThrows(ApiException.class, () -> api.create("p",input().put("frameId","all").set("outlet",other),request));
    var invalid = input();
    ((ObjectNode)invalid.at("/changes/0")).put("key","NotAParameter");
    assertThrows(ApiException.class, () -> api.create("p",invalid,request));
    verify(db,never()).update(anyString(),any(Object[].class));
  }

  @Test void invalidRequestsAndStaleRevisionsCannotChangeOrders() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(api).setControllerAdvice(new Errors()).build();
    String url = "/api/v1/plant-projects/p/orders";
    for (var body : List.of(input().put("quantity",0), input().put("quantity",1.5),
        input().put("seconds",86401),input().put("dueAt","2027-02-31T00:00:00Z"),
        input().put("number"," "),input().put("planName","a".repeat(65)),
        input().put("note","x".repeat(501)),input().put("revision",1),input().put("count",10))) {
      mvc.perform(post(url).contentType("application/json").content(body.toString()))
          .andExpect(status().isBadRequest());
    }
    mvc.perform(put(url+"/bad").contentType("application/json").content(input().put("revision",2).toString()))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("plant_order_conflict"));
    mvc.perform(delete(url+"/bad?revision=2")).andExpect(status().isConflict());
    verify(auth,never()).audit(any(),any(),any(),any());
  }

  /** Only runs with an explicitly provided empty, disposable PostgreSQL database. */
  @Test
  @EnabledIfEnvironmentVariable(named="TWIN_ORDER_TEST_JDBC_URL",
      matches="jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/orders_test")
  void targetsTrackOnlyTheExactTrialAndOutletAcrossRevisions() {
    var source = new DriverManagerDataSource(System.getenv("TWIN_ORDER_TEST_JDBC_URL"),
        "postgres",System.getenv("TWIN_ORDER_TEST_PASSWORD"));
    var jdbc = new JdbcTemplate(source);
    assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema='public'",
        Integer.class),"Requires an empty, disposable test database");
    Flyway.configure().dataSource(source).load().migrate();
    jdbc.update("INSERT INTO tenants(id,name) VALUES('t','tests')");
    jdbc.update("INSERT INTO plant_projects(id,tenant_id,name) VALUES('p','t','orders')");
    for (int version : List.of(1,2)) {
      jdbc.update("""
          INSERT INTO plant_versions(id,project_id,version,filename,object_key,source_bytes,status,frames)
          VALUES(?,'p',?,'test.spp',?,8,'ready',?::jsonb)
          ""","v"+version,version,"key-"+version,frames.toString());
    }
    as("platform_admin");
    var orders = controller(jdbc,new TransactionTemplate(new DataSourceTransactionManager(source)));
    var order = orders.create("p",input(),request).path("order");
    var id = order.path("id").asText();
    assertFalse(order.has("latest"));
    assertEquals(1,order.path("revision").asInt());
    assertEquals("2027-04-01T03:00:00Z",order.path("dueAt").asText());
    assertEquals(409,assertThrows(ApiException.class,() -> orders.create("p",input(),request)).status);
    orders.create("p",input().put("version",2),request);
    var changes = input().path("changes");
    var reversed = Json.M.createArrayNode().add(changes.get(1)).add(changes.get(0));
    String run = """
        INSERT INTO plant_runs(id,version_id,frame_id,seconds,changes,status,result)
        VALUES(?,?,?, ?,?::jsonb, 'ready',?::jsonb)
        """;
    String result = """
        {"scopes":[{"frameId":"f1","seconds":3600,"outputs":[
          {"frameId":"line","objectId":"d","count":0},{"frameId":"line","objectId":"spare","count":74}]}]}
        """;
    jdbc.update(run,"r1","v1","line",3600,reversed.toString(),result);
    jdbc.update(run,"r2","v1","line",7200,reversed.toString(),result);
    jdbc.update(run,"r3","v1","line",3600,"[]",result);
    jdbc.update(run,"r4","v1","all",3600,reversed.toString(),result);
    jdbc.update(run,"r5","v2","line",3600,reversed.toString(),result);
    var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
    var runs = new PlantRuns(new PlantProjects(jdbc,transactions,auth,mock(PlantFiles.class)),auth,jdbc,transactions);
    // r3 uses the original model parameters. Its title cannot change that identity.
    assertEquals("plant_baseline_protected",assertThrows(ApiException.class,()->runs.remove("p","r3",1,request)).code);
    runs.rename("p","r3",Json.obj("name","标准工况","revision",1),request);
    assertEquals("plant_baseline_protected",assertThrows(ApiException.class,()->runs.remove("p","r3",2,request)).code);
    assertEquals("标准工况",((ObjectNode)runs.get("p","r3",request)).at("/run/name").asText());
    var input = Json.obj("version",1,"frameId","line","seconds",3600,"changes",changes);
    var created = ((ObjectNode)runs.create("p",input,request)).path("run");
    var draftId = created.path("id").asText();
    var worker = new PlantWorker(jdbc,transactions,mock(PlantFiles.class),mock(PlantLive.class),"","api");
    var rename = Json.obj("name","  灌装提速  ","revision",1);
    assertEquals(409,assertThrows(ApiException.class,()->runs.remove("p",draftId,1,request)).status);
    assertEquals(409,assertThrows(ApiException.class,()->runs.rename("p",draftId,rename,request)).status);
    var job = ((ObjectNode)worker.claim(Json.obj("runs",true))).path("job");
    assertEquals(draftId,job.path("id").asText());
    request.addHeader("X-Plant-Lease",job.path("lease").asText());
    var output = (ObjectNode)Json.parse(result);
    output.putArray("warnings");
    worker.complete(draftId,Json.obj("result",output),request);
    assertTrue(((ObjectNode)runs.get("p",draftId,request)).at("/run/draftUntil").isTextual());
    assertFalse(((ObjectNode)runs.get("p",draftId,request)).at("/run/saved").booleanValue());
    assertEquals("r1",((ObjectNode)runs.match("p",input,request)).at("/run/id").asText());
    assertEquals("r1",orders.list("p","1",request).at("/orders/0/latest/id").asText());
    assertEquals(4,((ObjectNode)runs.list("p","1",false,request)).path("runs").size());
    var history = ((ObjectNode)runs.list("p","1",true,request)).path("runs");
    assertEquals(5,history.size());
    var preview = history.get(0);
    assertEquals(draftId,preview.path("id").asText());
    assertFalse(preview.path("saved").asBoolean(true));
    assertTrue(preview.path("draftUntil").isTextual());
    assertFalse(preview.has("result"));
    assertEquals(1,((ObjectNode)runs.list("p","2",true,request)).path("runs").size());
    assertEquals(400,assertThrows(ApiException.class,()->runs.rename("p",draftId,rename.deepCopy().put("name"," "),request)).status);
    runs.rename("p",draftId,rename,request);
    var renamed = ((ObjectNode)runs.get("p",draftId,request)).path("run");
    assertEquals("灌装提速",renamed.path("name").asText());
    assertEquals(2,renamed.path("revision").asInt());
    assertFalse(renamed.path("saved").asBoolean(true));
    assertEquals(409,assertThrows(ApiException.class,()->runs.remove("p",draftId,1,request)).status);
    assertEquals(409,assertThrows(ApiException.class,()->runs.rename("p",draftId,rename,request)).status);
    runs.save("p",draftId,request);
    runs.save("p",draftId,request);
    assertTrue(((ObjectNode)runs.match("p",input,request)).at("/run/saved").booleanValue());
    assertEquals(5,((ObjectNode)runs.list("p","1",false,request)).path("runs").size());
    var kept = ((ObjectNode)runs.list("p","1",true,request)).path("runs");
    assertEquals(5,kept.size());
    assertTrue(kept.get(0).path("saved").asBoolean());
    assertFalse(kept.get(0).has("draftUntil"));
    jdbc.update(run,"expired","v1","line",3600,reversed.toString(),result);
    jdbc.update("UPDATE plant_runs SET draft_until=now()-interval '1 minute' WHERE id='expired'");
    assertEquals(5,((ObjectNode)runs.list("p","1",true,request)).path("runs").size());
    runs.expireDrafts();
    assertThrows(ApiException.class,()->runs.get("p","expired",request));
    var latest = orders.list("p","1",request).at("/orders/0/latest");
    assertEquals(draftId, latest.path("id").asText());
    assertEquals(0,latest.path("count").asLong(-1));
    var updated = input().put("revision",1).putNull("dueAt").putNull("note");
    ((ObjectNode)updated.get("outlet")).put("objectId","spare");
    var saved = orders.update("p",id,updated,request).path("order");
    assertEquals(2,saved.path("revision").asInt());
    assertEquals(74,saved.at("/latest/count").asInt());
    assertEquals(409,assertThrows(ApiException.class,() -> orders.update("p",id,updated,request)).status);
    as("guest_editor");
    assertEquals(403,assertThrows(ApiException.class,()->runs.remove("p",draftId,2,request)).status);
    as("platform_admin");
    assertEquals(404,assertThrows(ApiException.class,()->runs.remove("other",draftId,2,request)).status);
    runs.remove("p",draftId,2,request);
    assertThrows(ApiException.class,()->runs.get("p",draftId,request));
    assertEquals("r1",orders.list("p","1",request).at("/orders/0/latest/id").asText());
    jdbc.update(run,"r6","v1","line",3600,reversed.toString(),result.replace("3600","3599"));
    assertTrue(orders.list("p","1",request).at("/orders/0/latest/count").isMissingNode());
    jdbc.update(run,"r7","v1","line",3600,reversed.toString(),result.replace("spare","d2"));
    assertTrue(orders.list("p","1",request).at("/orders/0/latest/count").isMissingNode());
    jdbc.update("""
        INSERT INTO plant_runs(id,version_id,frame_id,seconds,changes,status)
        VALUES('r8','v1','line',3600,?::jsonb,'failed')
        """,reversed.toString());
    assertEquals("failed",orders.list("p","1",request).at("/orders/0/latest/status").asText());
    assertEquals(409,assertThrows(ApiException.class,() -> orders.deleteOrder("p",id,"1",request)).status);
    assertTrue(orders.deleteOrder("p",id,"2",request).path("ok").asBoolean());
    assertTrue(orders.list("p","1",request).path("orders").isEmpty());
    assertEquals(1,orders.list("p","2",request).path("orders").size());
    assertEquals(8,jdbc.queryForObject("SELECT count(*) FROM plant_runs",Integer.class));
  }
}

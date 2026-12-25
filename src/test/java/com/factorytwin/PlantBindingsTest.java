package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class PlantBindingsTest {
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final Auth auth = mock(Auth.class);
  private final TransactionTemplate tx = mock(TransactionTemplate.class);
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final Auth.User user = new Auth.User("u","t","u@example.invalid","u","u","delivery_manager",true,true);
  private final PlantBindings api = new PlantBindings(new PlantProjects(db,tx,auth,mock(PlantFiles.class)),auth,db,tx);
  private final ArrayNode frames = Json.M.createArrayNode();

  @BeforeEach void setup() {
    when(auth.require(any())).thenReturn(user);
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    role("editor");
    for (String frame : List.of("a","b")) {
      var objects = frames.addObject().put("id",frame).putArray("objects");
      objects.addObject().put("id","input");
      objects.addObject().put("id","target");
      objects.addObject().put("id",frame+"-only");
    }
    version(0);
    when(db.update(startsWith("INSERT INTO plant_version_bindings"),eq("v1"),anyLong(),anyString(),anyLong()))
        .thenReturn(1);
  }

  private void role(String role) {
    when(db.queryForList(startsWith("SELECT p.id"),eq("u"),eq("t"),eq(false),eq("p")))
        .thenReturn(List.of(Map.of("role",role)));
  }

  private void version(long revision) {
    when(db.queryForList(contains("v.frames::text AS frames"),eq("p"),eq(1))).thenReturn(
        List.of(Map.of("id","v1","status","ready","revision",revision,"frames",frames.toString())));
  }

  private ObjectNode item(String source, String target) {
    return Json.obj("frameId","a","sourceId","input","targetId","target","sourceKind",source,"targetKind",target);
  }

  private ObjectNode body(ObjectNode... bindings) {
    return Json.obj("revision",0,"bindings",List.of(bindings));
  }

  @Test void routesReadAndWriteOnlyTheSelectedImportVersion() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(api).setControllerAdvice(new Errors()).build();
    var display = item("variable","display").put("label","已完成").put("unit","件");
    when(db.queryForList(contains("b.bindings::text AS bindings"),eq("p"),eq(1))).thenReturn(
        List.of(Map.of("status","ready","revision",1L,"bindings",body(display).path("bindings").toString())));
    when(db.queryForList(contains("b.bindings::text AS bindings"),eq("p"),eq(2)))
        .thenReturn(List.of(Map.of("status","ready","revision",0L)));
    String url = "/api/v1/plant-projects/p/versions/{version}/bindings";
    mvc.perform(put(url,1).contentType("application/json").content(body(display).toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1))
        .andExpect(jsonPath("$.bindings[0].unit").value("件"));
    verify(db).update(startsWith("INSERT INTO plant_version_bindings"),eq("v1"),eq(1L),
        eq(body(display).path("bindings").toString()),eq(0L));
    verify(auth).audit(eq(user),eq("p"),eq("plant.bindings"),any());
    mvc.perform(get(url,1)).andExpect(status().isOk()).andExpect(jsonPath("$.bindings[0].label").value("已完成"));
    mvc.perform(get(url,2)).andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(0))
        .andExpect(jsonPath("$.bindings").isEmpty());
    mvc.perform(get(url,3)).andExpect(status().isNotFound());
    mvc.perform(get(url,0)).andExpect(status().isBadRequest());
    version(1);
    mvc.perform(put(url,1).contentType("application/json").content(body(display).toString()))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("plant_bindings_conflict"));
    mvc.perform(put(url,1).contentType("application/json").content(body().put("revision",1).toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2))
        .andExpect(jsonPath("$.bindings").isEmpty());
  }

  @Test void viewersCanReadButCannotSaveAndProjectsAreIsolated() {
    role("viewer");
    when(db.queryForList(contains("b.bindings::text AS bindings"),eq("p"),eq(1)))
        .thenReturn(List.of(Map.of("status","ready","revision",0L)));
    assertEquals(0,api.get("p","1",request).path("revision").asInt());
    assertEquals(403,assertThrows(ApiException.class, () -> api.put("p","1",body(),request)).status);
    assertEquals(404,assertThrows(ApiException.class, () -> api.get("other","1",request)).status);
    assertEquals(404,assertThrows(ApiException.class, () -> api.put("other","1",body(),request)).status);
    role("editor");
    when(db.queryForList(contains("FROM plant_versions"),eq("p"),eq(1)))
        .thenReturn(List.of(Map.of("status","processing")));
    assertEquals(409,assertThrows(ApiException.class, () -> api.put("p","1",body(),request)).status);
    assertEquals(409,assertThrows(ApiException.class, () -> api.get("p","1",request)).status);
    verify(db,never()).update(anyString(),any(Object[].class));
  }

  @Test void supportsScalarDisplaysAndMatchingChannelsWithoutASimulation() {
    for (String kind : List.of("display","variable","chart","count","state","visible")) {
      var result = api.put("p","1",body(item(kind,"display").putNull("label")),request);
      assertEquals("",result.at("/bindings/0/label").textValue());
      assertEquals("",result.at("/bindings/0/unit").textValue());
    }
    var items = new ArrayList<ObjectNode>();
    for (String kind : List.of("state","count","position","rotation","visible")) items.add(item(kind,kind));
    items.add(item("count","count").put("frameId","b"));
    var result = api.put("p","1",body(items.toArray(ObjectNode[]::new)),request);
    assertEquals(6,result.path("bindings").size());
  }

  @Test void rejectsUnknownAndCrossFrameNodesIncompatibleKindsAndDuplicates() {
    var valid = item("visible","display");
    for (var bad : List.of(
        body(valid,valid),body(valid,item("count","display")),body(valid.deepCopy().put("frameId","none")),
        body(valid.deepCopy().put("sourceId","b-only")),body(valid.deepCopy().put("targetId","b-only")),
        body(item("position","display")),body(item("rotation","position")),body(item("variable","variable")),
        body(item("speed","display")),body(item("chart","chart")),body(item("state","state").put("unit","s")),
        body(valid.deepCopy().put("unit","m".repeat(17))),body(valid.deepCopy().put("label","测".repeat(49))),
        body(valid.deepCopy().put("label","a\nb")),body(valid.deepCopy().put("unit",2)),
        body(valid.deepCopy().put("extra",true)),body(valid).put("revision",-1),body(valid).put("revision",0.5))) {
      assertEquals(400,assertThrows(ApiException.class, () -> api.put("p","1",bad,request)).status);
    }
    var batch = body();
    var array = (ArrayNode)batch.path("bindings");
    for (int i=0;i<129;i++) array.add(valid);
    assertEquals(400,assertThrows(ApiException.class, () -> api.put("p","1",batch,request)).status);
    verify(db,never()).update(anyString(),any(Object[].class));
  }
}

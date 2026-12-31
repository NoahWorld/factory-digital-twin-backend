package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class PlantProjectsTest {
  final JdbcTemplate db = mock(JdbcTemplate.class);
  final TransactionTemplate tx = mock(TransactionTemplate.class);
  final PlantFiles files = mock(PlantFiles.class);
  final String token = Json.id();
  final PlantLive live = mock(PlantLive.class);
  final PlantWorker worker = new PlantWorker(db, tx, files, live, token, "api");
  final String origin = "http://localhost:5173";
  final String prefix = "/api/v1/plant-worker";

  @Test void workerRoutesRequireBothMachineKeyAndAllowedOrigin() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(worker)
        .setControllerAdvice(new Errors()).addFilters(new RequestFilter(origin, "api")).build();
    mvc.perform(post(prefix + "/claim").header("X-Plant-Worker", token))
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("origin_denied"));
    mvc.perform(post(prefix + "/claim").header("Origin", origin))
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("plant_worker_denied"));
    mvc.perform(get(prefix + "/job/source").header("X-Plant-Worker", Json.id()))
        .andExpect(status().isForbidden());
    mvc.perform(get(prefix + "/job/source").header("X-Plant-Worker", token))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("plant_lease_expired"));
    verifyNoInteractions(db, files);
    mvc.perform(post(prefix + "/claim").header("X-Plant-Worker", token).header("Origin", origin))
        .andExpect(status().isOk()).andExpect(content().json("{\"job\":null}"));
    var disabled = new PlantWorker(db, tx, files, live, "", "api");
    assertEquals(503, assertThrows(ApiException.class, () -> disabled.authenticate(new MockHttpServletRequest())).status);
  }

  @Test void livePreviewChecksOriginWorkerAndSizeBeforePublishing() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(worker)
        .setControllerAdvice(new Errors()).addFilters(new RequestFilter(origin,"api")).build();
    String path = prefix + "/run-test/live";
    mvc.perform(post(path).header("Origin",origin).contentType("application/json").content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(post(path).header("X-Plant-Worker",token).contentType("application/json").content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(post(path).header("X-Plant-Worker",token).header("Origin",origin)
        .contentType("application/json").content(new byte[1024*1024+1])).andExpect(status().isPayloadTooLarge());
    verifyNoInteractions(live);
  }

  @Test void liveRunMustBeExplicitBooleanAndReturnsItsPersistedMode() {
    var user = new Auth.User("u","t","u@example.invalid","u","u","delivery_manager",true,true);
    var auth = mock(Auth.class);
    var request = new MockHttpServletRequest();
    when(auth.require(request)).thenReturn(user);
    var runs = new PlantRuns(new PlantProjects(db,tx,auth,files),auth,db,tx);
    var body = Json.obj("version",1,"frameId","f2","seconds",10,"changes",List.of());
    assertThrows(ApiException.class, () -> runs.create("p",body.deepCopy().put("live","true"),request));
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    when(db.queryForList(startsWith("SELECT p.id"),eq("u"),eq("t"),eq(false),eq("p")))
        .thenReturn(List.of(Map.of("role","editor")));
    when(db.queryForList(startsWith("SELECT id,status,frames"),eq("p"),eq(1)))
        .thenReturn(List.of(Map.of("id","v","status","ready","frames",testFrames().toString())));
    when(db.queryForObject(startsWith("WITH versions"),eq(Integer.class),eq("t"))).thenReturn(0);
    for (boolean enabled : List.of(false,true)) {
      if (enabled) body.put("live",true);
      when(db.queryForList(startsWith("SELECT v.project_id"),eq("p"),anyString())).thenReturn(
          List.of(Map.of("id","run-test","project_id","p","version",1,"frame_id","f2","seconds",10,
              "changes","[]","live",enabled,"status","queued","created_at",java.time.Instant.now())));
      var run = ((ObjectNode)runs.create("p",body,request)).path("run");
      assertTrue(run.path("live").isBoolean());
      assertEquals(enabled,run.path("live").booleanValue());
      verify(db).update(startsWith("INSERT INTO plant_runs"),anyString(),eq("v"),eq("f2"),eq(10),eq("[]"),eq(enabled),eq("queued"),eq(1d));
    }
  }

  @Test void onlyCompletedDraftsCanBeSavedAndRetriesAreIdempotent() {
    var auth = mock(Auth.class);
    var request = new MockHttpServletRequest();
    var projects = mock(PlantProjects.class);
    var runs = new PlantRuns(projects,auth,db,tx);
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    var draft = Map.<String,Object>of("id","run-x","status","ready","changes","[]","draft_until",java.time.Instant.now().plusSeconds(60),"created_at",java.time.Instant.now());
    when(db.queryForList(contains("r.draft_until>now()"),eq("p"),eq("run-x"))).thenReturn(List.of(draft));
    assertFalse(((ObjectNode)runs.get("p","run-x",request)).at("/run/saved").asBoolean(true));
    when(db.update(contains("r.draft_until>clock_timestamp()"),eq("p"),eq("run-x"))).thenReturn(1,0);
    when(db.queryForObject(contains("r.draft_until IS NULL"),eq(Boolean.class),eq("p"),eq("run-x"))).thenReturn(true);
    for(int i=0;i<2;i++)assertTrue(((ObjectNode)runs.save("p","run-x",request)).path("saved").asBoolean());
    verify(auth).audit(any(),eq("p"),eq("plant.run.save"),any());
    assertEquals(409,assertThrows(ApiException.class,()->runs.save("p","expired",request)).status);
    doThrow(PlantProjects.missing()).when(projects).access(any(),eq("other"),eq(true),eq(true));
    assertThrows(ApiException.class,()->runs.save("other","run-x",request));
    verify(db,never()).update(anyString(),eq("other"),anyString());
  }

  @Test void clockChecksRevisionPermissionAndLease() {
    var auth = mock(Auth.class);
    var request = new MockHttpServletRequest();
    var projects = mock(PlantProjects.class);
    var runs = new PlantRuns(projects,auth,db,tx);
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    var body = Json.obj("speed",0.5,"paused",true,"revision",2);
    assertThrows(ApiException.class, () -> runs.clock("p","run-x",body.deepCopy().put("speed",3),request));
    when(db.update(contains("AND r.clock_revision=?"),eq(0.5),eq(true),eq("p"),eq("run-x"),eq(2))).thenReturn(1,0);
    when(db.queryForList(startsWith("SELECT v.project_id"),eq("p"),eq("run-x"))).thenReturn(
        List.of(Map.of("id","run-x","live",true,"changes","[]","live_paused",true,"clock_revision",3,"created_at",java.time.Instant.now())));
    assertTrue(((ObjectNode)runs.clock("p","run-x",body,request)).at("/run/paused").asBoolean());
    verify(projects).access(any(),eq("p"),eq(true),eq(true));
    assertThrows(ApiException.class, () -> runs.clock("p","run-x",body,request));
    request.addHeader("X-Plant-Lease","lease");
    var beat = Json.obj("stage","simulating","applied",-1);
    when(db.queryForList(contains("RETURNING live_speed"),eq("simulating"),anyString(),eq(-1),eq(-1),eq(-1),eq("run-x"),eq("lease"),eq(-1)))
        .thenReturn(List.of(Map.of("live_speed",0.5,"live_paused",true,"clock_revision",3)),List.of());
    assertEquals(3,((ObjectNode)worker.heartbeat("run-x",beat,request)).path("revision").asInt());
    assertThrows(ApiException.class, () -> worker.heartbeat("run-x",beat,request));
    when(db.queryForList(contains("live_paused=case"),eq("simulating"),anyString(),eq(3),eq(3),eq(3),eq("run-x"),eq("lease"),eq(3)))
        .thenReturn(List.of(Map.of("live_speed",1,"live_paused",true,"clock_revision",4)));
    var reply=(ObjectNode)worker.heartbeat("run-x",Json.obj("stage","simulating","applied",3,"pauseAt",3),request);
    assertTrue(reply.path("paused").asBoolean());
    assertEquals(4,reply.path("revision").asInt());
  }

  @Test void cancellingLiveRunChecksProjectAndOnlyRevokesPendingLeaseOnce() {
    var user = new Auth.User("u","t","u@example.invalid","u","u","delivery_manager",true,true);
    var auth = mock(Auth.class);
    var request = new MockHttpServletRequest();
    when(auth.require(request)).thenReturn(user);
    var projects = mock(PlantProjects.class);
    var runs = new PlantRuns(projects,auth,db,tx);
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    when(db.update(contains("AND r.live AND r.status IN ('queued','processing')"),eq("p"),eq("run-x")))
        .thenReturn(1,0,0);
    var row = new HashMap<String,Object>(Map.of("id","run-x","project_id","p","version",1,"frame_id","all",
        "seconds",60,"changes","[]","live",true,"status","failed","stage","cancelled","created_at",java.time.Instant.now()));
    when(db.queryForList(startsWith("SELECT v.project_id"),eq("p"),eq("run-x"))).thenReturn(List.of(row));
    for (int i=0;i<2;i++)
      assertEquals("cancelled",((ObjectNode)runs.cancel("p","run-x",request)).at("/run/stage").asText());
    row.put("status","ready"); row.put("stage","ready");
    assertEquals("ready",((ObjectNode)runs.cancel("p","run-x",request)).at("/run/status").asText());
    verify(projects,times(3)).access(user,"p",true,true);
    verify(auth).audit(eq(user),eq("p"),eq("plant.run.cancel"),any());
    doThrow(PlantProjects.missing()).when(projects).access(user,"other",true,true);
    assertThrows(ApiException.class, () -> runs.cancel("other","run-x",request));
    verify(db,never()).update(anyString(),eq("other"),anyString());
  }

  @Test void aLiveSnapshotAllowsOneRootButNeverEscapesTheControllerOrSubtree() {
    var spec = new PlantRunSpec(testFrames());
    var scope = (ObjectNode)testResult().at("/scopes/0");
    spec.checkLiveScope("all",10,scope);
    spec.checkLiveScope("f2",10,scope);
    assertThrows(ApiException.class, () -> spec.checkLiveScope("f3",10,scope));
    assertThrows(ApiException.class, () -> spec.checkLiveScope("all",10,scope.deepCopy().put("frameId","f2")));
    assertThrows(ApiException.class, () -> spec.checkLiveScope("all",9,scope));
    dynamicChannel(scope,"f1","state").putArray("points").addArray().add(0).add("waiting");
    assertThrows(ApiException.class, () -> spec.checkLiveScope("f2",10,scope));
  }

  @Test void strictManifestAndModelAssociation() {
    var frame = Json.obj("id", "f1", "name", "车间", "path", ".Models.车间", "hasModel", true,
        "objects", List.of(Json.obj("id", "n2", "name", "设备", "type", "Station", "position", List.of(2,0,3),
            "parameters", List.of(Json.obj("key", "cycle", "value", "5", "unit", "秒")))));
    var frames = Json.M.createArrayNode().add(frame);
    assertEquals(Set.of("f1"), PlantWorker.checkFrames(frames));
    frames.add(frame.deepCopy().put("id", "f2").put("hasModel", false).put("warning", "无预览"));
    assertEquals(Set.of("f1"), PlantWorker.checkFrames(frames));
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames.deepCopy().add(frame)));
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(Json.M.createArrayNode()));
    assertThrows(ApiException.class, () -> PlantWorker.checkFrameId("../foo"));
    frame.put("modelUrl", "http://example.invalid");
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
    frame.remove("modelUrl");
    ((ArrayNode)frame.at("/objects/0/position")).add(4);
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
  }

  @Test void labelsAreOptionalAndDoNotIdentifyDevices() {
    var frames = testFrames();
    var first = (ObjectNode)frames.at("/0/objects/0");
    first.put("label", "01  上板");
    ((ObjectNode)frames.at("/0/objects/1")).put("label", "01  上板");
    assertTrue(PlantWorker.checkFrames(frames).isEmpty());
    assertEquals("生产", first.get("name").textValue());
    var spec = new PlantRunSpec(frames);
    var change = Json.obj("frameId", "f1", "objectId", "n1", "key", "ProcTime", "value", 4);
    var changes = Json.M.createArrayNode().add(change);
    spec.checkChanges("f1", changes);
    change.put("objectId", "01  上板");
    assertThrows(ApiException.class, () -> spec.checkChanges("f1", changes));
    first.put("label", "字".repeat(256));
    assertTrue(PlantWorker.checkFrames(frames).isEmpty());
    for (var bad : List.of("", "   ", "　", "a\nb", "字".repeat(257), 5, true, Map.of())) {
      first.set("label", Json.M.valueToTree(bad));
      assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
    }
    first.putNull("label");
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
  }

  @Test void onlineWorkerOnlyChecksItsOwnQueueAndNeverRecoversGlobalJobs() {
    assertThrows(IllegalStateException.class, () -> new PlantQueue("online-api", ""));
    var queue = new PlantQueue("online-api", "0123456789abcdef0123456789abcdef");
    var isolated = new PlantWorker(db, tx, files, live, token, queue);
    isolated.recover();
    verifyNoInteractions(tx, db);
    var job = ((ObjectNode)isolated.claim(Json.obj("runs",true))).path("job");
    assertTrue(job.isNull());
    verify(db).queryForList(contains("r.stage=?"), anyString(), anyString(), eq(queue.stage), eq(queue.stage));
    verify(db).queryForList(contains("plant_versions WHERE status='queued' AND stage=?"),
        anyString(), anyString(), eq(queue.stage));
    verifyNoMoreInteractions(db);
  }

  @Test void importClaimsAdvertiseTopologyAndLabelsWithoutChangingWorkerRequest() {
    when(db.queryForList(startsWith("UPDATE plant_versions SET status='processing'"),anyString(),anyString(),eq("queued")))
        .thenReturn(List.of(Map.of("id","v1","source_bytes",32L)));
    var job = ((ObjectNode)worker.claim(Json.obj("runs",true))).path("job");
    assertEquals("v1", job.path("id").asText());
    assertTrue(job.path("acceptsTopology").asBoolean());
    assertTrue(job.path("acceptsLabels").asBoolean());
    assertTrue(job.path("acceptsOrders").asBoolean());
  }

  @Test void topologyAcceptsLocalDirectedCyclesAndEmptyOrLegacyFrames() {
    var frames = testFrames();
    var layout = ((ObjectNode)frames.get(0)).putObject("topology");
    layout.putArray("nodes").add(Json.obj("id","n1","x",0,"y",-4.5))
        .add(Json.obj("id","n2","x",0,"y",-4.5));
    layout.putArray("edges").add(Json.obj("from","n1","to","n2")).add(Json.obj("from","n2","to","n1"));
    ((ObjectNode)frames.get(1)).set("topology", Json.obj("nodes",List.of(),"edges",List.of()));
    assertTrue(PlantWorker.checkFrames(frames).isEmpty());
    var body = frames.deepCopy();
    ((ObjectNode)body.get(0)).putNull("topology");
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(body));
    ((ObjectNode)layout.at("/edges/1")).put("from","n1").put("to","n2");
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
    ((ArrayNode)layout.get("edges")).remove(1);
    ((ObjectNode)layout.at("/edges/0")).put("extra","no");
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
    ((ObjectNode)layout.at("/edges/0")).remove("extra");
    ((ArrayNode)layout.get("nodes")).remove(1);
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
  }

  @Test void topologyRejectsInvalidCoordinatesAndForeignOrDuplicateNodes() {
    var frames = testFrames();
    var layout = ((ObjectNode)frames.get(0)).putObject("topology");
    layout.putArray("edges");
    var node = layout.putArray("nodes").addObject().put("id","n1").put("y",0);
    for (var bad : List.of("12", 2147483648L, -2147483649L, Double.NaN, Double.POSITIVE_INFINITY)) {
      node.set("x",Json.M.valueToTree(bad));
      assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
    }
    node.put("x",1);
    ((ArrayNode)layout.path("nodes")).add(node.deepCopy());
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
    ((ObjectNode)frames.at("/1/objects/0")).put("id","only_in_other_frame");
    node.put("id","only_in_other_frame");
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
  }

  @Test void staleWorkerAndMismatchedFrameCannotPublish() {
    var req = new MockHttpServletRequest();
    req.addHeader("X-Plant-Lease", Json.id());
    var body = Json.obj("frames", List.of(Json.obj("id", "f1", "name", "line", "path", ".Line",
        "hasModel", true, "objects", List.of())));
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    assertEquals("plant_lease_expired", assertThrows(ApiException.class, () -> worker.complete("job", body, req)).code);
    when(db.queryForList(startsWith("SELECT object_key"), eq("job"), anyString())).thenReturn(List.of(Map.of()));
    assertEquals("invalid_input", assertThrows(ApiException.class, () -> worker.complete("job", body, req)).code);
    verify(db, never()).update(startsWith("UPDATE plant_versions"), any(Object[].class));
  }

  @Test void narrowUploadBudgets() throws Exception {
    var filter = new RequestFilter(origin, "api");
    String project = "/api/v1/plant-projects";
    for (var item : Map.of(project,101, project+"/id/versions",101, prefix+"/job/complete",16,
        prefix+"/job/frames/f1",200, "/api/v1/other",2).entrySet()) {
      boolean put = item.getKey().contains("frames/");
      long limit = item.getValue() * 1024L * 1024;
      for (var size : List.of(limit,limit + 1)) {
        var req = new MockHttpServletRequest(put ? "PUT" : "POST", item.getKey()) {
          @Override public long getContentLengthLong() { return size; }
        };
        req.addHeader("Origin", origin);
        var res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        assertEquals(size > limit ? 413 : 200, res.getStatus(), item.getKey());
      }
    }
  }

  @Test void privateProjectsRequireTheirOwnMembershipAndModule() throws IOException {
    var service = new PlantProjects(db,tx,mock(Auth.class),files);
    var guest = new Auth.User("u","t","u@example.invalid","u","u","guest_editor",true,true);
    var twoD = new Auth.User("u","t","u@example.invalid","u","u","delivery_manager",true,false);
    var shared = Auth.User.publicationReader("t", "p");
    assertEquals(403, assertThrows(ApiException.class, () -> service.list(twoD)).status);
    assertEquals(403, assertThrows(ApiException.class, () -> service.list(shared)).status);
    assertEquals("deletion_forbidden", assertThrows(ApiException.class, () -> service.delete(guest, "p")).code);
    verifyNoInteractions(db);
    assertEquals(404,assertThrows(ApiException.class, () -> service.access(guest,"p",false,false)).status);
    when(db.queryForList(startsWith("SELECT p.id"), eq("u"), eq("t"), eq(false), eq("p")))
        .thenReturn(List.of(Map.of("role","viewer")));
    assertEquals(403, assertThrows(ApiException.class, () -> service.upload(guest, "p", null,
        new MockMultipartFile("file", "line.spp", "application/octet-stream", new byte[16]))).status);
    verifyNoInteractions(files);
  }

  @Test void projectDetailExposesGraphWithoutChangingLegacyFrameData() {
    var user = new Auth.User("u","t","u@example.invalid","u","u","delivery_manager",true,true);
    var service = new PlantProjects(db,tx,mock(Auth.class),files);
    when(db.queryForList(startsWith("SELECT p.id"),eq("u"),eq("t"),eq(false),eq("p")))
        .thenReturn(List.of(Map.of("id","p","role","viewer","name","厂房")));
    when(db.queryForList(startsWith("SELECT id AS job"),eq("p"))).thenReturn(List.of(
        Map.of("job","v1","status","ready","version",1,"filename","model.spp","created_at",java.time.Instant.now())));
    var frames = testFrames();
    ((ObjectNode)frames.at("/0/objects/0")).put("label","01 上板");
    ((ObjectNode)frames.get(0)).set("topology",Json.obj("nodes",List.of(Json.obj("id","n1","x",3,"y",4)),
        "edges",List.of()));
    var sources = Json.M.createArrayNode().add(Json.obj("kind","schedule","path",".Planning","totalRows",1,
        "truncated",false,"rows",List.of(Json.obj("reference","A","quantity",20))));
    when(db.queryForList(startsWith("SELECT frames::text AS frames,order_sources::text"),eq("v1")))
        .thenReturn(List.of(Map.of("frames",frames.toString(),"order_sources",sources.toString(),
            "order_sources_scanned",true)));
    var project = service.detail(user,"p","1").path("project");
    assertTrue(project.path("acceptsTopology").asBoolean());
    assertTrue(project.path("acceptsOrders").asBoolean());
    assertTrue(project.path("orderSourcesScanned").asBoolean());
    assertEquals(sources,project.path("orderSources"));
    assertEquals(frames,project.path("frames"));
    verifyNoInteractions(tx,files);
  }

  @Test void legacyRetryRequiresAnExplicitRequestAndRetainsThePriorVersion() throws IOException {
    var user = new Auth.User("u","t","u@example.invalid","u","u","delivery_manager",true,true);
    var service = new PlantProjects(db,tx,mock(Auth.class),files);
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    when(db.queryForList(startsWith("SELECT p.id"),eq("u"),eq("t"),eq(false),eq("p")))
        .thenReturn(List.of(Map.of("id","p","role","owner","name","项目")));
    List<Map<String,Object>> old = List.of(Map.of("job","v1","status","ready","version",1,
        "filename","model.spp","created_at",java.time.Instant.now()));
    List<Map<String,Object>> queued = List.of(Map.of("job","v2","status","queued","version",2,
        "filename","model.spp","created_at",java.time.Instant.now()));
    when(db.queryForList(startsWith("SELECT id AS job"),eq("p"))).thenReturn(old);
    assertEquals("plant_retry_invalid",assertThrows(ApiException.class, () -> service.retry(user,"p")).code);
    verifyNoInteractions(files);
    when(db.queryForList(org.mockito.AdditionalMatchers.and(
        contains("jsonb_exists(f, 'topology')"), contains("NOT order_sources_scanned")),eq("v1")))
        .thenReturn(List.of(Map.of("object_key","old.spp","source_bytes",1024L)));
    when(db.queryForObject(startsWith("WITH versions"),eq(Integer.class),eq("t"))).thenReturn(0);
    when(files.copySource("old.spp",1024L)).thenReturn("new.spp");
    when(db.queryForList(startsWith("SELECT id AS job"),eq("p"))).thenReturn(old,old,old,queued);
    var result = service.retry(user,"p");
    assertEquals(2,result.at("/project/version").intValue());
    verify(db).update(startsWith("INSERT INTO plant_versions"),anyString(),eq("p"),eq(2),
        eq("model.spp"),eq("new.spp"),eq(1024L),eq("queued"));
    verify(db,never()).update(startsWith("UPDATE plant_versions"),any(Object[].class));
    verify(files).attach("new.spp");
  }

  @Test void runsAreVersionBoundAndReadOnlyUsersCannotQueueThem() {
    var user = new Auth.User("u","t","u@example.invalid","u","u","delivery_manager",true,true);
    var auth = mock(Auth.class);
    var request = new MockHttpServletRequest();
    when(auth.require(request)).thenReturn(user);
    var runs = new PlantRuns(new PlantProjects(db,tx,auth,files),auth,db,tx);
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    var body = Json.obj("version",1,"frameId","all","seconds",3600,"changes",
        List.of(Json.obj("frameId","f1","objectId","n1","key","Speed","value",2)));
    for (int bad : new int[]{0,86401})
      assertEquals(400,assertThrows(ApiException.class, () -> runs.create("p",body.deepCopy().put("seconds",bad),request)).status);
    when(db.queryForList(startsWith("SELECT p.id"),eq("u"),eq("t"),eq(false),eq("p")))
        .thenReturn(List.of(Map.of("role","viewer")));
    assertEquals(403,assertThrows(ApiException.class, () -> runs.create("p",body,request)).status);
    when(db.queryForList(startsWith("SELECT p.id"),eq("u"),eq("t"),eq(false),eq("p")))
        .thenReturn(List.of(Map.of("role","editor")));
    assertEquals(404,assertThrows(ApiException.class, () -> runs.create("p",body,request)).status);
    when(db.queryForList(startsWith("SELECT id,status,frames"),eq("p"),eq(1)))
        .thenReturn(List.of(Map.of("id","v","status","processing")));
    assertEquals("plant_version_not_ready",assertThrows(ApiException.class, () -> runs.create("p",body,request)).code);
    when(db.queryForList(startsWith("SELECT id,status,frames"),eq("p"),eq(1)))
        .thenReturn(List.of(Map.of("id","v","status","ready","frames",testFrames().toString())));
    when(db.queryForObject(startsWith("WITH versions"),eq(Integer.class),eq("t"))).thenReturn(10);
    assertEquals(429,assertThrows(ApiException.class, () -> runs.create("p",body,request)).status);
    verify(db,never()).update(startsWith("INSERT INTO plant_runs"),any(Object[].class));
  }

  @Test void matchIsReadOnlyForViewersAndReturnsDetailsBeyondTheHistoryWindow() {
    var user = new Auth.User("u","t","u@example.invalid","u","u","delivery_manager",true,true);
    var auth = mock(Auth.class);
    var request = new MockHttpServletRequest();
    when(auth.require(request)).thenReturn(user);
    var runs = new PlantRuns(new PlantProjects(db,tx,auth,files),auth,db,tx);
    var body = Json.obj("version",1,"frameId","f2","seconds",10,"changes",List.of());
    assertEquals(404,assertThrows(ApiException.class, () -> runs.match("p",body,request)).status);
    when(db.queryForList(startsWith("SELECT p.id"),eq("u"),eq("t"),eq(false),eq("p")))
        .thenReturn(List.of(Map.of("role","viewer")));
    assertTrue(((ObjectNode)runs.match("p",body,request)).path("run").isNull());
    var time = Json.obj("frameId","f2","objectId","n1","key","ProcTime","value",3.0);
    var capacity = Json.obj("frameId","f2","objectId","n1","key","Capacity","value",5);
    var changes = body.putArray("changes").add(time).add(capacity);
    String stored = Json.M.createArrayNode().add(capacity).add(time.deepCopy().put("value",3)).toString();
    when(db.queryForList(argThat((String sql) -> sql.contains("WHERE v.project_id=?")
            && sql.contains("r.draft_until IS NULL")
            && sql.contains("v.version=? AND r.frame_id=? AND r.seconds=?")
            && sql.contains("r.changes @> ?::jsonb AND r.changes <@ ?::jsonb")
            && sql.endsWith("ORDER BY r.created_at DESC,r.id DESC LIMIT 1\n")),
        eq("p"),eq(1),eq("f2"),eq(10),eq(changes.toString()),eq(changes.toString())))
        .thenReturn(List.of(Map.of("id","run-old","project_id","p","version",1,"frame_id","f2",
            "seconds",10,"changes",stored,"status","ready","created_at",java.time.Instant.now(),
            "result",testResult().toString())));
    var match = ((ObjectNode)runs.match("p",body,request)).path("run");
    assertTrue(match.path("saved").asBoolean());
    assertEquals("run-old",match.path("id").asText());
    assertFalse(match.path("live").asBoolean(true));
    assertEquals(testResult(),match.path("result"));
    changes.add(time);
    assertEquals(400,assertThrows(ApiException.class, () -> runs.match("p",body,request)).status);
    verifyNoInteractions(tx,files);
    verify(db,never()).update(anyString(),any(Object[].class));
  }

  private ArrayNode testFrames() {
    var frames = Json.M.createArrayNode();
    for (var id : List.of("f1","f2","f3")) {
      var f = frames.addObject().put("id",id).put("name",id).put("path","." + id).put("hasModel",false)
          .put("controller",!"f2".equals(id));
      if ("f2".equals(id)) f.put("parentId","f1");
      var objects = f.putArray("objects");
      var parameters = objects.addObject().put("id","n1").put("type","Station").put("name","生产").putArray("parameters");
      parameters.addObject().put("key","ProcTime").put("value","12").put("editable",true);
      parameters.addObject().put("key","Speed").put("value","1").put("editable",false);
      parameters.addObject().put("key","Capacity").put("value","3").put("editable",true);
      parameters.addObject().put("key","Interval").put("value","4");
      objects.addObject().put("id","n2").put("type","Drain").put("name","出口").putArray("parameters");
    }
    return frames;
  }

  @Test void numericParametersIgnoreOldWriteProbesAndRequireAnExecutableScope() {
    var frames = testFrames();
    var params = (ArrayNode)frames.at("/1/objects/0/parameters");
    ((ObjectNode)params.get(0)).put("editable",false);
    params.add(Json.obj("key","SetupTime","value","0"));
    params.add(Json.obj("key","Length","value","3.4E-2","editable",false));
    params.add(Json.obj("key","unknown","value","1","editable",true));
    var spec = new PlantRunSpec(frames);
    var changes = Json.M.createArrayNode();
    var change = changes.addObject().put("frameId","f2").put("objectId","n1");
    for (String key : List.of("ProcTime","SetupTime","Interval","Capacity","Speed","Length")) {
      change.put("key",key).put("value",1);
      spec.checkChanges("all", changes);
      spec.checkChanges("f1", changes);
      spec.checkChanges("f2", changes);
    }
    for (String key : List.of("Speed","Length")) {
      change.put("key",key).put("value",0);
      assertThrows(ApiException.class, () -> spec.checkChanges("f2", changes));
    }
    change.put("key","unknown").put("value",1);
    assertThrows(ApiException.class, () -> spec.checkChanges("f2", changes));
    change.put("key","ProcTime").put("value",0);
    spec.checkChanges("f2", changes);
    ((ObjectNode)frames.get(0)).put("controller",false);
    var withoutController = new PlantRunSpec(frames);
    for (String scope : List.of("all","f1","f2"))
      assertThrows(ApiException.class, () -> withoutController.checkChanges(scope, changes));
  }

  @Test void parametersWithNonNumericOriginalsAreReadOnlyEvenWithAnEditableFlag() {
    var frames = testFrames();
    var param = (ObjectNode)frames.at("/1/objects/0/parameters/0");
    var changes = Json.M.createArrayNode().add(Json.obj("frameId","f2","objectId","n1","key","ProcTime","value",3));
    for (var text : List.of("", "  ", "分布 Normal", "01:00", "Void", "NaN", "Infinity", "12s", "0x1.0p2", "1e999")) {
      param.put("value",text);
      assertThrows(ApiException.class, () -> new PlantRunSpec(frames).checkChanges("all",changes));
    }
  }

  @Test void nativeProgramIsScopedOrderedAndReadOnlyAtDrains(){
    var spec=new PlantRunSpec(testFrames());
    var changes=Json.M.createArrayNode();
    var p=changes.addObject().put("key","BehaviorProgram").put("treeId","example")
        .put("frameId","f1").put("objectId","tree").put("value",1);
    var slot=p.putArray("slots").addObject().put("index",0).put("kind","count")
        .put("value",0).put("frameId","f2").put("objectId","n2");
    var nodes=p.putArray("steps");
    nodes.addObject().put("index",0).put("kind","root").put("parent",-1);
    nodes.addObject().put("index",1).put("kind","sequence").put("parent",0);
    var check=nodes.addObject().put("index",2).put("kind","condition").put("parent",1)
        .put("slot",0).put("op",">=").put("until",true).put("value",3);
    var pause=nodes.addObject().put("index",3).put("kind","pause").put("parent",1);
    spec.checkChanges("all",changes);
    slot.put("frameId","f3");
    assertThrows(ApiException.class,()->spec.checkChanges("all",changes));
    slot.put("frameId","f2");
    pause.put("parent",2);
    assertThrows(ApiException.class,()->spec.checkChanges("all",changes));
    pause.put("parent",1).put("kind","set").put("slot",0).put("value",12);
    assertThrows(ApiException.class,()->spec.checkChanges("all",changes));
    pause.put("kind","log").put("message","test").remove(List.of("slot","value"));
    spec.checkChanges("all",changes);
    check.put("op","invalid");
    assertThrows(ApiException.class,()->spec.checkChanges("all",changes));
  }

  @Test void counterCanStopOnlyItsSelectedSource() {
    var frames=testFrames();
    var source=(ObjectNode)frames.at("/1/objects/0");
    source.put("type","Source");
    var spec=new PlantRunSpec(frames);
    var commands=Json.M.createArrayNode();
    var flow=commands.addObject().put("frameId","f2").put("objectId","n1").put("key","BehaviorFlow")
        .put("treeId","demo").put("value",200).put("outletId","n2");
    var steps=flow.putArray("steps");
    steps.addObject().put("index",0).put("kind","waitCount");
    var stop=steps.addObject().put("index",1).put("kind","stopFeed").put("value",0);
    assertThrows(ApiException.class,()->spec.checkChanges("all",commands));
    ((ArrayNode)source.get("parameters")).addObject().put("key","Number").put("value","60");
    spec.checkChanges("all",commands);
    assertThrows(ApiException.class,()->spec.checkChanges("f3",commands));
    stop.put("value",1);
    assertThrows(ApiException.class,()->spec.checkChanges("all",commands));
    stop.put("value",0).put("index",0);
    assertThrows(ApiException.class,()->spec.checkChanges("all",commands));
    stop.put("index",1);
    flow.put("value",0);
    assertThrows(ApiException.class,()->spec.checkChanges("all",commands));
  }

  @Test void flowRequiresAValidOrderedPairInScope() {
    var frames=testFrames();
    ((ObjectNode)frames.at("/1/objects/0")).put("type","Source");
    var spec=new PlantRunSpec(frames);
    var commands=Json.M.createArrayNode();
    var flow=commands.addObject().put("frameId","f2").put("objectId","n1").put("key","BehaviorFlow")
        .put("treeId","demo").put("value",60).put("outletId","n2");
    var steps=flow.putArray("steps");
    steps.addObject().put("index",0).put("kind","feedOne");
    var exit=steps.addObject().put("index",1).put("kind","waitExit");
    spec.checkChanges("all",commands);
    assertThrows(ApiException.class,()->spec.checkChanges("f3",commands));
    exit.put("index",0);
    assertThrows(ApiException.class,()->spec.checkChanges("all",commands));
    exit.put("index",1).put("kind","feedOne");
    assertThrows(ApiException.class,()->spec.checkChanges("all",commands));
    exit.put("kind","waitExit");
    flow.put("outletId","n1");
    assertThrows(ApiException.class,()->spec.checkChanges("all",commands));
  }

  @Test void sourceNumberAllowsUnlimitedAndNonNegativeCountsOnly() {
    var frames = testFrames();
    var device = (ObjectNode)frames.at("/1/objects/0");
    device.put("type","Source");
    var count = device.putArray("parameters").addObject().put("key","Number").put("value","-1").put("editable",false);
    var changes = Json.M.createArrayNode();
    var change = changes.addObject().put("frameId","f2").put("objectId","n1").put("key","Number");
    change.put("value",1000000);
    new PlantRunSpec(frames).checkChanges("f2",changes);
    count.put("value","20");
    change.put("value",-1);
    new PlantRunSpec(frames).checkChanges("f2",changes);
    device.put("type","Station");
    assertThrows(ApiException.class, () -> new PlantRunSpec(frames).checkChanges("f2",changes));
    change.put("value",1);
    assertThrows(ApiException.class, () -> new PlantRunSpec(frames).checkChanges("f2",changes));
    device.put("type","Source");
    change.put("value",0);
    new PlantRunSpec(frames).checkChanges("f2",changes);
    for (var bad : List.of(-2, -0.5, 0.5, 1000001, "-1", true)) {
      change.set("value",Json.M.valueToTree(bad));
      assertThrows(ApiException.class, () -> new PlantRunSpec(frames).checkChanges("f2",changes));
    }
  }

  @Test void parametersMustBelongToSelectedSubtreeAndExistInTheManifest() {
    var frames = testFrames();
    assertTrue(PlantWorker.checkFrames(frames).isEmpty());
    var spec = new PlantRunSpec(frames);
    var changes = Json.M.createArrayNode();
    spec.checkChanges("all",changes);
    var change = changes.addObject().put("frameId","f2").put("objectId","n1").put("key","ProcTime").put("value",1);
    for (String id : List.of("f1","f2","all")) spec.checkChanges(id,changes);
    for (String id : List.of("f3","f77")) assertThrows(ApiException.class, () -> spec.checkChanges(id,changes));
    assertThrows(ApiException.class, () -> spec.checkChanges("all",changes.deepCopy().add(change)));
    for (String key : List.of("Number","Length","script"))
      assertThrows(ApiException.class, () -> spec.checkChanges("all",Json.M.createArrayNode().add(change.deepCopy().put("key",key))));
    for (double n : new double[]{-1,0,0.5,1_000_001}) {
      change.put("key","Capacity").put("value",n);
      assertThrows(ApiException.class, () -> spec.checkChanges("all",changes));
    }
    change.put("value",1).put("frameId","f1");
    assertThrows(ApiException.class, () -> spec.checkChanges("f2",changes));
    ((ObjectNode)frames.get(0)).put("parentId","f2");
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
    ((ObjectNode)frames.get(0)).put("parentId","f9");
    assertThrows(ApiException.class, () -> PlantWorker.checkFrames(frames));
  }

  private ObjectNode testResult() {
    return Json.obj("warnings",List.of(),"scopes",List.of(Json.obj("frameId","f1","seconds",10,"outputs",
        List.of(Json.obj("frameId","f2","objectId","n2","count",3)))));
  }

  @Test void controllerMayBeAnAncestorButDrainsStayInTheRequestedSubtree() {
    var spec = new PlantRunSpec(testFrames());
    var result = testResult();
    spec.checkResult("f2",10,result);
    spec.checkResult("f1",10,result);
    assertThrows(ApiException.class, () -> spec.checkResult("all",10,result));
    assertThrows(ApiException.class, () -> spec.checkResult("f2",9,result));
    var outputs = (ArrayNode)result.at("/scopes/0/outputs");
    var output = (ObjectNode)outputs.get(0);
    output.put("frameId","f1");
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    output.put("frameId","f2").put("objectId","n1");
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    output.put("objectId","n2").put("count",-1);
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    outputs.removeAll();
    spec.checkResult("f2",10,result);
    ((ArrayNode)result.path("scopes")).add(Json.obj("frameId","f3","seconds",10,"outputs",List.of()));
    spec.checkResult("all",10,result);
  }

  @Test void replayTracksUseOrderedIntervalsAndOnlyObjectsInTheRequestedSubtree() {
    var spec = new PlantRunSpec(testFrames());
    var result = testResult();
    var scope = (ObjectNode)result.at("/scopes/0");
    var tracks = scope.putObject("replay").put("step",1).putArray("tracks");
    var track = tracks.addObject().put("id",0);
    var points = track.putArray("points");
    points.addArray().add(0).add(0.5).add("f2").add("n1");
    points.addArray().add(0.5).add(10).add("f2").add("n2");
    spec.checkResult("f2",10,result);
    tracks.add(track.deepCopy());
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    tracks.remove(1);
    for (var invalid : List.of(List.of(0.4,1,"f2","n2"),List.of(1,1,"f2","n1"),
        List.of(1,11,"f2","n1"),List.of(1,2,"f1","n1"),List.of(1,2,"f2","n9"),
        List.of("1",2,"f2","n1"),List.of(1,2,"f2"))) {
      points.set(1,Json.M.valueToTree(invalid));
      assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    }
    points.remove(1);
    track.put("id",-1);
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    track.put("id",0);
    ((ObjectNode)scope.path("replay")).put("step",0);
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
  }

  @Test void replayLimitIsSharedByAllControllersWhileTrackIdsAreLocal() {
    var spec = new PlantRunSpec(testFrames());
    var result = testResult();
    var scope = (ObjectNode)result.at("/scopes/0");
    var points = scope.put("seconds",50000).putObject("replay").put("step",1)
        .putArray("tracks").addObject().put("id",0).putArray("points");
    for (int i=0; i<49999; i++) points.addArray().add(i).add(i+1).add("f1").add("n1");
    var other = ((ArrayNode)result.path("scopes")).addObject().put("frameId","f3").put("seconds",1);
    other.putArray("outputs");
    other.putObject("replay").put("step",1).putArray("tracks").addObject().put("id",0)
        .putArray("points").addArray().add(0).add(1).add("f3").add("n1");
    spec.checkResult("all",50000,result);
    points.addArray().add(49999).add(50000).add("f1").add("n1");
    assertThrows(ApiException.class, () -> spec.checkResult("all",50000,result));
  }

  private ObjectNode dynamicChannel(ObjectNode scope, String frame, String kind) {
    return scope.putObject("dynamics").put("step",0.25).putArray("channels")
        .addObject().put("frameId",frame).put("objectId","n1").put("kind",kind);
  }

  private ObjectNode replayMover(ObjectNode scope, String frame) {
    var track = scope.putObject("replay").put("step",1).putArray("tracks").addObject().put("id",0);
    var points = track.putArray("points");
    points.addArray().add(0).add(1).add(frame).add("n1");
    points.addArray().add(1).add(2).add(frame).add("n2");
    points.addArray().add(3).add(10).add(frame).add("n1");
    var mover = track.putObject("mover").put("kind","worker");
    var poses = mover.putArray("poses");
    for (double time : new double[]{0,0.5,1,3,9.75})
      poses.addArray().add(time).add(1).add(-2.1).add(3).add(0).add(0).add(0).add(1);
    return mover;
  }

  @Test void dynamicChannelsValidateScalarAndTransformSamples() {
    var result = testResult();
    var spec = new PlantRunSpec(testFrames());
    var scope = (ObjectNode)result.at("/scopes/0");
    var channel = dynamicChannel(scope,"f2","display");
    var points = channel.putArray("points");
    points.addArray().add(0).add("工位");
    points.addArray().add(0.25).add("🚚".repeat(128));
    points.addArray().add(10).add("");
    var channels = (ArrayNode)scope.at("/dynamics/channels");
    for (String kind : List.of("variable","state","count","chart","visible","position","rotation")) {
      var point = channels.addObject().put("frameId","f2").put("objectId","n1").put("kind",kind)
          .putArray("points").addArray().add(0.5);
      switch (kind) {
        case "visible" -> point.add(false);
        case "position" -> point.addArray().add(1).add(-2).add(0.125);
        case "rotation" -> point.addArray().add(0).add(0).add(0).add(1);
        default -> point.add(1.5);
      }
    }
    spec.checkResult("f2",10,result);
    channels.add(channel.deepCopy());
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    channels.remove(channels.size()-1);
    for (String key : List.of("frameId","objectId","kind")) {
      var bad = result.deepCopy();
      ((ObjectNode)bad.at("/scopes/0/dynamics/channels/0")).put(key,"frameId".equals(key) ? "f1" : "unknown");
      assertThrows(ApiException.class, () -> spec.checkResult("f2",10,bad));
    }
    ((ObjectNode)scope.path("dynamics")).put("step",0);
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    ((ObjectNode)scope.path("dynamics")).put("step",0.5);
    for (Object invalid : List.of(List.of(-1,"x"),List.of(0,"x"),List.of(10.1,"x"),List.of(1,"a\nb"),
        List.of(1,"字".repeat(129)),List.of(1,Map.of()),List.of(1,Double.NaN),List.of(1))) {
      points.set(1,Json.M.valueToTree(invalid));
      assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    }
    points.remove(1);
    for (String kind : List.of("rotation","position")) {
      channels.removeAll();
      channels.add(channel.put("kind",kind));
      points.removeAll().addArray().add(0).addArray().add(1).add(2);
      assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    }
    channel.put("kind","rotation");
    points.removeAll().addArray().add(0).addArray().add(0).add(0).add(0).add(0);
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
  }

  @Test void moverPosesUseHalfOpenSegmentsOnTheSameTrack() {
    var result = testResult();
    var spec = new PlantRunSpec(testFrames());
    var mover = replayMover((ObjectNode)result.at("/scopes/0"),"f2");
    spec.checkResult("f2",10,result);
    mover.put("kind","cart");
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    mover.put("kind","transporter");
    spec.checkResult("f2",10,result);
    var poses = (ArrayNode)mover.path("poses");
    var last = (ArrayNode)poses.get(4);
    for (double bad : new double[]{-1,2,2.9,3,10,Double.NaN}) {
      last.set(0,DoubleNode.valueOf(bad));
      assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    }
    last.set(0,DoubleNode.valueOf(9.75));
    var middle = (ArrayNode)poses.get(3);
    middle.set(0,DoubleNode.valueOf(2));
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    middle.set(0,DoubleNode.valueOf(3));
    last.set(7,IntNode.valueOf(0));
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    last.remove(7);
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
    poses.removeAll();
    assertThrows(ApiException.class, () -> spec.checkResult("f2",10,result));
  }

  @Test void dynamicAndPoseBudgetsAreSharedAcrossAllControllers() {
    var result = testResult();
    var spec = new PlantRunSpec(testFrames());
    var first = (ObjectNode)result.at("/scopes/0");
    var other = ((ArrayNode)result.path("scopes")).addObject().put("frameId","f3").put("seconds",10);
    other.putArray("outputs");
    var samples = dynamicChannel(first,"f1","count").putArray("points");
    for (int i=0;i<99999;i++) samples.addArray().add(i/10000.0).add(i);
    var last = dynamicChannel(other,"f3","count").putArray("points");
    last.addArray().add(0).add(0);
    var poses = replayMover(first,"f1").putArray("poses");
    for (int i=0;i<19995;i++) poses.addArray().add(i/20000.0).add(1).add(1).add(1).add(0).add(0).add(0).add(1);
    replayMover(other,"f3");
    spec.checkResult("all",10,result);
    last.addArray().add(1).add(2);
    assertThrows(ApiException.class, () -> spec.checkResult("all",10,result));
    last.remove(1);
    poses.addArray().add(1).add(1).add(1).add(1).add(0).add(0).add(0).add(1);
    assertThrows(ApiException.class, () -> spec.checkResult("all",10,result));
  }

  @Test void runsRequireOptInAndLiveLeaseAtPublication() {
    var withTopology = testFrames();
    ((ObjectNode)withTopology.at("/0/objects/0")).put("label","01 上板");
    ((ObjectNode)withTopology.get(0)).set("topology",Json.obj("nodes",List.of(),"edges",List.of()));
    when(db.queryForList(startsWith("WITH claimed"),anyString(),anyString(),eq("queued"),eq("queued"))).thenReturn(List.of(Map.of(
        "id","run-test","frame_id","f2","seconds",10,"frames",withTopology.toString(),"source_bytes",32L,"changes","[]","live",true)));
    assertTrue(((ObjectNode)worker.claim(Json.obj())).path("job").isNull());
    verifyNoInteractions(db);
    var job = ((ObjectNode)worker.claim(Json.obj("runs",true))).path("job");
    assertEquals("run",job.path("kind").asText());
    assertTrue(job.path("acceptsReplay").asBoolean());
    assertTrue(job.path("acceptsDynamics").asBoolean());
    assertTrue(job.path("live").asBoolean());
    assertFalse(job.has("acceptsTopology"));
    assertFalse(job.has("acceptsLabels"));
    assertFalse(job.has("acceptsOrders"));
    assertFalse(job.has("orderSources"));
    assertEquals(testFrames(),job.path("frames"));
    var request = new MockHttpServletRequest();
    request.addHeader("X-Plant-Lease",job.path("lease").asText());
    var body = Json.obj("result",testResult());
    when(db.queryForList(startsWith("SELECT v.object_key"),eq("run-test"),anyString()))
        .thenReturn(List.of(Map.of("frame_id","f2","seconds",10,"changes","[]","frames",testFrames().toString())));
    assertEquals("plant_lease_expired", assertThrows(ApiException.class,
        () -> worker.complete("run-test",body,request)).code);
    when(db.update(startsWith("UPDATE plant_runs SET status='ready'"),anyString(),eq("run-test"),anyString()))
        .thenReturn(1);
    var scope = (ObjectNode)body.at("/result/scopes/0");
    dynamicChannel(scope,"f2","display").putArray("points").addArray().add(0).add("运行");
    replayMover(scope,"f2");
    worker.complete("run-test",body,request);
    verify(db).update(startsWith("UPDATE plant_runs SET status='ready'"),eq(body.path("result").toString()),
        eq("run-test"),eq(job.path("lease").asText()));
    assertThrows(ApiException.class, () -> worker.upload("run-test","f1",request));
    verifyNoInteractions(files);
  }

  @Test void validateFilesBeforeStoring(@TempDir Path tmp) throws IOException {
    assertEquals("车间.SPP", PlantProjects.filename("车间.SPP"));
    for (var name : List.of("a.exe","bad.spp.php","../a.spp","C:\\a.spp",".spp","bad\n.spp"))
      assertThrows(ApiException.class, () -> PlantProjects.filename(name));
    Path source = tmp.resolve("line.spp");
    Files.write(source, new byte[512]);
    assertThrows(ApiException.class, () -> PlantFiles.checkSource(source));
    Files.write(source, ByteBuffer.allocate(512).putLong(0xd0cf11e0a1b11ae1L).array());
    PlantFiles.checkSource(source);
    var glb = tmp.resolve("model.glb");
    Files.write(glb, new byte[12]);
    assertThrows(ApiException.class, () -> PlantFiles.checkModel(glb));
    String data = "{\"asset\":{\"version\":\"2.0\"},\"buffers\":[{\"uri\":\"https://example.invalid/remote\"}]}";
    byte[] json = data.getBytes(StandardCharsets.UTF_8);
    int len = (json.length + 3) & ~3;
    ByteBuffer binary = ByteBuffer.allocate(len + 20).order(ByteOrder.LITTLE_ENDIAN);
    binary.putInt(0x46546c67).putInt(2).putInt(binary.capacity()).putInt(len).putInt(0x4E4F534A).put(json);
    while (binary.hasRemaining()) binary.put((byte)' ');
    Files.write(glb, binary.array());
    assertThrows(ApiException.class, () -> PlantFiles.checkModel(glb));
  }
}

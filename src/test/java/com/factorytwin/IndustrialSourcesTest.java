package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.time.Instant;
import static org.mockito.Mockito.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.Test;

class IndustrialSourcesTest {
  static ObjectNode mqtt() {
    return ApiMotionSourcesTest.connection("mqtt", "mqtt://broker:1883")
        .put("topic", "line/设备").put("credentialRef", "line");
  }

  static ObjectNode jdbc() {
    return ApiMotionSourcesTest.connection("jdbc", "jdbc:postgresql://db:5432/plant")
        .put("view", "public.current_state").put("credentialRef", "mes");
  }

  @Test void supportsIndustrialSourcesThroughBothContracts() {
    var contracts = new Contracts();
    for (var connection : List.of(mqtt(), jdbc())) {
      ApiMotionSources.validateConnection(connection, false);
      var config = TwinDriveDocuments.emptyConfig();
      config.set("connection", connection);
      contracts.validate("TwinDrivePatch", Json.obj("expectedRevision", 0, "config", config));
      var source = connection.deepCopy();
      source.remove(List.of("protocol", "intervalMs"));
      source.put("intervalSeconds", 2).put("timestampPath", "$.timestamp");
      contracts.validate("DataSourceCreateInput",
          Json.obj("name", "Line", "sourceType", connection.path("protocol"), "config", source));
    }
  }

  @Test void rejectsCredentialInjectionProtocolMixingAndUnboundedQueries() {
    for (var bad : List.of(mqtt().put("topic","+/s"), mqtt().put("topic","state/#"),
        mqtt().put("view","public.x"), mqtt().put("password","raw"), mqtt().put("credentialRef",""),
        mqtt().put("url","mqtt://user:secret@host:1883"), mqtt().put("url","mqtt://host:1883/extra"),
        mqtt().put("url","mqtt://host:65536"), jdbc().put("view","x.y;DELETE"),
        jdbc().put("url","jdbc:postgresql://db:5432/plant?user=other"), jdbc().put("topic","a"),
        jdbc().put("subscribeMessage","{}"), ApiMotionSourcesTest.connection("rest", ApiMotionSources.REST_PATH).put("topic","a")))
      assertThrows(ApiException.class, () -> ApiMotionSources.validateConnection(bad, false), bad::toString);
  }

  @Test void hidesEndpointAndAuthorizationInformationFromReadOnlyUsers() {
    for (var connection : List.of(mqtt(), jdbc())) {
      var document = ApiMotionSourcesTest.document(connection);
      TwinDriveDocuments.redact(document);
      var result = document.path("config").path("connection");
      assertTrue(result.path("redacted").asBoolean());
      assertEquals("", result.path("url").asText());
      for (String name : List.of("credentialRef", "topic", "view")) assertFalse(result.has(name));
    }
  }

  @Test void resolvesOnlyTheExactResourceInTheAuthorizedProject() {
    var profile = Json.obj("tenant","a", "project","p", "credentialRef","line",
        "url","mqtt://broker:1883", "topic","line/设备","username","reader","password","private");
    var profiles = new IndustrialProfiles(List.of(profile).toString());
    var authorized = profiles.resolve("a","p","mqtt",mqtt());
    assertEquals("reader", authorized.username());
    assertFalse(authorized.toString().contains("private"));
    for (String[] scope : List.of(new String[]{"b","p"}, new String[]{"a","q"}))
      assertEquals("source_profile_denied", assertThrows(ApiException.class,
          () -> profiles.resolve(scope[0], scope[1], "mqtt", mqtt())).code);
    for (var changed : List.of(mqtt().put("url","mqtt://other:1883"), mqtt().put("topic","other"),
        mqtt().put("credentialRef","unregistered")))
      assertEquals("source_profile_denied", assertThrows(ApiException.class,
          () -> profiles.resolve("a","p","mqtt", changed)).code);
    var duplicate = assertThrows(IllegalArgumentException.class, () -> new IndustrialProfiles(List.of(profile,profile).toString()));
    assertFalse(duplicate.getMessage().contains("private"));
  }

  @Test void quietMqttKeepsItsSubscriptionAndReportsStaleUntilNextReading() {
    var service = new ApiMotionSources(mock(TwinDriveDocuments.class), new SourceClient(""), 8080);
    var doc = ApiMotionSourcesTest.document(mqtt());
    var observation = service.ensure("t","p",doc);
    var subscription = mock(IndustrialClient.Subscription.class);
    try {
      observation.mqtt = subscription;
      long now = System.currentTimeMillis();
      service.accept(observation, ApiMotionSourcesTest.sample(now - 5000, 1, 1.25));
      observation.lastReceive = now - 5000;
      service.lastDiscovery = now;
      service.collect();
      verifyNoInteractions(subscription);
      // Emulate the sampled point crossing its age threshold between subscriber frames.
      ((ObjectNode) observation.snapshot.at("/points/position")).put("quality","good");
      long previousSequence = observation.snapshot.path("sequence").asLong();
      var stale = service.snapshot("t","p",doc);
      assertEquals("stale", stale.at("/points/position/quality").asText());
      assertEquals(previousSequence + 1, stale.path("sequence").asLong());
      assertEquals(stale, service.snapshot("t","p",doc));
      service.accept(observation, ApiMotionSourcesTest.sample(now, 2, 2.5));
      assertEquals("good", service.snapshot("t","p",doc).at("/points/position/quality").asText());
    } finally { service.stop(); }
  }

  @Test void listingProjectSourcesOnlyDisclosesEndpointsToEditors() {
    var db = mock(JdbcTemplate.class);
    var auth = mock(Auth.class);
    var projects = spy(new Projects(db,auth,null,null,null));
    var controller = new DataController(new DataConfiguration(projects,null,null),null);
    var user = new Auth.User("u","t","","","","delivery_manager",true,true);
    when(auth.require(any())).thenReturn(user);
    for (var config : List.of(mqtt(),jdbc())) {
      String type = config.path("protocol").asText();
      String body = Json.obj("sourceType",type,"config",config).toString();
      Map<String,Object> row = Map.of("id","i","project_id","p","created_at",Instant.now(),"updated_at",Instant.now(),"body",body);
      when(db.queryForList(anyString(),eq("t"),eq("p"),eq(10001),eq(0))).thenReturn(List.of(row));
      for (var role : List.of("viewer","editor")) {
        doReturn(Json.obj("projectRole",role)).when(projects).access(user,"p",false);
        var response = (ObjectNode)controller.list("p","data-sources",null,null,0);
        var shown = response.at("/dataSources/0/config");
        assertTrue(shown.isObject());
        for (String key : List.of("url","credentialRef",type.equals("mqtt")?"topic":"view"))
          assertEquals(role.equals("viewer") ? "" : config.path(key).asText(), shown.path(key).asText());
      }
    }
  }

  @Test void cannotReadLiveIndustrialDataThroughAnotherProjectsPublication() {
    var db = mock(JdbcTemplate.class);
    var projects = spy(new Projects(db,null,null,null,null));
    var sources = mock(SourceClient.class);
    var user = Auth.User.publicationReader("t","root");
    var service = new Publications(projects,null,null,sources);
    doReturn(Json.obj()).when(projects).access(user,"root",false);
    var plant = Json.obj("assets",List.of(Json.obj("id","asset")),
        "dataSources",List.of(Json.obj("id","s","sourceType","mqtt","config",mqtt())),
        "dataBindings",List.of(Json.obj("assetRecordId","asset","dataSourceId","s")));
    var snapshot = Json.obj("projects",Json.obj("plant",plant));
    when(db.queryForList(anyString(),eq("t"),eq("root"),eq("v"))).thenReturn(List.of(Map.of("snapshot",snapshot.toString())));
    var error = assertThrows(ApiException.class, () -> service.runtimeAsset(user,"root","v","plant","asset"));
    assertEquals("project_not_found",error.code);
    verifyNoInteractions(sources);
  }

  @Test void startupErrorsDoNotExposeUnknownConfigurationKeys() {
    var error = assertThrows(IllegalArgumentException.class, () -> new IndustrialProfiles("[{\"private-key-material\":true}]"));
    assertFalse(error.getMessage().contains("private-key-material"));
  }
}

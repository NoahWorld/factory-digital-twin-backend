package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.apache.tomcat.websocket.server.WsSci;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.socket.config.annotation.EnableWebSocket;

/** Real Paho subscriber, field mapping, scheduled WebSocket gateway. No database or external broker. */
class MqttCapacityTest {
  static final String ORIGIN = "http://127.0.0.1:" + Integer.getInteger("mqtt.browser.port", 5174);
  static final String PROJECT = "mqtt-capacity";
  static final String TENANT = "local";
  static final int PERIOD_MS = 200;
  static final Path OUT = Path.of("target", "mqtt-capacity");

  static ObjectNode config(int count, String address) {
    var config = TwinDriveDocuments.emptyConfig().put("enabled", true);
    config.set("connection", ApiMotionSourcesTest.connection("mqtt", address)
        .put("topic", "line/state").put("credentialRef", "fixture").put("timeoutMs", 5000));
    var points = config.putArray("points");
    var bindings = config.putArray("bindings");
    for (int i = 0; i < count; i++) {
      String key = "p" + i;
      points.add(Json.obj("id", key, "label", "工位 " + i, "assetId", "", "metricKey", key,
          "unit", "", "sourcePath", "readings[" + i + "]", "min", 0, "max", 1000,
          "initialValue", 0, "maxSpeed", 0, "staleAfterMs", 3000));
      bindings.add(Json.obj("id", key, "label", "工位 " + i + " 状态灯", "pointId", key,
          "target", Json.obj("instanceId", "line", "modelAssetId", "rack", "nodeName", key),
          "parentBindingId", null, "useNodeRestPose", true, "kind", "visibility", "axis", List.of(0,1,0),
          "pivot", List.of(0,0,0), "valueScale", 1, "valueOffset", -500, "poses", List.of()));
    }
    return config;
  }

  static ObjectNode frame(int count, int sequence) {
    var data = Json.obj("timestamp", Instant.now().toString(), "sequence", sequence);
    var readings = data.putArray("readings");
    for (int i = 0; i < count; i++) readings.add((37 * i + 113 * sequence) % 1000 + 1);
    return data;
  }

  @Test void limitsMatchSchemaProbeAndSemanticValidation() {
    var config = config(1000, "mqtt://127.0.0.1:1883");
    var contracts = new Contracts();
    contracts.validate("TwinDrivePatch", Json.obj("expectedRevision", 0, "config", config));
    TwinDriveDocuments.validate(config);
    var source = new ApiMotionSources(mock(TwinDriveDocuments.class), new SourceClient(""), 0);
    try {
      var fields = new ArrayList<ObjectNode>();
      var sample = frame(1000, 1).put("extra", 42);
      source.flatten(sample, "", fields, 0);
      assertEquals(1002, fields.size());
      assertEquals("readings[999]", fields.getLast().path("path").asText());
    } finally { source.stop(); }
    for (String field : List.of("points", "bindings")) {
      var invalid = config.deepCopy();
      invalid.withArray(field).add(invalid.path(field).get(0).deepCopy());
      assertThrows(ApiException.class, () -> contracts.validate("TwinDrivePatch", Json.obj("expectedRevision", 0, "config", invalid)));
      assertTrue(assertThrows(ApiException.class, () -> TwinDriveDocuments.validate(invalid)).getMessage().contains("budget"));
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableWebSocket @EnableWebMvc @EnableScheduling
  @Import(TwinDriveWebSocket.class)
  static class Server {
    @Bean TomcatServletWebServerFactory tomcat() throws Exception {
      var factory = new TomcatServletWebServerFactory(0);
      factory.setAddress(InetAddress.getByName("127.0.0.1"));
      factory.addContextCustomizers(c -> c.addServletContainerInitializer(new WsSci(), Set.of()));
      return factory;
    }
    @Bean DispatcherServlet dispatcherServlet() { return new DispatcherServlet(); }
  }

  static void await(BooleanSupplier done, int seconds, String error) throws Exception {
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    while (!done.getAsBoolean()) {
      if (System.nanoTime() >= until) fail(error);
      Thread.sleep(10);
    }
  }

  /** scripts/test-mqtt-capacity.mjs starts the isolated test and connects an actual browser. */
  @Test @EnabledIfSystemProperty(named = "mqtt.capacity", matches = "smoke|short|full")
  void measureLoopbackWithBrowser() throws Exception {
    String mode = System.getProperty("mqtt.capacity");
    int count = mode.equals("smoke") ? 8 : 1000;
    int frames = switch (mode) { case "smoke" -> 3; case "short" -> 30; default -> 300; };
    var samples = new ArrayList<ObjectNode>();
    long[] start = new long[1];
    try (var broker = new IndustrialClientTest.Broker(0, frames, index -> {
      // Pace from a fixed origin: browser speed must not throttle the synthetic sender.
      if (index == 0) start[0] = System.nanoTime();
      long due = start[0] + TimeUnit.MILLISECONDS.toNanos((long) PERIOD_MS * index);
      while (System.nanoTime() < due) LockSupport.parkNanos(due - System.nanoTime());
      return frame(count, index + 1).toString();
    }); var context = new AnnotationConfigServletWebServerApplicationContext()) {
      String address = broker.target(5000).url();
      var config = config(count, address);
      TwinDriveDocuments.validate(config);
      var document = Json.obj("revision", 1, "config", config);
      var docs = mock(TwinDriveDocuments.class);
      var user = new Auth.User("fixture", TENANT, "local@example.invalid", "fixture", "Test", "viewer", true, true);
      when(docs.read(user, PROJECT)).thenReturn(document);
      when(docs.stored(TENANT, PROJECT)).thenReturn(document);
      when(docs.apiProjects()).thenReturn(List.of(new TwinDriveDocuments.AutomaticProject(TENANT, PROJECT)));
      var projects = mock(Projects.class);
      when(projects.access(user, PROJECT, false)).thenReturn(Json.obj("projectType", "3d"));
      var auth = mock(Auth.class);
      when(auth.token(any())).thenReturn("fixture");
      when(auth.fromToken("fixture")).thenReturn(user);
      var profile = Json.obj("tenant", TENANT, "project", PROJECT, "credentialRef", "fixture", "url", address, "topic", "line/state");
      var client = new SourceClient("", new IndustrialProfiles(List.of(profile).toString()));
      var source = new ApiMotionSources(docs, client, 0) {
        @Override void accept(Observation observation, ObjectNode payload, long attempt) {
          long before = System.nanoTime();
          super.accept(observation, payload, attempt);
          long mapped = System.currentTimeMillis();
          var data = Json.obj("sequence", payload.path("sequence"), "timestamp", payload.path("timestamp"),
              "mappedAt", mapped, "mappingMs", (System.nanoTime() - before) / 1e6);
          synchronized (observation) {
            var result = observation.snapshot;
            int correct = 0;
            for (int i = 0; i < count; i++) {
              var point = result.path("points").path("p" + i);
              if ("good".equals(point.path("quality").asText()) && point.path("value").asDouble() == payload.path("readings").get(i).asDouble()) correct++;
            }
            samples.add(data.put("correct", correct));
          }
        }
      };
      try {
        var runtime = new TwinDriveRuntime(docs, projects, source);
        var factory = context.getBeanFactory();
        factory.registerSingleton("runtime", runtime);
        factory.registerSingleton("projects", projects);
        factory.registerSingleton("auth", auth);
        factory.registerSingleton("publicShares", mock(PublicShares.class));
        factory.registerSingleton("filter", new RequestFilter(ORIGIN, "api"));
        context.register(Server.class);
        context.refresh();
        var gateway = context.getBean(TwinDriveWebSocket.class);
        Files.createDirectories(OUT);
        Files.writeString(OUT.resolve("ready.json"), Json.obj("port", context.getWebServer().getPort(), "origin", ORIGIN,
            "project", PROJECT, "config", config, "periodMs", PERIOD_MS, "frames", frames).toString());
        await(() -> gateway.connections.values().stream().anyMatch(c -> {
          synchronized (c) { return c.subscribedRevision == 1; }
        }), 20, "Missing browser subscription");
        source.collect();
        await(gateway.connections::isEmpty, frames * PERIOD_MS / 1000 + 18, "Browser did not acknowledge the last frame by closing");
        var observation = source.ensure(TENANT, PROJECT, document);
        synchronized (observation) {
          Files.writeString(OUT.resolve("mapped.json"), samples.toString());
          assertEquals(frames, samples.size());
          for (int i = 0; i < frames; i++) {
            assertEquals(i + 1, samples.get(i).path("sequence").asInt());
            assertEquals(count, samples.get(i).path("correct").asInt());
          }
        }
      } finally { source.stop(); }
      broker.awaitDisconnect();
    }
  }
}

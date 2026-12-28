package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class WebSocketSourcesTest {
  private static ObjectNode config(String address) {
    return Json.obj("url", address, "heartbeatSeconds", 1, "reconnectMaxSeconds", 4,
        "credentialRef", null, "timestampPath", "$.timestamp");
  }

  private static ObjectNode source(String address) {
    return Json.obj("name", "机械臂", "sourceType", "websocket", "config", config(address));
  }

  @Test void configAndArchiveValidationDoNotAllowUntrustedDestinations() {
    var client = new SourceClient("https://gateway.example:8443");
    var data = new DataConfiguration(null, new Contracts(), client);
    var sample = source(ApiMotionSources.WS_PATH);
    data.validate("tenant", "project", "data-sources", sample);
    ((ObjectNode) sample.get("config")).remove("timestampPath");
    data.validate("tenant", "project", "data-sources", sample);
    data.validate("tenant", "project", "data-sources", source("wss://gateway.example:8443/live?line=42"));
    var imported = config("wss://other.example/live");
    WebSocketSources.validateSyntax(imported);
    assertEquals("source_origin_denied", assertThrows(ApiException.class, () -> client.streams.endpoint(imported)).code);
    for (String url : List.of("http://gateway.example:8443/feed", "//gateway.example/live", "/api/v1/users",
        "wss://u:pwd@gateway.example:8443/feed", "ws://gateway.example#x", "ws://gateway.example/?%74oken=t",
        " " + ApiMotionSources.WS_PATH, ApiMotionSources.WS_PATH + "?x=1")) {
      assertThrows(ApiException.class, () -> WebSocketSources.validateSyntax(config(url)), url);
    }
    for (String key : List.of("heartbeatSeconds", "reconnectMaxSeconds"))
      for (int v : List.of(0, 3601))
        assertThrows(ApiException.class, () -> WebSocketSources.validateSyntax(config(ApiMotionSources.WS_PATH).put(key, v)));
    assertThrows(ApiException.class, () -> WebSocketSources.validateSyntax(config(ApiMotionSources.WS_PATH).put("timestampPath", "ts")));
    assertThrows(ApiException.class, () -> WebSocketSources.validateSyntax(config(ApiMotionSources.WS_PATH).put("credentialRef", "secret")));
    assertThrows(ApiException.class, () -> WebSocketSources.validateSyntax(config(ApiMotionSources.WS_PATH).put("subscribeMessage", "{}")));
  }

  @Test void realServerDeliversNewFramesForProbeAndDatasetOnTheSameSocket() throws Exception {
    try (var context = new SpringApplication(TestBusinessNetworkTest.TestApplication.class).run("--server.port=0",
        "--spring.config.location=optional:classpath:/motion-source-test.properties",
        "--spring.main.banner-mode=off", "--logging.level.root=WARN")) {
      int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
      var client = new SourceClient("", new IndustrialProfiles(""), port);
      var endpoint = context.getBean(TestBusinessWebSocket.class);
      var src = source(ApiMotionSources.WS_PATH).put("id", "sensor");
      try {
        var probe = client.probe("t", "p", "sensor", src);
        assertEquals("websocket", probe.at("/dataSource/sourceType").asText());
        assertTrue(probe.path("fields").findValuesAsText("path").contains("$[\"items\"][1][\"angleDeg\"]"));
        assertEquals(1, endpoint.connections.size());
        String socketId = endpoint.connections.keySet().iterator().next();
        var before = Instant.parse(probe.path("sourceTimestamp").asText());
        var after = client.collect("t", "p", src);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!Instant.parse(after.path("sourceTimestamp").asText()).isAfter(before) && System.nanoTime() < deadline) {
          Thread.sleep(40);
          after = client.collect("t", "p", src);
        }
        assertTrue(Instant.parse(after.path("sourceTimestamp").asText()).isAfter(before));
        assertEquals(List.of(socketId), List.copyOf(endpoint.connections.keySet()));
        var rows = Datasets.projectRows(Json.obj("arrayPath", "$.items", "fields",
            List.of(Json.obj("type", "number", "path", "$.angleDeg"))), after, SourceClient.intervalSeconds(src));
        assertEquals(4, rows.path("totalRows").asInt());
        assertEquals(1, rows.path("intervalSeconds").asInt());
        double angle = after.at("/payload/robot/shoulderDeg").asDouble();
        assertEquals(Math.round(angle * 100) / 100.0, rows.at("/rows/1/0").doubleValue());
        endpoint.close(endpoint.connections.get(socketId), org.springframework.web.socket.CloseStatus.SERVER_ERROR);
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        ApiException disconnected = null;
        do {
          try { client.collect("t", "p", src); }
          catch (ApiException error) { disconnected = error; break; }
          Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        assertNotNull(disconnected);
        assertTrue(List.of("source_connection_failed", "source_socket_closed").contains(disconnected.code));
        Thread.sleep(1050);
        var recovered = client.collect("t", "p", src);
        assertTrue(Instant.parse(recovered.path("sourceTimestamp").asText())
            .isAfter(Instant.parse(after.path("sourceTimestamp").asText())));
        assertEquals(1, endpoint.connections.size());
        assertFalse(endpoint.connections.containsKey(socketId));
        client.collect("t2", "p", src);
        client.collect("t", "p2", src);
        client.collect("t", "p", src.deepCopy().put("id", "sensor2"));
        assertEquals(4, endpoint.connections.size());
      } finally {
        client.closeStreams();
      }
      assertThrows(ApiException.class, () -> client.collect("t", "p", src));
    }
  }

  @Test void collectorOnlyAcceptsTheExactLoopbackSampleHandshake() throws Exception {
    var filter = new RequestFilter("http://browser.example", "collector");
    for (String change : List.of("peer", "origin", "upgrade", "path", "none")) {
      var req = new MockHttpServletRequest("GET", change.equals("path") ? "/api/v1/users" : ApiMotionSources.WS_PATH);
      req.setRemoteAddr(change.equals("peer") ? "192.0.2.1" : "127.0.0.1");
      req.setLocalPort(18080);
      req.addHeader("Origin", change.equals("origin") ? "http://127.0.0.1:1234" : "http://127.0.0.1:18080");
      if (!change.equals("upgrade")) req.addHeader("Upgrade", "websocket");
      var response = new MockHttpServletResponse();
      filter.doFilter(req, response, (r, s) -> response.setStatus(101));
      assertEquals(change.equals("none") ? 101 : 404, response.getStatus());
    }
  }

  @Test void feedsRetainTheOriginalTimeAndDiscardLateFramesFromDisconnectedSockets() throws Exception {
    var http = mock(java.net.http.HttpClient.class);
    var builder = mock(WebSocket.Builder.class, RETURNS_SELF);
    when(http.newWebSocketBuilder()).thenReturn(builder);
    var listeners = new java.util.ArrayList<WebSocket.Listener>();
    when(builder.buildAsync(any(), any())).thenAnswer(call -> {
      var socket = mock(WebSocket.class);
      WebSocket.Listener listener = call.getArgument(1);
      listeners.add(listener);
      listener.onOpen(socket);
      listener.onText(socket, "{  \"n\": " + listeners.size() + " }", true);
      return java.util.concurrent.CompletableFuture.completedFuture(socket);
    });
    var feeds = new WebSocketSources(http, java.util.Set.of("https://gateway.example"), 8080);
    var cfg = config("wss://gateway.example/feed").putNull("timestampPath");
    try {
      var first = feeds.read("t", "p", "source", cfg);
      assertEquals(1, first.at("/payload/n").asInt());
      assertEquals("{  \"n\": 1 }".length(), first.path("responseBytes").asInt());
      assertEquals(first, feeds.read("t", "p", "source", cfg));
      assertEquals(1, listeners.size());
      var old = listeners.getFirst();
      var detached = mock(WebSocket.class);
      old.onError(detached, new java.io.IOException("private query"));
      var denied = assertThrows(ApiException.class, () -> feeds.read("t", "p", "source", cfg));
      assertEquals("source_connection_failed", denied.code);
      assertFalse(denied.getMessage().contains("private"));
      assertEquals(1, listeners.size());
      Thread.sleep(1050);
      assertEquals(2, feeds.read("t", "p", "source", cfg).at("/payload/n").asInt());
      old.onText(detached, "{\"n\":1000}", true);
      assertEquals(2, feeds.read("t", "p", "source", cfg).at("/payload/n").asInt());
      verify(builder, never()).header(any(), any());
    } finally {
      feeds.close();
    }
  }

  @Test void collectorIncludesWebSocketLeasesAndPublishesWithANonzeroInterval() {
    var fixture = new CollectorTest();
    var row = CollectorTest.row("arm", "websocket");
    row.put("body", source(ApiMotionSources.WS_PATH).toString());
    fixture.due.add(row);
    when(fixture.db.queryForList(contains("lease_until>now()"), eq("arm"), eq("tenant"),
        eq(fixture.collector.owner), eq(5L))).thenReturn(List.of(java.util.Map.of("id", "arm")));
    var frame = Json.obj("quality", "good", "payload", Json.obj("n", 10));
    var claimed = source(ApiMotionSources.WS_PATH).put("id", "arm");
    when(fixture.client.collect("tenant", "project", claimed)).thenReturn(frame);
    try {
      fixture.collector.collect();
    } finally {
      fixture.stop();
    }
    verify(fixture.runtime).publish("tenant", "project", "arm", frame);
    verify(fixture.db).update(contains("next_poll_at=now()"), eq(1), eq("arm"), eq(5L));
  }

  @Test void fragmentedJsonIsBoundedAndBadFramesEndTheAttempt() {
    var socket = mock(WebSocket.class);
    var sample = new AtomicReference<ObjectNode>();
    var error = new AtomicReference<Throwable>();
    var listener = new ApiMotionSources.UpstreamListener(config(ApiMotionSources.WS_PATH), (payload, size) -> sample.set(payload), error::set);
    listener.onText(socket, "{\"line\":", false);
    assertNull(sample.get());
    listener.onText(socket, "42}", true);
    assertEquals(42, sample.get().path("line").asInt());
    listener.onText(socket, "大".repeat(90000), true);
    assertEquals("source_payload_too_large", ((ApiException) error.get()).code);
    listener = new ApiMotionSources.UpstreamListener(config(ApiMotionSources.WS_PATH), (payload, size) -> sample.set(payload), error::set);
    listener.onBinary(socket, ByteBuffer.wrap(new byte[2]), true);
    assertEquals("source_binary_not_supported", ((ApiException) error.get()).code);
    verify(socket, times(2)).abort();
  }
}

package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;

class OnlineModelsTest {
  final String key = "e".repeat(64);
  final byte[] bytes = "glTF".getBytes();
  String id = "online:" + "a".repeat(64);
  final AtomicInteger downloads = new AtomicInteger();
  HttpServer server;
  OnlineModels models;
  int status = 200;
  byte[] manifest;

  @BeforeEach void start() throws Exception {
    var entry = Json.obj("id", id, "onlineFolder", "SMT", "originalFilename", "SMT-U2.glb",
        "byteSize", bytes.length, "createdAt", "2026-12-26T00:00:00Z",
        "sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
        "inspection", Json.obj("meshCount", 10, "animationCount", 0, "externalResourceCount", 0));
    manifest = Json.M.writeValueAsBytes(List.of(entry));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        var path = exchange.getRequestURI().getPath();
        assertEquals("GET", exchange.getRequestMethod());
        assertEquals("Bearer " + key, exchange.getRequestHeaders().getFirst("Authorization"));
        byte[] payload;
        if (path.equals("/catalog")) payload = manifest;
        else {
          assertEquals("/models/" + id, path);
          downloads.incrementAndGet();
          payload = bytes;
        }
        exchange.sendResponseHeaders(status, payload.length);
        exchange.getResponseBody().write(payload);
      }
    });
    server.start();
    models = new OnlineModels("local", "http://127.0.0.1:" + server.getAddress().getPort(), key);
  }
  @AfterEach void stop() { server.stop(0); }

  @Test void restrictsScopeAndProjectsWithoutPersistingFiles() {
    assertFalse(models.enabled("other"));
    assertTrue(models.list("other", "p1").isEmpty());
    assertNull(models.metadata("local", "builtin:old"));
    assertThrows(ApiException.class, () -> models.download("other", id));
    assertThrows(ApiException.class, () -> models.download("local", "online:../projects"));
    assertEquals(0, downloads.get());
    var first = models.list("local", "p1").getFirst();
    assertEquals("online", first.path("source").asText());
    assertEquals("p1", first.path("projectId").asText());
    assertEquals("p2", models.list("local", "p2").getFirst().path("projectId").asText());
    assertEquals("p1", first.path("projectId").asText());
    assertEquals(10, models.metadata("local", id).path("inspection").path("meshCount").asInt());
    assertArrayEquals(bytes, models.download("local", id).getBody());
    bytes[0]++;
    assertThrows(ApiException.class, () -> models.download("local", id));
    assertEquals(2, downloads.get());
  }

  @Test void rejectsIncompleteOrUnavailableCatalog() {
    status = 403;
    assertEquals(503, assertThrows(ApiException.class, () -> models.list("local", "p1")).status);
    status = 200;
    manifest = "[{}]".getBytes();
    assertEquals(503, assertThrows(ApiException.class, () -> models.list("local", "p1")).status);
  }
}

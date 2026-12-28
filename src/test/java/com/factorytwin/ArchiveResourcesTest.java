package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ArchiveResourcesTest {
  final Auth.User user = new Auth.User("u", "tenant", "u@example.invalid", "u", "User",
      "delivery_manager", true, true);
  final JdbcTemplate db = mock(JdbcTemplate.class);
  final Projects projects = spy(new Projects(db, null, null, null, null));
  @TempDir Path temp;

  private static ObjectNode file(byte[] bytes, String kind, String filename) throws Exception {
    String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    var file = Json.obj("id", Json.id(), "kind", kind, "filename", filename,
        "sha256", digest, "byteSize", bytes.length);
    ArchiveResources.encode(file, new ByteArrayInputStream(bytes));
    return file;
  }

  @Test void chunksRoundTripWithoutChangingJacksonSettings() throws Exception {
    var body = Arrays.copyOf(new byte[]{(byte) 255,(byte) 216,(byte) 255}, 768 * 1024 + 17);
    body[body.length-1] = 127;
    var image = file(body, "image", "封面.jpg");
    assertEquals(2, image.path("chunks").size());
    assertEquals(1024 * 1024, image.at("/chunks/0").textValue().length());
    Path path = temp.resolve("restored");
    var checked = ArchiveResources.decode(Json.parse(image.toString()), path);
    assertEquals("image/jpeg", checked.get("contentType").textValue());
    assertArrayEquals(body, Files.readAllBytes(path));
    assertThrows(ApiException.class, () -> ArchiveResources.encode(image,
        new ByteArrayInputStream(Arrays.copyOf(body, body.length - 1))));
  }

  @Test void verifiesChecksumSignatureEncodingAndSelfContainedModels() throws Exception {
    var media = file("ID3!".getBytes(), "media", "告警.mp3");
    var path = temp.resolve("restored");
    assertEquals("audio/mpeg", ArchiveResources.decode(media, path).path("contentType").asText());
    assertThrows(ApiException.class, () -> ArchiveResources.decode(media.deepCopy().put("sha256", "0".repeat(64)), path));
    assertThrows(ApiException.class, () -> ArchiveResources.decode(media.deepCopy().put("filename", "视频.mp4"), path));
    media.withArray("chunks").removeAll().add("!!!!!!!!");
    assertThrows(ApiException.class, () -> ArchiveResources.decode(media, path));
    var model = file("""
        {"asset":{"version":"2.0"},"buffers":[{"uri":"other.bin"}]}
        """.getBytes(), "model", "外部模型.gltf");
    assertThrows(ApiException.class, () -> ArchiveResources.decode(model, path));
  }

  @Test void checksProjectAccessAndBoundsBeforeStorage() throws Exception {
    var service = new ArchiveResources(projects, null);
    doThrow(new ApiException(403, "denied", "denied")).when(projects).access(user, "other", true);
    assertEquals(403, assertThrows(ApiException.class, () -> service.exportFiles(user, "other")).status);
    assertEquals(403, assertThrows(ApiException.class,
        () -> service.importFiles(user, "other", Json.M.createArrayNode())).status);
    doReturn(Json.obj()).when(projects).access(user, "p", true);
    var entry = file("ID3!".getBytes(), "media", "audio.mp3");
    var files = Json.M.createArrayNode().add(entry);
    for (var invalid : List.of(entry.deepCopy(), entry.deepCopy().put("id", "online:test"),
        entry.deepCopy().put("id", Json.id()).put("filename", "../audio.mp3"),
        entry.deepCopy().put("id", Json.id()).put("object_key", "other"))) {
      assertThrows(ApiException.class, () -> service.importFiles(user, "p", files.deepCopy().add(invalid)));
    }
    entry.put("filename", "line.mp4").put("byteSize", 48 * 1024 * 1024 + 1);
    assertEquals(413, assertThrows(ApiException.class, () -> service.importFiles(user, "p", files)).status);
    verifyNoInteractions(db);
  }

  @Test void restoresUnderNewKeyAndCleansUpOnlyThatKeyOnRollback() throws Exception {
    byte[] bytes = "ID3!".getBytes();
    var media = file(bytes, "media", "alarm.mp3");
    String oldId = media.path("id").asText();
    String original = "/snapshot/tenant/source/" + oldId;
    var objects = new ConcurrentHashMap<String, byte[]>();
    objects.put(original, bytes);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        var key = exchange.getRequestURI().getPath();
        switch (exchange.getRequestMethod()) {
          case "GET" -> {
            byte[] content = objects.get(key);
            exchange.sendResponseHeaders(200, content.length);
            exchange.getResponseBody().write(content);
          }
          case "PUT" -> {
            objects.put(key, exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(200, -1);
          }
          case "DELETE" -> {
            objects.remove(key);
            exchange.sendResponseHeaders(204, -1);
          }
          default -> exchange.sendResponseHeaders(400, -1);
        }
      }
    });
    server.start();
    String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
    TransactionSynchronizationManager.initSynchronization();
    try (var storage = new ObjectStorage(endpoint, endpoint, "us-east-1", "snapshot", Json.id(), Json.id())) {
      doReturn(Json.obj()).when(projects).access(eq(user), anyString(), eq(true));
      when(db.queryForList(contains("state='ready'"), eq("tenant"), eq("source"), eq(1001)))
          .thenReturn(List.of(Map.of("id",oldId, "byte_size",4L, "kind","media", "filename","alarm.mp3",
              "sha256", media.path("sha256").asText(), "object_key","tenant/source/" + oldId)));
      var service = new ArchiveResources(projects, storage);
      var files = service.exportFiles(user, "source");
      assertEquals(1, files.size());
      assertFalse(files.toString().contains("tenant/source/"));
      var ids = service.importFiles(user, "copy", files);
      assertNotEquals(oldId, ids.get(oldId));
      assertArrayEquals(bytes, objects.get("/snapshot/tenant/copy/" + ids.get(oldId)));
      for (var sync : TransactionSynchronizationManager.getSynchronizations())
        sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
      assertEquals(Set.of(original), objects.keySet());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
      server.stop(0);
    }
  }
}

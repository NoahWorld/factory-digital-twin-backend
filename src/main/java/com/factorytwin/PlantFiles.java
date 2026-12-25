package com.factorytwin;

import jakarta.servlet.http.HttpServletResponse;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.sync.RequestBody;

/** Private source and frame storage. Never expose bucket keys, URLs or credentials. */
@Service
class PlantFiles {
  static final long SOURCE_LIMIT = 100L * 1024 * 1024;
  static final long FRAME_LIMIT = 200L * 1024 * 1024;
  static final long TOTAL_LIMIT = 500L * 1024 * 1024;
  private static final Logger log = LoggerFactory.getLogger(PlantFiles.class);
  private final ObjectStorage store;
  private final JdbcTemplate db;
  private final String mode;
  private final AtomicBoolean cleaning = new AtomicBoolean();

  PlantFiles(ObjectStorage store, JdbcTemplate db, @Value("${twin.mode}") String mode) {
    this.store = store;
    this.db = db;
    this.mode = mode;
  }

  // Called outside any project/lease transaction. A crashed upload is reclaimed.
  String stage(InputStream in, long size, boolean model) throws IOException {
    if (size <= 0 || size > (model ? FRAME_LIMIT : SOURCE_LIMIT))
      throw new ApiException(413, "plant_file_size", model ? "模型不能为空或超过 200 MiB。" : "SPP 不能为空或超过 100 MiB。");
    Path tmp = Files.createTempFile("plant-upload-", model ? ".glb" : ".spp");
    try {
      try (var out = Files.newOutputStream(tmp)) {
        byte[] buf = new byte[65536];
        long left = size;
        while (left > 0) {
          int n = in.read(buf, 0, (int) Math.min(left, buf.length));
          Json.require(n != -1, "上传数据不完整。");
          out.write(buf, 0, n);
          left -= n;
        }
        Json.require(in.read() == -1, "文件长度与声明不符。");
      }
      if (model) checkModel(tmp);
      else checkSource(tmp);
      String key = "plant/" + Json.id() + (model ? ".glb" : ".spp");
      db.update("INSERT INTO plant_object_cleanup(object_key, not_before) VALUES (?,now()+interval '1 hour')", key);
      store.client.putObject(b -> b.bucket(store.bucket).key(key)
          .contentType(model ? "model/gltf-binary" : "application/octet-stream"), RequestBody.fromFile(tmp));
      return key;
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  static void checkSource(Path path) throws IOException {
    // Supported SPP files are OLE containers. The isolated agent validates the actual Plant content.
    try (var in = new DataInputStream(Files.newInputStream(path))) {
      if (Files.size(path) < 512 || in.readLong() != 0xd0cf11e0a1b11ae1L)
        throw new ApiException(415, "plant_invalid_spp", "文件不是支持的 SPP 复合文档。");
    }
  }

  static void checkModel(Path path) throws IOException {
    try {
      var inspection = FileInspection.model(path, "glb");
      Json.require(inspection.path("nodeCount").asInt() > 0 && inspection.path("meshCount").asInt() > 0
          && inspection.path("sceneCount").asInt() > 0, "GLB 没有可显示的网格。");
    } catch (EOFException | com.fasterxml.jackson.core.JsonProcessingException ex) {
      throw new ApiException(400, "plant_invalid_glb", "GLB 模型文件损坏。");
    }
  }

  // Part of the same transaction as inserting the owning row.
  void attach(String key) {
    int removed = db.update("DELETE FROM plant_object_cleanup WHERE object_key=? AND not_before>now()", key);
    if (removed != 1) throw new ApiException(409, "plant_storage_expired", "文件上传已过期。");
  }

  // A deliberate re-import gets a distinct key so deletion and retention stay per version.
  String copySource(String key, long size) throws IOException {
    try (var source = store.client.getObject(b -> b.bucket(store.bucket).key(key))) {
      return stage(source, size, false);
    }
  }

  void stream(String key, long size, String type, HttpServletResponse response) throws IOException {
    try (var source = store.client.getObject(b -> b.bucket(store.bucket).key(key))) {
      if (!Long.valueOf(size).equals(source.response().contentLength()))
        throw new ApiException(502, "plant_size_mismatch", "存储文件长度与记录不符。");
      response.setContentLengthLong(size);
      response.setContentType(type);
      response.setHeader("Cache-Control", "private, no-store");
      source.transferTo(response.getOutputStream());
    }
  }

  @Scheduled(fixedDelay = 15000)
  void cleanup() {
    if (!"api".equals(mode) || !cleaning.compareAndSet(false, true)) return;
    // Storage timeouts must not stall other scheduled business tasks.
    Thread.startVirtualThread(() -> {
      try {
        var keys = db.queryForList("""
            UPDATE plant_object_cleanup SET not_before=now()+interval '5 minutes'
            WHERE object_key IN (SELECT object_key FROM plant_object_cleanup WHERE not_before<=now()
              ORDER BY not_before LIMIT 25 FOR UPDATE SKIP LOCKED) RETURNING object_key
            """, String.class);
        for (String key : keys) {
          try {
            store.client.deleteObject(b -> b.bucket(store.bucket).key(key));
            db.update("DELETE FROM plant_object_cleanup WHERE object_key=?", key);
          } catch (RuntimeException ex) {
            log.warn("plant_cleanup_retry key={}", key, ex);
          }
        }
      } catch (RuntimeException ex) {
        log.error("plant_cleanup_failed", ex);
      } finally {
        cleaning.set(false);
      }
    });
  }
}

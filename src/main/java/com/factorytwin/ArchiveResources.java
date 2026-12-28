package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.core.sync.RequestBody;

/** Only ready project-owned bytes travel with an editable project. Catalog IDs stay external. */
@Service
class ArchiveResources {
  private static final Logger log = LoggerFactory.getLogger(ArchiveResources.class);
  private static final int MAX_FILES = 1000;
  private static final long MAX_BYTES = 48L * 1024 * 1024;
  // Each encoded string fits in 1 MiB, including large GLBs serialized into a JSONB template.
  private static final int CHUNK = 768 * 1024;
  private final Projects projects;
  private final ObjectStorage store;

  ArchiveResources(Projects projects, ObjectStorage store) {
    this.projects = projects;
    this.store = store;
  }

  private static void budget(int count, long bytes) {
    if (count > MAX_FILES || bytes > MAX_BYTES)
      throw new ApiException(413, "archive_resources_too_large",
          "可编辑工程包最多包含 1000 个项目资源，资源原始大小合计不能超过 48 MiB。");
  }

  ArrayNode exportFiles(Auth.User user, String project) {
    projects.access(user, project, true);
    var rows = projects.db.queryForList("""
        SELECT id,kind,filename,byte_size,sha256,object_key FROM resources
        WHERE tenant_id=? AND project_id=? AND state='ready'
        ORDER BY created_at,id LIMIT ?
        """, user.tenant(), project, MAX_FILES + 1);
    long total = 0;
    for (var row : rows) {
      long size = ((Number) row.get("byte_size")).longValue();
      Json.require(size > 0 && size <= FileInspection.limit((String) row.get("kind"),
          (String) row.get("filename")), "项目资源大小与类型不匹配。");
      budget(rows.size(), total += size);
    }
    var files = Json.M.createArrayNode();
    for (var row : rows) {
      var file = files.addObject();
      file.put("id", (String) row.get("id")).put("kind", (String) row.get("kind"))
          .put("filename", (String) row.get("filename")).put("sha256", (String) row.get("sha256"))
          .put("byteSize", ((Number) row.get("byte_size")).longValue());
      try (var in = store.client.getObject(b -> b.bucket(store.bucket).key((String) row.get("object_key")))) {
        if (!Objects.equals(in.response().contentLength(), file.get("byteSize").longValue())) {
          in.abort();
          throw changed();
        }
        encode(file, in);
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to export resource " + row.get("id"), e);
      }
    }
    return files;
  }

  private static ApiException changed() {
    return new ApiException(409, "archive_resource_changed", "资源内容与入库记录不符，请重新上传该资源。");
  }

  static void encode(ObjectNode file, InputStream in) throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
    var chunks = file.putArray("chunks");
    for (long left = file.path("byteSize").asLong(); left > 0; left -= CHUNK) {
      int size = (int) Math.min(CHUNK, left);
      byte[] bytes = in.readNBytes(size);
      if (size != bytes.length) throw changed();
      digest.update(bytes);
      chunks.add(Base64.getEncoder().encodeToString(bytes));
    }
    if (in.read() != -1 || !HexFormat.of().formatHex(digest.digest()).equals(file.path("sha256").asText()))
      throw changed();
  }

  Map<String, String> importFiles(Auth.User user, String newProject, JsonNode files) {
    projects.access(user, newProject, true);
    Json.require(files != null && files.isArray(), "工程资源列表格式错误。");
    budget(files.size(), 0);
    Map<String, String> ids = new LinkedHashMap<>();
    long total = 0;
    for (var file : files) {
      Json.fields(file, "id", "kind", "filename", "sha256", "byteSize", "chunks");
      String id = file.path("id").asText();
      Json.require(id.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
          && ids.putIfAbsent(id, Json.id()) == null, "工程资源标识无效或重复。");
      String kind = Json.text(file, "kind", 1, 5);
      String name = Json.text(file, "filename", 1, 240);
      long size = Json.integer(file, "byteSize", 1, FileInspection.limit(kind, name));
      budget(files.size(), total += size);
      Json.require(file.path("sha256").asText().matches("[a-f0-9]{64}")
          && file.path("chunks").isArray() && file.path("chunks").size() == (size + CHUNK - 1) / CHUNK,
          "工程资源摘要或分块数量错误。");
    }
    if (ids.isEmpty()) return ids;
    // Register before the first PUT: an interrupted response may still leave an object behind.
    List<String> writes = new ArrayList<>();
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void afterCompletion(int status) {
        if (status == STATUS_ROLLED_BACK) {
          for (String key : writes) {
            try {
              store.client.deleteObject(b -> b.bucket(store.bucket).key(key));
            } catch (RuntimeException cleanupError) {
              log.error("archive_object_cleanup_failed project={} key={}", newProject, key, cleanupError);
            }
          }
        } else if (status == STATUS_UNKNOWN) {
          log.error("archive_commit_unknown project={} objects={}", newProject, writes.size());
        }
      }
    });
    for (var file : files) {
      String id = ids.get(file.get("id").asText());
      String key = user.tenant() + "/" + newProject + "/" + id;
      String kind = file.get("kind").textValue(), name = file.get("filename").textValue();
      try {
        Path path = Files.createTempFile("dtwin-archive-", ".bin");
        try {
          ObjectNode checked = decode(file, path);
          String mime = checked.get("contentType").asText();
          projects.db.update("""
              INSERT INTO resources(id,tenant_id,project_id,kind,object_key,filename,content_type,
                                    byte_size,sha256,state,inspection)
              VALUES(?,?,?,?,?,?,?,?,?,'ready',?::jsonb)
              """, id, user.tenant(), newProject, kind, key, name, mime, checked.get("byteSize").asLong(),
              checked.get("sha256").asText(), checked.get("inspection").toString());
          writes.add(key);
          store.client.putObject(b -> b.bucket(store.bucket).key(key).contentType(mime), RequestBody.fromFile(path));
        } finally {
          Files.deleteIfExists(path);
        }
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to restore resource " + id, e);
      }
    }
    return ids;
  }

  static ObjectNode decode(JsonNode file, Path path) throws IOException {
    long left = file.path("byteSize").asLong();
    try (var out = Files.newOutputStream(path)) {
      for (var chunk : file.path("chunks")) {
        int bytes = (int) Math.min(CHUNK, left);
        Json.require(chunk.isTextual() && chunk.textValue().length() == (bytes + 2) / 3 * 4,
            "工程资源分块长度错误。");
        try {
          byte[] decoded = Base64.getDecoder().decode(chunk.textValue());
          Json.require(decoded.length == bytes, "工程资源分块长度错误。");
          out.write(decoded);
          left -= bytes;
        } catch (IllegalArgumentException invalidBase64) {
          throw new ApiException(400, "invalid_archive_chunk", "工程资源编码错误。");
        }
      }
    }
    Json.require(left == 0, "工程资源内容不完整。");
    ObjectNode checked;
    try {
      checked = FileInspection.inspect(path, file.path("kind").asText(), file.path("filename").asText());
    } catch (com.fasterxml.jackson.core.JsonProcessingException | EOFException e) {
      throw new ApiException(400, "invalid_archive_model", "工程内的模型文件格式错误。");
    }
    Json.require(checked.get("sha256").equals(file.get("sha256")), "工程资源摘要不匹配，文件可能损坏。");
    return checked;
  }
}

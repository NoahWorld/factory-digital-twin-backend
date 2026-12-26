package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.security.*;
import java.time.Duration;
import java.util.*;
import org.slf4j.*;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** Optional read-only model library. Only metadata is cached; bytes always come from the bridge. */
class OnlineModels {
  private static final Logger log = LoggerFactory.getLogger(OnlineModels.class);
  private static final int MAX_MODEL = 25 * 1024 * 1024;
  private final String tenant, endpoint, token;
  private final HttpClient client;
  private Map<String, ObjectNode> catalog = Map.of();
  private long refreshedAt;

  OnlineModels() {
    this(System.getenv("TWIN_ONLINE_MODELS_TENANT"), "http://host.docker.internal:18335",
        System.getenv("TWIN_ONLINE_MODELS_TOKEN"));
  }

  OnlineModels(String tenant, String endpoint, String token) {
    this.tenant = tenant;
    this.endpoint = endpoint;
    this.token = token;
    if (tenant != null && (tenant.isBlank() || token == null || !token.matches("[a-f0-9]{64}")))
      throw new IllegalStateException("Online model library requires a tenant and a local bridge token");
    client = tenant == null ? null : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .version(HttpClient.Version.HTTP_1_1).build();
  }

  static boolean isOnline(String id) { return id != null && id.startsWith("online:"); }
  boolean enabled(String scope) { return tenant != null && tenant.equals(scope); }

  List<ObjectNode> list(String scope, String projectId) {
    if (!enabled(scope)) return List.of();
    return index().values().stream().map(n -> n.deepCopy().put("projectId", projectId)).toList();
  }

  JsonNode metadata(String scope, String id) {
    if (!enabled(scope) || !isOnline(id)) return null;
    return index().get(id);
  }

  ResponseEntity<byte[]> download(String scope, String id) {
    JsonNode asset = metadata(scope, id);
    if (asset == null) throw new ApiException(404, "resource_not_found", "Unknown online model.");
    int size = asset.path("byteSize").intValue();
    byte[] body = read("/models/" + id, size);
    if (size != body.length || !sha256(body).equals(asset.path("sha256").textValue())) {
      log.error("online_model_content_changed id={}", id);
      throw new ApiException(409, "online_model_changed", "The online model version has changed.");
    }
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .contentType(MediaType.parseMediaType("model/gltf-binary")).body(body);
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private synchronized Map<String, ObjectNode> index() {
    if (refreshedAt != 0 && System.nanoTime() - refreshedAt < Duration.ofSeconds(30).toNanos())
      return catalog;
    var next = new LinkedHashMap<String, ObjectNode>();
    try {
      JsonNode entries = Json.M.readTree(read("/catalog", 8 * 1024 * 1024));
      if (entries == null || !entries.isArray()) throw new IOException("Expected an array");
      for (var entry : entries) {
        ObjectNode model = model(entry);
        if (next.put(model.get("id").asText(), model) != null)
          throw new IOException("Duplicate online model ID");
      }
    } catch (IOException ex) {
      throw unavailable("catalog", ex);
    }
    catalog = next;
    refreshedAt = System.nanoTime();
    return catalog;
  }

  private static ObjectNode model(JsonNode entry) throws IOException {
    String id = entry.path("id").asText(""), sha = entry.path("sha256").asText("");
    String name = entry.path("originalFilename").asText("");
    JsonNode info = entry.path("inspection");
    if (!id.matches("online:[a-f0-9]{64}") || !sha.matches("[a-f0-9]{64}")
        || !name.matches("[^/\\\\\\p{Cntrl}]{1,236}\\.[gG][lL][bB]")
        || !entry.path("onlineFolder").asText("").matches("[A-Za-z0-9_-]{1,64}")
        || !entry.path("byteSize").canConvertToInt() || entry.path("byteSize").asInt() < 1
        || entry.path("byteSize").asInt() > MAX_MODEL || info.path("meshCount").asInt(-1) < 0
        || info.path("animationCount").asInt(-1) < 0 || info.path("externalResourceCount").asInt(-1) != 0)
      throw new IOException("Invalid online model metadata");
    return Json.obj("id", id, "onlineFolder", entry.get("onlineFolder"), "originalFilename", name,
        "format", "glb", "contentType", "model/gltf-binary", "byteSize", entry.get("byteSize"),
        "sha256", sha, "createdAt", entry.get("createdAt"), "inspection", info, "source", "online",
        "state", "ready", "sourceImageAssetId", null, "generation", null, "compression", null,
        "sourceModelAssetId", null, "usage", Json.obj("count", 0, "nodes", List.of()));
  }

  private byte[] read(String path, int limit) {
    HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint + path))
        .header("Authorization", "Bearer " + token).timeout(Duration.ofSeconds(45)).GET().build();
    try {
      var result = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream stream = result.body()) {
        if (result.statusCode() != 200) throw new IOException("Bridge HTTP " + result.statusCode());
        byte[] body = stream.readNBytes(limit + 1);
        if (body.length > limit) throw new IOException("Response exceeds declared limit");
        return body;
      }
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw unavailable(path, ex);
    } catch (IOException ex) {
      throw unavailable(path, ex);
    }
  }

  private ApiException unavailable(String path, Exception cause) {
    log.warn("online_model_read_failed path={} cause={}", path, cause.toString());
    return new ApiException(503, "online_models_unavailable", "Online model library is unavailable.");
  }
}

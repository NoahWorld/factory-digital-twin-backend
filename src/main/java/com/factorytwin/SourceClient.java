package com.factorytwin;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class SourceClient {
  final Set<String> allowed;
  final IndustrialProfiles industrial;
  final WebSocketSources streams;
  final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(3))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  SourceClient(String origins) { this(origins, new IndustrialProfiles("")); }

  SourceClient(String origins, IndustrialProfiles industrial) { this(origins, industrial, 8080); }

  @org.springframework.beans.factory.annotation.Autowired
  public SourceClient(@Value("${twin.runtime-allowed-origins}") String origins, IndustrialProfiles industrial,
      @Value("${server.port:8080}") int port) {
    this.industrial = industrial;
    allowed = new HashSet<>(Arrays.asList(origins.split(",")));
    allowed.remove("");
    streams = new WebSocketSources(http, allowed, port);
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 1000)
  void maintainStreams() { streams.maintain(); }

  @jakarta.annotation.PreDestroy
  void closeStreams() { streams.close(); }

  static int intervalSeconds(JsonNode source) {
    return "websocket".equals(source.path("sourceType").asText()) ? 1
        : source.path("config").path("intervalSeconds").asInt();
  }

  public void validate(JsonNode cfg) {
    String origin = validateRestSyntax(cfg);
    TwinTransport.requireSecureSource(cfg.path("url").asText(),TwinTransport.STRICT);
    if (!allowed.contains(origin))
      throw new ApiException(403, "source_origin_denied",
          "Source origin is not in RUNTIME_ALLOWED_ORIGINS: " + origin);
  }

  // Editable archives may carry an inactive endpoint from a different deployment.
  static String validateRestSyntax(JsonNode cfg) {
    String address = Json.text(cfg, "url", 1, 2048);
    URI uri;
    try {
      uri = URI.create(address);
    } catch (IllegalArgumentException e) {
      throw new ApiException(400, "invalid_source_url", "Invalid source URL.");
    }
    Json.require(
        uri.getScheme() != null && Set.of("http", "https").contains(uri.getScheme())
            && uri.getHost() != null
            && uri.getRawUserInfo() == null
            && uri.getFragment() == null,
        "Source URL must be HTTP(S) without credentials or a fragment.");
    String origin = uri.getScheme() + "://" + uri.getRawAuthority();
    if (uri.getQuery() != null)
      Json.require(
          !uri.getQuery().matches("(?i).*(token|password|secret|api.?key|authorization)=.*"),
          "Credentials cannot be placed in the URL.");
    if (!cfg.path("credentialRef").isNull() && !cfg.path("credentialRef").isMissingNode())
      throw new ApiException(
          501,
          "credential_provider_not_configured",
          "Configure a credential provider before using credentialRef.");
    if (!cfg.path("timestampPath").isNull() && !cfg.path("timestampPath").isMissingNode())
      pathSyntax(cfg.path("timestampPath").asText());
    return origin;
  }

  static final Pattern PART =
      Pattern.compile(
          "\\.([A-Za-z_][A-Za-z0-9_-]*)|\\[(\\d+)\\]|\\[\"([^\"\\\\]+)\"\\]|\\['([^'\\\\]+)'\\]");

  public static void pathSyntax(String path) {
    Json.require(
        path.startsWith("$") && path.length() <= 240,
        "Only bounded JSON field paths are accepted.");
    Matcher matcher = PART.matcher(path);
    int pos = 1;
    while (matcher.find()) {
      Json.require(matcher.start() == pos, "Unsupported JSON field path syntax.");
      pos = matcher.end();
    }
    Json.require(pos == path.length(), "Unsupported JSON field path syntax.");
  }

  public static JsonNode value(JsonNode root, String path) {
    pathSyntax(path);
    JsonNode current = root;
    Matcher m = PART.matcher(path);
    while (m.find()) {
      if (m.group(2) != null) {
        try {
          current = current.path(Integer.parseInt(m.group(2)));
        } catch (NumberFormatException e) {
          throw new ApiException(400, "invalid_source_path", "Array index is too large.");
        }
      } else
        current =
            current.path(
                m.group(1) != null ? m.group(1) : m.group(3) != null ? m.group(3) : m.group(4));
    }
    return current;
  }

  void validateSource(String tenant, String project, JsonNode source) {
    var cfg = source.path("config");
    String type = source.path("sourceType").asText();
    if (IndustrialProfiles.supports(type)) {
      industrial.resolve(tenant, project, type, cfg);
      if (cfg.hasNonNull("timestampPath")) pathSyntax(cfg.path("timestampPath").asText());
    } else if ("rest_polling".equals(type)) validate(cfg);
    else if ("websocket".equals(type)) streams.endpoint(cfg);
    else throw new ApiException(400, "unsupported_source_protocol",
        "This collector does not support the requested upstream protocol.");
  }

  ObjectNode collect(String tenant, String project, JsonNode source) {
    var cfg = source.path("config");
    String type = source.path("sourceType").asText();
    if ("rest_polling".equals(type)) return collect(cfg);
    if ("websocket".equals(type)) return streams.read(tenant, project, source.path("id").asText(), cfg);
    long started = System.nanoTime();
    var payload = IndustrialClient.read(industrial.resolve(tenant, project, type, cfg));
    return sample(cfg, payload, payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length, started);
  }

  public ObjectNode collect(JsonNode cfg) {
    validate(cfg);
    int timeout = cfg.path("timeoutMs").asInt();
    long started = System.nanoTime();
    try {
      // Streaming subscriber aborts before allocating beyond 256 KiB; future timeout covers body
      // receipt too.
      var response =
          http.sendAsync(
                  HttpRequest.newBuilder(URI.create(cfg.path("url").asText()))
                      .timeout(Duration.ofMillis(timeout))
                      .header("Accept", "application/json")
                      .GET()
                      .build(),
                  info -> new LimitedBodySubscriber())
              .get(timeout, TimeUnit.MILLISECONDS);
      if (response.statusCode() != 200)
        throw new ApiException(
            502,
            "source_http_error",
            "Source returned HTTP " + response.statusCode() + "; redirects are not followed.");
      byte[] bytes = response.body();
      JsonNode payload = Json.M.readTree(bytes);
      Json.require(
          payload != null && (payload.isObject() || payload.isArray()),
          "Source payload must be a JSON object or array.");
      return sample(cfg, payload, bytes.length, started);
    } catch (ApiException e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ApiException(503, "collection_interrupted", "Source collection was interrupted.");
    } catch (Exception e) {
      throw new ApiException(
          502,
          "source_connection_failed",
          "Source collection failed: "
              + e.getClass().getSimpleName()
              + " "
              + Objects.toString(e.getMessage(), ""));
    }
  }

  static ObjectNode sample(JsonNode cfg, JsonNode payload, int bytes, long started) {
    String timestamp = cfg.hasNonNull("timestampPath")
        ? ApiMotionSources.parseTimestamp(value(payload, cfg.path("timestampPath").asText())).toString() : null;
    return Json.obj("quality", "good", "collectedAt", Instant.now().toString(),
        "sourceTimestamp", timestamp, "durationMs", (System.nanoTime() - started) / 1_000_000,
        "responseBytes", bytes, "payload", payload);
  }

  public ObjectNode probe(String tenant, String project, String id, JsonNode source) {
    ObjectNode sample = "websocket".equals(source.path("sourceType").asText())
        ? streams.read(tenant, project, id, source.path("config"))
        : collect(tenant, project, source);
    List<ObjectNode> fields = new ArrayList<>();
    flatten(sample.path("payload"), "$", fields, 0);
    return Json.obj(
        "dataSource",
        Json.obj("id", id, "name", source.path("name"), "sourceType", source.path("sourceType")),
        "collectedAt",
        sample.path("collectedAt"),
        "sourceTimestamp",
        sample.path("sourceTimestamp"),
        "sourceAgeSeconds",
        sample.path("sourceTimestamp").isNull()
            ? null
            : Duration.between(
                    Instant.parse(sample.path("sourceTimestamp").asText()), Instant.now())
                .toSeconds(),
        "durationMs",
        sample.path("durationMs"),
        "responseBytes",
        sample.path("responseBytes"),
        "fields",
        fields.stream().limit(100).toList(),
        "fieldsTruncated",
        fields.size() > 100);
  }

  void flatten(JsonNode n, String path, List<ObjectNode> fields, int depth) {
    if (fields.size() > 100 || depth > 12) return;
    if (n.isObject())
      n.fields()
          .forEachRemaining(
              e -> flatten(e.getValue(), path + "[\"" + e.getKey() + "\"]", fields, depth + 1));
    else if (n.isArray()) {
      for (int i = 0; i < n.size() && fields.size() <= 100; i++)
        flatten(n.get(i), path + "[" + i + "]", fields, depth + 1);
    } else
      fields.add(
          Json.obj(
              "path",
              path,
              "valueType",
              n.isNumber() ? "number" : n.isBoolean() ? "boolean" : n.isNull() ? "null" : "string",
              "sample",
              n));
  }

  static class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
    final CompletableFuture<byte[]> future = new CompletableFuture<>();
    final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    Flow.Subscription subscription;

    public CompletionStage<byte[]> getBody() {
      return future;
    }

    public void onSubscribe(Flow.Subscription subscription) {
      this.subscription = subscription;
      subscription.request(1);
    }

    public void onNext(List<java.nio.ByteBuffer> items) {
      for (var item : items) {
        if (bytes.size() + item.remaining() > 256 * 1024) {
          subscription.cancel();
          future.completeExceptionally(new IOException("Source response exceeds 256 KiB"));
          return;
        }
        byte[] chunk = new byte[item.remaining()];
        item.get(chunk);
        bytes.writeBytes(chunk);
      }
      subscription.request(1);
    }

    public void onError(Throwable error) {
      future.completeExceptionally(error);
    }

    public void onComplete() {
      future.complete(bytes.toByteArray());
    }
  }
}

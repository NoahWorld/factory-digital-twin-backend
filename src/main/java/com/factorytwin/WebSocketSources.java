package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Project WS feeds keep one latest frame, never a queue. Reads by the collector, probe and
 * versioned runtime reuse the socket within a process. An inactive preview does not keep it alive.
 */
final class WebSocketSources {
  static final int MAX_STREAMS = 64;
  static final int TIMEOUT_MS = 5000;
  static final long IDLE_MS = 15000;
  private final HttpClient http;
  private final Set<String> allowed;
  private final int port;
  private boolean stopped;

  // A publication may legitimately be reading a different version of the same source.
  private record Key(String tenant, String project, String id, JsonNode config) {}
  private final Map<Key, Feed> feeds = new HashMap<>();

  WebSocketSources(HttpClient http, Set<String> allowed, int port) {
    this.http = http;
    this.allowed = allowed;
    this.port = port;
  }

  static void validateSyntax(JsonNode cfg) {
    Json.fields(cfg, "url", "heartbeatSeconds", "reconnectMaxSeconds", "credentialRef", "timestampPath");
    String address = Json.text(cfg, "url", 1, 2048);
    Json.require(address.equals(cfg.path("url").asText()), "Source URL cannot contain surrounding whitespace.");
    ApiMotionSources.validateAddress("websocket", address);
    Json.integer(cfg, "heartbeatSeconds", 1, 3600);
    Json.integer(cfg, "reconnectMaxSeconds", 1, 3600);
    if (cfg.hasNonNull("credentialRef"))
      throw new ApiException(501, "credential_provider_not_configured", "WebSocket credentials are not configured.");
    if (cfg.hasNonNull("timestampPath")) SourceClient.pathSyntax(cfg.path("timestampPath").asText());
  }

  URI endpoint(JsonNode cfg) {
    validateSyntax(cfg);
    return ApiMotionSources.allowedEndpoint(cfg.path("url").asText(), port, allowed);
  }

  ObjectNode read(String tenant, String project, String id, JsonNode cfg) {
    URI target = endpoint(cfg);
    var key = new Key(tenant, project, id, cfg.deepCopy());
    Feed feed;
    synchronized (this) {
      if (stopped) throw new ApiException(503, "collection_interrupted", "Collector stopped.");
      feed = feeds.get(key);
      if (feed == null) {
        if (feeds.size() >= MAX_STREAMS)
          throw new ApiException(503, "source_busy", "WebSocket source capacity reached.");
        feed = new Feed(target, key.config());
        feeds.put(key, feed);
      }
      feed.lastRead = System.currentTimeMillis();
    }
    return feed.read();
  }

  synchronized void maintain() {
    long now = System.currentTimeMillis();
    feeds.values().removeIf(feed -> {
      if (now - feed.lastRead < IDLE_MS) {
        feed.heartbeat(now);
        return false;
      }
      feed.close();
      return true;
    });
  }

  synchronized void close() {
    stopped = true;
    feeds.values().forEach(Feed::close);
    feeds.clear();
  }

  private final class Feed {
    final URI target;
    final JsonNode config;
    final long heartbeatMs, maxRetryMs;
    long lastRead, lastPing, lastPong, nextAttempt, retryMs = 1000;
    ApiException failure;
    boolean closed;
    WebSocket socket;
    CompletableFuture<WebSocket> pending;
    CompletableFuture<ObjectNode> attempt;
    ObjectNode latest;

    Feed(URI target, JsonNode config) {
      this.target = target;
      this.config = config;
      heartbeatMs = config.path("heartbeatSeconds").asLong() * 1000;
      maxRetryMs = config.path("reconnectMaxSeconds").asLong() * 1000;
    }

    ObjectNode read() {
      CompletableFuture<ObjectNode> first;
      synchronized (this) {
        if (closed) throw new ApiException(503, "collection_interrupted", "Source closed.");
        if (latest != null) return latest;
        if (attempt == null) {
          if (failure != null && System.currentTimeMillis() < nextAttempt) throw failure;
          connect();
        }
        if (attempt == null) throw failure;
        first = attempt;
      }
      try {
        return first.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new ApiException(503, "collection_interrupted", "Source collection was interrupted.");
      } catch (TimeoutException e) {
        synchronized (this) {
          if (first == attempt && latest == null) fail(first, e);
        }
        throw ApiMotionSources.sourceException(e);
      } catch (ExecutionException e) {
        throw ApiMotionSources.sourceException(e);
      }
    }

    private void connect() {
      var first = new CompletableFuture<ObjectNode>();
      attempt = first;
      long started = System.nanoTime();
      var listener = new ApiMotionSources.UpstreamListener(config,
          (payload, bytes) -> received(first, payload, bytes, started), cause -> fail(first, cause)) {
        @Override public CompletionStage<?> onPong(WebSocket ws, ByteBuffer data) {
          synchronized (Feed.this) {
            if (attempt == first) lastPong = System.currentTimeMillis();
          }
          return super.onPong(ws, data);
        }
      };
      try {
        pending = ApiMotionSources.socketBuilder(http, config, port, TIMEOUT_MS)
            .buildAsync(target, listener);
        pending.whenComplete((ws, error) -> {
          synchronized (this) {
            if (error != null) fail(first, error);
            else if (first != attempt) ws.abort();
            else {
              socket = ws;
              lastPing = lastPong = System.currentTimeMillis();
            }
          }
        });
      } catch (RuntimeException error) {
        fail(first, error);
      }
    }

    private synchronized void received(CompletableFuture<ObjectNode> first, ObjectNode payload, int bytes, long started) {
      if (attempt != first) return;
      long since = latest == null ? started : System.nanoTime();
      latest = SourceClient.sample(config, payload, bytes, since);
      retryMs = 1000;
      failure = null;
      first.complete(latest);
    }

    synchronized void heartbeat(long now) {
      if (socket == null || now - lastPing < heartbeatMs) return;
      var first = attempt;
      if (now - lastPong > 2 * heartbeatMs + 1000) {
        fail(first, new TimeoutException());
        return;
      }
      lastPing = now;
      try {
        socket.sendPing(ByteBuffer.allocate(0)).whenComplete((ws, error) -> {
          if (error != null) fail(first, error);
        });
      } catch (RuntimeException error) {
        fail(first, error);
      }
    }

    // A late error, close, timeout or frame from an old socket cannot replace a new sample.
    private synchronized void fail(CompletableFuture<ObjectNode> first, Throwable cause) {
      if (attempt != first) return;
      failure = ApiMotionSources.sourceException(cause);
      nextAttempt = System.currentTimeMillis() + retryMs;
      retryMs = Math.min(maxRetryMs, retryMs * 2);
      attempt = null;
      latest = null;
      first.completeExceptionally(failure);
      if (pending != null) pending.cancel(true);
      pending = null;
      if (socket != null) {
        if (closed) {
          var retiring = socket;
          try {
            retiring.sendClose(WebSocket.NORMAL_CLOSURE, "idle");
            CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS).execute(() -> {
              if (!retiring.isInputClosed()) retiring.abort();
            });
          } catch (RuntimeException error) {
            retiring.abort();
          }
        } else socket.abort();
      }
      socket = null;
    }

    synchronized void close() {
      closed = true;
      if (attempt != null)
        fail(attempt, new ApiException(503, "collection_interrupted", "Source closed."));
    }
  }
}

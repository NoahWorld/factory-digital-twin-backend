package com.factorytwin;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.Properties;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.LoggerFactory;

/** Back-end only. Targets are resolved from the server allowlist, never from browser URLs. */
final class IndustrialClient {
  private static final Pattern VIEW = Pattern.compile("[A-Za-z_][A-Za-z_0-9]{0,62}\\.[A-Za-z_][A-Za-z_0-9]{0,62}");

  static String validateResource(boolean mqtt, String resource) {
    Json.require(resource != null && !resource.isBlank(), "An industrial resource is required.");
    if (mqtt) {
      Json.require(resource.length() <= 200 && !resource.startsWith("$share/")
          && resource.chars().noneMatch(c -> c == '#' || c == '+' || Character.isISOControl(c)),
          "Expected one exact MQTT topic without wildcards.");
    } else {
      Json.require(VIEW.matcher(resource).matches(), "Expected a qualified PostgreSQL view name.");
    }
    return resource;
  }

  record Target(String url, String resource, String username, String password, int timeoutMs) {
    Target {
      boolean mqtt = url.startsWith("mqtt://") || url.startsWith("mqtts://");
      Json.require(mqtt || url.startsWith("jdbc:postgresql://"), "Expected an industrial source URL.");
      Json.require((mqtt && password == null) || (username != null && !username.isBlank()), "Expected an industrial source username.");
      validateResource(mqtt, resource);
    }
    long deadline() {
      TwinTransport.requireSecureSource(url,TwinTransport.STRICT);
      Json.require(timeoutMs > 0 && timeoutMs <= 30000, "Invalid industrial source timeout.");
      return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    }
    int seconds() { return Math.ceilDiv(timeoutMs, 1000); }
    @Override public String toString() { return "IndustrialClient.Target[redacted]"; }
  }

  interface Subscription extends AutoCloseable { @Override void close(); }

  static ObjectNode read(Target target) {
    long deadline = target.deadline();
    if (target.url.startsWith("jdbc:postgresql://")) {
      var query = new FutureTask<>(() -> readView(target));
      Thread.startVirtualThread(query);
      try { return await(query, deadline); }
      finally { query.cancel(true); }
    }
    var first = new CompletableFuture<ObjectNode>();
    try (var ignored = subscribe(target, first::complete, first::completeExceptionally, deadline)) {
      return await(first, deadline);
    }
  }

  private static long remaining(long deadline) {
    long nanos = deadline - System.nanoTime();
    if (nanos <= 0) throw timeout();
    return Math.ceilDiv(nanos, 1_000_000L);
  }

  private static ObjectNode await(Future<ObjectNode> result, long deadline) {
    try { return result.get(remaining(deadline), TimeUnit.MILLISECONDS); }
    catch (TimeoutException e) { throw timeout(); }
    catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ApiException(503, "source_test_interrupted", "Industrial source read was interrupted.");
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException failure) throw failure;
      if (e.getCause() instanceof Error failure) throw failure;
      throw new IllegalStateException("Unexpected industrial source failure.", e.getCause());
    }
  }

  private static ApiException timeout() {
    return new ApiException(504, "source_timeout", "Industrial source did not respond before the configured timeout.");
  }

  private static ObjectNode readView(Target target) {
    var props = new Properties();
    props.setProperty("user", target.username);
    if(TwinTransport.STRICT) props.setProperty("sslmode","verify-full");
    if (target.password != null) props.setProperty("password", target.password);
    for (String key : new String[]{"loginTimeout", "connectTimeout", "socketTimeout"})
      props.setProperty(key, Integer.toString(target.seconds()));
    props.setProperty("options", "-c default_transaction_read_only=on -c timezone=UTC -c search_path=pg_catalog -c statement_timeout=" + target.timeoutMs);
    try (var db = DriverManager.getConnection(target.url, props)) {
      db.setReadOnly(true);
      db.setAutoCommit(false);
      String[] name = target.resource.split("\\.");
      try (var check = db.prepareStatement("""
          SELECT 1 FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN ('v','m')
          """)) {
        check.setString(1, name[0]);
        check.setString(2, name[1]);
        try (var found = check.executeQuery()) {
          if (!found.next()) throw new ApiException(502, "source_view_required", "PostgreSQL resource must be a view or materialized view.");
        }
      }
      // PostgreSQL emits ISO-8601 timestamptz. Bound both row count and JSON bytes before transfer.
      String sql = """
          SELECT CASE WHEN octet_length(body) <= ? THEN body END
          FROM (SELECT row_to_json(v)::text AS body FROM "%s"."%s" v LIMIT 2) sample
          """.formatted(name[0], name[1]);
      try (var query = db.prepareStatement(sql)) {
        query.setInt(1, ApiMotionSources.BODY_LIMIT);
        try (var rows = query.executeQuery()) { return singleRow(rows); }
      }
    } catch (SQLException e) {
      String state = e.getSQLState();
      if ("57014".equals(state) || e.getCause() instanceof java.net.SocketTimeoutException) throw timeout();
      if (state != null && state.startsWith("28")) throw authFailed();
      if (state != null && state.startsWith("08")) throw new ApiException(502, "source_connection_failed", "Could not connect to PostgreSQL.");
      throw new ApiException(502, "source_query_failed", "PostgreSQL view query failed. Check view columns and read permissions.");
    }
  }

  static ObjectNode singleRow(ResultSet rows) throws SQLException {
    if (!rows.next()) throw rowCount();
    String body = rows.getString(1);
    if (rows.next()) throw rowCount();
    if (body == null) throw new ApiException(502, "source_payload_too_large", "PostgreSQL row exceeds 256 KiB.");
    var sample = ApiMotionSources.payload(body.getBytes(StandardCharsets.UTF_8));
    for (var value : sample) if (!value.isValueNode())
      throw new ApiException(502, "invalid_source_payload", "PostgreSQL view columns must contain JSON scalars.");
    return sample;
  }

  private static ApiException rowCount() {
    return new ApiException(502, "source_view_row_count", "PostgreSQL view must return exactly one row.");
  }

  private static ApiException authFailed() {
    return new ApiException(502, "source_auth_failed", "Industrial source authentication failed.");
  }

  static Subscription subscribe(Target target, Consumer<ObjectNode> samples, Consumer<Throwable> errors) {
    return subscribe(target, samples, errors, target.deadline());
  }

  private static Subscription subscribe(Target target, Consumer<ObjectNode> samples, Consumer<Throwable> errors, long deadline) {
    Json.require(target.url.startsWith("mqtt"), "Only MQTT endpoints support subscriptions.");
    TwinTransport.requireSecureSource(target.url,TwinTransport.STRICT);
    var options = new MqttConnectOptions();
    options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
    options.setConnectionTimeout(target.seconds());
    options.setHttpsHostnameVerificationEnabled(true);
    options.setKeepAliveInterval(10);
    options.setAutomaticReconnect(false);
    options.setCleanSession(true);
    if (target.username != null) options.setUserName(target.username);
    if (target.password != null) options.setPassword(target.password.toCharArray());
    String endpoint = target.url.replaceFirst("^mqtts:", "ssl:").replaceFirst("^mqtt:", "tcp:");
    try {
      var client = new MqttAsyncClient(endpoint, MqttAsyncClient.generateClientId(), new MemoryPersistence());
      var session = new Session(client, target.resource, samples, errors);
      boolean ready = false;
      try {
        client.setCallback(session);
        client.connect(options).waitForCompletion(remaining(deadline));
        var ack = client.subscribe(target.resource, 0);
        ack.waitForCompletion(remaining(deadline));
        if (ack.getGrantedQos().length != 1 || ack.getGrantedQos()[0] != 0) throw denied();
        ready = true;
        return session;
      } finally {
        if (!ready) session.close();
      }
    } catch (MqttException e) {
      throw switch (e.getReasonCode()) {
        case MqttException.REASON_CODE_CLIENT_TIMEOUT, MqttException.REASON_CODE_WRITE_TIMEOUT -> timeout();
        case MqttException.REASON_CODE_FAILED_AUTHENTICATION, MqttException.REASON_CODE_NOT_AUTHORIZED -> authFailed();
        case MqttException.REASON_CODE_SUBSCRIBE_FAILED -> denied();
        default -> new ApiException(502, "source_connection_failed", "MQTT connection or subscription failed (code " + e.getReasonCode() + ").");
      };
    }
  }

  private static ApiException denied() {
    return new ApiException(502, "source_subscription_denied", "MQTT broker denied the requested topic.");
  }

  private static final class Session implements Subscription, MqttCallback {
    private final MqttAsyncClient client;
    private final String topic;
    private final Consumer<ObjectNode> samples;
    private final Consumer<Throwable> errors;
    private final AtomicBoolean closed = new AtomicBoolean();

    Session(MqttAsyncClient client, String topic, Consumer<ObjectNode> samples, Consumer<Throwable> errors) {
      this.client = client;
      this.topic = topic;
      this.samples = samples;
      this.errors = errors;
    }

    @Override public void messageArrived(String received, MqttMessage message) {
      if (closed.get()) return;
      if (!topic.equals(received)) {
        fail(new ApiException(502, "invalid_source_payload", "Unexpected MQTT topic."));
        return;
      }
      try { samples.accept(ApiMotionSources.payload(message.getPayload())); }
      catch (ApiException e) { fail(e); }
    }
    @Override public void connectionLost(Throwable cause) {
      fail(new ApiException(502, "source_socket_closed", "MQTT broker connection was lost."));
    }
    @Override public void deliveryComplete(IMqttDeliveryToken token) { /* read only */ }

    private void fail(ApiException e) {
      if (closed.compareAndSet(false, true)) {
        shutdown();
        errors.accept(e);
      }
    }

    @Override public void close() {
      if (closed.compareAndSet(false, true)) shutdown();
    }

    // Paho shuts down the callback thread during disconnect. Never join it from a callback or a collector lock.
    private void shutdown() {
      Thread.startVirtualThread(() -> {
        try {
          try { client.disconnectForcibly(0, 100, false); }
          finally { client.close(true); }
        } catch (MqttException e) {
          LoggerFactory.getLogger(IndustrialClient.class).warn("MQTT cleanup failed (code {})", e.getReasonCode());
        }
      });
    }
  }
}

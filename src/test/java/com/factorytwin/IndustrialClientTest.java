package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class IndustrialClientTest {
  @Test void startupProfilesCannotInitiateUnboundedNetworkOperations() {
    var mqtt = new IndustrialClient.Target("mqtt://localhost:1883", "line", null, null, 0);
    var jdbc = new IndustrialClient.Target("jdbc:postgresql://localhost:5432/db", "line.state", "user", "secret", 0);
    assertEquals("invalid_input", assertThrows(ApiException.class, () -> IndustrialClient.read(jdbc)).code);
    assertEquals("invalid_input", assertThrows(ApiException.class, () -> IndustrialClient.read(mqtt)).code);
    assertEquals("invalid_input", assertThrows(ApiException.class, () ->
        IndustrialClient.subscribe(mqtt, value -> fail(), error -> fail())).code);
  }

  @Test void rejectWildcardsAndUnsafeIdentifiersBeforeOpeningConnections() {
    for (String topic : List.of("line/#", "line/+", "line/\0state", "")) {
      assertEquals("invalid_input", assertThrows(ApiException.class, () ->
          IndustrialClient.read(new IndustrialClient.Target("mqtt://127.0.0.1:1", topic, null, null, 500))).code);
    }
    for (String view : List.of("line", "a.b.c", "a.b; select 1", "a.\"b\"", "schema." + "a".repeat(64))) {
      assertEquals("invalid_input", assertThrows(ApiException.class, () ->
          IndustrialClient.read(new IndustrialClient.Target("jdbc:postgresql://127.0.0.1:1/db", view, "user", "secret", 500))).code);
    }
    assertFalse(new IndustrialClient.Target("mqtts://localhost:8883", "line", "user", "secret", 500).toString().contains("secret"));
  }

  @Test void viewRequiresOneBoundedFlatRowWithTypedFields() throws Exception {
    var rows = mock(ResultSet.class);
    when(rows.next()).thenReturn(true, false);
    when(rows.getString(1)).thenReturn("{\"timestamp\":\"2026-12-26T00:00:01+00:00\",\"count\":12,\"ok\":true,\"empty\":null}");
    var result = IndustrialClient.singleRow(rows);
    assertEquals(Instant.parse("2026-12-26T00:00:01Z"), Instant.parse(result.path("timestamp").asText()));
    assertTrue(result.path("count").isInt());
    assertTrue(result.path("ok").isBoolean());
    assertTrue(result.path("empty").isNull());
    when(rows.next()).thenReturn(false);
    assertEquals("source_view_row_count", assertThrows(ApiException.class, () -> IndustrialClient.singleRow(rows)).code);
    when(rows.next()).thenReturn(true, true);
    assertEquals("source_view_row_count", assertThrows(ApiException.class, () -> IndustrialClient.singleRow(rows)).code);
    when(rows.next()).thenReturn(true, false);
    when(rows.getString(1)).thenReturn("{\"values\":[3]}");
    assertEquals("invalid_source_payload", assertThrows(ApiException.class, () -> IndustrialClient.singleRow(rows)).code);
    when(rows.next()).thenReturn(true, false);
    when(rows.getString(1)).thenReturn((String) null);
    assertEquals("source_payload_too_large", assertThrows(ApiException.class, () -> IndustrialClient.singleRow(rows)).code);
  }

  @Test void mqttProbeReadsFirstJsonAndDisconnects() throws Exception {
    try (var broker = new Broker(0, "{\"speed\":3}")) {
      assertEquals(3, IndustrialClient.read(broker.target(3000)).path("speed").asInt());
      broker.awaitDisconnect();
    }
  }

  @Test void mqttSubscriptionDeliversConsecutiveSamplesAndClosesIdempotently() throws Exception {
    try (var broker = new Broker(0, "{\"speed\":3}", "{\"speed\":4}")) {
      var samples = new LinkedBlockingQueue<ObjectNode>();
      var errors = new LinkedBlockingQueue<Throwable>();
      var subscription = IndustrialClient.subscribe(broker.target(3000), samples::add, errors::add);
      try {
        assertEquals(3, samples.poll(3, TimeUnit.SECONDS).path("speed").asInt());
        assertEquals(4, samples.poll(3, TimeUnit.SECONDS).path("speed").asInt());
      } finally {
        subscription.close();
        subscription.close();
      }
      broker.awaitDisconnect();
      assertTrue(errors.isEmpty());
    }
  }

  @Test void mqttUpstreamClosureReachesSubscriberAsAnError() throws Exception {
    var received = new CompletableFuture<ObjectNode>();
    var errors = new LinkedBlockingQueue<Throwable>();
    try (var broker = new Broker(0, "{\"value\":1}");
         var subscription = IndustrialClient.subscribe(broker.target(3000), received::complete, errors::add)) {
      assertEquals(1, received.get(3, TimeUnit.SECONDS).path("value").asInt());
      broker.close();
      var failure = assertInstanceOf(ApiException.class, errors.poll(3, TimeUnit.SECONDS));
      assertEquals("source_socket_closed", failure.code);
    }
    assertTrue(errors.isEmpty());
  }

  @Test void mqttRejectsBadPayloadAndDeniedSubscriptionAndTimesOutOnSilentBroker() throws Exception {
    assertFailure("invalid_source_json", new Broker(0, "{} {}"));
    assertFailure("invalid_source_payload", new Broker(0, "[1]"));
    assertFailure("source_payload_too_large", new Broker(0, "{\"x\":\"" + "测".repeat(90000) + "\"}"));
    assertFailure("source_subscription_denied", new Broker(128));
    assertFailure("source_timeout", new Broker(0));
  }

  @Test void mqttCredentialsAreSentOnlyToBrokerAndAStalledHandshakeIsClosed() throws Exception {
    for (boolean deny : List.of(true, false)) {
      try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
        server.setSoTimeout(4000);
        var session = new FutureTask<>(() -> {
          try (var socket = server.accept()) {
            socket.setSoTimeout(4000);
            var in = new DataInputStream(socket.getInputStream());
            var connect = Broker.packet(in, 0x10);
            assertEquals("MQTT", connect.readUTF());
            assertEquals(4, connect.readUnsignedByte());
            assertEquals(0xc2, connect.readUnsignedByte());
            connect.readUnsignedShort();
            connect.readUTF();
            assertEquals("reader", connect.readUTF());
            assertEquals("mock-secret", connect.readUTF());
            if (deny) socket.getOutputStream().write(new byte[]{0x20, 2, 0, 5});
            assertEquals(-1, in.read());
          }
          return true;
        });
        Thread.startVirtualThread(session);
        var target = new IndustrialClient.Target("mqtt://127.0.0.1:" + server.getLocalPort(), "line", "reader", "mock-secret", 1200);
        var error = assertThrows(ApiException.class, () -> IndustrialClient.read(target));
        assertEquals(deny ? "source_auth_failed" : "source_timeout", error.code);
        assertFalse(error.getMessage().contains("mock-secret"));
        assertNull(error.getCause());
        assertTrue(session.get(3, TimeUnit.SECONDS));
      }
    }
  }

  private static void assertFailure(String code, Broker broker) throws Exception {
    try (broker) {
      var error = assertThrows(ApiException.class, () -> IndustrialClient.read(broker.target(1500)));
      assertEquals(code, error.code);
      broker.awaitDisconnect();
    }
  }

  /** Minimal MQTT 3.1.1 peer. Exercise real connect, subscribe, publish and disconnect on loopback. */
  static final class Broker implements AutoCloseable {
    private final ServerSocket server;
    private final FutureTask<Void> session;

    Broker(int grantedQos, String... samples) throws IOException {
      this(grantedQos, samples.length, i -> samples[i]);
    }

    Broker(int grantedQos, int count, java.util.function.IntFunction<String> sample) throws IOException {
      server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
      server.setSoTimeout(30000);
      session = new FutureTask<>(() -> {
        try (var socket = server.accept()) {
          socket.setSoTimeout(5000);
          var in = new DataInputStream(socket.getInputStream());
          var out = new DataOutputStream(socket.getOutputStream());
          packet(in, 0x10);
          out.write(new byte[]{0x20, 2, 0, 0});
          var sub = packet(in, 0x82);
          int id = sub.readUnsignedShort();
          String topic = sub.readUTF();
          assertEquals("line/state", topic);
          out.write(new byte[]{(byte) 0x90, 3, (byte) (id >> 8), (byte) id, (byte) grantedQos});
          for (int i = 0; i < count; i++) {
            var body = sample.apply(i).getBytes(UTF_8);
            // A paced run can exceed the client's keepalive interval.
            while (in.available() > 0) {
              packet(in, 0xc0); // PINGREQ
              out.write(new byte[]{(byte) 0xd0, 0});
            }
            out.writeByte(0x30);
            int length = body.length + 2 + topic.length();
            do {
              int digit = length % 128;
              length /= 128;
              out.writeByte(length > 0 ? 128 + digit : digit);
            } while (length > 0);
            out.writeUTF(topic);
            out.write(body);
          }
          while (in.read() != -1) { /* drain DISCONNECT */ }
        }
        return null;
      });
      Thread.startVirtualThread(session);
    }
    IndustrialClient.Target target(int timeout) {
      return new IndustrialClient.Target("mqtt://127.0.0.1:" + server.getLocalPort(), "line/state", null, null, timeout);
    }
    private static DataInputStream packet(DataInputStream in, int header) throws IOException {
      assertEquals(header, in.readUnsignedByte());
      int size = in.readUnsignedByte();
      assertTrue(size < 128);
      return new DataInputStream(new ByteArrayInputStream(in.readNBytes(size)));
    }
    void awaitDisconnect() throws Exception { session.get(3, TimeUnit.SECONDS); }
    @Override public void close() throws IOException { server.close(); session.cancel(true); }
  }
}

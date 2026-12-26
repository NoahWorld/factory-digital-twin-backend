package com.factorytwin;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class CollectorTest {
  final JdbcTemplate db = mock(JdbcTemplate.class);
  final SourceClient client = mock(SourceClient.class);
  final RuntimeState runtime = mock(RuntimeState.class);
  final Projects projects = new Projects(db, null,
      new TransactionTemplate(mock(PlatformTransactionManager.class)), null, null);
  final Collector collector = new Collector(projects, client, runtime);
  final List<Map<String, Object>> due = new ArrayList<>();

  CollectorTest() {
    when(db.queryForList(contains("body->>'sourceType' IN"), any(Object[].class))).thenAnswer(call -> {
      var eligible = Arrays.asList((Object[]) call.getRawArguments()[1]);
      for (var it = due.iterator(); it.hasNext(); ) {
        var source = it.next();
        if (eligible.contains(Json.parse(source.get("body").toString()).path("sourceType").asText())) {
          it.remove();
          return List.of(source);
        }
      }
      return List.of();
    });
  }

  @AfterEach void stop() { collector.stop(); }

  static Map<String, Object> row(String id, String type) {
    var source = Json.obj("sourceType", type, "config", Json.obj("intervalSeconds", 7));
    return new HashMap<>(Map.of("id", id, "tenant_id", "tenant", "project_id", "project",
        "generation", 4L, "body", source.toString()));
  }

  @Test void busyMqttSlotsLeaveOtherSourcesRunningAndExcessRowsUnleased() throws InterruptedException {
    var started = new CountDownLatch(4);
    var release = new CountDownLatch(1);
    for (int i = 1; i <= 5; i++) due.add(row("machine-" + i, "mqtt"));
    due.add(row("status", "rest_polling"));
    due.add(row("db", "jdbc"));
    when(db.queryForList(contains("lease_until>now()"), anyString(), eq("tenant"), eq(collector.owner), eq(5L)))
        .thenReturn(List.of(Map.of("id", "valid")));
    when(client.collect(eq("tenant"), eq("project"), any())).thenAnswer(call -> {
      if ("mqtt".equals(call.<JsonNode>getArgument(2).path("sourceType").asText())) {
        started.countDown();
        if (!release.await(8, SECONDS)) throw new ApiException(504, "source_timeout", "Timed out");
      }
      return Json.obj("quality", "good");
    });
    try {
      for (int tick = 0; tick < 7; tick++) collector.collect();
      assertTrue(started.await(2, SECONDS));
      for (String source : List.of("status", "db"))
        verify(runtime, timeout(2000)).publish("tenant", "project", source, Json.obj("quality", "good"));
      assertEquals(List.of(row("machine-5", "mqtt")), due);
      verify(db, times(6)).update(contains("SET lease_owner=?"), eq(collector.owner), eq(5L), anyString());
    } finally {
      release.countDown();
    }
    verify(db, timeout(2000).times(6)).update(contains("next_poll_at=now()"), eq(7), anyString(), eq(5L));
  }

  @Test void changedGenerationDiscardsAnInflightSample() {
    due.add(row("replaced", "jdbc"));
    when(client.collect(eq("tenant"), eq("project"), any())).thenReturn(Json.obj("quality", "good"));
    collector.collect();
    collector.stop();
    verify(db).queryForList(contains("generation=? AND lease_until>now() FOR UPDATE"),
        eq("replaced"), eq("tenant"), eq(collector.owner), eq(5L));
    verifyNoInteractions(runtime);
    verify(db, never()).update(contains("next_poll_at=now()"), anyInt(), anyString(), anyLong());
  }

  @Test void timeoutPublishesOfflineAndSchedulesTheNextPoll() {
    due.add(row("quiet", "mqtt"));
    when(client.collect(eq("tenant"), eq("project"), any()))
        .thenThrow(new ApiException(504, "source_timeout", "Timed out"));
    when(db.queryForList(contains("lease_until>now()"), eq("quiet"), eq("tenant"), eq(collector.owner), eq(5L)))
        .thenReturn(List.of(Map.of("id", "quiet")));
    collector.collect();
    collector.stop();
    verify(runtime).publish(eq("tenant"), eq("project"), eq("quiet"),
        argThat(state -> state.path("quality").asText().equals("offline")
            && state.path("errorCode").asText().equals("source_timeout")));
    verify(db).update(contains("next_poll_at=now()"), eq(7), eq("quiet"), eq(5L));
  }
}

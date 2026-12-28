package com.factorytwin;

import com.fasterxml.jackson.databind.*;
import jakarta.annotation.PreDestroy;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "twin.mode", havingValue = "collector")
public class Collector {
  final Projects p;
  final SourceClient client;
  final RuntimeState runtime;
  final String owner = Json.id();
  final Logger log = LoggerFactory.getLogger(Collector.class);
  private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
  private final Map<String, Semaphore> slots = Map.of(
      "mqtt", new Semaphore(4), "jdbc", new Semaphore(2), "rest_polling", new Semaphore(2),
      "websocket", new Semaphore(4));

  public Collector(Projects p, SourceClient client, RuntimeState runtime) {
    this.p = p;
    this.client = client;
    this.runtime = runtime;
  }

  @Scheduled(fixedDelay = 100)
  public synchronized void collect() {
    if (workers.isShutdown()) return;
    // Only this scheduler reserves slots. Workers return them after publishing, never before.
    var ready = slots.entrySet().stream().filter(e -> e.getValue().availablePermits() > 0)
        .map(Map.Entry::getKey).toList();
    if (ready.isEmpty()) return;
    String parameters = String.join(",", Collections.nCopies(ready.size(), "?"));
    var claim =
        p.tx.execute(
            st -> {
              var rows =
                  p.db.queryForList(
                      "SELECT * FROM data_sources WHERE NOT needs_review AND next_poll_at<=now() AND (lease_until IS"
                          + " NULL OR lease_until<now()) AND body->>'sourceType' IN (" + parameters
                          + ") ORDER BY next_poll_at FOR UPDATE SKIP LOCKED LIMIT 1", ready.toArray());
              if (rows.isEmpty()) return null;
              var row = rows.getFirst();
              long generation = ((Number) row.get("generation")).longValue() + 1;
              p.db.update(
                  "UPDATE data_sources SET lease_owner=?,lease_until=now()+interval '30"
                      + " seconds',generation=? WHERE id=?",
                  owner,
                  generation,
                  row.get("id"));
              row.put("generation", generation);
              return row;
            });
    if (claim == null) return;
    var source = (com.fasterxml.jackson.databind.node.ObjectNode) Json.parse(claim.get("body").toString());
    if ("websocket".equals(source.path("sourceType").asText())) source.put("id", claim.get("id").toString());
    var slot = slots.get(source.path("sourceType").asText());
    slot.acquireUninterruptibly();
    workers.execute(() -> {
      try {
        sample(claim, source);
      } catch (RuntimeException error) {
        log.error("collection_worker_failed tenant={} project={} source={} generation={}",
            claim.get("tenant_id"), claim.get("project_id"), claim.get("id"), claim.get("generation"), error);
      } finally {
        slot.release();
      }
    });
  }

  @PreDestroy
  public synchronized void stop() {
    workers.close();
  }

  private void sample(Map<String, Object> claim, JsonNode source) {
    String id = (String) claim.get("id"),
        tenant = (String) claim.get("tenant_id"),
        project = (String) claim.get("project_id");
    long generation = ((Number) claim.get("generation")).longValue();
    JsonNode result;
    try {
      result = client.collect(tenant, project, source);
    } catch (ApiException e) {
      log.warn(
          "collection_failed tenant={} project={} source={} generation={} code={} message={}",
          tenant,
          project,
          id,
          generation,
          e.code,
          e.getMessage());
      result =
          Json.obj(
              "quality",
              "offline",
              "collectedAt",
              java.time.Instant.now().toString(),
              "error",
              e.getMessage(),
              "errorCode",
              e.code);
    }
    JsonNode snapshot = result;
    p.tx.executeWithoutResult(
        st -> {
          var current =
              p.db.queryForList(
                  "SELECT id FROM data_sources WHERE id=? AND tenant_id=? AND lease_owner=? AND"
                      + " generation=? AND lease_until>now() FOR UPDATE",
                  id,
                  tenant,
                  owner,
                  generation);
          if (current.isEmpty()) {
            log.warn("Discarding stale collector result source={} generation={}", id, generation);
            return;
          }
          runtime.publish(tenant, project, id, snapshot);
          p.db.update(
              "UPDATE data_sources SET lease_until=NULL,lease_owner=NULL,next_poll_at=now()+(? *"
                  + " interval '1 second') WHERE id=? AND generation=?",
              SourceClient.intervalSeconds(source),
              id,
              generation);
        });
  }
}

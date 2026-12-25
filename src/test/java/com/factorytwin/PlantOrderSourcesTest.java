package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class PlantOrderSourcesTest {
  private final ArrayNode frames = Json.M.createArrayNode().add(Json.obj("id", "f1", "name", "Line",
      "path", ".Line", "hasModel", false, "objects", List.of()));

  private static ObjectNode table(String kind, int count) {
    var table = Json.obj("kind", kind, "path", ".Folder.Table", "totalRows", 1, "truncated", false);
    var rows = table.putArray("rows");
    for (int i = 0; i < count; i++)
      rows.add(Json.obj("reference", "A", "line", "line" + i, "quantity", i + 1));
    return table;
  }

  private void reject(JsonNode source) {
    var sources = Json.M.createArrayNode().add(source);
    assertThrows(ApiException.class, () -> PlantWorker.checkOrderSources(sources, frames));
  }

  @Test void scheduleMatrixMayYieldSeveralLinesAndDispatchMayBeOutsideAnyFrame() {
    var schedule = table("schedule", 2).put("frameId", "f1");
    var dispatch = table("dispatch", 1).put("totalRows", 3000).put("truncated", true);
    ((ObjectNode) dispatch.at("/rows/0")).remove("line");
    var sources = Json.M.createArrayNode().add(schedule).add(dispatch).add(table("feed", 1));
    PlantWorker.checkOrderSources(sources, frames);
    reject(schedule.put("frameId", "f2"));
    reject(dispatch.put("script", "run"));
    reject(table("other", 1));
    reject(table("feed", 1).put("truncated", "false"));
    reject(table("feed", 1).put("totalRows", -1));
    reject(table("feed", 1).put("path", "x".repeat(257)));
    reject(table("feed", 1).putNull("rows"));
    assertThrows(ApiException.class, () -> PlantWorker.checkOrderSources(NullNode.instance, frames));
  }

  @Test void sampleRowsAllowOnlyBoundedPlainTextAndPositiveWholeQuantities() {
    for (var bad : List.of(Json.obj("quantity", 0), Json.obj("quantity", 1.5), Json.obj("quantity", "1"),
        Json.obj("quantity", 1_000_000_001), Json.obj("reference", " "), Json.obj("reference", "x".repeat(65)),
        Json.obj("reference", "a\nb"), Json.obj("line", "a\u007fb"), Json.obj("line", ""),
        Json.obj("line", "x".repeat(65)), Json.obj("callback", "anything"))) {
      var source = table("feed", 1);
      ((ObjectNode) source.at("/rows/0")).setAll(bad);
      reject(source);
    }
  }

  @Test void enforceBudgetAcrossAllTables() {
    reject(table("schedule", 101));
    var sources = Json.M.createArrayNode().add(table("schedule", 100)).add(table("dispatch", 100));
    PlantWorker.checkOrderSources(sources, frames);
    sources.add(table("feed", 1));
    assertThrows(ApiException.class, () -> PlantWorker.checkOrderSources(sources, frames));
    sources.removeAll();
    for (int i = 0; i < 17; i++) sources.add(table("feed", 1));
    assertThrows(ApiException.class, () -> PlantWorker.checkOrderSources(sources, frames));
  }

  @Test void distinguishLegacyWorkerFromScannedEmptyAndPersistWithFrames() {
    var db = mock(JdbcTemplate.class);
    var tx = mock(TransactionTemplate.class);
    var worker = new PlantWorker(db, tx, mock(PlantFiles.class), mock(PlantLive.class), Json.id(), "api");
    var request = new MockHttpServletRequest();
    request.addHeader("X-Plant-Lease", "lease");
    when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    when(db.queryForList(startsWith("SELECT object_key"), eq("job"), eq("lease")))
        .thenReturn(List.of(Map.of()));
    var body = Json.obj("frames", frames);
    worker.complete("job", body, request);
    var sources = body.putArray("orderSources");
    worker.complete("job", body, request);
    sources.add(table("feed", 1));
    worker.complete("job", body, request);
    verify(db).update(contains("order_sources_scanned=?"), anyString(), eq(frames.toString()), eq("[]"),
        eq(false), eq("job"));
    verify(db).update(contains("order_sources_scanned=?"), anyString(), eq(frames.toString()), eq("[]"),
        eq(true), eq("job"));
    verify(db).update(contains("order_sources_scanned=?"), anyString(), eq(frames.toString()), eq(sources.toString()),
        eq(true), eq("job"));
    assertThrows(ApiException.class, () -> worker.complete("run-test", body, request));
  }
}

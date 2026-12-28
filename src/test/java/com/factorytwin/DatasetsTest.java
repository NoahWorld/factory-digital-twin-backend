package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

class DatasetsTest {
  private static ObjectNode field(String key, String type, String path) {
    return Json.obj("key", key, "label", key, "type", type, "path", path);
  }

  private static ObjectNode config() {
    return Json.obj("name", "产线统计", "arrayPath", "$.data", "dataSourceId", "s",
        "fields", List.of(field("line", "string", "$['产线']"),
            field("count", "number", "$.stats[0]"), field("ready", "boolean", "$.running")));
  }

  private static ObjectNode record(Object quantity) {
    return Json.obj("产线", "贴片", "stats", List.of(quantity), "running", true,
        "other", "private");
  }

  private static ObjectNode sample(Object... rows) {
    return Json.obj("payload", Json.obj("data", rows), "collectedAt", "2026-12-25T12:00:00Z",
        "sourceTimestamp", null);
  }

  @Test void projectsTypedCellsInOrderAndDoesNotReturnThePathsOrUpstreamBody() {
    var input = Datasets.definition(config());
    var result = Datasets.projectRows(input, sample(record(0), record(7.5).putNull("running")), 5);
    assertEquals(Json.parse("[[\"贴片\",0,true],[\"贴片\",7.5,null]]"), result.path("rows"));
    assertEquals(2, result.path("totalRows").intValue());
    assertTrue(result.path("sourceTimestamp").isNull());
    assertEquals(5, result.path("intervalSeconds").asInt());
    assertFalse(result.path("truncated").asBoolean());
    assertFalse(result.toString().contains("private"));
    assertFalse(result.toString().contains("dataSourceId"));
    assertFalse(result.path("fields").get(0).has("path"));
    assertEquals(config(), input);
  }

  @Test void boundsPreviewAndReportsTruncationForScalarArrays() {
    var def = Datasets.definition(Json.obj("name", "计数", "arrayPath", "$", "dataSourceId", "s",
        "fields", List.of(field("units", "number", "$"))));
    var collected = Json.obj();
    var payload = collected.putArray("payload");
    assertTrue(Datasets.projectRows(def, collected, 3).path("rows").isEmpty());
    for (int i = 0; i < 33; i++) payload.add(i);
    var result = Datasets.projectRows(def, collected, 3);
    assertEquals(33, result.path("totalRows").asInt());
    assertEquals(32, result.path("rows").size());
    assertEquals(31, result.at("/rows/31/0").asInt());
    assertTrue(result.path("truncated").booleanValue());
  }

  @Test void rejectsInvalidOrOverBudgetMappingsBeforeCollection() {
    for (var invalid : List.of(config().put("url", "https://example.invalid"),
        config().put("name", " "), config().put("arrayPath", "$..path"),
        config().put("arrayPath", "$[*]"), config().put("arrayPath", "$" + ".a".repeat(120)),
        config().put("name", "a".repeat(61)))) {
      assertThrows(ApiException.class, () -> Datasets.definition(invalid));
    }
    for (var patch : List.of(field("0units", "number", "$"), field("count", "number", "$"),
        field("a", "integer", "$"), field("a", "number", "raw"),
        field("a", "number", "$").put("label", "line"),
        field("a", "number", "$").put("label", "A".repeat(33)),
        field("a", "number", "$").put("script", "x"))) {
      var input = config();
      input.withArray("fields").add(patch);
      assertThrows(ApiException.class, () -> Datasets.definition(input));
    }
    var input = config();
    var fields = input.putArray("fields");
    assertThrows(ApiException.class, () -> Datasets.definition(input));
    for (int i = 0; i < 8; i++) fields.add(field("c" + i, "number", "$"));
    assertEquals(input, Datasets.definition(input));
    fields.add(field("c8", "number", "$"));
    assertThrows(ApiException.class, () -> Datasets.definition(input));
  }

  @Test void malformedRowsNeverLookLikeValidZeroesOrBlanks() {
    assertEquals("dataset_array_required", assertThrows(ApiException.class, () ->
        Datasets.projectRows(config(), Json.obj("payload", Json.obj()), 1)).code);
    assertEquals("dataset_field_missing", assertThrows(ApiException.class, () ->
        Datasets.projectRows(config(), sample((ObjectNode) record(1).without("running")), 1)).code);
    assertEquals("dataset_cell_too_long", assertThrows(ApiException.class, () ->
        Datasets.projectRows(config(), sample(record(1).put("产线", "a".repeat(1025))), 1)).code);
    for (Object value : List.of("3", false, List.of(3), Json.obj("value", 3))) {
      var error = assertThrows(ApiException.class, () ->
          Datasets.projectRows(config(), sample(record(2), record(value)), 1));
      assertEquals("dataset_type_mismatch", error.code);
      assertTrue(error.getMessage().contains("第 2 行"));
      assertTrue(error.getMessage().contains("count"));
    }
  }

  @Test void acceptsOnlyOneReferenceAndChecksChartFieldRoles() {
    var table = new String[]{"dataset", "id"};
    var chart = new String[]{"dataset", "id", "line", "count"};
    Datasets.validateColumns("data-table", table, config());
    for (var type : List.of("line-chart", "bar-chart", "area-chart", "radar-chart", "pie-chart", "donut-chart"))
      Datasets.validateColumns(type, chart, config());
    var oneField = config();
    oneField.putArray("fields").add(field("line", "string", "$"));
    assertThrows(ApiException.class, () -> Datasets.validateColumns("data-table", table, oneField));
    assertThrows(ApiException.class, () -> Datasets.validateColumns("text", table, config()));
    for (String[] keys : List.of(table, new String[]{"dataset", "id", "line", "ready"},
        new String[]{"dataset", "id", "count", "count"}, new String[]{"dataset", "id", "x", "count"}))
      assertEquals("dataset_invalid_binding", assertThrows(ApiException.class, () ->
          Datasets.validateColumns("bar-chart", keys, config())).code);
    var refs = Json.obj("dataBindingRefs", List.of("metrics"));
    assertFalse(Datasets.validateReference(null, null, "p", refs));
    refs.withArray("dataBindingRefs").add("dataset:id");
    assertThrows(ApiException.class, () -> Datasets.validateReference(null, null, "p", refs));
    refs.withArray("dataBindingRefs").remove(0);
    refs.putObject("iotBinding");
    assertThrows(ApiException.class, () -> Datasets.validateReference(null, null, "p", refs));
  }

  private final Auth auth = mock(Auth.class);
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final SourceClient client = mock(SourceClient.class);
  private final Projects projects = spy(new Projects(db, auth, mock(TransactionTemplate.class), null, null));
  private final Datasets api = new Datasets(projects, client);
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final Auth.User viewer = new Auth.User("u", "t", "", "", "", "viewer", true, false);

  @Test void requiresEditorForDefinitionsAndPreviewAndBlocksAnonymousQuery() {
    when(auth.require(request)).thenReturn(Auth.User.publicationReader("t", "p"));
    assertEquals(403, assertThrows(ApiException.class, () -> api.query("p", "d", request)).status);
    when(auth.require(request)).thenReturn(viewer);
    doThrow(new ApiException(403, "project_write_forbidden", "")).when(projects).access(viewer, "p", true);
    assertEquals(403, assertThrows(ApiException.class, () -> api.list("p", request)).status);
    assertEquals(403, assertThrows(ApiException.class, () -> api.preview("p", config(), request)).status);
    assertEquals(403, assertThrows(ApiException.class, () -> api.create("p", config(), request)).status);
    var guest = new Auth.User("g", "t", "", "", "", "guest_editor", true, false);
    when(auth.require(request)).thenReturn(guest);
    doReturn(Json.obj("projectType", "2d")).when(projects).access(guest, "p", true);
    assertEquals(403, assertThrows(ApiException.class, () -> api.delete("p", "d", "1", request)).status);
    verifyNoInteractions(client, db);
  }

  @Test void runtimeUsesTheSavedProjectSourceAndSanitizesUpstreamFailures() throws Exception {
    when(auth.require(any())).thenReturn(viewer);
    doReturn(Json.obj("projectType", "2d")).when(projects).access(viewer, "p", false);
    when(db.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<ObjectNode>>any(),
        eq("t"), eq("p"), eq("d"))).thenReturn(List.of(config()));
    var src = Json.obj("sourceType", "rest_polling", "config", Json.obj("intervalSeconds", 4));
    when(db.queryForList(anyString(), eq(String.class), eq("t"), eq("p"), eq("s")))
        .thenReturn(List.of(src.toString()));
    when(client.collect("t", "p", src)).thenReturn(sample(record(26))).thenThrow(
        new ApiException(502, "source_connection_failed", "private internal URL"));
    var mvc = MockMvcBuilders.standaloneSetup(api).setControllerAdvice(new Errors()).build();
    String url = "/api/v1/projects/p/datasets/";
    mvc.perform(post(url + "unknown/query")).andExpect(status().isNotFound());
    mvc.perform(post(url + "d/query")).andExpect(status().isOk())
        .andExpect(jsonPath("$.sample.rows[0][1]").value(26))
        .andExpect(jsonPath("$.sample.intervalSeconds").value(4))
        .andExpect(jsonPath("$.sample.fields[0].path").doesNotExist());
    var error = mvc.perform(post(url + "d/query")).andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.error").value("source_connection_failed")).andReturn().getResponse();
    assertFalse(error.getContentAsString().contains("private"));
  }
}

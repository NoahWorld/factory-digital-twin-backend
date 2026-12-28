package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

class ComponentFunctionTest {
  private final Auth auth = mock(Auth.class);
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final Projects projects = spy(new Projects(db, auth, mock(TransactionTemplate.class), null, null));
  private final SourceClient client = mock(SourceClient.class);
  private final DataController api = new DataController(new DataConfiguration(projects, null, client), null);
  private final Auth.User editor = new Auth.User("user", "t", "", "", "", "delivery_manager", true, false);
  private final MockHttpServletRequest request = new MockHttpServletRequest();

  @Test void rejectsInvalidCodeOrExtraFieldsAndAcceptsMultilineBodies() {
    var contracts = new Contracts();
    var node = ProcessControlContractTest.node("indicator");
    for (var invalid : List.of(Json.obj(), Json.obj("code", 1), Json.obj("code", "  \n  "),
        Json.obj("code", "a\u0000b"), Json.obj("code", "x".repeat(4097)),
        Json.obj("code", "return;", "sourceId", "../other"),
        Json.obj("code", "return;", "url", "https://example.invalid"))) {
      node.set("componentFunction", invalid);
      assertThrows(ApiException.class, () -> {
        contracts.validate("CanvasPatch", ProcessControlContractTest.patch(0, node));
        contracts.canvasNode(node);
      });
    }
    node.putObject("componentFunction").put("code", "if (data) {\n\tcomponent.x = data.x;\n}");
    contracts.validate("CanvasPatch", ProcessControlContractTest.patch(0, node));
    contracts.canvasNode(node);
  }

  @Test void blocksPublicAndViewerAccessAndOtherProjectTypesBeforeSampling() {
    when(auth.require(request)).thenReturn(Auth.User.publicationReader("t", "p"));
    assertEquals(403, assertThrows(ApiException.class, () -> api.componentSample("p", "s", request)).status);
    when(auth.require(request)).thenReturn(editor);
    doThrow(new ApiException(403, "project_write_forbidden", "")).when(projects).access(editor, "p", true);
    assertEquals(403, assertThrows(ApiException.class, () -> api.componentSample("p", "s", request)).status);
    doReturn(Json.obj("projectType", "3d")).when(projects).access(editor, "p", true);
    assertEquals(400, assertThrows(ApiException.class, () -> api.componentSample("p", "s", request)).status);
    verifyNoInteractions(db, client);
  }

  private void authorize() {
    when(auth.require(any())).thenReturn(editor);
    doReturn(Json.obj("projectType", "2d")).when(projects).access(editor, "p", true);
  }

  @Test void refusesUnknownUnreviewedOrNonWebSources() {
    authorize();
    when(db.queryForList(contains("FROM data_sources"), eq("t"), eq("p"), eq("s")))
        .thenReturn(List.of())
        .thenReturn(List.of(Map.of("needs_review", true)))
        .thenReturn(List.of(Map.of("body", Json.obj("sourceType", "mqtt"))));
    for (String code : List.of("record_not_found", "source_review_required", "component_source_invalid"))
      assertEquals(code, assertThrows(ApiException.class, () -> api.componentSample("p", "s", request)).code);
    verifyNoInteractions(client);
  }

  @Test void samplesBothProtocolsWithScopedIdAndDoesNotExposeConnectionDetails() throws Exception {
    authorize();
    var mvc = MockMvcBuilders.standaloneSetup(api).setControllerAdvice(new Errors()).build();
    for (String type : List.of("rest_polling", "websocket")) {
      var source = Json.obj("sourceType", type, "config",
          Json.obj("url", "https://private.invalid", "intervalSeconds", 9));
      when(db.queryForList(contains("FROM data_sources"), eq("t"), eq("p"), eq(type)))
          .thenReturn(List.of(Map.of("body", source.toString())));
      var collected = Json.obj("collectedAt", "2026-12-01T00:00:01Z", "sourceTimestamp", "2026-12-01T00:00:00Z",
          "payload", Json.obj("temperature", 82, "items", List.of(Json.obj("speed", 3.5))));
      when(client.collect("t", "p", source.put("id", type))).thenReturn(collected)
          .thenThrow(new ApiException(502, "source_connection_failed", "private connection detail"));
      var url = "/api/v1/projects/p/data-sources/" + type + "/component-sample";
      mvc.perform(post(url)).andExpect(status().isOk())
          .andExpect(jsonPath("$.sample.sourceType").value(type))
          .andExpect(jsonPath("$.sample.collectedAt").value("2026-12-01T00:00:01Z"))
          .andExpect(jsonPath("$.sample.sourceTimestamp").value("2026-12-01T00:00:00Z"))
          .andExpect(jsonPath("$.sample.intervalSeconds").value(type.equals("websocket") ? 1 : 9))
          .andExpect(jsonPath("$.sample.data.temperature").value(82))
          .andExpect(jsonPath("$.sample.data.items[0].speed").value(3.5))
          .andExpect(jsonPath("$.sample.config").doesNotExist());
      var error = mvc.perform(post(url)).andExpect(status().isBadGateway())
          .andExpect(jsonPath("$.error").value("source_connection_failed")).andReturn().getResponse();
      assertFalse(error.getContentAsString().contains("private"));
    }
  }
}

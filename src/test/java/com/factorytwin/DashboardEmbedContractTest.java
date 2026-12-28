package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class DashboardEmbedContractTest {
  private final Contracts contracts = new Contracts();

  private ObjectNode embed(String source, String target) {
    return Json.obj("id", "embed-1", "type", "dashboard-embed", "x", 0, "y", 0,
        "width", 260, "height", 160, "zIndex", 0, "resourceRefs", List.of(),
        "dataBindingRefs", List.of(), "props", Json.obj("title", "装配看板",
            "source", source, "target", target, "fit", "contain", "viewportWidth", 1920,
            "viewportHeight", 1080, "refreshSeconds", 0, "interactive", true, "allowFullscreen", true));
  }

  private void validate(ObjectNode node) {
    contracts.validate("CanvasPatch", Json.obj("expectedRevision", 0,
        "upsertNodes", List.of(node), "deleteNodeIds", List.of()));
    contracts.canvasNode(node);
  }

  @Test
  void preservesReferencesWithoutLoadingTargets() {
    for (String source : List.of("panel", "project", "external")) validate(embed(source, ""));
    validate(embed("panel", "library_2"));
    validate(embed("project", Json.id()));
    for (String target : List.of("https://example.test/数据?q=装配#/production",
        "http://127.0.0.1:18080/board", "https://设备.测试/#/one", "http://[::1]:8080")) {
      ObjectNode node = embed("external", target);
      ObjectNode original = node.deepCopy();
      validate(node);
      assertEquals(original, node);
    }
  }

  @Test
  void rejectsUnsafeUrlsAndInvalidTargets() {
    for (String target : List.of("javascript:alert(1)", "//host", "data:text/html,ok",
        "https:/missing", "file:///tmp/a", "https://u:p@host", "https://@host",
        "http://host:0/", "https://host:65536/", "https://host:abc/",
        "https://h ost", "https://host\n/", "http://host\\foo", "http://host/" + "a".repeat(2048)))
      assertThrows(ApiException.class, () -> validate(embed("external", target)), target);
    for (String source : List.of("panel", "project"))
      for (String target : List.of("https://example.test", "../admin", "a b", "x".repeat(129)))
        assertThrows(ApiException.class, () -> validate(embed(source, target)));
  }

  @Test
  void enforcesBoundsAndRejectsUnrelatedReferences() {
    ObjectNode node = embed("project", "project1");
    ObjectNode props = (ObjectNode) node.get("props");
    for (int seconds : new int[]{0, 10, 86400}) {
      props.put("refreshSeconds", seconds);
      validate(node);
    }
    for (int seconds : new int[]{-1, 1, 9, 86401}) {
      props.put("refreshSeconds", seconds);
      assertThrows(ApiException.class, () -> validate(node));
    }
    props.put("refreshSeconds", 0);
    for (String title : List.of("", " 设备", "设备\u00a0", "x".repeat(65), "A\u0081B")) {
      props.put("title", title);
      assertThrows(ApiException.class, () -> validate(node));
    }
    props.put("title", "工位");
    for (String field : List.of("viewportWidth", "viewportHeight", "interactive",
        "allowFullscreen", "fit", "source", "unknown")) {
      ObjectNode invalid = node.deepCopy();
      ((ObjectNode) invalid.get("props")).put(field, 0);
      assertThrows(ApiException.class, () -> validate(invalid), field);
    }
    for (String field : List.of("resourceRefs", "dataBindingRefs")) {
      node.putArray(field).add("bad");
      assertThrows(ApiException.class, () -> validate(node));
      node.putArray(field);
    }
    assertThrows(ApiException.class, () -> validate(node.put("width", 259)));
    assertThrows(ApiException.class, () -> validate(node.put("width", 260).put("height", 159)));
  }
}

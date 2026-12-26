package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class MachineContractTest {
  private final Contracts contracts = new Contracts();

  private ObjectNode machine(String type) {
    var values = Json.obj();
    contracts.machineLimits.get(type).path("fields").fields().forEachRemaining(entry ->
        values.set(entry.getKey(), entry.getValue().get("initial")));
    return Json.obj("id", "line-02", "type", type, "x", 80, "y", 40, "width", 360,
        "height", 200, "zIndex", 1, "resourceRefs", List.of(), "dataBindingRefs", List.of(),
        "iotBinding", Json.obj("pointKey", "line-02.live", "staleAfterSeconds", 30, "valueType", "number"),
        "props", Json.obj("title", "第二车间 · " + type, "values", values, "motion", true,
            "display", "panel", "accentColor", "#55d8ff"));
  }

  private void validate(ObjectNode n) {
    var patch = Json.obj("expectedRevision", 1, "upsertNodes", List.of(n), "deleteNodeIds", List.of());
    contracts.validate("CanvasPatch", patch);
    contracts.canvasNode(n);
  }

  @Test
  void everyRegisteredMachineSupportsNumericInputAndValidatesItsOwnFields() {
    assertTrue(contracts.machineLimits.size() >= 80);
    contracts.machineLimits.fields().forEachRemaining(entry -> {
      var node = machine(entry.getKey());
      validate(node);
      var params = (ObjectNode) node.at("/props/values");
      params.put("unexpected", 10);
      assertThrows(ApiException.class, () -> validate(node));
      params.remove("unexpected");
      entry.getValue().get("fields").fields().forEachRemaining(field -> {
        String key = field.getKey();
        var original = params.remove(key);
        assertThrows(ApiException.class, () -> validate(node));
        params.put(key, field.getValue().path("max").asDouble() + 1);
        assertThrows(ApiException.class, () -> validate(node));
        if (field.getValue().path("integer").asBoolean()) {
          params.put(key, field.getValue().path("min").asDouble() + .5);
          assertThrows(ApiException.class, () -> validate(node));
        }
        params.set(key, original);
      });
      var props = (ObjectNode) node.path("props");
      props.put("display", "symbol");
      validate(node);
      props.put("display", "graphic").put("rotation", 90).put("stretch", true);
      validate(node);
      props.put("rotation", 45);
      assertThrows(ApiException.class, () -> validate(node));
      props.put("rotation", 270).put("stretch", "false");
      assertThrows(ApiException.class, () -> validate(node));
      props.put("stretch", false);
      validate(node);
      ((ObjectNode) node.get("iotBinding")).put("valueType", "string");
      assertThrows(ApiException.class, () -> validate(node));
      node.remove("iotBinding");
      validate(node);
      node.putArray("dataBindingRefs").add("external");
      assertThrows(ApiException.class, () -> validate(node));
    });
  }

  @Test
  void cannotReuseUnrelatedPropsOrSubmitContradictoryRanges() {
    var node = machine("assembly-screwdriver");
    var values = (ObjectNode) node.at("/props/values");
    values.put("low", 1).put("high", 1);
    assertThrows(ApiException.class, () -> validate(node));
    values.put("high", 2);
    validate(node);
    node.put("type", "transport-lift");
    assertThrows(ApiException.class, () -> validate(node));
    node.put("type", "assembly-screwdriver");
    ((ObjectNode) node.get("props")).put("title", "   ");
    assertThrows(ApiException.class, () -> validate(node));
  }
}

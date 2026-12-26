package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class WidgetContractTest {
  private final Contracts contracts = new Contracts();

  private ObjectNode widget(String type, List<?> rows) {
    return Json.obj("id", "analysis-1", "type", type, "x", 0, "y", 0, "width", 480,
        "height", 320, "zIndex", 0, "resourceRefs", List.of(), "dataBindingRefs", List.of(),
        "props", Json.obj("title", "本周", "accentColor", "#48bffc", "rows", rows,
            "group", "市场", "column", 0));
  }

  private void validate(ObjectNode node) {
    contracts.validate("CanvasPatch", Json.obj("expectedRevision", 1,
        "upsertNodes", List.of(node), "deleteNodeIds", List.of()));
    contracts.canvasNode(node);
  }

  private void reject(ObjectNode node) {
    assertThrows(ApiException.class, () -> validate(node));
  }

  private String sample(JsonNode column) {
    if (column.has("options")) return column.at("/options/0").asText();
    return switch (column.path("kind").asText()) {
      case "text", "long" -> "项目";
      case "path" -> "组织/部门";
      case "date" -> "2024-02-29";
      default -> "10";
    };
  }

  @Test
  void allDefinitionsAcceptTheirOwnRowsAndRejectIncorrectWidthsAndReferences() {
    assertTrue(contracts.widgetLimits.size() >= 125);
    contracts.widgetLimits.fields().forEachRemaining(entry -> {
      String type = entry.getKey();
      var row = new ArrayList<String>();
      entry.getValue().path("columns").forEach(c -> row.add(sample(c)));
      var node = widget(type, row.isEmpty() ? List.of() : List.of(row));
      validate(node);
      var props = (ObjectNode) node.get("props");
      props.put("column", 8);
      if (row.isEmpty()) validate(node);
      else reject(node);
      props.put("column", 0);
      for (String field : List.of("resourceRefs", "dataBindingRefs")) {
        node.putArray(field).add("unrelated");
        reject(node);
        node.putArray(field);
      }
      if (!row.isEmpty()) {
        reject(widget(type, List.of()));
        reject(widget(type, List.of(row.subList(1, row.size()))));
      }
      row.add("extra");
      reject(widget(type, List.of(row)));
    });
  }

  @Test
  void commonFieldsAndStoredDataAreBounded() {
    var node = widget("histogram", Collections.nCopies(100, List.of("-1.5")));
    var props = (ObjectNode) node.get("props");
    props.put("group", "").put("title", "📊".repeat(48));
    validate(node);
    for (String invalid : List.of(" ", " leading", "trailing\u00a0", "\ufeffBOM", "A\u009fB", "x".repeat(49))) {
      props.put("title", invalid);
      reject(node);
    }
    props.put("title", "本周").put("group", "场景 ");
    reject(node);
    props.put("group", "A").put("accentColor", "red");
    reject(node);
    props.put("accentColor", "#abcdff").put("unknown", true);
    reject(node);
    props.remove("unknown");
    node.set("iotBinding", Json.obj("pointKey", "temp", "staleAfterSeconds", 10, "valueType", "number"));
    reject(node);
    reject(widget("histogram", Collections.nCopies(101, List.of("1"))));
    reject(widget("histogram", List.of(List.of(1))));
    var filter = widget("number-filter", List.of());
    ((ObjectNode) filter.get("props")).put("column", 9);
    reject(filter);
    reject(widget("task-board", Collections.nCopies(16, List.of("A", "B", "C", "字".repeat(400)))));
  }

  @Test
  void validatesDecimalsPercentagesAndCalendarBoundaries() {
    for (String valid : List.of("0", "+.5", "-.5", "21.", "100000000", "-100000000"))
      validate(widget("histogram", List.of(List.of(valid))));
    for (String bad : List.of("1e3", "NaN", "0x10", "1,000", "2.0.0", "-100000001"))
      reject(widget("histogram", List.of(List.of(bad))));
    validate(widget("conversion-funnel", List.of(List.of("访问", "0"))));
    reject(widget("conversion-funnel", List.of(List.of("访问", "-.01"))));
    validate(widget("task-gantt", List.of(List.of("准备", "2024-02-29", "2024-02-29", "100"))));
    for (String date : List.of("2023-02-29", "2024-04-31", "2024-1-01", "0999-01-01"))
      reject(widget("task-gantt", List.of(List.of("准备", date, "2030-02-01", "10"))));
    reject(widget("task-gantt", List.of(List.of("准备", "2024-01-02", "2024-01-01", "10"))));
    for (String bad : List.of("-1", "100.01"))
      reject(widget("task-gantt", List.of(List.of("准备", "2024-01-01", "2024-01-02", bad))));
  }

  @Test
  void validatesNestedPathsCellLengthsAndOptions() {
    validate(widget("tree-table", List.of(List.of("a/b/c/d/e/f", "0"))));
    for (String bad : List.of("/a", "a//b", "a/", "a/ b", "a\u3000/b", "a/b/c/d/e/f/g"))
      reject(widget("tree-table", List.of(List.of(bad, "0"))));
    validate(widget("fold-panels", List.of(List.of("题".repeat(60), "文".repeat(400)))));
    reject(widget("fold-panels", List.of(List.of("题".repeat(61), "文"))));
    reject(widget("fold-panels", List.of(List.of("题", "文".repeat(401)))));
    reject(widget("transfer-list", List.of(List.of("项目", "类型", "第三种状态"))));
    reject(widget("transfer-list", List.of(List.of("A", "类型", "可选"), List.of("A", "其他", "已选"))));
    validate(widget("seat-map", List.of(List.of("a/b", "c", "空闲"), List.of("a", "b/c", "空闲"))));
    reject(widget("seat-map", List.of(List.of("a", "b", "空闲"), List.of("a", "b", "占用"))));
  }

  @Test
  void numericUniqueKeysMatchWebNumberEquality() {
    var spec = Json.obj("columns", List.of(Json.obj("kind", "natural")), "maxRows", 4,
        "uniqueBy", List.of(0));
    WidgetContracts.validate(widget("histogram", List.of(List.of("1"), List.of("2"))), spec);
    for (String bad : List.of("-0", "0.5", "-1", "0.0"))
      assertThrows(ApiException.class, () -> WidgetContracts.validate(
          widget("histogram", List.of(List.of("0"), List.of(bad))), spec));
  }
}

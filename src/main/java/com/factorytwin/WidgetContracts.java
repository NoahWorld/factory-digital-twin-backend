package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** WidgetProps provides the common shape. The generated per-widget spec determines row semantics. */
final class WidgetContracts {
  private static final Pattern DECIMAL = Pattern.compile("[+-]?(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)");
  private static final Pattern DATE = Pattern.compile("[1-9][0-9]{3}-[0-9]{2}-[0-9]{2}");

  private WidgetContracts() {}

  static void validate(JsonNode node, JsonNode spec) {
    Json.require(node.path("resourceRefs").isEmpty() && node.path("dataBindingRefs").isEmpty()
        && !node.has("iotBinding"), "This widget uses embedded table rows only.");
    var props = node.path("props");
    Json.require(clean(props.path("title").asText(""), 48), "Invalid widget title.");
    String group = props.path("group").asText("");
    Json.require(group.isEmpty() || clean(group, 32), "Invalid widget group.");

    var columns = spec.path("columns");
    var rows = props.path("rows");
    boolean filter = columns.isEmpty();
    Json.require(filter || props.path("column").asInt() == 0, "Only filters accept a column index.");
    Json.require(rows.isArray() && rows.size() <= spec.path("maxRows").asInt()
        && (filter ? rows.isEmpty() : !rows.isEmpty()), "Invalid row count for this widget.");

    var dates = spec.path("orderedDates");
    var unique = spec.path("uniqueBy");
    Set<List<Object>> seen = new HashSet<>();
    for (int i = 0; i < rows.size(); i++) {
      var row = rows.get(i);
      String at = "Widget row " + (i + 1);
      Json.require(row.isArray() && row.size() == columns.size(), at + " has the wrong column count.");
      var values = new ArrayList<Object>(columns.size());
      for (int j = 0; j < columns.size(); j++) {
        var column = columns.get(j);
        values.add(cell(row.get(j), column, at + ", " + column.path("label").asText()));
      }
      if (!dates.isMissingNode()) {
        String start = row.get(dates.get(0).asInt()).asText();
        String end = row.get(dates.get(1).asInt()).asText();
        Json.require(start.compareTo(end) <= 0, at + " ends before it starts.");
      }
      if (!unique.isMissingNode()) {
        var key = new ArrayList<Object>(unique.size());
        for (var index : unique) key.add(values.get(index.asInt()));
        Json.require(seen.add(key), at + " duplicates an existing key.");
      }
    }
  }

  // Match ECMAScript trim(), including NBSP and BOM. The widget contract counts Unicode code points.
  private static boolean clean(String value, int limit) {
    return !value.isEmpty() && value.codePointCount(0, value.length()) <= limit
        && !space(value.charAt(0)) && !space(value.charAt(value.length() - 1))
        && value.chars().noneMatch(Character::isISOControl);
  }

  private static boolean space(char c) {
    return Character.isSpaceChar(c) || c == '\ufeff';
  }

  private static Object cell(JsonNode raw, JsonNode column, String at) {
    String kind = column.path("kind").asText();
    String text = raw.asText("");
    Json.require(raw.isTextual() && clean(text, kind.equals("long") ? 400 : 60),
        at + " contains invalid text.");
    if (column.has("options")) {
      boolean allowed = false;
      for (var option : column.get("options")) if (option.equals(raw)) allowed = true;
      Json.require(allowed, at + " contains an unsupported option.");
    }
    switch (kind) {
      case "text", "long" -> { return text; }
      case "date" -> {
        Json.require(DATE.matcher(text).matches(), at + " requires YYYY-MM-DD.");
        try {
          LocalDate.parse(text);
        } catch (DateTimeParseException ex) {
          throw new ApiException(400, "invalid_input", at + " is not a valid date.");
        }
      }
      case "path" -> {
        String[] parts = text.split("/", -1);
        Json.require(parts.length <= 6, at + " exceeds six path levels.");
        for (String part : parts) Json.require(clean(part, 60), at + " contains an invalid path level.");
      }
      case "number", "positive", "natural", "percent" -> {
        Json.require(DECIMAL.matcher(text).matches(), at + " requires a decimal value.");
        double value = Double.parseDouble(text);
        Json.require(Math.abs(value) <= 1e8 && (kind.equals("number") || value >= 0),
            at + " is outside the numeric range.");
        if (kind.equals("percent")) Json.require(value <= 100, at + " must be at most 100%.");
        if (kind.equals("natural")) Json.require(value == Math.rint(value), at + " requires an integer.");
        // The web client compares numeric keys after conversion, including -0 and 0.
        return value == 0 ? 0d : value;
      }
      default -> throw new IllegalStateException("Unknown widget column type: " + kind);
    }
    return text;
  }
}

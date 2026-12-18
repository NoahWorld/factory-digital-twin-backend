package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Check whole-collection replacements against the locked document, including nested models. */
final class DocumentRetention {
  private DocumentRetention() {}

  static void retain(JsonNode before, JsonNode after, String... collections) {
    for (String key : collections) {
      if (before.path(key).isEmpty()) continue;
      Set<String> ids = new HashSet<>();
      for (JsonNode item : after.path(key)) ids.add(item.path("id").asText());
      for (JsonNode item : before.path(key))
        if (!ids.contains(item.path("id").asText())) throw Auth.deletionForbidden();
    }
  }

  static void scene(JsonNode before, JsonNode after) {
    retain(before, after, "fluids", "decorations", "roomAlarms");
    if (before.hasNonNull("staticMap")) {
      JsonNode map = before.path("staticMap"), next = after.path("staticMap");
      if (!map.path("id").equals(next.path("id"))) throw Auth.deletionForbidden();
      retain(map, next, "features");
    }
  }

  static void canvas(JdbcTemplate db, String tenant, String project, JsonNode upserts) {
    if (upserts.isEmpty()) return;
    Map<String, JsonNode> incoming = new HashMap<>();
    for (JsonNode node : upserts) incoming.put(node.path("id").asText(), node);
    var saved = db.query("""
        SELECT body::text FROM document_items WHERE tenant_id=? AND project_id=?
          AND id IN (SELECT jsonb_array_elements_text(?::jsonb))
        """, (r,i) -> Json.parse(r.getString(1)), tenant, project, Json.M.valueToTree(incoming.keySet()).toString());
    for (JsonNode node : saved) {
      JsonNode next = incoming.get(node.path("id").asText());
      if (!node.path("type").equals(next.path("type"))) throw Auth.deletionForbidden();
      if ("model-3d".equals(node.path("type").asText())) {
        // Legacy single-model nodes have only resourceRefs, without explicit instance IDs.
        if (!node.path("resourceRefs").isEmpty() && next.path("resourceRefs").isEmpty())
          throw Auth.deletionForbidden();
        retain(node.path("props"), next.path("props"), "modelInstances");
      }
    }
  }
}

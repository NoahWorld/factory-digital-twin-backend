package com.factorytwin;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** A reference authorizes exactly one endpoint and topic/view in one tenant and project. */
@Component
final class IndustrialProfiles {
  private record Key(String tenant, String project, String reference) {}
  private final Map<Key, IndustrialClient.Target> profiles = new HashMap<>();
  private static final Pattern MQTT = Pattern.compile("mqtts?://([A-Za-z0-9.-]+):([0-9]{1,5})");
  private static final Pattern JDBC = Pattern.compile("jdbc:postgresql://([A-Za-z0-9.-]+):([0-9]{1,5})/[A-Za-z0-9_][A-Za-z0-9_-]{0,62}");
  private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?");
  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

  @Autowired
  IndustrialProfiles() {
    this(System.getenv().getOrDefault("TWIN_SOURCE_PROFILES", ""));
  }

  IndustrialProfiles(String input) {
    if (input.isBlank()) return;
    int index = 0;
    try {
      var entries = Json.M.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(input);
      Json.require(entries.isArray(), "Expected profiles array.");
      for (var entry : entries) {
        index++;
        Json.fields(entry, "tenant", "project", "credentialRef", "url", "topic", "view", "username", "password");
        String protocol = entry.has("topic") ? "mqtt" : "jdbc";
        String resource = validate(protocol, entry);
        String username = null, password = null;
        if (protocol.equals("jdbc") || entry.has("username") || entry.has("password")) {
          username = Json.text(entry, "username", 1, 256);
          Json.require(entry.path("password").isTextual() && !entry.path("password").textValue().isEmpty(), "Password required.");
          password = entry.path("password").textValue();
        }
        Key key = new Key(Json.text(entry, "tenant", 1, 128), Json.text(entry, "project", 1, 128), entry.path("credentialRef").asText());
        var target = new IndustrialClient.Target(entry.path("url").asText(), resource, username, password, 0);
        Json.require(profiles.putIfAbsent(key, target) == null, "Duplicate source reference.");
      }
    } catch (IOException | ApiException invalid) {
      // Parser messages can contain passwords. Report the offending entry, never the input.
      throw new IllegalArgumentException("Invalid TWIN_SOURCE_PROFILES at entry " + index
          + (invalid instanceof ApiException api
              ? ": " + ("unknown_field".equals(api.code) ? "Unsupported field." : api.getMessage())
              : " (JSON)"));
    }
  }

  static boolean supports(String protocol) {
    return "mqtt".equals(protocol) || "jdbc".equals(protocol);
  }

  static String validate(String protocol, JsonNode config) {
    boolean mqtt = protocol.equals("mqtt");
    Json.require(supports(protocol) && !config.has(mqtt ? "view" : "topic") && !config.has("subscribeMessage"),
        "Unexpected source configuration for protocol.");
    var address = (mqtt ? MQTT : JDBC).matcher(config.path("url").asText());
    Json.require(address.matches() && Integer.parseInt(address.group(2)) >= 1
        && Integer.parseInt(address.group(2)) <= 65535 && validHost(address.group(1)), "Invalid source host, port or database.");
    Json.require(config.path("credentialRef").isTextual() && NAME.matcher(config.path("credentialRef").textValue()).matches(),
        "Invalid source credential reference.");
    JsonNode field = config.path(mqtt ? "topic" : "view");
    Json.require(field.isTextual(), "The exact topic or schema.view is required.");
    return IndustrialClient.validateResource(mqtt, field.textValue());
  }

  private static boolean validHost(String host) {
    if (host.length() > 253) return false;
    String[] labels = host.split("[.]", -1);
    boolean numeric = host.matches("[0-9.]+");
    if (numeric && labels.length != 4) return false;
    for (var label : labels) {
      if (!LABEL.matcher(label).matches() || numeric && (label.length() > 3 || Integer.parseInt(label) > 255)) return false;
    }
    return true;
  }

  IndustrialClient.Target resolve(String tenant, String project, String protocol, JsonNode config) {
    String resource = validate(protocol, config);
    TwinTransport.requireSecureSource(config.path("url").asText(),TwinTransport.STRICT);
    var registered = profiles.get(new Key(tenant, project, config.path("credentialRef").asText()));
    if (registered == null || !registered.url().equals(config.path("url").asText()) || !registered.resource().equals(resource))
      throw new ApiException(403, "source_profile_denied", "This source is not authorized for this project.");
    return new IndustrialClient.Target(registered.url(), resource, registered.username(), registered.password(),
        (int) Json.integer(config, "timeoutMs", 500, 30000));
  }
}

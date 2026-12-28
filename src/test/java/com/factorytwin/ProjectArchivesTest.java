package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class ProjectArchivesTest {
  @Test void remapsOnlyReferencesNotUserTextOrBusinessIdentifiers() {
    var refs = new ProjectArchives.References("orig", "dest", Map.of("asset", "image2"),
        Map.of("old", "new"), Map.of("ds", "ds2"), Map.of("source", "source2"));
    var doc = Json.obj("id", "orig", "label", "asset", "projectId", "orig", "assetId", "asset",
        "componentFunction", Json.obj("code", "component.props.text = 'source';", "sourceId", "source"),
        "resourceRefs", List.of("asset", "builtin:valve"),
        "dataBindingRefs", List.of("old", "dataset:ds", "dataset:ds:qty:rate"),
        "props", Json.obj("modelInstances", List.of(Json.obj("assetId", "asset"))),
        "actions", List.of(Json.obj("projectId", "other")),
        "target", Json.obj("modelAssetId", "asset"));
    refs.remap(doc);
    assertEquals("source2", doc.at("/componentFunction/sourceId").asText());
    assertEquals("component.props.text = 'source';", doc.at("/componentFunction/code").asText());
    assertThrows(ApiException.class, () -> refs.remap(Json.obj("componentFunction", Json.obj("sourceId", "missing"))));
    assertEquals("orig", doc.path("id").asText());
    assertEquals("dest", doc.path("projectId").asText());
    assertEquals("other", doc.at("/actions/0/projectId").asText());
    assertEquals("asset", doc.path("label").asText());
    assertEquals("asset", doc.path("assetId").asText());
    assertEquals("image2", doc.at("/target/modelAssetId").asText());
    assertEquals("image2", doc.at("/props/modelInstances/0/assetId").asText());
    assertEquals("image2", doc.at("/resourceRefs/0").asText());
    assertEquals("builtin:valve", doc.at("/resourceRefs/1").asText());
    assertEquals("new", doc.at("/dataBindingRefs/0").asText());
    assertEquals("dataset:ds2", doc.at("/dataBindingRefs/1").asText());
    assertEquals("dataset:ds2:qty:rate", doc.at("/dataBindingRefs/2").asText());
    for (var id : List.of("unknown", "dataset:", "dataset:missing:key:value"))
      assertThrows(ApiException.class, () -> refs.binding(id));
  }

  @Test void stripsQuerySubscriptionAndCredentialReferences() {
    var config = Json.obj("url", "wss://example.test/feed?session=private", "subscribeMessage", "private");
    ProjectArchives.sanitize(config, "websocket");
    assertEquals(Json.obj("url", "wss://example.test/feed"), config);
    var mqtt = Json.obj("credentialRef", "private", "url", "mqtts://example.test:8883", "topic", "plant/status");
    ProjectArchives.sanitize(mqtt, "mqtt");
    assertEquals("RECONFIGURE", mqtt.path("credentialRef").asText());
    assertEquals("plant/status", mqtt.path("topic").asText());
  }

  @Test void importIsCreateOnlyAndDoesNotAcceptDocumentOperations() {
    var doc = Json.obj("nodes", List.of(), "theme", Json.obj());
    assertEquals(0, ProjectArchives.patch(doc,true).path("expectedRevision").asLong());
    assertThrows(ApiException.class, () -> ProjectArchives.patch(doc.put("expectedRevision", 24), true));
    assertThrows(ApiException.class, () -> ProjectArchives.patch(
        Json.obj("settings", Json.obj(), "instances", List.of(), "deleteInstanceIds", List.of("p")), false));
    assertThrows(ApiException.class, () -> ProjectArchives.patch(Json.obj(), false));
  }

  @Test void acceptingAnInactiveSourceNeverAuthorizesNetworkAccess() {
    var cfg = Json.obj("url", "https://example.test/feed", "credentialRef", null);
    assertEquals("https://example.test", SourceClient.validateRestSyntax(cfg));
    assertEquals("source_origin_denied",
        assertThrows(ApiException.class, () -> new SourceClient("").validate(cfg)).code);
    for (String value : List.of("relative", "ftp://example.test", "https://user:pwd@example.test",
        "http://example.test/#fragment"))
      assertThrows(ApiException.class, () -> SourceClient.validateRestSyntax(cfg.put("url",value)));
  }
}

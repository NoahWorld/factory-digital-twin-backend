package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class OnlineModelAccessTest {
  final String id = "online:" + "a".repeat(64);
  final JdbcTemplate db = mock(JdbcTemplate.class);
  final TransactionTemplate tx = mock(TransactionTemplate.class);
  final Auth auth = mock(Auth.class);
  final Auth.User user = new Auth.User("user", "tenant", "u@example.invalid", "u", "User",
      "delivery_manager", true, true);
  final OnlineModels online = mock(OnlineModels.class);
  final Contracts contracts = new Contracts(online);
  final Projects projects = spy(new Projects(db, auth, tx, mock(ProjectCovers.class), contracts));
  final ObjectStorage store = mock(ObjectStorage.class);
  final Resources resources = new Resources(projects, store, contracts);

  @Test void onlineEntriesCannotBeDeletedEvenWithExplicitConfirmation() {
    when(tx.execute(any())).thenAnswer(call ->
        ((TransactionCallback<?>) call.getArgument(0)).doInTransaction(null));
    doNothing().when(projects).lock(user, "p");
    doReturn(Json.obj()).when(projects).access(eq(user), eq("p"), anyBoolean());
    assertEquals("system_resource_read_only", assertThrows(ApiException.class,
        () -> resources.delete(user, "p", id, true)).code);
    verifyNoInteractions(store);
  }

  @Test void catalogRequiresProjectAccessAndCountsUsesInOnePass() {
    var request = mock(HttpServletRequest.class);
    when(auth.require(request)).thenReturn(user);
    var api = new ResourceController(resources);
    doThrow(new ApiException(403, "denied", "no access")).when(projects).access(user, "p", false);
    assertThrows(ApiException.class, () -> api.list("p", "model", request));
    assertThrows(ApiException.class, () -> api.download("p", "model", id, request));
    verifyNoInteractions(online);
    doReturn(Json.obj()).when(projects).access(user, "p", false);
    assertFalse(((JsonNode) api.list("p", "model", request)).has("onlineCatalog"));
    when(online.enabled("tenant")).thenReturn(true);
    when(online.list("tenant", "p")).thenReturn(List.of(Json.obj("id", id),
        Json.obj("id", "online:other"))).thenThrow(new ApiException(503, "unavailable", "down"));
    when(db.queryForList(contains("LATERAL"), eq("tenant"), eq("p"))).thenReturn(List.of(
        Map.of("model_id", id, "id", "instance", "type", "standalone-3d-instance")));
    var catalog = (JsonNode) api.list("p", "model", request);
    assertTrue(catalog.path("onlineCatalog").asBoolean());
    int local = contracts.builtins.size();
    var models = catalog.path("modelAssets");
    assertEquals(local + 2, models.size());
    assertEquals("instance", models.get(local).at("/usage/nodes/0/id").asText());
    assertEquals(0, models.get(local+1).at("/usage/count").asInt(-1));
    var offline = (JsonNode) api.list("p", "model", request);
    assertTrue(offline.path("onlineError").asBoolean());
    assertEquals(local, offline.path("modelAssets").size());
    verify(db).queryForList(contains("LATERAL"), eq("tenant"), eq("p"));
    when(online.download("tenant", id)).thenReturn(ResponseEntity.ok(new byte[]{42}));
    assertArrayEquals(new byte[]{42}, (byte[]) api.download("p", "model", id, request).getBody());
    verifyNoInteractions(store);
  }

  @Test void documentBudgetCanReadOnlyKnownOnlineModelMetadata() {
    var documents = new Documents(projects, contracts, mock(ProjectCovers.class));
    var meta = Json.obj("id", id, "byteSize", 404, "inspection", Json.obj("meshCount", 7));
    when(online.metadata("tenant", id)).thenReturn(meta);
    assertEquals(meta, documents.resource(user, "p", id, "model"));
    assertThrows(ApiException.class, () -> documents.resource(user, "p", id, "image"));
    assertThrows(ApiException.class, () -> documents.resource(user, "p", "online:missing", "model"));
  }

  @Test void anonymousShareExposesOnlyItsReferencedModel() {
    var shares = spy(new PublicShares(projects, mock(Documents.class), resources, mock(DataConfiguration.class),
        mock(RuntimeState.class), mock(TwinDriveDocuments.class)));
    var api = new PublicShareController(shares);
    var reader = Auth.User.publicationReader("tenant", "p");
    doReturn(reader).when(shares).reader("share", "p");
    doReturn(Set.of(id)).when(shares).publicResourceIds(reader, "p");
    doReturn(Json.obj()).when(projects).access(reader, "p", false);
    when(online.enabled("tenant")).thenReturn(true);
    when(online.list("tenant", "p")).thenReturn(List.of(Json.obj("id", id), Json.obj("id", "online:other")));
    var result = (JsonNode) api.resources("p", "model", "share");
    assertEquals(1, result.path("modelAssets").size());
    assertEquals(id, result.at("/modelAssets/0/id").asText());
    assertThrows(ApiException.class, () -> api.content("p", "model", "online:other", "share"));
    verify(online, never()).download(anyString(), anyString());
    when(online.download("tenant", id)).thenReturn(ResponseEntity.ok(new byte[]{42}));
    assertArrayEquals(new byte[]{42}, (byte[]) api.content("p", "model", id, "share").getBody());
  }

  @Test void publicationChecksPinnedBytesAndAuthorizesOnlyCapturedIds() {
    var versions = new Publications(projects, store, contracts, mock(SourceClient.class));
    doReturn(Json.obj("id", "p", "name", "Test", "projectType", "3d", "documentRevision", 1))
        .when(projects).access(eq(user), eq("p"), anyBoolean());
    doNothing().when(projects).lock(user, "p");
    when(db.queryForMap(startsWith("SELECT * FROM documents"), eq("tenant"), eq("p"))).thenReturn(
        Map.of("revision", 1L, "updated_at", Instant.EPOCH, "settings", Documents.settings(contracts).toString()));
    doReturn(List.of(Json.obj("id", "instance", "modelAssetId", id))).when(db).query(
        startsWith("SELECT body::text FROM document_items"), any(RowMapper.class), eq("tenant"), eq("p"));
    byte[] bytes = {42};
    String digest = "684888c0ebb17f374298b65ee2807526c066094c701bcc7ebbe1c1095f494fc1";
    when(online.metadata("tenant", id)).thenReturn(Json.obj("id", id, "byteSize", 1, "sha256", digest));
    when(online.download("tenant", id)).thenReturn(ResponseEntity.ok(new byte[]{23}), ResponseEntity.ok(bytes));
    String draft = versions.draft(user, "p").path("draftHash").asText();
    assertEquals("publication_resource_integrity_failed", assertThrows(ApiException.class,
        () -> versions.create(user, "p", "title", draft)).code);
    verify(db, never()).update(startsWith("INSERT INTO publication_versions"), any(Object[].class));
    versions.create(user, "p", "title", draft);
    var version = org.mockito.ArgumentCaptor.forClass(String.class);
    verify(db).update(startsWith("INSERT INTO publication_versions"), anyString(), eq("tenant"), eq("p"),
        eq(1L), eq("title"), version.capture(), eq(user.id()));
    verify(db, never()).update(startsWith("INSERT INTO publication_resources"), any(Object[].class));
    when(db.queryForList(contains("FROM publication_versions"), eq("tenant"), eq("p"), eq("v")))
        .thenReturn(List.of(Map.of("snapshot", version.getValue())));
    assertThrows(ApiException.class, () -> versions.content(user, "p", "v", "online:other"));
    verify(online, never()).download("tenant", "online:other");
    assertArrayEquals(bytes, (byte[]) versions.content(user, "p", "v", id).getBody());
    verifyNoInteractions(store);
  }
}

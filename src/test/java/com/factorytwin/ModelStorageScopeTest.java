package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;

class ModelStorageScopeTest {
  final Auth.User user = new Auth.User("user", "tenant", "u@example.invalid", "u", "User",
      "delivery_manager", true, true);
  final JdbcTemplate db = mock(JdbcTemplate.class);
  final Auth auth = mock(Auth.class);
  final Contracts contracts = new Contracts();
  final Projects projects = spy(new Projects(db, auth, mock(TransactionTemplate.class),
      mock(ProjectCovers.class), contracts));
  final ObjectStorage store = mock(ObjectStorage.class);
  final String legacyId = "online:" + "a".repeat(64);

  @Test void modelDownloadUsesOnlyTheCurrentProjectAndStore() {
    var request = mock(HttpServletRequest.class);
    when(auth.require(request)).thenReturn(user);
    doReturn(Json.obj()).when(projects).access(user, "p", false);
    var api = new ResourceController(new Resources(projects, store, contracts));
    String lookup = "SELECT * FROM resources WHERE tenant_id=? AND project_id=? AND id=?";
    when(db.queryForList(lookup, "tenant", "p", "current"))
        .thenReturn(List.of(Map.of("state", "ready", "kind", "model", "object_key", "p/model.glb")));
    when(store.download("p/model.glb")).thenReturn("/current/model.glb");
    var response = api.download("p", "model", "current", request);
    assertEquals(302, response.getStatusCode().value());
    assertEquals("/current/model.glb", response.getHeaders().getFirst("Location"));
    verify(store).download("p/model.glb");

    assertEquals(404, assertThrows(ApiException.class,
        () -> api.download("p", "model", legacyId, request)).status);
    verify(db).queryForList(lookup, "tenant", "p", legacyId);
    verifyNoMoreInteractions(store);
  }

  @Test void invalidSnapshotFailsBeforeReadingAnyObjectsOrChangingTheVersion() {
    var client = mock(S3Client.class);
    ReflectionTestUtils.setField(store, "client", client);
    var versions = new Publications(projects, store, contracts, mock(SourceClient.class));
    doNothing().when(projects).lock(user, "p");
    doReturn(Json.obj()).when(projects).access(eq(user), eq("p"), anyBoolean());
    var snapshot = Json.obj("resources", List.of(
        Json.obj("id", "current", "objectKey", "p/model.glb"),
        Json.obj("id", legacyId, "kind", "model")));
    when(db.queryForList(contains("FROM publication_versions"), eq("tenant"), eq("p"), eq("v")))
        .thenReturn(List.of(Map.of("snapshot", snapshot.toString())));

    var error = assertThrows(ApiException.class, () -> versions.activate(user, "p", "v", 0));
    assertEquals(409, error.status);
    assertEquals("publication_resource_invalid", error.code);
    assertTrue(error.getMessage().contains(legacyId));
    verifyNoInteractions(client);
    verify(db, never()).update(startsWith("UPDATE publication_current"), any(Object[].class));
  }
}

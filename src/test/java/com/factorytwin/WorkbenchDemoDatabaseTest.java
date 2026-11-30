package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.core.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

/** Opt in with a fresh, disposable PostgreSQL database, as in SiteCaptureDatabaseTest. */
@EnabledIfEnvironmentVariable(named="TWIN_WORKBENCH_TEST_JDBC_URL", matches=".+")
class WorkbenchDemoDatabaseTest {
  @Test void concurrentAuthorizationsShareOnlyDemoDataAndSessionsRevokeIndividually() throws Exception {
    var source = new DriverManagerDataSource(System.getenv("TWIN_WORKBENCH_TEST_JDBC_URL"));
    var db = new JdbcTemplate(source);
    assertEquals(0, db.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema='public'",
        Integer.class), "Integration database must be empty and disposable.");
    Flyway.configure().dataSource(source).load().migrate();
    var oauth = spy(new WorkbenchOAuth(new MockEnvironment()
        .withProperty("TWIN_WORKBENCH_URL","https://portal.example/")
        .withProperty("TWIN_PUBLIC_URL","https://portal.example/dtwin/")
        .withProperty("TWIN_WORKBENCH_CLIENT_ID","kingdom-dtwin")
        .withProperty("TWIN_WORKBENCH_CLIENT_SECRET","test-instance-secret")));
    doReturn("one").when(oauth).exchange("code-one");
    doReturn("two").when(oauth).exchange("code-two");
    var auth = new Auth(db,new BCryptPasswordEncoder(4),new TransactionTemplate(new DataSourceTransactionManager(source)),
        "x".repeat(32),"normal",false,oauth);
    db.update("INSERT INTO tenants(id,name) VALUES('normal','Normal installation')");
    auth.create("normal",Json.obj("email","admin@example.invalid","displayName","Admin","password",Auth.randomToken()),
        "admin","platform_admin");
    db.update("INSERT INTO projects(id,tenant_id,name,project_type) VALUES('existing','normal','Customer project','3d')");
    var redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked") ValueOperations<String,String> values = mock(ValueOperations.class);
    when(redis.opsForValue()).thenReturn(values);
    when(values.getAndDelete(anyString())).thenReturn("pending");
    var endpoint = new WorkbenchLogin(auth,oauth,redis);
    String first, second;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a = pool.submit(() -> enter(endpoint, "code-one"));
      var b = pool.submit(() -> enter(endpoint, "code-two"));
      first = a.get(10,TimeUnit.SECONDS);
      second = b.get(10,TimeUnit.SECONDS);
    }
    var viewer = auth.fromToken(first);
    assertEquals(viewer, auth.fromToken(second));
    assertEquals("viewer",viewer.role());
    assertNotEquals(first,second);
    assertNotEquals("normal",viewer.tenant());
    assertEquals(Set.of("模拟生产车间","模拟生产运营看板"),new HashSet<>(db.queryForList(
        "SELECT p.name FROM projects p JOIN project_members m ON p.id=m.project_id WHERE m.user_id=? AND m.role='viewer'",
        String.class,viewer.id())));
    assertEquals(1,db.queryForObject("SELECT count(*) FROM workbench_demo_clients",Integer.class));
    var projects = new Projects(db,auth,auth.tx,mock(ProjectCovers.class),new Contracts());
    assertEquals(404,assertThrows(ApiException.class, () -> projects.access(viewer,"existing",false)).status);
    String scene = db.queryForObject("SELECT id FROM projects WHERE tenant_id=? AND project_type='3d'",String.class,viewer.tenant());
    assertEquals(403,assertThrows(ApiException.class, () -> projects.access(viewer,scene,true)).status);

    db.update("UPDATE sessions SET workbench_checked_at=now()-interval '1 hour' WHERE workbench_subject='one'");
    doReturn(false).when(oauth).entitled("one");
    assertEquals("workbench_access_revoked",assertThrows(ApiException.class, () -> auth.fromToken(first)).code);
    assertEquals(viewer,auth.fromToken(second));
  }

  private String enter(WorkbenchLogin endpoint, String code) {
    String nonce = Auth.randomToken();
    var response = new MockHttpServletResponse();
    endpoint.callback(Auth.hash(nonce),code,"",nonce,response);
    assertEquals(302,response.getStatus());
    return response.getCookie(Auth.COOKIE).getValue();
  }
}

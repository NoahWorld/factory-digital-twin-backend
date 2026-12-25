package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.tomcat.websocket.server.WsSci;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.socket.config.annotation.EnableWebSocket;

/** Real loopback HTTP and WebSocket traffic; no application context connected to a business DB. */
class PlantLiveWebSocketTest {
  private static final String ORIGIN = "http://127.0.0.1:5173";
  private static final String TOKEN = Json.id();
  private static final String RUN = "run-" + Json.id();
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  @Configuration(proxyBeanMethods=false)
  @EnableWebSocket
  @EnableWebMvc
  @Import({PlantLiveWebSocket.class,PlantLive.class,Errors.class})
  static class TestServer {
    @Bean TomcatServletWebServerFactory tomcat() throws Exception {
      var factory = new TomcatServletWebServerFactory(0);
      factory.setAddress(InetAddress.getByName("127.0.0.1"));
      factory.addContextCustomizers(c -> c.addServletContainerInitializer(new WsSci(),Set.of()));
      return factory;
    }
    @Bean DispatcherServlet dispatcherServlet() { return new DispatcherServlet(); }
    @Bean RequestFilter filter() { return new RequestFilter(ORIGIN,"api"); }
    @Bean PlantWorker worker(JdbcTemplate db,PlantLive live) {
      return new PlantWorker(db,mock(TransactionTemplate.class),mock(PlantFiles.class),live,TOKEN,"api");
    }
    @Bean PlantProjects projects() { return mock(PlantProjects.class); }
    @Bean Auth auth() {
      var auth = mock(Auth.class);
      when(auth.token(any())).thenCallRealMethod();
      when(auth.fromToken(nullable(String.class))).thenThrow(new ApiException(401,"unauthenticated","expired"));
      doReturn(new Auth.User("u","tenant","u@example.invalid","u","u","viewer",true,true))
          .when(auth).fromToken("valid");
      return auth;
    }
  }

  private static class Listener implements WebSocket.Listener {
    final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
    final CompletableFuture<Integer> closed = new CompletableFuture<>();
    private final StringBuilder fragments = new StringBuilder();

    @Override public CompletionStage<?> onText(WebSocket ws,CharSequence text,boolean last) {
      fragments.append(text);
      if (last) { frames.add(fragments.toString()); fragments.setLength(0); }
      ws.request(1);
      return null;
    }
    @Override public CompletionStage<?> onClose(WebSocket ws,int status,String reason) {
      closed.complete(status);
      return null;
    }
  }

  private static CompletableFuture<WebSocket> join(int port, String origin, String cookie, String project, Listener sink) {
    return HTTP.newWebSocketBuilder().header("Origin",origin).header("Cookie",Auth.COOKIE+"="+cookie)
        .buildAsync(URI.create("ws://127.0.0.1:"+port+"/api/v1/plant-live?projectId="+project+"&runId="+RUN),sink);
  }

  private static void denied(int port,String origin,String cookie,String project,int expected) {
    var failure = assertThrows(ExecutionException.class,
        () -> join(port,origin,cookie,project,new Listener()).get(5,TimeUnit.SECONDS));
    assertEquals(expected,assertInstanceOf(WebSocketHandshakeException.class,failure.getCause()).getResponse().statusCode());
  }

  private static HttpResponse<String> publish(int port,String lease,JsonNode body) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1/plant-worker/"+RUN+"/live"))
        .header("Content-Type","application/json").header("Origin",ORIGIN)
        .header("X-Plant-Worker",TOKEN).header("X-Plant-Lease",lease)
        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
    return HTTP.send(request,HttpResponse.BodyHandlers.ofString());
  }

  @Test void authenticatedWorkerToBrowserRoundTripAndRevocation() throws Exception {
    var redis = mock(StringRedisTemplate.class);
    var latest = new AtomicReference<String>();
    when(redis.execute(eq(PlantLive.STORE),eq(List.of("plant:live:"+RUN+":1")),anyString(),anyString(),
        anyString(),anyString())).thenAnswer(i -> {
          String payload = i.getArgument(5);
          if (payload.equals(latest.get())) return 0L;
          latest.set(payload);
          return 1L;
        });
    when(redis.execute(eq(PlantLive.LATEST),eq(List.of("plant:live:"+RUN+":1")),anyString()))
        .thenAnswer(i -> latest.get());
    var frames = Json.M.createArrayNode();
    frames.addObject().put("id","root").put("controller",true).putArray("objects")
        .addObject().put("id","obj").put("type","Station");
    var samples = Json.M.createArrayNode();
    for (int i=1;i<=2;i++) {
      var scope = samples.addObject().put("sequence",i).putObject("scope").put("frameId","root").put("seconds",i*0.125);
      scope.putArray("outputs");
      scope.putObject("dynamics").put("step",0.125).putArray("channels").addObject().put("frameId","root")
          .put("objectId","obj").put("kind","display").putArray("points").addArray().add(i*0.125).add("生产中");
    }
    roundTrip(redis,frames,samples);
  }

  static void roundTrip(StringRedisTemplate redis, JsonNode frames, JsonNode samples) throws Exception {
    var db = mock(JdbcTemplate.class);
    when(db.queryForList(startsWith("SELECT CASE"),eq(Integer.class),eq("p"),eq(RUN))).thenReturn(List.of(1));
    when(db.queryForList(startsWith("SELECT version_id"),eq(RUN),eq("lease")))
        .thenReturn(List.of(Map.of("version_id","v","attempts",1,"frame_id","all","seconds",86400)));
    when(db.queryForObject(startsWith("SELECT frames"),eq(String.class),eq("v"))).thenReturn(frames.toString());
    try (var context = new AnnotationConfigServletWebServerApplicationContext()) {
      context.getBeanFactory().registerSingleton("redis",redis);
      context.getBeanFactory().registerSingleton("db",db);
      context.register(TestServer.class);
      context.refresh();
      int port = context.getWebServer().getPort();
      var gateway = context.getBean(PlantLiveWebSocket.class);
      denied(port,"http://untrusted.invalid","valid","p",403);
      denied(port,ORIGIN,"revoked","p",401);
      denied(port,ORIGIN,"valid","other-project",404);
      var sink = new Listener();
      var ws = join(port,ORIGIN,"valid","p",sink).get(5,TimeUnit.SECONDS);
      assertEquals(409,publish(port,"expired",Json.obj("sequence",1,"scope",samples.at("/0/scope"))).statusCode());
      assertEquals(400,publish(port,"lease",Json.obj("sequence",1,"scope",Json.obj("frameId","other"))).statusCode());
      JsonNode body = null;
      for (var sample : samples) {
        body = Json.obj("sequence",sample.path("sequence"),"scope",sample.path("scope"));
        var result = publish(port,"lease",body);
        assertEquals(200,result.statusCode(),result.body());
        assertTrue(Json.parse(result.body()).path("accepted").asBoolean());
        gateway.push();
        String text = sink.frames.poll(5,TimeUnit.SECONDS);
        assertNotNull(text);
        var snapshot = Json.parse(text);
        assertEquals("snapshot",snapshot.path("type").textValue());
        assertEquals(RUN,snapshot.path("runId").textValue());
        assertEquals(1,snapshot.path("attempt").intValue());
        assertEquals(sample.path("sequence"),snapshot.path("sequence"));
        assertEquals(sample.path("scope"),snapshot.path("scope"));
        assertFalse(snapshot.has("lease"));
      }
      assertFalse(Json.parse(publish(port,"lease",body).body()).path("accepted").asBoolean(true));
      var reconnect = new Listener();
      var ws2 = join(port,ORIGIN,"valid","p",reconnect).get(5,TimeUnit.SECONDS);
      gateway.push();
      assertEquals(body.path("scope"),Json.parse(reconnect.frames.poll(5,TimeUnit.SECONDS)).path("scope"));
      doThrow(new ApiException(403,"revoked","revoked")).when(context.getBean(PlantProjects.class))
          .access(any(),eq("p"),eq(false),eq(false));
      gateway.push();
      assertEquals(1008,sink.closed.get(5,TimeUnit.SECONDS));
      assertEquals(1008,reconnect.closed.get(5,TimeUnit.SECONDS));
      ws.abort();
      ws2.abort();
      verify(db,times(1)).queryForObject(startsWith("SELECT frames"),eq(String.class),eq("v"));
      verify(db,never()).update(anyString(),any(Object[].class));
    }
  }
}

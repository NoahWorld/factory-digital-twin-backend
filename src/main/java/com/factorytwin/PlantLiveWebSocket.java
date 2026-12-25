package com.factorytwin;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/** Read-only, session-authenticated preview of one project/run pair. No Plant commands. */
@Configuration
public class PlantLiveWebSocket extends TextWebSocketHandler implements WebSocketConfigurer, HandshakeInterceptor {
  private final Auth auth;
  private final PlantProjects projects;
  private final RequestFilter origins;
  private final PlantLive live;
  private final Map<String,Client> clients = new ConcurrentHashMap<>();

  private static final class Client {
    final WebSocketSession socket;
    final AtomicBoolean busy = new AtomicBoolean();
    int attempt;
    long sequence, lastSent = System.nanoTime();
    Client(WebSocketSession socket) { this.socket = socket; }
  }

  public PlantLiveWebSocket(Auth auth, PlantProjects projects, RequestFilter origins, PlantLive live) {
    this.auth = auth;
    this.projects = projects;
    this.origins = origins;
    this.live = live;
  }

  @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    registry.addHandler(this,"/api/v1/plant-live").setAllowedOrigins(origins.webSocketOrigins()).addInterceptors(this);
  }

  private static String id(HttpServletRequest request, String key) {
    String value = request.getParameter(key);
    Json.require(value != null && value.length() <= 120,"缺少项目或仿真任务标识。");
    Contracts.identifier(value);
    return value;
  }

  private int authorize(Map<String,Object> attrs) {
    if (!origins.allows((String)attrs.get("origin")))
      throw new ApiException(403,"origin_denied","未授权的实时预览来源。");
    var user = auth.fromToken((String)attrs.get("token"));
    String project = (String)attrs.get("project");
    projects.access(user,project,false,false);
    return live.attempt(project,(String)attrs.get("run"));
  }

  @Override public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
      WebSocketHandler handler, Map<String,Object> attrs) {
    try {
      if (!(request instanceof ServletServerHttpRequest servlet))
        throw new ApiException(400,"invalid_handshake","缺少浏览器会话。");
      var http = servlet.getServletRequest();
      attrs.put("origin",request.getHeaders().getOrigin());
      attrs.put("project",id(http,"projectId"));
      attrs.put("run",id(http,"runId"));
      attrs.put("token",auth.token(http));
      authorize(attrs);
      return true;
    } catch (ApiException error) {
      response.setStatusCode(HttpStatus.valueOf(error.status));
      return false;
    }
  }

  @Override public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
      WebSocketHandler handler, Exception error) {}

  @Override public synchronized void afterConnectionEstablished(WebSocketSession socket) throws IOException {
    if (clients.size() >= 128) { socket.close(CloseStatus.SERVICE_OVERLOAD); return; }
    socket.setTextMessageSizeLimit(1024);
    socket.setBinaryMessageSizeLimit(1024);
    clients.put(socket.getId(),new Client(socket));
  }

  @Override protected void handleTextMessage(WebSocketSession socket, TextMessage message) throws IOException {
    socket.close(CloseStatus.POLICY_VIOLATION);
  }

  @Override public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
    clients.remove(socket.getId());
  }

  @Override public void handleTransportError(WebSocketSession socket, Throwable error) {
    close(socket,CloseStatus.SERVER_ERROR);
  }

  private void close(WebSocketSession socket, CloseStatus status) {
    clients.remove(socket.getId());
    try { if (socket.isOpen()) socket.close(status); }
    catch (IOException | IllegalStateException ignored) { /* Transport already closed. */ }
  }

  // Each client has at most one pending write. Slow clients skip intermediate snapshots.
  @Scheduled(fixedDelay=200)
  void push() {
    for (var client : clients.values()) {
      if (client.busy.compareAndSet(false,true)) Thread.startVirtualThread(() -> send(client));
    }
  }

  private void send(Client client) {
    var socket = client.socket;
    try {
      if (!socket.isOpen()) { clients.remove(socket.getId()); return; }
      var attrs = socket.getAttributes();
      int attempt = authorize(attrs);
      if (attempt < 0) { close(socket,CloseStatus.NORMAL); return; }
      if (attempt != client.attempt) {
        client.attempt = attempt;
        client.sequence = 0;
      }
      String payload = attempt == 0 ? null : live.latest((String)attrs.get("run"),attempt,client.sequence);
      if (payload != null) {
        client.sequence = Json.parse(payload).path("sequence").longValue();
        socket.sendMessage(new TextMessage(payload));
      } else if (System.nanoTime()-client.lastSent > 15_000_000_000L) {
        socket.sendMessage(new PingMessage());
      } else return;
      client.lastSent = System.nanoTime();
    } catch (ApiException denied) {
      close(socket,CloseStatus.POLICY_VIOLATION);
    } catch (IOException | RuntimeException error) {
      close(socket,CloseStatus.SERVER_ERROR);
    } finally {
      client.busy.set(false);
    }
  }
}

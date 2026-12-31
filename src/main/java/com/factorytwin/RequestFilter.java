package com.factorytwin;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class RequestFilter extends OncePerRequestFilter {
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private AuditTrail auditTrail;
  private final Set<String> origins;
  private final String mode;
  private static final Logger log = LoggerFactory.getLogger(RequestFilter.class);

  public RequestFilter(
      @Value("${twin.allowed-origins}") String origins, @Value("${twin.mode}") String mode) {
    this.origins = Set.of(origins.split(","));
    this.mode = mode;
  }

  public boolean allows(String origin) {
    return origin != null && origins.contains(origin);
  }

  String[] webSocketOrigins() {
    return origins.toArray(String[]::new);
  }

  @Override
  protected void doFilterInternal(HttpServletRequest r, HttpServletResponse s, FilterChain chain)
      throws ServletException, IOException {
    String id = Json.id();
    r.setAttribute("requestId", id);
    s.setHeader("X-Request-Id", id);
    s.setHeader("X-Content-Type-Options", "nosniff");
    s.setHeader("Cache-Control", "no-store");
    MDC.put("requestId", id);
    long start = System.nanoTime();
    boolean failed = false;
    try {
      if (TwinTransport.STRICT && !r.isSecure() && !r.getRequestURI().equals("/health"))
        throw new ApiException(403,"twin_tls_required","安全模式要求使用 HTTPS。");
      boolean browse = mode.equals("online-browse");
      // A local HTTP API backed by the remote database and bucket. The production API
      // remains responsible for bucket CORS, scheduled collection and background cleanup.
      // The collector may subscribe to its own synthetic WS source. Its handshake interceptor
      // independently checks both the loopback peer and the server's actual local port.
      boolean localSample = mode.equals("collector") && ApiMotionSources.WS_PATH.equals(r.getRequestURI())
          && "GET".equals(r.getMethod()) && "websocket".equalsIgnoreCase(r.getHeader("Upgrade"))
          && "127.0.0.1".equals(r.getRemoteAddr())
          && ("http://127.0.0.1:" + r.getLocalPort()).equals(r.getHeader("Origin"));
      if (!mode.equals("api") && !mode.equals("online-api") && !browse && !localSample && !r.getRequestURI().equals("/health"))
        throw new ApiException(
            404, "route_not_found", "This process only runs " + mode + " workloads.");
      boolean unsafe = !Set.of("GET", "HEAD", "OPTIONS").contains(r.getMethod());
      // A database-only connection has no matching production object store or workers.
      if (browse && unsafe && !("POST".equals(r.getMethod())
          && Set.of("/api/v1/auth/login", "/api/v1/auth/logout").contains(r.getRequestURI())))
        throw new ApiException(403, "online_browse_only", "当前连接线上数据库，仅允许查看业务数据。");
      // Browser writes must come from an explicitly configured origin. Non-browser clients send the
      // same Origin header.
      if (unsafe && !allows(r.getHeader("Origin")))
        throw new ApiException(
            403,
            "origin_denied",
            "A trusted Origin header is required for state-changing requests.");
      boolean binary = r.getRequestURI().matches(".*/(model|image|media)-assets");
      boolean engineeringUpload = r.getMethod().equals("POST")
          && r.getRequestURI().matches("/api/v1/projects/[^/]+/engineering-imports");
      boolean plantUpload = r.getMethod().equals("POST")
          && r.getRequestURI().matches("/api/v1/plant-projects(?:/[^/]+/versions)?");
      boolean plantModel = r.getMethod().equals("PUT")
          && r.getRequestURI().matches("/api/v1/plant-worker/[^/]+/frames/[^/]+");
      boolean plantManifest = r.getMethod().equals("POST")
          && r.getRequestURI().matches("/api/v1/plant-worker/[^/]+/complete");
      boolean plantLive = r.getMethod().equals("POST")
          && r.getRequestURI().matches("/api/v1/plant-worker/[^/]+/live");
      boolean projectImport = "POST".equals(r.getMethod()) && "/api/v1/projects/import".equals(r.getRequestURI());
      long limit = projectImport ? 80L * 1024 * 1024 + 4096
          : plantLive ? PlantLive.MAX_BYTES
          : plantModel ? PlantFiles.FRAME_LIMIT
          : (engineeringUpload || plantUpload) ? 101L * 1024 * 1024
          : plantManifest ? 16L * 1024 * 1024
          : binary ? 100L * 1024 * 1024 : 2L * 1024 * 1024;
      if (r.getContentLengthLong() > limit)
        throw new ApiException(
            413, "request_too_large", "Request exceeds the endpoint body budget.");
      if (unsafe && r.getContentLengthLong() < 0 && r.getHeader("Transfer-Encoding") != null)
        throw new ApiException(411, "length_required", "Content-Length is required.");
      chain.doFilter(r, s);
    } catch (ApiException e) {
      if (s.isCommitted()) throw e;
      s.setStatus(e.status);
      s.setContentType("application/json");
      s.setCharacterEncoding("UTF-8");
      s.getWriter()
          .write(Json.obj("error", e.code, "message", e.getMessage(), "requestId", id).toString());
    } catch (RuntimeException | IOException | ServletException e) {
      failed = true;
      throw e;
    } finally {
      try {
        if (auditTrail != null && !mode.equals("online-browse"))
          auditTrail.finish(r, failed ? 500 : s.getStatus(), id, (System.nanoTime()-start)/1_000_000);
      } catch (RuntimeException e) {
        log.error("audit_persistence_failed requestId={}",id,e);
      }
      log.info(
          "http method={} path={} status={} durationMs={}",
          r.getMethod(),
          r.getRequestURI(),
          s.getStatus(),
          (System.nanoTime() - start) / 1_000_000);
      MDC.remove("requestId");
    }
  }
}

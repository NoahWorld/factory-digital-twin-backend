package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/** Server-side client for the Kingdom workbench authorization code and entitlement endpoints. */
@Service
class WorkbenchOAuth {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(WorkbenchOAuth.class);
  final URI issuer, internal, publicBase;
  final String clientId;
  private final String secret;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

  WorkbenchOAuth(Environment env) {
    String url = env.getProperty("TWIN_WORKBENCH_URL", "").strip();
    String backChannel = env.getProperty("TWIN_WORKBENCH_INTERNAL_URL", "").strip();
    clientId = env.getProperty("TWIN_WORKBENCH_CLIENT_ID", "").strip();
    secret = env.getProperty("TWIN_WORKBENCH_CLIENT_SECRET", "");
    if (url.isEmpty() && clientId.isEmpty() && secret.isEmpty() && backChannel.isEmpty()) {
      issuer = internal = publicBase = null;
      return;
    }
    if (clientId.isEmpty() || secret.isBlank())
      throw new IllegalStateException("Workbench SSO requires a client ID and secret.");
    issuer = base(url, "TWIN_WORKBENCH_URL");
    internal = backChannel.isEmpty() ? issuer : base(backChannel, "TWIN_WORKBENCH_INTERNAL_URL");
    publicBase = base(env.getProperty("TWIN_PUBLIC_URL", ""), "TWIN_PUBLIC_URL");
  }

  private static URI base(String url, String setting) {
    URI uri = URI.create(url.endsWith("/") ? url : url + "/").normalize();
    if (uri.getHost() == null || !Set.of("https", "http").contains(uri.getScheme())
        || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getFragment() != null)
      throw new IllegalStateException("Invalid HTTP(S) base URL in " + setting);
    return uri;
  }

  void requireEnabled() {
    if (issuer == null) throw new ApiException(503, "workbench_unconfigured", "3D 平台尚未配置工作台单点登录。");
  }

  String callback() {
    return publicBase.resolve("api/v1/auth/workbench/callback").toASCIIString();
  }

  private static String form(Map<String,String> values) {
    return values.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
        + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
  }

  String authorize(String state) {
    return issuer.resolve("oauth2/authorize") + "?" + form(Map.of("response_type", "code",
        "client_id", clientId, "redirect_uri", callback(), "state", state));
  }

  private HttpRequest.Builder endpoint(String path) {
    return HttpRequest.newBuilder(internal.resolve("oauth2/" + path)).timeout(Duration.ofSeconds(6))
        .header("Accept", "application/json");
  }

  private JsonNode request(HttpRequest request, String operation) {
    try {
      var result = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (result.statusCode() != 200) {
        if (operation.equals("token") && result.statusCode() == 401) {
          JsonNode failure = Json.M.readTree(result.body());
          if (failure != null && "invalid_grant".equals(failure.path("error").asText()))
            throw new ApiException(401, "invalid_workbench_code", "授权码已失效，请重新从工作台进入。");
        }
        throw new ApiException(502, "workbench_" + operation + "_failed",
            "工作台 " + operation + " 接口返回 HTTP " + result.statusCode() + "。");
      }
      JsonNode data = Json.M.readTree(result.body());
      if (data == null || !data.isObject()) throw invalidResponse(operation);
      return data;
    } catch (IOException e) {
      log.warn("Workbench {} failed ({})", operation, e.getClass().getSimpleName());
      throw new ApiException(502, "workbench_" + operation + "_unavailable", "工作台 " + operation + " 请求失败。");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ApiException(503, "workbench_interrupted", "工作台请求已中断，请重试。");
    }
  }

  private static ApiException invalidResponse(String op) {
    return new ApiException(502, "invalid_workbench_" + op, "工作台 " + op + " 返回的数据不完整。");
  }

  private JsonNode post(String operation, Map<String,String> values) {
    var fields = new HashMap<>(values);
    fields.put("client_id", clientId);
    fields.put("client_secret", secret);
    fields.put("redirect_uri", callback());
    return request(endpoint(operation).header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(form(fields))).build(), operation);
  }

  String exchange(String code) {
    var tokens = post("token", Map.of("grant_type", "authorization_code", "code", code));
    String token = tokens.path("access_token").asText("");
    if (!"Bearer".equalsIgnoreCase(tokens.path("token_type").asText())
        || !token.matches("[A-Za-z0-9._~+/=-]{1,4096}")) throw invalidResponse("token");
    var identity = request(endpoint("userinfo").header("Authorization", "Bearer " + token).GET().build(), "userinfo");
    String subject = identity.path("sub").textValue();
    if (subject == null || subject.isBlank() || subject.length() > 256) throw invalidResponse("userinfo");
    if (!entitled(subject)) throw new ApiException(403, "workbench_access_denied", "当前工作台账号没有 3D 平台权限。");
    return subject;
  }

  boolean entitled(String subject) {
    var active = post("entitlement", Map.of("sub", subject)).path("active");
    if (!active.isBoolean()) throw invalidResponse("entitlement");
    return active.booleanValue();
  }
}

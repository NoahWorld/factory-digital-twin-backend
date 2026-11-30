package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletResponse;

class WorkbenchLoginTest {
  final MockEnvironment config = new MockEnvironment()
      .withProperty("TWIN_WORKBENCH_URL", "https://portal.example/workbench/")
      .withProperty("TWIN_PUBLIC_URL", "https://portal.example/dtwin/")
      .withProperty("TWIN_WORKBENCH_CLIENT_ID", "test-3d")
      .withProperty("TWIN_WORKBENCH_CLIENT_SECRET", "test-instance-secret");

  @Test void stateIsBrowserBoundAndConsumedBeforeProcessingTheCode() throws Exception {
    var auth = mock(Auth.class);
    var oauth = spy(new WorkbenchOAuth(config));
    var redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked") ValueOperations<String,String> values = mock(ValueOperations.class);
    when(redis.opsForValue()).thenReturn(values);
    var login = new WorkbenchLogin(auth, oauth, redis);
    var res = new MockHttpServletResponse();
    login.login(res);
    assertEquals(302, res.getStatus());
    URI redirect = URI.create(res.getHeader("Location"));
    assertEquals("https://portal.example/workbench/oauth2/authorize", redirect.toString().split("[?]")[0]);
    var fields = new HashMap<String,String>();
    for (String part : redirect.getRawQuery().split("&")) {
      String[] entry = part.split("=",2);
      fields.put(entry[0], URLDecoder.decode(entry[1], StandardCharsets.UTF_8));
    }
    assertEquals("https://portal.example/dtwin/api/v1/auth/workbench/callback", fields.get("redirect_uri"));
    assertEquals("test-3d", fields.get("client_id"));
    assertEquals("code", fields.get("response_type"));
    assertFalse(fields.containsKey("client_secret"));
    String state = fields.get("state"), nonce = res.getCookie("factory_twin_workbench_state").getValue();
    assertEquals(Auth.hash(nonce), state);
    assertTrue(res.getCookie("factory_twin_workbench_state").isHttpOnly());
    verify(values).set(endsWith(":" + state), eq("pending"), eq(Duration.ofMinutes(5)));
    var wrongBrowser = assertThrows(ApiException.class, () -> login.callback(state,"a-code","",Auth.randomToken(),res));
    assertEquals("invalid_workbench_state", wrongBrowser.code);
    verify(values,never()).getAndDelete(anyString());

    when(values.getAndDelete(endsWith(":" + state))).thenReturn("pending", (String)null);
    var denied = assertThrows(ApiException.class, () -> login.callback(state,"","access_denied",nonce,res));
    assertEquals(403, denied.status);
    var replay = assertThrows(ApiException.class, () -> login.callback(state,"a-code","",nonce,res));
    assertEquals("invalid_workbench_state", replay.code);
    verify(oauth,never()).exchange(anyString());
    verifyNoInteractions(auth);
  }

  @Test void incompleteRegistrationFailsAndAnUnconfiguredInstanceKeepsSsoDisabled() {
    var disabled = new WorkbenchOAuth(new MockEnvironment());
    assertEquals("workbench_unconfigured", assertThrows(ApiException.class, disabled::requireEnabled).code);
    config.setProperty("TWIN_WORKBENCH_CLIENT_SECRET", "");
    assertThrows(IllegalStateException.class, () -> new WorkbenchOAuth(config));
  }
}

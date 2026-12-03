package br.furb.ticketpro.auth.modules.session;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import br.furb.ticketpro.auth.platform.web.ApiExceptionHandler;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** RFC 0002 §5.1: refresh and logout over HTTP. */
@WebMvcTest(controllers = SessionController.class)
@Import(ApiExceptionHandler.class)
class SessionEndpointsTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private SessionService sessions;

  private static final String USER = "0193a6f0-1111-7000-8000-000000000001";
  private static final String JTI = "0193a6f0-8888-7000-8000-000000000008";

  private static String bearer(String sub) {
    Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
    String claims = "{\"sub\":\"" + sub + "\",\"jti\":\"" + JTI + "\",\"exp\":1795000000}";
    return "Bearer "
        + b64.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8))
        + "."
        + b64.encodeToString(claims.getBytes(StandardCharsets.UTF_8))
        + ".sig";
  }

  @Test
  void refreshReturnsANewPair() throws Exception {
    when(sessions.refresh(eq("old"), anyString())).thenReturn(new LoginResult("a", "r", 900));
    mvc.perform(
            post("/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"old\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.accessToken").value("a"))
        .andExpect(jsonPath("$.refreshToken").value("r"))
        .andExpect(jsonPath("$.expiresIn").value(900));
  }

  @Test
  void invalidOrMissingRefreshIs401Generic() throws Exception {
    when(sessions.refresh(eq("reused"), anyString()))
        .thenThrow(new InvalidTokenException("refresh token reused"));
    mvc.perform(
            post("/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"reused\"}"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
        .andExpect(jsonPath("$.detail").value("invalid token"));
    mvc.perform(post("/auth/refresh").contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void logoutRevokesTheBearerJtiAndTheRefreshFamily() throws Exception {
    mvc.perform(
            post("/auth/logout")
                .header("X-User-Id", USER)
                .header("Authorization", bearer(USER))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"rt\"}"))
        .andExpect(status().isNoContent());
    verify(sessions)
        .logout(
            eq(UUID.fromString(USER)),
            eq(UUID.fromString(JTI)),
            eq(Instant.ofEpochSecond(1795000000)),
            eq("rt"),
            anyString());
  }

  @Test
  void logoutWithoutBodyRevokesOnlyTheAccessToken() throws Exception {
    mvc.perform(
            post("/auth/logout").header("X-User-Id", USER).header("Authorization", bearer(USER)))
        .andExpect(status().isNoContent());
    verify(sessions).logout(any(), any(), any(), isNull(), anyString());
  }

  @Test
  void logoutWithAnotherUsersTokenOrNoIdentityIs401() throws Exception {
    mvc.perform(
            post("/auth/logout")
                .header("X-User-Id", USER)
                .header("Authorization", bearer("0193a6f0-2222-7000-8000-000000000002")))
        .andExpect(status().isUnauthorized());
    mvc.perform(post("/auth/logout").header("Authorization", bearer(USER)))
        .andExpect(status().isUnauthorized());
    mvc.perform(post("/auth/logout").header("X-User-Id", USER))
        .andExpect(status().isUnauthorized());
    verify(sessions, never()).logout(any(), any(), any(), any(), any());
  }
}

package br.furb.ticketpro.auth.modules.session;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * POST /auth/refresh (public) and POST /auth/logout (authenticated) — RFC 0002 §5.1. The gateway
 * already verified the bearer's signature, expiry and revocation before forwarding a logout; here
 * only its claims are read, and its subject must match the injected X-User-Id.
 */
@RestController
public class SessionController {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final SessionService sessions;

  public SessionController(SessionService sessions) {
    this.sessions = sessions;
  }

  public record RefreshRequest(String refreshToken) {}

  public record LogoutRequest(String refreshToken) {}

  @PostMapping("/auth/refresh")
  public LoginResult refresh(
      @RequestBody RefreshRequest body,
      @RequestHeader(value = "X-Correlation-Id", required = false) String correlationId) {
    if (body.refreshToken() == null || body.refreshToken().isBlank()) {
      throw new InvalidTokenException("refresh token missing");
    }
    return sessions.refresh(body.refreshToken().trim(), correlation(correlationId));
  }

  @PostMapping("/auth/logout")
  public ResponseEntity<Void> logout(
      @RequestHeader(value = "X-User-Id", required = false) String userId,
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @RequestHeader(value = "X-Correlation-Id", required = false) String correlationId,
      @RequestBody(required = false) LogoutRequest body) {
    UUID user = uuid(userId);
    JsonNode claims = claims(authorization);
    if (!user.toString().equals(claims.path("sub").asString(""))) {
      throw new InvalidTokenException("token subject does not match X-User-Id");
    }
    UUID jti = uuid(claims.path("jti").asString(""));
    long exp = claims.path("exp").asLong(0);
    if (exp <= 0) {
      throw new InvalidTokenException("token without exp");
    }
    String refresh =
        body == null || body.refreshToken() == null || body.refreshToken().isBlank()
            ? null
            : body.refreshToken().trim();
    sessions.logout(user, jti, Instant.ofEpochSecond(exp), refresh, correlation(correlationId));
    return ResponseEntity.noContent().build();
  }

  private static JsonNode claims(String authorization) {
    if (authorization == null || !authorization.startsWith("Bearer ")) {
      throw new InvalidTokenException("missing bearer token");
    }
    String[] parts = authorization.substring("Bearer ".length()).trim().split("\\.");
    if (parts.length != 3) {
      throw new InvalidTokenException("malformed bearer token");
    }
    try {
      return JSON.readTree(
          new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
    } catch (RuntimeException e) {
      throw new InvalidTokenException("malformed bearer token");
    }
  }

  private static UUID uuid(String value) {
    try {
      return UUID.fromString(value == null ? "" : value.trim());
    } catch (IllegalArgumentException e) {
      throw new InvalidTokenException("missing or invalid identity");
    }
  }

  private static String correlation(String header) {
    try {
      return UUID.fromString(header == null ? "" : header.trim()).toString();
    } catch (IllegalArgumentException e) {
      return UUID.randomUUID().toString();
    }
  }
}

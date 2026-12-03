package br.furb.ticketpro.auth.modules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import br.furb.ticketpro.auth.modules.compensation.UserCreationFailedHandler;
import br.furb.ticketpro.auth.modules.keys.JwtIssuer;
import br.furb.ticketpro.auth.modules.keys.SigningKey;
import br.furb.ticketpro.auth.modules.registration.PasswordHasher;
import br.furb.ticketpro.auth.modules.registration.RegistrationService;
import br.furb.ticketpro.auth.modules.session.InvalidTokenException;
import br.furb.ticketpro.auth.modules.session.LoginResult;
import br.furb.ticketpro.auth.modules.session.LoginService;
import br.furb.ticketpro.auth.modules.session.SessionService;
import br.furb.ticketpro.auth.platform.envelope.ContractValidator;
import br.furb.ticketpro.auth.platform.envelope.Envelope;
import br.furb.ticketpro.auth.support.Migrations;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Refresh rotation, reuse detection, logout and the UserCreationFailed compensation (RFC 0002). */
class SessionLifecycleIT {

  private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:ticketpro-auth";
  private static final String CORRELATION = "c0a8012e-5f7d-4a8e-9b1c-2d3e4f5a6b7c";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final PasswordHasher HASHER = new PasswordHasher(19456, 2, 1);
  private static PostgreSQLContainer pg;
  private static PGSimpleDataSource db;
  private static JwtIssuer issuer;

  @BeforeAll
  static void start() throws Exception {
    pg = new PostgreSQLContainer("postgres:16-alpine");
    pg.start();
    db = new PGSimpleDataSource();
    db.setUrl(pg.getJdbcUrl());
    db.setUser(pg.getUsername());
    db.setPassword(pg.getPassword());
    Migrations.apply(db);
    SigningKey key =
        SigningKey.fromPem(
            "it-kid", Files.readString(Path.of("src/test/resources/keys/test-rsa-pkcs1.pem")));
    issuer = new JwtIssuer(() -> key, "ticketpro-auth", "ticketpro-api", 900, Clock.systemUTC());
  }

  @AfterAll
  static void stop() {
    pg.stop();
  }

  private static SessionService sessions() {
    // The container user owns the tables (bypasses RLS); the app role is exercised in compose.
    return new SessionService(db, db, issuer, 604800, TOPIC, Clock.systemUTC());
  }

  private static LoginResult registerAndLogin(String email) {
    new RegistrationService(db, HASHER, TOPIC)
        .register(email, "correct horse", "Teste", CORRELATION);
    return new LoginService(db, HASHER, issuer, 604800, Clock.systemUTC())
        .login(email, "correct horse");
  }

  private static JsonNode claims(String jwt) {
    return JSON.readTree(
        new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8));
  }

  private static List<JsonNode> revoked(String userId) throws Exception {
    List<JsonNode> out = new ArrayList<>();
    try (Connection c = db.getConnection();
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT message_id, payload::text FROM outbox WHERE type = 'TokenRevoked'"
                    + " AND payload->>'userId' = ? ORDER BY occurred_at")) {
      ps.setString(1, userId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String payload = rs.getString(2);
          new ContractValidator(Path.of("contracts"))
              .validate(
                  "{\"messageId\":\""
                      + rs.getString(1)
                      + "\",\"correlationId\":\""
                      + CORRELATION
                      + "\",\"type\":\"TokenRevoked\",\"version\":1,"
                      + "\"occurredAt\":\"2026-11-20T18:30:12.345Z\",\"payload\":"
                      + payload
                      + "}");
          out.add(JSON.readTree(payload));
        }
      }
    }
    return out;
  }

  @Test
  void refreshRotatesAndTheOldTokenStopsWorking() throws Exception {
    LoginResult first = registerAndLogin("rot@exemplo.com");
    LoginResult second = sessions().refresh(first.refreshToken(), CORRELATION);
    assertThat(second.refreshToken()).isNotEqualTo(first.refreshToken());
    assertThat(claims(second.accessToken()).path("sub").asString())
        .isEqualTo(claims(first.accessToken()).path("sub").asString());
    LoginResult third = sessions().refresh(second.refreshToken(), CORRELATION);
    assertThat(third.accessToken()).isNotBlank();
  }

  @Test
  void reusingARefreshTokenRevokesTheWholeFamilyAndItsAccessTokens() throws Exception {
    LoginResult first = registerAndLogin("reuse@exemplo.com");
    String userId = claims(first.accessToken()).path("sub").asString();
    LoginResult second = sessions().refresh(first.refreshToken(), CORRELATION);

    assertThatThrownBy(() -> sessions().refresh(first.refreshToken(), CORRELATION))
        .isInstanceOf(InvalidTokenException.class);
    // The legitimate successor is revoked too: the attacker and the user must log in again.
    assertThatThrownBy(() -> sessions().refresh(second.refreshToken(), CORRELATION))
        .isInstanceOf(InvalidTokenException.class);
    assertThat(revoked(userId))
        .extracting(p -> p.path("reason").asString())
        .containsOnly("REFRESH_REUSE")
        .hasSize(2);
    assertThat(revoked(userId))
        .extracting(p -> p.path("jti").asString())
        .containsExactlyInAnyOrder(
            claims(first.accessToken()).path("jti").asString(),
            claims(second.accessToken()).path("jti").asString());
  }

  @Test
  void unknownRefreshTokenIsRejected() {
    assertThatThrownBy(() -> sessions().refresh("does-not-exist", CORRELATION))
        .isInstanceOf(InvalidTokenException.class);
  }

  @Test
  void logoutPublishesTokenRevokedAndRevokesTheRefreshFamily() throws Exception {
    LoginResult login = registerAndLogin("out@exemplo.com");
    JsonNode c = claims(login.accessToken());
    UUID userId = UUID.fromString(c.path("sub").asString());
    sessions()
        .logout(
            userId,
            UUID.fromString(c.path("jti").asString()),
            Instant.ofEpochSecond(c.path("exp").asLong()),
            login.refreshToken(),
            CORRELATION);

    List<JsonNode> events = revoked(userId.toString());
    assertThat(events).hasSize(1);
    assertThat(events.getFirst().path("reason").asString()).isEqualTo("LOGOUT");
    assertThat(events.getFirst().path("jti").asString()).isEqualTo(c.path("jti").asString());
    assertThatThrownBy(() -> sessions().refresh(login.refreshToken(), CORRELATION))
        .isInstanceOf(InvalidTokenException.class);
  }

  @Test
  void userCreationFailedDeletesTheCredentialAndRevokesItsTokens() throws Exception {
    LoginResult login = registerAndLogin("gone@exemplo.com");
    String userId = claims(login.accessToken()).path("sub").asString();
    UserCreationFailedHandler handler = new UserCreationFailedHandler(TOPIC);
    Envelope event =
        Envelope.create(
            CORRELATION,
            "UserCreationFailed",
            1,
            Map.of("userId", userId, "reason", "INVALID_PROFILE_DATA"));
    try (Connection c = db.getConnection()) {
      c.setAutoCommit(false);
      handler.handle(event, c);
      handler.handle(event, c); // already gone: no-op
      c.commit();
    }

    assertThat(revoked(userId))
        .extracting(p -> p.path("reason").asString())
        .containsExactly("ACCOUNT_REMOVED");
    try (Connection c = db.getConnection();
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT (SELECT count(*) FROM credentials WHERE user_id = ?::uuid),"
                    + " (SELECT count(*) FROM refresh_tokens WHERE user_id = ?::uuid)")) {
      ps.setString(1, userId);
      ps.setString(2, userId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        assertThat(rs.getInt(1)).isZero();
        assertThat(rs.getInt(2)).isZero();
      }
    }
    assertThatThrownBy(() -> sessions().refresh(login.refreshToken(), CORRELATION))
        .isInstanceOf(InvalidTokenException.class);
  }
}

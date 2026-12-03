package br.furb.ticketpro.auth.modules.session;

import br.furb.ticketpro.auth.modules.keys.IssuedToken;
import br.furb.ticketpro.auth.modules.keys.JwtIssuer;
import br.furb.ticketpro.auth.platform.envelope.Envelope;
import br.furb.ticketpro.auth.platform.outbox.OutboxWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

/**
 * Token persistence shared by login, refresh, logout and the registration compensation (RFC 0002
 * §5.3): refresh tokens stored only as SHA-256, the jti of each access token kept while valid so it
 * can be revoked, and TokenRevoked enqueued in the caller's transaction.
 */
public final class Tokens {

  private static final SecureRandom RANDOM = new SecureRandom();

  private Tokens() {}

  /** Issues an access token and a refresh token of {@code familyId}, both recorded in {@code c}. */
  public static LoginResult issuePair(
      Connection c,
      JwtIssuer issuer,
      UUID userId,
      String email,
      UUID familyId,
      Instant refreshExpiresAt)
      throws SQLException {
    IssuedToken access = issuer.issue(userId.toString(), email);
    String refresh = newRefreshToken();
    try (PreparedStatement ps =
        c.prepareStatement(
            "INSERT INTO refresh_tokens (id, user_id, family_id, token_hash, expires_at) VALUES (?, ?, ?, ?, ?)")) {
      ps.setObject(1, UUID.randomUUID());
      ps.setObject(2, userId);
      ps.setObject(3, familyId);
      ps.setString(4, sha256(refresh));
      ps.setTimestamp(5, Timestamp.from(refreshExpiresAt));
      ps.executeUpdate();
    }
    try (PreparedStatement ps =
        c.prepareStatement(
            "INSERT INTO issued_access_tokens (jti, user_id, family_id, expires_at)"
                + " VALUES (?, ?, ?, now() + make_interval(secs => ?))")) {
      ps.setObject(1, UUID.fromString(access.jti()));
      ps.setObject(2, userId);
      ps.setObject(3, familyId);
      ps.setLong(4, access.expiresIn());
      ps.executeUpdate();
    }
    return new LoginResult(access.value(), refresh, access.expiresIn());
  }

  /**
   * Enqueues TokenRevoked for every still-valid access token matching {@code column = value}
   * ({@code user_id} or {@code family_id}) and forgets them. @return how many were revoked
   */
  public static int revokeIssued(
      Connection c, String topicArn, String correlationId, String column, UUID value, String reason)
      throws SQLException {
    if (!column.equals("user_id") && !column.equals("family_id")) {
      throw new IllegalArgumentException("column must be user_id or family_id");
    }
    int count = 0;
    try (PreparedStatement ps =
        c.prepareStatement(
            "DELETE FROM issued_access_tokens WHERE "
                + column
                + " = ? RETURNING jti, user_id, expires_at, expires_at > now()")) {
      ps.setObject(1, value);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (rs.getBoolean(4)) {
            enqueueRevoked(
                c,
                topicArn,
                correlationId,
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getTimestamp(3).toInstant(),
                reason);
            count++;
          }
        }
      }
    }
    return count;
  }

  /** TokenRevoked v1 (contracts/events/TokenRevoked) in the outbox. */
  public static void enqueueRevoked(
      Connection c,
      String topicArn,
      String correlationId,
      UUID jti,
      UUID userId,
      Instant expiresAt,
      String reason)
      throws SQLException {
    OutboxWriter.enqueue(
        c,
        topicArn,
        Envelope.create(
            correlationId,
            "TokenRevoked",
            1,
            Map.of(
                "jti", jti.toString(),
                "userId", userId.toString(),
                "expiresAt", expiresAt.toString(),
                "reason", reason)));
  }

  /** 256 random bits, base64url (RFC 0002 §5.3). */
  static String newRefreshToken() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  public static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}

package br.furb.ticketpro.auth.modules.session;

import br.furb.ticketpro.auth.modules.keys.JwtIssuer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Refresh with rotation and reuse detection, and logout (RFC 0002 §5.1, §5.3). Refresh runs on the
 * worker role (the caller has no valid access token); logout runs on the app role under RLS.
 */
public class SessionService {

  private static final Logger log = LoggerFactory.getLogger(SessionService.class);

  private final DataSource app;
  private final DataSource worker;
  private final JwtIssuer issuer;
  private final long refreshTtlSeconds;
  private final String topicArn;
  private final Clock clock;

  public SessionService(
      DataSource app,
      DataSource worker,
      JwtIssuer issuer,
      long refreshTtlSeconds,
      String topicArn,
      Clock clock) {
    this.app = app;
    this.worker = worker;
    this.issuer = issuer;
    this.refreshTtlSeconds = refreshTtlSeconds;
    this.topicArn = topicArn;
    this.clock = clock;
  }

  private record Row(
      UUID id,
      UUID userId,
      UUID familyId,
      String email,
      Instant expiresAt,
      boolean used,
      boolean revoked) {}

  /**
   * Swaps a refresh token for a new pair of the same family. A token already used means it leaked:
   * the whole family is revoked, TokenRevoked(REFRESH_REUSE) is published for its access tokens,
   * and the call fails with 401.
   */
  public LoginResult refresh(String refreshToken, String correlationId) {
    try (Connection c = worker.getConnection()) {
      c.setAutoCommit(false);
      try {
        Row row = lock(c, Tokens.sha256(refreshToken));
        if (row == null || row.revoked() || !row.expiresAt().isAfter(clock.instant())) {
          throw new InvalidTokenException("refresh token unknown, revoked or expired");
        }
        if (row.used()) {
          revokeFamily(c, row.familyId());
          int revoked =
              Tokens.revokeIssued(
                  c, topicArn, correlationId, "family_id", row.familyId(), "REFRESH_REUSE");
          c.commit();
          log.atWarn()
              .addKeyValue("userId", row.userId())
              .addKeyValue("familyId", row.familyId())
              .addKeyValue("revokedAccessTokens", revoked)
              .log("refresh_token_reused");
          throw new InvalidTokenException("refresh token reused");
        }
        markUsed(c, row.id());
        LoginResult result =
            Tokens.issuePair(
                c,
                issuer,
                row.userId(),
                row.email(),
                row.familyId(),
                clock.instant().plusSeconds(refreshTtlSeconds));
        c.commit();
        return result;
      } catch (SQLException | RuntimeException e) {
        c.rollback(); // no-op after the reuse commit
        throw e;
      }
    } catch (SQLException e) {
      throw new IllegalStateException("refresh failed", e);
    }
  }

  /**
   * Revokes the current access token (TokenRevoked LOGOUT, so the gateway refuses it at once) and,
   * when given, the family of the refresh token. Idempotent: a repeated logout publishes again,
   * which the gateway treats as the same blacklist entry.
   */
  public void logout(
      UUID userId, UUID jti, Instant accessExpiresAt, String refreshToken, String correlationId) {
    try (Connection c = app.getConnection()) {
      c.setAutoCommit(false);
      try {
        try (PreparedStatement ps =
            c.prepareStatement("SELECT set_config('app.user_id', ?, true)")) {
          ps.setString(1, userId.toString());
          ps.execute();
        }
        if (refreshToken != null) {
          try (PreparedStatement ps =
              c.prepareStatement(
                  "UPDATE refresh_tokens SET revoked_at = now() WHERE revoked_at IS NULL AND family_id ="
                      + " (SELECT family_id FROM refresh_tokens WHERE token_hash = ?)")) {
            ps.setString(1, Tokens.sha256(refreshToken));
            ps.executeUpdate();
          }
        }
        try (PreparedStatement ps =
            c.prepareStatement("DELETE FROM issued_access_tokens WHERE jti = ?")) {
          ps.setObject(1, jti);
          ps.executeUpdate();
        }
        Tokens.enqueueRevoked(c, topicArn, correlationId, jti, userId, accessExpiresAt, "LOGOUT");
        c.commit();
      } catch (SQLException | RuntimeException e) {
        c.rollback();
        throw e;
      }
    } catch (SQLException e) {
      throw new IllegalStateException("logout failed", e);
    }
  }

  private static Row lock(Connection c, String hash) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT r.id, r.user_id, r.family_id, cr.email, r.expires_at,"
                + " r.used_at IS NOT NULL, r.revoked_at IS NOT NULL"
                + " FROM refresh_tokens r JOIN credentials cr ON cr.user_id = r.user_id"
                + " WHERE r.token_hash = ? FOR UPDATE OF r")) {
      ps.setString(1, hash);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new Row(
            rs.getObject(1, UUID.class),
            rs.getObject(2, UUID.class),
            rs.getObject(3, UUID.class),
            rs.getString(4),
            rs.getTimestamp(5).toInstant(),
            rs.getBoolean(6),
            rs.getBoolean(7));
      }
    }
  }

  private static void markUsed(Connection c, UUID id) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("UPDATE refresh_tokens SET used_at = now() WHERE id = ?")) {
      ps.setObject(1, id);
      ps.executeUpdate();
    }
  }

  private static void revokeFamily(Connection c, UUID familyId) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "UPDATE refresh_tokens SET revoked_at = now() WHERE family_id = ? AND revoked_at IS NULL")) {
      ps.setObject(1, familyId);
      ps.executeUpdate();
    }
  }
}

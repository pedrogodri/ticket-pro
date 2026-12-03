package br.furb.ticketpro.auth.modules.session;

import br.furb.ticketpro.auth.modules.keys.JwtIssuer;
import br.furb.ticketpro.auth.modules.registration.PasswordHasher;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Locale;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Verifies credentials and issues an access token + a refresh token (RFC 0002 §5.1–5.3). The
 * refresh token starts a new family and is stored only as its SHA-256 hash. Runs on the worker role
 * (no user context yet).
 */
public class LoginService {

  private final DataSource worker;
  private final PasswordHasher hasher;
  private final JwtIssuer issuer;
  private final long refreshTtlSeconds;
  private final Clock clock;
  // Verified when the e-mail does not exist, so both failures cost the same time.
  private final String dummyHash;

  public LoginService(
      DataSource worker,
      PasswordHasher hasher,
      JwtIssuer issuer,
      long refreshTtlSeconds,
      Clock clock) {
    this.worker = worker;
    this.hasher = hasher;
    this.issuer = issuer;
    this.refreshTtlSeconds = refreshTtlSeconds;
    this.clock = clock;
    this.dummyHash = hasher.hash(UUID.randomUUID().toString());
  }

  public LoginResult login(String email, String password) {
    try (Connection c = worker.getConnection()) {
      UUID userId = null;
      String hash = dummyHash;
      String storedEmail = null;
      try (PreparedStatement ps =
          c.prepareStatement(
              "SELECT user_id, password_hash, email FROM credentials WHERE email = ? AND status = 'ACTIVE'")) {
        ps.setString(1, email.toLowerCase(Locale.ROOT));
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            userId = rs.getObject(1, UUID.class);
            hash = rs.getString(2);
            storedEmail = rs.getString(3);
          }
        }
      }
      boolean ok = hasher.matches(password, hash);
      if (userId == null || !ok) {
        throw new InvalidCredentialsException();
      }
      c.setAutoCommit(false);
      try {
        LoginResult result =
            Tokens.issuePair(
                c,
                issuer,
                userId,
                storedEmail,
                UUID.randomUUID(),
                clock.instant().plusSeconds(refreshTtlSeconds));
        c.commit();
        return result;
      } catch (SQLException | RuntimeException e) {
        c.rollback();
        throw e;
      }
    } catch (SQLException e) {
      throw new IllegalStateException("login failed", e);
    }
  }

  /** Kept for callers and tests that hash a refresh token. */
  public static String sha256(String value) {
    return Tokens.sha256(value);
  }
}

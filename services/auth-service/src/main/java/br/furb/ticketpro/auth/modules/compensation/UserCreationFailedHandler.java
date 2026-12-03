package br.furb.ticketpro.auth.modules.compensation;

import br.furb.ticketpro.auth.modules.session.Tokens;
import br.furb.ticketpro.auth.platform.envelope.Envelope;
import br.furb.ticketpro.auth.platform.envelope.PoisonMessageException;
import br.furb.ticketpro.auth.platform.messaging.MessageHandler;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Compensates a registration whose profile could not be created (arquitetura §5, RFC 0002 §7):
 * publishes TokenRevoked(ACCOUNT_REMOVED) for access tokens still valid and deletes the credential
 * (its refresh tokens go with it, ON DELETE CASCADE). A credential already gone is a no-op.
 */
public final class UserCreationFailedHandler implements MessageHandler {

  private static final Logger log = LoggerFactory.getLogger(UserCreationFailedHandler.class);
  private final String topicArn;

  public UserCreationFailedHandler(String topicArn) {
    this.topicArn = topicArn;
  }

  @Override
  public Set<Integer> versions() {
    return Set.of(1);
  }

  @Override
  public void handle(Envelope envelope, Connection c) throws Exception {
    UUID userId;
    try {
      userId = UUID.fromString(envelope.payload().path("userId").asString(""));
    } catch (IllegalArgumentException e) {
      throw new PoisonMessageException("UserCreationFailed without a valid userId");
    }
    int revoked =
        Tokens.revokeIssued(
            c, topicArn, envelope.correlationId(), "user_id", userId, "ACCOUNT_REMOVED");
    int deleted;
    try (PreparedStatement ps = c.prepareStatement("DELETE FROM credentials WHERE user_id = ?")) {
      ps.setObject(1, userId);
      deleted = ps.executeUpdate();
    }
    log.atInfo()
        .addKeyValue("userId", userId)
        .addKeyValue("reason", envelope.payload().path("reason").asString(""))
        .addKeyValue("credentialDeleted", deleted == 1)
        .addKeyValue("revokedAccessTokens", revoked)
        .log("registration_compensated");
  }
}

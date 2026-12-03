package br.furb.ticketpro.auth.modules.session;

/** Unknown, expired, revoked or reused refresh token, or a bad bearer on logout: always 401. */
public class InvalidTokenException extends RuntimeException {
  public InvalidTokenException(String reason) {
    super(reason);
  }
}

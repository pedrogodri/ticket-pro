-- jti of every access token issued while it is still valid (RFC 0002 §5.3 and §7): lets refresh
-- reuse and the UserCreationFailed compensation publish TokenRevoked for tokens still in use.
CREATE TABLE issued_access_tokens (
  jti         uuid        PRIMARY KEY,
  user_id     uuid        NOT NULL REFERENCES credentials (user_id) ON DELETE CASCADE,
  family_id   uuid        NOT NULL,
  expires_at  timestamptz NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX issued_access_tokens_user_id_idx ON issued_access_tokens (user_id);
CREATE INDEX issued_access_tokens_family_id_idx ON issued_access_tokens (family_id);

ALTER TABLE issued_access_tokens ENABLE ROW LEVEL SECURITY;
ALTER TABLE issued_access_tokens FORCE ROW LEVEL SECURITY;
CREATE POLICY issued_access_tokens_owner ON issued_access_tokens
  USING (user_id = current_setting('app.user_id', true)::uuid)
  WITH CHECK (user_id = current_setting('app.user_id', true)::uuid);

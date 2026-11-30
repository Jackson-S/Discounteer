-- OAuth (XOAUTH2) mailbox sign-in for providers that no longer accept passwords (Gmail, Outlook.com).
-- For OAuth accounts imap_password_enc holds the encrypted refresh token.

ALTER TABLE mail_accounts
    ADD COLUMN auth_type TEXT NOT NULL DEFAULT 'password' CHECK (auth_type IN ('password', 'oauth_google', 'oauth_microsoft')),
    ADD COLUMN oauth_access_enc BYTEA,
    ADD COLUMN oauth_expires_at TIMESTAMPTZ;

CREATE TABLE oauth_states (
    state          TEXT PRIMARY KEY,
    user_id        BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    provider       TEXT NOT NULL,
    code_verifier  TEXT NOT NULL,
    account_id     BIGINT REFERENCES mail_accounts(id) ON DELETE CASCADE, -- set when reconnecting an existing mailbox
    expires_at     TIMESTAMPTZ NOT NULL
);

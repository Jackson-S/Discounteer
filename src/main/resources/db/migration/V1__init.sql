-- Discounteer schema v1 (PostgreSQL 17)

CREATE TABLE users (
    id                    BIGSERIAL PRIMARY KEY,
    email                 TEXT NOT NULL,
    password_hash         TEXT NOT NULL,
    display_name          TEXT NOT NULL DEFAULT '',
    is_admin              BOOLEAN NOT NULL DEFAULT FALSE,
    timezone              TEXT NOT NULL DEFAULT 'UTC',
    engagement_enabled    BOOLEAN NOT NULL DEFAULT TRUE,   -- default for newly seen senders
    click_probability     REAL NOT NULL DEFAULT 0.5 CHECK (click_probability BETWEEN 0 AND 1),
    auto_confirm          BOOLEAN NOT NULL DEFAULT TRUE,   -- click double opt-in confirmation links
    rescue_spam           BOOLEAN NOT NULL DEFAULT TRUE,
    retention_days        INTEGER NOT NULL DEFAULT 90 CHECK (retention_days >= 0), -- 0 = keep forever
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX users_email_lower_idx ON users (lower(email));

CREATE TABLE sessions (
    token_hash   BYTEA PRIMARY KEY,
    user_id      BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX sessions_user_idx ON sessions (user_id);
CREATE INDEX sessions_expiry_idx ON sessions (expires_at);

CREATE TABLE app_settings (
    key    TEXT PRIMARY KEY,
    value  TEXT NOT NULL
);

CREATE TABLE mail_accounts (
    id                  BIGSERIAL PRIMARY KEY,
    user_id             BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    label               TEXT NOT NULL DEFAULT '',
    imap_host           TEXT NOT NULL,
    imap_port           INTEGER NOT NULL DEFAULT 993,
    imap_security       TEXT NOT NULL DEFAULT 'ssl' CHECK (imap_security IN ('ssl','starttls','none')),
    imap_username       TEXT NOT NULL,
    imap_password_enc   BYTEA NOT NULL,
    inbox_folder        TEXT NOT NULL DEFAULT 'INBOX',
    spam_folder         TEXT,              -- NULL = auto-detect via \Junk / common names
    smtp_host           TEXT,
    smtp_port           INTEGER,
    smtp_security       TEXT CHECK (smtp_security IN ('ssl','starttls','none')),
    smtp_username       TEXT,
    smtp_password_enc   BYTEA,
    smtp_from           TEXT,
    enabled             BOOLEAN NOT NULL DEFAULT TRUE,
    initial_sync_days   INTEGER NOT NULL DEFAULT 14 CHECK (initial_sync_days BETWEEN 0 AND 365),
    last_polled_at      TIMESTAMPTZ,
    last_error          TEXT,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX mail_accounts_user_idx ON mail_accounts (user_id);

CREATE TABLE mail_folder_state (
    account_id   BIGINT NOT NULL REFERENCES mail_accounts(id) ON DELETE CASCADE,
    folder       TEXT NOT NULL,
    uidvalidity  BIGINT NOT NULL,
    last_uid     BIGINT NOT NULL,
    PRIMARY KEY (account_id, folder)
);

CREATE TABLE senders (
    id                  BIGSERIAL PRIMARY KEY,
    user_id             BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    address             TEXT NOT NULL,
    domain              TEXT NOT NULL,
    display_name        TEXT NOT NULL DEFAULT '',
    engagement_enabled  BOOLEAN NOT NULL,
    muted               BOOLEAN NOT NULL DEFAULT FALSE,
    email_count         INTEGER NOT NULL DEFAULT 0,
    first_seen_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, address)
);

CREATE TABLE emails (
    id                  BIGSERIAL PRIMARY KEY,
    user_id             BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    account_id          BIGINT NOT NULL REFERENCES mail_accounts(id) ON DELETE CASCADE,
    sender_id           BIGINT REFERENCES senders(id) ON DELETE SET NULL,
    message_id          TEXT NOT NULL,
    folder              TEXT NOT NULL,
    uid                 BIGINT NOT NULL,
    subject             TEXT NOT NULL DEFAULT '',
    from_address        TEXT NOT NULL DEFAULT '',
    from_name           TEXT NOT NULL DEFAULT '',
    received_at         TIMESTAMPTZ NOT NULL,
    list_id             TEXT,
    list_unsubscribe    TEXT,
    text_body           TEXT,
    html_body           TEXT,
    size_bytes          INTEGER NOT NULL DEFAULT 0,
    is_promotional      BOOLEAN NOT NULL DEFAULT FALSE,
    is_confirmation     BOOLEAN NOT NULL DEFAULT FALSE,
    in_spam             BOOLEAN NOT NULL DEFAULT FALSE,
    rescued_from_spam   BOOLEAN NOT NULL DEFAULT FALSE,
    heuristic_at        TIMESTAMPTZ,
    llm_at              TIMESTAMPTZ,
    llm_attempts        INTEGER NOT NULL DEFAULT 0,
    llm_error           TEXT,
    mark_read_pending   BOOLEAN NOT NULL DEFAULT FALSE,
    is_read             BOOLEAN NOT NULL DEFAULT FALSE,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (account_id, message_id)
);
CREATE INDEX emails_user_received_idx ON emails (user_id, received_at DESC);
CREATE INDEX emails_llm_pending_idx ON emails (received_at DESC) WHERE llm_at IS NULL;
CREATE INDEX emails_mark_read_idx ON emails (account_id) WHERE mark_read_pending;
CREATE INDEX emails_spam_idx ON emails (account_id) WHERE in_spam;

CREATE TABLE deals (
    id                  BIGSERIAL PRIMARY KEY,
    user_id             BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    email_id            BIGINT NOT NULL REFERENCES emails(id) ON DELETE CASCADE,
    sender_id           BIGINT REFERENCES senders(id) ON DELETE SET NULL,
    kind                TEXT NOT NULL CHECK (kind IN ('coupon','percent_off','amount_off','gift_card','free_shipping','bogo','freebie','sale','other')),
    title               TEXT NOT NULL,
    description         TEXT NOT NULL DEFAULT '',
    code                TEXT,
    percent_off         NUMERIC(5,2),
    amount_off          NUMERIC(10,2),
    currency            TEXT,
    url                 TEXT,
    expires_at          TIMESTAMPTZ,
    is_exclusive        BOOLEAN NOT NULL,
    exclusivity_score   INTEGER NOT NULL DEFAULT 0,
    exclusivity_reason  TEXT NOT NULL DEFAULT '',
    confidence          REAL NOT NULL,
    source              TEXT NOT NULL CHECK (source IN ('heuristic','llm')),
    status              TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','used','dismissed')),
    roundup_sent_at     TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX deals_user_created_idx ON deals (user_id, created_at DESC);
CREATE INDEX deals_email_idx ON deals (email_id);
CREATE INDEX deals_roundup_idx ON deals (user_id) WHERE roundup_sent_at IS NULL AND status = 'active';

CREATE TABLE engagement_tasks (
    id            BIGSERIAL PRIMARY KEY,
    user_id       BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    email_id      BIGINT NOT NULL REFERENCES emails(id) ON DELETE CASCADE,
    kind          TEXT NOT NULL CHECK (kind IN ('open','click','confirm')),
    url           TEXT,
    scheduled_at  TIMESTAMPTZ NOT NULL,
    status        TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','done','failed','skipped')),
    attempts      INTEGER NOT NULL DEFAULT 0,
    http_status   INTEGER,
    result        TEXT,
    completed_at  TIMESTAMPTZ
);
CREATE INDEX engagement_due_idx ON engagement_tasks (scheduled_at) WHERE status = 'pending';
CREATE INDEX engagement_email_idx ON engagement_tasks (email_id);

CREATE TABLE roundup_settings (
    user_id          BIGINT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    enabled          BOOLEAN NOT NULL DEFAULT FALSE,
    frequency        TEXT NOT NULL DEFAULT 'daily' CHECK (frequency IN ('hours','daily','weekly','monthly')),
    interval_hours   INTEGER NOT NULL DEFAULT 6 CHECK (interval_hours BETWEEN 1 AND 168),
    hour_of_day      INTEGER NOT NULL DEFAULT 8 CHECK (hour_of_day BETWEEN 0 AND 23),
    day_of_week      INTEGER NOT NULL DEFAULT 1 CHECK (day_of_week BETWEEN 1 AND 7),
    day_of_month     INTEGER NOT NULL DEFAULT 1 CHECK (day_of_month BETWEEN 1 AND 28),
    to_address       TEXT NOT NULL DEFAULT '',
    send_account_id  BIGINT REFERENCES mail_accounts(id) ON DELETE SET NULL,
    exclusive_only   BOOLEAN NOT NULL DEFAULT TRUE,
    min_confidence   REAL NOT NULL DEFAULT 0.5,
    include_expiring BOOLEAN NOT NULL DEFAULT TRUE,
    send_empty       BOOLEAN NOT NULL DEFAULT FALSE,
    last_sent_at     TIMESTAMPTZ,
    next_run_at      TIMESTAMPTZ
);
CREATE INDEX roundup_due_idx ON roundup_settings (next_run_at) WHERE enabled;

CREATE TABLE roundup_log (
    id          BIGSERIAL PRIMARY KEY,
    user_id     BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    sent_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    deal_count  INTEGER NOT NULL,
    status      TEXT NOT NULL,
    error       TEXT
);
CREATE INDEX roundup_log_user_idx ON roundup_log (user_id, sent_at DESC);

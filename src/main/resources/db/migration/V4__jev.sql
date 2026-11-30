-- jev (local CPU decision model) verdicts per deal. jev_at NULL = not yet checked.
ALTER TABLE deals
    ADD COLUMN jev_at TIMESTAMPTZ,
    ADD COLUMN jev_exclusive REAL,
    ADD COLUMN jev_redeemable REAL,
    ADD COLUMN jev_attempts INTEGER NOT NULL DEFAULT 0;
CREATE INDEX deals_jev_pending_idx ON deals (email_id) WHERE jev_at IS NULL;

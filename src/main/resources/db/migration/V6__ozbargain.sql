-- OzBargain RSS: items are fetched once for the whole server; each user keeps "watches" (filters) and
-- gets matches.

CREATE TABLE ozb_items (
    id             BIGINT PRIMARY KEY,            -- OzBargain node id
    title          TEXT NOT NULL,
    link           TEXT NOT NULL,                 -- the OzBargain deal page
    merchant_url   TEXT,
    merchant_host  TEXT,
    store          TEXT,                          -- from "... @ Store" in the title
    price          TEXT,
    summary        TEXT NOT NULL DEFAULT '',
    image          TEXT,
    tags           TEXT NOT NULL DEFAULT '',      -- newline-separated "kind|slug|name" (cat, brand, product, tag, event)
    votes_pos      INTEGER NOT NULL DEFAULT 0,
    votes_neg      INTEGER NOT NULL DEFAULT 0,
    comments       INTEGER NOT NULL DEFAULT 0,
    expires_at     TIMESTAMPTZ,
    published_at   TIMESTAMPTZ NOT NULL,
    author         TEXT,
    first_seen_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ozb_items_published_idx ON ozb_items (published_at DESC);

CREATE TABLE ozb_watches (
    id          BIGSERIAL PRIMARY KEY,
    user_id     BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name        TEXT NOT NULL,
    keywords    TEXT NOT NULL DEFAULT '',   -- one term or phrase per line/comma; any may match
    sites       TEXT NOT NULL DEFAULT '',   -- website domains or store names; any may match
    tags        TEXT NOT NULL DEFAULT '',   -- OzBargain brands/products/tags/categories; any may match
    exclude     TEXT NOT NULL DEFAULT '',   -- none may match
    min_votes   INTEGER NOT NULL DEFAULT 0,
    in_roundup  BOOLEAN NOT NULL DEFAULT TRUE,
    enabled     BOOLEAN NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ozb_watches_user_idx ON ozb_watches (user_id);

CREATE TABLE ozb_matches (
    watch_id         BIGINT NOT NULL REFERENCES ozb_watches(id) ON DELETE CASCADE,
    item_id          BIGINT NOT NULL REFERENCES ozb_items(id) ON DELETE CASCADE,
    user_id          BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    matched_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    status           TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'dismissed')),
    roundup_sent_at  TIMESTAMPTZ,
    PRIMARY KEY (watch_id, item_id)
);
CREATE INDEX ozb_matches_user_idx ON ozb_matches (user_id, matched_at DESC);

ALTER TABLE roundup_settings ADD COLUMN include_ozbargain BOOLEAN NOT NULL DEFAULT TRUE;

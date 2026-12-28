-- Subdriver schema (SQLite)
-- All timestamps are ISO-8601 UTC strings written by the application.

PRAGMA foreign_keys = ON;

-- Age tiers are data so profiles can reference them and the rules stay explicit.
CREATE TABLE IF NOT EXISTS age_policies (
    tier        TEXT PRIMARY KEY,
    rank        INTEGER NOT NULL UNIQUE,
    description TEXT NOT NULL
);

INSERT OR IGNORE INTO age_policies (tier, rank, description) VALUES
    ('EVERYONE',       0, 'Blocks restricted and mature-category content, Shorts, and livestreams.'),
    ('TEEN_13',        1, 'Blocks restricted and mature-category content.'),
    ('MATURE_16',      2, 'Blocks age-restricted content.'),
    ('UNRESTRICTED_18', 3, 'No built-in age blocks; age tier does not block content.');

-- Local Subdriver accounts. ADMIN accounts can sign in to /admin.
CREATE TABLE IF NOT EXISTS accounts (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    username      TEXT NOT NULL UNIQUE COLLATE NOCASE,
    password_hash TEXT NOT NULL,
    role          TEXT NOT NULL DEFAULT 'MEMBER' CHECK (role IN ('ADMIN', 'MEMBER')),
    created_at    TEXT NOT NULL,
    updated_at    TEXT NOT NULL
);

-- Household profiles. A profile belongs to one account and has one age tier.
CREATE TABLE IF NOT EXISTS profiles (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    account_id       INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    name             TEXT NOT NULL COLLATE NOCASE,
    profile_type     TEXT NOT NULL DEFAULT 'STANDARD' CHECK (profile_type IN ('ADMIN', 'STANDARD', 'KID')),
    age_tier         TEXT NOT NULL DEFAULT 'EVERYONE' REFERENCES age_policies(tier) ON UPDATE CASCADE,
    pin_hash         TEXT,
    hide_shorts      INTEGER NOT NULL DEFAULT 0 CHECK (hide_shorts IN (0, 1)),
    hide_livestreams INTEGER NOT NULL DEFAULT 0 CHECK (hide_livestreams IN (0, 1)),
    hide_watched     INTEGER NOT NULL DEFAULT 0 CHECK (hide_watched IN (0, 1)),
    created_at       TEXT NOT NULL,
    updated_at       TEXT NOT NULL,
    UNIQUE (account_id, name)
);

CREATE INDEX IF NOT EXISTS idx_profiles_account ON profiles(account_id);

-- Optional upstream Piped account token. A missing row means local-only mode.
CREATE TABLE IF NOT EXISTS upstream_tokens (
    profile_id INTEGER PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE,
    token      TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

-- Per-profile keyword and channel blocklists.
CREATE TABLE IF NOT EXISTS profile_rules (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    profile_id       INTEGER NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
    rule_type        TEXT NOT NULL CHECK (rule_type IN ('KEYWORD', 'CHANNEL')),
    value            TEXT NOT NULL,
    normalized_value TEXT NOT NULL,
    created_at       TEXT NOT NULL,
    UNIQUE (profile_id, rule_type, normalized_value)
);

CREATE INDEX IF NOT EXISTS idx_profile_rules_profile ON profile_rules(profile_id);

-- Bearer tokens for Backflow and the admin dashboard. Only SHA-256 hashes are stored.
CREATE TABLE IF NOT EXISTS auth_tokens (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    token_hash   TEXT NOT NULL UNIQUE,
    account_id   INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    profile_id   INTEGER REFERENCES profiles(id) ON DELETE CASCADE,
    label        TEXT,
    created_at   TEXT NOT NULL,
    expires_at   TEXT NOT NULL,
    last_used_at TEXT
);

CREATE INDEX IF NOT EXISTS idx_auth_tokens_account ON auth_tokens(account_id);
CREATE INDEX IF NOT EXISTS idx_auth_tokens_profile ON auth_tokens(profile_id);
CREATE INDEX IF NOT EXISTS idx_auth_tokens_expires ON auth_tokens(expires_at);

-- Upstream Piped instances, tried in ascending priority order.
CREATE TABLE IF NOT EXISTS upstream_instances (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    name            TEXT NOT NULL,
    base_url        TEXT NOT NULL UNIQUE COLLATE NOCASE,
    priority        INTEGER NOT NULL DEFAULT 100 CHECK (priority >= 0),
    enabled         INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
    health_status   TEXT NOT NULL DEFAULT 'UNKNOWN' CHECK (health_status IN ('UNKNOWN', 'UP', 'DOWN')),
    last_checked_at TEXT,
    last_latency_ms INTEGER,
    last_error      TEXT,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_upstream_instances_order ON upstream_instances(enabled, priority, id);

-- Cross-device playback resume state. One row per profile and video.
CREATE TABLE IF NOT EXISTS watch_progress (
    profile_id       INTEGER NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
    video_id         TEXT NOT NULL,
    position_seconds INTEGER NOT NULL DEFAULT 0 CHECK (position_seconds >= 0),
    duration_seconds INTEGER NOT NULL DEFAULT 0 CHECK (duration_seconds >= 0),
    completed        INTEGER NOT NULL DEFAULT 0 CHECK (completed IN (0, 1)),
    updated_at       TEXT NOT NULL,
    PRIMARY KEY (profile_id, video_id)
);

CREATE INDEX IF NOT EXISTS idx_watch_progress_recent ON watch_progress(profile_id, updated_at DESC);

PRAGMA user_version = 1;

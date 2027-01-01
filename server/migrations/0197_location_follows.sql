-- Design 167: Følg - a parent's live location session for 10, 30 or 60 min, one live per phone. Times are RFC 3339
-- with milliseconds, UTC (`zones::instant`, as `device_locations.captured_at`), so they compare as text.
CREATE TABLE location_follows (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id     INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    started_at    TEXT    NOT NULL,
    until_at      TEXT    NOT NULL,              -- the end by time; live = ended_at IS NULL AND until_at > now
    started_by    TEXT    NOT NULL DEFAULT 'parent' CHECK (started_by IN ('parent')),
    admin_id      INTEGER REFERENCES admin_users(id) ON DELETE SET NULL,
    ended_at      TEXT,                          -- an early end (Stop, Location Off); NULL while it runs or ended by time
    end_reason    TEXT    CHECK (end_reason IN ('stopped', 'location_off')),
    stopped_by    INTEGER REFERENCES admin_users(id) ON DELETE SET NULL,
    phone_seen_at TEXT,                          -- the last batch the phone posted while live
    searching_at  TEXT                           -- the last batch that said `searching`
);
CREATE INDEX idx_location_follows_device ON location_follows(device_id, started_at);

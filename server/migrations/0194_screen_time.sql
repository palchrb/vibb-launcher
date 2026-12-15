-- 0194_screen_time.sql (design 161, screen time history and the Monday report): each phone's counted days - the
-- phone's local date, its unlocked screen-on seconds, its groups' and its 20 longest apps' seconds and the rest - kept
-- 12 whole weeks before the current one (`retention::prune`); today so far on the newest status row only; the
-- per-phone "Child sees screen time" switch (`launcher_ui.screen_time_kid`, off); and Notify Me About's "Screen time
-- each Monday" switch (per parent, every phone), on by default.
CREATE TABLE screen_time_days (
    device_id   INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    day         TEXT    NOT NULL,            -- the phone's local date, YYYY-MM-DD
    total_s     INTEGER NOT NULL,
    groups_json TEXT    NOT NULL DEFAULT '[]', -- [{id, name, s}]
    apps_json   TEXT    NOT NULL DEFAULT '[]', -- [{pkg, label, s}], at most 20
    other_s     INTEGER NOT NULL,
    received_at TEXT    NOT NULL DEFAULT (datetime('now')),
    PRIMARY KEY (device_id, day)
);
ALTER TABLE device_status ADD COLUMN screen_today_json TEXT;
ALTER TABLE device_policy ADD COLUMN screen_time_kid INTEGER NOT NULL DEFAULT 0;
ALTER TABLE notification_prefs ADD COLUMN push_screen_week INTEGER NOT NULL DEFAULT 1;

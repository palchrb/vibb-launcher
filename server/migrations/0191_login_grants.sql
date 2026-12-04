-- 0191_login_grants.sql (design 156): the login mode on request.
-- `login_grants`: a parent's yes to a login ask, or "Åpne nå" on Device › Innlogging - Chrome out for `minutes` (10
-- only, rev 3) under the login lockdown. One live grant a phone: the newest with `ended_at` NULL and `until_at` in the
-- future (a new grant cuts the old one's `until_at` to its own start). `ended_at` is the parent's "Avslutt" alone.
-- `request_id` names the login ask a yes answered (NULL for "Åpne nå" without one). Served as the policy's
-- `login_browser.mode`; pruned with the lifts (`retention`).
CREATE TABLE login_grants (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    minutes INTEGER NOT NULL CHECK (minutes = 10),
    given_at TEXT NOT NULL,
    until_at TEXT NOT NULL,
    request_id TEXT,
    given_by INTEGER REFERENCES admin_users(id) ON DELETE SET NULL,
    by_name TEXT,
    ended_at TEXT
);
CREATE INDEX idx_login_grants_device ON login_grants(device_id, id);

-- The kid's login asks' own push switch (event kind `login_request`), on by default.
ALTER TABLE notification_prefs ADD COLUMN push_login_request INTEGER NOT NULL DEFAULT 1;

-- D14: the parent's "Forespørsler" switch on Device › Innlogging - the kid may ask for a login (1, the default) or not.
-- Served as the policy's `login_browser.asks`.
ALTER TABLE device_policy ADD COLUMN login_asks INTEGER NOT NULL DEFAULT 1;

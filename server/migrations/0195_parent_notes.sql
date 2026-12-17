-- Design 162: the parents' notes on a phone ("Husk!" in the UI; one row per phone) and the kid's ticks.
CREATE TABLE parent_notes (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id  INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    text       TEXT    NOT NULL,           -- cleaned, 1-40 code points
    day        TEXT,                       -- a one-off's date, YYYY-MM-DD (the phone's); NULL for a weekly note
    weekdays   INTEGER NOT NULL DEFAULT 0, -- a weekly note's days: bit 0 Monday .. bit 6 Sunday; 0 for a one-off
    created_at TEXT    NOT NULL DEFAULT (datetime('now')),
    CHECK ((day IS NULL) = (weekdays <> 0)),
    CHECK (weekdays BETWEEN 0 AND 127)
);
CREATE INDEX idx_parent_notes_device ON parent_notes(device_id, day);
CREATE TABLE parent_note_ticks (
    note_id     INTEGER NOT NULL REFERENCES parent_notes(id) ON DELETE CASCADE,
    day         TEXT    NOT NULL,          -- the phone's date the tick is for
    ticked      INTEGER NOT NULL,          -- 1 ticked, 0 unticked again
    at_ms       INTEGER NOT NULL,          -- the phone's time of the change
    received_at TEXT    NOT NULL DEFAULT (datetime('now')), -- refreshed by each stored change
    PRIMARY KEY (note_id, day)
);

-- 0193_storytel_whole_series.sql (design 158): a Storytel series entry's "Fra Storytel" - 'shelf' lists the family
-- shelf's books of the series (design 26b §2.4; every entry before this file), 'series' every released subscription
-- audiobook of the series from Storytel's series list; a standalone book and every other source stay 'shelf'. Not in
-- the phones' library. And a Storytel cache of 0, vibb's "all", becomes -1: from here 0 means no books on the phone
-- (Storytel streams, design 158 rev 3).
ALTER TABLE music_entries ADD COLUMN storytel_books TEXT NOT NULL DEFAULT 'shelf'
    CHECK (storytel_books IN ('shelf', 'series'));
UPDATE music_entries SET cache = -1 WHERE source = 'storytel' AND cache = 0;

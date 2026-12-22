-- An `fdroid` catalog app's choice of which F-Droid build it follows (2026-12-22): 0 = the version
-- f-droid.org's API suggests (`suggestedVersionCode`, the default and the behaviour before), 1 = the
-- newest build the repo's signed index lists outside a release channel. Only f-droid.org's API path
-- tells the two apart; an index-only repo always takes the newest stable build.
ALTER TABLE tracked_apps ADD COLUMN fdroid_newest INTEGER NOT NULL DEFAULT 0;

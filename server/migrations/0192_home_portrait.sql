-- 0192_home_portrait.sql (design 157, screen rotation): Advanced › Startskjerm's "Always upright", the per-phone
-- switch that keeps Vibb One's Home upright (on, 1, the default for every phone, new and existing) or lets it turn
-- with the phone when the kid's auto-rotate is on (off). Served as `launcher_ui.home_portrait`, always, never null.
ALTER TABLE device_policy ADD COLUMN home_portrait INTEGER NOT NULL DEFAULT 1;
-- Bit 256 of the quick controls (the kid's "Auto-rotate" switch, design 157 D2) on every existing phone (Q3: the
-- switch replaces the launcher's old rotate setting, so every phone keeps a way to turn rotation on; an older
-- launcher ignores the bit). New phones get it from `devices::DEFAULT_QUICK_CONTROLS`.
UPDATE device_policy SET quick_controls_mask = quick_controls_mask | 256;

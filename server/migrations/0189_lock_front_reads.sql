-- 0189_lock_front_reads.sql (design 144 §7.14): Lock Screen & PINs' "Usage data on the lock screen", the per-phone
-- off switch of the lock screen's usage reads (which app is in front, through Android's "App usage data"). Served as
-- `launcher_ui.lock_front_reads`; on (1) for every phone, new and existing. Off runs the lock screen as before. Only a
-- column is added; every existing row takes the default.
ALTER TABLE device_policy ADD COLUMN lock_front_reads INTEGER NOT NULL DEFAULT 1;

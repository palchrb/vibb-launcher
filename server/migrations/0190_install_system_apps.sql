-- 0190_install_system_apps.sql (design 149 §2): the parent's ticks, a JSON array of package names written only by
-- Device › Apps' switch (`devices::toggle_app`, on adds, off removes). Served as the policy's `install_system_apps`
-- (the set intersected with the allowlist): the phone installs those of them that are system apps not installed for
-- its user. NULL is none; no row is changed.
ALTER TABLE device_policy ADD COLUMN install_system_apps_json TEXT;

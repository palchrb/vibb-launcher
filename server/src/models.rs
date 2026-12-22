use serde::{Deserialize, Serialize};

#[derive(sqlx::FromRow, Clone)]
pub struct AdminUser {
    pub id: i64,
    pub username: String,
    pub password_hash: String,
    pub must_change_password: bool,
    pub totp_secret: Option<String>,
    pub totp_enabled: bool,
    pub failed_login_attempts: i64,
    pub locked_until: Option<String>,
    /// Bumped by a password change, a 2FA reset and "Sign out everywhere" (design 22 §3.2.2).
    pub session_epoch: i64,
    /// "Mamma" (design 62, migration 0087); `None` reads as the username ([AdminUser::name]).
    pub display_name: Option<String>,
    /// The account that added this one; `None` for the first account (its generated password is
    /// `data/initial-admin-password`).
    pub invited_by: Option<i64>,
    /// A one-time password's onboarding ends by then (SQLite `datetime` text, UTC); `None` once
    /// the account is ready. Removed accounts never load (`removed_at` is read in SQL only).
    pub invite_expires_at: Option<String>,
    /// The PWA's language, `Lang::code` (design 70, migration 0104): NULL until the first signed-in request stores
    /// its `Accept-Language`, then the parent's choice on Account. Read through `Lang::from_code` (an unknown value
    /// is none).
    pub lang: Option<String>,
    /// "Kun passkey" (design 74 D2.2, migration 0118): no password (`'!passkey'`), no TOTP, signs in only with a
    /// passkey, and always keeps at least one (D2.3).
    pub passkey_only: bool,
    /// The account's passkeys, counted by [admin_select]'s subquery (not a column): [AdminUser::ready]'s
    /// passkey-only arm reads it.
    pub passkey_count: i64,
}

impl AdminUser {
    /// The display name, else the username.
    pub fn name(&self) -> &str {
        self.display_name.as_deref().unwrap_or(&self.username)
    }

    /// Ready - design 74 D2.2's one readiness predicate (design 62 §1 before it): not removed (filtered in
    /// SQL before a row gets here), no one-time password's or forced change's state, and either its own
    /// password with two-factor login on, or "Kun passkey" with at least one passkey. [ready_sql] is its twin for
    /// the statements' conditions; `require_full_auth`, the passkey sign-in, Add's and Reset's actor condition and
    /// the count of another ready parent all use one of the two.
    pub fn ready(&self) -> bool {
        !self.must_change_password
            && self.invite_expires_at.is_none()
            && if self.passkey_only {
                self.passkey_count >= 1
            } else {
                self.totp_enabled
            }
    }
}

/// [AdminUser::ready] in SQL, for a row of `admin_users` (its columns unqualified): a literal, so
/// it goes into `concat!`.
#[macro_export]
macro_rules! ready_sql {
    () => {
        "(removed_at IS NULL AND must_change_password = 0 AND invite_expires_at IS NULL \
          AND ((passkey_only = 0 AND totp_enabled = 1) OR (passkey_only = 1 AND EXISTS \
          (SELECT 1 FROM admin_passkeys WHERE admin_passkeys.admin_id = admin_users.id))))"
    };
}

/// `SELECT` of a whole [AdminUser] row: every column and [AdminUser::passkey_count]. Every query that reads an
/// [AdminUser] starts with it (a plain `SELECT *` lacks the count and fails to decode).
#[macro_export]
macro_rules! admin_select {
    () => {
        "SELECT *, (SELECT COUNT(*) FROM admin_passkeys WHERE admin_passkeys.admin_id = admin_users.id) \
         AS passkey_count FROM admin_users"
    };
}

#[derive(sqlx::FromRow, Clone)]
pub struct Device {
    pub id: i64,
    pub name: String,
    /// The live enrollment code's kind ("qr"/"typed") and expiry; the code itself is stored only
    /// hashed (`enrollment_code_hash`, design 22 §3.1, never read into this struct).
    pub enrollment_code_kind: Option<String>,
    pub enrollment_code_expires_at: Option<String>,
    pub token_hash: Option<String>,
    pub enrolled_at: Option<String>,
    pub last_seen_at: Option<String>,
    /// The phone's own picture (`photos::DEVICE_AVATARS`, migration 0100), `None` for the letter
    /// tile. The PWA's alone: never sent to the phone.
    #[sqlx(default)]
    pub avatar_hash: Option<String>,
    /// The battery latch (design 35 §2.5, migration 0078): set when a report said `low`, cleared
    /// when one ran on battery above Android's level. The status lines' "Low battery" while the
    /// phone isn't charging (`phone_status`).
    #[sqlx(default)]
    pub battery_low_since: Option<String>,
    /// The phone's own avatar colour (design 85 §5, migration 0138): an index into
    /// `handlers::devices::AVATAR_TONES`, chosen once when the phone is added.
    #[sqlx(default)]
    pub avatar_tone: i64,
}

#[derive(sqlx::FromRow, Clone, Default)]
pub struct DevicePolicy {
    pub device_id: i64,
    pub allowlist_json: Option<String>,
    pub kiosk_desired: bool,
    pub lock_task_features: Option<i64>,
    pub override_pin_hash: Option<String>,
    pub override_pin_salt: Option<String>,
    pub quick_controls_mask: i64,
    /// Security review S-L5 (migration 0124): Kid Settings' Bluetooth page may pair any device, not only headphones
    /// and speakers. Off by default.
    #[sqlx(default)]
    pub bluetooth_any_device: bool,
    /// Design 149 (migration 0190): the parent's ticks, a JSON array of packages written only by Device › Apps' switch
    /// (`system_apps::set_parent_tick`); NULL is none. Read through `system_apps::ticks`.
    #[sqlx(default)]
    pub install_system_apps_json: Option<String>,
    pub vpn_filter_enabled: bool,
    /// Design 95 rev. 3 (migration 0143): "Mobildata for apper", "on" or "vibb" (Bare Vibb).
    #[sqlx(default)]
    pub apps_mobile: String,
    /// Design 97 (migration 0145): "Roaming" (design 113's name) - "off" (Av), "vibb" (Bare Vibb, a new phone's default)
    /// or "home" (På). Read through [crate::mobile_network::abroad_choice]; design 94's `data_roaming` column
    /// (migration 0143) is no longer read or written.
    #[sqlx(default)]
    pub abroad: String,
    /// Design 95 rev. 3 item 3 (migration 0143): `DISALLOW_CONFIG_MOBILE_NETWORKS` on the phone, on by default.
    #[sqlx(default)]
    pub mobile_settings_locked: bool,
    /// Design 126 A5 (migration 0165): "Blokker 2G" - `DISALLOW_CELLULAR_2G` on the phone, on by default.
    #[sqlx(default)]
    pub block_2g: bool,
    /// Design 126 A5, the user's decision of 2026-11-22 (migration 0167): "Tillat 2G i utlandet" - the phone lifts
    /// "Blokker 2G" while it is registered abroad; off by default (2G stays blocked abroad too).
    #[sqlx(default)]
    pub allow_2g_abroad: bool,
    /// Migration 0170: Advanced › Android Auto - the phone leaves Android Auto visible while its apps are managed;
    /// off by default (hidden).
    #[sqlx(default)]
    pub allow_android_auto: bool,
    // `setup_card_hidden` (migration 0146, design 98's "Ikke nå") is a dead column since design 114 (§5.3).
    /// Design 102 (migration 0150): Wi-Fi sign-in on the phone (Part A, D1: on by default). Read through
    /// `logins::portal_policy`; a missing row reads as on (`load_policy`).
    #[sqlx(default)]
    pub captive_portal_enabled: bool,
    /// Design 102 D14: the parent's "one more sign-in now" counter, bumped by the page's button.
    #[sqlx(default)]
    pub captive_portal_grant: i64,
    /// Design 102 revision 5: every sign-in and reopen needs the parent code on the phone (Advanced's `#wifi-signin`,
    /// on by default).
    #[sqlx(default)]
    pub captive_portal_require_code: bool,
    /// Design 102 Part B (D10: off by default): Chrome only for logins.
    #[sqlx(default)]
    pub login_browser_enabled: bool,
    /// Design 102 D11: the ticked presets, a JSON array of `logins::PRESETS` keys (expanded at policy build).
    #[sqlx(default)]
    pub login_browser_presets: String,
    /// Design 156 D14 (0191, on by default): the kid may ask for a login (Device › Innlogging's "Forespørsler").
    #[sqlx(default)]
    pub login_asks: bool,
    /// Device › Screen Time's "Own limit" switch: when set, this device uses its own
    /// `daily_budget_json` instead of the global one. Until migration 0115 it also swapped
    /// everyone's rules for the phone's own; since then each rule has its own switch
    /// (`device_rule_off`, `time_rules::effective_rule_rows`) and the old choice became those
    /// rows. The table's weekday/weekend/bedtime *_minutes columns are the pre-step-6 schedule, read
    /// only by its one-time conversion into rules (`time_rules::migrate_legacy`). See
    /// `handlers::schedules`.
    pub custom_schedule_enabled: bool,
    /// Design 77 D2 (migrations/0130_sms.sql): each channel's own state, "off", "managed" or "unmanaged"
    /// ([CHANNEL_MODES]). The `calls_managed`/`calls_enabled`/`sms_enabled` columns from before them are no longer
    /// written or read.
    pub calls_mode: String,
    pub sms_mode: String,
    /// Design 80 D13 (migrations/0134_sms_groups.sql): group texts allowed at all, `call_policy.sms_groups`.
    pub sms_groups: bool,
    /// "none", "sms", "element" or "signal" - see [MESSAGE_APPS].
    pub default_message_app: String,
    /// When `calls_mode` or `sms_mode` last changed (UTC, SQLite `datetime('now')`) - status reports older
    /// than this may still show the previous role state (migrations/0029).
    pub roles_changed_at: Option<String>,
    /// `LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK` in kiosk (handy step 9, default on).
    pub block_activity_start: bool,
    /// The hardening switches (migrations/0023_hardening.sql), sent as `PolicyResponse.hardening`.
    #[sqlx(flatten)]
    pub hardening: Hardening,
    /// "system", "nb" or "en" - see [LAUNCHER_LANGUAGES] (migrations/0024_launcher_ui_photos.sql).
    pub launcher_language: String,
    /// Columns of the launcher's home-screen app grid, 3 or 4.
    pub home_columns: i64,
    /// The phone's clock format (design 34 P12, migrations/0075): "system" (follow the phone),
    /// "24" or "12" - see [CLOCK_FORMATS]. Sent as `launcher_ui.clock_format`.
    pub clock_format: String,
    /// This device's own daily screen-time budget (migrations/0025_time_rules.sql), used while
    /// `custom_schedule_enabled` is set: 7 entries Monday first, minutes or null (unlimited).
    pub daily_budget_json: String,
    /// "off", "on_request" or "interval" - see `time_rules::LOCATION_MODES`.
    pub location_mode: String,
    /// Minutes between active location fixes in "interval" mode.
    pub location_interval_minutes: i64,
    /// The Child PIN (migrations/0030, handy step 10), hashed like the override PIN; Android's PIN
    /// lock is set from it (design 59, design 132). `None` = no lock. Sent as `PolicyResponse.kid_lock`.
    pub kid_pin_hash: Option<String>,
    pub kid_pin_salt: Option<String>,
    /// 4-6, sent as `kid_lock.pin_length` (no longer read by the phone, design 132).
    pub kid_pin_length: Option<i64>,
    /// The Child PIN sealed (`kid_pin`), `None` for a PIN saved before 0085 or without the key.
    /// (`kid_pin_prev_sealed`/`kid_pin_prev_rev`, the PIN the phone last confirmed, are written by
    /// the save and the status intake and read by the reveal, not through this struct.)
    pub kid_pin_sealed: Option<String>,
    /// Bumped at every Child PIN save or clear; sent as `kid_lock.pin_rev`.
    pub kid_pin_rev: i64,
    /// Screen timeout in seconds (migrations/0032), one of [SCREEN_TIMEOUTS]; see
    /// [screen_timeout_seconds].
    pub screen_timeout_seconds: i64,
    /// The launcher's update fence (handy step 11, migrations/0036, default off).
    pub update_fence: bool,
    /// The launcher's notification auto-cancel rule (handy step 11, migrations/0036, default
    /// off).
    pub notification_auto_cancel: bool,
    /// The launcher's boot cover (design 16b, migrations/0045, default off).
    pub boot_cover: bool,
    /// "Wake the screen for a notification" (launcher round 7 §3, migrations/0084, default off),
    /// sent as `launcher_ui.lock_wake_on_notification`.
    pub lock_wake_on_notification: bool,
    /// What the locked phone does for a notice (design 130, migrations/0173: `off`/`buzz`/`sound`, default off;
    /// design 82 W3's buzz switch before it), sent as `launcher_ui.lock_notice_alert`
    /// ([crate::lock_glance::NoticeAlert::stored]).
    pub lock_notice_alert: String,
    /// Device › Weather's "Weather on the lock screen" (design 75, migrations/0122, default off), sent as
    /// `launcher_ui.lock_weather`.
    pub lock_weather: bool,
    /// Lock Screen & PINs' "Usage data on the lock screen" (design 144 §7.14, migrations/0189, default on), sent as
    /// `launcher_ui.lock_front_reads`: the per-phone off switch of the lock screen's usage reads.
    pub lock_front_reads: bool,
    /// Advanced › Startskjerm's "Always upright" (design 157, migrations/0192, default on), sent as
    /// `launcher_ui.home_portrait`: Home stays upright, or (off) turns with the phone when the kid's auto-rotate is on.
    pub home_portrait: bool,
    /// Device › Time's "Child sees screen time" (design 161 §7.2, migrations/0194, default off), sent as
    /// `launcher_ui.screen_time_kid`: the kid's Skjermtid row, page and Monday notice.
    pub screen_time_kid: bool,
    /// The zone whose centre stands in for the weather when the phone has no fresh fix (design 75 D5): since design 135
    /// (migrations/0182) a family zone, linked to this phone or not; `None` by default. Never in the policy JSON. The
    /// old `weather_zone_id` (0122) stays in the table, NULL and unread.
    pub weather_family_zone_id: Option<i64>,
    /// The blocked-domain log (migrations/0039): off by default, a per-phone opt-in; while on,
    /// entries are kept `retention::DNS_LOG_RETENTION_DAYS`.
    pub dns_log_enabled: bool,
    /// "App updates only on Wi-Fi" (migrations/0043, design 13, default on): catalog apps
    /// download on an unmetered network only; the launcher's own update after 3 days on any
    /// non-roaming one.
    pub app_updates_wifi_only: bool,
    /// Vibb music (design 21, migrations/0049): the volume cap in percent (`None` = off, the
    /// default; see `music::VOLUME_CAPS`) and whether this phone gets the family's Storytel login.
    /// Mobile data (design 30, migrations/0073, both default off): streaming (an item that isn't
    /// downloaded plays off Wi-Fi) and downloads (the offline episodes and Storytel books download
    /// off Wi-Fi); the policy's `mobile_data` is both.
    pub music_stream_mobile_data: bool,
    pub music_download_mobile_data: bool,
    pub music_volume_cap_pct: Option<i64>,
    pub music_storytel: bool,
    /// The Spotify account this phone plays as (design 26c §2.5, migrations/0074): `None` = Spotify
    /// is off on this phone (the default). The phone's library, listings and covers hold Spotify
    /// entries only while it is set (`music::spotify_gate`); the FK makes the account exist.
    pub music_spotify_account: Option<i64>,
    /// The parent's music storage limit in GB (design 30 §1.8, migrations/0073): one of
    /// `music::STORAGE_LIMITS`, `None` = no limit; default 2. Anything else is sent as 2
    /// (`music::storage_limit`).
    pub music_storage_limit_gb: Option<i64>,
    /// Device › Advanced's Spotify diagnostic log (migrations/0108): until when, epoch seconds; `None` = never turned
    /// on. Sent as `music.spotify_diag_until` while it is in the future (`music::spotify_diag_until`).
    pub music_spotify_diag_until: Option<i64>,
    /// The parent PIN is easy to guess (design 24 §4, migrations/0056): a warning on the device
    /// page; `None` = not checked yet (the startup sweep) or no PIN. Not in the policy JSON.
    pub override_pin_easy: Option<bool>,
    // `override_pin_set_at_ms` (when the parent PIN was last saved or removed here) is still
    // written but not read: the summary's PIN notices that started after it went with its Now
    // (the user, 2026-10-20).
}

/// The screen timeouts a parent can choose (seconds) and their labels; the default is 1 minute.
pub const SCREEN_TIMEOUTS: [(i64, &str); 6] = [
    (15, "device.lock.timeout.15"),
    (30, "device.lock.timeout.30"),
    (60, "device.lock.timeout.60"),
    (120, "device.lock.timeout.120"),
    (300, "device.lock.timeout.300"),
    (600, "device.lock.timeout.600"),
];
pub const DEFAULT_SCREEN_TIMEOUT_SECONDS: i64 = 60;

/// The stored timeout if it is one of [SCREEN_TIMEOUTS], else the default (a row written by
/// hand, or `DevicePolicy::default()` in tests).
pub fn screen_timeout_seconds(stored: i64) -> i64 {
    if SCREEN_TIMEOUTS.iter().any(|(s, _)| *s == stored) {
        stored
    } else {
        DEFAULT_SCREEN_TIMEOUT_SECONDS
    }
}

/// "1 minute", or "45 s" for a value that isn't one of the choices (what a phone reported), in `lang`.
pub fn screen_timeout_label(lang: crate::i18n::Lang, seconds: i64) -> String {
    SCREEN_TIMEOUTS
        .iter()
        .find(|(s, _)| *s == seconds)
        .map(|(_, key)| crate::i18n::t(lang, key).to_string())
        .unwrap_or_else(|| {
            crate::i18n::t_params(
                lang,
                "device.lock.timeout.seconds",
                &[("seconds", &seconds.to_string())],
            )
        })
}

/// The launcher languages a parent can choose; "system" follows the phone's language.
pub const LAUNCHER_LANGUAGES: [&str; 3] = ["system", "nb", "en"];

/// The phone's clock formats a parent can choose (design 34 P12): "system" follows the phone (the
/// launcher writes nothing), "24"/"12" make the launcher write Android's `TIME_12_24`, so the
/// status bar and every Vibb clock show the same format.
pub const CLOCK_FORMATS: [&str; 3] = ["system", "24", "12"];

/// The stored clock format if it is one of [CLOCK_FORMATS], else "system" (a policy that has no
/// row yet, `DevicePolicy::default()`).
pub fn clock_format(stored: &str) -> &'static str {
    CLOCK_FORMATS
        .iter()
        .find(|f| **f == stored)
        .copied()
        .unwrap_or("system")
}

/// `PolicyResponse.launcher_ui` - always sent with every field.
#[derive(Serialize, Clone, Debug, PartialEq, Eq)]
pub struct LauncherUi {
    pub language: String,
    pub home_columns: i64,
    /// "system", "24" or "12" (design 34 P12) - always sent; the launcher reads a missing or
    /// unknown value as "system".
    pub clock_format: String,
    /// The wallpapers this phone may use, in the parent's order (design 08-ui-polish.md); the kid
    /// picks one on the phone. Always sent, possibly empty (the launcher then uses navy).
    pub wallpapers: Vec<PolicyWallpaper>,
    /// The lock's own background (design 25, "Lock background"): one of [`Self::wallpapers`] by
    /// id, or null - the lock shows Home's wallpaper. Always sent.
    pub lock_wallpaper: Option<i64>,
    /// How apps show on this phone (design 14): the catalog defaults resolved against the phone's
    /// own choices (`app_display::policy_app_display`). Always sent, possibly empty.
    pub app_display: Vec<crate::app_display::PolicyAppDisplay>,
    /// "Wake the screen for a notification" (launcher round 7 §3): a new row on the lock's glance
    /// page or a missed call turns the screen on, on the lock. Always sent; a launcher without the
    /// key reads it as off.
    pub lock_wake_on_notification: bool,
    /// Design 130 (design 82 W3's buzz before it): the same notices make the locked phone buzz once (`buzz`) or play
    /// Android's notification sound once (`sound`), or neither (`off`). Always sent; the launcher reads a missing or
    /// unknown value as off.
    pub lock_notice_alert: crate::lock_glance::NoticeAlert,
    /// "Weather on the lock screen" (design 75 D17): the glance shows yr's symbol and the degrees by the date and asks
    /// `GET /api/devices/weather`. Always sent; a launcher without the key reads it as off.
    pub lock_weather: bool,
    /// Design 144 §7.14: the lock screen reads which app is in front through Android's usage data. Always sent, on by
    /// default; a launcher reads a missing key as off (the lock screen as before).
    pub lock_front_reads: bool,
    /// Design 157: Home stays upright (on, the default) or turns with the phone when the kid's auto-rotate is on. Always
    /// sent and never null (a null would fail the launcher's whole decode, D8); a launcher reads a missing key as on.
    pub home_portrait: bool,
    /// Design 161 D17: the kid's Skjermtid row, page and Monday notice (Device › Time's "Child sees screen time").
    /// Always sent and never null; off by default (migration 0194); a launcher reads a missing key as off.
    pub screen_time_kid: bool,
}

/// One allowed wallpaper in `launcher_ui.wallpapers` - every key always present.
#[derive(Serialize, Clone, Debug, PartialEq, Eq)]
pub struct PolicyWallpaper {
    pub id: i64,
    /// "color", "gradient" (two colours at 160°) or "image".
    pub kind: String,
    /// "#RRGGBB" - one for a colour, two for a gradient, none for an image.
    pub colors: Vec<String>,
    /// SHA-256 of the image (`GET /api/devices/wallpapers/{hash}`), null unless "image".
    pub image: Option<String>,
    /// The parent's label for an upload; the built-ins' English name.
    pub label: String,
    /// "navy", "forest", ... for the built-ins (the launcher labels them in the kid's language),
    /// null for uploads.
    pub builtin_key: Option<String>,
    /// An image also goes on the lock screen (the parent ticked it); otherwise the lock screen
    /// gets a colour.
    pub lock_screen: bool,
}

/// Android user restrictions the launcher sets while the phone is managed - one switch each,
/// stored as `device_policy` columns of the same name and always sent with explicit values
/// (`PolicyResponse.hardening`). The phone's offline override and pause don't lift them; only
/// turning a switch off here (or unmanaging the phone) does. See docs/design/04-hardening.md in
/// the handy workspace.
#[derive(sqlx::FromRow, Serialize, Clone, Debug, PartialEq, Eq)]
pub struct Hardening {
    /// `DISALLOW_FACTORY_RESET` (from Settings; a recovery-mode wipe can't be blocked).
    pub disallow_factory_reset: bool,
    /// `DISALLOW_ADD_USER` (no guest or second user).
    pub disallow_add_user: bool,
    /// `DISALLOW_MODIFY_ACCOUNTS`.
    pub disallow_modify_accounts: bool,
    /// `DISALLOW_CONFIG_VPN`.
    pub disallow_config_vpn: bool,
    /// `DISALLOW_USB_FILE_TRANSFER` (MTP/PTP; doesn't affect adb).
    pub disallow_usb_file_transfer: bool,
    /// `DISALLOW_DEBUGGING_FEATURES`: no adb and no developer options - which also removes adb as
    /// the recovery path for a broken launcher.
    pub disallow_debugging_features: bool,
    /// `DISALLOW_SAFE_BOOT`: off by default until checked on the phone. Safe mode bypasses the
    /// launcher but repairs nothing (restrictions persist there).
    pub disallow_safe_boot: bool,
    /// `DISALLOW_CONFIG_LOCATION` with location turned on (Find my device).
    pub lock_location: bool,
    /// `DISALLOW_AIRPLANE_MODE` (migrations/0024). Off by default: the family travels.
    pub disallow_airplane_mode: bool,
    /// `DISALLOW_CONFIG_LOCALE` (migrations/0034): the system language stays as set up. On by
    /// default; the launcher's own language (`launcher_ui.language`) is per app and unaffected.
    pub disallow_config_locale: bool,
    /// `DevicePolicyManager.setScreenCaptureDisabled` (migrations/0089), not a user restriction:
    /// no screenshots, screen recording or casting, and Recents cards go blank. Off by default.
    pub disallow_screen_capture: bool,
    /// `DISALLOW_CONFIG_CREDENTIALS` (migrations/0178): no user certificates installed from Settings. On by
    /// default; off for a Wi-Fi network or an app that needs its own certificate.
    pub disallow_config_credentials: bool,
}

impl Default for Hardening {
    /// The column defaults in migrations/0023_hardening.sql.
    fn default() -> Self {
        Hardening {
            disallow_factory_reset: true,
            disallow_add_user: true,
            disallow_modify_accounts: true,
            disallow_config_vpn: true,
            disallow_usb_file_transfer: true,
            disallow_debugging_features: true,
            disallow_safe_boot: false,
            lock_location: true,
            disallow_airplane_mode: false,
            disallow_config_locale: true,
            disallow_screen_capture: false,
            disallow_config_credentials: true,
        }
    }
}

/// The values `device_policy.default_message_app` and `device_contacts.message_app` may take.
pub const MESSAGE_APPS: [&str; 4] = ["none", "sms", "element", "signal"];

/// Design 77 D2: the values `device_policy.calls_mode` and `.sms_mode` may take.
pub const CHANNEL_MODES: [&str; 3] = ["off", "managed", "unmanaged"];

impl DevicePolicy {
    /// Either channel is filtered or off: the contacts go to the phone, and a phone without a PIN is managed.
    pub fn any_channel_managed(&self) -> bool {
        self.calls_managed() || self.sms_managed()
    }

    /// The calls channel is filtered or off: the dialer role, the screening and the call log are the launcher's then.
    /// With only SMS managed, calls behave as unmanaged.
    pub fn calls_managed(&self) -> bool {
        self.calls_mode != "unmanaged"
    }

    /// The SMS channel is filtered or off.
    pub fn sms_managed(&self) -> bool {
        self.sms_mode != "unmanaged"
    }
}

/// One contact attached to one device - `contacts` joined with `device_contacts`.
#[derive(sqlx::FromRow, Clone)]
pub struct DeviceContactRow {
    pub contact_id: i64,
    pub name: String,
    pub phone_number: String,
    pub allow_inbound: bool,
    pub allow_outbound: bool,
    pub show_on_home: bool,
    /// `None` = the device's `default_message_app`.
    pub message_app: Option<String>,
    /// The contact's Matrix ID (`contacts.message_address`, migration 0161): one per person, on every phone.
    pub message_address: Option<String>,
    pub photo_hash: Option<String>,
    /// Design 77 D3: the contact may text the kid, the kid may text the contact, pictures both ways.
    pub sms_in: bool,
    pub sms_out: bool,
    pub mms: bool,
}

/// Singleton (always `id = 1`) - the daily limit every device
/// follows unless `device_policy.custom_schedule_enabled` (its own limit) is set. See
/// `handlers::schedules`.
#[derive(sqlx::FromRow, Clone, Default)]
pub struct GlobalSchedule {
    /// The global daily screen-time budget (migrations/0025), see `DevicePolicy.daily_budget_json`.
    pub daily_budget_json: String,
}

#[derive(sqlx::FromRow, Clone, Default)]
pub struct DeviceStatus {
    pub lock_reason: String,
    pub installed_apps_json: Option<String>,
    pub app_version: Option<String>,
    pub app_version_code: Option<i64>,
    pub reported_at: String,
    /// See migrations/0021_device_status_policy_state.sql.
    pub policy_state: Option<String>,
    pub restrictions_paused: bool,
    /// The launcher's notification listener (app badges) has access - migrations/0024.
    pub notification_listener_enabled: Option<bool>,
    /// What the launcher can enforce, JSON list (migrations/0022).
    pub capabilities_json: Option<String>,
    /// The launcher's `time_state` (active rule, screen time used/budget) - migrations/0025.
    pub time_state_json: Option<String>,
    /// Play install mode end (wall-clock ms) while active (migrations/0026).
    pub install_mode_until_ms: Option<i64>,
    // `play_window_active` stays stored (the report's column) but no page reads it since design 113 (P4).
    /// See `StatusReportRequest.play_store_suspendable` (migrations/0029).
    pub play_store_suspendable: Option<bool>,
    /// The launcher's `lock_state` (handy step 10, migrations/0030), see `kid_lock::LockState`.
    pub lock_state_json: Option<String>,
    /// The screen timeout the phone applied, seconds (migrations/0032).
    pub screen_timeout_seconds: Option<i64>,
    /// The phone's ringer mode and Do Not Disturb filter (design 18, migrations/0047), see
    /// `sound_mode`. `None` when unreadable.
    pub ringer_mode: Option<String>,
    pub interruption_filter: Option<String>,
    /// Android's backup service (backup to the Google account) is on (migrations/0041). `None`
    /// when the phone couldn't read it.
    pub backup_service_enabled: Option<bool>,
    /// The phone's `update_fence` (handy step 11, migrations/0036), see
    /// `kiosk_escapes::UpdateFenceState`.
    pub update_fence_json: Option<String>,
    /// The phone's `notification_cancels` (handy step 11), see
    /// `kiosk_escapes::NotificationCancels`.
    pub notification_cancels_json: Option<String>,
    /// The phone's `boot_cover` (design 16b, migrations/0046), see `kiosk_escapes::BootCoverState`.
    pub boot_cover_json: Option<String>,
    /// The phone's `app_downloads` (design 13, migrations/0043), see
    /// `app_downloads::AppDownloads`.
    pub app_downloads_json: Option<String>,
    /// The phone's `music_state` (design 21, migrations/0049), see `music::MusicState`.
    pub music_state_json: Option<String>,
    /// The launcher is exempt from battery optimisation (design 19b, migrations/0055). `None`
    /// when the phone couldn't read it.
    pub battery_optimization_exempt: Option<bool>,
    /// The phone's last relock of a parent-PIN window (design 24b), see
    /// `window_relock::RelockReport`. `None` before any relock.
    pub relock_json: Option<String>,
    /// Boots the launcher didn't see and when it last noticed one (design 24b §3), see
    /// `boot_witness`.
    pub unseen_boots_count: Option<i64>,
    pub unseen_boots_last_at_ms: Option<i64>,
    /// A device admin or accessibility service of an app outside the allowlist (design 24b's fix
    /// round), see `window_relock::ForeignAccess`. `None` = nothing found.
    pub foreign_access_json: Option<String>,
    // remote_wipe_ready (migration 0065, QA of the launcher wave Low 4) is read directly by
    // handlers::locate.
    /// The launcher's declared device-admin policies Android hasn't granted yet (JSON list, see
    /// [admin_policy_effects]; migration 0065).
    pub admin_policies_pending_json: Option<String>,
    /// Every app the phone has blocked now (design 24b, fix of 2026-10-12, migration 0067), see
    /// `window_relock::RelockBlock`.
    pub relock_blocks_json: Option<String>,
    /// How many blocks there are in all; the list holds at most `window_relock::BLOCKS_MAX` (QA
    /// of cmd-expiry, Low 2, migration 0068).
    pub relock_blocks_total: Option<i64>,
    // `clock_format_applied` (design 34 P12, migrations/0075) is stored but no page reads it since design 114: a clock
    // format in use needs "Modify system settings", the setup step `write_settings`.
    // dns_upstream_json (migrations/0079, design 36 §4.2) is read directly by
    // handlers::dns_filter::phone_lines.
    /// The battery's level and whether it charged (design 35 §2.5, migrations/0078). `None`
    /// without a `battery` in the report.
    pub battery_level: Option<i64>,
    pub battery_charging: Option<bool>,
    /// Vibb One holds Android's "Modify system settings" app-op (PLAN fix backlog, 2026-10-24,
    /// migrations/0090). `None` when the phone couldn't read it.
    pub write_settings_granted: Option<bool>,
    /// The phone has been on the tailnet (the launcher's `tsnet_node_joined` mark; security review S-L10's fix
    /// round, migration 0125): Advanced › Connection's "Leave Tailnet…" shows only while true.
    #[sqlx(default)]
    pub tailnet_joined: Option<bool>,
    /// Design 94 §5 (migration 0143): the report's `data_roaming`, cleaned (`mobile_network::clean_roaming`).
    #[sqlx(default)]
    pub data_roaming_json: Option<String>,
    /// Design 95 rev. 3 (migration 0143): the report's `mobile_data`, cleaned (`mobile_network::clean_mobile`).
    #[sqlx(default)]
    pub mobile_data_json: Option<String>,
    /// Design 98 §5.1 (migration 0146): the report's `airplane_mode`, cleaned (`airplane_mode::clean`); read through
    /// `airplane_mode::report`.
    #[sqlx(default)]
    pub airplane_mode_json: Option<String>,
    /// Design 99 §6.1 (migration 0148): the report's `shortcuts`, cleaned (`shortcuts::clean`); read through
    /// `shortcuts::report`.
    #[sqlx(default)]
    pub shortcuts_json: Option<String>,
    /// Design 102 §6.2 (migration 0150): the report's `captive_portal`, cleaned (`logins::clean_portal`).
    #[sqlx(default)]
    pub captive_portal_json: Option<String>,
    /// Design 102 §6.2: the report's `login_browser`, cleaned (`logins::clean_browser`).
    #[sqlx(default)]
    pub login_browser_json: Option<String>,
    /// Design 107 §4 (migration 0151): the report's `notification_channels`, cleaned (`notification_channels::clean`);
    /// read through `notification_channels::report`.
    #[sqlx(default)]
    pub notification_channels_json: Option<String>,
    /// Migration 0170: the report's `notification_listeners`, cleaned (`notification_listeners::clean`); read through
    /// `notification_listeners::report`.
    #[sqlx(default)]
    pub notification_listeners_json: Option<String>,
    /// Design 161 D25 (migration 0194): the report's `screen_today`, checked (`screen_time::sanitize_today`); only on
    /// the phone's newest row.
    #[sqlx(default)]
    pub screen_today_json: Option<String>,
    /// The report's `call_state` (migrations/0022_calls.sql), its known keys (`device_api::CALL_STATE_FIELDS`). Read
    /// by handlers::calls::call_report on its own; design 98's Oppsett card reads the screening roles from it here.
    #[sqlx(default)]
    pub call_state_json: Option<String>,
    /// Design 114 §4.2 (migration 0157): the report's `setup`, cleaned (`setup_status::clean`); read through
    /// `setup_status::readings_of`.
    #[sqlx(default)]
    pub setup_json: Option<String>,
    /// Design 114 §4.2: the setup hold's end, `min(hold_until_ms, reported_at + hold_left_ms)` (`setup_status::hold_until`),
    /// `None` without the hold. [DeviceStatus::paused_at] keeps a held report paused up to it.
    #[sqlx(default)]
    pub setup_hold_until_ms: Option<i64>,
    /// Design 116 §3.4 (migration 0158): the report's `vpn_filter`, cleaned (`mobile_network::clean_vpn_filter`); read
    /// through `mobile_network::vpn_filter_report`.
    #[sqlx(default)]
    pub vpn_filter_json: Option<String>,
}

/// The launcher's longest "pause all restrictions" (`RESTRICTIONS_PAUSE_DURATION_MS`, 2 hours from the PIN or the
/// parent's Unlock; a reboot ends it sooner) - both pinned by `contracts/core/restrictions_pause.json`.
pub const RESTRICTIONS_PAUSE_MAX_MS: i64 = 2 * 60 * 60 * 1000;

/// Design 114 §3.2: the setup hold's ceiling (`SETUP_HOLD_DURATION_MS` on the phone, 4 hours from a fresh enrolment;
/// "Ferdig", the PWA's Lock Again and a restart end it sooner) - pinned by `contracts/core/restrictions_pause.json`'s
/// `setup_hold_max_ms`.
pub const SETUP_HOLD_MAX_MS: i64 = 4 * 60 * 60 * 1000;

impl DeviceStatus {
    /// The report's installed apps; none when it has no list or an unreadable one.
    pub fn installed_apps(&self) -> Vec<InstalledApp> {
        self.installed_apps_json
            .as_deref()
            .and_then(|json| serde_json::from_str(json).ok())
            .unwrap_or_default()
    }

    /// Whether this report's pause can still be on at `now_ms` - what every page shows (2026-11-04). The phone reports
    /// a pause's end at once; one that ended while the phone sent nothing (no network) is over by the clock: a report
    /// older than the longest pause isn't paused any more. An unreadable `reported_at` keeps the report's word.
    ///
    /// Design 114 §6.1.4: a report in the setup hold (`setup_hold_until_ms` stored) stays paused while
    /// `now < min(setup_hold_until_ms, reported_at + SETUP_HOLD_MAX_MS)` - a phone can't keep the PWA's open state
    /// longer than its own ceiling.
    pub fn paused_at(&self, now_ms: i64) -> bool {
        if !self.restrictions_paused {
            return false;
        }
        let at =
            crate::display_time::parse_db_utc(&self.reported_at).map(|at| at.timestamp_millis());
        match self.setup_hold_until_ms {
            Some(until) => match at {
                Some(at) => now_ms < until.min(at.saturating_add(SETUP_HOLD_MAX_MS)),
                None => now_ms < until,
            },
            None => at.is_none_or(|at| now_ms - at < RESTRICTIONS_PAUSE_MAX_MS),
        }
    }
}

#[cfg(test)]
mod paused_at_tests {
    use super::*;

    fn report(paused: bool, reported_at: &str) -> DeviceStatus {
        DeviceStatus {
            restrictions_paused: paused,
            reported_at: reported_at.to_string(),
            ..Default::default()
        }
    }

    #[test]
    fn a_paused_report_is_over_at_the_longest_pause() {
        let at = "2026-11-04 10:00:00";
        let at_ms = crate::display_time::parse_db_utc(at)
            .unwrap()
            .timestamp_millis();
        assert!(report(true, at).paused_at(at_ms));
        assert!(report(true, at).paused_at(at_ms + RESTRICTIONS_PAUSE_MAX_MS - 1));
        assert!(!report(true, at).paused_at(at_ms + RESTRICTIONS_PAUSE_MAX_MS));
        // Not paused stays not paused; a report time ahead of now (the server clock stepped back) and an unreadable
        // one keep the report's word.
        assert!(!report(false, at).paused_at(at_ms));
        assert!(report(true, at).paused_at(at_ms - 3_600_000));
        assert!(report(true, "yesterday").paused_at(at_ms));
    }

    fn held(reported_at: &str, until: i64) -> DeviceStatus {
        DeviceStatus {
            setup_hold_until_ms: Some(until),
            ..report(true, reported_at)
        }
    }

    #[test]
    fn a_held_report_stays_paused_until_its_end_and_never_past_the_ceiling() {
        let at = "2026-11-04 10:00:00";
        let at_ms = crate::display_time::parse_db_utc(at)
            .unwrap()
            .timestamp_millis();
        let hour = 3_600_000;
        // Past two hours, up to the hold's end.
        let until = at_ms + 3 * hour;
        assert!(held(at, until).paused_at(at_ms + 2 * hour + 1));
        assert!(held(at, until).paused_at(until - 1));
        assert!(!held(at, until).paused_at(until));
        // An end past the ceiling is cut by it.
        let far = at_ms + 10 * hour;
        assert!(held(at, far).paused_at(at_ms + SETUP_HOLD_MAX_MS - 1));
        assert!(!held(at, far).paused_at(at_ms + SETUP_HOLD_MAX_MS));
        // Not paused stays not paused; without the hold, the two-hour rule.
        assert!(
            !DeviceStatus {
                setup_hold_until_ms: Some(until),
                ..report(false, at)
            }
            .paused_at(at_ms)
        );
        assert!(!report(true, at).paused_at(at_ms + 2 * hour));
    }

    #[test]
    fn the_longest_pause_is_the_shared_contracts() {
        let contract: serde_json::Value =
            serde_json::from_str(crate::contracts::contract!("core/restrictions_pause.json"))
                .unwrap();
        assert_eq!(contract["pause_max_ms"], RESTRICTIONS_PAUSE_MAX_MS);
        assert_eq!(contract["setup_hold_max_ms"], SETUP_HOLD_MAX_MS);
    }
}

#[derive(sqlx::FromRow, Clone)]
pub struct SecurityEvent {
    pub id: i64,
    pub event_type: String,
    pub username: Option<String>,
    pub ip_address: Option<String>,
    pub detail: Option<String>,
    pub created_at: String,
    /// The row's words as a catalog key and its parameters (migration 0107, design 70 §4;
    /// `security::Detail`); NULL on a row from before, whose prose is in `detail`.
    pub params: Option<String>,
}

#[derive(sqlx::FromRow, Clone)]
pub struct BannedIp {
    pub ip_address: String,
    pub banned_until: String,
    pub reason: Option<String>,
}

#[derive(sqlx::FromRow, Clone)]
pub struct TrackedApp {
    pub id: i64,
    pub name: String,
    pub package_name: String,
    /// "github", "manual" (migrations/0008_tracked_apps_source_type.sql) or "fdroid"
    /// (migrations/0094_tracked_app_fdroid.sql, [crate::fdroid]).
    pub source_type: String,
    /// Empty string (not NULL) for manual-source apps - avoids a SQLite
    /// table rebuild to loosen the original NOT NULL constraint; a real
    /// repo string is never empty, so it's an unambiguous sentinel.
    pub github_repo: String,
    pub asset_pattern: Option<String>,
    pub include_prereleases: bool,
    pub enabled: bool,
    pub latest_release_tag: Option<String>,
    pub latest_release_asset_id: Option<i64>,
    pub latest_release_file_path: Option<String>,
    pub last_checked_at: Option<String>,
    /// See migrations/0013_device_tracked_apps.sql - marks the one row that
    /// is the launcher itself, which can't be deleted or deselected on any
    /// device.
    pub is_launcher: bool,
    /// The cached release's file: the asset's name and size in bytes (migration 0042). `None` on
    /// a row last synced before that migration.
    pub latest_release_asset_name: Option<String>,
    pub latest_release_asset_size: Option<i64>,
    /// SHA-256 (hex) of the cached file (migrations/0043, design 13 QA #2), sent to the phones in
    /// `TrackedAppUpdate.sha256`. `None` until computed (`tracked_apps::backfill_release_hashes`).
    pub latest_release_sha256: Option<String>,
    /// The catalog default for how the app shows on the kid's phones (migrations/0044, design 14):
    /// a label and an icon key (`None` = the app's own) and a colour key ("auto").
    pub display_label: Option<String>,
    pub display_icon: Option<String>,
    pub display_color: String,
    /// Only releases whose tag starts with this (migrations/0049, design 21): `launcher-v` for the
    /// launcher, `music-v` for the music app. `None` = every release but the monorepo's `server-v*`
    /// and `music-v*` ones (`tracked_apps::newest_matching_release`).
    pub release_tag_prefix: Option<String>,
    /// SHA-256 (lower-case hex) of the signing certificate, pinned from the first release
    /// (migrations/0062, security review M10); `None` until then.
    pub signer_sha256: Option<String>,
    /// An `fdroid` app's repo (https, no trailing slash) and package id there (migrations/0094);
    /// `None` on GitHub and manual rows.
    pub fdroid_repo: Option<String>,
    pub fdroid_package: Option<String>,
    /// The stored release's own versionCode, from its APK's manifest (migrations/0139): what a
    /// phone reports once it runs the release (`tracked_apps::catalog_release_installed`). `None`
    /// before it is read or when the APK's can't be.
    pub latest_release_version_code: Option<i64>,
    /// Design 90 (migrations/0141, `catalog_holds`): the stored release's declared permissions
    /// (JSON array, `None` unread), the sensitive names the parent let through for the app (JSON
    /// array, `None` unknown - counted as none), "Ask me before every update", the hours a new
    /// GitHub or F-Droid release waits, the release waiting out that wait (its source's time and
    /// the wait's anchor, UTC RFC 3339) and the release the parent declined.
    pub latest_release_permissions: Option<String>,
    pub accepted_permissions: Option<String>,
    pub always_ask: bool,
    pub release_wait_hours: i64,
    pub waiting_release_tag: Option<String>,
    pub waiting_release_asset_id: Option<i64>,
    pub waiting_release_published_at: Option<String>,
    pub waiting_release_since: Option<String>,
    pub declined_release_tag: Option<String>,
    pub declined_release_asset_id: Option<i64>,
    /// An `fdroid` app follows F-Droid's newest stable build, not the API's suggested version
    /// (migrations/0196, the page's "Newest"; `tracked_apps::fdroid_releases`).
    pub fdroid_newest: bool,
}

impl TrackedApp {
    /// "202609040.apk (326.0 MB)" for the status card, or `None` before the first sync that
    /// recorded it.
    pub fn asset_label(&self) -> Option<String> {
        let name = self.latest_release_asset_name.as_deref()?;
        Some(match self.latest_release_asset_size {
            Some(bytes) => format!("{name} ({:.1} MB)", bytes as f64 / 1_000_000.0),
            None => name.to_string(),
        })
    }
}

/// Singleton row (id always 1) - see migrations/0009_dns_filter.sql.
#[derive(sqlx::FromRow, Clone)]
pub struct DnsFilterSettings {
    /// One of `dns_server::PROVIDERS` or `custom` (design 36; `custom` counts only with a valid pair,
    /// else it reads as `dns_server::DEFAULT_PROVIDER` - `dns_server::valid_pair`).
    pub upstream: String,
    /// The custom server and its backup, stored normalized (`dns_server::DnsServer::normalized`),
    /// '' = not set; write-only in the PWA (migration 0079).
    pub custom_server: String,
    pub custom_backup: String,
    /// Up by one on every change of either value and on Forget; the phone echoes it.
    pub custom_rev: i64,
}

/// Singleton row (id always 1) - see migrations/0018_provisioning_settings.sql. Embedded into
/// every device's QR provisioning payload (handlers::provisioning). The Tailscale key is a one-time
/// key the parent replaces before each phone's setup (security review M12, DEPLOY.md).
#[derive(sqlx::FromRow, Clone, Default)]
pub struct ProvisioningSettings {
    pub server_url: String,
    pub tailscale_auth_key: String,
    /// `android.app.extra.PROVISIONING_LOCALE` in the setup QR, "xx_YY" (migrations/0034,
    /// default "nb_NO"); empty = not sent.
    pub locale: String,
    /// `android.app.extra.PROVISIONING_TIME_ZONE`, an IANA zone id (default "Europe/Oslo");
    /// empty = not sent.
    pub time_zone: String,
}

#[derive(sqlx::FromRow, Clone)]
pub struct DnsBlocklist {
    pub id: i64,
    pub name: String,
    pub url: String,
    pub enabled: bool,
}

/// The lists migration 0009 seeded, by name and address: their names are words (`settings.web_filter.seeded.*`).
/// A list can't be renamed, so one with both is the seeded list; a parent's own keeps its name.
const SEEDED_BLOCKLISTS: [(&str, &str, &str); 4] = [
    (
        "Ads & tracking",
        "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts",
        "settings.web_filter.seeded.ads",
    ),
    (
        "Adult content",
        "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/porn/hosts",
        "settings.web_filter.seeded.adult",
    ),
    (
        "Gambling",
        "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/gambling/hosts",
        "settings.web_filter.seeded.gambling",
    ),
    (
        "Social media",
        "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/social/hosts",
        "settings.web_filter.seeded.social",
    ),
];

/// The seeded "Ads & tracking" list's name and address ([SEEDED_BLOCKLISTS]'s first row): the list a new phone gets
/// on (design 126 C1, `devices::ads_default_override`).
pub const SEEDED_ADS_LIST: (&str, &str) = (SEEDED_BLOCKLISTS[0].0, SEEDED_BLOCKLISTS[0].1);

/// A blocklist's name as a page shows it in `lang` ([SEEDED_BLOCKLISTS]).
pub fn blocklist_name(lang: crate::i18n::Lang, name: &str, url: &str) -> String {
    SEEDED_BLOCKLISTS
        .iter()
        .find(|(seeded, address, _)| *seeded == name && *address == url)
        .map_or_else(
            || name.to_string(),
            |(_, _, key)| crate::i18n::t(lang, key).to_string(),
        )
}

#[derive(sqlx::FromRow, Clone)]
pub struct DnsCustomDomain {
    pub id: i64,
    pub domain: String,
    pub list_type: String,
}

/// One blocked-domain event, self-reported by the device's on-device filter -
/// `blocked_at` is the device's own timestamp, `received_at` is server
/// ingest time (mirrors `DeviceLocation`'s captured_at/received_at split).
/// See migrations/0011_client_side_dns_filtering.sql.
#[derive(sqlx::FromRow, Clone, Serialize)]
pub struct DeviceDnsEvent {
    pub id: i64,
    pub device_id: i64,
    pub domain: String,
    pub category: String,
    pub blocked_at: String,
    pub received_at: String,
}

/// One point in a device's location trail - see migrations/0010_find_my_device.sql.
/// `captured_at` is the device's own fix timestamp, not when the server received it.
#[derive(sqlx::FromRow, Clone, Serialize)]
pub struct DeviceLocation {
    pub id: i64,
    pub device_id: i64,
    pub latitude: f64,
    pub longitude: f64,
    pub accuracy_meters: Option<f64>,
    pub captured_at: String,
    pub received_at: String,
    /// Design 64 step 2 (0093): the phone's provider word and mock flag; NULL for older rows.
    pub provider: Option<String>,
    pub mock: Option<bool>,
    /// When the phone last re-sent the fix as still current (0093, Q-3); NULL = never.
    pub resent_at: Option<String>,
    /// The shutdown whose last position this fix was (0097, RFC 3339); NULL = none.
    pub shutdown_at: Option<String>,
    /// Design 131 (0176): what confirmed a Wi-Fi fix (`gnss`, `link`); NULL for the Wi-Fi alone and every other fix.
    #[sqlx(default)]
    pub fix_check: Option<String>,
    /// When the phone went still, as its last still re-send said (0185, RFC 3339); NULL = not said.
    #[sqlx(default)]
    pub still_since: Option<String>,
}

impl DeviceLocation {
    /// The later of the fix's own time and its last still re-send: what "Here now" counts from.
    pub fn seen_at(&self) -> Option<chrono::DateTime<chrono::Utc>> {
        let captured = crate::display_time::parse_db_utc(&self.captured_at);
        let resent = self
            .resent_at
            .as_deref()
            .and_then(crate::display_time::parse_db_utc);
        captured.max(resent)
    }
}

/// A queued remote command (ring/lock/wipe/locate, design 24b's window commands) - `delivered_at`
/// is set when `policy()` serves it to the device (again at each re-delivery, `deliveries`
/// counts them, `first_delivered_at` keeps the first), `received_at` when the phone confirms it got it (security review L12: before it
/// runs it, so a wipe confirms too), `acknowledged_at`/`result`/`succeeded` when it reports back
/// what it did. See migrations/0010_find_my_device.sql and 0065_command_receipts.sql.
#[derive(sqlx::FromRow, Clone)]
pub struct DeviceCommand {
    pub id: i64,
    pub command: String,
    pub requested_at: String,
    pub delivered_at: Option<String>,
    pub acknowledged_at: Option<String>,
    pub result: Option<String>,
    pub received_at: Option<String>,
    pub deliveries: i64,
    pub first_delivered_at: Option<String>,
    /// `None` for results from before migration 0065 (and launchers that sent none).
    pub succeeded: Option<bool>,
    /// Cancelled before it reached the phone (migration 0068): by the parent on the Locate page,
    /// or by an enrollment into the row ([cancel_reason] "enrolled").
    pub cancelled_at: Option<String>,
    pub cancel_reason: Option<String>,
    /// The parent who asked for it (`admin_users.id`, design 62 §6, migration 0087); `None` for
    /// one the server queued itself and for history from before. Never in the policy JSON.
    pub requested_by: Option<i64>,
}

/// Commands that expire when the phone doesn't fetch them within [COMMAND_EXPIRY_MINUTES] of the
/// request (the user's decision, 2026-10-12): a pause, a ring, its stop or a location update that
/// comes later than that is no longer what the parent asked for. They are never handed out after
/// that - not first, not again (L12's re-delivery). A wipe and a lock wait for the phone however
/// long it takes - a lost phone that comes back weeks later must still be wiped or locked -, and so
/// do design 24b's "Lock again" and "Allow these apps" (not part of the decision).
pub const EXPIRING_COMMANDS: [&str; 4] = ["start_pause", "ring", "stop_ring", "locate"];

/// See [EXPIRING_COMMANDS].
pub const COMMAND_EXPIRY_MINUTES: i64 = 60;

pub fn command_expires(command: &str) -> bool {
    EXPIRING_COMMANDS.contains(&command)
}

/// How long a confirmed command may go without an answer before the page says "No answer".
const UNCONFIRMED_AFTER_MINUTES: i64 = 10;

/// Design 37: Install Now's answer comes after a download and an install, and may wait for a call
/// to end - a confirmed one is "No answer" only after this long.
pub const INSTALL_UPDATE_RECEIVED_MINUTES: i64 = 25 * 60;

/// How long a confirmed command may go without an answer before the page says "No answer": 10
/// minutes, 25 h for Install Now ([INSTALL_UPDATE_RECEIVED_MINUTES]).
pub fn received_overdue_minutes(command: &str) -> i64 {
    if command == crate::install_now::COMMAND {
        INSTALL_UPDATE_RECEIVED_MINUTES
    } else {
        UNCONFIRMED_AFTER_MINUTES
    }
}

/// A phone gets a command it didn't confirm again, at most this many deliveries in all.
pub const MAX_COMMAND_DELIVERIES: i64 = 3;

/// The gap before an unconfirmed command is offered again (the phone confirms within seconds).
pub const REDELIVER_AFTER_MINUTES: i64 = 2;

/// An unconfirmed command is offered again only within this many minutes of its first delivery
/// (QA of the launcher wave, High 1: a stale command must never replay). The phone confirms within
/// seconds of a fetch, the server nudges it [REDELIVER_AFTER_MINUTES] after each delivery, and a
/// phone whose stream is down syncs at least every 15 minutes - so three deliveries fit when the
/// phone is reachable at all, and a ring, a lock or a pause that comes later than that is no longer
/// what the parent asked for. After the window the page says "never confirmed - send it again".
pub const REDELIVER_WINDOW_MINUTES: i64 = 15;

/// A command neither confirmed, answered nor cancelled - the pop's own condition
/// (`device_api::build_policy`). With `delivered_at IS NULL` it is "waiting" (design 59 §2.1): the
/// pop still hands it out for the first time. One fragment, so the two can't drift.
pub const COMMAND_OPEN: &str =
    "received_at IS NULL AND acknowledged_at IS NULL AND cancelled_at IS NULL";

/// When the device bound as `?1` was enrolled (`''` before any): a status report or a command row
/// older than it belongs to an earlier install (design 59 S59-2, S59-3).
pub const ENROLLED_AT: &str =
    "COALESCE((SELECT enrolled_at FROM devices WHERE devices.id = ?1), '')";

fn minutes_since(at: &str, now: chrono::NaiveDateTime) -> Option<i64> {
    chrono::NaiveDateTime::parse_from_str(at, "%Y-%m-%d %H:%M:%S")
        .ok()
        .map(|at| (now - at).num_minutes())
}

impl DeviceCommand {
    /// Past its hour ([EXPIRING_COMMANDS]): never handed out from then on.
    fn past_expiry(&self, now: chrono::NaiveDateTime) -> bool {
        command_expires(&self.command)
            && minutes_since(&self.requested_at, now).is_some_and(|m| m >= COMMAND_EXPIRY_MINUTES)
    }

    /// The Locate page's "Cancel": still waiting for the phone.
    pub fn cancellable(&self, now: chrono::NaiveDateTime) -> bool {
        self.delivered_at.is_none() && self.cancelled_at.is_none() && !self.past_expiry(now)
    }

    /// Whether a phone that confirms commands may still be offered this one again: delivered, not
    /// confirmed, under [MAX_COMMAND_DELIVERIES], within [REDELIVER_WINDOW_MINUTES] of its first
    /// delivery and, for an [EXPIRING_COMMANDS] one, within its hour (the pop in
    /// `device_api::build_policy` applies the same rule, plus the 2-minute gap).
    pub fn redeliverable(&self, now: chrono::NaiveDateTime) -> bool {
        !self.past_expiry(now)
            && self.cancelled_at.is_none()
            && self.received_at.is_none()
            && self.acknowledged_at.is_none()
            && self.deliveries < MAX_COMMAND_DELIVERIES
            && self
                .first_delivered_at
                .as_deref()
                .and_then(|at| minutes_since(at, now))
                .is_some_and(|m| m < REDELIVER_WINDOW_MINUTES)
    }

    /// Where the command stands, for the Locate page's Recent rows (design 31 step 13, M5; the
    /// words are `handlers::locate`'s). Delivery is "the phone fetched it", not "it ran" (security
    /// review L12): the phone confirms every command before running it and gets an unconfirmed one
    /// again, up to [MAX_COMMAND_DELIVERIES]; one that is never confirmed may have been lost, and
    /// the page says so, so the parent sends it again. `now` is UTC, like the stored times.
    pub fn status(&self, now: chrono::NaiveDateTime) -> CommandStatus {
        let at = |text: &str| crate::display_time::parse_db_utc(text);
        if self.result.is_some() {
            let at = self.acknowledged_at.as_deref().and_then(at);
            return if self.succeeded == Some(false) {
                CommandStatus::Failed { at }
            } else if self.command == "wipe" {
                // The system went down under the call ("wiping ..."): as a confirmed erase.
                CommandStatus::Erasing { at }
            } else {
                CommandStatus::Done { at }
            };
        }
        if let Some(cancelled) = &self.cancelled_at {
            // Expired before it was cancelled (an enrollment or a restart cancels those too).
            let expired_first = command_expires(&self.command)
                && chrono::NaiveDateTime::parse_from_str(cancelled, "%Y-%m-%d %H:%M:%S")
                    .ok()
                    .and_then(|at| minutes_since(&self.requested_at, at))
                    .is_some_and(|m| m >= COMMAND_EXPIRY_MINUTES);
            let by = match self.cancel_reason.as_deref() {
                Some("restart") => CancelledBy::Restart,
                Some("enrolled") => CancelledBy::Enrolled,
                Some("replaced") => CancelledBy::Replaced,
                _ => CancelledBy::Parent,
            };
            if expired_first && matches!(by, CancelledBy::Enrolled | CancelledBy::Restart) {
                return CommandStatus::Expired;
            }
            return CommandStatus::Cancelled {
                at: at(cancelled),
                by,
            };
        }
        if let Some(received) = &self.received_at {
            if self.command == "wipe" {
                return CommandStatus::Erasing { at: at(received) };
            }
            return CommandStatus::Received {
                at: at(received),
                overdue: minutes_since(received, now)
                    .is_some_and(|m| m >= received_overdue_minutes(&self.command)),
            };
        }
        let Some(delivered) = &self.delivered_at else {
            if self.past_expiry(now) {
                return CommandStatus::Expired;
            }
            let expires = command_expires(&self.command)
                .then(|| at(&self.requested_at))
                .flatten()
                .map(|asked| asked + chrono::Duration::minutes(COMMAND_EXPIRY_MINUTES));
            return CommandStatus::Waiting { expires };
        };
        // It confirms within seconds: after REDELIVER_AFTER_MINUTES it is offered again, and after
        // the last delivery (or the window) it is lost.
        let unconfirmed =
            if minutes_since(delivered, now).is_none_or(|m| m < REDELIVER_AFTER_MINUTES) {
                Unconfirmed::NotYet
            } else if self.redeliverable(now) {
                Unconfirmed::OfferedAgain
            } else {
                Unconfirmed::Lost
            };
        CommandStatus::Sent {
            at: at(delivered),
            unconfirmed,
        }
    }
}

/// Where a command stands ([DeviceCommand::status]). The times are `None` only for a stored time
/// that doesn't read.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CommandStatus {
    /// The phone answered, and didn't say it failed.
    Done {
        at: Option<chrono::DateTime<chrono::Utc>>,
    },
    /// The phone answered that it failed.
    Failed {
        at: Option<chrono::DateTime<chrono::Utc>>,
    },
    /// Not fetched within [COMMAND_EXPIRY_MINUTES] ([EXPIRING_COMMANDS]): never sent.
    Expired,
    Cancelled {
        at: Option<chrono::DateTime<chrono::Utc>>,
        by: CancelledBy,
    },
    /// The phone confirmed a wipe: it erases now and never answers.
    Erasing {
        at: Option<chrono::DateTime<chrono::Utc>>,
    },
    /// The phone confirmed it, no answer yet; `overdue` after 10 minutes without one (25 h for
    /// Install Now, [received_overdue_minutes]).
    Received {
        at: Option<chrono::DateTime<chrono::Utc>>,
        overdue: bool,
    },
    /// Not fetched yet; an expiring command's end.
    Waiting {
        expires: Option<chrono::DateTime<chrono::Utc>>,
    },
    /// Fetched, not confirmed.
    Sent {
        at: Option<chrono::DateTime<chrono::Utc>>,
        unconfirmed: Unconfirmed,
    },
}

/// Who cancelled a command before it reached the phone (`device_commands.cancel_reason`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CancelledBy {
    /// The parent's Cancel on the Locate page.
    Parent,
    /// The server started (`device_api::end_expiring_at_start`).
    Restart,
    /// A phone was set up into the row.
    Enrolled,
    /// A newer command of its kind (`locate::queue_command`).
    Replaced,
}

/// A fetched command the phone hasn't confirmed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Unconfirmed {
    /// Just fetched; a confirmation comes within seconds.
    NotYet,
    /// Offered again when the phone next syncs.
    OfferedAgain,
    /// Never confirmed: it may not have reached the phone.
    Lost,
}

/// A command's name as the parent knows it (§4.3), never its id: the catalog key of the Locate
/// page's Requests rows, the summary's Activity, Install Now's answer (`locate::command_row` words it).
pub fn command_label(command: &str) -> &'static str {
    match command {
        "ring" => "locate.command.ring",
        "stop_ring" => "locate.command.stop_ring",
        "lock" => "locate.command.lock",
        "locate" => "locate.command.locate",
        "wipe" => "locate.command.wipe",
        "end_windows" => "locate.command.end_windows",
        "start_pause" => "locate.command.start_pause",
        "allow_blocked" => "locate.command.allow_blocked",
        "install_update" => "locate.command.install_update",
        // Design 59: the Child PIN for Android's lock (its answers: `kid_lock::PinAnswer`).
        "set_kid_pin" => "locate.command.set_kid_pin",
        // Security review S-L10: Advanced › Connection's "Leave Tailnet" (`contracts/core/leave_tailnet.json`).
        "leave_tailnet" => "locate.command.leave_tailnet",
        _ => "locate.command.unknown",
    }
}

/// One entry in a device's self-reported installed-app list, used to build
/// the admin UI's allowlist checkboxes from real data instead of asking a
/// parent to type raw Android package names.
///
/// `preinstalled` mirrors the client's own `ApplicationInfo.FLAG_SYSTEM` check (already used
/// there to decide what's controllable at all - see `controllablePackages()`) - it's what lets
/// the unified Apps list tell "can't be uninstalled, only suspended" apps apart from ones this
/// server pushed itself. `#[serde(default)]` since old `device_status.installed_apps_json` rows
/// (an append-only log) predate this field and won't have it - they should read as `false`, not
/// fail to deserialize.
#[derive(Serialize, Deserialize, Clone)]
pub struct InstalledApp {
    pub package_name: String,
    pub label: String,
    #[serde(default)]
    pub preinstalled: bool,
    /// `InstallSourceInfo.installingPackageName` (handy step 7) - `com.android.vending` for an app
    /// from Play.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub installer: Option<String>,
    /// The installed versionCode (2026-10-25, PLAN "Installed versionCode per catalog app in the status
    /// report"): `app_updated` for every catalog app (`tracked_apps::note_app_updates`). Absent from older
    /// launchers; anything but a non-negative integer is none, never a refused report. Stored with the list
    /// in `device_status.installed_apps_json`, so no column of its own.
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient_version_code"
    )]
    pub version_code: Option<i64>,
    /// The installed versionName, clipped to 60 characters at the intake (`device_api::cap_installed_apps`).
    /// Anything but a string is none.
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient_text"
    )]
    pub version_name: Option<String>,
    /// The app's grant keys (camera, location, microphone, contacts; design 127 §3.2) and special accesses as the phone
    /// reads them (design 68 §3.3): only the keys the app
    /// declares, known keys and values only (`app_permissions::AppAccess::of`) - a newer launcher's key is dropped,
    /// never a refused report. Absent for an app with nothing to say.
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "crate::app_permissions::lenient_access"
    )]
    pub access: Option<crate::app_permissions::AppAccess>,
    /// Design 87: the SHA-256 of the app's logo as the phone drew it (128 px PNG), 64 lowercase hex - anything else
    /// is none (`device_api::cap_installed_apps`), never a refused report (R2-M5). Absent = nothing to say this time.
    /// Taken out before the list is stored (`app_logos::take_logos`): it lives in `device_app_logos`.
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient_text"
    )]
    pub logo: Option<String>,
    /// Design 87b: the SHA-256 of the tile the phone draws for the app's Automatic look (128 px PNG; equal to `logo`
    /// for an app without a monochrome layer), kept only with a valid `logo` on the same app, as `logo` is checked.
    /// Taken out with the logo (`app_logos::take_logos`): it lives in `device_app_logos.tile_hash`.
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "lenient_text"
    )]
    pub auto_tile: Option<String>,
    /// A Vibb music package (`music::MUSIC_PACKAGES`) not signed with Vibb One's own key: the phone refuses it (no
    /// bridge, no grants), and Device › Music says so in one orange line. Only `true` counts (anything else is
    /// `false`), and only on a music package (`device_api::cap_installed_apps`); left out when `false`.
    #[serde(
        default,
        skip_serializing_if = "std::ops::Not::not",
        deserialize_with = "lenient_true"
    )]
    pub other_signer: bool,
    /// Design 149 §3: the package lacks `FLAG_INSTALLED` for the phone's user (a system app an OEM's setup or a
    /// `pm uninstall --user 0` left out). Only `true` counts; left out when `false`.
    #[serde(
        default,
        skip_serializing_if = "std::ops::Not::not",
        deserialize_with = "lenient_true"
    )]
    pub not_installed: bool,
    /// Design 149 §3: the phone's latest sync asked Android to install it for the user, and it stayed out. Only `true`
    /// counts, and only beside `not_installed` (`device_api::cap_installed_apps`); left out when `false`.
    #[serde(
        default,
        skip_serializing_if = "std::ops::Not::not",
        deserialize_with = "lenient_true"
    )]
    pub enable_failed: bool,
}

// ---------------------------------------------------------------------
// Device-facing API wire types (plain JSON, no wrapper envelope)
// ---------------------------------------------------------------------

#[derive(Deserialize)]
pub struct EnrollRequest {
    pub enrollment_code: String,
    /// Design 129 §5.1: the new key's attestation chain (standard Base64 DER, leaf first) and its proof
    /// (Base64url DER ECDSA over `vibb-key-v1\n<challenge>\nenroll`). A launcher without a key sends neither.
    #[serde(default)]
    pub chain: Option<Vec<String>>,
    #[serde(default)]
    pub proof: Option<String>,
    /// Design 129b D4: the phone's attempt secret for this code (16 bytes, Base64url), the same on every try.
    #[serde(default)]
    pub attempt: Option<String>,
    /// Design 129b D2: why the phone has no key (`keystore`, `keys_unavailable`, `cap`); unknown reads as `keystore`.
    #[serde(default)]
    pub key_error: Option<String>,
}

#[derive(Serialize)]
pub struct EnrollResponse {
    pub device_id: i64,
    pub device_token: String,
    /// Design 129 S1: `{key_id, state: "observed"}`, or `{state: "refused", reason}` (and `retry_after_s` for
    /// `list_stale`) - the phone enrols on the bearer either way. Absent when no chain came.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub key: Option<serde_json::Value>,
}

#[derive(Serialize)]
pub struct PolicyResponse {
    pub allowlist: Option<Vec<String>>,
    pub kiosk_desired: bool,
    pub lock_task_features: i64,
    pub override_pin_hash: Option<String>,
    pub override_pin_salt: Option<String>,
    pub quick_controls_mask: i64,
    /// Security review S-L5: the Bluetooth page pairs any device (`true`) or only headphones and speakers (`false`,
    /// the default). Always sent; the launcher's `PolicyResponse.bluetoothAnyDevice`.
    pub bluetooth_any_device: bool,
    pub pending_command: Option<PendingCommand>,
    /// Per-device on/off for the on-device DNS filter's VPN piece
    /// (KidVpnService) - see `AppEnforcer.applyVpnRestrictions` on the
    /// client. Defaults true; a parent can turn it off per kid from the
    /// device detail page.
    pub vpn_filter_enabled: bool,
    /// Opaque token summarizing this device's fully-resolved blocklist
    /// (global feeds + this device's overrides + global/device-scoped custom
    /// domains). The client compares this against its last-fetched value and
    /// only calls `GET /api/devices/dns-blocklist` (a potentially 100k+
    /// domain payload) when it actually changes, rather than on every
    /// 2-minute sync. See `handlers::device_api::policy`.
    pub dns_filter_version: String,
    /// Which public resolver the client's on-device filter sends allowed
    /// (non-blocked) queries to first - one of `dns_server::PROVIDERS` (the others
    /// are its fallbacks), mirrors `dns_filter_settings.upstream`.
    pub dns_upstream_provider: String,
    /// The parent's own DNS server and its backup (design 36 §4.1), `null` unless
    /// `dns_filter_settings.upstream` is `custom` with a valid pair - `dns_upstream_provider` is
    /// then the default. Always the key.
    pub dns_upstream: Option<crate::dns_server::DnsUpstream>,
    /// Packages the device should silently uninstall - see migrations/0014_device_pending_uninstalls.sql
    /// and `handlers::devices::toggle_tracked_app`. Populated fresh on every fetch (not a one-shot
    /// queue like `pending_command`); the row backing an entry here is only cleared once a status
    /// report confirms the package is actually gone, so the instruction survives being missed by
    /// any single sync cycle.
    pub packages_to_uninstall: Vec<String>,
    /// Design 149 §2: the parent's ticks on the allowlist, in its order (`system_apps::served`): the phone installs
    /// those that are system apps not installed for its user. Always sent; `[]` for none or an unmanaged phone.
    pub install_system_apps: Vec<String>,
    /// Calls & SMS rules - always present, with an explicit `managed` (QA blocker 3): once a
    /// launcher has had managed calls, it rejects a response without this key, so a rolled-back
    /// or buggy server can't silently unmanage calls. See `handlers::device_api::build_policy`.
    pub call_policy: CallPolicy,
    /// User restrictions while managed - always present with every switch explicit.
    pub hardening: Hardening,
    /// Launcher language and home-grid columns - always present.
    pub launcher_ui: LauncherUi,
    /// Named time rules, the daily screen-time budget and active lifts - always present; the
    /// launcher rejects a response without it once it has had one (handy step 6).
    pub time_policy: crate::time_rules::TimePolicy,
    /// When the phone takes a location fix - always present.
    pub location_policy: crate::time_rules::LocationPolicy,
    /// `LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK` while kiosk is on (handy step 9): the
    /// launcher ORs it in itself, together with the system helpers it pins for emergency calls,
    /// permission dialogs and pickers. A separate key, never a `lock_task_features` bit. The per-device off switch is the
    /// remote kill switch.
    pub block_activity_start: bool,
    /// Handy's own PIN lock (handy step 10): `{pin_hash, pin_salt, pin_length}`, or `null` = lock
    /// off. Always sent. Only ever in this response
    /// (CE storage on the phone) - never in a status report, a log or a page.
    pub kid_lock: Option<KidLock>,
    /// Screen timeout in seconds (migrations/0032), always sent: one of [SCREEN_TIMEOUTS]. The
    /// launcher applies it with `DevicePolicyManager.setSystemSetting(SCREEN_OFF_TIMEOUT)`.
    pub screen_timeout_seconds: i64,
    /// The update fence (handy step 11), always sent: while the launcher installs its own update
    /// every other Home app is suspended and the status bar disabled; `false` also releases a
    /// fence that is up. Missing = off on the launcher.
    pub update_fence: bool,
    /// Notification auto-cancel (handy step 11), always sent: the launcher's listener removes
    /// other apps' nags (not allowed, not essential). Missing = off on the launcher.
    pub notification_auto_cancel: bool,
    /// The boot cover (design 16b), always sent: the launcher arms its own direct-boot-aware Home
    /// at shutdown, shown until the unlock. Missing = off on the launcher.
    pub boot_cover: bool,
    /// The blocked-domain log (cleanup 2026-10-06), always sent: only while it is on does the
    /// launcher record and report blocked domains. Missing = off on the launcher.
    pub dns_log_enabled: bool,
    /// "App updates only on Wi-Fi" (design 13), always sent: catalog apps download only on an
    /// unmetered network, the launcher's own update after 3 days on any non-roaming one. Missing
    /// = off on the launcher.
    pub app_updates_wifi_only: bool,
    /// Vibb music (design 21), always sent: the library version, mobile data, the volume cap and
    /// the Storytel generation (`music::MusicPolicy`). `null` when it couldn't be read - never a
    /// made-up empty library (QA #3); the library itself is `GET /api/devices/music/library`.
    pub music: Option<crate::music::MusicPolicy>,
    /// The lock's glance page (design 25), always sent: `{apps: [{package, show_text}]}` - the apps
    /// whose message notifications the PIN lock's first page shows (missed calls always show), each
    /// with whether its text shows too (design 51) - and `sms`, Meldinger's level `off`/`name`/`text` (design 82 D3).
    /// A failing query sends `apps: []` and `sms: "off"` (fewer rows, never a 500).
    pub lock_glance: crate::lock_glance::LockGlancePolicy,
    /// Dagen (design 69 §4.1), always sent: the phone-wide switches, the parent's choices per calendar and the title
    /// rules (`calendar::CalendarPolicy`). A DB error is a 500 (a missing hide rule would show what the parent hid).
    pub calendar: crate::calendar::CalendarPolicy,
    /// Per-app permissions (design 68, design 127 §3.2), always a list sorted by package:
    /// `[{package_name, camera?, location?, microphone?, contacts?}]`, each key `"deny"` or absent, an entry only with
    /// at least one - the keys the parent switched off on this phone. A failing query is a 500 for the whole policy
    /// (fail closed): a lost list would hand every permission back.
    pub app_permissions: Vec<crate::app_permissions::AppPermission>,
    /// "Media player on the lock screen" (2026-11-04), always a list of package names, sorted: the apps the
    /// parent switched on on this phone, which the lock's media tile then shows as it does a music, video or browser
    /// app (`app_permissions::lock_media_apps`). A failing query sends `[]` (it only hides a tile).
    pub lock_media_apps: Vec<String>,
    /// Design 97: "Roaming" (Mobilnett), `"off"`, `"vibb"` or `"home"`, always sent.
    pub abroad: String,
    /// Design 95 rev. 3: "Mobildata for apper", `"on"` or `"vibb"` (Bare Vibb), always sent.
    pub apps_mobile: String,
    /// Design 95 rev. 3 item 3: Android's mobile-network settings locked on the phone, always sent.
    pub mobile_settings_locked: bool,
    /// Design 126 A5: "Blokker 2G" (`DISALLOW_CELLULAR_2G`), lifted on the phone by the pause; always sent.
    pub block_2g: bool,
    /// Design 126 A5 (2026-11-22): "Tillat 2G i utlandet" - the phone also lifts "Blokker 2G" while registered abroad;
    /// always sent.
    pub allow_2g_abroad: bool,
    /// Advanced › Android Auto: the phone leaves Android Auto visible while its apps are managed (missing = hidden);
    /// always sent.
    pub allow_android_auto: bool,
    /// Design 95 §3.5 (step 95-T2): this server expands heartbeat reports (`status_heartbeat`), `true` unless
    /// `STATUS_HEARTBEAT=off` (`ForkConfig::status_heartbeat`). The
    /// launcher sends hashes and heartbeats only while it says so.
    pub status_heartbeat: bool,
    /// Design 95 §3.5 (code QA M1): the heartbeat's fields this server overlays (`status_heartbeat::HEARTBEAT_FIELDS`);
    /// a launcher sends heartbeats only while its own list is the same.
    pub status_heartbeat_fields: &'static [&'static str],
    /// Design 95 §3.5: this server takes a gzip'd status report (`Content-Encoding: gzip`), always `true`.
    pub status_gzip: bool,
    /// Design 98 §4.4.6: this server takes `POST /api/devices/rule-pause`, so the phone offers Foreldrekode on the
    /// time-rule screen; always `true`.
    pub rule_pause: bool,
    /// Design 102 §6.1: Wi-Fi sign-in (`logins::portal_policy`), always sent.
    pub captive_portal: crate::logins::CaptivePortalPolicy,
    /// Design 102 §6.1: Chrome only for logins (`logins::browser_policy`), `null` while the role is off or Chrome is
    /// ticked as a normal app. Always the key.
    pub login_browser: Option<crate::logins::LoginBrowserPolicy>,
    /// Design 76 D2: the certificate check (`server_tls::policy`), always sent: `{}` while watching (no `enforce`: the
    /// phone keeps its flag), `{"enforce": true}` on, `{"enforce": false}` the parent's off.
    pub server_tls: serde_json::Value,
    /// Design 108 §3.8: app push (`unified_push::policy`), always sent: `on`, `origin`, `regs`, `stopped`, `refresh`.
    pub unified_push: crate::unified_push::UpPolicy,
    /// Design 114 §4.3: `{"ticked": [keys]}`, always sent - the parent steps ticked in the PWA or on the phone, which
    /// the phone leaves out of its flow and its count. Pinned by `policy_json_keys_snapshot`.
    pub setup: crate::setup_status::SetupPolicy,
    /// Design 129 §5.5: the phone's hardware key, `{state, key_id?, spki_sha256?, rotate}` (`device_key::key_answer`),
    /// always sent - only a nudge: `GET /api/devices/key`'s answer is what the phone acts on. Pinned by
    /// `policy_json_keys_snapshot`.
    pub device_key: serde_json::Value,
    /// Design 162 §5: the parents' notes, `{"notes": [{id, text, date, days}]}` (`parent_notes::policy`), always sent;
    /// the phone reads it leniently, note by note. Pinned by `policy_json_keys_snapshot`.
    pub parent_notes: serde_json::Value,
    /// The integrations' keys (`integrations::Integrations::policy`), each at the top level: design 110's `map_links`
    /// (always sent).
    #[serde(flatten)]
    pub integrations: serde_json::Map<String, serde_json::Value>,
}

/// `PolicyResponse.kid_lock`.
#[derive(Serialize, Clone, Debug, PartialEq, Eq)]
pub struct KidLock {
    pub pin_hash: String,
    pub pin_salt: String,
    pub pin_length: i64,
    /// Design 59 §1, always sent; always "android" since design 132 (an older launcher never falls back to its own
    /// lock).
    pub keyguard: &'static str,
    /// The rev of this hash ([DevicePolicy::kid_pin_rev]): the phone names "which PIN" by it.
    pub pin_rev: i64,
}

/// `PolicyResponse.call_policy`. With both modes `unmanaged` the launcher leaves calls and SMS alone (and hands the
/// dialer role back); `contacts` is then empty.
#[derive(Serialize)]
pub struct CallPolicy {
    pub default_country_code: String,
    pub contacts: Vec<PolicyContact>,
    /// Design 73: the emergency menu in the parent's order, always at least one number (default 112 alone), also
    /// while calls are unmanaged. Normalised numbers; an empty name reads "Emergency number" on the phone.
    pub emergency_menu: Vec<crate::emergency::PolicyEntry>,
    /// Design 77 D2: each channel's state, always sent. The launcher, once it has seen them, rejects a policy without
    /// them.
    pub calls_mode: String,
    pub sms_mode: String,
    /// D17: the sender names let through, sorted by their fold.
    pub sms_names: Vec<String>,
    /// D12: the phone's own numbers the parent typed, by SIM slot.
    pub own_numbers: Vec<crate::sms::OwnNumber>,
    /// D10 and design 83: the MMS servers of the SIMs the phone reports, by MCC/MNC - the list's unasked entries and
    /// the parent's allowed ones (`mmsc_hosts::policy`).
    pub mmsc_hosts: Vec<crate::mmsc_hosts::MmscHosts>,
    /// D16: the held ids the parent deleted in the last 24 hours, newest first, at most 100.
    pub sms_held_drop: Vec<String>,
    /// §14: the kid's requests for a new contact of the last 7 days, `[{id, state}]` (`open`, `declined`, `added`).
    pub contact_requests: Vec<crate::handlers::contact_requests::PolicyRow>,
    /// Design 80 D13: "Gruppemeldinger" - group texts allowed at all (migration 0134, default on).
    pub sms_groups: bool,
}

/// One contact as the launcher sees it. `number` is normalised (src/phone.rs) - the launcher
/// normalises the other side of a call and compares strings. `message_app` is already resolved
/// against the device default ("none", "sms", "element" or "signal"); `message_address` is the
/// Matrix ID for "element".
#[derive(Serialize)]
pub struct PolicyContact {
    pub id: i64,
    pub name: String,
    pub number: String,
    pub inbound: bool,
    pub outbound: bool,
    pub show_on_home: bool,
    pub message_app: String,
    pub message_address: Option<String>,
    /// SHA-256 of the contact's photo (`GET /api/devices/contact-photos/{hash}`), or none.
    pub photo: Option<String>,
    /// Design 77 D3: may text the kid (never for an emergency number - anyone can send as one, R2-H1), the kid may
    /// text them, pictures both ways. Always sent.
    pub sms_in: bool,
    pub sms_out: bool,
    pub mms: bool,
}

/// The oldest undelivered [DeviceCommand] for this device (or, for a phone that confirms
/// commands, one it didn't confirm - security review L12), if any - `policy()` marks it delivered
/// the instant it's serialized into a response, so a second poll within
/// [REDELIVER_AFTER_MINUTES] never hands out the same command twice. See
/// `handlers::device_api::policy`.
#[derive(Serialize)]
pub struct PendingCommand {
    pub id: i64,
    pub command: String,
    /// The row's `requested_at` (UTC, "YYYY-MM-DD HH:MM:SS"). With the id it names the command
    /// uniquely, also after a restored backup winds the id counter back or on another server (QA
    /// of the launcher wave, Medium 1): the phone runs a command once by both, and sends it back
    /// with its receipt and result.
    pub requested_at: String,
    /// `allow_blocked` only: the apps the Status card listed, with the keys it showed - the phone
    /// lets out only those, each while its key is still that one (QA of cmd-expiry, Low 1).
    /// Left out for every other command.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub allow: Option<Vec<crate::window_relock::AllowedBlock>>,
    /// `install_update` only (design 37): the launcher release the parent's row showed
    /// (`tag@asset_id`, as `GET /api/devices/apps` names it). The phone installs the newest
    /// release the list advertises when it acts; this is for its log and answer. Left out for
    /// every other command.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub release_tag: Option<String>,
    /// `set_kid_pin` only (design 59 §2.1): the Child PIN's digits, opened from the same policy
    /// row as `kid_lock`'s hash, for a phone in android mode whose last report has
    /// [crate::kid_lock::ANDROID_KEYGUARD_CAPABILITY]. The only place the PIN leaves the server in
    /// plaintext (the answer is `no-store` then). Left out for every other command.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub pin: Option<crate::kid_pin::KidPin>,
}

#[derive(Deserialize)]
pub struct StatusReportRequest {
    pub lock_reason: String,
    pub kiosk_engaged: bool,
    pub installed_apps: Option<Vec<InstalledApp>>,
    pub app_version: Option<String>,
    pub app_version_code: Option<i64>,
    #[serde(default)]
    pub offline_override_used: bool,
    pub location: Option<LocationReport>,
    /// `"ok"` or why the launcher didn't apply a fresh policy - see
    /// migrations/0021_device_status_policy_state.sql.
    #[serde(default)]
    pub policy_state: Option<String>,
    /// The launcher's PIN-gated "pause all restrictions" switch is on.
    #[serde(default)]
    pub restrictions_paused: bool,
    /// The launcher's capability claims (today only `android_keyguard_v1`).
    #[serde(default)]
    pub capabilities: Vec<String>,
    /// The launcher's applied call state (dialer role, restrictions, emergency calls, call-log access), stored as
    /// JSON text. Kept as an opaque value so a newer launcher's extra fields aren't lost.
    #[serde(default)]
    pub call_state: Option<serde_json::Value>,
    /// Design 77: the SMS engine's state (role, mode, counts, hold pools; never a message), through its known keys
    /// (`sms::sanitize_state`).
    #[serde(default)]
    pub sms_state: Option<serde_json::Value>,
    /// The launcher's notification listener (app badges) has access.
    #[serde(default)]
    pub notification_listener_enabled: Option<bool>,
    /// Active rule, screen time used/budget, lifts in force (handy step 6) - stored as JSON text,
    /// opaque like `call_state`.
    #[serde(default)]
    pub time_state: Option<serde_json::Value>,
    /// Play install mode: `{until_ms}` while active.
    #[serde(default)]
    pub install_mode: Option<InstallModeReport>,
    /// The nightly Play update window is in force (Play Store unsuspended, screen off).
    #[serde(default)]
    pub play_window_active: bool,
    /// `false` when the platform refused to suspend the Play Store (it is the package verifier
    /// on GMS phones) - Play is then blocked only while kiosk is on (handy step 9).
    #[serde(default)]
    pub play_store_suspendable: Option<bool>,
    /// Handy's own PIN lock (handy step 10): `{active, inactive, locked, failures,
    /// backoff_until_ms, ...}` - opaque, stored capped. Never unlock times.
    #[serde(default)]
    pub lock_state: Option<serde_json::Value>,
    /// The screen timeout the phone has now (read back after applying the policy's), seconds.
    #[serde(default)]
    pub screen_timeout_seconds: Option<i64>,
    /// The ringer mode (design 18): "normal", "vibrate" or "silent". Absent when unreadable; anything else is stored as NULL (`sound_mode::sanitize_ringer_mode`).
    #[serde(default)]
    pub ringer_mode: Option<String>,
    /// Do Not Disturb (design 18): the interruption filter "all", "priority", "none" or "alarms".
    #[serde(default)]
    pub interruption_filter: Option<String>,
    /// Android's backup service (backup to the Google account) is on, read by the launcher as
    /// device owner; it keeps it off while the phone is managed. Absent when the phone couldn't
    /// read it.
    #[serde(default)]
    pub backup_service_enabled: Option<bool>,
    /// The update fence and the pending launcher update (handy step 11) - opaque, stored
    /// re-serialized and capped (`kiosk_escapes::sanitize_update_fence`).
    #[serde(default)]
    pub update_fence: Option<serde_json::Value>,
    /// What the notification rule removed since the last report (handy step 11) - package and
    /// channel ids with counts, stored capped (`kiosk_escapes::sanitize_notification_cancels`).
    #[serde(default)]
    pub notification_cancels: Option<serde_json::Value>,
    /// The boot cover (design 16b) - opaque, stored re-serialized through the known fields
    /// (`kiosk_escapes::sanitize_boot_cover`).
    #[serde(default)]
    pub boot_cover: Option<serde_json::Value>,
    /// The phone's catalog downloads (design 13): a full snapshot - opaque, stored re-serialized
    /// and capped (`app_downloads::sanitize`).
    #[serde(default)]
    pub app_downloads: Option<serde_json::Value>,
    /// Vibb music (design 21): what the music app last reported through the
    /// launcher - opaque, stored through the known fields only (`music::sanitize_music_state`).
    #[serde(default)]
    pub music_state: Option<serde_json::Value>,
    /// Design 19b: `PowerManager.isIgnoringBatteryOptimizations` for the launcher. Absent when
    /// the phone couldn't read it.
    #[serde(default)]
    pub battery_optimization_exempt: Option<bool>,
    /// QA of the launcher wave, Low 4: the launcher can wipe the phone remotely now - false on
    /// Android 14 until the phone restarts once after the update that declared the wipe policy.
    /// Absent when the phone couldn't tell.
    #[serde(default)]
    pub remote_wipe_ready: Option<bool>,
    /// The launcher's declared device-admin policies Android hasn't granted yet - a policy a
    /// launcher update added may count only after the phone restarts once. Stored through the
    /// known tags only ([admin_policies_json]).
    #[serde(default)]
    pub admin_policies_pending: Option<Vec<String>>,
    /// Design 24b: the last relock of a parent-PIN window - opaque, stored through the known
    /// fields only (`window_relock::sanitize_relock`).
    #[serde(default)]
    pub relock: Option<serde_json::Value>,
    /// Design 24b §3: `{count, last_at_ms}` - boots the launcher didn't see (safe mode, a start
    /// cut short), read leniently (`boot_witness::sanitize`).
    #[serde(default)]
    pub unseen_boots: Option<serde_json::Value>,
    /// Design 24b's fix round (QA High 1): `{admins, accessibility}` of apps outside the allowlist,
    /// while the phone refuses the parent PIN; stored through valid package names only
    /// (`window_relock::sanitize_foreign_access`). Absent = nothing found.
    #[serde(default)]
    pub foreign_access: Option<serde_json::Value>,
    /// Design 24b (fix of 2026-10-12): every app blocked now - a relock's or the install check's -
    /// `[{package_name, signer, reason, found, at_ms}]`, stored through the known fields only
    /// (`window_relock::sanitize_relock_blocks`). Absent = not device owner.
    #[serde(default)]
    pub relock_blocks: Option<serde_json::Value>,
    /// How many apps are blocked in all - `relock_blocks` stops at 16 (QA of cmd-expiry, Low 2).
    #[serde(default)]
    pub relock_blocks_total: Option<i64>,
    /// Design 34 P12: the phone's clock format is the policy's `launcher_ui.clock_format` (true),
    /// it should be but can't be (false), or nothing to apply - "Same as the phone" - (null).
    #[serde(default)]
    pub clock_format_applied: Option<bool>,
    /// Design 36 §4.2: `{rev, in_use, since_ms, reason}` - which of
    /// the parent's servers the phone forwards to, only while its filter runs with Custom. Stored
    /// through the known words only (`dns_server::sanitize_dns_upstream`); never an address.
    #[serde(default)]
    pub dns_upstream: Option<serde_json::Value>,
    /// "Modify system settings" (PLAN fix backlog, 2026-10-24): `Settings.System.canWrite` - the
    /// app-op the touch sounds row and the clock format need. Absent when the phone couldn't
    /// read it.
    #[serde(default)]
    pub write_settings_granted: Option<bool>,
    /// Security review S-L10's fix round: the phone has been on the tailnet (`contracts/core/leave_tailnet.json`'s
    /// `report`).
    #[serde(default)]
    pub tailnet_joined: Option<bool>,
    /// Design 94 §5: `{locked, roaming, country, network, enabled, data_active,
    /// modems}`, raw - cleaned field by field by `mobile_network::clean_roaming`, so nothing in it can fail the report.
    #[serde(default)]
    pub data_roaming: Option<serde_json::Value>,
    /// Design 95 rev. 3: `{enabled, sink, settings_locked}`, raw - cleaned by
    /// `mobile_network::clean_mobile`.
    #[serde(default)]
    pub mobile_data: Option<serde_json::Value>,
    /// Design 116 §3.1: the web filter's state at report time, `{state, down_ms?, period?}`, raw - cleaned by
    /// `mobile_network::clean_vpn_filter`. Absent from an older launcher: nothing raised.
    #[serde(default)]
    pub vpn_filter: Option<serde_json::Value>,
    /// Design 98 §5.1: `{on, going_on, assistant, wifi_kept, last_error,
    /// default_apps_changed, periods}`, raw - cleaned by `airplane_mode::clean`.
    #[serde(default)]
    pub airplane_mode: Option<serde_json::Value>,
    /// Design 99 §6.1: `{shown, hidden, items}`, raw - cleaned by `shortcuts::clean`. A
    /// full-report field, not a heartbeat field.
    #[serde(default)]
    pub shortcuts: Option<serde_json::Value>,
    /// Design 102 §6.2: `{handler, parent_code_set, today, sessions}`, raw - cleaned
    /// by `logins::clean_portal`. A full-report field.
    #[serde(default)]
    pub captive_portal: Option<serde_json::Value>,
    /// Design 102 §6.2: `{package, state, version_name, written_ms, reason,
    /// cleared_ms}`, raw - cleaned by `logins::clean_browser`. A full-report field.
    #[serde(default)]
    pub login_browser: Option<serde_json::Value>,
    /// Design 107 §2: `{all_off, blocked}`, raw - cleaned by
    /// `notification_channels::clean`. A full-report field, not a heartbeat field.
    #[serde(default)]
    pub notification_channels: Option<serde_json::Value>,
    /// `[{package, off}]`: the apps with notification access besides Vibb One, `off` while Vibb has the app hidden or
    /// suspended; raw - cleaned by `notification_listeners::clean`. A full-report field, not a heartbeat field.
    #[serde(default)]
    pub notification_listeners: Option<serde_json::Value>,
    /// Design 115 §2.8: `{held}` - why the phone holds its app-push queue (`no_network`) or `none`; raw, cleaned by
    /// `unified_push::clean_report` into `device_status.up_held`. A full-report field, sent while UP is on.
    #[serde(default)]
    pub unified_push: Option<serde_json::Value>,
    /// Design 110 §7.5: the map links' state on the phone (`{target, target_state, play_services_links, vibb_hosts,
    /// reach}`), raw - the integration cleans it (`integrations::map_links::clean`). A full-report field.
    #[serde(default)]
    pub map_links: Option<serde_json::Value>,
    /// Design 161 D25: today so far, a `ScreenDay` (`contracts/core/screen_time.json`'s `today`), raw - checked by
    /// `screen_time::sanitize_today` into the newest row's `screen_today_json`. A heartbeat field.
    #[serde(default)]
    pub screen_today: Option<serde_json::Value>,
    /// Design 76: the launcher's certificate check (`contracts/core/server_tls_report.json`'s `report`), raw - read
    /// within limits by `server_tls::sanitize`, so nothing in it can fail the report.
    #[serde(default)]
    pub server_tls: Option<serde_json::Value>,
    /// Design 114 §4.1: `{device_owner, mobile_data, location, data_saver, full_screen_intent, fingerprint,
    /// hold_until_ms?, hold_left_ms?}`, raw - cleaned by `setup_status::clean`. A full-report field, not a heartbeat
    /// field.
    #[serde(default)]
    pub setup: Option<serde_json::Value>,
    /// Design 35 §2.5: `{level, charging, low}` from Android's battery broadcast. Anything
    /// that isn't one with a level in 0..=100 is dropped, never the
    /// report ([lenient_battery]).
    #[serde(default, deserialize_with = "lenient_battery")]
    pub battery: Option<BatteryReport>,
    /// Design 64 step 2: fixes the phone took or kept since its last report and hasn't sent (a
    /// crossing's fixes, a report that didn't get through), oldest first, each a
    /// [LocationReport]. Every one goes through [checked_location]; the newest
    /// `zones::MAX_EXTRA_LOCATIONS` are stored, all of them before the zones are judged once
    /// (`zones::intake`). An entry that isn't a fix is dropped, never the report
    /// ([lenient_locations]). A fix's `provider` and `mock` keys are
    /// the phone's (a release build never sends a mock fix); stored since 0093 (`location_provider`).
    #[serde(default, deserialize_with = "lenient_locations")]
    pub extra_locations: Vec<LocationReport>,
    /// Design 64 step 2: `{fences, motion_sensor, location_on, background_location,
    /// mock_ignored}` - the phone's zone watch (`zones::sanitize_zone_watch`, known keys only).
    /// `fences > 0` is what the served interval's floor waits for.
    #[serde(default)]
    pub zone_watch: Option<serde_json::Value>,
    /// Design 69 §4.2: `{readable, calendars: [{key, account_type, name, source, access_level}], rules_skipped}` -
    /// which calendars the phone has, never an event (`calendar::sanitize_report`, stored as
    /// `devices.calendar_report`).
    #[serde(default)]
    pub calendar: Option<serde_json::Value>,
}

/// `StatusReportRequest.extra_locations`: the entries that are a [LocationReport]; anything else
/// (not a list, an entry without a time) is dropped and logged, never the report.
fn lenient_locations<'de, D: serde::Deserializer<'de>>(
    deserializer: D,
) -> Result<Vec<LocationReport>, D::Error> {
    let value = Option::<serde_json::Value>::deserialize(deserializer)?;
    let Some(serde_json::Value::Array(items)) = value else {
        return Ok(Vec::new());
    };
    let total = items.len();
    let fixes: Vec<LocationReport> = items
        .into_iter()
        .filter_map(|item| serde_json::from_value(item).ok())
        .collect();
    if fixes.len() < total {
        tracing::warn!(
            dropped = total - fixes.len(),
            "dropped extra locations that aren't fixes"
        );
    }
    Ok(fixes)
}

/// `StatusReportRequest.battery` (design 35 §2.5): the level in percent, whether the phone charges,
/// and Android's own "battery low" (`EXTRA_BATTERY_LOW`).
#[derive(Deserialize, Debug, Clone, Copy, PartialEq, Eq)]
pub struct BatteryReport {
    pub level: i64,
    pub charging: bool,
    pub low: bool,
}

/// The report's `battery` when it is one with a level in 0..=100, else `None` (logged): a bad
/// reading costs the reading, not the whole report.
fn lenient_battery<'de, D: serde::Deserializer<'de>>(
    deserializer: D,
) -> Result<Option<BatteryReport>, D::Error> {
    let value = Option::<serde_json::Value>::deserialize(deserializer)?;
    Ok(value.filter(|v| !v.is_null()).and_then(|v| {
        let battery = serde_json::from_value::<BatteryReport>(v)
            .ok()
            .filter(|b| (0..=100).contains(&b.level));
        if battery.is_none() {
            tracing::warn!("dropped a status report's battery that isn't one");
        }
        battery
    }))
}

/// `POST /api/devices/power` (design 38 §2): the phone's last shutdown and this boot's start, each
/// optional (the handler wants at least one). Instants, a battery, flags - no address, no text but
/// the shutdown reason, which only names a known word ([crate::parent_events::OffReason]) and is
/// never shown or stored. Pinned by `contracts/core/power_report.json`, which the launcher
/// encodes too.
#[derive(Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct PowerReport {
    #[serde(default)]
    pub off: Option<PowerOff>,
    #[serde(default)]
    pub on: Option<PowerOn>,
}

/// The shutdown the phone saw (`ACTION_SHUTDOWN`).
#[derive(Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct PowerOff {
    pub at_ms: i64,
    pub boot_count: i64,
    #[serde(default, deserialize_with = "lenient_battery")]
    pub battery: Option<BatteryReport>,
    /// `true` a restart, `false` a power-off, absent unknown (the usual case).
    #[serde(default)]
    pub reboot: Option<bool>,
    /// The text after the digit of `sys.shutdown.requested`, when the phone could read it; anything
    /// but a string is no reason.
    #[serde(default, deserialize_with = "lenient_text")]
    pub reason: Option<String>,
    /// 2026-10-25: the newest fix the phone already held at the shutdown (never a fresh one).
    /// Anything that isn't one is no position, never a refused body.
    #[serde(default, deserialize_with = "lenient_power_location")]
    pub location: Option<PowerLocation>,
}

/// The shutdown's last fix as the phone sends it: where, how sure, when it was taken, Android's
/// provider word. Stored as a fix of the phone (`device_api::power`, through
/// [checked_location]) and carried in the `phone_off` event's parameters - never in its words.
#[derive(Deserialize, Serialize, Debug, Clone, PartialEq)]
pub struct PowerLocation {
    pub lat: f64,
    pub lng: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub accuracy_m: Option<f64>,
    pub at_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub provider: Option<String>,
    /// Design 131: what confirmed a Wi-Fi fix (`gnss`, `link`); stored through [fix_check].
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub check: Option<String>,
}

/// Compared only in tests and plans; the coordinates are never NaN once checked.
impl Eq for PowerLocation {}

impl PowerLocation {
    /// As a status report's fix, for [checked_location] and the store: `captured_at` is the
    /// instant in RFC 3339 (an instant out of range is none).
    pub fn as_report(&self) -> Option<LocationReport> {
        let at = chrono::DateTime::from_timestamp_millis(self.at_ms)?;
        Some(LocationReport {
            latitude: self.lat,
            longitude: self.lng,
            accuracy_meters: self.accuracy_m,
            captured_at: at.to_rfc3339_opts(chrono::SecondsFormat::Millis, true),
            provider: self.provider.clone(),
            mock: None,
            age_ms: None,
            check: self.check.clone(),
        })
    }
}

/// The shutdown's `location` when it reads as one, else `None` (logged): a bad position costs the
/// position, not the shutdown.
fn lenient_power_location<'de, D: serde::Deserializer<'de>>(
    deserializer: D,
) -> Result<Option<PowerLocation>, D::Error> {
    let value = Option::<serde_json::Value>::deserialize(deserializer)?;
    Ok(value.filter(|v| !v.is_null()).and_then(|v| {
        let location = serde_json::from_value::<PowerLocation>(v).ok();
        if location.is_none() {
            tracing::warn!("dropped a shutdown's location that isn't one");
        }
        location
    }))
}

/// The boot the launcher's first process start of it saw.
#[derive(Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct PowerOn {
    pub at_ms: i64,
    pub boot_count: i64,
    #[serde(default, deserialize_with = "lenient_battery")]
    pub battery: Option<BatteryReport>,
    /// Design 59 §1: when the phone's storage first unlocked in this boot (the Child PIN typed in
    /// android mode); anything but a whole number is `None`, never a refused body.
    #[serde(default, deserialize_with = "lenient_ms")]
    pub unlocked_at_ms: Option<i64>,
}

/// A whole number, else `None`.
fn lenient_ms<'de, D: serde::Deserializer<'de>>(deserializer: D) -> Result<Option<i64>, D::Error> {
    let value = Option::<serde_json::Value>::deserialize(deserializer)?;
    Ok(value.and_then(|v| v.as_i64()))
}

/// A string, else `None` (a number or an object is no text, never a refused body).
fn lenient_text<'de, D: serde::Deserializer<'de>>(
    deserializer: D,
) -> Result<Option<String>, D::Error> {
    let value = Option::<serde_json::Value>::deserialize(deserializer)?;
    Ok(value.and_then(|v| v.as_str().map(str::to_string)))
}

/// `true` only for JSON `true` (anything else, `null` or missing is `false`, never a refused report).
fn lenient_true<'de, D: serde::Deserializer<'de>>(deserializer: D) -> Result<bool, D::Error> {
    let value = Option::<serde_json::Value>::deserialize(deserializer)?;
    Ok(value.and_then(|v| v.as_bool()).unwrap_or(false))
}

/// A non-negative integer (an Android versionCode), else `None` - a string, a fraction or a
/// negative number is no code, never a refused report.
fn lenient_version_code<'de, D: serde::Deserializer<'de>>(
    deserializer: D,
) -> Result<Option<i64>, D::Error> {
    let value = Option::<serde_json::Value>::deserialize(deserializer)?;
    Ok(value.and_then(|v| v.as_i64()).filter(|code| *code >= 0))
}

/// `StatusReportRequest.install_mode`.
#[derive(Deserialize, Debug, Clone, Copy)]
pub struct InstallModeReport {
    pub until_ms: i64,
}

/// Attached to a status report whenever the device has a location reading
/// available - on every regular heartbeat, not just after a `locate` command
/// (see kids-launcher-mdm's `MdmSyncWorker`) - so the trail on the admin map
/// stays reasonably fresh without needing repeated explicit requests.
#[derive(Deserialize, Default)]
pub struct LocationReport {
    pub latitude: f64,
    pub longitude: f64,
    pub accuracy_meters: Option<f64>,
    pub captured_at: String,
    /// Design 64 step 2: Android's provider of the fix (`gps`, `network`, `fused`), stored through
    /// [location_provider] only.
    #[serde(default)]
    pub provider: Option<String>,
    /// Design 64 step 2: `Location.isMock` - only a debug launcher sends `true` (a release one
    /// ignores a mock fix); stored as it is, never judged differently.
    #[serde(default)]
    pub mock: Option<bool>,
    /// How old the fix was when the phone sent it, from its elapsed realtime: the fix is stored at the receipt minus
    /// this ([checked_location_at]), whatever the phone's clock says. Absent for a fix whose age the phone lost (one
    /// kept across a reboot).
    #[serde(default)]
    pub age_ms: Option<i64>,
    /// Design 131: what confirmed a Wi-Fi fix - `gnss` (a satellite fix agreed) or `link` (the phone was on a saved
    /// network linked to a zone the fix is surely inside); absent for the Wi-Fi alone. Stored through [fix_check] only.
    #[serde(default)]
    pub check: Option<String>,
}

/// The Wi-Fi providers whose fixes carry a check (design 131): the phone's own learned places and Apple's positions.
pub const WIFI_PROVIDERS: &[&str] = &["vibb_wifi", "vibb_apple"];

/// A fix's check as stored (migration 0176): `gnss` or `link` on a Wi-Fi provider ([WIFI_PROVIDERS]), nothing for
/// anything else - another word, another provider, none.
pub fn fix_check(provider: Option<&str>, check: Option<&str>) -> Option<&'static str> {
    let provider = location_provider(provider)?;
    if !WIFI_PROVIDERS.contains(&provider.as_str()) {
        return None;
    }
    match check? {
        "gnss" => Some("gnss"),
        "link" => Some("link"),
        _ => None,
    }
}

/// A fix's provider as stored (migration 0093): a short lowercase word - 1 to 16 of `a-z`, `0-9`,
/// `_`, `-` - or nothing. Shown only in the Locate page's newest-fix title.
pub fn location_provider(provider: Option<&str>) -> Option<String> {
    let word = provider?.trim();
    (!word.is_empty()
        && word.len() <= 16
        && word
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-'))
    .then(|| word.to_string())
}

/// [checked_location_at] received now.
pub fn checked_location(loc: &LocationReport) -> Option<String> {
    checked_location_at(loc, chrono::Utc::now())
}

/// The oldest age a fix may carry: anything older is no fix the phone could still hold.
pub const MAX_FIX_AGE_MS: i64 = 400 * 24 * 3_600_000;

/// The fix's time as stored (`YYYY-MM-DDTHH:MM:SS.mmmZ`, so text order is time order), or `None`
/// when the report isn't a real fix (security review H2): `captured_at` must be RFC 3339 (the
/// launcher sends `Instant.toString()`), latitude within +-90, longitude within +-180, the
/// accuracy finite and not negative. With an `age_ms` (0 up to [MAX_FIX_AGE_MS]) the time is `received` minus
/// it - the phone's own clock, ahead or behind, doesn't move it; all the fixes of one report hang off one
/// `received`, so they keep their order. Without one the phone's `captured_at` is the time, and one more than
/// [MAX_FIX_AHEAD_MINUTES] ahead of `received` is dropped.
pub fn checked_location_at(
    loc: &LocationReport,
    received: chrono::DateTime<chrono::Utc>,
) -> Option<String> {
    let claimed = valid_fix_time(loc)?;
    let time = match loc.age_ms {
        Some(age) if (0..=MAX_FIX_AGE_MS).contains(&age) => {
            received - chrono::Duration::milliseconds(age)
        }
        Some(_) => return None,
        None => claimed,
    };
    // A fix from the future would stay "the newest" for good: the map's last-seen point, never
    // pruned (QA of the security wave, Low 3). The launcher sends when the fix was taken; a few
    // minutes cover a phone clock that runs ahead.
    if time > received + chrono::Duration::minutes(MAX_FIX_AHEAD_MINUTES) {
        return None;
    }
    Some(stored_fix_time(time))
}

/// The shutdown's fix (sent after the reboot, its age lost): the phone's `captured_at`, and one ahead of `received`
/// is stamped at `received` - kept, never dropped; its `phone_offset_ms` says how far ahead it was.
pub fn checked_shutdown_location(
    loc: &LocationReport,
    received: chrono::DateTime<chrono::Utc>,
) -> Option<String> {
    let claimed = valid_fix_time(loc)?;
    Some(stored_fix_time(claimed.min(received)))
}

/// The stored form of a fix's time.
fn stored_fix_time(time: chrono::DateTime<chrono::Utc>) -> String {
    time.format("%Y-%m-%dT%H:%M:%S%.3fZ").to_string()
}

/// The phone's claimed time minus the stored one (the `phone_offset_ms` column): a fix's identity is its place and
/// the time the phone named, stored minus this ([crate::zones::store_fix]).
pub fn phone_offset_ms(loc: &LocationReport, stored: &str) -> Option<i64> {
    let claimed = chrono::DateTime::parse_from_rfc3339(loc.captured_at.trim()).ok()?;
    let stored = chrono::DateTime::parse_from_rfc3339(stored).ok()?;
    Some((claimed - stored).num_milliseconds())
}

/// The place, accuracy and the phone's own time of a fix, when it is a real one.
fn valid_fix_time(loc: &LocationReport) -> Option<chrono::DateTime<chrono::Utc>> {
    let finite_in = |value: f64, limit: f64| value.is_finite() && value.abs() <= limit;
    if !finite_in(loc.latitude, 90.0) || !finite_in(loc.longitude, 180.0) {
        return None;
    }
    if loc
        .accuracy_meters
        .is_some_and(|accuracy| !accuracy.is_finite() || accuracy < 0.0)
    {
        return None;
    }
    if loc.captured_at.len() > 64 {
        return None;
    }
    let time = chrono::DateTime::parse_from_rfc3339(loc.captured_at.trim())
        .ok()?
        .with_timezone(&chrono::Utc);
    Some(time)
}

/// How far past the server's time a location fix's `captured_at` may be.
pub(crate) const MAX_FIX_AHEAD_MINUTES: i64 = 5;

#[derive(Deserialize)]
pub struct CommandResultRequest {
    pub command_id: i64,
    pub success: bool,
    pub message: Option<String>,
    /// [PendingCommand::requested_at] as the phone got it: when sent, the answer counts only for
    /// that command (a restored or another server may reuse the id).
    #[serde(default)]
    pub requested_at: Option<String>,
}

/// `POST /api/devices/command-receipt`: the phone got the command and is about to run it (security
/// review L12) - sent before anything runs, so a wipe confirms too.
#[derive(Deserialize)]
pub struct CommandReceiptRequest {
    pub command_id: i64,
    /// As [CommandResultRequest::requested_at].
    #[serde(default)]
    pub requested_at: Option<String>,
}

/// Reported by the device during a tracked app's download, or once if the install ultimately
/// fails - see migrations/0019_device_install_progress.sql, 0020_device_install_failed.sql, and
/// `handlers::device_api::install_progress`. `percent` is meaningless when `failed` is true (the
/// device sends 0); kept as a plain required field rather than `Option` since every call site
/// already has a value on hand either way.
#[derive(Deserialize)]
pub struct InstallProgressReport {
    pub tracked_app_id: i64,
    pub percent: i64,
    #[serde(default)]
    pub failed: bool,
    /// Why it failed (upstream review 2026-11-20): kept only as `install_failure::clean` allows,
    /// any JSON here - a sentence, a number - is no reason, never a refused report.
    #[serde(default)]
    pub reason: Option<serde_json::Value>,
}

/// One blocked-domain event as reported by the device - see
/// `POST /api/devices/dns-events` and migrations/0011_client_side_dns_filtering.sql.
/// The client already knows which category caused the block (it evaluated
/// the domain against its own locally-cached, categorized list), so this
/// carries that through rather than the server re-deriving it.
#[derive(Deserialize)]
pub struct DnsEventReport {
    pub domain: String,
    pub category: String,
    pub blocked_at: String,
}

/// A category is kept to this many characters.
pub const DNS_CATEGORY_MAX: usize = 64;

impl DnsEventReport {
    /// The event as stored (security review L3), `(domain, category, blocked_at)`; `None` when the
    /// domain isn't a hostname. The domain lowercased without a trailing dot, at most 253
    /// characters in labels of 1-63 letters, digits, `-` or `_`; the category without control
    /// characters, trimmed, at most [DNS_CATEGORY_MAX] characters (the name of what the phone
    /// matched: "Custom", a blocklist's category this server sent, or one the phone names itself,
    /// such as "Secure DNS server"); `blocked_at` as UTC `YYYY-MM-DDTHH:MM:SS.mmmZ`, clamped to
    /// the log's retention before `received` (an event queued while the phone was offline keeps
    /// its own time, QA L-d) and 5 minutes after it (`received` when it isn't RFC 3339).
    pub fn checked(
        &self,
        received: chrono::DateTime<chrono::Utc>,
    ) -> Option<(String, String, String)> {
        let domain = self
            .domain
            .trim()
            .trim_end_matches('.')
            .to_ascii_lowercase();
        let label_ok = |label: &str| {
            (1..=63).contains(&label.len())
                && label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
        };
        if domain.len() > 253 || !domain.split('.').all(label_ok) {
            return None;
        }
        let category: String = self
            .category
            .chars()
            .filter(|c| !c.is_control())
            .collect::<String>()
            .trim()
            .chars()
            .take(DNS_CATEGORY_MAX)
            .collect();
        let oldest = received - chrono::Duration::days(crate::retention::DNS_LOG_RETENTION_DAYS);
        let newest = received + chrono::Duration::minutes(5);
        let blocked_at = chrono::DateTime::parse_from_rfc3339(self.blocked_at.trim())
            .map(|t| t.with_timezone(&chrono::Utc).clamp(oldest, newest))
            .unwrap_or(received);
        Some((
            domain,
            category,
            blocked_at.format("%Y-%m-%dT%H:%M:%S%.3fZ").to_string(),
        ))
    }
}

/// Response body for `GET /api/devices/dns-blocklist` - this device's fully
/// resolved effective blocklist, grouped by category rather than a flat
/// domain->category map, since at ~100k+ domains a flat JSON object would
/// repeat far more per-key overhead (quoted key + colon per domain) than
/// writing the category name once per group.
#[derive(Serialize)]
pub struct DnsBlocklistCategory {
    pub category: String,
    pub domains: Vec<String>,
}

#[derive(Serialize)]
pub struct TrackedAppUpdate {
    pub id: i64,
    /// The admin-facing name from the Apps catalog (e.g. "Tailscale") - used client-side for the
    /// install-progress notification, since [package_name] can no longer be relied on to be
    /// present or human-meaningful.
    pub name: String,
    /// Kept for the admin's own reference and for backward compat with
    /// already-installed older client builds that still key their local
    /// install-state tracking off it - no longer load-bearing on the server
    /// side, and may be empty (see tracked_apps_add.html - typing a real
    /// Android package name is optional now). A current client keys off
    /// [id]/[is_launcher] instead - see kids-launcher-mdm's
    /// `MdmSyncWorker.checkForTrackedAppUpdates`.
    pub package_name: String,
    pub release_tag: String,
    pub download_url: String,
    pub is_launcher: bool,
    /// SHA-256 (hex) of the file `download_url` serves (design 13 QA #2), `null` until the server
    /// has computed it: the phone checks the whole download against it before installing.
    pub sha256: Option<String>,
    /// SHA-256 (lower-case hex) of the certificate the app is signed with, pinned from its first
    /// release (security review M10); `null` until then. With [package_name] (also pinned from
    /// the APK when the catalog didn't have it), what the phone checks the APK against before it
    /// installs it (the launcher's side comes with its security wave).
    pub signer_sha256: Option<String>,
}

/// The device-admin policies the launcher may report as not granted yet, with what the phone
/// can't do until it restarts once (the wipe has its own line on the Locate page).
const ADMIN_POLICY_EFFECTS: [(&str, &str); 4] = [
    (
        "disable-keyguard-features",
        "device.advanced.play.effect.keyguard_features",
    ),
    ("disable-camera", "device.advanced.play.effect.camera"),
    (
        "limit-password",
        "device.advanced.play.effect.limit_password",
    ),
    ("force-lock", "device.advanced.play.effect.force_lock"),
];

/// `StatusReportRequest.admin_policies_pending` as stored: the known tags only (the wipe's too),
/// `None` when the phone sent none.
pub fn admin_policies_json(pending: Option<&Vec<String>>) -> Option<String> {
    let pending = pending?;
    let known: Vec<&str> = ADMIN_POLICY_EFFECTS
        .iter()
        .map(|(tag, _)| *tag)
        .chain(["wipe-data"])
        .filter(|tag| pending.iter().any(|p| p == tag))
        .collect();
    serde_json::to_string(&known).ok()
}

/// What the launcher can't do yet while its admin lacks policies Android grants at the next
/// restart (an Android 16 emulator refused the lock-screen camera switch that way): "Restart the
/// phone once" (an Attention row, and Advanced › App screens with these), as keys. Empty: nothing pending.
pub fn admin_policy_effects(json: Option<&str>) -> Vec<&'static str> {
    let Some(pending) = json.and_then(|j| serde_json::from_str::<Vec<String>>(j).ok()) else {
        return Vec::new();
    };
    ADMIN_POLICY_EFFECTS
        .iter()
        .filter(|(tag, _)| pending.iter().any(|p| p == tag))
        .map(|(_, effect)| *effect)
        .collect()
}

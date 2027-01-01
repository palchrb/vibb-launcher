package com.kidslauncher.mdm.server.dto

import com.kidslauncher.mdm.timerules.TimePolicy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Response from `GET /api/devices/policy`. [allowlist] null means unmanaged ("no restriction");
 * `[]` means nothing is allowed (see [com.kidslauncher.mdm.server.computeEnforcementPlan]). Minute
 * fields are minutes-since-midnight, same representation [com.kidslauncher.mdm.server.KidModeEnforcer]
 * already expects - null or a matching start/end means "no restriction" for that window.
 * [kioskDesired] is the server-authoritative kiosk switch: the admin site sets it, the device
 * applies it automatically on its next sync - there is no on-device way to change it.
 * [lockTaskFeatures] is the raw bitmask for `DevicePolicyManager.setLockTaskFeatures` (0 = every
 * system-chrome feature disabled while pinned, matching this app's previous hardcoded behavior).
 * [overridePinHash]/[overridePinSalt] back the offline override PIN (see [com.kidslauncher.mdm.ui.LockActivity])
 * - both null means no PIN is configured for this device.
 * [quickControlsMask] is the raw bitmask for which switches show up on the launcher's
 * swipe-left-from-home "Quick Controls" screen (1 = WiFi, 2 = Bluetooth, 4 = brightness) - see
 * [com.kidslauncher.mdm.ui.kidsettings.KidSettingsActivity].
 * [pendingCommand] is Find My Device's remote-command queue (ring/lock/wipe) - see
 * [com.kidslauncher.mdm.server.LocateCommands] and [MdmSyncWorker]'s dispatch of it.
 * [dnsFilterVersion]/[dnsUpstreamProvider] are the on-device DNS filtering fields - see
 * [com.kidslauncher.mdm.server.DnsFilterEngine]. The standalone-Tailscale-app fields
 * (`requireTailscale`/`tailscaleExitNodeId`) and the DoT-to-Pi Private DNS field
 * (`forcePrivateDnsToPi`) that used to live here are gone along with the code that read them - see
 * this repo's CLAUDE.md for the on-device-filtering/embedded-tsnet migration this was part of.
 * [vpnFilterEnabled] is a per-device admin toggle for [com.kidslauncher.mdm.server.KidVpnService]
 * itself (not a blocklist/domain setting) - see [com.kidslauncher.mdm.server.AppEnforcer.applyVpnRestrictions].
 * Defaults true; a parent can turn off ad/content filtering for a specific kid's device entirely.
 * [packagesToUninstall] are packages the admin unchecked in the "Apps to install" list while they
 * were still on the device - [MdmSyncWorker] uninstalls each silently (Device Owner privilege, no
 * confirmation dialog) on every sync where this is non-empty; the server clears an entry once a
 * later status report confirms the package is actually gone, not on any client-side acknowledgement.
 * [callPolicy] is the calls & SMS rules ([CallPolicy]); `null` when missing.
 * [hardening] is the phone-hardening switches ([HardeningPolicy]); `null` means every switch's
 * default. [launcherUi] is the parent's language and home-grid choice
 * ([LauncherUi]); `null` means the defaults. [timePolicy] is the named time rules,
 * daily budget and the parent's lifts (handy step 6); `null` means no rules. Once a phone has had one, a
 * response without it is rejected ([com.kidslauncher.mdm.server.judgeFresh]). [locationPolicy]: when location
 * goes into the status report; `null` reads as on request ([com.kidslauncher.mdm.server.enforcedLocationPolicy]). Kept
 * by [com.kidslauncher.mdm.server.LastEnforcedPlan] (security review P-M1).
 * A 0.19 server's `push` (FCM, removed in design 19) is an unknown key and ignored.
 * [kidLock]: the Child PIN (step 10; design 132: Android's lock holds it, set by `set_kid_pin`).
 */
@Serializable
data class PolicyResponse(
    val allowlist: List<String>? = null,
    val kioskDesired: Boolean = false,
    val lockTaskFeatures: Long = 0,
    val overridePinHash: String? = null,
    val overridePinSalt: String? = null,
    val quickControlsMask: Long = 0,
    /** Security review S-L5: Kid Settings' Bluetooth page pairs any device (`true`), or only headphones and speakers
     * (`false`, also when missing) - [com.kidslauncher.mdm.server.btPairOffered]. */
    val bluetoothAnyDevice: Boolean = false,
    val pendingCommand: PendingCommand? = null,
    val vpnFilterEnabled: Boolean = true,
    val dnsFilterVersion: String? = null,
    val dnsUpstreamProvider: String = "quad9",
    /** The parent's own DNS server and its backup (design 36 §4.1): `{kind, url | host+port, rev,
     * backup: {kind, url | host+port}}`, or `null` (missing) = forward to
     * [dnsUpstreamProvider], which the server then sends as its default. Raw JSON read field by
     * field by [com.kidslauncher.mdm.server.customUpstreamFrom], so nothing in it - a future kind,
     * a wrong type - can fail the policy (like [music]); anything it can't use is the provider.
     * Kept in the pref `dns_upstream_custom` with the policy (design 36 §5.1). */
    val dnsUpstream: kotlinx.serialization.json.JsonElement? = null,
    val packagesToUninstall: List<String> = emptyList(),
    /** Design 149 §2: the packages the parent turned on, on the allowlist ([com.kidslauncher.mdm.server.systemAppsToEnable]
     * installs those that are system apps not installed for this user). Missing (an older server) is none. */
    val installSystemApps: List<String> = emptyList(),
    val callPolicy: CallPolicy? = null,
    val hardening: HardeningPolicy? = null,
    val launcherUi: LauncherUi? = null,
    val timePolicy: TimePolicy? = null,
    val locationPolicy: LocationPolicy? = null,
    /** `LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK` in kiosk (handy step 9) - our server
     * always sends it; the per-device off switch is the remote kill switch (QA 09 #4). Missing
     * (a server without migration 0029) = **off** (qa-09-code #7): such a server has no off
     * switch, and without the bit kiosk keeps AOSP's system-dialer exemption - emergency and
     * the kill switch win over the extra lockdown. */
    val blockActivityStart: Boolean = false,
    /** Handy's own PIN lock (step 10): the kid's PIN hash, or `null` = no lock. Never copied to
     * device-protected storage, logs or the status report. */
    val kidLock: KidLock? = null,
    /** The parent's screen timeout in seconds (15/30/60/120/300/600), applied by
     * [com.kidslauncher.mdm.server.ScreenTimeout]; `null` = the phone's own
     * setting is left alone. */
    val screenTimeoutSeconds: Int? = null,
    /** The update fence (handy step 11): while our own update is installed every other Home is
     * suspended and the status bar disabled. Missing = **off**; off also releases
     * a fence that is up. Not in [com.kidslauncher.mdm.server.LastEnforcedPlan]: with no usable
     * cache the fence is off. */
    val updateFence: Boolean = false,
    /** Other apps' nags are cancelled by our notification listener (handy step 11). Missing =
     * **off**; not in the last-enforced plan, so with an unknown policy nothing is
     * cancelled. */
    val notificationAutoCancel: Boolean = false,
    /** The boot cover (design 16b): our own direct-boot-aware HOME with the Vibb mark from the boot
     * animation to the unlock, instead of the stock launcher. Missing = **off**;
     * not in the last-enforced plan, so with an unknown policy the cover stays off. */
    val bootCover: Boolean = false,
    /** The blocked-domain log (cleanup 2026-10-06): only while this is on does the launcher record
     * and report blocked domains. Missing = **off**. */
    val dnsLogEnabled: Boolean = false,
    /** "App updates only on Wi-Fi" (design 13): catalog apps download on an unmetered network
     * only, our own update after 3 days on any non-roaming one. Missing or `null` =
     * **off**; nullable so nothing the server sends here can fail the policy.
     * The offline override and the pause don't lift it - it guards data, not the kid. */
    val appUpdatesWifiOnly: Boolean? = null,
    /** Vibb music (design 21): the server's `{library_version, mobile_data, stream_mobile_data,
     * download_mobile_data, volume_cap_pct, storage_limit_gb, storytel_generation, spotify}` (design 30
     * adds the switches and the limit; `mobile_data` = both); `null` when the
     * server couldn't read the library (then the music app keeps what it has - never an empty library).
     * Carried as raw JSON so nothing in it can fail the policy, and read field by field:
     * [com.kidslauncher.mdm.music.musicPolicy] for the music sync, and
     * [com.kidslauncher.mdm.music.musicSpotify] for `spotify` (design 26c §6.2: this phone plays
     * Spotify, so the DNS filter exempts Spotify's hosts; absent = false). Since 2026-11-01
     * `spotify_diag_until` too (Device › Advanced's Spotify diagnostic log; read leniently by
     * [com.kidslauncher.mdm.music.spotifyDiagUntil], handed to the music app as `spotify_diag_until`).
     * Not in [com.kidslauncher.mdm.server.LastEnforcedPlan]. */
    val music: kotlinx.serialization.json.JsonElement? = null,
    /** The lock's glance page (design 25): `{apps: [{package, show_text}, ...]}` - the apps whose
     * messages show on the PIN lock's first page, each with whether its text shows too (design 51). Raw JSON read field
     * by field by [com.kidslauncher.mdm.badges.lockGlancePolicy], so nothing in it can fail the
     * policy (like [music] and `app_display`). Missing = unknown, missed calls only (QA Low 11). Not in
     * [com.kidslauncher.mdm.server.LastEnforcedPlan]. */
    val lockGlance: kotlinx.serialization.json.JsonElement? = null,
    /** Dagen (design 69 §4.1): `{on_home, kid_adds, glance_next, lock_reminders, calendars: [{key, shown, remind,
     * remind_minutes, writable_for_kid}], rules: [{id, calendar, field, match, pattern, action, text}]}`. Raw JSON read
     * field by field by [com.kidslauncher.mdm.day.calendarPolicy], so nothing in it can fail the policy. Missing =
     * unknown, Dagen off - as without a usable cache, since it is not in [com.kidslauncher.mdm.server.LastEnforcedPlan]. */
    val calendar: kotlinx.serialization.json.JsonElement? = null,
    /** Design 162 §5: the parents' notes, `{"notes": [{id, text, date, days}]}`. Raw JSON read note by note by
     * [com.kidslauncher.mdm.notes.parentNotesPolicy], so nothing in it can fail the policy; missing = no notes. */
    val parentNotes: kotlinx.serialization.json.JsonElement? = null,
    /** Design 76 D2: `{"enforce": true}` (the server's `on`), `{"enforce": false}` (the parent's off) or `{}` (the
     * server's `watching`: keep the flag, R-1); absent for a launcher without
     * `server_pin_v1`. Raw JSON read by [com.kidslauncher.mdm.server.enforceOf], so nothing in it can fail the
     * policy; taken only by the sync's fresh fetch with that response's handshake ([com.kidslauncher.mdm.server.nextFlag]),
     * never from the cache. Not in [com.kidslauncher.mdm.server.LastEnforcedPlan]. */
    val serverTls: kotlinx.serialization.json.JsonElement? = null,
    /** Per-app permissions (design 68 §3.1, design 127 §3.2): `[{package_name, camera?, location?, microphone?,
     * contacts?}]`, each key `"deny"` or absent - the keys the parent switched off per app on this phone. Raw JSON read
     * field by field by
     * [com.kidslauncher.mdm.server.appPermissionsOf], so nothing in it can fail the policy; missing or not a list
     * (a `Fallback`) means "touch nothing". Not in `LastEnforcedPlan`: a denial lives in Android's
     * grant state. */
    val appPermissions: kotlinx.serialization.json.JsonElement? = null,
    /** "Show as a media player on the lock screen" (the server's Device › Apps › Permissions, 2026-11-04): `[package]`,
     * the apps the parent switched on on this phone - the lock's media tile counts them as media apps
     * ([com.kidslauncher.mdm.music.lockMediaApp]). Raw JSON read by [com.kidslauncher.mdm.music.lockMediaAppsOf], so
     * nothing in it can fail the policy; missing or not a list (a `Fallback`) = none. Not in
     * `LastEnforcedPlan`. */
    val lockMediaApps: kotlinx.serialization.json.JsonElement? = null,
    /** Design 97: "I utlandet", `"off"`, `"vibb"` or `"home"`; read through [com.kidslauncher.mdm.server.abroadChoice]
     * (missing or an unknown value = Ingen data). Kept by [com.kidslauncher.mdm.server.LastEnforcedPlan]. */
    val abroad: String? = null,
    /** Design 95 rev. 3: "Mobildata for apper" - `"on"` or `"vibb"` (Bare Vibb: only Vibb uses cellular,
     * [com.kidslauncher.mdm.server.parentSinkOn]); missing = on. Kept by [com.kidslauncher.mdm.server.LastEnforcedPlan]. */
    val appsMobile: String? = null,
    /** Design 95 rev. 3 item 3: Android's mobile-network settings locked (`DISALLOW_CONFIG_MOBILE_NETWORKS`); missing =
     * not set. Kept by [com.kidslauncher.mdm.server.LastEnforcedPlan]. */
    val mobileSettingsLocked: Boolean? = null,
    /** Design 126 A5: "Blokker 2G" (`DISALLOW_CELLULAR_2G`, [com.kidslauncher.mdm.server.cellular2gBlocked]); missing =
     * not set. Kept by [com.kidslauncher.mdm.server.LastEnforcedPlan]. */
    @SerialName("block_2g") val block2g: Boolean? = null,
    /** Design 126 A5 (2026-11-22): "Tillat 2G i utlandet" - "Blokker 2G" lifted by itself abroad
     * ([com.kidslauncher.mdm.server.abroadLifts2g]); missing = off (2G stays blocked abroad). Kept by
     * [com.kidslauncher.mdm.server.LastEnforcedPlan]. */
    @SerialName("allow_2g_abroad") val allow2gAbroad: Boolean? = null,
    /** Advanced › Android Auto: the parent allows it on this phone; missing = hidden while apps are managed
     * ([com.kidslauncher.mdm.server.ANDROID_AUTO]). Kept by [com.kidslauncher.mdm.server.LastEnforcedPlan]. */
    val allowAndroidAuto: Boolean = false,
    /** Design 95 §3.5 (step 95-T2): the server expands heartbeat reports ([StatusReports]); missing = never
     * send one. */
    val statusHeartbeat: Boolean = false,
    /** Design 95 §3.5 (code QA M1): the heartbeat fields the server overlays; a heartbeat goes only while this is the
     * launcher's own [com.kidslauncher.mdm.server.HEARTBEAT_FIELDS] ([com.kidslauncher.mdm.server.heartbeatOn]). */
    val statusHeartbeatFields: List<String>? = null,
    /** Design 95 §3.5: the server takes a gzip'd status report; missing = never gzip. */
    val statusGzip: Boolean = false,
    /** Design 98 §4.4.6: the server takes `POST /api/devices/rule-pause`; only then is Foreldrekode offered on the
     * time-rule screen. Missing = never. */
    val rulePause: Boolean = false,
    /** Design 102 §6.1: Wi-Fi sign-in - the switch, the parent code required, the limits, the "one more" counter.
     * Missing = on, with the code required ([com.kidslauncher.mdm.logins.portalPolicyOf]). */
    val captivePortal: com.kidslauncher.mdm.logins.CaptivePortalPolicy? = null,
    /** Design 102 §6.1: Chrome only for logins - its package and the sites; `null` (and missing) = the role off. */
    val loginBrowser: com.kidslauncher.mdm.logins.LoginBrowserPolicy? = null,
    /** Design 108 §3.8: app push (UnifiedPush) - `on`, `origin`, `regs`, `stopped`; sent only to a launcher claiming
     * `unified_push_v1`. Missing = off: the receiver and the Link Activity disabled
     * ([com.kidslauncher.mdm.push.up.UpView]). */
    val unifiedPush: com.kidslauncher.mdm.push.up.UnifiedPushPolicy? = null,
    /** Design 110 §7.5: map links - the parent's switch (`{on}`). Missing = off: the handler disabled
     * ([com.kidslauncher.mdm.map.mapLinksOn]). Pinned by `map_links/contract.json`'s `policy` rows. */
    val mapLinks: com.kidslauncher.mdm.map.MapLinksPolicy? = null,
    /** Design 114 §4.3: the setup steps the parent ticked (`{"ticked": [keys]}`); `null` = none ticked (a fail-safe:
     * the steps stay listed). Pinned by `setup_steps.json`'s `policy` (`SetupStepsTest`). */
    val setup: com.kidslauncher.mdm.setup.SetupPolicy? = null,
    /** Design 125 A2: the Apple Wi-Fi lookup - the parent's switch (`{on}`). Missing = off
     * ([com.kidslauncher.mdm.places.wifiLookupOn]). Pinned by `wifi_lookup/contract.json`'s `policy` rows. */
    val wifiLookup: com.kidslauncher.mdm.places.WifiLookupPolicy? = null,
    /** Design 129 §5.5: the phone's hardware key as the server holds it (`{state, key_id?, spki_sha256?, rotate}`) -
     * only a nudge to ask `GET /api/devices/key` ([com.kidslauncher.mdm.server.keyNudge]). Missing = an older server:
     * nothing asked. Pinned by `device_key.json`'s `policy` rows. */
    val deviceKey: com.kidslauncher.mdm.server.DeviceKeyPolicy? = null,
)

/** `PolicyResponse.kidLock` - `security::hash_pin` on the server (PBKDF2-SHA256, see
 * [com.kidslauncher.mdm.server.PinHash]); `set_kid_pin`'s PIN is checked against it, never stored. [pinLength] 4-6.
 * Design 132: [keyguard] is always `"android"` and no longer read (every field stays: PolicyResponseCompatTest).
 * [pinRev] the server's counter
 * of Child PIN saves, sent with this hash: the phone reports the rev its gate enforces, never PIN
 * material (0 when missing). */
@Serializable
data class KidLock(
    val pinHash: String = "",
    val pinSalt: String = "",
    val pinLength: Int = 4,
    val keyguard: String? = null,
    val pinRev: Long = 0,
) {
    /** Never the hash or the salt (design r10, code QA N-c). */
    override fun toString() = "KidLock(pinLength=$pinLength, keyguard=$keyguard, pinRev=$pinRev)"
}

/** `PolicyResponse.locationPolicy`: [mode] "off", "on_request" or "interval" (every
 * [intervalMinutes]); see [com.kidslauncher.mdm.server.locationAction]. Design 64 step 2: [zones]
 * the phone's safe zones to watch (the server sends them only with "interval"; `[]` and a missing
 * key mean none), and [intervalMinutes] the served one - at least 30 while the
 * phone has zones and reports fences ([ZoneWatchReport]). */
@Serializable
data class LocationPolicy(
    val mode: String = "on_request",
    val intervalMinutes: Int = 30,
    val zones: List<PolicyZone> = emptyList(),
    /** Design 167 §3: the live Følg session - absent (never null) when none or under Off. */
    val follow: LocationFollow? = null,
)

/** `LocationPolicy.follow` (design 167): the session's id and its end by the server's clock; the phone reads the time
 * left once per apply against [com.kidslauncher.mdm.server.TrustedClock] (D2). Pinned by `location_follow.json`. */
@Serializable
data class LocationFollow(
    val id: Long,
    val untilMs: Long,
)

/** `LocationPolicy.zones` (design 64 step 2): a zone's id, centre and radius in metres - never its
 * name, which stays on the server (decision 9). The phone registers one platform fence per zone
 * ([com.kidslauncher.mdm.zones.ZoneFences]) and only sends fixes; the server judges every arrival
 * and departure. */
@Serializable
data class PolicyZone(
    val id: Long,
    val latitude: Double,
    val longitude: Double,
    val radiusM: Int,
    /** Design 138: the routers a parent confirmed for this zone (unblocked rows), one per BSSID; none when absent. */
    val networks: List<ZoneNetwork> = emptyList(),
)

/** `PolicyZone.networks` (design 138): a confirmed router - the server's row id (what a strike reports), the network's
 * name, the BSSID and the router's multi-link address when the phone had one. */
@Serializable
data class ZoneNetwork(
    val id: Long,
    val ssid: String,
    val bssid: String,
    val mld: String? = null,
)

/** `PolicyResponse.launcherUi` - see kid-phone-server's `LauncherUi`. [language] is "system", "nb"
 * or "en" ([com.kidslauncher.mdm.ui.resolveLauncherLocale]); [homeColumns] 3 or 4
 * ([com.kidslauncher.mdm.ui.home.gridColumns]). Anything else falls back to the default. */
@Serializable
data class LauncherUi(
    val language: String = "system",
    val homeColumns: Int = 3,
    /** The phone's clock format (design 34 P12): "system" (follow the phone), "24" or "12" - the
     * launcher writes `Settings.System.TIME_12_24` ([com.kidslauncher.mdm.server.ClockFormatSetting]).
     * Missing, `null` or anything else = "system" ([com.kidslauncher.mdm.server.clockFormatChoice]). */
    val clockFormat: String? = null,
    /** The wallpapers the parent allows on this phone, in order (design 08-ui-polish.md);
     * missing = only the built-in navy
     * ([com.kidslauncher.mdm.ui.wallpaper.effectiveWallpaper]). */
    val wallpapers: List<PolicyWallpaper> = emptyList(),
    /** The lock's own background (design 25, "Lock background"): the id of one of [wallpapers], or
     * null/missing - the lock shows Home's ([com.kidslauncher.mdm.ui.wallpaper.lockWallpaper]). */
    val lockWallpaper: Long? = null,
    /** How apps show on this phone (design 14): `[{package_name, label, icon, color}]`, the
     * catalog default resolved against the phone's own choice by the server. Kept as raw JSON and
     * read field by field ([com.kidslauncher.mdm.appdisplay.appDisplayMap], QA #1): nothing in it - a
     * `null`, a wrong type, a newer server's icon - can fail the policy. Missing = none. */
    val appDisplay: kotlinx.serialization.json.JsonElement? = null,
    /** The parent's "Wake the screen for a notification" (launcher round 7 §3): a new row on the
     * lock's glance page or a missed call turns the screen on, on the lock
     * ([com.kidslauncher.mdm.lock.PinLockRuntime.noticeCame]). Missing = off. */
    val lockWakeOnNotification: Boolean = false,
    /** The parent's Av / Vibrer / Lyd (design 130; design 82 W3's buzz switch before it): `off`, `buzz` or `sound` -
     * the same notices make the locked phone buzz once or play Android's notification sound once
     * ([com.kidslauncher.mdm.lock.noticeBuzzAllowed], [com.kidslauncher.mdm.lock.noticeAlertAction]) - and, since
     * 2026-11-10, a message more in a row the lock already shows. Read by [com.kidslauncher.mdm.lock.noticeAlertOf]:
     * missing or unknown = off. */
    val lockNoticeAlert: String? = null,
    /** Device › Weather's "Weather on the lock screen" (design 75 D17): the glance shows yr's symbol and the degrees by
     * the date and asks `GET /api/devices/weather`. Missing = off. */
    val lockWeather: Boolean = false,
    /** Design 144 §7.14: Lock Screen's "Usage data on the lock screen" - with usage access on, the glance reads what is
     * in front from the usage events ([com.kidslauncher.mdm.lock.FrontRead]). The server sends it always (column default
     * on); missing = off: today's path, the safe one for a launcher talking to an older server. */
    val lockFrontReads: Boolean = false,
    /** Design 157 D5: Advanced's "Alltid stående" - Home keeps the phone's natural orientation whatever the kid's
     * auto-rotate says ([com.kidslauncher.mdm.ui.homeOrientation]). The server sends it always, never `null`; missing =
     * on (the default, the upright Home). */
    val homePortrait: Boolean = true,
    /** Design 161 D17: the parent's "Child sees screen time" - the kid's Skjermtid row and page in Kid Settings and the
     * Monday notice. The server sends it always, never `null`; missing = off. */
    val screenTimeKid: Boolean = false,
)

/** One entry of `launcher_ui.wallpapers` - see kid-phone-server's `PolicyWallpaper`. Checked by
 * [com.kidslauncher.mdm.ui.wallpaper.parseWallpapers]; anything it can't use is left out. */
@Serializable
data class PolicyWallpaper(
    val id: Long = 0,
    /** "color", "gradient" or "image". */
    val kind: String = "",
    /** "#RRGGBB": one for a colour, two for a gradient. */
    val colors: List<String> = emptyList(),
    /** SHA-256 of the image (`GET api/devices/wallpapers/{hash}`). */
    val image: String? = null,
    val label: String = "",
    /** "navy", "forest", ... for the built-ins (labelled in the kid's language). */
    val builtinKey: String? = null,
    /** An image also goes on the lock screen; otherwise the lock screen gets navy (QA 08 #1). */
    val lockScreen: Boolean = false,
)

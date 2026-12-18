# Privacy review, whole system, 2026-12-18

Scope: `main` at `e1d2e0e9a`, read only. Nothing was built or run, and no emulator or network was used. The owner's
framing (2026-12-18): "Vibb ber om mye rettigheter, og det er kanskje den største personvern-svakheten, og hele grunnen
til at dette er en server og kontrollplan det er mest komfortabel å kjøre selv på egen infrastruktur." So this review
starts with the powers Vibb holds, then follows the data to anyone other than the family's own server. The previous
review is `docs/review/privacy-review-2026-11-17.md`. Exploitable security items are kept out of this file.

Paths: `L/` = `launcher/app/src/main/java/com/kidslauncher/mdm/`, `M/` = `music/app/src/main/java/me/vibb/music/`,
`S/` = `server/src/`, `LM` = `launcher/app/src/main/AndroidManifest.xml`, `MM` = `music/app/src/main/AndroidManifest.xml`.

Counts: **0 High, 2 Medium, 9 Low, 13 Info.** The fixes in priority order are at the end.

The short answer: the powers are broad but used narrowly. Almost everything Vibb reads either stays on the phone or goes
only to the family's server, with a short and enforced retention. The two Medium findings are not data that Vibb sends.
The first is a default that keeps Android's location switch on, which lets Google's location service collect in the
background. The second is that the kid is told about location and nothing else.

---

## 1. Permissions and powers

### 1.1 Vibb One (launcher)

A Device Owner can grant any runtime permission to itself without a dialog, and Vibb does (`QuickControls.selfGrantPermission`,
`L/server/QuickControls.kt:211-233`). For other apps it never grants a sensor: it can only deny one or return it to the
default (`L/server/EnforcementPlan.kt:533-562`, `docs/notes/launcher/app-permissions.md`). Columns: **Leaves** = what
reaches the server (nothing reaches a third party unless the row says so); **Kept** = on the server.

| Permission (LM line) | Used for | Reads | Leaves the phone | Kept | Needed? |
|---|---|---|---|---|---|
| `ACCESS_FINE/COARSE_LOCATION` (:66-67) | Locate, zones, Wi-Fi places, the sign-in window's network name, Quick Controls' Wi-Fi picker. Always self-granted while DO (`L/server/AppEnforcer.kt:479-482`) | Fixes; `TrustedClock.readGnss` reads the last GPS fix for its time only (`L/server/TrustedClock.kt:138-153`) | Fixes (lat/lng, accuracy, provider, check) only when Locate isn't Off; the shutdown fix likewise (`L/server/PowerEvents.kt:75-86`) | 1/7/14/30 days, default 7; Off erases at once | Yes |
| `ACCESS_BACKGROUND_LOCATION` (:73) | Fixes from the sync job; zone fences | — | — | — | Yes while Locate or zones are on. **Granted on the first locate and never returned** (L9) |
| `NEARBY_WIFI_DEVICES` (:56), `ACCESS/CHANGE_WIFI_STATE` (:28, :50) | Wi-Fi places (scans), the Wi-Fi page, design 138's zone networks | Scan results, the connected SSID/BSSID | Only with Apple lookup on: up to 40 BSSIDs (neighbours' too) and 12 cell IDs, through the server to Apple. While zones exist: **the connected SSID + BSSID with every report** (L3) | Apple cache: HMAC'd and sealed, 24 months unused. Zone network: 48 h (status) or until the zone goes (confirmed) | Yes; the zone report is broader than needed (L3) |
| `READ_PHONE_STATE`, `READ_BASIC_PHONE_STATE`, `READ_PHONE_NUMBERS` (:88, :91, :120) | Calls, roaming, mobile data, the SIMs' own numbers (`L/sms/SmsRuntime.kt:569-578`) | Call state, operator, roaming country, own number | Roaming country, operator, own numbers in `sms_state` | Status 48 h; roaming events with the location window | Yes |
| `CALL_PHONE`, `READ/WRITE_CALL_LOG` (:87, :97-98) | Dialer role; the callback window after an emergency call; deletes blocked calls after 30 days | The call log | Only `call_state` (roles, the last emergency call's time, counts), no numbers | 48 h | Yes |
| `READ_CONTACTS` (:92) | Lets Telecom pass calls from saved numbers to the screening service (LM :82-84) | — (no `ContactsContract` query anywhere in `L/`) | — | — | Yes, narrowly |
| SMS/MMS (`RECEIVE/READ/SEND_SMS`, `RECEIVE_MMS`, `WAP_PUSH`, :115-119) | Vibb is the SMS app while SMS is "Styrt av Vibb" | Message bodies | Bodies never; a held stranger's number and time (`POST /sms-held`); counts | Held table 30 days; **the event param 90 days** (L1) | Yes |
| `READ/WRITE_CALENDAR` (:95-96) | Dagen; the kid's own events | Every calendar on the phone | Calendar names and account types (I-5); the kid's own events go to the parent's CalDAV host | Names until the next report; kid events: hashes 60 days | Yes |
| `PACKAGE_USAGE_STATS` (:44, app-op, parent turns it on) | App groups, the lock screen's front-app reads, screen time history (`L/timerules/AppGroupUsage.kt:161-164`, `L/lock/FrontReads.kt:12-17`) | Every app's foreground events | **Per day: total, groups, the 20 longest apps with seconds** (`L/server/dto/ScreenTimeDays.kt:18-27`). Front reads: never | `screen_time_days` 12 weeks | Yes for what it does; no switch off (I-1); the kid isn't told (M2) |
| `QUERY_ALL_PACKAGES` (:10) | The allowlist, the installed-apps report, per-app access | Installed packages and their permissions | Package, label, installer, version, logo, access states | 48 h; logos while named | Yes |
| Notification listener (`BadgeListenerService`, :500-508) | Badges, the lock glance, the notification rule | Every notification | Nothing of the text; per-package cancel counts | 48 h | Yes |
| `CAMERA` (:9) | Settings' setup-QR scan only (`L/ui/settings/launcher/SettingsFragmentLauncher.kt:699-707`) | Camera frames, in the scanner | Nothing | — | Yes; stays granted after the first scan (I-11) |
| `BLUETOOTH_CONNECT/SCAN` (:16, :22, `neverForLocation`) | Kid Settings' Bluetooth | Nearby device names | Nothing | — | Yes |
| `WRITE_SETTINGS` (:37, app-op) | One clock format, touch sounds | — | — | — | Yes |
| `USE_BIOMETRIC` (:49) | "Registered or not" only | — | — | — | Yes |
| `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE(_SPECIAL_USE)`, `WAKE_LOCK`, `RECEIVE_BOOT_COMPLETED`, `USE_EXACT_ALARM`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `USE_FULL_SCREEN_INTENT`, `VIBRATE`, `POST_NOTIFICATIONS`, `SET_WALLPAPER`, `REQUEST_DELETE_PACKAGES` | Plumbing | — | — | — | Yes |
| Roles: dialer, call screening, call redirection, SMS, digital assistant (LM :521-571), VPN (:1148) | Calls and SMS rules; Flymodus; the DNS filter | The assistant takes no assist data, screenshot or microphone (`VibbAssistantService`, design 126 §1.1). The VPN reads only the UDP DNS packet | Blocked names only while "Keep a log" is on (default off) | 7 days | Yes |

Not held at all: microphone, `RECORD_AUDIO`, SMS read of other apps' stores, accessibility, Play services or Firebase,
`AD_ID`. The release build's dependencies hold no analytics (`launcher/app/build.gradle.kts:426-460`).

**Device Owner powers** (a grep of every `dpm.` call in `L/`). What is used: suspend, hide and enable apps; lock task and
the status bar; user restrictions (the hardening set, the 2G block, content capture, suggestions and assist content);
`setPermissionGrantState` (own grants, others DENIED/DEFAULT only); Chrome's managed config
(`setApplicationRestrictions`); the always-on VPN and opportunistic Private DNS; `setLocationEnabled`, auto time and
zone; password quality and the reset token (the Child PIN); `lockNow`, `wipeDevice`; default SMS and dialer;
persistent preferred activities; system and secure settings; `setConfiguredNetworksLockdownState`; permitted input
methods and accessibility services; `clearApplicationUserData` (Chrome's data, design 119); `setCameraDisabled` (the PIN
lock); `setScreenCaptureDisabled`; `setBackupServiceEnabled(false)`.

What is **not** used, checked by grep: network logging, security logging, `requestBugreport`, IMEI, serial,
`getEnrollmentSpecificId`, `getWifiMacAddress`, delegated scopes, `installCaCert` or `installKeyPair` (only
`uninstallCaCert`, after a window, `L/server/WindowRelock.kt:650-656`). `ANDROID_ID` is read once, hashed with a domain
prefix to 32 bits, and used as the tag in the kid's event UIDs (`L/day/KidEvent.kt:123-130`). That is right: the most
invasive DO powers are the ones left alone.

### 1.2 Vibb music

| Permission (MM line) | Used for | Leaves the phone | Needed? |
|---|---|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE` (:7-8) | Streams, Storytel, Spotify, Sonos; the network gates | See §2 | Yes |
| `WAKE_LOCK`, `FOREGROUND_SERVICE(_MEDIA_PLAYBACK)` (:9, :14-15) | Playback | — | Yes |
| `CHANGE_WIFI_MULTICAST_STATE` (:12) | SSDP, held only during a scan (`M/sonos/SsdpScanner.kt`) | LAN only | Yes |
| `ACCESS_WIFI_STATE` (:13) | Only to create the multicast and Wi-Fi locks; the SSID and BSSID are never read (`M/sonos/SonosHome.kt:70-72`) | — | Probably not (I-6) |
| `BLUETOOTH_CONNECT` (:20) | "Spill av på" connects a paired headset (`M/bluetooth/BluetoothLink.kt:24-33`). Names stay in memory | — | Yes; no scan or admin permission |
| `POST_NOTIFICATIONS` (:17) | Media notification, "new items" | — | Yes |
| `MUSIC_BRIDGE` (:23-24) | The launcher bridge, signature permission | Everything to the server goes through the launcher | Yes |

The music app has no direct client to the server, no device identifier in any request, and no analytics or Play
services (`CheckNoGoogleServices`). Backup is off for every domain. Spotify's WebView has Safe Browsing off and
metrics opted out (MM :45-50, `M/spotify/SpotifyWebHost.kt:145`).

---

## 2. What leaves the phone to anyone other than the family's server

| Who | From | Carries | Identifies kid or family? | Parent can switch off? |
|---|---|---|---|---|
| **Google Play services' location service** | Phone (Android, not Vibb) | Wi-Fi and cell scans whenever Location is on and Google Location Accuracy is on | Ties to the phone (no Google account, but a device identity) | Only on the phone, and only after "Keep location on" is off first; **offered only under "Regularly"** (M1) |
| Quad9 (default since 0172), Cloudflare security as the fallback, or a custom server | Phone (`L/server/PublicResolver.kt:421-457`) | Every DNS query of every app, over DoT/DoH, with the phone's IP | The IP | Yes, a choice on the Web Filter page |
| Captive-portal probes `gstatic.com`, `cp.cloudflare.com`, Android's own check | Phone (`L/portal/PortalCheck.kt:12-13`, `L/portal/PortalRuntime.kt:60`) | A `generate_204` GET | IP only | No; harmless |
| Wi-Fi sign-in sites | Phone (WebView in its own process) | Whatever the portal asks; **cookies persist between sessions** (L7) | The phone, across sessions | The feature yes, the cookies no |
| Apple `gs-loc.apple.com` | Server, through Tor by default since 0.89.0 (`server/DEPLOY.md:1112-1135`) | BSSIDs and cell IDs heard; an iOS-style UA | No, through Tor. Without a proxy the server's IP (the ⓘ says so) | Yes, off by default per phone |
| Google Maps (`maps.app.goo.gl`, `www.google.com/maps/preview/place`), Apple Maps | Server (`S/integrations/map_links/`) | The short link's hops and the place id, never the text | **The server's IP**: no proxy is used (I-7) | Yes, off by default |
| MET Norway | Server | A ~2 km cell, `vibb-server/<v>`, optional `MET_CONTACT` | Server IP; the contact if set | The weather tile |
| OpenStreetMap tiles | Server (`S/map_tiles.rs`, new since 11-17) | Tile z/x/y a parent viewed, from the server's IP | Server IP plus where the parents look (L5) | No |
| GitHub, F-Droid, IzzyOnDroid, blocklists, keyboard dictionaries, Google's attestation status list | Server | Release checks, downloads, a clock HEAD every 10 min; UA `vibb/1.0` | Server IP | Partly (per app) |
| Storytel | Server (login, shelf), phone (asset call with the server's JWT, `M/storytel/StorytelApi.kt:76-77`) | The family account; the phone's IP and `VibbMusic/<v>` | Family account (inherent) | Yes |
| Spotify | Server (accounts, Web API), phone (Web API; Web Playback SDK in a WebView) | The family's account; **the WebView's default UA with the phone model, third-party cookies on, a persistent profile** (`M/spotify/SpotifyWebHost.kt:136-148`) | Account, model, a Spotify device identity | Yes |
| Podcast, NRK and RSS enclosure hosts and redirectors | Phone (`M/media/MediaCache.kt:136-147`) | IP, `VibbMusic/<v>`, listening timing; an https-first try falls back to http | IP; the UA marks a Vibb phone | Per entry |
| Sonos speakers (LAN) | Phone | Title, album, art URL; Storytel's signed CDN URL in clear on the LAN (`M/sonos/PlayBody.kt:111-115`) | LAN only | Per room |
| CalDAV hosts, ICS link hosts | Server | The kid's own events; a GET with the link's token | The parent's account | Yes |
| Web Push (Apple, Google, Mozilla, Microsoft) | Server | Encrypted parent pushes; VAPID subject | Timing and size only | Per parent |
| Tailscale control plane | Phone, server | Node key, hostname **`kids-launcher-<model>`** (`L/server/TsnetClient.kt:246`) | "A kid's phone" plus the model (L8) | Only by not using the tailnet path |
| UnifiedPush / Matrix gateway | Inbound to the server's public routes | Matrix bodies cut to ids and counts | No | Per app |
| Crash reports | Phone to the family's server only | Class names and frames | — | — |
| Play services, other apps' FCM | Phone (not Vibb) | Not ours; the filter never blocks FCM hosts | — | Debloat, design 126's B1-B4 steps |

The phone itself never talks to Google, Apple, GitHub or MET for Vibb's own purposes. Everything that resolves or looks
things up for the phone goes through the server, so the third party sees the server and not the kid. That is the right
shape for the owner's framing. The one weak point is that only Apple's lookup uses the Tor proxy.

---

## 3. What the server keeps, for how long, and who sees it

The hourly prune is `S/retention.rs:252-685`. Changes since 11-17, and anything kept with no limit:

| Data | Kept | Note |
|---|---|---|
| Locations, zone and roaming events, the shutdown position | 1/7/14/30 days (default 7); the newest fix kept while not Off; Off erases all (`S/retention.rs:279-296, 391-427`) | Unchanged, good |
| `device_status` JSON (apps, call/time/music state, sign-in sessions, zone Wi-Fi) | 48 h plus the newest (`:299-312`) | Unchanged |
| **`screen_time_days`** (new, design 161): total, groups, the 20 longest apps per day | 12 weeks (`:651-655`) | M2, I-1 |
| **`device_addresses`** (new, design 129): every IPv4 or /56 a phone's requests came from, first and last seen | 30 days (`S/device_key/mod.rs:47`, `:524-533`) | L4; in 11-17 the IPs were memory only |
| **Map tile cache** `data/map_tiles/` (new) | 30 days, whatever the location window or Off (`S/map_tiles.rs:39, 385-413`) | L5 |
| **`zone_networks`** (new, design 138): SSID and BSSID a parent confirmed | Until the zone is deleted; Location Off keeps them | Info, the parent's act |
| `wifi_lookup_aps` (new): Apple's answers | HMAC'd ids, sealed positions, key outside backups; 24 months unused; emptied when no phone has the lookup and location on | Exemplary |
| `parent_events` (inbox) | 90 days for every kind except zone, roaming and phone-off locations | L1, L2 |
| `device_mmsc_hosts` answered rows | **Until the phone is deleted**, with a contact's number (`:617-627`) | I-8 |
| Removed parents' username and display name; `push_removed` hashes | **For good** (`S/parents.rs:126-128`, `:456`) | I-9 |
| `security_events` | 180 days; phone lines 30, PIN lines 90; a typed wrong username 24 h. No user agents | Good |
| Backups | 14 zips and 3 prerestore copies, plain | L6 |

**Logs.** There is no request or access log (no tower-http trace, `server/Cargo.toml:89`). No log line carries
coordinates, phone numbers, SSIDs, BSSIDs, message text or e-mail addresses. The ones that come close are: a map tile's
z/x/y when its fetch fails (`S/map_tiles.rs:273-276`, a street at zoom 19; L5); a podcast cover URL that may carry a
private feed's token (`S/music_sweep.rs:3447`); the IP and path of a refused admin request (`S/gate.rs:178-183`). On
the phones, the launcher's logs in the filter, portal, calls, SMS and places code carry counts and classes only
(`PlacesTest` checks every `Log` in `places/`). The music app redacts Sonos names, UIDs and URLs in release
(`M/logic/LogRedact.kt:16-21`).

**Who sees it.** Every parent account sees everything for every phone; nothing is scoped per parent (the per-parent
items are only zone alerts, notification switches and CalDAV ownership). The host operator, who is a parent here, has
the plain database and backups. Sealed with keys in `data/keys` (outside backups): the CalDAV, Spotify and Storytel
secrets, calendar links, the Child PIN, the Apple cache. Security items found on the way are kept out of this review.

---

## 4. What the kid can see

The kid gets one line, in Kid Settings: "This phone shares where it is with mum and dad", shown whenever Locate isn't
Off (`L/ui/kidsettings/KidSettingsModel.kt:197-198`). The screen-time page exists, but only while the parent turns on
"Barnet ser skjermtiden", which is off by default (migration 0194). Nothing on the phone says that the parents see:
- which apps the kid uses and for how long, per day, for 12 weeks;
- the blocked-site log, when it is on;
- the sites opened in a Wi-Fi sign-in window;
- the installed apps;
- the numbers of strangers who texted, and the kid's own contact requests;
- arrivals and departures at zones.

Nothing says what they never see either: message text, call history, notification text, browsing outside sign-in
windows. See M2.

---

## 5. Findings

### Medium

#### M1. The default setup lets Google's location service collect in the background, and the step that stops it is offered only under "Regularly"

- **What:** "Keep location on" (`lock_location`, `DISALLOW_CONFIG_LOCATION` with Location forced on) defaults to on
  (`server/migrations/0023_hardening.sql:17`, `L/server/Hardening.kt:29`). The Locate mode defaults to "Only when
  asked" (`0025_time_rules.sql:55`). Under that mode, `systemLocationTarget` turns Android's Location on and keeps it
  on (`L/server/LocationPolicies.kt:79-92`). On a phone with Play services, Google Location Accuracy is on by Android's
  default, so Play services sends Wi-Fi and cell scans to Google whenever Location is on, around the clock. Vibb
  itself asks for a fix only when a parent asks. The setup step "Location without Google" (`location_private`) has
  `when: location_interval` (`contracts/core/setup_steps.json:28`), so the default mode never shows it.
  `docs/setup/google-account.md:24` calls GLA "the parent's choice", but the PWA never puts that choice in front of
  the parent.
- **Why it matters:** this is the one flow in the default setup where the kid's surroundings go to a third party on a
  schedule. It comes from a power Vibb holds (forcing Location on), not from Vibb's own reads. Under the default mode
  Vibb gains little from GLA (one fix per parent ask), and design 125's Wi-Fi places replace it under "Regularly".
- **Fix:** make `location_private` apply whenever Location is forced on (`when`: Locate not Off, or `lock_location`
  on), one contract row and the server's `setup_status` input. Optionally, let "Only when asked" turn Location on only
  for the fix, which `LocateCommands` already does (`switchedOn`), and leave `lock_location` to "Regularly" and zones.
  That costs Google's own Find My Device under "Only when asked"; put that choice to the owner first. Also rewrite the
  google-account.md line so it covers both modes. Visible (one quiet optional step). Size S; the default change is S
  after the owner's answer.

#### M2. The kid is told about location and nothing else

- **What:** see §4. The most invasive new collection since 11-17 is screen time history (design 161): per-app minutes
  every day, kept 12 weeks, on every phone, with no switch to stop it (design 161 D20). Its kid page is off by
  default. The lock screen's front-app reads are on by default (`0189_lock_front_reads.sql`); they are memory only,
  but they also need the usage access.
- **Why it matters:** for a child old enough to have a phone, knowing what the parents can see is the lightweight
  counterweight to these powers. It also builds trust in the rules, and it costs nothing in what the parents get.
  Vibb already does this well for location, in one calm line.
- **Fix (lightweight):** turn the one line into a short list, "Det mamma og pappa ser", in Kid Settings, built on the
  phone from the cached policy. Rows: Hvor telefonen er (when not Off); Hvor lenge du bruker appene (always, since
  D20); Blokkerte nettsider (while the log is on); Nettsider i Wi-Fi-pålogging (while the sign-in window is on);
  Appene på telefonen; Hvem som sender deg meldinger uten å være kontakt. Then one line: "Aldri: det du skriver, hvem
  du ringer, varslene dine." No server change, no new data. In the launcher look, a heading and a few words per row.
  Separately, ask the owner whether "Barnet ser skjermtiden" should default to on for new phones. Visible on the phone.
  Size S.

### Low

#### L1. Strangers' numbers stay 90 days in the inbox, while the page says 30 (11-17 L2, open)

The `sms_held` sender and a contact request's name and number are event params (`S/parent_events.rs:2344-2353,
2430-2436`), pruned at 90 days (`S/retention.rs:428-438`). Their tables go at 30 days. **Fix:** prune those two kinds
with their tables' windows, as zone events follow the location window (`:391-406`). Size S.

#### L2. Wi-Fi sign-in keeps browsing for 90 days and a place name under Location Off (11-17 L3, open)

`wifi_signin_wide`'s `sites` live 90 days (`S/parent_events.rs:711-717`). The session's SSID is stored whatever the
Locate mode (`S/logins.rs:512`; the intake `S/handlers/device_api.rs:2093-2097` doesn't read `location_mode`).
**Fix:** `json_remove` `sites` after `DNS_LOG_RETENTION_DAYS`; blank `network` at intake while Locate is Off. Size S.

#### L3. The connected network's name and router address go with every report while the phone has zones, wherever it is

`zoneWifiOf` (`L/places/ZoneLinks.kt:318-325`) sends the connected SSID and BSSID with each full report whenever the
policy has zones, not only near a zone. The server stores it in `device_status.zone_watch_json` (48 h) whatever the
Locate mode (`S/handlers/device_api.rs:2134-2137`). A BSSID can be looked up in Apple's or WiGLE's maps, so this is a
location trail beside the location window. The only consumer is the zone page's Confirm (`templates/family_zone.html`).
**Fix:** send `wifi` only when the newest fix is inside a zone's circle plus its accuracy. The phone already knows the
zones. Drop it at intake while Locate is Off. Size S, launcher and server, with the contract row.

#### L4. Thirty days of the phone's IP addresses, kept in plain

`device_addresses` (`server/migrations/0174_device_keys.sql:43-51`) keeps every IPv4 address or IPv6 /56 a phone's
requests came from, with first and last seen, for 30 days (`S/device_key/mod.rs:47`). An address names an ISP, a
school's or a hotel's network, and a rough place. Location Off doesn't touch it. The only use is equality: "a
registration from none of them is unusual". **Fix:** store `HMAC(server key, address)` instead of the address, which
answers the same question; or keep 30 days but say so on the device page. Size S.

#### L5. The map tile cache remembers where the parents looked for 30 days, past the location window and Off

The tile proxy (new since 11-17, which closes 11-17's L8 towards OpenStreetMap) keeps every tile a parent viewed for
30 days (`S/map_tiles.rs:39, 385-413`). The tiles at zoom 17-19 around the kid's fixes are a footprint of the kid's
past positions, so a 1-day location window still leaves 30 days of tiles. The failure log prints z/x/y
(`:273-276`). The module comment says OSM never sees "which family looked where", but OSM sees the server's IP, which
for a home server is the family's (`S/map_tiles.rs:1-4`). **Fix:** `KEEP` = the longest location window of any phone
(at most 30 days); empty the cache when every phone is Off; drop z/x/y from the log line; correct the comment, or
route the fetches through `WIFI_LOOKUP_PROXY` when it is set. Size S.

#### L6. Backups still keep what the pages say is gone (11-17 L1, L5 and L9, all open)

- `up_messages` and `up_registrations` are not stripped (`S/handlers/backups.rs:296-308`). The PWA says app pushes
  are held at most 24 hours.
- The prerestore copy is a raw `std::fs::copy` (`S/startup.rs:335-350`) and never goes through `strip_secrets_in`.
- Backups are plain Deflate zips (`S/handlers/backups.rs:200-213`). This was on the strategic review's list
  (2026-12-01 (a), an age recipient key) and isn't approved.

**Fix:** add `up_messages` to the strip list; strip the prerestore copy or keep it outside `backups/`; then the age
option. S, S, M.

#### L7. The sign-in window's cookies and storage live on between sessions (11-17 L4, open)

`L/portal/PortalWindowActivity.kt:349` accepts cookies. The window has its own data directory (`:54`), but nothing
clears it. **Fix:** `CookieManager.removeAllCookies`, `WebStorage.deleteAllData` and `clearCache(true)` at close.
Size S.

#### L8. The phone tells Tailscale it is a kid's phone, and which model (11-17 L6, open)

`L/server/TsnetClient.kt:246`: `kids-launcher-${Build.MODEL}`. **Fix:** `vibb-<4 hex>`. Size S.

#### L9. Vibb One keeps "Allow all the time" location after the parent turns Locate off

`ACCESS_BACKGROUND_LOCATION` is self-granted at the first locate or fence (`L/server/LocateCommands.kt:143-163`,
`L/zones/ZoneFences.kt:98-108`) and is never set back. The comment at `L/server/AppEnforcer.kt:480-481` says
"Background location keeps following Locate and the zones", but no code does that. Off still asks LocationManager for
nothing, so no data flows. But Android's own permission page tells the kid, and anyone who checks, that the parental
app may read location in the background at any time. Least privilege says the grant should follow the switch.
**Fix:** when Locate is Off and there are no zones, set the own grant to `DENIED`. Revoking a runtime permission
kills the process, so do it in the apply that follows the policy change, not mid-sync. Check that on 14 and 16.
Otherwise correct the comment. Size S.

### Info

- **I-1.** Screen time history has no off switch (design 161 D20, the owner's choice). It is 12 weeks of the 20
  longest apps a day. Recorded so the choice is visible, with M2 as its counterweight.
- **I-2.** Music keeps positions and bookmarks for good, even after their entry is gone (`music/CLAUDE.md`'s rule;
  `M/data/MusicDb.kt`). Together with `downloads.playedAt`, that is an on-phone listening history. A 12-month cap on
  rows of entries the library no longer names would cost nothing.
- **I-3.** Music, 11-17 I-7, still open:
  - Podcast hosts see the IP and `VibbMusic/<v>`.
  - Spotify's WebView uses the default UA with the phone model, third-party cookies on (`SpotifyWebHost.kt:148`), and
    a persistent profile until Spotify is switched off.
  - Storytel's signed URL goes to Sonos over LAN http.
  - The https-first fetch falls back to http, which shows the path what is played.
  - A neutral UA (Chrome's string without the model) is worth a spike.
- **I-4.** Sonos room names and `RINCON_<MAC>` UIDs reach the server (11-17 I-10, open; `M/logic/Report.kt:147-149`). A
  keyed hash of the UID would do for the room scope.
- **I-5.** Calendar display names are reported and may be e-mail addresses (11-17 I-9, open; `S/calendar.rs:609`).
- **I-6.** Music's `ACCESS_WIFI_STATE` (MM :13) looks unneeded: no SSID or BSSID is read. Drop it after a device check.
- **I-7.** Map-link resolves (Google, Apple), MET, GitHub's clock HEAD every 10 minutes and the OSM tiles all go from
  the server's own IP. With a home server, that IP is the family's. Apple's lookup alone uses the Tor proxy, which now
  ships in `compose.yaml`. Routing map-link resolves through it too would close the only one that carries a place.
- **I-8.** `device_mmsc_hosts` answered rows keep a contact's number and a time until the phone is deleted
  (`S/retention.rs:617-627`).
- **I-9.** A removed parent's username and display name are kept for good (`S/parents.rs:126-128`). They are needed
  for the history's "who", but could be cut once no event names them.
- **I-10.** Some fields are stored and never shown: `kiosk_engaged`, `offline_override_used`,
  `clock_format_applied`, the dead `push_state_json`; `call_state.last_error` is free text up to 300 characters.
- **I-11.** `CAMERA` stays granted after the first setup-QR scan. It is used nowhere else, and other apps' cameras are
  the parent's per-app switch. Harmless; returning it to default after the scan would be tidy.
- **I-12.** Music `item_errors` from stream attempts name the item the kid tried, at report time (48 h).
- **I-13.** Docs: `server/DEPLOY.md:1248` still says the weather caches hold "place names" (11-17 docs row, open); the
  `AppEnforcer.kt:480-481` comment (L9); the `map_tiles.rs` header (L5).

---

## 6. The 11-17 review, re-checked against the code

| 11-17 item | Now | Evidence |
|---|---|---|
| H1 server image | Resolved by the owner's choice (verified script beside Watchtower) | PLAN; `server/deploy/update-image.sh` |
| H1 our releases skip the wait | Open (a security item; the owner's approval on the release environment is the human step) | `S/catalog_holds.rs:363-365, 469-472` |
| M1 backups re-auth, log, push | Fixed | merge `fad85130f` |
| M2 safety changes pushed | Fixed | merge `fad85130f` |
| L1 prerestore copy | Open | §5 L6 |
| L2 strangers' numbers 90 days | Open | §5 L1 |
| L3 sign-in sites, SSID | Open | §5 L2 |
| L4 sign-in cookies | Open | §5 L7 |
| L5 `up_messages` in backups | Open | §5 L6 |
| L6 Tailscale hostname | Open | §5 L8 |
| L7 safe mode | Open (`L/server/Hardening.kt:28`); security, not repeated here | — |
| L8 OSM sees the Locate map | **Fixed** by the tile proxy; its cache is the new L5 | `S/map_tiles.rs`, `static/locate.js:159` |
| L9 plain backups | Open | §5 L6 |
| I-1 Cloudflare by default | Changed: Quad9 by default, Cloudflare's security resolver as the fallback | `server/migrations/0172_dns_default_provider.sql` |
| I-7 music hosts and UAs | Open | I-3 |
| I-8 covers fetched from the server | Unchanged; there is still no access log | — |
| I-9 calendar names | Open | I-5 |
| I-10 Sonos UIDs | Open | I-4 |
| Docs: DEPLOY weather place names | Open | I-13 |
| I-2..I-6, I-11, I-12 (security and by design) | Not re-checked here | — |

---

## 7. What's already right

- **The phone never talks to Google, Apple, GitHub or MET for Vibb's purposes.** Lookups go through the server, and
  Apple's goes through Tor by default. Map links send Google the place id, never the link text.
- **The data that matters most is minimised at the source:**
  - SMS bodies, MMS pictures, the call log, notification text, glance text and the Wi-Fi places table never leave the
    phone. The table is sealed with the Keystore, keyed by HMAC, and cleared at Off.
  - `music_state` has no titles or positions. Crash reports carry no messages.
  - The DNS log is off by default and holds blocked names only.
  - Usage events are folded in memory; only daily totals leave the phone.
- **Location is handled with care end to end:**
  - Off by switch: Off switches Android's Location off, stops every read, erases the server's history, the shutdown
    position and the Apple cache at once.
  - The weather sees a 2 km cell. The default mode is "Only when asked".
  - The kid is told whenever it isn't Off.
- **Design 126 is built:** content capture, content suggestions and assist content are blocked
  (`L/server/Hardening.kt:43-52`); Chrome gets the privacy keys on every managed phone
  (`L/logins/LoginBrowser.kt:52`); 2G is blocked; open networks get a fresh MAC; "Reklame og sporing" is on for new
  phones; the four Google steps are offered.
- **Narrow use of broad powers:** no network or security logging, no bug reports, no hardware IDs. Other apps' sensors
  are only ever denied, never granted. The assistant role takes no assist data or microphone. Backups are off on the
  phone (`setBackupServiceEnabled(false)`, `allowBackup=false` in both apps).
- **Integrations are built to forget:** the map-link counter holds outcomes only; the Apple cache holds no time, phone
  or query history; the server has no request log.
- **Retention is enforced in code**, hourly, with a window for each kind, and the location window reaches the events
  and the weather.

---

## 8. Fixes in priority order

1. **M1:** `location_private` whenever Location is forced on; the google-account.md line; ask the owner whether
   "Only when asked" should keep Location on - **visible**. S.
2. **M2:** "Det mamma og pappa ser" in Kid Settings from the cached policy; ask the owner about "Barnet ser
   skjermtiden" on by default - **visible on the phone**. S.
3. **L3:** zone Wi-Fi only near a zone, dropped under Off (contract row). S.
4. **L1 + L2:** prune `sms_held`/`contact_request` params at 30 days; sign-in `sites` at 7; blank the SSID under Off.
   S.
5. **L6:** `up_messages` into the strip list; strip the prerestore copy. S. Then backup encryption (age). M.
6. **L4:** HMAC the phone's addresses. S.
7. **L5:** tile cache follows the location window and Off; no z/x/y in the log; the comment. S.
8. **L7:** clear the sign-in window's storage at close. S.
9. **L9:** background location follows Locate (check on 14 and 16), or fix the comment. S.
10. **L8:** neutral Tailscale hostname. S.
11. **Info, when convenient:** route map-link resolves through the proxy (I-7); hash Sonos UIDs (I-4); cap old music
    positions (I-2); Spotify UA spike (I-3); drop music's `ACCESS_WIFI_STATE` after a device check (I-6); the
    DEPLOY.md line (I-13).

---

## 9. On-phone measurements still worth taking (privacy round 2 runbook)

`docs/testing/privacy-round-2-measure.md` hasn't been run yet. It answers these open questions:

1. **M1's real cost.** Window A (idle) twice: once as set up today (Only when asked, Location kept on, GLA as it is),
   once with GLA off. The `com.google.android.gms` DEFAULT rows and its wakeups in `table.txt` and `wakeups.txt` show
   what Location-on costs in traffic to Google. Add one read-only line to §3:
   `adb shell dumpsys location | grep -i -m3 "network provider\|nlp"` (whether the network provider is on), and note it
   with the window.
2. **Vibb's own footprint.** Vibb One's line in `table.txt` should be small and steady (sync, SSE, DNS over TLS).
   §5b (the router's or Pi-hole's log for what goes around the filter) should show only the family's server, the DNS
   provider, the `generate_204` probes, Tailscale's control plane if used, and Google's key provisioning. Any other
   name is a finding.
3. **L9, as Android sees it.** `adb shell dumpsys appops --package me.vibb.launcher | grep -A2 -i location` after a day
   with Locate on "Only when asked" and no ask: no recent `FINE_LOCATION` access apart from the `TrustedClock` read
   (which reads the cached fix only). Paste the op names and counts only, not times.
4. **Design 126's open checks on the Jelly Star** (§10 there): `dumpsys content_capture` (is a service there to
   block); `chrome://policy` shows the six keys OK in a pause; "Allow 2G" greyed.
5. **Music.** In window B, with a podcast and Spotify played: the music app's id (`me.vibb.music`) and its hosts via
   §5c only, if the owner wants the podcast CDNs and redirectors listed. Optional; it confirms I-3.
6. **Not measurable without root:** assisted GPS (SUPL) and the modem talk on their own (§1 of the runbook). Note this
   rather than measure it.

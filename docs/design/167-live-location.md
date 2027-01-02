# Design 167: Følg - live location for a while, started by the parent

Status: design note, **revision 3**, 2027-01-02, from `main` 497d61975. Revisions 1-2 are built and tagged (launcher
0.43.4-rc.3, server 0.99.14); **revision 3 (§15, "Still phone, indoors") is not built** - the bug found live on
2027-01-02, four changes the owner approved, three questions of the owner's (§15.12). Rev 3's first text: 229db994b;
its design QA (0 H, 5 M, 12 L) is taken in full (§15.14).
Revision 1: f572d3efe. Revision 2 takes the design QA of rev 1 (1 H, 7 M, 9 L, all taken; §14): Location can no longer
stay on after a session that died (H1); the row changes state in place without a page fetch (M1); the poll keys on
the row id (M2); the queue drains back to back and has an owner after the end (M3, M4); an ended session never
restarts from the cache (M5); a push to every parent at each start, as Regularly's (M6); the Følg stream is our own
to the zone watch (M7); the Wi-Fi places attempt and the low-battery step dropped, one batch cadence, fewer states (L3).

PLAN's queue item "Live location for a while, started by the parent", approved 2027-01-01 ahead of "Følg meg hjem".
The owner: "Vil det være mulig med en location modus hvor man setter på kontinuerlig sporing? Use caset er å klare å
finne et barn i skibakken feks", "det handler om noe man gjør maks en time om gangen liksom, mer sånn 10,30,60 min",
"Det er ok med et lite rolig varsel til barnet".

Marks: **[code]** this repo at d293594bb; **[docs]** Android's behaviour-change notes for 14, 15 and 16 (17 from the
docs only, it doesn't run here). Server, PWA and launcher, one API change with its contract file, one migration.

## 0. Verdict

Today Locate has one fix on request and a trail at 10 min at best (`time_rules::LOCATION_INTERVALS`). New:

1. **A session on the server** (`location_follows`, one live per phone): started by a parent for 10, 30 or 60 min,
   stopped early by any parent, ended by time. The policy carries it as `location_policy.follow {id, until_ms}`.
2. **A location foreground service on the phone** (`FollowService`, FGS type `location`): fixes every 15 s, a small
   batch every 30 s through a **lean new route** `POST /api/devices/follow`, whose answer also tells the phone when
   the session is over. Its notification is the kid's calm notice: "Deler posisjon til 14:30".
3. **The Locate page's "Følg" row** (10 min · 30 min · 60 min, then "Stopp"), and the map's trail and marker updating in
   place from a small `follow.json` poll - no reload, no jump.

"Følg meg hjem" could reuse all three later: the session's `started_by` and the route's "over" answer are the seams
(D14). It is not designed here.

Size: server **M**, launcher **M**, contracts S. Emulator rows on 14 and 16 (§10); a walk with the Jelly Star.

## 1. What the code says

- **Commands and the nudge [code].** `handlers::locate::queue_command` inserts into `device_commands` and sends
  `state.command_notify` - the SSE stream's nudge; the phone's sync (`SyncRunner` → `performMdmSync`) fetches the
  policy and its `pending_command`. A policy change nudges the same way. A nudge sent while no stream is open is lost;
  the next reopen syncs (`syncOnSseReopen`), else the 30-min backstop (`docs/notes/launcher/push-and-play.md`).
- **The location modes [code].** `off` / `on_request` / `interval` (`LOCATION_MODES`). Off: the server stores no fix
  (`zones::takes_fixes`) and erases the kept ones; the phone switches Android's Location off
  (`systemLocationTarget`) and drops its cached fix (`clearCachedFix`, P-L3). On request: `systemLocationTarget` is
  `null` (leave it), and a fix that had to switch Location on switches it back off after (`locationStaysOn`,
  `locationBackOff`, P-L2); its crash marker `location_switched_on_by_fix` is the fix's own, read only by
  `restoreAfterDeadFix` at the next sync's location step.
- **Where the sync does what [code].** `performMdmSync`: `AppEnforcer.apply`, then `ZoneWatch.apply`, later the
  location step (`enforcedLocationPolicy`, Off's `clearCachedFix`, `staysOn = locationStaysOn(...)`,
  `currentLocationReport` → `restoreAfterDeadFix`). `WifiNetworksActivity` calls `locationStaysOn` too.
- **Fixes on the phone [code].** Plain `LocationManager`, never Play services. The parent's `locate` takes the fused
  provider at high accuracy, then GPS, then network (`preciseFix(explicit = true)`), inside the sync under its mutex.
  The location permissions, background included, are self-granted by the device owner before each fix.
- **The zone watch's streams [code].** The passive feed (`PassiveFixes`) keeps another app's fixes as the kept slot
  and teaches the Wi-Fi places from them (`WifiPlaces.offerPassive`) unless one of our own streams is open
  (`ownTeaching`, the stream spans behind `ownEchoNow`, design 145 D7). The moving series (`ZoneSeries`) takes its
  own checks.
- **Fixes on the server [code].** `zones::report_fixes` checks each fix (time, coordinates, accuracy; at most 20
  extras; `captured_at` = receipt minus the fix's age, so a queued fix lands older than the rows stored before it) and
  `zones::intake` stores each once and judges the zones once after them. The status report is the only caller today.
- **The status report [code].** Even its heartbeat form (`status_heartbeat.rs`) is a full sync on the phone (policy,
  `AppEnforcer.apply`, the report) under `syncMutex`, and on the server the one intake every consumer of a report runs.
- **The Locate page [code].** `device_locate.html`: the map box (`static/locate.js`, Leaflet, data- attributes, the
  phone's values only as text; `draw()` clears its one layer), then the rows group: Update Location
  (`#update-location`, whose wait reloads the page at the first newer fix), Locations, Zones, Find Phone, Location
  Settings. Locate's scripts carry no `data-swap-ready`, so `handySwap.refresh` reloads the page for real there.
- **The parent's push for tracking [code].** Privacy review 2026-11-17 M2: turning location to Regularly pushes a
  no-switch event to every parent (`parent_events::location_regular`, `Push::Now`), so a misused session can't quietly
  track the kid.
- **The kid's phone [code].** The anchor `CommandListenerService` (`specialUse`) holds the SSE stream and its
  notification is the Snarveier panel; the channels are listed in `contracts/core/notification_channels.json`.
  `LockActivity` is Vibb's own time-rule screen; the shade is closed during a rule's lock task.

## 2. Decisions

1. **State, not a command.** The session is a row and a policy field, not a `device_commands` row: a policy is state
   the phone re-reads on every sync, so a missed nudge, a restart or a late sync still converges; a command is
   delivered once. Start and Stop nudge the phone (`command_notify`).
2. **The wire is `location_policy.follow: {id, until_ms}`**, served only while the session is live and the mode is not
   Off, and **absent** otherwise - never `null` (the policy's `until_ms` is the time rules' form). The phone reads the
   time left once per apply as `until_ms - TrustedClock.nowMs()` and sets its end on elapsed realtime, capped at 61
   min from when it started the session: the wall clock isn't locked during an override on every phone
   (`lockDateTime`), so it is never read for this, and no clock can stretch a session.
3. **Fixes go through a lean route, `POST /api/devices/follow`**, not the status report: 120 full syncs an hour would
   hold the sync mutex, re-run `AppEnforcer.apply` and the server's whole intake for a few coordinates. The route
   takes `{session, fixes, searching?}` and reuses `report_fixes` + `intake` unchanged - so Off stores nothing, each
   fix is stored once, and the zones are judged as usual (an arrival during a Følg is still an arrival).
4. **The route's answer is the second stop path**: `{"state": "on", "until_ms"}` or `{"state": "over"}`. A Stop
   reaches the phone by the nudge within seconds, else by the next batch's answer within 30 s, else by its own end.
5. **Cadence** (pure `FollowPlan`, launcher): fixes every 15 s (`LocationRequest` interval 15 s, min 10 s,
   `QUALITY_HIGH_ACCURACY`), from `FUSED_PROVIDER` when present and enabled, else `GPS_PROVIDER`. **One batch cadence,
   30 s**: while moving (the newest fix at least max(25 m, the larger accuracy) from the last one sent) every unsent
   fix goes; while still only the newest. GPS stays on throughout, so a kid who starts moving shows within 15-30 s.
   The location callbacks drive the batches (a callback 30 s or more after the last batch sends one), and a short
   wake lock covers each POST; no session-long wake lock (§9).
6. **No fix**: after 45 s without one the phone sends an empty batch with `searching: true` every 30 s, so the
   parent can tell "phone there, no position" from "no contact". Only in that state a timed partial wake lock (to
   the session's end at most) keeps the 30 s tick; the next fix releases it. Indoors with Google's location accuracy
   on, the fused provider gives Wi-Fi fixes; with it off, the row shows the last position (no Wi-Fi places attempt,
   §13).
7. **Offline and the queue**: unsent fixes queue (CE prefs `follow_v1`, at most 120 - the hour at 30 s -, the newest
   kept). Oldest first (the zones' time order), at most 20 and 8 KiB a batch; **while more than 20 wait, batches go
   back to back until the queue is empty**, so the current position follows a dead zone within seconds. The server
   takes fixes captured inside the session's window (start - 1 min to end + 1 min) for 24 h after its end, then
   answers `over` with nothing stored and the phone drops the queue.
8. **The queue after the end** belongs to the sync: `FollowSessions.apply` (D10) posts the leftovers, back to back,
   once per sync until the queue is empty, answered `over` past 24 h, or 24 h old. Under Off the sync drops `follow_v1`
   in the same line as `clearCachedFix` (P-L3), and the service stops.
9. **The mode.** Off: no Følg - the row isn't drawn, the start route answers 400, a switch to Off ends a live session
   (Q1). On request and Regularly: Følg works the same. `locationStaysOn` takes a fourth input, a live session
   (`FollowSessions.live`), in the sync and in `WifiNetworksActivity`. Switched off mid-session by anyone, the service
   switches Location on again, at most once a minute.
10. **Location never stays on after a session (H1).** A marker of the session's own, `location_switched_on_by_follow`
   (default prefs, `commit()` **before** the switch-on, removed **after** the switch-off), set only when the service
   itself switched Location on. `FollowSessions.apply` runs at every sync **right after `ZoneWatch.apply`, before the
   location step**, and at the anchor's start: with no live session and the marker set, it switches Location off
   unless `locationStaysOn` (the hardening switch, zones) wants it on, then clears the marker - so a phone that died
   mid-session and booted after the end is off again at its first sync. The fix's own marker and
   `restoreAfterDeadFix` stay as they are; `restoreAfterDeadFix`'s `staysOn` counts a live session.
11. **Who starts it**: `FollowSessions.apply(policy)` (D10's place) starts or stops the service to match the accepted
   cached policy (pure `followPlan(follow, timeLeft, running, ended)`) - never from a boot receiver. A policy
   `Fallback` (no usable policy) stops it. **An ended session never restarts (M5)**: the phone keeps the ids of the
   last 8 sessions it saw end (by `over`, its end timer or the 61-min cap; CE prefs `follow_v1`), and `followPlan`
   refuses an ended id even when a stale cached policy still names it.
12. **One live session a phone.** Start while one is live changes nothing and lands on the live row: the INSERT is
   conditional (`WHERE NOT EXISTS` a live one) in one statement, so two parents pressing at once get one session,
   the first press's length. Stop by either parent ends it. No extend: after the end, one tap starts a new one.
13. **The parents hear of each start (M6)**, as of Regularly's (privacy review M2): a no-switch event
   `parent_events::location_follow`, pushed to every parent at once (`Push::Now`, dedup key = the session id, target
   Locate `#follow`), worded "{parent} følger {phone} i {minutes} min". Stop and the end by time raise nothing. Both
   go to the security log (`location_follow_started` with the minutes, `location_follow_stopped`), with the phone in
   their detail as the other location events; commands, not settings saves (`settings_log::NOT_SAVES`) (Q2).
14. **For "Følg meg hjem" later**: `started_by` (`parent` now; a later `kid`), the session id on every batch, and the
   route's `over` - which lets the server end a session on an arrival without the phone knowing the zones. Nothing
   else is built for it now.
15. **The zone watch during a session (M7).** The Følg stream is one of our own: it opens a stream span and counts in
   `ownTeaching` for its whole span (a small internal entry in `WifiPlaces`, beside `spanOpened`/`spanClosed`). So the
   passive feed drops its fixes as our own (`reason=own`) and teaches nothing from them; the moving series starts no
   check while a session runs and a running series ends (`SeriesEnd.FOLLOW`) - the server has a fix every 30 s; the
   heartbeat and the fences run as they are (the heartbeat's fix is quick with GPS warm).
16. **Retention**: session fixes are ordinary `device_locations` rows under the phone's "Keep history for" (Q3); the
   session rows (no coordinates) are pruned with them and at Off's erase.

## 3. The wire (one commit: server, the launcher's DTOs and client, the contract)

- **Policy**: `location_policy.follow` = `{"id": 41, "until_ms": 1798790400000}`, absent when there is none (serde
  `skip_serializing_if`), so `policy_json_keys_snapshot` keeps its fixture without a session; a test of its own
  checks the key with one. Launcher: `LocationPolicy.follow: LocationFollow? = null`, `LocationFollow(id: Long,
  untilMs: Long)`; `PolicyResponseCompatTest` reads both.
- **`POST /api/devices/follow`** (bearer, `RouteClass::General`, at most 8 KiB, 413 above):
  `{"session": 41, "fixes": [LocationReport...], "searching": false}` - 0-20 fixes in the status report's
  `LocationReport` shape (`age_ms` included). Answers: 200 `{"state":"on","until_ms":...}` (fixes stored,
  `phone_seen_at` set), 200 `{"state":"over"}` (late fixes inside the window stored; none past 24 h), 404
  `{"state":"over"}` for another phone's or an unknown session, 400 for a body that doesn't read. Declared in
  `device_routes.rs`; `docs/notes/server/device-api.md` gets its line.
- **Contract** `contracts/core/location_follow.json` (design 167, by hand): the policy piece, a batch, each answer,
  and the window's edges; server `tests::location_follow`, launcher `LocationFollowContractTest`; a README row.
- **Channel**: `notification_channels.json` gets `{"key": "follow", "id": "launcher:follow", "nb": "Deler posisjon",
  "en": "Sharing location", "feature": null, "orange": false, "attention": false}`.

## 4. Server

- **Migration 0197** `location_follows`: `id`, `device_id` (cascade), `started_at`, `until_at`, `started_by`
  (`'parent'`), `admin_id` (null after the account goes), `ended_at`, `end_reason` (`stopped`, `location_off`),
  `stopped_by`, `phone_seen_at`, `searching_at`. Live = `ended_at IS NULL AND until_at > now`. An index on
  `(device_id, started_at)`.
- **Routes** (full auth, as Update Location): `POST /devices/{id}/follow` with `minutes` in `FOLLOW_MINUTES = [10, 30,
  60]` (else 400; Off, not set up or access removed: 400 via `skip_reason`), `POST /devices/{id}/follow/stop`; both
  log, nudge, and redirect to `/devices/locate?device={id}#follow`; the start raises D13's event.
  `GET /devices/{id}/follow.json?after=<row id>` (`no_store_path`): `{state, line, orange, left, points}` - every word
  the server's, in the page's language; `points` are the session window's `device_locations` rows **with an id above
  `after`** (insert order, so a late queued fix is never skipped), in `locations.json`'s point shape plus its `id`.
- **The states** (`follow::state`, pure, a fixed clock): `waiting` (no batch yet, under 2 min), `no_answer` (no batch
  yet, 2 min or more), `searching` (batches, no fix yet, under 2 min into the session), `live` (a fix under 2 min
  old and a batch under 2 min old), `stale` (else: the newest fix or the last batch 2 min old or more), `over`,
  `none`. The 2 min is four batches. **Revision 3 replaces these states** (§15.4: a fix counts by its seen time, and
  batches that stopped are `no_answer`).
- **Ends**: Stop sets `ended_at`/`stopped_by`; `update_location_policy` to Off ends a live one (`location_off`);
  time ends it by `until_at` alone (no job). Retention prunes rows older than the phone's history setting.
- **Privacy notes**: "What the server collects" (`docs/notes/server/retention-and-crashes.md`) gets a line: during a
  Følg a fix every 15-30 s for up to an hour, kept as the trail is (Q3); the sessions (who started one, when, how
  long) as long as the history.

## 5. The PWA (Locate, one phone)

- **The row** `#follow`, after Update Location, drawn unless the mode is Off or the phone can't answer
  (`skip_reason`). **Both states are drawn by the server**, one `hidden`: at rest the label "Følg", three small
  buttons "10 min" "30 min" "60 min" (one form, `name=minutes`) and an (i); live "Følger" with the state as its value,
  and "Stopp" (its own form). No confirm: nothing is lost.
- **While a session is live**, Update Location's row is drawn `hidden` and its wait isn't started (a `?requested=1`
  load with a live session doesn't wait): a Følg fix would otherwise reload the page at the map.
- **The live view** (`static/locate.js`, `data-follow` on the map box with the newest row id): every 10 s while the
  page is visible, `follow.json?after=` - new points go, in `captured_at` order, into a **Leaflet layer of their own**
  (the trail's colour, its dots; `draw()` never clears it) whatever the trail chip says; the marker moves to the
  newest (drawn fresh, as today's newer-than-shown fix); the row's value and orange class take `line`/`orange` by
  `textContent`. The map follows the marker until the parent drags it. Nothing else on the page changes, so nothing
  can jump.
- **On `over` or `none`** the script swaps the two drawn states (`hidden`), shows Update Location again and stops
  polling - no page fetch (Locate's scripts aren't swap-ready, and making the map box so isn't worth it).
- **Screen readers**: the time left, which changes every minute, is outside any live region; a `role="status"` span
  holds only the orange line, so it speaks when something goes wrong.
- **Without JS** the row's state is server-rendered at each load; Stop and the lengths work as forms.

## 6. The kid's phone

- **The notice is the service's own notification**, channel `launcher:follow` at `IMPORTANCE_LOW`: in the shade and as
  a small status-bar icon, no sound, no vibration, no heads-up, no badge; `VISIBILITY_PUBLIC` (it holds nothing
  private); ongoing; no tap action and no buttons. Icon: Material Symbols' `location_on` (Apache-2.0, the existing
  script). One line, "Deler posisjon til 14:30", the time in the phone's clock format; no countdown that ticks.
- **During a time rule's lock** the shade is closed, so `LockActivity` shows the same line, quiet, under its clock,
  while a session runs - the kid always sees that the phone shares where it is.
- **Nowhere else.** Android's own location indicator shows too. Kid Settings' existing line ("Telefonen deler hvor
  den er med mamma og pappa.") stays as it is.

## 7. Words (nb / en)

Checked against "Words in the UI": a word or two per label, the explanation behind one (i), orange only for what is
wrong.

| Where | nb | en |
|---|---|---|
| Row label, at rest | Følg | Follow |
| Its choices | 10 min · 30 min · 60 min | 10 min · 30 min · 60 min |
| Its (i) | Telefonen sender posisjonen ofte i tiden du velger, og viser et lite varsel så lenge. Stopper av seg selv. | The phone sends its position often for the time you pick, and shows a small notice meanwhile. Stops by itself. |
| Row label, live | Følger | Following |
| Live value | 24 min igjen | 24 min left |
| Last minute | Under 1 min igjen | Under 1 min left |
| Waiting | Venter på telefonen … | Waiting for the phone… |
| Searching | Leter etter posisjon … | Looking for a position… |
| No answer (orange) | Telefonen svarer ikke | The phone isn't answering |
| Stale (orange) | Siste posisjon 14:02 | Last position 14:02 |
| Stale, no fix ever (orange) | Leter etter posisjon … | Looking for a position… |
| (i) behind an orange line | Telefonen kan være uten dekning, i flymodus eller inne uten GPS. Følg fortsetter til tiden er ute. | The phone may be without signal, in airplane mode or indoors without GPS. Follow goes on until the time is up. |
| Stop button | Stopp | Stop |
| Start refused (400) | Posisjon er av for denne telefonen. | Location is off for this phone. |
| Parent event / push | {parent} følger {phone} i {minutes} min | {parent} is following {phone} for {minutes} min |
| Security log | Følg startet ({minutes} min) · Følg stoppet | Follow started ({minutes} min) · Follow stopped |
| Kid: notice, rule screen | Deler posisjon til {time} | Sharing location until {time} |
| Kid: channel | Deler posisjon | Sharing location |

## 8. Failure cases

- **No GPS fix**: "Leter etter posisjon …", then orange "Siste posisjon 14:02" after 2 min.
- **The phone misses the start** (offline, stream down): any sync inside the window starts it with the time left (the
  stream's reopen sync, the backstop); none: "Telefonen svarer ikke".
- **Restarted mid-session**: the anchor's start reads the cached policy (offline too) and resumes for the time left.
  Before the first unlock nothing runs (the anchor isn't direct-boot aware, as today's syncs); the PWA shows the stale
  line, and the power events say "restarted" as today. **Booted after the end**: the ended id or the time left keeps
  it stopped (D11), and Location goes back off if the session had switched it on (D10).
- **The end while offline**: the phone ends by its own timer (D2) and marks the id ended; the sync posts the queue
  when the network is back (D8).
- **Stop while offline**: seen at the next sync (policy without it) or batch (`over`); a reboot in between finds the
  cached policy still naming it and resumes until one of those or the end - at most the session's own length.
- **Two parents**: one session (D12).
- **The server down**: fixes queue (D7), batches retry at the cadence; the session still ends on the phone. The PWA
  is on the same server.
- **Airplane mode** (Kid Settings' Flymodus): GPS keeps fixing, nothing is sent until it's off; the stale line.
- **The service refused** (a `SecurityException` at `startForeground`): logged, no retry loop; the next sync tries
  again once. The parent sees "Telefonen svarer ikke".
- **Battery runs out**: today's shutdown event with its last position.

## 9. Android 14-17

- **Start from the background [docs][code]**: the service is started by the sync, usually with no activity on screen.
  Android 12+'s background FGS start limits exempt a device owner - the path `SyncRunner` already relies on. The
  location access of a background-started FGS is not limited by "while in use" because the app holds
  `ACCESS_BACKGROUND_LOCATION` (self-granted). F1 checks both with the screen off on 14 and 16.
- **Doze with the screen off [docs][code]**: the FGS keeps the process at or above Doze's network threshold
  (`FOREGROUND_THRESHOLD_STATE`, as the VPN's note in `push-and-play.md` says), so batches go out; an FGS's wake locks
  aren't disabled in idle; deep Doze needs the phone still anyway. The location callbacks every 15 s wake the process
  and drive the batches (D5), so only the no-fix tick needs a wake lock (D6). The end is an exact while-idle alarm
  (as `BackstopAlarm`), besides the callbacks' own check. J1 checks the cadence in a pocket.
- **Android 14 (34)**: `foregroundServiceType="location"` in the manifest and on `startForeground`; the manifest
  adds `FOREGROUND_SERVICE_LOCATION` (a normal permission); a location permission must be held **at** the call, so
  the grants come first (as `LocateCommands`). FGS notifications became swipe-away on 14, except a device policy
  controller's; the FGS Task Manager's Stop (13+) spares device-owner apps - F7 checks both.
- **Android 15 (35)**: the FGS timeouts hit `dataSync` and `mediaProcessing`, not `location`; the boot-receiver
  start ban doesn't apply (D11: never started from a boot receiver).
- **Android 16 (36, the Jelly Star)**: nothing in the notes changes this path; the job-quota change doesn't touch it
  (no jobs).
- **Android 17**: not run; nothing new in 17 is used. The claims are the docs'.
- **APIs**: `LocationRequest.Builder`, `FUSED_PROVIDER`, `ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION` are all at or
  below 34: no `SDK_INT` gate.
- **Battery**: at most an hour of GPS plus a small POST every 30 s on a phone already on Android's battery allowlist;
  expected a few percent, cold weather more. J2 measures it.

## 10. Tests, emulator rows, the Jelly Star

**Server** (lean): start → policy carries `follow`, Off → absent and the session ended, no session → the key absent;
two starts at once → one row; Stop by the other parent; the start's event pushed once per session; the route stores
fixes through `intake` (Off stores none), refuses another phone's session (404), takes a late fix in the window and
answers `over`, drops one past 24 h; `follow.json?after=` returns a late queued fix older than rows already shown;
each `follow::state` at its edge; the start and stop redirects land on `#follow` (`assert_lands`); `follow.json`
no-store; the contract and snapshot tests; the i18n tests. **JS** (`jstest/locate.test.js`): the poll adds points in
time order on their own layer (a trail redraw keeps them), moves the marker, stops when hidden, swaps the row's
states on `over` with no fetch; Update Location's wait doesn't start while live. **Launcher**: `FollowPlanTest`
(start/stop by the policy, the time left and the 61-min cap; an ended id refused from a stale policy; moving/still
batches; `searching`; the queue's cap, order and back-to-back drain; the leftovers posted by the sync; Off drops the
queue; **no live session with the follow marker set → Location off and the marker cleared, unless `locationStaysOn`**),
the contract test, `locationStaysOn` with a session, `NotificationChannelsTest`.

**Emulator** (Android 14 and 16 only; the owner's OK first, timeboxed, the gate recipe; jelly36 for screenshots;
fixes fed by `adb emu geo fix` in a loop or a GPX route):
- **F1 start in the background**: another app on top, screen off, press 30 min → the notice within ~10 s,
  `dumpsys activity services` shows the service with type `location`, the trail grows every ~30 s; no jump.
- **F2 still**: one position for 5 min → one fix a batch; moving again → every fix.
- **F3 stop**: Stop in the PWA → the notice gone within ~10 s; under On request Location back off; the row back to
  rest without a reload.
- **F4 the end**: a 10-min session ends by itself; airplane mode across the end → it still ends, the queue arrives
  after (back to back).
- **F5 restart**: reboot mid-session → resumes after the unlock with the time left. **F5b**: under On request with
  Location off before the start, power off mid-session, boot after the end → no service, Location off at the first
  sync.
- **F6 no fix**: no fixes fed → "Leter etter posisjon …", then the orange line.
- **F7 the notice**: swipe it, open the FGS Task Manager → it stays, no Stop; a time rule on → the line on the rule
  screen.
- **F8 two parents**: two browsers press at once → one session, one push.

**The Jelly Star (Android 16)**, a real walk outdoors, screen off in a pocket:
- **J1**: start latency over mobile data; the cadence with the screen off while walking (light Doze).
- **J2**: battery before and after a full 60-min session.
- **J3**: the notice on the small screen and the lock screen; the location indicator.
- **J4**: indoors with Google's location accuracy on and off (what the row shows).

## 11. Steps and sizes

1. **S1 server + wire (M)**: migration 0197, the routes, `follow::state`, the policy field, `POST
   /api/devices/follow`, `follow.json`, the row and `locate.js`, the event and push, the words, security log,
   retention, Off's end, the privacy line, the contract and its README row - with the launcher's DTOs, client and
   contract test in the same commit.
2. **L1 launcher (M)**: `FollowService` (manifest, type, permission, channel, notice), `FollowPlan` and
   `FollowSessions.apply`, the ended ids, the queue and its drain, the Location switch and its marker, the own-stream
   span, the series' stop, the rule screen's line.
3. **Gate**: F1-F8, then J1-J4. Release: the server first, the launcher RC with its `min_server`.

## 12. Questions for the owner

Answered 2027-01-01 (the owner: "2. Ok 3. Ok", then "ok kjør på" after Q1 was explained): Q1, Q2 and Q3 as recommended.

- **Q1 - Location "Off".** Recommended: **no Følg while Off** - Off means off (it erases every fix); switch to "Bare
  når jeg spør" first, a choice that takes a second. Other: Følg turns Location on for the session only.
- **Q2 - The push at each start.** Since the privacy review (2026-11-17, M2), turning location to Regularly is pushed
  to every parent with no switch, so a misused parent session can't quietly track the kid; Følg tracks more closely.
  Recommended: **the same - one push to every parent at each start**, no switch. Other: the security log only.
- **Q3 - Keeping the session's trail.** Recommended: **as the rest of the history** ("Keep history for", 7 days by
  default) - the ski day's trail is there after. Other: the session's fixes deleted a day after it ends.

## 13. Not chosen

- **The status report for the fixes**: a full sync every 30 s (D3).
- **A `follow` command**: delivered once; a restart or a missed sync loses it (D1).
- **The anchor with a second FGS type**: a refused `startForeground` would hit the anchor that carries every sync and
  the stream.
- **The Wi-Fi places attempt when GPS is lost** (rev 1's D6): its own GPS try, maybe an Apple lookup, an `Ask` and the
  motion state for a lodge case; later, if J4 shows the need. **Revision 3 takes a smaller form of it** (§15.6: the
  Wi-Fi lookup alone, beside Følg's own GPS, no `Ask` of the heartbeat's) after the live finding of 2027-01-02.
- **A slower cadence at low battery**: an hour at most; one cadence is simpler.
- **A session-long wake lock**: the callbacks drive the batches (§9).
- **A ticking countdown or the parent's name on the kid's phone**: calmer without.
- **Extend while live**: Stop and start again after the end is one tap (D12).
- **Følg on the Alle view**: one phone at a time.

## 14. QA map (design QA of rev 1)

| Finding | Fix in rev 2 |
|---|---|
| H1 Location can stay on after a dead session | D10: the session's own marker, cleared by `FollowSessions.apply` at every sync and the anchor's start; FollowPlanTest case; F5b |
| M1 `handySwap.refresh` reloads Locate | §5: both row states drawn, toggled with `hidden`, no fetch |
| M2 `after=<captured_at>,<id>` skips late fixes | §4: `after=<row id>`, the client places points in time order |
| M3 20 a batch delays the current position | D7: back to back until the queue is empty |
| M4 no owner for the queue after the end; Off | D8: the sync posts the leftovers; Off drops `follow_v1` beside `clearCachedFix` |
| M5 an ended session restarts from the cache | D11: the last 8 ended ids, refused by `followPlan`; tested |
| M6 no push, against privacy review M2 | D13: a no-switch push to every parent per session; Q2 names the precedent |
| M7 the Følg stream feeds the passive feed | D15: own stream span and `ownTeaching`; the passive feed, series and heartbeat during a session |
| L1 "the sync's tail" vs `ZoneWatch.apply`; `WifiNetworksActivity` | D10: right after `ZoneWatch.apply`, before the location step; D9: both callers take the session |
| L2 the clock isn't always locked | D2: `TrustedClock.nowMs()` once, the end on elapsed realtime, the 61-min cap |
| L3 over-built | D6/§13: places attempt dropped; D5: one 30 s cadence, low-battery step dropped; §4: `stale` merges two states |
| L4 `draw()` clears the layer | §5: a layer of its own |
| L5 Update Location's wait reloads on a Følg fix | §5: hidden and not waiting while live |
| L6 aria-live; the log's phone | §5: only the orange line in `role="status"`; D13: the phone in the detail |
| L7 Doze | §9: the threshold, wake locks, the callbacks drive the sends, the end alarm |
| L8 the kid under a rule's lock; the data table | §6: the line on `LockActivity`; §4: the privacy line |
| L9 absent vs null | D2, §3: absent, the snapshot's fixture unchanged, a test of its own |

## 15. Still phone, indoors (revision 3)

**The finding (2027-01-02, Android 16, a phone that had lain still indoors for days).** The owner started a 10-min
Følg. The map said "1 min ago": its time is the fix's seen time, `max(captured_at, resent_at)`, and a still re-send at
18:03:41 had vouched for a `vibb_wifi` fix of 17:58. The Følg row said orange "Siste posisjon 17:58". The owner: "det
skal være tydelig at nå er telefonen på sted x". Of a ski lift: "vil den tro at den ligger i ro mens den egentlig er i
bevegelse? Isåfall bør vi bare ignorere at den ligger i ro" (answered: a real fix always wins, and "still" means the
motion sensor has not fired since the last fresh fix). Of the Wi-Fi lookup: "Enig i å bruke wifi oppslaget / apple
wifi". All four changes below are approved. This section adds to D1-D16 and replaces §4's states.

### 15.1 What the code says [code, `main` 497d61975]

- **Two ages.** `handlers::follow::newest_fix` reads `captured_at` alone. The same newest row on the map goes through
  `DeviceLocation::seen_at` (`models.rs`) → `locate::Fix::seen` / `Seen::of`. So one page gives two ages for one
  row. The window check (`in_window`) also reads `captured_at`, so a fix from before the session that is re-sent during
  it never counts.
- **Følg's fixes are its own stream's alone.** `FollowService.onFix` queues the `fused`/`gps` callbacks only. Indoors,
  still and in Doze, they give nothing: `followSearching` → empty batches.
- **No Wi-Fi.** D6/§13 dropped the places attempt, so with Google's location accuracy off (the network provider off)
  an indoor Følg has no source at all.
- **No re-send on the batch route.** `handlers::follow::batch` calls `zones::intake(…, None)`. The route cannot say
  "the fix you have is still current" the way the status report's `zone_watch.still` does (`zones::mark_resent`, which
  is private and reached only through `intake`'s `resent`).
- **One word for two states.** `follow::state` folds "batches still arriving, no fix" and "batches stopped" into
  `Stale` (orange "Siste posisjon …"). `NoAnswer` happens only when no batch ever came.
- **A dead column.** `mark_seen` writes `searching_at`, and nothing reads it.
- **The still rule exists on the phone, for Regularly phones only.** `stillVouched` / `reportStill` (`ZonePlan.kt`)
  and the flags under `MotionGate` (`ZoneSensors.kt`): `STILL` means `TYPE_SIGNIFICANT_MOTION` has not fired (and
  nothing marked a move) since the last genuinely fresh fix. The vouch holds for 4 h from `stillFrom`. After that it
  holds only after a failed cap try, up to the 24-h ceiling (`stillCeilingPassed`, from `ceilingFrom`). `stillOn`
  (`stillWatchActive`) is mode `interval` only. Under "Bare når jeg spør" the gate is stopped (moved) and
  `reportStill` is false.

### 15.2 Decisions

17. **One age per row (change 1).** The Følg row, its window check and its "Siste posisjon" time read the newest
    row's seen time, the same row and the same `seen_at()` as the map. `follow.json` also carries the marker's tag,
    so the map's age and the row's stay one age for the whole session, not only at load.
18. **"Not answering" is its own state (change 2).** The row is live whenever the newest fix was seen under 2 min ago
    inside the window, whatever brought it: a batch, a vouch, or the status report's still re-send. Otherwise, batches
    that stopped 2 min or more ago are `no_answer` ("Telefonen svarer ikke", existing words). Batches arriving with
    no new fix are `searching` early and `stale` after that. `searching_at` is no longer written, and the wire's
    `searching` goes (an empty batch says it).
19. **A still vouch in the batch (change 3).** A batch with no fix of the session carries `still` when the Følg vouch
    holds (D20). The server marks that stored fix resent (`resent_at` now, `still_since` as the phone says), as the
    status report's re-send does: the row stays quiet and the map says "nå". It only marks a fix the server already
    has and never stores one. A real fix always wins: a batch with a fix never carries `still`, and the server ignores
    `still` in any batch whose `fixes` isn't empty - judged on the body, before the window filter (QA L1).
20. **The vouch is the status report's rule, tightened for a session.** It holds only while all of these are true:
    - the phone is a Regularly phone (`stillOn`);
    - `motion == STILL`;
    - the cached fix is the vouch (`cachedIsVouch`);
    - the 24-h ceiling has not passed.
    
    The session adds conditions of its own:
    - **no fire since the session began** (the owner's "bare ignorere at den ligger i ro" once it has moved);
    - **the `spoiled` latch is clear.** It is set for the rest of the session - persisted with the session's id in
      `follow_v1`, so a process death keeps it (QA M2a) - by any of:
      - a session fix (GNSS or Wi-Fi) apart from the vouch, or moving;
      - a Følg Wi-Fi fix the verdict refuses as a disagreement with the vouch (QA M1);
      - a new vouch V2 apart from the one read at the start (a cap try's fresh fix, a scan mismatch and then a fresh fix;
        QA M2b);
      - `followVouch` seeing `motion != STILL` at any batch (QA M2b) - a fire, a scan mismatch, or a restart's `MOVED`;
    - **past the 4 h, only while Følg's own stream has searched 45 s with nothing.** That search is a failed try,
      stronger than the heartbeat's cap try, which runs GPS only 15-60 s.
21. **The Wi-Fi lookup in Følg (change 4).** While Følg's stream has given no fix for 45 s and the network provider
    is off, the service runs a **Wi-Fi-only places attempt** (`AttemptPath.FOLLOW`) at most every 60 s, in the places
    slot when it is free. It reuses the scan, the learned lookup, the Apple ask (at most every 10 min a session), the
    single-router fix and design 131's check and verdict. It runs no GPS of its own (Følg's stream is the GPS), no cell
    fix, no teach, and takes no print. Its fix goes into the session's queue like any fix: `vibb_wifi` /
    `vibb_apple`, its accuracy circle on the map, a quiet row. **A Wi-Fi fix refused as a disagreement with the vouch
    spoils the vouch** (QA M1, decided: the owner's own principle), and from then on the session's `Ask` carries no
    `stillVouch`, so the next Wi-Fi fix is judged as on the move and used as a position.
22. **Følg stays read-only to the zone watch** (D15 kept). The vouch and the Wi-Fi attempt read the still state, the
    cached fix, the places table and the Apple rows. They write nothing of the heartbeat's: no `stampVouchRenewed`, no
    cap-fail count, no motion flags, no print, no `LastGnss`, no `KEY_LAST_GPS_TRY`. The attempt path's shared writes,
    one by one (QA M3), in `AttemptPlan.WIFI_ONLY`:
    - **skipped**: the Wi-Fi teach (`ask.teachLater` is never set or run), the `StillPrints.drop` at the attempt's start
      (`NO_SENSOR`/`DISTRUST` - the heartbeat's to judge), the print, the shadow verdict, the GPS-vs-Wi-Fi pairs;
    - **`zone_watch.wifi_disagreed` counts once per session**, at the first disagreement (the one that spoils): it is
      the same evidence the counter exists for, but sixty attempts an hour at one wrong place are one event, and
      skipping it would hide the very case M1 acts on;
    - **kept, as any attempt's**: the table's upkeep (the rows' `lastSeen` at most daily, `touchRouter`), the Apple
      rows, negatives and tombstones (`storeApple`, `reconcileApple`), the Apple waits (shared, §15.6), the stale
      guard's readings in memory, and the scan refusal counts.
23. **No new words.** A Wi-Fi fix is a position. The circle says how precise it is, and the row stays quiet (§15.8).

### 15.3 Change 1: one age for one row

- **Server**:
  - `handlers::follow::newest_fix` returns the newest row by `captured_at DESC, id DESC`, as the map's
    `locate::newest_fix` does, with its `seen_at()` and `in_window` judged on that seen time (start - 1 min to
    end + 1 min).
  - `follow::state` and `follow::view` take that seen time, so "Siste posisjon {time}" is the seen clock.
  - `follow_json` adds `tag`, `fresh` and `label` for that row: `locate::age_tag` (made `pub(crate)`, the Alle view's
    "nå", "2 min"), `zones::fresh` under the phone's mode and interval, as `Seen::of` judges them, and the marker's
    spoken label as the page's `data-marker-label` words it (QA L3).
- **PWA** (`static/locate.js`): `followSays` sets `mark.tag` / `mark.fresh` / `mark.label` from the answer. When they
  changed, the drawn marker gets a new icon (`drawnMarker.setIcon(Mk.icon(…).icon)`, the same `row` shape `drawMark`
  builds) and `speak()` runs again on the new element (its `role` and `aria-label`). Nothing moves or scrolls, nothing
  is fetched but `follow.json`, and the map's view is left alone. A Følg point the marker moved to takes the same tag.
  **Focus**: Leaflet replaces the icon's element, so a keyboard focus on the marker is lost at a swap; the swap is
  therefore skipped while the marker's element holds focus (`doc.activeElement`) and done at the next poll after it
  leaves - the tag is at most a poll late for that reader.
- **Wire**: `follow.json` only (the PWA's own JSON, no contract). No phone change.
- **Tests**:
  - `follow::tests`: a fix captured before the window but re-sent in it is `live` and its line the re-send's clock;
    the map's `Fix::seen` and the row's time agree for one row.
  - `jstest/locate.test.js`: a changed `tag` redraws the icon once with no fetch and labels the new element, an
    unchanged one does nothing, a focused marker waits for the next poll.
- **Copy**: none new.

### 15.4 Change 2: "not answering" apart from "no new fix"

- **`follow::state`** (pure, a fixed clock), in this order, with `fix = (seen, in_window)` and `batch = phone_seen_at`:
  1. `none` without a session; `over` once it isn't live;
  2. `live`: `fix` is in the window and `now - seen < 2 min` (any path);
  3. `waiting`: no batch yet, under 2 min since the start;
  4. `no_answer`: no batch yet and 2 min or more since the start, **or the last batch is 2 min old or more**;
  5. `searching`: under 2 min since the start, whatever the fix (no live fix yet - step 2 took those; QA L4);
  6. `stale`: else (batches arrive, no fix seen in 2 min) - orange "Siste posisjon {seen clock}", or orange
     "Leter etter posisjon …" when the phone has no fix at all.
- The phone sends a batch every 30 s while a session runs (fixes, or empty while searching), so a phone that answers
  is never `no_answer`. A phone with no network (a lift without coverage, airplane mode) now reads "Telefonen svarer
  ikke" instead of "Siste posisjon": that is the true reason.
- **`mark_seen`** drops `searching`. The column `searching_at` stays in 0197 (frozen), unused; `data-model.md` says so,
  and a later migration of this table may drop it. **No migration in revision 3.**
- **Tests** (`follow::tests`):
  - batches stopped 2 min with a fix 5 min old → `no_answer`;
  - batches at 30 s and a fix 5 min old → `stale`;
  - a status report's re-send under 2 min with batches stopped → `live` (one age);
  - each edge at 1:59 and 2:00.
- **Copy** (QA L5): each orange state gets its own short (i), replacing the one shared text (`locate.follow.orange_info`
  goes): `no_answer` - "Uten dekning, i flymodus eller av." / "Out of coverage, in airplane mode or off."; `stale` -
  "Telefonen svarer, men finner ikke posisjon. Ofte innendørs." / "The phone answers but finds no position. Often
  indoors." `follow.json` carries the (i)'s words as `info` (empty when not orange), set by `textContent` as `line` is;
  the server draws the page's first one. §15.8's table.

### 15.5 Change 3: the still vouch in the batch

**The rule, pure** (`FollowPlan.kt`, `followVouch`). It returns the fix to re-send, or `null` with a reason for the log
(`Følg vouch fix=vouch|session|none reason=off|fix|motion|fired|apart|ceiling|notvouch|searched`). It returns `null`
when any of these holds:

- not Regularly (`stillOn` false: `off`);
- the batch carries a fix (`fix`);
- `motion != STILL` (`motion`);
- `MotionSnapshot.fires` differs from the count read at the session's start (`fired`);
- the session's `spoiled` latch is set (`apart`);
- `stillCeilingPassed(now, ceilingFrom)` (`ceiling`);
- the cached fix isn't the vouch (`notvouch`, `cachedIsVouch` as the sync reads it);
- more than 4 h since `stillFrom` and the stream hasn't searched 45 s with nothing (`followSearching` false: `searched`).

Otherwise it re-sends the newer of the vouch V (`ZoneWatch.lastFreshFix`, the cached fix) and the session's last sent
fix - **the latter only when `followVouch` itself finds it within both accuracies of V and not moving** (QA M2a: the
rule never trusts the latch alone).

**The latch** (`spoiled`, CE prefs `follow_v1` as `{session, spoiled}`, read back at `begin` for the same id and
dropped for another; QA M2a). It is set, with its reason logged (`Følg vouch spoiled reason=apart|moving|wifi|vouch|
motion`), by:

- `followVouchSpoils`: a session fix (GNSS or Wi-Fi) further than both accuracies from V (an unknown accuracy counts
  as apart), or whose speed is over `MOVING_SPEED_MPS` (1.5 m/s);
- a Følg Wi-Fi fix `wifiVerdict` refuses as a disagreement with the vouch (`REFUSE`, `disagreed`; QA M1, §15.6);
- **V's identity** (QA M2b): `begin` records V's time and coordinates; a later V2 (the heartbeat's cap try, or a scan
  mismatch and then a fresh fix) further than both accuracies from V1 spoils, one within them becomes the V the rule
  reads;
- `followVouch` seeing `motion != STILL` at any batch (QA M2b): a fire, a scan mismatch's `STILL_SINCE_TRY`, a
  distrusted sensor, a new process's `MOVED`. So a restart mid-session ends the vouch for the session (the cost: a
  reboot indoors reads orange for the rest of it, unless Wi-Fi fixes come - accepted, a restart is rare in a session).

**Checked for Følg:**

- **A move during the session.** A fire sets the flags (`motion` leaves `STILL`), and the count differs from the
  session's start. That is enough by itself, and unlike the status report's rule it stays off for the rest of the
  session: a fresh fix at rest afterwards (the heartbeat's, mid-session) does not bring the vouch back. A move the
  sensor misses but the satellites or the Wi-Fi see is caught by the latch (apart or moving). **A vouch cannot outlive a
  move that fires the sensor or that any session fix sees.**
- **The sensor re-armed at session start.** Følg arms nothing itself. On a Regularly phone, the start's sync runs
  `ZoneWatch.apply` → `MotionGate.watch` (armed if it isn't) before `FollowSessions.apply`. A re-arm never clears a
  flag: after a fire before the session the gate stays moved until a fresh fix. So a re-arm cannot make a vouch, and
  the session's fire count is read after it (in `FollowService.begin`). A restart mid-session starts a new process
  `MOVED` (or as the old one left it after our own update, `restored`): the persisted latch is read back, and
  `motion != STILL` at the first batch sets it if it wasn't - no vouch again in that session. An update that restores
  `STILL` keeps a clear latch clear; the fire count is read again at the new start.
- **How long it holds.** Under 4 h from `stillFrom`: from the start's first (empty) batch. From 4 h to the 24-h
  ceiling: once the stream has searched 45 s with nothing (the failed try). Past the ceiling: never. A 60-min session
  on a phone that has lain still for days (the owner's case, whose vouch was renewed by a link or an Apple fix) is
  vouched for all 60 min. One whose ceiling runs out mid-session goes orange from then on, which is honest. The
  heartbeat goes on beside Følg (D15), and its cap try or a renewal moves `stillFrom` / `ceilingFrom` as today. Følg
  reads them at every batch.
- **The ski lift.** A chairlift is in the open, so the satellites give fixes on the move and the latch ends the vouch.
  Walking to a lift fires the sensor, so no vouch for the rest of the session. **The residual risk:** the phone lay
  still, or got a fresh fix at rest, before the session began, then travels smoothly with no GNSS and no fire, and no
  fix of the session comes. Examples: a closed metal gondola, a metro or a car in a tunnel, with the kid seated
  before the session began. For the length of that ride the map says "nå" at the old place. **What ends it** (QA M1):
  the first GNSS fix apart; or the first Wi-Fi fix elsewhere - the verdict refuses an unchecked one outside the vouch as
  a disagreement, and that refusal now spoils the vouch, so the next Wi-Fi attempt (60 s on) is judged without it
  and its fix is used as a position; a checked one is used at once and is apart. A metro station's or a lodge's known
  Wi-Fi so ends the ride's "nå" within about a minute of arrival; a ride with no Wi-Fi and no sky (the gondola itself)
  keeps it until the top. **The cost, accepted**: a router that moved (a neighbour's, a replaced one) can give a Wi-Fi
  fix apart from a phone that never moved - a false spoil, the row orange or a jump to the router's old place for the
  rest of the session; the owner's principle puts that cost on the still side ("bør vi bare ignorere at den ligger i
  ro"). Whether `TYPE_SIGNIFICANT_MOTION` fires in a smooth vehicle
  is the vendor's; Android promises it for "a change in user location" only. The status report's "Her nå" on Locate has
  the same residual today (design 124, "The moving car"); Følg's is narrower, because a fire or a session fix ends it
  for the session. Q1.

**Wire** (D19): the batch gains `still`, absent when none (never `null`):
`{"session": 41, "fixes": [], "still": {"fix": {LocationReport, age_ms included}, "since_age_ms": 7200000}}`.
`since_age_ms` is `StillOrigin.reportedAgeMs(true, now)` (`MotionGate`), absent when it has none. Without it,
`mark_resent` would write `still_since = NULL` and erase Locate's "Har ikke flyttet seg siden".

**Server:**

- `handlers::follow::Batch` gains `still: Option<FollowStill { fix: LocationReport, since_age_ms: Option<i64> }>`.
  `batch()` acts on it only while the session is live and the body carries no fix (`batch.fixes.is_empty()`, before
  the window filter - QA L1: a batch whose fixes all fall outside the window is still a batch with a fix). It checks the fix with `models::checked_location_at` and calls a new
  `zones::vouch_still(db, device_id, &Resent)`: `takes_fixes` (Off marks nothing), then `mark_resent`, which returns
  whether a row matched (`SAME_FIX`). It never inserts.
- `since_age_ms` goes through `report_still_since`'s numbers, split out as `still_since_from_age(age, enrolled_at,
  received)` (0..`MAX_FIX_AGE_MS`, not before the enrolment), and `clamp_still_since` as today.
- No zones judging (nothing new stored). No match → logged at debug, nothing else. A vouch on a late batch (`over`) is
  ignored.

**Launcher:**

- `dto/FollowBatch.kt`: `FollowBatch(session, fixes, still: FollowStill? = null)` (the `searching` field goes, in S2 -
  §15.11), and `FollowStill(fix: LocationReport, sinceAgeMs: Long? = null)` (QA L2), both absent when `null`.
- `FollowSessions.post` takes the vouch; `FollowSessions` reads and writes the persisted latch.
- `FollowService`:
  - the fire count and V's identity are read at `begin`, the latch read back for the same session id (a new id starts
    clear);
  - `spoiled` lives on the handler thread and is written through at once (`commit()`) when set;
  - `onFix` and the Wi-Fi fix run `followVouchSpoils`; a Wi-Fi disagreement sets it (§15.6);
  - `send` asks `followVouch` for every batch without a fix, the start's hello batch included; a `motion` or V2
    answer sets the latch.
- `FollowQueue` keeps the session of `lastSent` (`lastSentSession`), so "the session's last sent fix" reads right
  after a leftovers drain.
- The inputs are read as the sync reads them (`MotionGate.snapshot`, `ZoneWatch.lastFreshFixMs` / `vouchRenewedMs` /
  `ceilingRenewedMs`, `LocateCommands.cachedQueued`, `ZoneWatch.stillOn` on the cached policy).

**Tests:**

- `FollowPlanTest` (`followVouch`, `followVouchSpoils`):
  - the owner's case: V 3 days old, the ceiling renewed, 60 min of empty batches, all vouched;
  - V under 4 h: the hello batch is vouched;
  - past 4 h: not until 45 s searched;
  - a fire at minute 12: no vouch to the end, a fresh fix at rest at minute 20 included;
  - a fix 300 m off: apart, latched; a fix within V: that fix re-sent; a moving fix: latched; a session fix apart
    handed to `followVouch` with the latch clear: not re-sent (M2a);
  - V2 apart from V1: latched; V2 within: it becomes V; one batch with `motion` `STILL_SINCE_TRY` or `MOVED`: latched
    for the rest (M2b);
  - a Wi-Fi refusal for disagreement: latched, and the next `Ask` has no `stillVouch` (M1);
  - the latch read back for the same session id, dropped for another;
  - the ceiling passing at minute 30;
  - "Bare når jeg spør": none; a batch with a fix: none.
- `tests::location_follow`:
  - a vouch marks `resent_at` and the map's `Fix::seen` says now;
  - `since_age_ms` sets `still_since`;
  - `still` beside a fix (an in-window one, and one outside the window): ignored; on a late batch: ignored; for an
    unknown fix: nothing stored; under Off: nothing marked;
  - a vouch for a stored fix that isn't the newest row: marked, and the row not `live` (the newest row's seen time
    decides - QA L12);
  - a vouch naming another phone's stored coordinates and time: nothing marked (`SAME_FIX` is the device's own).
- `LocationFollowContractTest` and `tests::location_follow` read the new contract rows (§15.7).

**Copy**: none.

### 15.6 Change 4: the Wi-Fi lookup in Følg

**When.** From `FollowService.onTick` (the 30-s tick, which runs under the search lock while searching), when all of
these hold (`followWifiDue`, pure):

- Følg's stream has given no fix for 45 s (`followSearching`, on the stream's own `lastFixElapsedMs`; a Wi-Fi fix never
  resets it, so gate H1's relisten stays the stream's);
- the network provider is off (`WifiPlaces.networkOff`; with it on, the fused stream already gives Google's Wi-Fi fixes
  indoors);
- the places table opens;
- the last Følg Wi-Fi attempt started 60 s ago or more (`FOLLOW_WIFI_EVERY_MS`);
- none is running.

The first try comes at 45 s, then about every 60 s while there is no GNSS fix. It runs through
`PlacesSlot.places.tryWithSlot`: the sync's attempt keeps its priority, and a busy slot skips this tick
(`Følg wifi busy`). **The scope** (QA L8): the service's own `followScope` (`SupervisorJob()` + `Dispatchers.IO`),
made at `begin`, cancelled in `endSession` and `onDestroy`; the attempt's result is posted to the handler with the
session id it started for, and the handler queues it only while that session still runs (`!destroyed && sessionId ==
id`) - nothing is queued after the end.

**What runs** (`AttemptPath.FOLLOW` → `attemptPlan` → a new `AttemptPlan.WIFI_ONLY`, `PlacesPlan.kt`):

- **The scan**: the cached results when the fresh rule holds (<= 30 s, >= 3 usable), else one `startScan` (8 s).
  There is no second scan (design 134 D3's belongs to the heartbeat).
- **The cells** (QA L7): `askCells = false` (no Apple cell ask), and the snapshot reads only the cached
  `getAllCellInfo()` - no `requestCellInfoUpdate` - for the learned serving cell's veto (`cellVetoes`), which stays.
- **The lookup**: `learned()`, then `appleFix()` when `followAppleAllowed` (10 min since the session's last ask),
  then `routerOnly()`.
- **The check and verdict**: design 131's `judged` and `wifiVerdict`, with the Følg `Ask` built as the sync builds its
  own: `motion`, `movedAtElapsedMs`, and `stillVouch` when `stillVouchQualifies`, with `heartbeat = false` and no
  `vouchFix`, so no mismatch and no shadow; **no `stillVouch` once the latch is set** (QA M1). The `gnss` check reads
  the session's newest `gps` fix when it is at most 2 min old (an `Ask.followGnss` in memory, design 160's weak rule
  applying). A `fused` fix checks nothing, as today. **The jump gate** (QA M5) reads the newer of `followGnss` and the
  stored `LastGnss` (nothing is written to `LastGnss`), so a Wi-Fi fix far from the session's last satellite fix is
  judged against that fix, not an older one.
- **The outcome, by verdict:**
  - `USE` → the fix;
  - `RENEW` (an Apple fix within the vouch) → no fix; the batch's vouch (D19) says the same;
  - `GPS` (unchecked while `STILL` without a vouch, `STILL_SINCE_TRY`, or a fast jump) → reported unchecked. Design
    131 allows that "when GPS gives nothing", and Følg's stream has searched 45 s;
  - `REFUSE` with `disagreed` against the vouch (an unchecked fix outside both accuracies while `STILL`) → no fix this
    time, **the latch set** (QA M1) and `wifi_disagreed` counted once per session (D22); the next attempt, 60 s on,
    has no `stillVouch`, so the same fix is `USE` (or `GPS` → reported unchecked) and goes in the trail;
  - `REFUSE` for an impossible jump → nothing (counted as today); it doesn't spoil - the jump gate says the Wi-Fi fix
    is wrong, not the vouch.
- **Not run**: no GPS, no cell fix (Q3), no last-known fallback, no teach, no print or verdict, no GPS-vs-Wi-Fi pair,
  no `KEY_LAST_GPS_TRY`.
- **A GNSS fix wins** (`followKeepsWifi`): a Wi-Fi fix whose attempt started before the stream's newest fix is dropped.

**The fix in the queue.** `toQueued` with its provider (`vibb_wifi`, `vibb_apple`) and its check (`vibb_check` →
`fix_check`). The server stores it as any (`fix_check` NULL → never starts an arrival, design 131) and
the trail draws it with the others. The marker's circle is its accuracy, typically 30-200 m. The still batch rule
(`followMoving`: 25 m or the larger accuracy) sends one fix per batch while the place holds.

**Is it "live"?** Yes. The row counts any fix seen under 2 min (D18). At 60-s attempts and 30-s batches a Wi-Fi fix is
at most about 100 s old when stored, so the row stays quiet between them. With only Wi-Fi fixes the row says what a
live row says: "24 min igjen". A fallback fix from results up to 2 min old carries its own older time and may read
`stale` - honest.

**How often, and the throttle.**

- **Scans.** Android throttles `startScan` to **4 per 2 min for a foreground app**. Foreground-service importance
  counts as foreground (the reading in `wifi-places.md`). A background app gets 1 per 30 min. Only apps holding the
  system's network-settings permissions are exempt. **A device owner is not exempt**, and the developer switch that
  turns the throttle off is not a setting a DPC can set. Følg asks for at most 1 scan a minute, which leaves half the
  budget to the heartbeat, the teaching fix and Quick Controls' Wi-Fi picker; a refusal falls back to the cached
  results and is counted by reason (`scan refusals … throttled=N`).
- **Apple.** Følg asks at most once per 10 min (6 a session), and `appleAsk` leaves out every BSSID already answered
  or negative, so a second ask at one place sends nothing. The budgets are shared (QA L11, `route.rs`): 30 lookups a
  phone an hour, 60 Apple calls an hour and 10 in any 10 min server-wide, each phone its share of the hour's calls;
  and the phone's waits (`apple_wait_until_ms` after a 429/503 or a failure) are one for the heartbeat and Følg - a
  Følg ask that meets a 429 holds the heartbeat's asks too, and the other way round. Six an hour sits well inside.
- **Why 60 s** (kept after QA): with M1 a Wi-Fi fix is also the check on the vouch, so a short cadence ends a wrong
  "nå" within about a minute of reaching known Wi-Fi.

**Battery within 60 min.** About 60 scans at most, each a second or two of the Wi-Fi radio, is small beside what
already runs: the GNSS stream searching all hour indoors (the largest cost, kept: a kid who walks out must show within
seconds) and the search lock that keeps the CPU up while searching. No new wake lock or alarm: the attempt rides on the
existing tick under the search lock, and the Apple ask is one small POST. J2's measurement gets a twin indoors (J6).

**Doze with the FGS running.**

- **Network and CPU.** The FGS keeps the process above Doze's network threshold, and the search lock (partial, timed
  to the end) keeps the CPU up while searching (§9), so the tick and the POSTs run.
- **Scans under idle are unverified.** No documentation says an app's `startScan` is refused in deep idle; the
  system's own periodic scans stop there. F16 checks it under `dumpsys deviceidle force-idle` on 14 and 16.
- **If they fail.** A refused or unanswered scan is already an outcome (`refused`/`unanswered`, design 134 D1), so
  the worst case is no Wi-Fi fix and the vouch or the orange line.

**Android 14-17, per version** ([docs] as design 125 D17 read them; [code] where the places code already runs):

- **All versions.** Nothing new is used: `startScan`, `registerScanResultsCallback`, `getConnectionInfo`,
  `NetworkCallback(FLAG_INCLUDE_LOCATION_INFO)` and `TYPE_SIGNIFICANT_MOTION` are all at or under minSdk 34, so there
  is no `SDK_INT` gate. Android 14 and 15 are read from the docs; 16 from the docs and the Jelly; 17 from the docs
  only, not run.
- **Android 14 (34).** Scans need fine location, which Følg's `grantLocation` self-grants before `startForeground`;
  `NEARBY_WIFI_DEVICES` is already self-granted at every sync and isn't needed for a scan "for location" (QA L10: no
  new grant in the service). The throttle is as above. The `location` FGS type covers the scan's location use.
- **Android 15 (35).** No change to scanning or to the significant-motion trigger. The `location` type still has no
  FGS timeout.
- **Android 16 (36, the Jelly Star).** No change to scanning in the notes. The gate's H1 (providers late after the
  switch) touches the stream, not the scans. Significant motion is the vendor's on the Jelly as on any phone (design
  124's §7 list).
- **Android 17.** Not run. If it drops the BSSID from `getConnectionInfo`, the `NetworkCallback` path already carries
  it (design 134 D25).

**Launcher files:**

- `FollowService` (the tick's try, `followScope`, the keep rule, the latch on a disagreement);
- `FollowPlan.kt` (`followWifiDue`, `followAppleAllowed`, `followKeepsWifi`, and the constants `FOLLOW_WIFI_EVERY_MS`
  60 s and `FOLLOW_APPLE_EVERY_MS` 10 min);
- `places/PlacesPlan.kt` (`AttemptPath.FOLLOW`, `AttemptPlan.WIFI_ONLY`, `attemptKeep`'s row for it);
- `places/WifiPlaces.kt` (the plan's branch in `attempt`, `Ask.followGnss`, the Apple spacing passed in);
- logs under `FollowService`: `Følg wifi fix provider=vibb_wifi acc=N check=link|gnss|none`,
  `Følg wifi none reason=refused|miss|busy|throttled`, counts and accuracies only (`PlacesTest`'s log check covers
  `places/`).

**No server or contract change** for change 4: a `vibb_*` fix is any fix on the route.

**Tests:**

- `FollowPlanTest`: `followWifiDue` at 44/45 s, the 60-s spacing, the network provider on, the table closed;
  `followAppleAllowed`; `followKeepsWifi`.
- `PlacesTest`: `WIFI_ONLY` rows - no GPS, no cell ask and no cell update; `RENEW` gives no fix; `GPS` gives the
  unchecked fix; `REFUSE` for disagreement answers "spoil", for a jump not; no `teachLater`, no print drop; a `gnss`
  check from `followGnss` within 2 min and not after; the jump gate on the newer of `followGnss` and `LastGnss`.
- `FollowPlanTest`: a result posted for an ended session is not queued (L8); `wifi_disagreed` once per session.

**Copy**: none (D23).

### 15.7 The wire (one commit: server, the launcher's DTOs, the contract)

- **`contracts/core/location_follow.json`**:
  - `batch` and its fixes as today, without `searching`;
  - `batch_searching` becomes `batch_empty` (`{"session": 41, "fixes": []}`);
  - new `batch_still` with `still.fix` (a `vibb_wifi` fix with `check` and `age_ms`) and `still.since_age_ms`;
  - new `batch_still_beside_fix` (a fix captured inside the contract's window, and `still`: the server stores the fix
    and ignores `still`; QA L1);
  - the answers and `limits` unchanged.
  
  The README row names revision 3.
- **Readers.** The server's `tests::location_follow` parses every batch row through `Batch` and checks
  `batch_still_beside_fix` marks nothing. The launcher's `LocationFollowContractTest` encodes `FollowBatch` to each
  row (absent `still` is absent, never `null`) and keeps the 20-fix 8 KiB check with a vouch beside an empty list.
- **`follow.json`** gains `tag`, `fresh`, `label` and `info` (PWA-internal, `jstest`).
- **No policy change**: `policy_json_keys_snapshot` and `PolicyResponseCompatTest` are untouched.
- **Old launchers** (rc.3) still send `searching`; serde ignores it, and no phone-side compatibility is kept.

### 15.8 Words (nb / en)

Two new strings, the orange lines' own (i)s (QA L5); the shared `locate.follow.orange_info` goes. Checked against
"Words in the UI":

- a vouched or Wi-Fi row is as quiet as a GPS one, with the time left as its value;
- orange only for `no_answer` and `stale`, with §7's words, each with one short (i) that says why, not how to fix it;
- the Wi-Fi fix's precision is the circle, not a word;
- the kid's phone is unchanged.

| State | nb | en |
|---|---|---|
| Vouched or Wi-Fi, live | 24 min igjen | 24 min left |
| Batches stopped 2 min (orange) | Telefonen svarer ikke | The phone isn't answering |
| Its (i) (new) | Uten dekning, i flymodus eller av. | Out of coverage, in airplane mode or off. |
| Batches, no fix seen in 2 min (orange) | Siste posisjon {seen clock} | Last position {seen clock} |
| Its (i) (new) | Telefonen svarer, men finner ikke posisjon. Ofte innendørs. | The phone answers but finds no position. Often indoors. |

### 15.9 Failure cases added

- **Indoors, Regularly, still for days**: quiet all session. The map says "nå"; the trail has no new point (nothing
  moved), or Wi-Fi points where the table knows the place.
- **Indoors, "Bare når jeg spør"**: no vouch (D20). Wi-Fi fixes where the table or Apple knows the place, otherwise
  orange "Siste posisjon" after 2 min. Q2.
- **Indoors, GLA on**: the fused stream gives Google's Wi-Fi fixes. Følg's Wi-Fi attempt doesn't run; the vouch still
  covers a gap.
- **Moved indoors** (to another room, another house): the fire ends the vouch for the session; Wi-Fi fixes or orange.
- **No network**: "Telefonen svarer ikke" (was "Siste posisjon").
- **The ride the sensor misses** (§15.5): the old place says "nå" until the first satellite fix or Wi-Fi fix
  elsewhere, which spoils the vouch (M1).
- **A restart mid-session**: the latch is set by the new process's `MOVED` (M2b) - no vouch in that session again;
  Wi-Fi fixes or orange.
- **Brief live flaps** (QA L6), each true at its time, accepted: after a fire the last re-send still counts for up to
  2 min, so the row stays live that long before it turns orange (F10); and with Følg's service dead but the anchor's
  syncs going, the row reads `no_answer` but is `live` for 2 min after each heartbeat `still` re-send (once an
  interval) - the position is vouched then, only Følg isn't running (F12b).

### 15.10 Tests and emulator rows

Lean unit tests as listed per change (§15.3-§15.6). **Emulator** (14 and 16, the owner's OK first, the gate recipe,
jelly36 for screenshots, `PlacesDebugReceiver` for scans, motion and fixes; a new `emulator.md` section at build):

- **F2 re-run** (still, GPS fed): unchanged behaviour; no `still` in batches that carry a fix.
- **F6 re-run** (no fix, not vouched - no fresh fix at rest first): "Leter etter posisjon …", then orange "Siste
  posisjon" (or orange "Leter …" with none ever), **never** "Telefonen svarer ikke" while batches arrive.
- **F9 still indoors**: Regularly, a fresh fix at rest (`--es gps`), the fake trigger armed (`--es motion sensor`), no
  fire, nothing fed after. Start 10 min →
  - the row is quiet ("10 min igjen") from the first batch and never orange;
  - the map's tag is "nå" at a reload and in place;
  - that row's `resent_at` moves about every 30 s (`sqlite3`);
  - `Følg vouch fix=vouch`.
  
  **F9b**: the vouch past 4 h, through a **new debug extra** `PlacesDebugReceiver --el follow_clock_ahead_ms 14520000`
  (QA M4; `PlacesDebugHooks`, a no-op twin in release, `DebugHookAbsentTest`): it moves only `followVouch`'s `now`,
  so V reads 4 h 2 min old and the ceiling far → the hello batch carries no vouch (`reason=searched`), the first
  batch after 45 s of searching does. `0` or `clear` resets it.
- **F10 a fire mid-session**: `--es motion fire` at minute 3 →
  - the row stays live up to 2 min on the last re-send (the flap, §15.9), then `reason=fired` and orange "Siste
    posisjon {the last re-send's clock}" within 2.5 min;
  - a fed fix → live;
  - a forced sync with a fresh fix at rest → still no vouch until the end.
- **F11 a real fix wins**: vouched, one fix fed 300 m off → the marker moves there; then `reason=apart`, orange after
  2 min.
- **F12 no answer**: the network cut mid-session (the recipe's cgroup block, or airplane mode) → "Telefonen svarer
  ikke" at 2 min, not "Siste posisjon". The network back → live or vouched within 30 s.
  **F12b** the service dead, the anchor alive (`adb root`, then `am stopservice -n
  me.vibb.launcher.debug/com.kidslauncher.mdm.follow.FollowService`): `no_answer` after 2 min, `live` for 2 min after
  each heartbeat `still` re-send (the flap, §15.9), `no_answer` again; the next sync starts the service once.
- **F13 Wi-Fi in Følg**: the network provider off, a taught table (§6bn's made-up scan and connection, taught by a fed
  GPS fix), then the made-up results aged **`--ei scan_age_s 40`** (QA M4: past the 30-s fresh rule, so every attempt
  asks `startScan` instead of reading the cache; the fix is the 2-min fallback, its time 40 s old), nothing fed after →
  - about 45 s in, `Følg wifi fix provider=vibb_wifi`, a point in the trail with its circle, the row quiet;
  - about every 60 s again, exactly 1 `startScan` an attempt and at most 1 a minute (logcat);
  - `--ez refuse_scan true` → `throttled`, then the cache, then nothing.
  
  **F13b**: Apple on, unknown BSSIDs → one ask, none again for 10 min at the same place.
- **F14 "Bare når jeg spør"**: F9's setup → `reason=off`, orange after 2 min; with F13's table, Wi-Fi fixes and a
  quiet row.
- **F15 one age**: at several points in a session, a reload and the live page show the same age in the tag and the
  row; the tag changes in place (no scroll, no fetch but `follow.json`).
- **F16 Doze**: F9 with the screen off under `dumpsys deviceidle force-idle` → batches about every 30 s, the vouch
  holding. Then the made-up scan cleared (`--ez clear true`) so the attempts scan the emulator's own `AndroidWifi`
  for real (QA M4), still forced idle → `startScan` answered, or refused or unanswered by reason: **record which on
  each version** (no Wi-Fi fix expected: the table doesn't know that AP).
- **F17 the latch through a process death** (QA M4): vouched, one fix fed 300 m off (`spoiled reason=apart`), then the
  process killed (`adb shell am kill`; if the FGS keeps it, `adb root` and `kill <pid>`) → the anchor's start resumes
  the session, `latch read back spoiled=true`, no vouch to the end even after `--es motion sensor` and a fresh fix at
  the old place.
- **F18 a Wi-Fi fix elsewhere while vouched** (QA M1, M3): F9's vouch at home; the made-up scan switched to a taught
  place 500 m off (unchecked, no connection) → the first attempt `REFUSE` disagreed, `spoiled reason=wifi`,
  `wifi_disagreed` +1; about 60 s on the same scan gives a used fix, a trail point there and the marker moved; more
  attempts there count no more disagreements.
- **F19 the vouch replaced mid-session** (QA M4): as §6bs's STILL cap try - the emulator clock 245 min on and a nudge
  (Følg's end is on elapsed realtime, so the session runs on) - the cap try's fix fed 300 m off → `spoiled
  reason=vouch`; a second run with it fed at V's place → V2 becomes V, the vouch holds. And §6bs's mismatch setup in a
  session → `STILL_SINCE_TRY` → `spoiled reason=motion`.

**The Jelly Star** (the owner):

- **J5**: indoors on a still day, a 30-min Følg - quiet all along, the map "nå", the battery before and after.
- **J6**: J4's Wi-Fi case with Google's location accuracy off in a place the table knows - Wi-Fi points and a quiet
  row.

### 15.11 Steps and sizes

1. **S2 server and wire (S-M)**:
   - §15.3's seen time and `follow.json`'s tag;
   - §15.4's states and `mark_seen`;
   - §15.5's `still` intake (`zones::vouch_still`, `still_since_from_age`);
   - the contract rows, with the launcher's `FollowBatch`/`FollowStill` and its contract test in the same commit -
     and, so that commit compiles, `searching` gone from its callers (`FollowSessions.post`/`drain`,
     `FollowService.send`; QA L9), the still field sent as `null` (absent) until L2;
   - `locate.js` and its tests;
   - notes: `zones.md` "Følg", `device-api.md`, `pwa.md` "Locate's Følg row", and `data-model.md` (`searching_at`
     unused).
2. **L2 the vouch (S)**: `followVouch`, `followVouchSpoils`, the persisted latch, V's identity and the fire count at
   `begin`, `lastSentSession`, `send`'s vouch, the debug extra `follow_clock_ahead_ms`. Notes: `zones-and-power.md` "Følg on the phone".
3. **L3 the Wi-Fi attempt (M)**: `WIFI_ONLY`, the tick's try, the Apple spacing, the grant, the keep rule. Notes:
   `wifi-places.md` (the Følg path) and `zones-and-power.md`.
4. **Gate**: F2, F6, F9-F19 (with F9b, F12b, F13b) on 14 and 16; then J5 and J6.
5. **Release**: the server first, then the launcher RC with its `min_server`.

### 15.12 Questions for the owner

1. **The ride the sensor misses** (§15.5). The phone was still before the session and then rides smoothly with no
   satellites and no fire (a closed gondola, a metro). The map says "nå" at the old place until the first satellite
   fix, or the first Wi-Fi fix elsewhere (Q4's decision: that ends it within about a minute of known Wi-Fi).
   Recommended: **accept it, with the session's latch** (any fire, any session fix apart or moving, a Wi-Fi fix
   elsewhere or a new vouch apart ends the vouch for the rest of the session). That keeps the indoor case quiet and is narrower than today's "Her nå". Other: no
   vouch at all once 10 min of a session have passed with no fix of its own, which makes a long indoor session orange
   again.
2. **"Bare når jeg spør" gets no vouch.** The still watch runs only on Regularly phones (design 124 D1): under "Bare
   når jeg spør" the sensor isn't watched, so there is nothing to vouch with. Indoors such a phone gets the Wi-Fi fixes
   where the place is known, else the orange line. Recommended: **accept** (the mode the parent chose means no
   watching). Other: Følg arms the trigger for its session and vouches after its first fresh Wi-Fi fix at rest - more
   code for a case the Wi-Fi fix mostly covers already.
3. **Cell fixes in Følg.** With no GNSS and no known Wi-Fi (a mountain cabin), a cell fix of 0.5-5 km could show a
   rough area. Recommended: **no** - a circle kilometres wide in a trail of 5-m points says less than the honest
   "Siste posisjon 14:02" and the circle of the last fix. Other: a cell fix only after 5 min with no other fix, drawn
   with its circle.
4. **Decided (design QA M1, 2027-01-02, by the owner's own principle)**: a Følg Wi-Fi fix that disagrees with the still
   vouch ends the vouch for the session, and the Wi-Fi fix is then used as the position. The owner: "om man kjører
   skiheis feks, vil den tro at den ligger i ro mens den egentlig er i bevegelse? Isåfall bør vi bare ignorere at den
   ligger i ro". Its cost - a moved router can give a false orange or a jump - is accepted (§15.5).

### 15.13 Not chosen

- **The heartbeat's full attempt in Følg** (its GPS, the cap-try `Ask`, the print): Følg's stream is the GPS; writing
  the heartbeat's state from a session would couple the two again (D15, D22).
- **Følg's own GPS fixes as fresh fixes for the still gate**: they would move `lastFreshFix` and re-arm the gate from
  the session, so a smooth ride after a session fix at rest could vouch - the opposite of the latch.
- **A server-side vouch** (the server inferring "still" from a stored re-send): the phone alone knows whether the
  sensor fired.
- **A new word for a Wi-Fi fix** ("Omtrentlig"): the circle says it; the Words rule.
- **A migration to drop `searching_at`**: unused and harmless; dropped with a later change to the table.

### 15.14 QA map (design QA of 229db994b: 0 H, 5 M, 12 L, all taken)

| Finding | Fix |
|---|---|
| M1 an unchecked Wi-Fi fix outside the vouch is refused and never reaches the latch | D21, §15.6: the disagreement spoils, the next `Ask` has no `stillVouch`; §15.5's ride claim and its cost; Q4 decided; F18 |
| M2a the latch in memory; the rule trusts it | §15.5: persisted with the session id in `follow_v1`; `followVouch` checks a re-sent session fix itself; F17 |
| M2b a new vouch V2; motion not `STILL` | §15.5: V's identity at `begin`, V2 apart spoils; `motion != STILL` spoils; F19 |
| M3 the attempt path's shared writes | D22: each write named - teach, print drop skipped; `wifi_disagreed` once a session (why); upkeep and counts kept |
| M4 the gate rows | F9b's debug extra, F13 `scan_age_s 40`, F16 the real AP under idle, F17-F19 |
| M5 the jump gate | §15.6: the newer of `followGnss` and `LastGnss`, nothing written |
| L1 `still` judged after the window filter | D19, §15.5: `batch.fixes.is_empty()`; the contract row's fix in the window |
| L2 `sinceAgeMs` default | §15.5: `= null` |
| L3 the marker's label and focus | §15.3: `label`, `speak()` again, the swap waits while focused |
| L4 `searching` step | §15.4 step 5: under 2 min since the start, whatever the fix |
| L5 one (i) for two states | §15.4, §15.8: a short (i) each, nb and en, `follow.json`'s `info` |
| L6 live flaps | §15.9; F10, F12b |
| L7 cells in `WIFI_ONLY` | §15.6: no cell ask, the cached cells for the veto only |
| L8 the attempt's scope | §15.6: `followScope`, cancelled at the end; results posted with the session id |
| L9 S2 doesn't compile without the callers | §15.11: `searching` removed from its callers in S2 |
| L10 `NEARBY_WIFI_DEVICES` | §15.6: already granted at every sync; fine location covers the scan |
| L11 the Apple budgets | §15.6: shared budgets and waits named |
| L12 server tests | §15.5: a vouch for a row that isn't the newest; another phone's coordinates |

# Design 167: Følg - live location for a while, started by the parent

Status: design note, **revision 2**, 2027-01-01, from `main` d293594bb. Not built. Three owner questions (§12).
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
  `none`. The 2 min is four batches.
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
  motion state for a lodge case; later, if J4 shows the need.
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

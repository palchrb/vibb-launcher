# Design 167: Følg - live location for a while, started by the parent

Status: design note, **revision 1**, 2027-01-01, from `main` d293594bb. Not built. Three owner questions (§12).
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
2. **A location foreground service on the phone** (`FollowService`, FGS type `location`): GPS-grade fixes every 15 s,
   sent in small batches every 30 s while moving and every 60 s while still, through a **lean new route**
   `POST /api/devices/follow`, whose answer also tells the phone when the session is over. Its notification is the
   kid's calm notice: "Deler posisjon til 14:30".
3. **The Locate page's "Følg" row** (10 min · 30 min · 60 min, then "Stopp"), and the map's trail and marker updating in
   place from a small `follow.json` poll - no reload, no jump.

"Følg meg hjem" could reuse all three later: the session's `started_by` and the route's "over" answer are the seams
(§2 D14). It is not designed here.

Size: server **M**, launcher **M**, contracts S. Emulator rows on 14 and 16 (§10); a walk with the Jelly Star.

## 1. What the code says

- **Commands and the nudge [code].** `handlers::locate::queue_command` inserts into `device_commands` and sends
  `state.command_notify` - the SSE stream's nudge; the phone's sync (`SyncRunner` → `performMdmSync`) fetches the
  policy and its `pending_command`. A policy change nudges the same way. A nudge sent while no stream is open is lost;
  the next reopen syncs (`syncOnSseReopen`), else the 30-min backstop (`docs/notes/launcher/push-and-play.md`).
- **The location modes [code].** `off` / `on_request` / `interval` (`LOCATION_MODES`). Off: the server stores no fix
  (`zones::takes_fixes`) and erases the kept ones; the phone switches Android's Location off
  (`systemLocationTarget`). On request: a fix that had to switch Location on switches it back off after
  (`locationStaysOn`, `locationBackOff`, security review P-L2), with a crash marker `location_switched_on_by_fix` that
  the next sync's `restoreAfterDeadFix` undoes.
- **Fixes on the phone [code].** Plain `LocationManager`, never Play services. The parent's `locate` takes the fused
  provider at high accuracy, then GPS, then network (`preciseFix(explicit = true)`), inside the sync under its mutex.
  With Google's location accuracy off, the Wi-Fi places attempt (`WifiPlaces.attempt`, design 125/159) gives indoor
  fixes. The location permissions, background included, are self-granted by the device owner before each fix.
- **Fixes on the server [code].** `zones::report_fixes` checks each fix (time, coordinates, accuracy; at most 20
  extras) and `zones::intake` stores each once and judges the zones once after them. Both are free of the status
  report; the report is the only caller today.
- **The status report [code].** Even its heartbeat form (`status_heartbeat.rs`) is a full sync on the phone (policy,
  `AppEnforcer.apply`, the report) under `syncMutex`, and on the server the one intake every consumer of a report
  runs.
- **The Locate page [code].** `device_locate.html`: the map box (`static/locate.js`, Leaflet, data- attributes, the
  phone's values only as text), then the rows group: Update Location (`#update-location`, with a 5 s wait poll of
  `locations.json?since=1`), Locations, Zones, Find Phone, Location Settings. Location Off is a quiet (i) row.
- **The kid's phone [code].** The anchor `CommandListenerService` (`specialUse`) holds the SSE stream and its
  notification is the Snarveier panel; the channels are listed in `contracts/core/notification_channels.json`. Kid
  Settings already has the line "Telefonen deler hvor den er med mamma og pappa."

## 2. Decisions

1. **State, not a command.** The session is a row and a policy field, not a `device_commands` row: a policy is state
   the phone re-reads on every sync, so a missed nudge, a restart or a late sync still converges; a command is
   delivered once. Start and Stop nudge the phone (`command_notify`).
2. **The wire is `location_policy.follow: {id, until_ms}`**, served only while the session is live and the mode is not
   Off, absent otherwise (the policy's `until_ms` is already the time rules' form). The phone compares `until_ms` with
   its trusted clock (the clock is locked while managed, `DISALLOW_CONFIG_DATE_TIME`) **and** caps the session at 61
   min of elapsed realtime from its own start, so a wrong clock can never stretch it.
3. **Fixes go through a lean route, `POST /api/devices/follow`**, not the status report: 240 full syncs an hour
   would hold the sync mutex, re-run `AppEnforcer.apply` and the server's whole intake for a few coordinates. The route
   takes `{session, fixes, searching?}` and reuses `report_fixes` + `intake` unchanged - so Off stores nothing, each
   fix is stored once, and the zones are judged as usual (an arrival during a Følg is still an arrival).
4. **The route's answer is the second stop path**: `{"state": "on", "until_ms"}` or `{"state": "over"}`. A Stop
   reaches the phone by the nudge within seconds, else by the next batch's answer within 60 s, else by its own clock.
5. **Cadence** (pure `FollowPlan`, launcher): fixes every 15 s (`LocationRequest` interval 15 s, min 10 s,
   `QUALITY_HIGH_ACCURACY`), from `FUSED_PROVIDER` when present and enabled, else `GPS_PROVIDER`. A batch goes every
   30 s when the newest fix is at least max(25 m, the larger accuracy) from the last one sent ("moving"), else every
   60 s with the newest fix ("still"). GPS stays on throughout: a kid who starts moving shows within 15-30 s, and the
   cost for at most an hour is small (§9; measured on the Jelly Star, J2). At Android's battery-low flag the fixes
   and batches go to every 60 s.
6. **No fix**: after 45 s without one the batch is sent empty with `searching: true` (every 60 s), so the parent can
   tell "phone there, no position" from "no contact". With the network provider off (design 145), 90 s without a fix
   runs one Wi-Fi places attempt (`AttemptPath.HEARTBEAT`, in the places slot), at most every 2 min - the ski lodge
   case, where GPS doesn't reach.
7. **Offline**: unsent fixes queue (CE prefs `follow_v1`, at most 120 - the hour at 30 s -, the newest kept), go
   oldest first at most 20 a batch, and are still sent after the session ends; the server takes fixes captured inside
   the session's window (start - 1 min to end + 1 min) for 24 h after its end, then answers `over` with nothing
   stored and the phone drops the queue.
8. **The mode.** Off: no Følg - the row isn't drawn, the start route answers 400, a switch to Off ends a live session
   (Q1). On request and Regularly: Følg works the same; the heartbeat and the zone watch run on as they are. Under
   On request, Android's Location switch is switched on for the session and back off after it if the session switched
   it on (`locationStaysOn` counts a running session; `restoreAfterDeadFix` leaves it on while one runs). Switched off
   mid-session by anyone, the service switches it on again, at most once a minute.
9. **A service of its own**, not a second type on the anchor: a `startForeground` refused for the `location` type
   (missing grant, a platform change) must never take down the anchor that carries every sync and the stream.
   `FollowService` runs in the main process, holds a timed partial wake lock for the session (61 min cap), and its
   notification is the kid's notice (§6).
10. **Who starts it**: the sync's tail (`FollowSessions.apply(policy)`, beside `ZoneWatch.apply`) starts or stops the
    service to match the accepted cached policy (pure `followPlan(follow, trustedNow, running)`), at every sync and at
    the anchor's start - never from a boot receiver. A policy `Fallback` (no usable policy) stops it.
11. **One live session a phone.** Start when one is live changes nothing and lands on the live row: the INSERT is
    conditional (`WHERE NOT EXISTS` a live one) in one statement, so two parents pressing at once get one session,
    the first press's length. Stop by either parent ends it. No extend: after the end, one tap starts a new one.
12. **Retention**: session fixes are ordinary `device_locations` rows under the phone's "Keep history for" (Q3); the
    session rows (no coordinates) are pruned with them and at Off's erase.
13. **No push.** Start, stop and the end by time raise nothing in the inbox or Web Push: the parent who pressed is
    watching. Both parents' actions go to the security log (`location_follow_started` with the minutes,
    `location_follow_stopped`); these are commands, not settings saves (`settings_log::NOT_SAVES`) (Q2).
14. **For "Følg meg hjem" later**: `started_by` (`parent` now; a later `kid`), the session id on every batch, and the
    route's `over` - which lets the server end a session on an arrival without the phone knowing the zones. Nothing
    else is built for it now.

## 3. The wire (one commit: server, the launcher's DTOs and client, the contract)

- **Policy**: `location_policy.follow` = `{"id": 41, "until_ms": 1798790400000}` or absent. Launcher:
  `LocationPolicy.follow: LocationFollow? = null`, `LocationFollow(id: Long, untilMs: Long)`.
  `policy_json_keys_snapshot` and `PolicyResponseCompatTest` follow.
- **`POST /api/devices/follow`** (bearer, `RouteClass::General`, at most 8 KiB, 413 above):
  `{"session": 41, "fixes": [LocationReport...], "searching": false}` - 0-20 fixes in the status report's
  `LocationReport` shape (`age_ms` included, so each is stamped at receipt minus its age). Answers: 200
  `{"state":"on","until_ms":...}` (fixes stored, `phone_seen_at` set), 200 `{"state":"over"}` (late fixes inside the
  window stored; none past 24 h), 404 `{"state":"over"}` for another phone's or an unknown session, 400 for a body that
  doesn't read. Declared in `device_routes.rs`; `docs/notes/server/device-api.md` gets its line.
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
  log, nudge, and redirect to `/devices/locate?device={id}#follow`. `GET /devices/{id}/follow.json?after=<captured_at>,<id>`
  (`no_store_path`): `{state, line, orange, left, points}` - every word the server's, in the page's language;
  `points` are the session's fixes after the key, oldest first, in `locations.json`'s point shape.
- **The states** (`follow::state`, pure, a fixed clock): `waiting` (no batch yet, under 2 min), `no_answer` (no batch
  yet, 2 min or more), `searching` (batches, no fix in the session yet), `live` (a fix under 2 min old), `stale_fix`
  (batches, the newest fix 2 min old or more), `no_contact` (no batch for 2 min), `over`, `none`. The 2 min is four
  moving batches or two still ones.
- **Ends**: Stop sets `ended_at`/`stopped_by`; `update_location_policy` to Off ends a live one (`location_off`);
  time ends it by `until_at` alone (no job). Retention prunes rows older than the phone's history setting.

## 5. The PWA (Locate, one phone)

- **The row** `#follow`, after Update Location, drawn unless the mode is Off or the phone can't answer
  (`skip_reason`). At rest: the label "Følg", three small buttons "10 min" "30 min" "60 min" (one form, `name=minutes`),
  an (i). Live: "Følger" with the state as its value, and "Stopp" (its own form). No confirm: nothing is lost.
- **The live view** (`static/locate.js`, `data-follow` on the map box with the session's start key): every 10 s while
  the page is visible, `follow.json` - new points are added to a session trail (the trail's colour, its dots) whatever
  the trail chip says, the marker moves to the newest (drawn fresh, as today's newer-than-shown fix), and the row's
  value and orange class take `line`/`orange` by `textContent`. The map follows the marker until the parent drags
  it. Nothing else on the page changes, so nothing can jump. On `over` or `none` the script calls
  `handySwap.refresh(location.href)` once: the row returns to rest in place (design 103). The page's `[data-waits]`
  3 s refresh is not used: it would re-render the map box.
- **Without JS** the row's state is server-rendered at each load; Stop and the lengths work as forms.

## 6. The kid's phone

- **The notice is the service's own notification**, channel `launcher:follow` at `IMPORTANCE_LOW`: in the shade and as
  a small status-bar icon, no sound, no vibration, no heads-up, no badge; `VISIBILITY_PUBLIC` (it holds nothing
  private); ongoing; no tap action and no buttons. Icon: Material Symbols' `location_on` (Apache-2.0, the existing
  script). One line, "Deler posisjon til 14:30", the time in the phone's clock format; no countdown that ticks.
- **Nowhere else.** Android's own location indicator shows too. Kid Settings' existing line stays as it is. Under a
  time rule's lock task the shade is closed; the session runs on.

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
| Stale fix (orange) | Siste posisjon 14:02 | Last position 14:02 |
| No contact (orange) | Ingen kontakt siden 14:02 | No contact since 14:02 |
| (i) behind an orange line | Telefonen kan være uten dekning, i flymodus eller inne uten GPS. Følg fortsetter til tiden er ute. | The phone may be without signal, in airplane mode or indoors without GPS. Follow goes on until the time is up. |
| Stop button | Stopp | Stop |
| Start refused (400) | Posisjon er av for denne telefonen. | Location is off for this phone. |
| Security log | Følg startet ({minutes} min) · Følg stoppet | Follow started ({minutes} min) · Follow stopped |
| Kid: notice | Deler posisjon til {time} | Sharing location until {time} |
| Kid: channel | Deler posisjon | Sharing location |

## 8. Failure cases

- **No GPS fix**: "Leter etter posisjon …", then orange "Siste posisjon 14:02" after 2 min; indoors with the network
  provider off the Wi-Fi places attempt may bring one (D6).
- **The phone misses the start** (offline, stream down): any sync inside the window starts it with the time left (the
  stream's reopen sync, the backstop); none: "Telefonen svarer ikke".
- **Restarted mid-session**: the anchor's start sync reads the cached policy (offline too) and resumes for the time
  left. Before the first unlock nothing runs (the anchor isn't direct-boot aware, as today's syncs); the PWA shows
  "Ingen kontakt siden …", and the power events say "restarted" as today.
- **The end while offline**: the phone ends by its clock (D2's cap too); the queue goes when the network is back.
- **Two parents**: one session (D11).
- **The server down**: fixes queue (D7), batches retry at the cadence, then every 60 s; the session still ends on the
  phone. The PWA is on the same server.
- **Airplane mode** (Kid Settings' Flymodus): GPS keeps fixing, nothing is sent until it's off; orange "Ingen kontakt".
- **The service refused** (a `SecurityException` at `startForeground`): logged, no retry loop; the next sync tries
  again once. The parent sees "Telefonen svarer ikke" or "Leter etter posisjon …".
- **Battery runs out**: today's shutdown event with its last position.

## 9. Android 14-17

- **Start from the background [docs][code]**: the service is started by the sync, usually with no activity on screen.
  Android 12+'s background FGS start limits exempt a device owner - the path `SyncRunner` already relies on. The
  location access of a background-started FGS is not limited by "while in use" because the app holds
  `ACCESS_BACKGROUND_LOCATION` (self-granted). F1 checks both with the screen off on 14 and 16.
- **Android 14 (34)**: `foregroundServiceType="location"` in the manifest and on `startForeground`; the manifest
  adds `FOREGROUND_SERVICE_LOCATION` (a normal permission); a location permission must be held **at** the call, so
  the grants come first (as `LocateCommands`). FGS notifications became swipe-away on 14, except a device policy
  controller's; the FGS Task Manager's Stop (13+) spares device-owner apps - F7 checks both.
- **Android 15 (35)**: the FGS timeouts hit `dataSync` and `mediaProcessing`, not `location`; the boot-receiver
  start ban doesn't apply (D10: never started from a boot receiver).
- **Android 16 (36, the Jelly Star)**: nothing in the notes changes this path; the job-quota change doesn't touch it
  (no jobs).
- **Android 17**: not run; nothing new in 17 is used. The claims are the docs'.
- **APIs**: `LocationRequest.Builder`, `FUSED_PROVIDER`, `ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION` are all at or
  below 34: no `SDK_INT` gate.
- **Battery**: at most an hour of GPS plus a small POST every 30-60 s on a phone already on Android's battery
  allowlist; expected a few percent, cold weather more. J2 measures it.

## 10. Tests, emulator rows, the Jelly Star

**Server** (lean): start → policy carries `follow`, Off → absent and the session ended; two starts at once → one row;
Stop by the other parent; the route stores fixes through `intake` (Off stores none), refuses another phone's session
(404), takes a late fix in the window and answers `over`, drops one past 24 h; each `follow::state` at its edge; the
start and stop redirects land on `#follow` (`assert_lands`); `follow.json` no-store; the contract and snapshot tests;
the i18n tests. **JS** (`jstest/locate.test.js`): the poll appends points and moves the marker, stops when hidden,
refreshes once on `over`. **Launcher**: `FollowPlanTest` (start/stop by the policy, the clock and the 61-min cap;
moving/still/low-battery cadence; `searching`; the places attempt's timing; the queue's cap and order), the contract
test, `locationStaysOn` with a session, `NotificationChannelsTest`.

**Emulator** (Android 14 and 16 only; the owner's OK first, timeboxed, the gate recipe; jelly36 for screenshots;
fixes fed by `adb emu geo fix` in a loop or a GPX route):
- **F1 start in the background**: another app on top, screen off, press 30 min → the notice within ~10 s,
  `dumpsys activity services` shows the service with type `location`, the trail grows every ~30 s; no jump.
- **F2 still**: one position for 5 min → one batch a minute; moving again → every 30 s.
- **F3 stop**: Stop in the PWA → the notice gone within ~10 s; under On request Location back off.
- **F4 the end**: a 10-min session ends by itself; airplane mode across the end → it still ends, the queue arrives
  after.
- **F5 restart**: reboot mid-session → resumes after the unlock with the time left.
- **F6 no fix**: no fixes fed → "Leter etter posisjon …", then the orange line.
- **F7 the notice**: swipe it, open the FGS Task Manager → it stays, no Stop.
- **F8 two parents**: two browsers press at once → one session.

**The Jelly Star (Android 16)**, a real walk outdoors, screen off in a pocket:
- **J1**: start latency over mobile data; the cadence with the screen off while walking (light Doze).
- **J2**: battery before and after a full 60-min session.
- **J3**: the notice on the small screen and the lock screen; the location indicator.
- **J4**: indoors with Google's location accuracy on and off (the Wi-Fi places attempt).

## 11. Steps and sizes

1. **S1 server + wire (M)**: migration 0197, the routes, `follow::state`, the policy field, `POST
   /api/devices/follow`, `follow.json`, the row and `locate.js`, the words, security log, retention, Off's end, the
   contract and its README row - with the launcher's DTOs, client and contract test in the same commit.
2. **L1 launcher (M)**: `FollowService` (manifest, type, permission, channel, notice), `FollowPlan` and
   `FollowSessions.apply`, the queue, the Location switch rules, the places attempt.
3. **Gate**: F1-F8, then J1-J4. Release: the server first, the launcher RC with its `min_server`.

## 12. Questions for the owner

- **Q1 - Location "Off".** Recommended: **no Følg while Off** - Off means off (it erases every fix); switch to "Bare
  når jeg spør" first, a choice that takes a second. Other: Følg turns Location on for the session only.
- **Q2 - Who hears of it.** Recommended: **the security log only** - the parent who pressed is watching. Other: an
  inbox event (and push) to the other parents too at start.
- **Q3 - Keeping the session's trail.** Recommended: **as the rest of the history** ("Keep history for", 7 days by
  default) - the ski day's trail is there after. Other: the session's fixes deleted a day after it ends.

## 13. Not chosen

- **The status report for the fixes**: a full sync every 30 s (D3).
- **A `follow` command**: delivered once; a restart or a missed sync loses it (D1).
- **The anchor with a second FGS type**: a refused start would hit the anchor (D9).
- **A ticking countdown or the parent's name on the kid's phone**: calmer without.
- **Extend while live**: Stop and start again after the end is one tap (D11).
- **Følg on the Alle view**: one phone at a time.

# Launcher notes: safe zones, phone off and on, battery in the status report

Moved from launcher/CLAUDE.md on 2026-11-01.

## The battery in the status report (design 35 §2.5, `docs/design/35-parent-notifications.md`, at the monorepo root)

- **Wire** (design 35 step 1, in the server's commit): `StatusReportRequest.battery: BatteryReport? = null` with
  `BatteryReport(level, charging, low)` (every field always sent; `null` is left out, so `time_status_report.json` /
  `TimeStateZoneTest`, which build their own request, are unchanged). The server stores the level and charging for
  the PWA's "Battery 14 %, charging" line and raises the parent's "Battery low" event from `low` (latched; re-armed on
  battery, not charging, above Android's level); a level outside 0..100 drops the reading, never the report.
- **The reading** (step 3, `server/BatteryStatus.kt`): every report sets `battery = BatteryStatus.report(context)` -
  the sticky `ACTION_BATTERY_CHANGED` (`ContextCompat.registerReceiver(context, null, ..)`, as `SelfUpdate`'s ECBM read) through the pure `BatteryReport.of(level, scale,
  status, plugged, low)`: level = round(level x 100 / scale) clamped 0..100, charging = plugged != 0 or status
  CHARGING/FULL, low = `EXTRA_BATTERY_LOW`; `null` (left out) without a sticky intent, with the level -1 or a scale
  <= 0, or on any exception.
- **The trigger**: `Application.initRest` calls `BatteryStatus.watch(this)` - one runtime receiver
  (`RECEIVER_NOT_EXPORTED`; the system's broadcasts still reach it) for `ACTION_BATTERY_LOW` and `ACTION_BATTERY_OKAY`
  that calls `SyncRunner.request(app, "battery")`, so the report with `low=true` lands within seconds (OKAY: the
  re-arm). The request and the registration are each caught. While the process isn't running (killed, or before the
  first unlock) the edge is lost and the next report carries the sticky state. **Design 164 B-D1:** the same receiver
  takes `ACTION_POWER_CONNECTED`/`DISCONNECTED` and `PowerManager.ACTION_POWER_SAVE_MODE_CHANGED`
  (`POWER_EDGE_ACTIONS`) through the pure `PowerEdgeGate` (`PowerEdgeGateTest`): an edge (re)starts a 20 s settle
  (a wobbly cable gives one sync, and the sticky intent has the new `plugged`/`status` by then), capped at the burst's
  first edge + 60 s, then one `SyncRunner.request(app, "power")`, at most one per 3 min from these edges - an edge
  inside those minutes gives one more when they end. A handler post on the main thread under a timed partial wake lock
  (`kidslauncher:power_edge`, released when the sync is asked for). Battery saver's edge is skipped within 3 min of a
  low/okay sync. These edges don't go to `LowBatteryFix`.
- **After an emergency call connects** (`calls/EmergencyConnects.kt`, one per `KidInCallService`): every connected
  state of a platform-confirmed emergency call (active, active again after hold, disconnected after connecting) goes
  through `connected(call, connectTimeMillis, now) { CallPrefs.recordEmergencyConnected(this, it, creationTimeMillis) }`, which commits
  the record with **one instant per call** (the call's `connectTimeMillis`, else its `creationTimeMillis` - both
  Telecom's, stable across a restart of our process mid-call -, else the first sighting; kept per `Call` object,
  identity map, dropped in `onCallRemoved`) and then asks for **one** sync per call
  (`SyncRunner.request(this, "emergency_call")`, called directly - Telecom's callbacks are on the main looper, and a
  post could be dropped by `onDestroy`'s `removeCallbacksAndMessages` - and caught) - so the report with
  `last_emergency_call_at` reaches the parent within seconds. `CallPrefs` keeps the instant
  (`mdm.calls.emergency_connected_at_ms`, DE prefs `call_boot_state`); the pure rules beside `callbackWindowUntil`
  (`CallRules.kt`): `emergencyRecord` - the callback window runs from **this** record, the hang-up's last, so a
  50-minute call still leaves an hour - and `reportedEmergencyAt` - the stored instant, a record from an older build
  its window's start. Before the stable instant the report moved from the connect to the disconnect time, which the
  server announces as a second emergency call. **Never before the first unlock** (`CallPolicyStore.userUnlocked`
  false: the anchor isn't direct-boot-aware): no request, the call isn't marked, so its next connected state after
  the unlock asks; else the anchor's start sync after the unlock carries the call from the DE record. **An emergency
  call the launcher placed** (`CallSystem.emergencyPlaced`, E7's H1) is recorded (provisional window) and synced the
  same way the moment Telecom takes it - its instant the placing, taken just before Telecom creates the call; when our
  in-call service sees that call connect too, `placingOf` keeps the placing's instant (only a record flagged as a
  placing, created no more than 5 s after it), so the server still hears of one call. A callback Telecom marks for an
  emergency call placed elsewhere is recorded and synced too (`telecomMarkSeen`), unless one is known from the last
  hour. The window rules: `docs/notes/launcher/calls.md`, "Incoming".
- Tests: `BatteryReportTest` (`of`: rounding, clamp, the charging rule, every null case; the report with and without
  `battery`; the receiver's registration, actions and catches by source),
  `EmergencyConnectsTest` (one sync and one instant per call over its states, the creation-time fallback, a second
  call, never before the unlock and at the next state after it, `emergencyRecord`/`reportedEmergencyAt`, the
  service's wiring and the request's catch by source; `BatteryReportTest` counts `report()`'s catch too). Emulator check: `docs/testing/emulator.md` §6n.
- **Not device-tested**: the Jelly Star's BATTERY_LOW threshold and whether `EXTRA_BATTERY_LOW` is set there, the
  receiver in Doze, the emergency sync over mobile data (design 35 "Step 3 implementation status").

## The phone turned off and on (design 38, `docs/design/38-phone-off-on.md`, at the monorepo root)

- **What**: the parent's "Anna was turned off · 21:14 · battery 2 %, probably flat", "Anna restarted" and "Anna was
  turned on · off since 21:14, battery was 2 %" (the server's words; design 38 §3) from the phone's own signals:
  Android's shutdown broadcast and the first process start of a boot. Pure rules and the glue in
  `server/PowerEvents.kt` (`PowerEventsTest`), the body `dto/PowerReport.kt` (`POST /api/devices/power`,
  `MdmApi.sendPower`).
- **The record** (DE prefs `power_events`, so the start is written in direct boot; nothing about the user or the
  PIN): at most one shutdown (`off_at_ms`, `off_boot_count`, `off_level`/`off_charging`/`off_low`, `off_reboot`,
  `off_reason` - absent = unknown -, `off_sent`) and one start (`on_*`); a new one replaces the old (an unsent old one
  is lost). Pure codec `encodePowerRecord`/`decodePowerRecord` (`PowerKeys`). Every read-compare-write under
  `PowerEvents`' lock with one `commit()` (`update`): the shutdown receiver on the main thread races the sync's thread
  (qa-38-design L3). A sent shutdown is **kept** (`off_sent`) and sent again with the next start until a later
  boot's start is accepted, so the server pairs them in one body (QA H1); kept parts older than 7 days go unsent
  (`stale`, `POWER_STALE_MS`).
- **The shutdown**: `BootCover`'s `ACTION_SHUTDOWN` receiver (from `PinLockRuntime.init`, `RECEIVER_NOT_EXPORTED`;
  ShutdownThread sends it to registered receivers only) is the process's **one** shutdown receiver (QA M3): first
  the cover's synchronous writes as before (`coverAtShutdown`: `KeyguardCover.onShutdown`, the boot cover's arm),
  then `PowerEvents.onShutdown` - each in its own `try`/`catch` (QA N5). That reads the battery, the restart flag
  (pure `rebootOf`: `EXTRA_SHUTDOWN_USERSPACE_ONLY` -> true, `sys.shutdown.requested` "1…"/"0…" -> true/false,
  anything else - unreadable included - `null`, never `false`; the property read by reflection is a bonus, expected
  unreadable on the Jelly Star) and its reason (`reasonOf`, the text after the digit), `commit()`s the shutdown
  (write-ahead, `off_sent = false`), and only then `goAsync()` with the POST on its own thread (`finish()` in a
  `finally`, also when the executor refuses). Not enrolled (no prepared client): nothing is sent, the record waits.
- **The prepared client** (QA N1, the design QA's High): `createMdmApi` reads `TsnetClient.proxy()` only when it is
  built, so the shutdown's client (`createMdmApi(.., callTimeoutMs = 3 s)`, `SHUTDOWN_POST_TIMEOUT_MS`) is built in
  advance, keyed by `(base URL, token, tsnet proxy address)` (pure `clientKeyOf`/`rebuildNeeded`), and rebuilt off the
  main thread whenever one differs: `PowerEvents.init` from `initRest` (and it sets `TsnetClient.proxyListener`, which
  `connect`/`close` call when the proxy address changes), and `PowerEvents.prepare` after each sync's
  `connectFromPreferences` (a new enrollment's base URL and token too). The receiver takes whatever is current.
- **The boot**: `BootWitness.record` exposes `hadLastBoot` (what it had before overwriting `last_boot`, QA L2);
  `Application.onCreate` calls `PowerEvents.recordBoot` right after it - after the `:bootcover` early return (main
  process only), in direct boot too. Pure `bootRecord(newBoot, hadLastBoot, bootCount, nowMs, elapsedMs, battery)`:
  a start only for a new boot with a last boot known and a count >= 0 (-1 is "new" at every start, QA M4), at
  `now - elapsedRealtime`.
- **The upload**: `PowerEvents.upload` in `performMdmSync` after `ParentPinEvents.upload` - stale parts out, then one
  POST when an unsent shutdown or a start waits (pure `uploadBody`: the start with any kept shutdown of an earlier
  boot, sent or not; else an unsent shutdown alone; a shutdown of the start's own boot or later isn't paired - the
  start then waits for the next boot's to replace it; the start's instant recomputed while it is still its boot). The
  answer by `pinEventsLeaveQueue` as is (QA L5, `afterAnswer`): 2xx -> `clearSent` (the shutdown marked sent; with a
  start, the start and any kept shutdown of an earlier boot go; compared by instant and boot - a start by its boot -,
  so a newer record written meanwhile stays), 401/404/408/429, 5xx and no answer keep, any other 4xx -> `dropSent`.
  The shutdown's own POST uses the same table. A start whose sync found no network is sent by the stream's first
  open (`sse_open`), else the 30-min backstop.
- Tests: `PowerEventsTest` (`rebootOf`/`reasonOf`, `bootRecord`, `uploadBody` - the resend with the start -,
  the answer table, `clearSent`/`dropSent` keeping a newer record, `stale`, the codec, the prepared client's key,
  the encoding equals `contracts/core/power_report.json`; by source: one `ACTION_SHUTDOWN` receiver in the
  process, the cover's writes before `PowerEvents.onShutdown`, each caught, the commit before `goAsync`, `finish()` in
  a `finally`, the record's writes `commit()` never `apply()`, the boot cover's synchronous arm in
  `coverAtShutdown` - the code QA's L1 -, the wiring in `Application`, `MdmSyncWorker` and `TsnetClient`),
  `KeyguardCoverPlanTest` (the cover's part is `coverAtShutdown`). Emulator check: `docs/testing/emulator.md` §6p.
- **The last position** (2026-10-25, design 38 "Last position"): the shutdown's `off` carries `location` - the newest
  fix already held (`LocateCommands.newestKnown`, pure `shutdownLocation`: none without a fix or a location policy,
  under "Off" - `noteLocationPolicy` from every sync, the cache's at `init` -, or for a mock fix), never a fresh one;
  the fix is kept in CE default prefs `power_off_location` (`OffLocation`, `commit()` before `goAsync`), never in the
  DE record (`encodePowerRecord` has no location key), and joined back to its own shutdown at the upload
  (`withOffLocation`, `offLocationKept`). At `ACTION_BATTERY_LOW` `BatteryStatus`' receiver marks the edge
  (`LowBatteryFix.onBatteryEdge`) before its sync request; that sync's location step takes it (`LowBatteryFix.take`,
  pure `lowBatteryFixDue`: device owner, a policy not "Off", Location on, none taken in this episode) and takes the
  balanced path (`withLowBatteryFix` -> `FRESH_BALANCED`, 15 s + 15 s), reported in that report - or, with a fix of
  its own under 2 min old (`lowFixKind`, `LOW_FIX_RECENT_MS`), reports that one (`LowFix.CACHED`); the episode (CE
  `battery_low_fix_taken`) is marked first and ends at `ACTION_BATTERY_OKAY` (`lowEpisodeAfterEdge`) or a reading
  discharging and not low (`lowEpisodeAfterReading`); every step is `LowBatteryEpisode` over a `LowEpisodeFlag`, so the
  tests drive the drain guard with a field (qa-last-position-code Q-2). `noteLocationPolicy` and `init`'s cached read
  share one lock (Q-6). Tests: `PowerEventsTest`, `LowBatteryFixTest`.
- **Not device-tested**: the Jelly Star's power menu (Power off, Restart), a real flat battery (is the broadcast sent,
  at which level), the property read, and Restart timed to the start's arrival on Wi-Fi and on mobile data against
  the server's 5-minute hold (design 38 §6); the last position's emulator checks (design 38 "Last position").

## Safe zones on the phone (design 64 step 2, `docs/design/64-safe-zones.md` §4, at the monorepo root)

- **A policy zone's id is the phone's link to a family zone** (design 135, server only, no launcher change): the server's zones are the family's and a phone links to the ones it uses; the policy still lists only this phone's circles by the link's id, unchanged by migration 0181.
- **The phone decides nothing** (decision 1): the server's two-fix rule on the stored fixes decides every arrival and
  departure; the fences, the motion sensor and the distances (`distanceM`, haversine) are only reasons to take a fix,
  when, and whether to send it now - so the launcher has no side state and no copy of `zone_vectors.json`. Pure rules
  in `zones/ZonePlan.kt` (`ZonePlanTest`), glue `zones/ZoneWatch.kt`, `ZoneFences.kt`, `ZoneSensors.kt`,
  `ZoneSeries.kt` (GPL, not the MIT directories), log tag `ZoneWatch`. Wire: `LocationPolicy.zones`
  (`PolicyZone(id, latitude, longitude, radiusM)` - never a name; missing = none), `StatusReportRequest.extraLocations`
  and `zoneWatch` (`ZoneWatchReport`), `LocationReport.provider`/`mock`; contract `zone_status_report.json`
  (`ZoneReportTest`).
- **Two gates** (qa-design-64-step2-code Q-2; design 124 D1 split it): the fences, the passive feed, the series and
  the queue run only while `zoneWatchActive` (device owner, managed, Regularly **with zones**; `ZoneWatch.zonesOn`);
  the heartbeat, the motion gate, `still`, the backstop counting from the beat and the balanced path while
  `stillWatchActive` (device owner, managed, Regularly, zones or not; `ZoneWatch.stillOn`) - see "Location while the
  phone lies still" below. Otherwise the sync's location step is `syncLocationAction`'s first line, `locationAction`
  exactly (`ZonePlanTest` runs every input), and the backstop counts from our last own fix (`backstopAnchorMs`); the
  mock rule applies to every phone.
- **The fences** (`ZoneFences.sync`, from `ZoneWatch.apply` right after every sync's `AppEnforcer.apply`): one
  `LocationManager.addProximityAlert(lat, lng, radius, -1, pi)` per zone (AOSP's `GeofenceManager`, no Play services, no
  cap; the system polls a hidden balanced fused fix at most every 30 min and judges every fused fix any app causes;
  no location indicator). `zoneFencePlan`: remove ours and add the policy's set at the first sync of every process (a
  reboot drops them, an update may cancel our PendingIntents) and whenever the zones' fingerprint (id, centre, radius)
  changed; nothing otherwise; every stored fence goes when the mode isn't Regularly, the zones are `[]` or we aren't
  device owner. A PendingIntent per zone (request code 8, data `vibb-zone:<id>`), `FLAG_MUTABLE | FLAG_UPDATE_CURRENT`
  (AOSP fills in `KEY_PROXIMITY_ENTERING`), explicit to the non-exported `ZoneAlertReceiver`; removal is
  `removeProximityAlert` then `cancel()`. The location permissions are self-granted first (as `LocateCommands`); a
  `SecurityException` leaves the record without a fingerprint (CE prefs `zone_watch` `fences_v1`, `commit()`), so the
  next sync tries again - never a loop. A policy change reaches the phone at once (the PWA's zone save nudges).
- **A crossing** (`ZoneWatch.onFence`, `fenceVerdict`): an id not in the cached policy's zones is ignored, an
  "entering" within 60 s of the registration is its echo (`FENCE_ECHO_WINDOW_MS`) unless the phone's newest sure side
  (kept, else reported fix) is outside; AOSP judges a new fence at once only with a fix under 5 min old, so a still
  phone's echo can come hours late (2026-11-27): a transition to the side the reported fix surely has (`fenceSide`: a
  Wi-Fi fix alone is no inside) with no newer kept fix surely on the other is an echo, and so is a zone's first
  "entering" since the registration (`FenceRecord.seen`) while the gate is `STILL` with no move since it
  (`stillSinceRegistration`); anything else sets the fresh-fix
  flag and asks `SyncRunner.request("zone")`, and arms `ZoneConfirmReceiver` 2 min later (`CONFIRM_DELAY_MS`,
  `setExactAndAllowWhileIdle`, request code 9) for the confirming fix (`"zone_confirm"`). The sync's location step
  takes the flag (`takeFreshWanted`, a `FreshKind`; the stronger ask wins) as a `locate` would, never answering a
  command: the first fix `BALANCED`, the confirm `PRECISE`.
- **The paths** (design 64 §4.4, `LocationAction`): `FRESH` - today's precise path, GPS first, 15 s - only for
  `locate` (not `ring` since security review P-L2) and a crossing's confirming fix; `FRESH_BALANCED` - since design 124
  D9 `LocateCommands.balancedFirst`: `getCurrentLocation(FUSED_PROVIDER, QUALITY_BALANCED_POWER_ACCURACY, 15 s)` only
  while the network provider is on and fused is there (else GPS directly, `path=gps`), GPS once more when the fused fix is missing or worse than 200 m
  (`balancedEnough`), the more accurate of the two kept (`gpsBetter`), logged `Fresh fix path=balanced|gps|balanced+gps
  result=fresh|none` under `ZoneWatch` - for the heartbeat, a crossing's first fix and the low-battery fix; the
  series' checks the balanced fix alone (`LocateCommands.seriesFix`, no GPS, no grant, no Location switch).
- **`locate`'s own fix** (ported from upstream siesta5787/kids-launcher-mdm 619f2bfab6 + 395a926122, 2026-11-12;
  pure `preciseFix`, `LocationPolicyTest`): the parent's `locate` (the sync's `commandFix`, `explicit`) takes the
  precise path with the fused provider first at `QUALITY_HIGH_ACCURACY`, then GPS, then network, as a one-update
  `requestLocationUpdates` (`setMaxUpdates(1)`) bounded at 60 s - upstream's GPS-only Pixel came back empty indoors
  every time, and `getCurrentLocation` is capped at 30 s by the platform. It stays inside the sync under its mutex (the
  fix goes into that report, and `restoreAfterDeadFix` relies on only the sync fixing): a rare, asked-for wait, at
  most a minute, when nothing answers sooner. Every other path is unchanged - `FRESH` for a crossing's confirm and a
  due interval without zones keeps GPS first, `getCurrentLocation`, 15 s; `FRESH_BALANCED` and the series' fix too.
- **The series with the network provider off** (design 159 D1-D3a, `docs/design/159-zone-detection-without-google.md`;
  it replaced design 145 D9b's trigger-only branch): a check reads Location first (off: `Series check: no fix places`),
  then `WifiPlaces.networkOff`. On: today's balanced fused fix (`LocateCommands.seriesFix`; none logs `Series check: no
  fix`). Off: the Wi-Fi places' attempt on the heartbeat's path (`AttemptPath.HEARTBEAT`: TOGETHER while `MOVED`,
  LEARNED_FIRST at rest; the Apple lookups only online), with an `Ask` as the sync builds it (no vouch renewal, never
  withheld), bounded at `SERIES_ATTEMPT_MS` 70 s (`Series check: timeout`) under a 75 s wake lock, in the **places slot**
  (`PlacesSlot.tryWithSlot`; held: `Series check: busy`, the check still spent) - and not at all when the heartbeat is
  due within 2 min or overdue by at most 2 min (`heartbeatSoon`; the beat runs offline too, so overdue means the sync
  is on its way to it; `Series check: heartbeat due`, its scan keeps the throttle's budget, D3a). After the attempt `TrustedClock.readGnss` and `LocateCommands.stampSeriesFetch`.
- **What a check's fix does** (design 159 D4, D6, D8; one tail for both sources): fresh = `freshOwnFix` and not the
  attempt's `notFresh`/`renewed`. `SIDE_CHANGED` (below) needs the fix newer than the reported one. Else **NEWS**: the
  phone's mirror of the server's rule (`ZoneMirror`, a pure port of `zones::step` - D11's rule 2 and the Wi-Fi-alone
  confirm included - pessimistic at the clock's edges: a pair at >= 70 s, the Wi-Fi/link window 70 s..9 min 50 s, the
  coarse gap 10 min 10 s; CE prefs `zone_watch` `zone_mirror_v1`, per zone by its fence fingerprint, fed in
  `ZoneWatch.afterReport` by every fix a report carried, taken or not; cleared with the queue - `clearQueue`, the
  report's `locationOff`, `clearCachedFix`, `release`, `forget`) says the fix would start (`pair=start`, the confirm
  follows) or confirm (`pair=second`) a pending side, with Google's location on too (the owner's Q1, 2026-12-14). The
  series' `newsSent` (`NewsSent`) spends it per zone and kind: one start, one confirm and one settle a series (G1, the
  gate on Android 14; build-160's code QA M1) - a pair on a side the mirror doesn't know yet only settles it (no event
  on the server; still sent, logged `settle`), and a start whose confirm got no fix still lets a later confirm out. NEWS is sent as a side change is (promoted,
  queued, `zone_check`), without `markMoved`. KEEP keeps the fix only when fresh (`seriesKeeps`). A fresh KEEP or NEWS
  runs the fresh bookkeeping (`stampFreshFix`, `afterTry`, `MotionGate.afterFreshFix`, and for a places fix
  `WifiPlaces.afterFreshFix` - design 134's print), "on the move" measured from the last fresh fix (`fixMoving` from
  `ZoneWatch.lastFreshFix`, D8), so mid-ride the gate stays `MOVED`. Logged `Series check: <KEEP|SIDE_CHANGED|NEWS>
  [pair=start|second [settle]] places=<provider> fresh=yes|no`.
- **The moving series** (§4.5, `ZoneSeries`, pure `nextCheckDelay`/`seriesOnMotion`/`seriesEnd`/`seriesAfterCheck`/
  `checkVerdict`): while the watch is on `MotionGate` keeps the trigger armed (re-armed at each fire), and a fire
  starts a series (memory only) or tells the running one. Its checks (`ZoneCheckReceiver`, exact while-idle alarm,
  request code 10, a 75 s wake lock - design 159) come every `nextCheckDelay`: the cached fix's distance to the nearest boundary
  less its accuracy, at 15 m/s (`CHECK_SPEED_MPS`), less its age, within 3..30 min (`CHECK_MIN_DELAY_MS`,
  `CHECK_MAX_DELAY_MS`), from the newest fix known (`LocateCommands.newestKnown`: the kept one or the reported one); no
  zones = no series, no fix = 3 min. A check's fix (`checkVerdict`, qa-design-64-step2-code F-1): **surely** on the
  other side of a boundary than the **reported** fix by the server's own rule (`sureSide`: inside at `d + a <= r`,
  outside at `d - a >= r` - design 125b C10, a guard: a `vibb_cell`/`vibb_apple_cell` fix never inside, outside only at
  `d - r >= max(3a, 20 km)`, the server's `zones::coarse_side`; the reported fix's sure side, or its plain distance when unsure) -> the phone marked moved,
  promoted to the reported fix, queued, a sync (`"zone_check"`) and the confirming GPS fix 2 min later; anything else
  (unsure, no accuracy, the same side) -> NEWS or only the kept slot (`keepFix`, the heartbeat's `KEPT`; above). **Caps** (F-2,
  provisional until the Jelly Star walk, design 64 §5): after a series ends the motion sensor starts no new one for
  `SERIES_COOLDOWN_MS` 20 min (a fence crossing starts one at once, `onMotion(fromFence = true)`), and at most
  `SERIES_CHECKS_PER_DAY` 60 checks a local day (`seriesMayStart`, `checksLeft`/`budgetAfterCheck`, CE prefs
  `zone_watch` `series_budget_v1`; `SeriesEnd.BUDGET`). A motion fire's work runs on the series' IO scope
  (`ZoneSeries.launch`), never the sensor callback's main thread (F-4). The fused fix passes the platform fence too. The series ends after `SERIES_MAX_MS` 60 min,
  `SERIES_MAX_CHECKS` 20, or no fire within twice the last delay (`SeriesEnd.HOUR`/`COUNT`/`STILL`); no zones watched
  stops it (`ZoneSeries.stop`).
- **The queue** (`queueWith`/`extraLocations`/`queueAfterReport`, CE prefs `zone_watch` `queue_v1`): a report the
  server didn't take (no network, a 5xx, an exception) leaves its `location` queued; the next report sends the queue
  minus its own fix as `extra_locations`, oldest first; a taken report removes what it carried (what was queued
  meanwhile stays). Each fix once (time and place, the server's key), at most `ZONE_QUEUE_MAX` 20 (the newest). With
  Location Off or no zones the queue is emptied **before** the report, which then sends no extras (Q-5). Only the
  reports' fixes and a series' candidates are queued - a passive fix never is.
- **The passive feed** (`PassiveFixes`, while the watch is on; removed when it ends and in the anchor's `onDestroy`):
  `requestLocationUpdates(PASSIVE_PROVIDER, LocationRequest.Builder(60 s))`. Each fix is floored first (design 160:
  a weak `gps` fix at `max(claim, 50 m)`, `WifiPlaces.floored`, `wifi-places.md`). `passiveFixWorth`: not mock in a release
  build, accuracy <= 200 m (`PASSIVE_ACCURACY_FLOOR_M`), newer than the newest fix known - then it goes to the **kept
  slot** (`LocateCommands.keepFix`, default prefs `zone_kept_fix`), **never the cached (reported) fix** (Q-1): every
  sync between beats re-sends the reported fix as before; only a due heartbeat's `KEPT` or a crossing's sync
  (`LocateCommands.promoteKept`) makes it the reported fix, so the trail stays as dense as the parent's interval (design
  64 §4.3). A kept fix logs `ZoneWatch: Passive fix kept provider= sig= age=` (`sig` = `WifiPlaces.signal`; no coordinates; 2026-11-23).
  Design 145 D7: with the network provider off no `fused` fix is kept (GNSS only, its satellite extras stripped), and
  never an echo of our own GPS stream (`WifiPlaces.ownEchoNow`) - logged `Passive fix dropped reason=fused|own`.
  Design 146 §11: where the connected router holds the reported fix's zone, 145's keep decides (`passiveRefusal` ->
  `keepBetter`; against a reported link fix with its persisted support, `vibb_supported`; against any other reported
  fix D1; connection unreadable: D1 against a link fix): an uncounted or weak `gps` fix is not kept
  (`reason=nosat|weak|accuracy sig=`, `passive_held`). Each sync with zones drops a kept fix the rule refuses now
  before a `KEPT` beat or a crossing could promote it (`WifiPlaces.keptRefused`, `LocateCommands.dropKept`); the
  last-known fallback (`lastKnownRefused`) and the shutdown's record (`newestKnownChecked`) take the same rule.
- **The heartbeat** (`heartbeatDue` through `syncLocationAction`, in `currentLocationReport` with zones and no
  command): due when the served interval passed since the last heartbeat (`ZoneWatch.lastBeatMs`, CE prefs
  `last_beat_ms`; the clock set back counts as due); due, it reports the kept slot's fix when it is not yet reported and
  younger than the interval (`KEPT`, promoted first; never our own reported fix, Q-4), or the reported fix while the
  significant-motion sensor hasn't fired since our last own fix and that fix is under 4 h old (`STILL`,
  `STILL_SKIP_MAX_MS`, counted from the last **genuinely fresh** own fix - `ZoneWatch.lastFreshFixMs`, stamped only with
  `freshOwnFix`, never a failed attempt; F-3), else takes a fresh fix (`FIX`); every due call and every fresh fix stamps the beat, and
  `BackstopAlarm` counts from it (a skip waits a whole interval, not the 9-minute floor). A report that re-sends the
  cached fix while the sensor says still (`reportStill`) sends `zone_watch.still: true`, so the server's "Here now"
  counts from it (Q-3). With zones on a watching phone the server serves at least 30 min (decision 3). Since design 124
  the heartbeat runs on every Regularly phone and has a fifth answer, `QUIET` - see the next section. `MotionGate`:
  `TYPE_SIGNIFICANT_MOTION` via `requestTriggerSensor`; "still" only from a **genuinely fresh** own fix (`freshOwnFix`:
  taken at the request, less 60 s - never after a fallback to the cached or an old last-known fix, Q-6); with zones
  kept armed (re-armed at each fire) for the series; one-shot (disarms itself when it fires); a new process counts as
  moved - but our own self-update's (the owner's Jelly 2026-12-15: its first beat replaced a ±18 m vouch with a ±158 m
  router fix): the flags stamped right before the commit (`MotionGate.beforeSelfUpdate`, CE prefs `zone_watch`
  `motion_flags_v1` with `commit`; not the fire count, the scan stamp or D18's mismatch; dropped by any change after it,
  a failed commit or the read) come back only the same boot with the trigger armed within 3 min of the stamp
  (`restoredMotion`, `MotionFlags.armed`), with no D7 contradiction or fence echo until the next fresh fix; a crash or
  the low-memory killer starts moved; a fence crossing and a series' side change mark it moved too (`MotionGate.markMoved`, F-3: the sensor may miss
  a smooth ride); **no sensor (the emulator) = always fix**, and no series.
- **The mock rule** (decision 14): `ZoneWatch.accept` on every fix the phone takes or keeps - the fresh one, each
  last-known candidate, each passive fix: a release build ignores a `Location.isMock()` fix and counts it once per fix
  (`countMock`, CE prefs `mock_ignored`, a running count - `zone_watch.mock_ignored`), the debug build takes it (the
  emulator's test provider; `LocationReport.mock` then says so). A fix counts once by its time and place
  (`mockKey`, the last `MOCK_KEYS_KEPT` 8 keys in CE prefs `mock_keys_v1`, Q-9). The cached fix keeps its provider and
  mock flag.
- **`zone_watch`** (`ZoneWatch.report`, every report as device owner): `fences` (the record's ids), `motion_sensor`,
  `location_on`, `background_location` (the self-granted permission, never confirmed on a device), `mock_ignored`,
  `still` (left out when false).
- **Un-managed and a new enrollment**: `AppEnforcer.apply` on a phone that isn't managed (`!hardeningManaged`, right
  after `clearHardening`) calls `ZoneWatch.release` - every fence of ours removed, the passive feed, the sensor and the
  series stopped, the queue and the kept fix emptied; both enrollment paths (`Provisioning`, Settings' enroll, next to
  `CommandAnswers.clear`) call `ZoneWatch.forget` - the same, and the fence record, the beat's stamp and the mock count
  (Q-8). A release before the process's first watching sync doesn't count as its registration
  (`ZoneFences.registeredHere`). The fence record and its stamp are saved **before** the first `addProximityAlert`, so
  the registration's own "entering" is always inside the echo window; no record reads as within it (Q-7).
- **The pause and the override change nothing** (decision 12: locating isn't a restriction); "Keep location on" is
  unchanged hardening; Doze: the fence's broadcast comes with system_server's wake lock, our alarms are while-idle on
  the power-save allowlist (design 19b).
- **Kid Settings** (decision 6): "This phone shares where it is with mum and dad." / "Telefonen deler hvor den er med
  mamma og pappa." (`kid_settings_location_shared`, the wallpaper caption's look, no control) while `sharesLocation`:
  device owner, an `Ok` cached policy whose mode isn't Off (`KidSettingsModelTest`).
- Not device-tested: `docs/testing/emulator.md` §6t (the emulator) and design 64 §9 (the Jelly Star: the background
  app op, the sensor armed in the background, whether the passive feed shows the location indicator, a walk home, the
  battery run, a mock-location app).

## Location while the phone lies still (design 124 step 1, `docs/design/124-location-while-still.md`)

- **Every Regularly phone** (D1): `stillWatchActive` (owner, managed, mode `interval`, zones or not; `ZoneWatch.stillOn`)
  carries the heartbeat (`heartbeatDue` through `syncLocationAction`), the beat's stamp and `BackstopAlarm` counting
  from it (`backstopAnchorMs`), `MotionGate`, `lastFreshFixMs`, `reportStill` and the balanced path. The kept slot is
  zones-only, so without zones `KEPT` never happens. "Only when asked", Off and an unmanaged phone keep `locationAction`.
- **The sensor** (D2, D8): `ZoneWatch.apply` calls `MotionGate.watch(zones = on)` on every Regularly phone - armed if it
  isn't, so at the first sync of every process (`Motion trigger armed (start)`); with zones kept armed for the series,
  without zones not re-armed at a fire but after every heartbeat try (`(try)`) and every fresh fix (`(fresh)`), or at a
  later sync (`(sync)`). `MotionGate.stop` (moved) only when not Regularly. A refused registration marks moved
  (`Motion trigger refused`).
- **The flags** (D3, pure `MotionFlags` in `ZonePlan.kt`, in memory under `MotionGate`'s monitor): `movedSinceFresh`,
  `movedSinceTry`, a `fires` counter, `stillSinceMs`. A fire and `markMoved` (a crossing, a side change,
  `LocateCommands.clearCachedFix` - Off -, and the anchor's `onDestroy` through `MotionGate.anchorStopped`, which also
  drops the registration for the next sync's `watch` to make again) set both and count. The sync reads the motion, the
  count and `stillSinceMs` together before any fix (`MotionGate.snapshot`, M1) and hands the outcome to
  `MotionGate.afterTry`: with the count moved nothing clears; a genuinely fresh fix (any path) clears both; a failure
  clears `movedSinceTry` only after the heartbeat's own `FIX` (L7). The series check does the same around its fix.
- **`motion`** (D4): `NO_SENSOR` without the sensor or while distrusted; `MOVED` while the anchor isn't running
  (`CommandListenerService.isRunning`: our UID may go idle, and the sensor service skips idle UIDs), `movedSinceTry`
  or `movingAtFresh`; `STILL_SINCE_TRY` when only `movedSinceFresh`; else `STILL`.
- **The moving car** (the user's question before the merge): Android counts sitting in a moving car as significant
  motion, but a vendor's sensor re-armed mid-trip may miss a smooth drive. A genuinely fresh fix on the move
  (`fixMoving`: its speed over 1.5 m/s, `MOVING_SPEED_MPS`; without a speed, further than 200 m + both accuracies from
  the last fresh fix taken within the interval - the series' checks: within `CHECK_MAX_DELAY_MS`) sets
  `movingAtFresh`, so the gate stays `MOVED` - no `STILL`, no `QUIET`, every due beat fixes - until a fresh fix at
  rest. Logged `Location heartbeat: ... moving=true`.
- **The heartbeat** (D5, amended 2026-11-25): `NOT_DUE`; `KEPT`; `STILL` (no fix, `still: true`) while `STILL` and the
  vouch (the last fresh fix or its renewal, `stillFrom`) is under 4 h old; past the 4 h while `STILL` the cap's try
  (`FIX`, due at once) and, after it fails, `STILL` again until the next try - a failed try is no evidence of a move
  (`stillVouched`): `capRetryMs` after the n-th failed try = the next two beats (one interval each), then 1 h, 2 h,
  then every 4 h, never under the interval, counted from the last try. The count is `ZoneWatch.stillCapFails` (CE
  prefs `zone_watch` `still_cap_fails_v1`, `stillCapFailsAfter`: the heartbeat's own `FIX` while `STILL`, failed - no
  fresh fix, no renewal - with no fire during it); a fresh fix (`stampFreshFix`) and a renewal (`stampVouchRenewed`)
  clear it, and a fire leaves `STILL` until a fresh fix, so it starts over too. A cap try failed at 15:32 on a 10-min
  interval tries again at 15:42, 15:52, 16:52, 18:52, then every 4 h, `still: true` at every beat between (the owner's
  Jelly Star lost "Hasn't moved since" for 4 h there). **The cap try keeps the vouch** (code QA H1): `currentLocation`'s
  `capTryAtMs` makes `freshOrLastKnown` take only a fix `capTryTakes` (genuinely fresh by `freshOwnFix` and not
  `places.notFresh` - never an unchecked Wi-Fi fix, a fallback learned fix or a cell fix -, or the renewed vouch), never
  a last-known fallback; else it returns the cached fix and leaves the cache alone (no age limit: the sync asks as for
  a still re-send, `cachedFixMaxAgeMs(.., stillBeat || capTry)`, `SecurityLowsBTest` P-L3). Failed, the sync re-sends
  it with `still: true` when it is the vouch, no fire came during the attempt and the vouch holds (`capTryResends`),
  else reports no fix (P-L3). The server takes that re-send as the same row (`SAME_FIX`, `mark_resent`). **`still` past
  the cap goes only with the vouch itself** (code QA L4): `reportStill`'s `cachedIsVouch` (the cached fix's time is the
  last fresh fix's), so a `KEPT` beat's promoted passive fix or a `locate`'s fallback is never vouched; within the 4 h
  as before. **The ceiling** (code QA M1): `STILL_CEILING_MS` (24 h, provisional) from the vouch - past it the waits
  between tries are `QUIET` (no `still`, the fix's own age) and a failed try drops its fix; the tries go on every 4 h.
  A try killed mid-attempt (process death) stamped the try but counted nothing: the next waits the same step again
  (code QA L5). `QUIET` (no fix, no `still`: the PWA shows the fix's own age)
  otherwise only while `STILL_SINCE_TRY` (it fired since the fresh fix, not since the try) and the last try is younger than
  `stillBackoffMs` = (last try - `stillSinceMs`) within the interval and 4 h; else `FIX`. `NO_SENSOR` (distrusted
  too) and `MOVED` fix at every due beat, as before. The last try is `ZoneWatch.lastTryMs` (CE prefs `zone_watch`
  `last_try_ms`), stamped by every sync that takes a fix (a failed `locate` too) with the beat's own `now` in the
  beat's write (`stampBeat(.., tried)`) - not LocationManager's later stamp, which made a beat one interval on `QUIET`
  by a few ms (code QA M1). A failed evening try indoors after a move gives ~6 tries a night instead of 18; after a
  good fix, the cap's try and its retries. Logged under `ZoneWatch`: `Location heartbeat: QUIET backoff=N min`,
  `Location heartbeat: STILL fails=N retry=M min[ not the vouch]` (past the cap), `Location heartbeat: cap try failed
  fails=N vouch=re-sent|dropped`, `Location heartbeat: STILL|KEPT`, and
  `Fresh fix path=...` then `Location heartbeat: FIX result=fresh|renewed|none`.
- **A sensor that lies** (D7): a genuinely fresh fix taken while `motion` was `STILL` (a cap try, a `locate`, a
  low-battery fix) further from the vouched fix (the reported one, only while it is the last fresh fix - QA L2) than
  both accuracies + 200 m, both known and <= 100 m (`motionContradiction`), with no fire during the attempt
  (`afterTry`'s answer, QA L1), is a contradiction (`ZoneWatch.noteContradiction`, CE prefs `zone_watch`
  `motion_contradictions_v1`); the second within 7 days (`trustAfterContradiction`) sets `motion_distrust_until_ms` 7
  days on - `NO_SENSOR` meanwhile and `zone_watch.motion_sensor: false` (`ZoneWatch.motionTrusted`). Kept across a new
  enrollment: it is the hardware's. The distrust's start also drops design 134's fingerprint.
- **An inconclusive scan** (design 134 D1-D5, `docs/notes/launcher/wifi-places.md` "After a small move"): with the
  network provider off, the heartbeat's `FIX` while `MOVED` whose scan said nothing about the place (refused, older
  than the request, unanswered, the connected AP missing) and brought no fresh fix is **withheld**: nothing reported,
  `MotionGate.afterTry(.., withheld = true)` keeps the flags (still `MOVED`, no `QUIET`, no back-off), the next beat
  tries again - three in a row (`zone_watch` `inconclusive_tries`, reset whenever the motion isn't `MOVED`), the
  fourth an ordinary failed try. Logged
  `Location heartbeat: FIX result=inconclusive reason=old n=1/3`. While `STILL` an inconclusive cap try is part A's
  cap fail (the retries above).
- **A scan mismatch ends `STILL`** (design 134 revision 3, D15-D18): a cap try or retry while `STILL` whose fresh,
  conclusive scan clearly isn't the place of the fingerprint (none of its >= 3 settled devices heard, and either >= 3
  other devices heard or the registered cell's known position more than its range + 1 km from the vouch - code QA H1
  and the owner's refinement: cells only back a Wi-Fi absence, by position), with no
  fresh fix and no renewal in the attempt (a renewal vetoes it, code QA M1), ends `STILL` at once - no GPS
  needed: `MotionGate.scanMismatch` (`MotionFlags.scanMismatch`: `movedSinceFresh` set, `movedSinceTry` clear,
  `stillSinceMs` the try - `STILL_SINCE_TRY`, so the heartbeat's back-off counts from it and the waits between the
  next tries are `QUIET`), part A's count cleared, no re-send (`capResend` false: no fix, no `still`; the PWA shows the
  vouch's age). Logged `Location heartbeat: STILL ended by a scan mismatch
  clause=wifi|cell`. It never vouches or moves a position. **Not a D7 contradiction** (a swapped router would cost a
  week of GPS starts): but `MotionFlags.mismatchSinceFresh` (cleared by a fire or a fresh fix; `MotionSnapshot.mismatched`)
  keeps D7 for the next fresh fix as if `STILL` (`d7Applies`), so a car ride the sensor missed still counts once the
  satellites say so. No print, a print of < 3 devices, an inconclusive scan: part A alone; the 24-h ceiling stays the
  last backstop.
- **The connected router renews `STILL`** (design 134 revision 4, D20-D25; `docs/notes/launcher/wifi-places.md` "After
  a small move"): a cap try or retry while `STILL` whose attempt brings no learned fix renews the vouch, as a zone link
  does but on every Regularly phone (`renewable` is `stillOn`'s), when the phone is connected to the same bound AP
  (or MLO device), settled, it was connected to at the vouch's fix, its level within 15 dB of then (stale while the
  screen is off - the owner's open (a)/(b), design 134 §13b) - the Jelly Star's 15:31 and 22:25 cap tries, poor lists
  without the router, would have renewed. Only the still-ness: `places.renewed`, part A's count cleared, the 4-h skip
  counted from it (`stampVouchRenewed(.., movesCeiling = false)`), `Location heartbeat: STILL renewed by the connected
  AP`. **It never moves the 24-h ceiling** (code QA M1): `STILL_CEILING_MS` counts from `ceilingFrom` - the last fresh
  fix or a renewal by a zone link or an Apple fix (`ZoneWatch.ceilingRenewedMs`, CE prefs `zone_watch`
  `vouch_ceiling_renewed_ms`, cleared by `forget`) - passed to `heartbeatDue`, `reportStill` and `stillVouched` as
  `ceilingFromMs` (`stillCeilingPassed`); past it no beat is `STILL` whatever the 4-h skip says, the witness refuses
  (`reason=ceiling`), the try runs as any and the waits after it are `QUIET`. So a phone lying on its router with no
  fresh fix goes `QUIET` at 24 h. Never after a fire (`MOVED`, `STILL_SINCE_TRY`, no sensor); a renewing or a
  stronger witness vetoes a scan mismatch.
- **Since when it is still** (the owner's report, 2026-11-27: the last fire at 22:26, fresh fixes at 22:54 and at the
  02:58 cap try, and Locate said "Hasn't moved since 02:58"): `StillOrigin` (`ZonePlan.kt`, `StillOriginTest`), kept by
  `MotionGate` in CE prefs `zone_watch` `still_origin_v1` (written with `apply`, cleared by `forget`), is the instant
  from which the trigger has watched with no fire and our fresh fixes stayed at one place, on `TrustedClock` (a fix's
  time as now minus its age by elapsed realtime, `Location.trustedTimeMs`). A fire sets it and disarms; an arm within
  `STILL_REARM_SLACK_MS` (60 s, the zones' series) keeps the fire's time, a later arm or one after a disarm starts it at
  the arm - so **a phone without zones**, whose trigger waits for the next sync after a fire, shows that sync (about
  the first fix after the fire, 22:54 in the owner's evening), not the fire (22:26); a mark (a crossing, a side
  change, Off) sets it - but a fence crossing while `still` (`stillSinceRegistration`; the owner's Jelly, 2026-12-05:
  a stray network fix's exit at 04:04 while the phone lay at home, and Locate said "Hasn't moved since 04:04" all day)
  only leaves the next fresh fix to decide, as after a restart (`StillOrigin.crossed`; the series, the crossing's
  fixes and the flags as any crossing's); a fresh fix on the move, or a scan mismatch, leaves the next fresh fix at
  rest to start it, through any fires and arms before it; every other fresh fix of ours (the sync's and the series'),
  whatever the gate said (code QA H1/H2/M1), starts it at the fix when the gate had no trusted sensor (none, or
  distrusted by D7) or the fix isn't at the last fresh fix's place (`placeAgainst`: further than both real accuracies
  and 200 m is apart, a missing accuracy or no previous fix is unknown - both count as elsewhere), and keeps it at the
  same place - the owner's evening, all at home, keeps 22:26. A new process keeps a watching origin a report read
  within `STILL_RESTART_GAP_MAX_MS` (45 min: the backstop's 30 and Doze) until the first fresh fix, which keeps it at
  the same place and else starts it (a crossing's wait the same); after a longer gap the next arm starts it. The
  report sends its age as `zone_watch.still_since_age_ms` only beside `still: true` and only while nothing waits
  (`StillOrigin.reportedAgeMs`); the server reads it on its own clock and takes the earlier of it and the fix's time,
  never before a stored fix that lies apart (`docs/notes/server/zones.md`), the contract
  `contracts/core/zone_status_report.json`.
- **Unchanged**: `locate`, the low-battery fix, crossings, P-L3's age limit (a `still` re-send has none), no new
  report field but `still_since_age_ms` (above). The server takes a `still` re-send of any age (2026-11-25, `docs/notes/server/zones.md`:
  `intake` stamps the row's `resent_at`; the fix's age is bounded only by `MAX_FIX_AGE_MS`, 400 days), so the amended
  D5 needs no server change. Since design 125 the fix paths with the network provider off are the Wi-Fi
  places' (`docs/notes/launcher/wifi-places.md`): a learned fix counts as fresh (not from the 2-min fallback), D7
  compares only a `gps`/`fused` vouch and never a learned fix, and a zone link may renew the still vouch at the 4-h
  cap (`ZoneWatch.vouchRenewedMs`). On a GLA-off phone indoor zone arrivals depend on learned fixes of ~100 m or better
  (design 125 L9). `MotionFlags.movedAtElapsedMs` is the last fire's time (no scan result from before it is used), and
  the passive feed runs on every Regularly phone (it teaches; the kept slot stays zones-only). The server's weather counts a fix from its `resent_at` too (design 124 D13).
- Tests: `ZonePlanTest` (the gates, `MotionFlags`' transitions with a fire during an attempt, the heartbeat with `QUIET`
  and D5's evenings beat by beat with the §1 cap gap as a regression row, the owner's still day beat by beat (07:30
  fix, 11:31 renewal, 15:32 failed cap try: `STILL` all day, the retries, a good fix and a fire starting over, an
  unchecked Wi-Fi or a last-known result at 15:32 keeping the vouch, the 24-h ceiling; `capTryTakes`, `capTryResends`), the
  back-off, the contradiction rule, D9's
  provider choice and keep-the-better, the glue by source). Not device-tested: the note's §7 on the Jelly Star (our
  uid's registration in `dumpsys sensorservice`, a fire after deep Doze, a still evening's "Hasn't moved since";
  `docs/testing/new-phone-model.md` §2).

## Følg on the phone (design 167, `docs/design/167-live-location.md`)

- **Who runs it** (`follow/FollowSessions.kt`): `FollowSessions.apply` in every sync right after `ZoneWatch.apply` and
  before the location step, and at the anchor's start (`applyCurrent`, the cached policy, offline too) - never from a
  boot receiver. The pure `followPlan(follow, timeLeft, running, ended)` (`follow/FollowPlan.kt`) starts, keeps or
  stops `FollowService` against the accepted policy's `location_policy.follow` (none under a `Fallback` or Off); the
  time left is `until_ms - TrustedClock.nowMs()`, read once per apply, the end set on elapsed realtime and capped at 61
  min from the start here (`followEndElapsed`), so no clock stretches a session. The ids of the last 8 sessions that
  ended (an `over`, the end timer, no time left) are kept (CE prefs `follow_v1`, `ended`, written with `commit()`), and an ended id never
  starts again from a stale cached policy (M5).
- **The service** (`follow/FollowService.kt`, FGS type `location`, `FOREGROUND_SERVICE_LOCATION`): the location grants
  before `startForeground` (Android 14 wants one held at the call); fixes every 15 s (min 10 s, high accuracy) from
  `fused` when present and on, else `gps` - the request goes in only once a provider reports enabled (`followListen`,
  polled every 500 ms for at most 10 s after the switch: on Android 16 the switch returns before its providers are on,
  and a request to a provider still off stays inactive for good - the emulator gate's H1), and a request that brought
  no fix in 45 s is made again (`followRelisten`); an empty batch right at the start tells the PWA the phone is there;
  Location switched on if off (the marker first) and again at most once a minute if someone switches it off. The callbacks drive the 30 s batches (`POST /api/devices/follow`, a wake lock
  taken before the handoff and sized to a whole drain, none for the session); while moving every unsent fix goes,
  while still only the newest (`followMoving`: 25 m or the larger accuracy); more than 20 waiting go back to back.
  After 45 s without a fix a no-fix alarm (exact while-idle, re-armed at every fix; a handler's delay alone doesn't
  wake the CPU) takes a wake lock timed to the end, and an empty `searching` batch goes every 30 s until the next fix
  releases it. The end: an exact while-idle alarm (`FollowEndReceiver`, both alarms) beside the callbacks' own check;
  an `over` (or 404) answer for the running session ends it too - an `over` for an earlier session's leftovers only
  drops those and the drain goes on (`followDrainStep`, code QA H1). A stop while a `startForegroundService` awaits its
  `onStartCommand` is left to that start (`followStopsNow`, the pending count, as `KidVpnService`'s), which decides
  from what the sync wants now (`followStartRuns`). All the session's state lives on the service's handler thread, and
  `onDestroy` runs the teardown there (a `destroyed` flag, a post after shutdown caught). A refused `startForeground`
  is logged, no retry loop (the next sync tries once). Started from the background as device owner (the FGS start
  exemption `SyncRunner` relies on); `ACCESS_BACKGROUND_LOCATION` is self-granted.
- **The queue** (CE prefs `follow_v1`, `queue`): unsent fixes with their session, at most 240 (the newest - the hour at
  a fix every 15 s), oldest
  first, 20 a batch (20 of the widest shape fit in 8 KiB, `LocationFollowContractTest`). After the end the sync posts
  the leftovers back to back (`postLeftovers`, after the report) until empty, `over`, or no answer; fixes over 24 h
  old go. Under Off the sync drops the queue beside `clearCachedFix` (P-L3).
- **Location after a session** (D10, H1): the default-prefs marker `location_switched_on_by_follow`, committed before
  the service switches Location on and removed after it is back off; Location already on at the start with nothing else
  needing it (another owner - the Wi-Fi page, a fix - leaves it to the session) is taken over by setting the marker
  (`followAdoptsLocation`, code QA M2). With no live session and the marker set,
  `FollowSessions.restoreLocation` switches Location off unless `locationStaysOn` (without the session) wants it on,
  then clears the marker - at the service's stop, at every sync without a starting or running session and at the
  anchor's start, so a phone that died
  mid-session is off again at its first sync. `locationStaysOn` takes a fourth input, a live session, in the sync
  (the fix's own back-off) and in `WifiNetworksActivity`.
- **The zone watch** (D15): the Følg stream is one of our own - `WifiPlaces.followOpened` opens a stream span for its
  run and counts in `ownTeaching`, so the passive feed drops its echoes (`reason=own`) and teaches nothing from them;
  no moving series starts while a session runs and a running one ends (`SeriesEnd.FOLLOW`). The heartbeat and the
  fences run as they are.
- **The kid's notice** (§6): the service's notification on `launcher:follow` (LOW, no sound, no vibration, no badge,
  public, ongoing, no tap action, the icon Material Symbols' `location_on` as `ic_stat_follow`): "Deler posisjon til
  14:30" in the phone's clock format, the minute rounded up so it is never before the server's end
  (`followNoticeEndMs`), no countdown. During a time rule's lock (the shade closed) `LockActivity` shows
  the same line under its clock (`FollowNotice`, memory only). Nothing else on the phone says it; Android's location
  indicator shows too.
- Android 14-17: every API used is at or below 34 (`LocationRequest.Builder`, `FUSED_PROVIDER`,
  `FOREGROUND_SERVICE_TYPE_LOCATION`); the `location` type has no FGS timeout on 15+. Tests: `FollowPlanTest`,
  `LocationFollowContractTest`, `PolicyResponseCompatTest` (the key), `NotificationChannelsTest`, `SecurityLowsBTest`.

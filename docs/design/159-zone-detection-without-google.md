# Design 159: Zone detection without Google's network location

Status: design note, **revision 2**, 2026-12-14, on branch `design-159` (from `main` 02096124b). Revision 1:
f2d9e69aa. Revision 2 takes the design QA of rev 1 (1H 4M 10L, all taken; §11). PLAN's inbox item "The moving series
checks without Google's network location", approved by the owner 2026-12-14 ("Ja den må vi legge inn ja, jeg trodde
det var slik det funket allerede"; for the server rule, after the spoofing question: "ok, do it"; for the round: "Da
legger du inn alle fiksene på location da som vi har diskutert").

Marks: **[code]** this repo at 02096124b; **[log]** the owner's logcat and server rows of 2026-12-14 (PLAN's entry and
the coordinator's reading of the logcat); **[aosp]** platform behaviour from memory, not re-read; **[assumed]** not
checked. Each [aosp]/[assumed] that matters is an emulator row in §8.

## 0. Verdict

Buildable, no wire change, no migration, no contract or policy change. Four parts, one round:

1. **Launcher: the moving series asks the Wi-Fi places when Google's network location is off.** A series check
   with the `network` provider off runs `WifiPlaces.attempt` (own routers, the Apple Wi-Fi and cell lookups when
   online, GPS beside them) instead of the fused balanced fix, which answers nothing there.
   - Its fix goes through today's `checkVerdict` -> keep / promote / enqueue / sync / confirm tail.
   - One places slot (a `Mutex`) keeps the attempts and the teaching fix from overlapping; the series never waits for
     it.
   - Budget and timing are today's. The wake lock grows to 75 s, the attempt is bounded at 70 s.
   - With the `network` provider on, the fix source is today's.
2. **Launcher: a check sends a fix only when it can still finish a crossing the server may be waiting on.** A small
   per-zone record of the sure fixes already sent lets a check send a fix the server can use. Today such a fix waits
   for the heartbeat when the reported fix was unsure. It is sent at most once per zone per series (`NEWS`, D6).
3. **Launcher: a check's "on the move" is measured from the last fresh fix**, not only from the reported fix (D8).
   Mid-ride the gate stays `MOVED`.
4. **Server: a fix confirmed by the zone's own router can confirm an arrival that GPS started** (design 131's
   Wi-Fi-alone rule, extended). Such a fix (`fix_check = link`) whose centre lies inside a zone with a confirmed
   network counts as inside **that** zone whatever its accuracy, but only to confirm a pending inside that a `gps` fix
   started 1-10 min (`CONFIRM_GAP`..`WIFI_CONFIRM_WITHIN`) earlier. It never starts an arrival and never drops a
   pending outside. The stored fix doesn't name its zone, so the zone is worked out on the server (D11).

The "Series check: no fix" line is already on `main` (1165d8780, 3c8954ae5) and stays for the fused path.

The missing "left" push (§5): both events of the return are Home's (zone 4), and the same parent got the arrival push.
Left are that parent's **Drar** switch for Home (`zone_alerts.leave = 0`) or a failed or expired delivery.

Size: launcher **M-** (rev 1: S-M; the record and the slot), server **S**. Emulator rows on 14 and 16 (§8).

## 1. What the code and the ride say

- **The series' check [code]** (`ZoneSeries.check`): `LocateCommands.seriesFix` is
  `getCurrentLocation(FUSED_PROVIDER, QUALITY_BALANCED_POWER_ACCURACY, 15 s)`, with no GPS and no scan. With Google
  Location Accuracy off (`dumpsys location`: network `enabled=false allowed=false` [log]), fused at balanced power has
  no Wi-Fi or cell source, so it returns `null` and the check returns before any bookkeeping. Design 145 D9b's
  trigger-only branch (`seriesTriggerOnly`) assumed fused might still answer through GPS. On the Jelly it never did:
  16 checks of the 14:30 series [log] reached neither "Series check: ..." line.
- **The first trip [log]** (local time, UTC+1):
  - Motion fired at 14:30:30 and the series started, but no check got a fix.
  - The fence's exit came at 14:38:33, after the teaching fix at 14:38:26 (a `gpsTry`, design 125 D11, 2 min after
    the last fire), whose GPS fed the platform fence [aosp].
  - Only one outside fix reached the server before the 14:50 return, so no pair and no event: that trip raised
    nothing.
- **The second trip and the return [log, server rows UTC]:**
  - Home's (zone 4) fence exit at 15:08:01 local and the `gps` ±29 fix 6 s later (14:08:07 UTC). Its pair came at
    14:10:07 (`gps` ±22), so `zone_left` happened at 14:08:07; all three fixes were delivered at 14:16:11 when Wi-Fi
    came back.
  - Zone 4's fence entering at 15:15:27 and the crossing's `gps` ±22 at 14:15:31 UTC, surely inside, so a pending
    inside.
  - The confirm at 14:17:31 UTC was `vibb_apple` ±100 `link`. Its centre was inside (the phone's confirmed-link rule
    demands `d <= r`), but `d + a > r`, so the server read it as unsure.
  - Nothing else confirmed until the heartbeat's `vibb_wifi` ±60 `link` at 14:47:31, so `zone_arrived` was created at
    14:47:46, 30 min late.

  The series the crossing started got nothing again. Even with a sure fix, `checkVerdict` would have kept it for the
  heartbeat: the unsure 14:17:31 reads "inside" by its plain distance.
- **The server [code]** stores `fix_check` (`gnss`|`link`) on a Wi-Fi fix and nothing else: the zone the link
  belongs to is never sent or stored. `step` reads an unsure fix as "move the cursor, nothing else".
- **Who runs the places today [code]:** `WifiPlaces.attempt` has one caller, `LocateCommands.freshOrLastKnown`
  (`LocateCommands.kt:243`), only inside the sync, under its mutex. The teaching fix is a `gpsTry` with its own scan,
  from an alarm. It checks `ownTeaching.get() > 0` (`WifiPlaces.kt:1962`) but increments only after `open()` (:1964),
  so it can race. An attempt only increments the count (:1489) and never waits. A second attempt would share:
  - the scans and `gpsTry`'s re-scan (:1450);
  - the Apple asks and their waits;
  - `readings` and `lastLearned` (:228-231);
  - `KEY_LAST_GPS_TRY`, `GpsVs`, and the table's saves.

  A throttle-refused scan can make a heartbeat inconclusive and withhold it (`StillPlan.kt:126`). So a series attempt
  needs real exclusion (D3), not the count.

## 2. Decisions

### The launcher: the fix

- **D1 - The source by provider.** At each check `ZoneSeries.check` reads `WifiPlaces.networkOff(lm)`:
  - **on:** `LocateCommands.seriesFix`, today's source, with its "Series check: no fix" line;
  - **off:** the places attempt (D2). The fused fix is no longer asked at all.

  `seriesTriggerOnly` and design 145 D9b's branch go: with the network off no `fused` fix reaches the series any more
  (the provider flips only with the GLA setting). The tail after the fix (D4, D6, D8) is one for both sources. Every
  other caller is unchanged: the fences, the crossing's two fixes, the heartbeat, `locate`, the passive feed and the
  teaching fix (but D3's slot).
- **D2 - The attempt.** `WifiPlaces.attempt(context, lm, AttemptPath.HEARTBEAT, ask, accept = ZoneWatch::accept,
  slot = TRY)`, inside `withTimeoutOrNull(SERIES_ATTEMPT_MS = 70 s)` (a timeout is "no fix"). This is the path the
  heartbeat and a crossing's first fix use, so `attemptPlan` picks the plan with no change:
  - **TOGETHER** (scan and GPS together, the better kept by 145/146's keep) while `MOVED`, with no sensor, or with the
    daily refresh due;
  - **LEARNED_FIRST** (GPS only when the Wi-Fi gives nothing that stands alone) once the gate is
    `STILL`/`STILL_SINCE_TRY`.

  The Apple Wi-Fi and cell lookups run beside it only with internet (`appleAllowed`): offline nothing is asked and no
  wait is set, so the check uses own rows, the confirmed router fix and GPS.

  The `Ask`: `motion`, `movedAtElapsedMs` from `MotionGate.snapshot`; `lastFresh` (C9.3's cell rule) and `vouchFix`
  as the sync builds them; `vouched = null` and `stillVouch = null` (a series check never renews a still vouch; an
  Apple fix while `STILL` is withheld, as with no vouch today); `heartbeat = false`, `mayWithhold = false` (no second
  scan, never withheld - design 134 is the heartbeat's); `stillCeilingPassed = false`. After the attempt:
  `TrustedClock.readGnss`, and `saveLastActiveFetchAt` as `seriesFix` does. No permission grant and no Location
  switch, as today: the fences' registration granted them, and with Location off there is nothing to check.
- **D3 - One places slot** (M2). A small `PlacesSlot` (its own file, no Android imports, over a kotlinx `Mutex`) guards
  every own scan-and-GPS run:
  - **the sync's attempt** `enter()`s: it waits for a running series attempt or teaching fix (at most their bound:
    ~40 s, 70 s by the timeout). A parent's `locate` may wait that much longer, rarely.
  - **the series' attempt** `tryEnter()`s: if the slot is held, the check logs `Series check: busy` and does nothing
    more. It still counts against the budget (spent in `onAlarm`, as today). The running attempt's fix is reported by
    the sync or kept by the teaching fix, and its GPS feeds the fence.
  - **the teaching fix** `tryEnter()`s before `open()`. This replaces the racy `ownTeaching.get() > 0` check;
    `ownTeaching` stays for the passive feed's "ours" test.

  `exit()` is in a `finally`.
- **D4 - What becomes of the fix: today's tail, with freshness from the attempt.**
  - `fresh = freshOwnFix(location.time, requestedAt) && !ask.notFresh && !ask.renewed`, as the sync's
    (`MdmSyncWorker.kt:1072`). An unchecked Wi-Fi fix, a 2-min fallback, a cell fix or a renewal is not fresh.
  - **KEEP:** `keepFix` only when fresh, so the kept slot never holds a cell or unchecked fix for a `KEPT` beat to
    report past its own rules. When fresh, as today: `stampFreshFix`, `MotionGate.afterTry` and
    `MotionGate.afterFreshFix` (moving by D8); plus **`WifiPlaces.afterFreshFix(context, ask, fix, moving)`**, as the
    sync calls it - a series fix can now be the vouch, so design 134's print must follow it (it is never taken while
    moving).
  - **SIDE_CHANGED** (today's rule, unchanged: surely on another side than the reported fix's side, sure or by plain
    distance) **and newer than the reported fix** (`fix.timeMs > previous.timeMs`): today's `keepFix`, `markMoved`,
    `promoteKept`, `enqueue`, `SyncRunner.request("zone_check")`, `armConfirm` (the PRECISE confirm in 2 min, the
    CONFIRM path `GPS_FIRST`). Any fix the attempt returned may be sent: the attempt already decided it is reportable
    (cell rules, the router's veto, the jump gate).
  - **NEWS:** D6.

  Offline the report fails and the fix waits in the queue (`extra_locations`, at most 20) as today.
- **D5 - Cost, budget, timing** (L6).
  - **The budget stays:** 60 checks a local day, 20 a series, a 60-min series, 20 min cooldown after a series a
    motion fire started (a crossing starts one at once).
  - **Per check:** GPS at most `GPS_MS + SCAN_WAIT_MS` = 23 s (15 s, plus `gpsTry`'s re-scan when its first scan
    has no result paired with a teaching fix, `WifiPlaces.kt:1377, 1450`), none under LEARNED_FIRST when the Wi-Fi
    stands alone. The CPU is awake ~35 s, and each Apple ask leaves the modem awake a few seconds when on mobile data.
  - **Realistic worst case** (60 checks a day, all with GPS, several Apple asks): 40-70 mAh, 2-3.5 % of the Jelly's
    2000 mAh [assumed: GNSS plus the awake CPU 80-120 mA; a modem tail ~0.1 mAh per ask].
  - **A real ride is far less:** `nextCheckDelay` spaces the checks by the distance to the nearest edge (5 km away:
    one check per ~5.5 min). The Apple ask costs about a kilobyte of data per learned miss; its rows live for months,
    so a repeated route asks nothing new.
  - **Wake lock:** `CHECK_WAKELOCK_MS` 45 s -> **75 s**, over D2's 70 s bound (L10): scan 8 s, the Apple ask beside
    GPS up to 23 s, the cell ask's 20 s before the cell fix - ~40 s typical at the longest.
  - **Timing:** the next alarm is armed in the `finally`, after the attempt.

### The launcher: what is worth sending

- **D6 - NEWS: a fix that can finish a crossing the server may be waiting on** (H1, M1). Replaces rev 1's
  unsure-to-sure rule, which could send at every check.
  - **The record** (`SentSides`, pure in `ZonePlan.kt`; CE prefs `zone_watch` `sent_sides_v1`; per zone, keyed by its
    fingerprint - id, centre, radius - as the fences; a zone gone or changed drops its entry; cleared by `release`/
    `forget`). It holds:
    - `side`: the last sure side sent;
    - `since`: the first fix of that side's run;
    - `paired`: a sure fix on that side ≥ `CONFIRM_GAP` (60 s) after `since` was sent;
    - `gpsInsideAt`: the newest `gps` fix surely inside sent;
    - `atMs`: the newest fix fed.

    It is fed by every fix a report carries (location and extras, in time order, newer than `atMs`) in
    `ZoneWatch.afterReport`, taken or not: a fix not taken waits in the queue and the server judges it later.
  - **The side a fix gives the record and NEWS** (`sentSide`):
    - a coarse fix: none (its pair needs 10 min and it is never inside; today's SIDE_CHANGED handles a far one);
    - an unchecked Wi-Fi fix: outside when surely outside, else none;
    - a `link`-checked Wi-Fi fix unsure for a zone whose policy entry carries `networks`, centre inside: **inside only
      when `gpsInsideAt` lies 1-10 min before it** (the server's D11 exactly), else none;
    - everything else: `sureSide`.

    The record moves as the server would: a new side starts a run (`since`, `paired = false`); the same side ≥ 60 s
    after `since` sets `paired`.
  - **NEWS** when the check's fix is not SIDE_CHANGED and, for a zone not in the series' `newsSent`, `s =
    sentSide(fix)` is set and either:
    - `s != record.side` (it would start a pending: `armConfirm` follows), or
    - `s == record.side && !paired && fix.timeMs - since >= 60 s` (it would be the second: no confirm).

    The tail is SIDE_CHANGED's without `markMoved` (no side changed on the phone's knowledge), with `armConfirm` only
    in the first case. The zone goes into `CheckSeries.newsSent` (memory, with the series).
  - **The bound:** one NEWS per zone per series, and after it the record says paired or the confirm is on its way. So
    at most one extra report and one confirm (a GPS fix of ≤ 23 s) per zone per series, against none today. A confirm
    that comes back unsure gives no second NEWS in that series.
  - **Both providers** (Q1): the rule doesn't look at the source.
- **D7 - Logs** (`ZoneWatch`, no coordinates): `Series check: <verdict> places=<provider> fresh=yes|no` (verdict
  `KEEP|SIDE_CHANGED|NEWS`, `NEWS` with `pair=start|second`), `Series check: no fix places`, `Series check: busy`,
  `Series check: timeout`. The attempt logs its own lines under `WifiPlaces` as for the heartbeat.
- **D8 - On the move, from the last fresh fix** (M4). Today `lastFresh` is the reported fix only while it is the last
  fresh one. Once a series fix is stamped fresh it isn't, so `lastFresh` is `null`, and `fixMoving` says "not moving"
  for every fix without a speed (any Wi-Fi or Apple fix). The gate then turned `STILL` mid-ride, later checks went
  LEARNED_FIRST, and `afterFreshFix` could take a print.

  The check now passes `previousFresh` (`ZoneWatch.lastFreshFix`, already read before the stamp) to
  `fixMoving(.., previousFresh, CHECK_MAX_DELAY_MS)`: further than 200 m + both accuracies within 30 min is on the
  move. Both sources (with the network on the same gap exists for a fused fix without a speed).

  So mid-ride the gate stays `MOVED`: TOGETHER, no `STILL`, no print. A fresh fix at rest still clears it as today.
- **D9 - What a fresh series fix does elsewhere.** It is the last fresh fix (`stampFreshFix`), as a fused one is with
  the network on. Design 134's print is judged and retaken at it (`afterFreshFix`, never while moving by D8). D7's
  contradiction is not checked (the series runs after a fire; as today). A series GPS fix teaches under the usual
  bars (speed ≤ 3 m/s: at a stop, not on the road).

### The server

- **D10 - The start guard is GPS** (L1). `State.pending_gps` (not a column, reset with `pending_class`) is true when
  the pending side's fix was a `gps` fix:
  - in the run, from the fix (`Fix.gps`: provider `gps`);
  - from storage, when some row at the pending time (the rows `evaluate_stored` already reads,
    `zones.rs:1013-1022`) has provider `gps`.

  No row (retention), or no `gps` row, is false, so rule 2 doesn't apply (safe, L4). `fused`, a GLA `network` fix
  and a `gnss`-checked Wi-Fi fix don't count: the owner's condition was a GPS start.
- **D11 - Rule 2: a link fix confirms a GPS-started arrival.** In `zones::step`, before `fix_side`'s unsure return,
  the rule applies when all of these hold:
  - `Fix.link` (`fix_check = 'link'`, read in `fix_of_row`);
  - `fix_side` is `None`;
  - the centre is inside (`mm(d) <= r`, the phone's confirmed-link rule);
  - the zone has at least one unblocked confirmed network (`State.confirmed_wifi`, not a column: `evaluate_stored`
    reads `SELECT DISTINCT zone_id FROM zone_networks WHERE blocked_at IS NULL` for the phone's links).

  When they hold, the fix may only **confirm**: a pending inside with `pending_gps`, `state.side != Inside`, and
  `CONFIRM_GAP <= fix.at - since <= WIFI_CONFIRM_WITHIN` → the crossing at the pending fix's time. Otherwise nothing
  happens: it never starts a pending side, never drops one and never seeds. A sure link fix stays a fine fix, as today.
  - **The zone, without trusting the phone more:** the stored fix doesn't know its zone, and stays that way. A
    confirmed link is reported only for a zone holding the fix's centre (`d <= r`). A learned link needs the fix
    surely inside, so it is already a sure fine fix. So "a confirmed zone whose circle holds the centre" always
    includes the true zone.
  - **Overlapping zones (L3):** where two confirmed zones overlap at the centre, the rule can also confirm the other
    one, but only an arrival GPS saw surely inside that zone 1-10 min earlier.
  - **Router fixes placed at the zone's centre (L3)** (`RouterPlace.ZONE`, accuracy ≥ the radius, `ZoneLinks.kt:413-416`):
    accepted. The server could tell them only by coordinates equal to a centre, which is fragile. They are safe under
    the GPS guard, and the phone's continuity gate already requires the last known fix inside that zone.
  - **Trust:** rule 2 adds no path for a link fix to start an arrival (L2). Today a sure link fix already starts one,
    as a fine fix.
- **D12 - Unchanged:** the Wi-Fi-alone rule (design 131, still `pending_class == Fine`), the coarse rule, the seed,
  "Here now" (a link fix was already fine there), `NEWS_FOR`, the events and their words, the policy, the contracts,
  the migrations.

## 3. The owner's ride with the fixes

- **The first trip (14:30-14:50):** the first check at ~14:33:30 runs TOGETHER. Its GPS fix, or a learned fix
  surely outside, is SIDE_CHANGED and queued offline, with the GPS confirm at ~14:35:30 - a pair [assumed: GPS within
  15 s on the road, the ephemeris warm]. The return at 14:50 gets the crossing's GPS and its confirm or a NEWS, so the
  trip gives a `zone_left` and a `zone_arrived`. Each is pushed when its report reaches the server within 30 min of
  its confirm (`NEWS_FOR`); at home on Wi-Fi the arrival is.
- **The second trip:** unchanged up to the return. At 14:17:31 UTC the link fix (±100, centre inside, Home has a
  confirmed network, 2 min after the `gps` 14:15:31 start) confirms by D11 at its intake at 14:17:41 UTC, and the
  push goes: 15:17:41 local instead of 15:47:46.
- **Had the confirm been an unsure GPS fix:** the record says inside since 14:15:31, not paired. So the series'
  check at ~15:18:30 (a link fix 1-10 min after a sent `gps` inside, or a sure GPS fix) is NEWS `pair=second`, sent,
  and confirms.

## 4. Spoofing (the owner's condition)

Rule 2 trusts a link fix only to confirm. Faking one needs:

- **a clone** of Home's router: the same name and password (PSK/SAE; open and OWE never link) and a BSSID whose
  first five octets (or MLD) match;
- **the neighbours' veto passed** (`restWithout`): the fix recomputed without the router must have its centre inside;
  with nothing else placed only a confirmation stands, and not when the router's own rows have moved;
- **the cell veto passed** (`cellAway`);
- **for the router-only fix, the continuity gate**: the last known fix inside the zone;
- **on the server, a `gps` fix surely inside that zone 1-10 min before.** At that point the arrival is true: the
  event's time is the GPS fix's.

The worst case is "arrived at Home 15:15" told a few minutes after the kid had walked on, which was true at 15:15.
A spoofed router can't start an arrival through rule 2. It never starts a pending side, and the pending must be a
`gps` fix's.

## 5. The missing "left" push (M3)

**What the code does [code]:**

- `zone_left` for Home (zone 4) happened 14:08:07 UTC and was confirmed by 14:10:07. The three fixes arrived at
  14:16:11, when Wi-Fi came back.
- `event_of` compared the confirm with the intake: 6 min < `NEWS_FOR` (30 min) → `Push::Now` →
  `parent_events::raise` → `push::queue`.
- `push::queue` writes one delivery per subscription that is `active` in its account's current epoch, whose parent
  isn't removed, has `push_zones` on (Notify me about › "Zones: arrived and left"), and has no `zone_alerts` row for
  the event's link (`params.zone_id`) with `leave = 0`.
- `send_due` folds more than three due normal pushes for one subscription. At 14:16:11 the intake raised one event,
  so a fold is unlikely.
- The tag is per event (`e<id>`), so the later arrival didn't replace it.

**What that leaves:** the arrival push for the same zone came to the same parent, so the subscription is active and
`push_zones` is on (one switch for both directions). Left:

1. that parent's **Drar** switch for Home (Locate › Home, "Kommer"/"Drar"; `zone_alerts.leave = 0` for that link);
2. a delivery that failed or expired (TTL 1 h, the push service).

**To check (read-only, on the server's database, before retention takes the zone events after 7 days):**

```sql
-- the day's zone events with their link
SELECT id, kind, happened_at, created_at, json_extract(params, '$.zone_id') AS link
  FROM parent_events WHERE kind IN ('zone_left', 'zone_arrived') AND created_at LIKE '2026-12-14%' ORDER BY id;
-- the "left" event's deliveries: none = a switch; else status/reason
SELECT id, subscription_id, status, reason, http_status, created_at, accepted_at, receipt_at
  FROM push_deliveries WHERE event_id = <the zone_left id>;
-- the per-zone switches for Home's link
SELECT * FROM zone_alerts WHERE device_zone_id = <link>;
```

How to read the deliveries:

- no delivery for the parent who got the arrival → the Drar switch;
- `failed`/`expired` → the push service;
- `accepted_at` set but no `receipt_at` → the push service took it and the phone's browser never ran the worker.

## 6. Android 14-17

- **The series' attempt runs from an alarm, as the teaching fix's `gpsTry` already does** [code, log]: an exact
  while-idle alarm, the anchor's foreground-service importance, `requestLocationUpdates(gps)` with the self-granted
  background location, `getConnectionInfo()` with design 134 D25's callback fallback, and `requestCellInfoUpdate`.
  All of it is at or under minSdk 34: no new `SDK_INT` gate. The Jelly (16) ran this kind of run at 14:38:26 [log].
- **The scan throttle (L9)** [aosp]: 4 `startScan` per 2 min at foreground-service importance on 14-17. A crossing's
  first fix, its confirm, the teaching fix, a series check and `gpsTry`'s re-scans can reach 5 within 2 min. A refused
  scan reads the cached results (`WifiPlaces.kt:597-632`). The cost is a teach lost or a fix that is not fresh, never
  an error. D3's slot serializes the runs but doesn't spread their scans.
- **14:** `canScheduleExactAlarms` false falls back to `setAndAllowWhileIdle` (unchanged).
- **15/16:** nothing new for these calls [assumed].
- **17:** the BSSID read is design 125 L3 / 134 D25's callback, unchanged.
- **Doze:** the alarm is while-idle on the power-save allowlist (design 19b) and the 75 s wake lock covers the 70 s
  bound. GNSS from the allowlisted app in Doze works on the Jelly [log: the 14:38:26 teach mid-ride].
- **The server:** none.

## 7. Files and sizes

**Launcher (M-):**

- `zones/ZoneSeries.kt`: D1's choice; the attempt call (D2) through the slot (D3) with its timeout; one tail (D4: the
  `fresh` rule, keep only when fresh on KEEP, `WifiPlaces.afterFreshFix`, the newer-than rule; NEWS's send);
  `fixMoving` from `previousFresh` (D8); `CHECK_WAKELOCK_MS` 75 s; D7's lines; the D9b branch goes.
- `zones/ZonePlan.kt`: `SentSides` and `sentSide`/`sentAfter` (D6); `checkVerdict` gains NEWS (its SIDE_CHANGED rule
  unchanged, plus the newer-than rule); `CheckSeries.newsSent`; `seriesTriggerOnly` goes; a pure
  `seriesKeeps(verdict, fresh)` for D4.
- `zones/ZoneWatch.kt`: the record's store, fed in `afterReport`, cleared in `release`/`forget`.
- `places/PlacesSlot.kt` (new, GPL): `enter`/`tryEnter`/`exit` over a `Mutex`.
- `places/WifiPlaces.kt`: `attempt(.., slot)` and the teaching fix through it.
- Tests:
  - `ZonePlanTest`: `sentSide` (coarse none, unchecked inside none, link inside only 1-10 min after a sent `gps`
    inside); `SentSides` fed in order (a run, paired at 60 s, a side change, an older fix skipped); NEWS (start with a
    confirm, second without, once per zone per series, never when paired, never twice after an unsure confirm);
    SIDE_CHANGED's newer-than rule; `seriesKeeps`; `fixMoving` from the last fresh fix for a speedless Wi-Fi fix.
    The `seriesTriggerOnly` rows go. The glue scan's `ZoneSeries` rows (3c8954ae5) follow the one tail; add the slot's
    `tryEnter`, the timeout and `afterFreshFix`.
  - `PlacesSlotTest` (JVM, `runBlocking`; L8): a `tryEnter` while held is busy, `enter` waits for `exit`, `exit` in a
    `finally` after a throw frees it.
- Notes: `docs/notes/launcher/zones-and-power.md` ("The series with the network provider off" rewritten, the series'
  paragraph, NEWS), `wifi-places.md` (the attempt's callers and the slot; 145's D9b line), `docs/testing/emulator.md`
  (§8's rows).

**Server (S):**

- `src/zones.rs`: `Fix.link`, `Fix.gps`; `State.confirmed_wifi`, `State.pending_gps`; `step`'s D11 branch;
  `pending_gps` from the rows; `evaluate_stored` reads the confirmed links. Every `Fix { .. }` literal in the tests
  gains the two fields.
- Tests:
  - `zones::tests`:
    - confirms at 2 min; not at 30 s or at 11 min;
    - not after a link-started pending, and not across two reports with link then link;
    - not after a `fused` or a `gnss`-checked start; not with no row at the pending time (L4);
    - not without a confirmed network, nor with only a blocked one;
    - not with the centre outside;
    - two overlapping confirmed zones: each confirms only its own GPS-started pending;
    - never starts a pending; with the pending side outside, a link fix inside changes nothing;
    - a sure link fix unchanged.
  - `tests::zone_watch`: the owner's return as reports, gps 14:15:31 then link ±100 14:17:31 → `zone_arrived` at the
    second report, pushed.
- Notes: `docs/notes/server/zones.md` ("A Wi-Fi fix's check").

## 8. Tests and emulator rows

**Unit (lean):** §7's rows. No new contract test: no wire changes.

**Emulator** (Android 14 and 16 only; the owner's OK first, timeboxed, the gate recipe; the debug launcher with
`PlacesDebugReceiver`, §6bn/§6bs's setup in `emulator-runs-archive.md`; the network provider off as there):

- **E1 - a check gets a fix.** A zone around the emulator's position, a learned place there, `--es motion fire`:
  the check at ~3 min logs `Series check: KEEP places=... fresh=yes`. Then a geo fix 1 km outside and a fire: the
  next check logs `SIDE_CHANGED places=gps`, a `zone_check` report carries it, and the `zone_confirm` comes 2 min
  later.
- **E2 - offline.** The same with the network blocked (cgroup): no `apple asked=` line, and the check uses GPS and
  own rows. The report fails and the fix waits; with the network back it arrives as `extra_locations` and the PWA
  shows the departure.
- **E3 - rule 2 and NEWS end to end.** A confirmed network on Home (§6bn's made-up connection, Bekreft).
  - A geo fix surely inside, then 2 min later a link-checked Wi-Fi fix ±100 with its centre inside: the arrival is
    created at that report (the inbox, the push).
  - With no confirmed network: no arrival until a sure fix.
  - With an unsure confirm instead: the next check logs `NEWS pair=second` once, and the next after it `KEEP`.
- **E4 - busy and the provider on.** A series check landing while a sync's attempt runs logs `Series check: busy`
  and starts no GPS of its own. With the network provider on, the series takes the fused fix (no `WifiPlaces` attempt
  lines).

## 9. Question to the owner

- **Q1 - NEWS (D6) also with Google's location on?** The rule doesn't look at the source. With GLA on, a fused check
  can be NEWS when the record shows a crossing the server may be waiting on: the reported fix was unsure, or only one
  sure fix of the new side was sent. The cost is bounded per zone and series:
  - **at most** one extra report and one GPS confirm (≤ 23 s, ~0.5 mAh) per zone per series, and none once the
    record says paired;
  - **worst day** [assumed: 1-2 zones near the day's trips, 4-8 series]: about 8-16 extra reports and as many
    confirms (~8 mAh, under 0.5 %);
  - **typical day:** 0-2 - only when a reported fix straddled an edge or a confirm came back unsure.

  Today those arrivals wait for the heartbeat (up to 30 min). **Recommendation: yes, on both.** If no, NEWS is gated
  by `networkOff`.

## 10. Not chosen

- **The series through the sync** (a `FreshKind` the sync takes): every check would be a report (design 64 Q-1 keeps
  the trail at the interval), and offline each would run the sync's failing network calls.
- **A GPS-only series check:** loses the own and Apple Wi-Fi fixes indoors and 145/146's keep.
- **LEARNED_FIRST for every check:** cheaper, but weakest exactly at the zone's edge, where a ±80 m Wi-Fi fix
  straddles the boundary and GPS settles it. `attemptPlan` already switches to it once the phone is at rest.
- **Rev 1's unsure-to-sure send:** could send at every check near an edge (H1). The record's NEWS sends once.
- **The report naming the linked zone** (a `check_zone` beside `check`): a contract and column change, and a
  phone-sent id the server would take on trust, to settle only overlapping confirmed zones, where the GPS start
  already guards (D11).
- **A second confirm alarm when the confirm is unsure:** NEWS does this through the series already running, and rule
  2 covers the indoor case at the router.
- **The sync's attempt skipping when busy:** the sync's fix is the one the report needs, so it waits; the series can
  skip because its next check comes anyway.

## 11. Design QA of rev 1 (2026-12-14, on f2d9e69aa: 1H 4M 10L, all taken)

| # | Finding | Taken in rev 2 |
|---|---|---|
| H1 | Rev 1's D6 sends at every check after an unsure reported fix (+ a GPS confirm each) | D6 rewritten: the `SentSides` record, NEWS only while the server may be waiting, once per zone per series; Q1 requoted with numbers |
| M1 | D6's link-inside rule broader than server rule 2 | `sentSide`: a link fix is inside only 1-10 min after a sent `gps` fix inside (D6) |
| M2 | Two attempts can overlap (shared scans, Apple waits, `readings`, the withheld beat); the teaching fix's check is racy | D3: one `PlacesSlot` - the sync waits, the series and the teaching fix skip; §1 corrected (the teaching fix is a `gpsTry`, the attempt has one caller) |
| M3 | §5 wrong: the 14:08:07 `zone_left` is Home's; the 14:38 exit raised nothing | §1 and §5 rewritten: both events zone 4, Drar switch or a failed delivery left, a fold unlikely; §3: the first trip now gives left and arrived |
| M4 | `fixMoving` sees no ride after a series fix is stamped | D8: measured from `previousFresh`; D9 claims "no print while moving" only with it |
| L1 | The start guard must be real GPS | D10: `pending_gps` from the rows at the pending time; D11, §4 |
| L2 | §4's wording on starting an arrival | D11 "Trust", §4: rule 2 adds no path to start one |
| L3 | Overlapping zones, centre-placed router fixes | D11: reworded; router fixes at the centre accepted, with why |
| L4 | Empty `pending_link` case | D10: no row = no rule 2; a test |
| L5 | More server tests; `Fix` literals | §7's list |
| L6 | D5's cost too low | D5: 23 s GPS, ~35 s CPU, modem tails; 40-70 mAh worst case |
| L7 | `fresh` without `!ask.renewed`; SIDE_CHANGED on an older fix | D4 |
| L8 | The busy test can't be a pure unit test | `PlacesSlot` in its own file, `PlacesSlotTest` on the JVM |
| L9 | The scan throttle | §6 |
| L10 | The attempt can outlast the wake lock | D2's 70 s timeout under D5's 75 s wake lock |

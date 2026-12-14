# Design 159: Zone detection without Google's network location

Status: **revision 4**, 2026-12-14: the owner answered §9 ("Enig i dine to anbefalinger": Q1 yes, Q2 yes) and the
build is on branch `build-159`. Revision 3, on branch `design-159` (from `main` 02096124b). Revision 1:
f2d9e69aa. Revision 2 (c116f8ba9, §5 corrected in e02b49504) took the design QA of rev 1 (1H 4M 10L, all taken; §11).
Revision 3 takes the design QA of rev 2 (0H 2M 9L, all taken; §12): the phone runs the server's own rule. PLAN's inbox item "The moving series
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
2. **Launcher: a check sends a fix when the server's own rule would act on it.** The phone keeps a mirror of the
   server's rule state per zone (`ZoneMirror`, a pure Kotlin port of `zones::step`), fed by every fix it sends.
   A check's fix that the mirror says would start or confirm a pending side is sent (`NEWS`, D6), at most once per
   zone per series. Today such a fix waits for the heartbeat when the reported fix was unsure.
3. **Launcher: a check's "on the move" is measured from the last fresh fix**, not only from the reported fix (D8).
   Mid-ride the gate stays `MOVED`.
4. **Server: a fix confirmed by the zone's own router can confirm an arrival that GPS started** (design 131's
   Wi-Fi-alone rule, extended). Such a fix (`fix_check = link`) whose centre lies inside a zone with a confirmed
   network counts as inside **that** zone whatever its accuracy, but only to confirm a pending inside that a `gps` fix
   started 1-10 min (`CONFIRM_GAP`..`WIFI_CONFIRM_WITHIN`) earlier (a `gnss`-checked Wi-Fi start counts as GPS: Q2
   answered yes). It never starts an arrival and never drops a
   pending outside. The stored fix doesn't name its zone, so the zone is worked out on the server (D11).

The "Series check: no fix" line is already on `main` (1165d8780, 3c8954ae5) and stays for the fused path.

The missing "left" push (§5): the deliveries show the push service took it at 15:16 local, the same way as the arrival
push. It was almost certainly delivered, but late: the fixes waited offline until the phone was home again. The cause
is the late intake, not the push path.

Size: launcher **M-** (rev 1: S-M; the mirror and the slot), server **S**. Emulator rows on 14 and 16 (§8).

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

- **D1 - The source by provider.** At each check `ZoneSeries.check` first reads `QuickControls.isLocationEnabled`.
  With Location off, `networkOff()` is true too, so the check stops there with `Series check: no fix places` (L-7).
  Otherwise it reads `WifiPlaces.networkOff(lm)`:
  - **on:** `LocateCommands.seriesFix`, today's source, with its "Series check: no fix" line;
  - **off:** the places attempt (D2), unless the heartbeat is due within 2 min (D3a). The fused fix is no longer
    asked at all.

  `seriesTriggerOnly` and design 145 D9b's branch go: with the network off no `fused` fix reaches the series any more
  (the provider flips only with the GLA setting). The tail after the fix (D4, D6, D8) is one for both sources. Every
  other caller is unchanged: the fences, the crossing's two fixes, the heartbeat, `locate`, the passive feed and the
  teaching fix (but D3's slot).
- **D2 - The attempt.** `WifiPlaces.attempt(context, lm, AttemptPath.HEARTBEAT, ask, accept = ZoneWatch::accept)`,
  inside the slot (D3: `ZoneSeries` takes it, so "busy" and "no fix" are told apart) and inside
  `withTimeoutOrNull(SERIES_ATTEMPT_MS = 70 s)` (a timeout is "no fix"). This is the path the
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
  `TrustedClock.readGnss`, and the fetch stamp as `seriesFix` does, through a `LocateCommands` helper
  (`stampSeriesFetch`) so `TrustedClockScanTest.knownReads` keeps its one `saveLastActiveFetchAt` site per caller
  (L-9). No permission grant and no Location
  switch, as today: the fences' registration granted them, and with Location off there is nothing to check.
- **D3 - One places slot** (M2, L-5). A small `PlacesSlot` (its own file, no Android imports, over a kotlinx `Mutex`)
  guards every own scan-and-GPS run. Its API is two calls, each with its own `try`/`finally`, so no caller holds the
  lock by hand:
  - `withSlot { }` (over `withLock`): **the sync's attempt**, bounded by `withTimeoutOrNull(75 s)`. It waits for a
    running series attempt or teaching fix (~40 s, 70 s by their timeout). On the timeout there is no attempt: the
    sync takes today's last-known path and logs `WifiPlaces: slot wait timed out`. A parent's `locate` may wait that
    much longer, rarely.
  - `tryWithSlot { }` (over `tryLock`, `null` when held): **the series' attempt**, taken in `ZoneSeries`. Busy logs
    `Series check: busy` and does nothing more. It still counts against the budget (spent in `onAlarm`, as today).
    The running attempt's fix is reported by the sync or kept by the teaching fix, and its GPS feeds the fence.
  - **the teaching fix** also uses `tryWithSlot`, before `open()`. This replaces the racy `ownTeaching.get() > 0`
    check; `ownTeaching` stays for the passive feed's "ours" test.
- **D3a - No series attempt just before the heartbeat** (L-6). A heartbeat `FIX` while `MOVED` whose scan is
  refused by the throttle, with no GPS fix, is **withheld** (`StillPlan.kt:118-123`). A series scan just before it
  spends that budget. So the places path skips a check when the heartbeat is due within 2 min (`lastBeatMs` + the
  served interval - now ≤ 120 s), logging `Series check: heartbeat due`. The heartbeat fixes in its place. Chosen over
  "no withhold on a refusal within 2 min of our own scan", which would change design 134's rule.
- **D4 - What becomes of the fix: today's tail, with freshness from the attempt.**
  - `fresh = freshOwnFix(location.time, requestedAt) && !ask.notFresh && !ask.renewed`, as the sync's
    (`MdmSyncWorker.kt:1075`). An unchecked Wi-Fi fix, a 2-min fallback, a cell fix or a renewal is not fresh.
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
  - **NEWS:** first KEEP's fresh bookkeeping when the fix is fresh (`keepFix`, `stampFreshFix`, `afterTry`,
    `MotionGate.afterFreshFix`, `WifiPlaces.afterFreshFix`; L-4), then D6's send.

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

- **D6 - NEWS: a fix the server's own rule would act on** (rev 1's H1/M1, rev 2's M-A). Rev 2's hand-made record
  diverged from the server's rule (a link fix measured from the newest GPS fix and able to start a run; the coarse
  gap, the Wi-Fi-alone confirm and a dropped pending missing). Rev 3 runs the server's rule itself.
  - **The mirror** (`ZoneMirror`, pure in `zones/ZoneMirror.kt`): a Kotlin port of `zones::step`, line for line:
    - the state per zone: `side`, `pending` (side, time, class `Coarse|WifiAlone|Fine`, `gps` - D10), the cursor
      (time);
    - the class by `FixClass.of(provider, check)` as the server's;
    - `sureSide`/`coarse_side` (already ported, `sureSide` and the coarse branch);
    - the Wi-Fi-alone confirm (design 131), the coarse 10-min gap, a sure fix on the zone's side dropping the pending
      side, D11's link confirm, with `confirmed_wifi` = the policy zone carries `networks` (the policy serves only
      unblocked rows);
    - the first side silent.

    Kept in CE prefs `zone_watch` `zone_mirror_v1`, per zone keyed by its fingerprint (id, centre, radius) as the
    fences; a zone gone or changed drops its entry, as the server's `start_over` forgets.
  - **The clock edges** (L-3). The server stores `received − age_ms` (`models.rs:2109-2111`), so its times can
    differ from the phone's by the report's travel. The mirror is pessimistic: a pair needs ≥ **70 s** (the server's
    60 + 10), the Wi-Fi-alone and link windows are **[70 s, 9 min 50 s]**, the coarse gap 10 min 10 s. A fix the
    server might count but the mirror doesn't leaves the mirror pending, so a later fix is still NEWS. An extra NEWS
    is the safe side; a missed one is the late arrival this design fixes.
  - **Fed by every fix a report carries** (location and extras, in time order) in `ZoneWatch.afterReport`, taken or
    not: a fix not taken waits in the queue and the server judges it later. The cursor skips what is not newer, as
    the server's.
  - **Cleared** (L-1) wherever a non-empty queue is: `ZoneWatch.clearQueue` (Location Off and no zones,
    `MdmSyncWorker.kt:378`), `queueAfterReport`'s `locationOff` branch, `clearCachedFix`, `release` and `forget`. An
    empty mirror reads every fix, like the server's unknown side. The queue's overflow (`takeLast(20)`) is left as it
    is: the mirror then holds a fix the server never gets, and the worst case is one missed NEWS.
  - **NEWS** when the check's fix is not SIDE_CHANGED, is newer than the mirror's cursor (L-2), and, for a zone not
    in the series' `newsSent`, `step` on a copy of that zone's mirror would:
    - **start** a pending side (`pair=start`; `armConfirm` follows), or
    - **confirm** one (`pair=second`; no confirm needed).

    A fix that would only drop a pending side, or change nothing, is not NEWS. The tail is SIDE_CHANGED's without
    `markMoved`. The zone goes into `CheckSeries.newsSent` (memory, with the series); the mirror itself moves only when
    the report carries the fix.
  - **The bound:** one NEWS per zone per series, and after it the mirror is confirmed or the confirm is on its way. So
    at most one extra report and one confirm (a GPS fix of ≤ 23 s) per zone per series, against none today.
  - **Both providers** (Q1): the rule doesn't look at the source.
- **D7 - Logs** (`ZoneWatch`, no coordinates): `Series check: <verdict> places=<provider> fresh=yes|no` (verdict
  `KEEP|SIDE_CHANGED|NEWS`, `NEWS` with `pair=start|second`), `Series check: no fix places`, `Series check: busy`,
  `Series check: heartbeat due`, `Series check: timeout`; `WifiPlaces: slot wait timed out`. The attempt logs its own lines under `WifiPlaces` as for the heartbeat.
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

- **D10 - The start guard is GPS** (L1, L-8, Q2). `State.pending_gps` (not a column, reset with `pending_class`)
  says the pending side was started by a GPS-backed fix. One predicate, `zones::gps_start(provider, check)`, decides
  what counts; the phone's mirror has its twin `gpsStart`. The owner's answer to Q2 picks its body:
  - **Q2 yes (recommended):** provider `gps`, **or** `fix_check = 'gnss'` (a Wi-Fi fix that a `gps` fix of ≤ 50 m
    within 2 min agreed with, `wifi-places.md` "The check");
  - **Q2 no:** provider `gps` only.

  It is read two ways:
  - in the run, from the fix (`Fix.gps_start`, set in `fix_of_row` by the predicate);
  - from storage, true only when **every** fine row at the pending time qualifies (L-8). Those rows are the ones
    `evaluate_stored` already reads (`zones.rs:1013-1022`).

  No fine row (retention) is false, so rule 2 doesn't apply (safe, L4). `fused` and a GLA `network` fix never count;
  a `link`-checked fix never does.
- **D11 - Rule 2: a link fix confirms a GPS-started arrival.** In `zones::step`, before `fix_side`'s unsure return,
  the rule applies when all of these hold:
  - `Fix.link` (`fix_check = 'link'`, read in `fix_of_row`);
  - `fix_side` is `None`;
  - the centre is inside (`mm(d) <= r`, the phone's confirmed-link rule);
  - the zone has at least one unblocked confirmed network (`State.confirmed_wifi`, not a column: `evaluate_stored`
    reads `SELECT DISTINCT zone_id FROM zone_networks WHERE blocked_at IS NULL` for the phone's links).

  When they hold, the fix may only **confirm**: a pending inside with `pending_gps` (D10), `state.side != Inside`, and
  `CONFIRM_GAP <= fix.at - since <= WIFI_CONFIRM_WITHIN` → the crossing at the pending fix's time. Otherwise nothing
  happens: it never starts a pending side, never drops one and never seeds. A sure link fix stays a fine fix, as today.
  - **The zone, without trusting the phone more:** the stored fix doesn't know its zone, and stays that way. A
    confirmed link is reported only for a zone holding the fix's centre (`d <= r`). A learned link needs the fix
    surely inside, so it is already a sure fine fix. So "a confirmed zone whose circle holds the centre" always
    includes the true zone.
  - **Overlapping zones (L3):** where two confirmed zones overlap at the centre, the rule can also confirm the other
    one, but only an arrival a GPS-backed fix (D10) saw surely inside that zone 1-10 min earlier.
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
- **Had the confirm been an unsure GPS fix:** the mirror holds a pending inside from the `gps` 14:15:31. So the
  series' check at ~15:18:30 (a link fix inside the [70 s, 9 min 50 s] window, or a sure GPS fix) would confirm it in
  the mirror: NEWS `pair=second`, sent, and the server confirms.

## 4. Spoofing (the owner's condition)

Rule 2 trusts a link fix only to confirm. Faking one needs:

- **a clone** of Home's router: the same name and password (PSK/SAE; open and OWE never link) and a BSSID whose
  first five octets (or MLD) match;
- **the neighbours' veto passed** (`restWithout`): the fix recomputed without the router must have its centre inside;
  with nothing else placed only a confirmation stands, and not when the router's own rows have moved;
- **the cell veto passed** (`cellAway`);
- **for the router-only fix, the continuity gate**: the last known fix inside the zone;
- **on the server, a GPS-backed fix (D10) surely inside that zone 1-10 min before.** At that point the arrival is true: the
  event's time is the GPS fix's.

The worst case is "arrived at Home 15:15" told a few minutes after the kid had walked on, which was true at 15:15.
A spoofed router can't start an arrival through rule 2. It never starts a pending side, and the pending must be a
GPS-backed fix's. Under Q2's "yes" that fix may be a Wi-Fi fix that a GPS fix of ≤ 50 m agreed with within 2 min:
GPS still saw the place, and a spoofer would have to move the satellites too.

## 5. The missing "left" push (M3; the owner's delivery query, 2026-12-14)

**What the code does [code]:**

- `zone_left` for Home (zone 4) happened 14:08:07 UTC and was confirmed by 14:10:07.
- The three fixes were queued offline and reached the server at 14:16:11 UTC, when Wi-Fi came back at home.
- `event_of` compared the confirm with the intake: 6 min < `NEWS_FOR` (30 min) → `Push::Now` → `push::queue`.

**What the deliveries say [log]:**

- event 368 (`zone_left`, created 14:16:11) → `accepted`, reason `declarative`, `accepted_at` 14:16:11;
- event 369 (`zone_arrived`, created 14:47:46) → `accepted`, `declarative`, `accepted_at` 14:47:46.
- `receipt_at` is NULL on both, as for every declarative Web Push: the push service shows it without the worker.
  The owner saw the arrival push, which went the same way.

**Conclusion:** the "left" push was almost certainly delivered, at 15:16 local. By then the phone was home again
(fence entering 15:15:27), because the fixes waited in the queue offline. So it looked like no "left" came, or it
came as stale news beside the return. The cause is the late intake, not the push path. A switch, a fold or an
expiry is ruled out by the deliveries.

The fix for a late intake on a phone without mobile data is outside this design; the push's own words carry the
departure's time ("left Home 15:08").

## 6. Android 14-17

- **The series' attempt runs from an alarm, as the teaching fix's `gpsTry` already does** [code, log]: an exact
  while-idle alarm, the anchor's foreground-service importance, `requestLocationUpdates(gps)` with the self-granted
  background location, `getConnectionInfo()` with design 134 D25's callback fallback, and `requestCellInfoUpdate`.
  All of it is at or under minSdk 34: no new `SDK_INT` gate. The Jelly (16) ran this kind of run at 14:38:26 [log].
- **The scan throttle (L9)** [aosp]: 4 `startScan` per 2 min at foreground-service importance on 14-17. A crossing's
  first fix, its confirm, the teaching fix, a series check and `gpsTry`'s re-scans can reach 5 within 2 min. A refused
  scan reads the cached results (`WifiPlaces.kt:597-632`). The cost is a teach lost or a fix that is not fresh, never
  an error. D3's slot serializes the runs but doesn't spread their scans. The one place a refusal costs more is a
  heartbeat `FIX` while `MOVED`, which is withheld (`StillPlan.kt:118-123`); D3a keeps the series' scans away from it.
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
- `zones/ZoneMirror.kt` (new, GPL, pure): the port of `zones::step` (D6), `gpsStart` (D10).
- `zones/ZonePlan.kt`: `checkVerdict` gains NEWS (its SIDE_CHANGED rule unchanged, plus the newer-than rule);
  `CheckSeries.newsSent`; `seriesTriggerOnly` goes; a pure `seriesKeeps(verdict, fresh)` for D4; `heartbeatSoon` for
  D3a.
- `zones/ZoneWatch.kt`: the mirror's store, fed in `afterReport`, cleared in `clearQueue`, `release` and `forget`
  (L-1); `queueAfterReport`'s `locationOff` branch and `LocateCommands.clearCachedFix` clear it too.
- `places/PlacesSlot.kt` (new, GPL): `withSlot`/`tryWithSlot` over a `Mutex`.
- `places/WifiPlaces.kt`: the sync's attempt in `withSlot` with its 75 s bound; the teaching fix in `tryWithSlot`.
- `server/LocateCommands.kt`: `stampSeriesFetch` (L-9).
- Tests:
  - `ZoneMirrorTest`: the server's `zones::tests` rows for `step` mirrored one for one, with D11's rule-2 rows (§7's
    server list) and the three rev 2 divergences as regressions:
    - (a) a `link`-checked start, `gps` inside 30 s later, then a link fix 3 min after the start: not paired;
    - (b) `gps`, `gps` 40 s later, link 10.5 min after the first: nothing;
    - (c) `gps` inside, sure outside a minute later, link 3 min after that: no run started.

    Plus the margins (a pair at 65 s is not confirmed in the mirror, at 70 s it is) and Q2's two bodies of
    `gpsStart`.
  - `ZonePlanTest`: NEWS (start with a confirm, second without, once per zone per series, never for a fix only
    dropping a pending side, never at or before the cursor); SIDE_CHANGED's newer-than rule; `seriesKeeps`;
    `heartbeatSoon`; `fixMoving` from the last fresh fix for a speedless Wi-Fi fix. The `seriesTriggerOnly` rows go.
    The glue regexes on `ZoneSeries` (`ZonePlanTest.kt:925-946`, `1038-1040`, `1122-1123`) follow the one tail and
    the `seriesFix`/places choice; add `tryWithSlot`, the timeout, NEWS's bookkeeping and `afterFreshFix` (L-9).
  - `TrustedClockScanTest.knownReads`: the fetch stamp goes through `stampSeriesFetch`, so its sites stay as they are
    (L-9).
  - `PlacesSlotTest` (JVM, `runBlocking`; L8, L-5): `tryWithSlot` while held returns `null`, `withSlot` waits for the
    holder, a throw inside either frees it.
- Notes: `docs/notes/launcher/zones-and-power.md` ("The series with the network provider off" rewritten, the series'
  paragraph, NEWS), `wifi-places.md` (the attempt's callers and the slot; 145's D9b line), `docs/testing/emulator.md`
  (§8's rows).

**Server (S):**

- `src/zones.rs`: `Fix.link`, `Fix.gps_start` (`gps_start`'s predicate, Q2); `State.confirmed_wifi`,
  `State.pending_gps`; `step`'s D11 branch; `pending_gps` from every fine row at the pending time; `evaluate_stored`
  reads the confirmed links. Every `Fix { .. }` literal in the tests
  gains the two fields.
- Tests:
  - `zones::tests`:
    - confirms at 2 min; not at 30 s or at 11 min;
    - not after a link-started pending, and not across two reports with link then link;
    - not after a `fused` start; a `gnss`-checked start by Q2's body (both bodies tested); not with no row at the
      pending time (L4); not when one of two fine rows at the pending time is `link` (L-8);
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
  - With Location off: `Series check: no fix places`; the heartbeat due in a minute: `Series check: heartbeat due`.
- **E4 - busy and the provider on.** A series check landing while a sync's attempt runs logs `Series check: busy`
  and starts no GPS of its own. With the network provider on, the series takes the fused fix (no `WifiPlaces` attempt
  lines).

## 9. Questions to the owner - answered 2026-12-14 ("Enig i dine to anbefalinger")

Both recommendations taken: **Q1 yes** (NEWS with Google's location on too, not gated by `networkOff`) and **Q2 yes**
(`zones::gps_start` and the phone's `gpsStart` = provider `gps` or `fix_check = 'gnss'`; from storage every fine row at
the pending time must qualify, L-8). The questions as asked:

- **Q1 - NEWS (D6) also with Google's location on?** The rule doesn't look at the source. With GLA on, a fused check
  can be NEWS when the mirror (the server's rule run on the phone) says it would start or confirm a pending side. The cost is bounded per zone and series:
  - **at most** one extra report and one GPS confirm (≤ 23 s, ~0.5 mAh) per zone per series, and none once the
    mirror is confirmed;
  - **worst day** [assumed: 1-2 zones near the day's trips, 4-8 series]: about 8-16 extra reports and as many
    confirms (~8 mAh, under 0.5 %);
  - **typical day:** 0-2 - only when a reported fix straddled an edge or a confirm came back unsure.

  Today those arrivals wait for the heartbeat (up to 30 min). **Recommendation: yes, on both.** If no, NEWS is gated
  by `networkOff`.
- **Q2 - Does a `gnss`-checked Wi-Fi fix count as a GPS start for rule 2?** A `gnss` check means a `gps` fix of
  ≤ 50 m within 2 min agreed with the Wi-Fi fix. At home a learned fix of ±10-20 m checked `gnss` often wins
  `keepBetter` over the GPS fix of ±22 m that checked it. The reported start is then the Wi-Fi fix, and with "GPS
  only" rule 2 stays off for exactly the arrivals it was made for.
  - **Recommendation: yes** - the check is GPS-backed by definition: the satellites saw the place within 2 min.
  - If no, `gps_start` is provider `gps` alone. Both bodies are designed and tested (D10); the build takes the
    answer.

## 10. Not chosen

- **The series through the sync** (a `FreshKind` the sync takes): every check would be a report (design 64 Q-1 keeps
  the trail at the interval), and offline each would run the sync's failing network calls.
- **A GPS-only series check:** loses the own and Apple Wi-Fi fixes indoors and 145/146's keep.
- **LEARNED_FIRST for every check:** cheaper, but weakest exactly at the zone's edge, where a ±80 m Wi-Fi fix
  straddles the boundary and GPS settles it. `attemptPlan` already switches to it once the phone is at rest.
- **Rev 1's unsure-to-sure send:** could send at every check near an edge (H1). NEWS sends once.
- **Rev 2's hand-made record** (`SentSides`): it diverged from the server's rule in three ways (rev 2's M-A). The port
  is about the same size and can't drift: its tests are the server's rows.
- **No withhold on a refusal near our own scan** (L-6's other branch): would change design 134's heartbeat rule for a
  series concern.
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
| H1 | Rev 1's D6 sends at every check after an unsure reported fix (+ a GPS confirm each) | D6 rewritten: the `SentSides` record, NEWS only while the server may be waiting, once per zone per series; Q1 requoted with numbers (rev 3: the record became the mirror, §12) |
| M1 | D6's link-inside rule broader than server rule 2 | `sentSide`: a link fix is inside only 1-10 min after a sent `gps` fix inside (D6; rev 3: the mirror runs rule 2 itself, §12) |
| M2 | Two attempts can overlap (shared scans, Apple waits, `readings`, the withheld beat); the teaching fix's check is racy | D3: one `PlacesSlot` - the sync waits, the series and the teaching fix skip; §1 corrected (the teaching fix is a `gpsTry`, the attempt has one caller) |
| M3 | §5 wrong: the 14:08:07 `zone_left` is Home's; the 14:38 exit raised nothing | §1 and §5 rewritten: both events zone 4; the owner's delivery query then showed both pushes accepted, so the cause is the late intake (the fixes queued offline); §3: the first trip now gives left and arrived |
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

## 12. Design QA of rev 2 (2026-12-14, on c116f8ba9: 0H 2M 9L, all taken)

| # | Finding | Taken in rev 3 |
|---|---|---|
| M-A | The phone's link rule still differs from rule 2 (three divergences) | D6: `ZoneMirror`, a pure port of `zones::step`; NEWS = the mirror would start or confirm; `ZoneMirrorTest` mirrors the server's rows, the three divergences as regressions |
| M-B | Should a `gnss`-checked Wi-Fi start count as GPS? | Q2 (recommended yes); D10's single predicate `gps_start`/`gpsStart` with both bodies designed and tested |
| L-1 | The record not cleared with the queue | D6 "Cleared": `clearQueue`, `queueAfterReport`'s `locationOff`, `clearCachedFix`, `release`, `forget` |
| L-2 | NEWS only after the server's cursor | D6: newer than the mirror's cursor |
| L-3 | Clock edges | D6: a pair at ≥ 70 s, windows [70 s, 9 min 50 s], coarse 10 min 10 s - pessimistic, so an extra NEWS |
| L-4 | NEWS skipped the fresh bookkeeping | D4: NEWS runs KEEP's fresh bookkeeping first |
| L-5 | `PlacesSlot`'s API and the sync's wait | D3: `withSlot`/`tryWithSlot`; the sync bounded at 75 s, then last-known, logged; the slot taken in `ZoneSeries` |
| L-6 | A throttle refusal withholds a moving heartbeat | D3a: no series attempt when the heartbeat is due within 2 min; §6 |
| L-7 | Location off reads as `networkOff` | D1: Location checked first |
| L-8 | `pending_gps` from "some row" | D10: every fine row at the pending time |
| L-9 | Test and cite fixes | §7: the glue regexes, `TrustedClockScanTest` through `stampSeriesFetch`; the cite is `MdmSyncWorker.kt:1075` |

## 13. After the emulator gate (2026-12-14/15, main cb8aaf580; `docs/testing/emulator.md` §6dh)

- **G1 - a settling NEWS spent the zone's NEWS** (Android 14, low-medium; fixed on `build-160`).
  - In one series the first check sent `NEWS pair=second` that only confirmed zone 1's first side. The mirror's side
    was unknown, so the server set it silently and raised no event. `ZoneSeries.check` still added the zone to
    `newsSent`.
  - Later in the series a real return left a pending inside (offline: the `zone_confirm` got nothing). The next check's
    sure inside fix logged `KEEP`, since the zone had had its NEWS. The arrival waited for a Locate, else the heartbeat
    (up to 30 min).
  - **Fix:** `newsOf` tells the two apart by the mirror's side. A pair on a known side raises an event; a pair on an
    unknown side (a start or a confirm) only settles it. Each kind is spent apart (`NewsSent`).
- **M1 of build-160's code QA - a start spent the confirm** (the same symptom). A check's sure inside fix started a
  pending inside: `NEWS pair=start`, the zone spent. The one-shot `zone_confirm` got no fix, and the next check's sure
  inside fix logged `KEEP`, its confirm blocked. **Fix:** the budget is per zone and per kind - one start, one confirm
  (`second`) and one settle a series, at most three NEWS a zone. It can't loop: a settled side is known, and a pending
  side starts and confirms once.
  - **The settling NEWS is still sent** (logged `settle`). The server raises no event for it, but it learns the side.
    Without that, a departure in the same series would only set the server's first side silently, with no event and no
    push. Tests: `ZonePlanTest`'s G1 row (the gate's sequence) and M1's row (a start, no confirm, then `second`).


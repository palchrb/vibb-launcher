# Design 159: Zone detection without Google's network location

Status: design note, revision 1, 2026-12-14, on branch `design-159` (from `main` 02096124b). PLAN's inbox item "The
moving series checks without Google's network location", approved by the owner 2026-12-14 ("Ja den må vi legge inn ja,
jeg trodde det var slik det funket allerede"; for the server rule, after the spoofing question: "ok, do it"; for the
round: "Da legger du inn alle fiksene på location da som vi har diskutert").

Marks: **[code]** this repo at 02096124b; **[log]** the owner's logcat and server rows of 2026-12-14 (PLAN's entry);
**[aosp]** platform behaviour from memory, not re-read; **[assumed]** not checked. Each [aosp]/[assumed] that matters
is an emulator row in §8.

## 0. Verdict

Buildable, no wire change, no migration, no contract or policy change. Three parts, one round:

1. **Launcher: the moving series asks the Wi-Fi places when Google's network location is off.** A series check
   with the `network` provider off runs `WifiPlaces.attempt` (own routers, the Apple Wi-Fi and cell lookups when
   online, GPS beside them) instead of the fused balanced fix, which answers nothing there. Its fix goes through
   today's `checkVerdict` -> keep / promote / enqueue / sync / confirm tail. The daily budget, the series' caps and
   the alarm timing stay as they are. The wake lock grows to 75 s. With the `network` provider on nothing changes.
2. **Launcher: a check reports a fix that gives the server new information.** `checkVerdict` sends a sure fix when
   the reported fix was unsure for that zone (today such a fix waits for the heartbeat), and it counts a fix confirmed
   by the zone's own router as inside, the way the server will (part 3). This is the retry for an unsure confirm.
3. **Server: a fix confirmed by the zone's own router can confirm an arrival that GPS started** (design 131's
   Wi-Fi-alone rule, extended). Such a fix (`fix_check = link`) whose centre lies inside a zone with a confirmed
   network counts as inside **that** zone whatever its accuracy, but only to confirm a pending inside that a
   non-link fine fix (GPS) started `CONFIRM_GAP`..`WIFI_CONFIRM_WITHIN` (1-10 min) earlier. It never starts an arrival
   and never drops a pending outside. The stored fix doesn't name its zone, so the zone is worked out on the server
   (D9).

The "Series check: no fix" line is already on `main` (1165d8780, 3c8954ae5) and stays for the fused path.

The missing "left" push: by the code a push was due (§5). Since the arrival push did come, the likeliest cause is
that parent's own **Drar** switch for that zone (`zone_alerts.leave = 0`). The other possibility is a fold into a
summary push. §5 lists what to check.

Size: launcher **S-M**, server **S**. Emulator rows on 14 and 16 (§8).

## 1. What the code and the ride say

- **The series' check [code]** (`ZoneSeries.check`): `LocateCommands.seriesFix` is
  `getCurrentLocation(FUSED_PROVIDER, QUALITY_BALANCED_POWER_ACCURACY, 15 s)`, with no GPS and no scan. With Google
  Location Accuracy off (`dumpsys location`: network `enabled=false allowed=false` [log]), fused at balanced power has
  no Wi-Fi or cell source, so it returns `null` and the check returns before any bookkeeping. Design 145 D9b's
  trigger-only branch (`seriesTriggerOnly`: a `fused` fix with the network off) assumed fused might still answer
  through GPS. On the Jelly it never did: 16 checks of the 14:30 series [log] reached neither "Series check: ..."
  line.
- **The departure [log]** (local time, UTC+1): motion fired at 14:30:30 and the series started ("first check in
  180 s"), but none of its checks got a fix. The crossing came at 14:38:33 ("Fence of zone 4 (entering=false...):
  CROSSING"), right after the teaching fix's attempt at 14:38:26 (design 125 D11, 2 min after the last fire). Its
  GPS fed the platform fence [aosp: the fence judges every fused fix, and fused passes GPS on]. So the departure was
  seen about 8 min late, and only because the kid stopped.
- **The return [log, server rows UTC]:**
  - fence entering at 15:15:27;
  - the crossing's first fix (the places attempt) `gps` ±22 at 14:15:31 UTC, surely inside, queued offline;
  - the confirm at 14:17:31 UTC was `vibb_apple` ±100 `link`. Its centre was inside (the phone's confirmed-link
    rule demands `d <= r`), but `d + a > r`, so the server read it as unsure;
  - nothing else confirmed until the heartbeat's `vibb_wifi` ±60 `link` at 14:47:31 → `zone_arrived` created
    14:47:46, 30 min late.

  The series started by the crossing ran on, but its checks again got nothing. And had they got a sure fix inside,
  `checkVerdict` would have kept it for the heartbeat anyway. The reported fix (the unsure 14:17:31) reads "inside"
  by its plain distance, so a sure inside fix looks like "the same side" (§2 D6).
- **The server [code]** stores `fix_check` (`gnss`|`link`) on a Wi-Fi fix and nothing else: the zone the link
  belongs to is never sent or stored. `step` reads an unsure fix as "move the cursor, nothing else".
- **The places attempt off the sync [code]:** the teaching fix (`WifiPlaces.onTeachAlarm`) already runs a scan and a
  GPS stream from an exact while-idle alarm, outside the sync, on the Jelly's Android 16. Overlap is handled with the
  `ownTeaching` count (the teaching fix skips while an attempt runs) and the stream spans (design 145 D7).

## 2. Decisions

### The launcher

- **D1 - The path by provider.** At each check `ZoneSeries.check` reads `WifiPlaces.networkOff(lm)`:
  - **on:** `LocateCommands.seriesFix`, exactly today's path, with its "Series check: no fix" line;
  - **off:** the places attempt (D2). The fused fix is no longer asked at all.

  `seriesTriggerOnly` and design 145 D9b's branch go: with the network off no `fused` fix reaches the series any
  more (the provider flips only with the GLA setting). Every other caller is unchanged: the fences, the crossing's
  two fixes, the heartbeat, `locate`, the passive feed and the teaching fix.
- **D2 - The attempt.** The check calls `WifiPlaces.attempt(context, lm, AttemptPath.HEARTBEAT, ask, accept =
  ZoneWatch::accept, onlyIfIdle = true)`. This is the path the heartbeat and a crossing's first fix use, so
  `attemptPlan` picks the plan with no change:
  - **TOGETHER** (scan and GPS 15 s together, the better kept by 145/146's keep) while `MOVED`, with no sensor, or
    with the daily refresh due;
  - **LEARNED_FIRST** (GPS only when the Wi-Fi gives nothing that stands alone) once a fresh fix at rest has made the
    gate `STILL`/`STILL_SINCE_TRY` mid-series.

  The Apple Wi-Fi and cell lookups run beside it as in every plan. They run only with internet (`appleAllowed`):
  offline nothing is asked and no wait is set, so the check uses own rows, the confirmed router fix and GPS.

  The `Ask`: `motion`, `movedAtElapsedMs` from `MotionGate.snapshot`; `lastFresh` (C9.3's cell rule) and `vouchFix`
  as the sync builds them; `vouched = null` and `stillVouch = null` (a series check never renews a still vouch; an
  Apple fix while `STILL` is withheld, as with no vouch today); `heartbeat = false`, `mayWithhold = false` (no second
  scan, never withheld - design 134 is the heartbeat's); `stillCeilingPassed = false`. The fix goes through the mock
  rule (`ZoneWatch.accept`), as every fix does. After the attempt: `TrustedClock.readGnss`, and
  `saveLastActiveFetchAt` as `seriesFix` does. No permission grant and no Location switch, as today: the fences'
  registration granted them, and with Location off there is nothing to check.
- **D3 - Never two attempts at once.** `onlyIfIdle` takes `ownTeaching` by `compareAndSet(0, 1)`. When another
  attempt or the teaching fix is running, the attempt returns `null` and sets `ask.busy`. The check is logged
  `Series check: busy` and does nothing more; it still counts against the budget (spent in `onAlarm`, as today). The
  running attempt's fix is reported by the sync or kept by the teaching fix, and its GPS feeds the fence. A sync
  attempt that starts during a series check overlaps it, as it may overlap the teaching fix today (the spans, the
  scan throttle's refusal reading the cache).
- **D4 - What becomes of the fix: today's tail, with freshness from the attempt.**
  - `fresh = freshOwnFix(location.time, requestedAt) && !ask.notFresh` (an unchecked Wi-Fi fix, a 2-min fallback or
    a cell fix is not fresh - design 125 M2, 131, 125b C9.4).
  - **KEEP:** `keepFix` only when fresh, so the kept slot never holds a cell or unchecked fix for a `KEPT` beat to
    report past its own rules. When fresh: `stampFreshFix`, `MotionGate.afterTry` (moving by `fixMoving`) and
    `MotionGate.afterFreshFix` as today, plus **`WifiPlaces.afterFreshFix(context, ask, fix, moving)`** as the sync
    calls it. A series fix can now be the vouch, so design 134's print must follow it (D8: the print taken or
    replaced).
  - **SIDE_CHANGED:** exactly today's: `keepFix`, `markMoved`, `promoteKept`, `enqueue`,
    `SyncRunner.request("zone_check")`, `armConfirm` (the PRECISE confirm in 2 min, the CONFIRM path `GPS_FIRST`). Any
    fix the attempt returned may be sent: the attempt already decided it is reportable (cell rules, the router's
    veto, the jump gate).

  Offline the report fails and the fix waits in the queue (`extra_locations`, at most 20) as today.
- **D5 - Cost, budget, timing.** The budget stays: 60 checks a local day, 20 a series, a 60-min series, 20 min
  cooldown after a series a motion fire started (a crossing starts one at once). Each check runs GPS at most 15 s (`GPS_MS`;
  the stream's wait for a teaching fix stays within that bound and ends early on a fix over 3 m/s - always on a
  ride), and none under LEARNED_FIRST when the Wi-Fi stands alone. Worst case 60 × 15 s = 15 min of GPS a day, about 20 mAh, about 1 % of the Jelly's
  2000 mAh [assumed: ~80-90 mA with GNSS and the CPU awake]. A real ride is far less: `nextCheckDelay` spaces the
  checks by the distance to the nearest edge (5 km away: one check per ~5.5 min). The Apple ask costs about a
  kilobyte of mobile data per learned miss. Its rows live for months, so a repeated route asks nothing new.
  - **Wake lock:** `CHECK_WAKELOCK_MS` goes from 45 s to **75 s**. The longest path is scan 8 s, then the Apple ask
    beside GPS 15-20 s, then the cell ask's 20 s awaited before the cell fix: about 35-40 s.
  - **Timing:** the next alarm is armed in the `finally`, after the attempt, so a check lands up to ~40 s later than
    today. That is harmless.
- **D6 - News for the server (both providers; Q1).** `checkVerdict` sends a fix when, for some zone, the fix has a
  side the server can use and the reported fix had another side or none:
  - SIDE_CHANGED when `newsSide(fix, z) != null && newsSide(fix, z) != newsSide(previous, z)`;
  - `newsSide` = `sureSide` (unchanged, coarse rule included), else **inside** for a `link`-checked
    `vibb_wifi`/`vibb_apple` fix whose centre is inside a zone whose policy entry carries `networks` (D9's rule on
    the phone);
  - no previous fix: KEEP, as today.

  Two changes from today. An unsure reported fix no longer reads as a side by its plain distance, so a sure fix after
  it is sent, with the confirm 2 min later. And a link fix at the router counts as inside, so it doesn't make the next
  sure inside fix look like news. Each such send makes the sent fix the reported one, so it happens at most once per
  unsure→sure turn. This is the "retry once more" for an unsure confirm: the crossing started the series
  (`fromFence`), whose next check comes ≥ 3 min later near the edge. No new alarm.
- **D7 - Logs** (`ZoneWatch`, no coordinates): `Series check: <verdict> places=<provider> fresh=yes|no`,
  `Series check: no fix places`, `Series check: busy`. The attempt logs its own lines under `WifiPlaces` as for the
  heartbeat (`gps fixes=`, `scan answer`, `apple asked=`, `router fix`, `connected witness no reason=novouch`).
- **D8 - What a fresh series fix does elsewhere.** It is the last fresh fix (`stampFreshFix`), as a fused one is with
  the network on. Design 134's print is judged and retaken at it (`afterFreshFix`: never while moving, so mid-ride
  never). The heartbeat's `STILL` counts from it, and D7's contradiction is not checked (the series runs after a fire;
  as today). A GPS fix of the series teaches the table under the usual bars (speed ≤ 3 m/s: at a stop, not on the
  road).

### The server

- **D9 - Rule 2: a link fix confirms a GPS-started arrival.** In `zones::step`, before `fix_side`'s unsure return,
  the rule applies when all of these hold:
  - the fix has `fix_check = 'link'` (`Fix.link`, read in `fix_of_row`);
  - `fix_side` is `None` (unsure: a sure link fix is a fine fix as today);
  - its centre is inside (`mm(d) <= r`, the phone's confirmed-link rule);
  - the zone has at least one unblocked confirmed network (`State.confirmed_wifi`, not a column:
    `evaluate_stored` reads `SELECT DISTINCT zone_id FROM zone_networks WHERE blocked_at IS NULL` for the phone's
    links).

  When they hold, the fix may only **confirm**: a pending inside with `pending_class == Fine` and
  `!state.pending_link`, `state.side != Inside`, and `CONFIRM_GAP <= fix.at - since <= WIFI_CONFIRM_WITHIN` → the
  crossing at the pending fix's time. Otherwise nothing: it never starts a pending side, never drops one and never
  seeds.
  - **`State.pending_link`** (not a column; reset with `pending_class`) is set when the pending fix was itself
    link-checked: in the run, from `fix.link`; from the rows at the pending time, true when every fine row there is
    `link`.
  - **The zone, without trusting the phone more:** the stored fix doesn't know its zone, and stays that way. A link
    is only ever reported for a zone holding the fix's centre (confirmed, `d <= r`) or holding it surely (learned,
    `d + a <= r`, already a sure fine fix). So "a confirmed zone whose circle holds the centre" always includes the
    true zone. It can name a second one only where two confirmed zones overlap at that point, and then only to confirm
    an arrival GPS saw surely inside *that* zone within 10 min. Today a sure inside link fix already counts as fine and
    can **start** an arrival; rule 2 adds only a confirm of a GPS start.
- **D10 - Unchanged:** the Wi-Fi-alone rule (design 131), the coarse rule, the seed, "Here now" (a link fix was
  already fine there), `NEWS_FOR`, the events and their words, the policy, the contracts, the migrations.

## 3. The owner's ride with the fixes

- **Departure (14:30:30 fire):** the first check at ~14:33:30 runs TOGETHER. Its GPS fix, or a learned fix
  surely outside, is SIDE_CHANGED and queued offline, with the GPS confirm at ~14:35:30. The fence also gets the GPS
  [aosp]. That is about 5 min earlier than the 14:38 teach fix [assumed: GPS fixes within 15 s on the road; the
  ephemeris is warm from the morning].
- **Return (15:15:27 fence):** the 15:15:31 GPS fix starts the pending inside. The 15:17:31 link fix (±100, centre
  inside, the zone confirmed, 2 min later) confirms it at its intake at 14:17:41 UTC, and the push goes. That is
  15:17:41 local instead of 15:47:46. Had the confirm been an unsure GPS fix instead, the series' check at ~15:18:30
  (a link fix at home, or a sure GPS fix) would have been sent by D6 and confirmed it.

## 4. Spoofing (the owner's condition)

Rule 2 trusts a link fix as far as it confirms. Faking one needs:

- **a clone** of the zone's router: the same name and password (PSK/SAE; open and OWE never link) and a BSSID
  whose first five octets (or MLD) match;
- **the neighbours' veto passed** (`restWithout`): the fix recomputed without the router must have its centre inside;
  with nothing else placed only a confirmation stands, and not when the router's own rows have moved;
- **the cell veto passed** (`cellAway`);
- **for the router-only fix, the continuity gate**: the last known fix inside the zone;
- **on the server, a GPS fix surely inside that zone within the last 10 min.** At that point the arrival is true:
  the event's time is the GPS fix's.

The worst case is "arrived at Home 15:15" told a few minutes after the kid had walked on, which was true at 15:15.
A spoofed router alone, or with Wi-Fi fixes, can't start an arrival (D9: a link-started pending is never confirmed by
rule 2).

## 5. The missing "left" push

**What the code does [code]:**

- `zone_left` happened 14:08:07 UTC (the first sure outside fix, `gps` ±29) and was confirmed by 14:10:07
  (`gps` ±22, 2 min later).
- All three fixes arrived at 14:16:11, when Wi-Fi came back. `event_of` compared the confirm with the intake:
  6 min < `NEWS_FOR` (30 min) → `Push::Now` → `parent_events::raise` → `push::queue`.
- `push::queue` writes one delivery per subscription that is `active` in its account's current epoch, whose parent
  isn't removed, has `push_zones` on (Notify me about › "Zones: arrived and left"), and has no `zone_alerts` row for
  the event's link (`params.zone_id`) with `leave = 0`.
- `send_due` then folds more than three due normal pushes for one subscription into the newest two plus a summary.
  The rest are `dropped`/`folded`.
- The tag is per event (`e<id>`), so the later arrival didn't replace the "left" notification.

**Two readings of the times:**

- 14:08:07 UTC is 15:08 local, seven minutes before the fence said "entering" Home. So the zone left is most likely
  another zone of the trip, not Home. Home's own departure (caught 14:38 local = 13:38 UTC) should be a separate
  `zone_left` around 13:38 UTC, if those fixes reached the server.
- The arrival push came, so that parent's subscription is active and `push_zones` is on (one switch for both
  directions).

What remains, likeliest first:

1. that parent's **Drar** switch for that zone (Locate › the zone, "Kommer"/"Drar", `zone_alerts.leave = 0`);
2. a fold, if the 14:16:11 report raised more than three pushes at once (a phone back online after an hour);
3. a delivery that failed or expired (TTL 1 h).

**To check (read-only, on the server's database, before retention takes the zone events after 7 days):**

```sql
-- every zone event of the day, with the link (zone) it names
SELECT id, kind, happened_at, created_at, json_extract(params, '$.zone_id') AS link, json_extract(params, '$.zone') AS zone
  FROM parent_events WHERE kind IN ('zone_left', 'zone_arrived') AND created_at LIKE '2026-12-14%' ORDER BY id;
-- the deliveries of the "left" event: none = filtered at queueing (the switches); else status/reason
SELECT d.id, d.subscription_id, d.status, d.reason, d.http_status, d.created_at, d.accepted_at, d.receipt_at
  FROM push_deliveries d WHERE d.event_id = <the zone_left id>;
-- each parent's per-zone switches for that link, and the Zones switch
SELECT * FROM zone_alerts WHERE device_zone_id = <link>;
SELECT admin_id, push_zones FROM notification_prefs;
-- a fold: summaries and folded rows in that minute
SELECT id, kind, status, reason, created_at FROM push_deliveries WHERE created_at LIKE '2026-12-14 14:1%' ORDER BY id;
```

How to read the deliveries:

- no delivery row → a switch (1);
- `dropped` + `folded` → (2), and a summary push should have come;
- `failed`/`expired` → (3);
- `accepted_at` set but no `receipt_at` → the push service took it and the phone's browser never ran the worker.

## 6. Android 14-17

- **The series' attempt runs as the teaching fix already does** [code, log]: an exact while-idle alarm, the anchor's
  foreground-service importance (`startScan` throttled to 4 per 2 min), `requestLocationUpdates(gps)` with the
  self-granted background location, `getConnectionInfo()` with design 134 D25's callback fallback, and
  `requestCellInfoUpdate`. All of it is at or under minSdk 34: no new `SDK_INT` gate. The Jelly (16) ran exactly this
  path at 14:38:26 [log].
- **14:** `canScheduleExactAlarms` false falls back to `setAndAllowWhileIdle` (unchanged).
- **15/16:** nothing new for these calls [assumed].
- **17:** the BSSID read is design 125 L3 / 134 D25's callback, unchanged.
- **Doze:** the alarm is while-idle on the power-save allowlist (design 19b) and the 75 s wake lock holds the CPU.
  GNSS from an allowlisted app in Doze works on the Jelly [log: the teach fix at 14:38:26, mid-ride].
- **The server:** none.

## 7. Files and sizes

**Launcher (S-M):**

- `zones/ZoneSeries.kt`: D1's choice; the attempt call (D2, D3); the tail (D4: `fresh` with `notFresh`, `keepFix`
  only when fresh on KEEP, `WifiPlaces.afterFreshFix`); `CHECK_WAKELOCK_MS` 75 s; D7's lines; the D9b branch goes.
- `zones/ZonePlan.kt`: `newsSide`, `checkVerdict` (D6); `seriesTriggerOnly` goes; a pure `seriesKeeps(verdict,
  fresh)` for D4.
- `places/WifiPlaces.kt`: `attempt(.., onlyIfIdle)` with the compare-and-set; `Ask.busy`.
- Tests:
  - `ZonePlanTest`: D6's rows; `seriesKeeps`; the `seriesTriggerOnly` rows go. The glue scan's `ZoneSeries` rows
    (3c8954ae5) follow the new shape: one tail for both sources, with `fresh` including `!ask.notFresh`. Add the
    attempt call with `onlyIfIdle = true` and `afterFreshFix`.
  - `PlacesTest`: one row, a second `onlyIfIdle` attempt while one runs returns busy.
- Notes: `docs/notes/launcher/zones-and-power.md` ("The series with the network provider off" rewritten, the series'
  paragraph), `wifi-places.md` (the attempt's callers; 145's D9b line), `docs/testing/emulator.md` (§8's rows).

**Server (S):**

- `src/zones.rs`: `Fix.link`; `State.confirmed_wifi`, `State.pending_link`; `step`'s D9 branch; `pending_link` from
  the rows; `evaluate_stored` reads the confirmed links.
- Tests:
  - `zones::tests`: confirms at 2 min; not at 30 s or at 11 min; not after a link-started pending; not without a
    confirmed network; not with the centre outside; never starts a pending; never drops a pending outside; a sure
    link fix unchanged.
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
- **E3 - rule 2 end to end.** A confirmed network on the zone (§6bn's made-up connection, Bekreft). A geo fix surely
  inside starts the pending, then, 2 min later, a link-checked Wi-Fi fix ±100 with its centre inside: the arrival is
  created at that report (the inbox, the push). The same with no confirmed network: no arrival until a sure fix.
- **E4 - the network provider on.** The series takes the fused fix (`Series check: KEEP`, no `WifiPlaces` attempt
  lines): today's path.

## 9. Question to the owner

- **Q1 - D6 also with Google's location on?** The unsure-to-sure send is a phone rule that applies whatever the
  provider: with GLA on, a fused check after an unsure confirm would also be sent (one extra report and confirm, at
  most once per turn), where today it waits for the heartbeat. **Recommendation: yes, on both.** The same late
  arrival happens with GLA on whenever a confirm comes back unsure, and the cost is one report. If no, D6 is gated by
  `networkOff`.

## 10. Not chosen

- **The series through the sync** (a `FreshKind` the sync takes): every check would be a report (design 64 Q-1 keeps
  the trail at the interval), and offline each would run the sync's failing network calls.
- **A GPS-only series check:** loses the own and Apple Wi-Fi fixes indoors and 145/146's keep.
- **LEARNED_FIRST for every check:** cheaper, but weakest exactly at the zone's edge, where a ±80 m Wi-Fi fix
  straddles the boundary and GPS settles it. `attemptPlan` already switches to it once the phone is at rest.
- **The report naming the linked zone** (a `check_zone` beside `check`): a contract and column change, and a
  phone-sent id the server would take on trust, to settle only overlapping confirmed zones, where the GPS start
  already guards (D9).
- **A second confirm alarm when the confirm is unsure:** D6 does this through the series already running, and rule 2
  covers the indoor case at the router.

# Design 145: a weak GPS fix never beats the router

Status: design rev 2 (2026-11-28; rev 1 `8164fdf30`, its design QA 1H 3M 6L all taken - §13), built 2026-11-29 on this branch, not gated (`docs/testing/emulator.md` §6co written); code QA taken (§14); PLAN "Fix backlog" 1r, approved for launcher rc.9 by the owner. It is
launcher only, with no server or contract change: every rule is the phone's own choice between fixes it already has,
and the report carries the same providers and fields as before. Android 14 and 16 checked (§9); 17 is not run on this
host.

L paths are under `launcher/app/src/main/java/com/kidslauncher/mdm/`. The rules apply only with the `network`
provider off (Google Location Accuracy off), the case in which design 125's Wi-Fi places attempt runs. With the
network provider on, nothing here changes.

A Wi-Fi fix checked by the connected router (`FixCheck.LINK`, designs 131/138) is the best witness a phone at home
has when the router's known neighbours place the phone in the zone too. Against such a fix, with this design, a GPS
fix wins only when it is as good as a teaching fix. A GPS fix with no satellite count never wins over a Wi-Fi fix.
Our own GPS stream no longer gets into the trail by the side door, as a `fused` fix or as a `gps` fix through the
passive feed.

## 1. The finding (the owner's Jelly Star, Android 16, rc.8, 2026-11-28)

The phone lay at home, connected to the confirmed home router, all day. The parent's trail still showed points about
170 m away. `adb logcat -s WifiPlaces` and the server's rows for the same minutes show each one. `sig` is
`satellites/maxCn0/meanCn0@accuracy` for the GPS fix the attempt passed to the keep (the stream's most accurate,
`gpsTry`).

| CET | Plan | Wi-Fi fix | GPS fix | Kept (rc.8) | Kept (145) |
|---|---|---|---|---|---|
| 06:24:25 | TOGETHER (heartbeat) | link ±69, `rest=fix` | `0/0/0@66` (the stream's only fix) | **gps ±66** | Wi-Fi (D1) |
| 06:26:27 | GPS_FIRST (crossing's confirm) | link ±67, `rest=fix` | `5/27/22@131` | **gps ±131** | Wi-Fi (D3) |
| 06:26:40 | TOGETHER | link ±67 | `7/29/23@73` | Wi-Fi | Wi-Fi |
| 06:26:53 | TOGETHER | link ±65 | `6/27/22@80` | Wi-Fi, then **fused ±81** 1 s later (below) | Wi-Fi, no echo (D7) |
| 16:11:33 | TOGETHER | link ±60 | `10/31/25@47` | **gps ±47** | Wi-Fi (D3) if `rest=fix` |
| 16:13:38 | GPS_FIRST | link ±60 | `12/30/24@63` | **gps ±63** | Wi-Fi (D3) if `rest=fix` |
| 16:13:52 | TOGETHER | link ±90, `rest=fix` (16:13:40.360) | `13/31/24@13` | gps ±14 | gps ±14 (strong: D3 lets it win) |
| 16:15:44 | GPS_FIRST | router-only fix ±86 (link) | `11/32/25@38` | **gps ±39** | [assumed] gps ±39 - Wi-Fi only if its neighbours made a fix (below) |

The excerpt carries the `zone link ... rest=` line for 06:24, 06:26:13 and 16:13:40 (the 16:13:52 attempt's; its
`noconnected` is only the scan answer's reason), all `rest=fix`. The other afternoon link fixes came from scans of 3
networks (`networks=3`), so their neighbours most likely made a fix of their own too; the owner's full log tells. At
16:15 [assumed] the scan line says `trusted=3 networks=2`: `trusted` counts heard APs with a trusted row, `networks` the
learned fix's networks. Its 2-network fix (±75) wasn't allowed to stand alone, then the router-only fix came.
`routerFix` computes the neighbours' fix itself (`restWithout`) but used it only to say no, and `judged` set no rest
for a router fix - hence `rest=unknown` there. Rev 2 lets the router fix carry that support (D3). If the router's own
network was one of the two, the neighbours leave one network - `Rest.One`, no fix of their own, `neighbours=false` -
and GPS_FIRST still keeps the ±39 fix. rc.9's `router fix fix at=.. acc=.. supported=yes|no` line tells.

What caused each one:

1. **TOGETHER** (`keepBetter`): GPS wins at equal or better self-reported accuracy (`gpsWins`). At 06:24 the stream's
   only fix said ±66 against the router's ±69. It was the stream's first fix, and like nearly every first fix on the
   Jelly it carried `satellites=0`.
2. **GPS_FIRST** (`attemptKeep`): GPS is kept whenever it came, so ±131 from 4-5 satellites won over a link fix.
3. **The `fused` row at 06:26:54** [assumed - two paths fit, the excerpt shows neither]: a GNSS fix labelled `fused`
   with no satellite extras, a second after the stream's last fix (`6/27/22@80`). With the network provider off the
   platform's fused provider is GNSS only. Either path puts it in the kept slot (`keepFix`), and the crossing's sync
   or a side change promotes it (`promoteKept`):
   - **the passive feed** (`PassiveFixes`) heard our own GPS fix echoed through fused. The Wi-Fi fix had been
     reported with its oldest scan result's time, so the echo was newer than it. The passive provider is handed
     every provider's fixes, ours included, so the same path carries our stream's `gps` fixes. The feed's
     registration is throttled to one fix a minute (`PASSIVE_INTERVAL_MS`), so which one a minute brings - `gps` or
     `fused` - is chance;
   - **the moving series' check** (`ZoneSeries.check` -> `seriesFix` -> `requestBalancedFix`): a balanced fused fix,
     which on AOSP turns GPS on while the network provider is off (§5); kept (ZoneSeries.kt 135) and on a side
     change promoted and queued (157).
4. The afternoon is the same as 1 and 2, with more satellites.

## 2. What separates a strong fix from a weak one (the log's numbers)

These are the GPS fixes that won over a link fix (weak), next to the fixes that taught at the same home the same
afternoon (`taught=true`; the stream's teaching fixes) and the earlier days' taught fixes:

| | Satellites | Max C/N0 | Mean C/N0 | Accuracy |
|---|---|---|---|---|
| Won over the router (weak) | 0, 5, 10, 11, 12 | 0, 27-32 | 0, 22-25 | **38-131 m** |
| Taught (11-24 to 11-28) | 6-17 | 29-39 | 23-29 | **6-25 m** |

- Mean C/N0 overlaps (22-25 against 23-29).
- Max C/N0 overlaps too. 29, 31 and 32 are among the taught fixes (`13/29/23@14`, `13/31/24@13`, `7/32/26@18`), and
  32 among the weak ones (`11/32/25@38`). A floor that removed every weak fix would remove good ones.
- The satellite count overlaps (10-12 weak, 6-7 taught).
- Self-reported accuracy separates them cleanly, at 25 m against 38 m. Combined with a satellite count of at least
  5, which takes out the first fix's 0 and the 4-5 satellite fixes, this is exactly design 125's teaching bar (D1:
  `satellites >= 5`, accuracy <= 25 m).

So "strong" is the teaching bar itself (`teachQuality`, its speed aside). That means no new constant, and the two
bars move together. If the 2026-11-23 work adds a C/N0 floor for teaching (an indoor fix of 5 satellites at
25/22 dB-Hz taught APs 30-40 m off), the same floor applies here. Such a fix would win over the router today and be
30-40 m off, which is inside any zone and not this bug.

## 3. Relation to AOSP's fused choice

AOSP's `FusedLocationProvider.chooseBestLocation` (frameworks/base `packages/FusedLocation`, `main`) picks between
the GPS and the network fix:

- a fix more than 11 s newer wins (`MAX_LOCATION_COMPARISON_NS`);
- otherwise the lower `getAccuracy()` wins;
- a fix with no accuracy loses.

GrapheneOS's fork leaves `chooseBestLocation` as it is and changes only when GNSS may run
(`updateRequirementsLocked`'s `requestAllowsGps`) and the flush handling. On a GMS phone like the Jelly, the
platform fused provider is Google's closed implementation. Nothing here can be reused.

AOSP's rule is our rc.8 rule. At 06:24 it would have made the same choice: two fixes within 11 s, ±66 against ±69,
GPS kept. Design 145 departs from it in two places, for two pieces of evidence AOSP's provider doesn't have:

1. **The router link.** AOSP's network fix is a server's guess of the position. Our link-checked fix also says the
   phone is connected, under the saved binding, to a router linked to the zone. D3 relies on it only when the
   router's known neighbours, with the router left out, make a fix of their own inside the zone (`restWithout`).
   Two accuracy figures can't weigh that.
2. **The satellite count.** AOSP compares accuracy alone. A fix with no satellite in its count is not evidence of
   satellites at all.

Recency isn't used either. Every fix an attempt compares is from the same 15-60 s, and a Wi-Fi fix carries its oldest
result's time, so an 11-s rule would favour GPS whenever the scan was older than that.

## 4. The rules

**D1 - counted.** A `gps` fix is *counted* when its extras carry `satellites` >= 1. A missing extra, or 0, means no
count (`gpsCounted`).

- Where a Wi-Fi fix is in hand and not refused (`WifiStep.USE`, `GPS`, `RENEW`), an uncounted GPS fix is treated as
  no GPS fix, whatever its accuracy, the Wi-Fi fix's check and the plan.
- Against a refused Wi-Fi fix, or with no Wi-Fi fix, an uncounted fix is still reported, as today. It is all there is.
- It still gives a kept Wi-Fi fix its `gnss` check when it agrees (`gnssConfirms`, unchanged, §7).

**D2 - strong.** A GPS fix is *strong* when it reaches the teaching bar, speed aside: `gps`, not mock in a release
build, `satellites` >= `TEACH_SATELLITES_MIN` (5), accuracy <= `TEACH_ACCURACY_MAX_M` (25 m). This is
`teachQuality`, named `gpsStrong` where the keep reads it.

**D3 - against a supported link fix only a strong GPS fix wins.** A link fix is *supported* when the neighbours,
the router left out, make a fix of their own inside the zone (`Rest.Fix`): for a learned fix its `linkCheck`'s rest
(logged `zone link ... rest=fix`), for the router-only fix the rest `routerFix` already computes (QA M3:
`RouterAnswer.supported`, carried on the fix as `LearnedFix.neighbours`; logged `router fix fix at=.. supported=yes`).
The same evidence bar either way.
Against a supported link fix, a GPS fix can win by accuracy or overrule (D4) only when it is strong. A weak counted
fix is held back, and the Wi-Fi fix is kept with its `link` check. It counts as no disagreement.

- **Supported only.** A link check that stood on the router alone gives no support: `rest=one|nothing|nofix|unknown`,
  a router-only fix whose rest isn't a fix, and a fix with no rest computed. A router seen with nothing else nearby is
  weaker evidence than the router plus its known neighbours. There, a counted GPS fix keeps today's rule (by accuracy,
  D5). D1 still holds there.
- Every Wi-Fi fix has an accuracy of 30 m or more (`LEARNED_ACCURACY_FLOOR_M`), so it is less accurate than a strong
  fix. Against a supported link fix the rule reads: strong wins, weak doesn't.

**D4 - the overrule (a disagreement), unchanged.** `gpsOverrules` keeps its rule: a strong fix further than
`max(500 m, 3 x (accGps + accWifi))` overrules any Wi-Fi fix, and the attempt counts a disagreement
(`wifi_disagreed`). A real departure the router hasn't noticed yet is never hidden.

- A weak fix never counts as a disagreement against a supported router fix (the brief's question). The 170 m outliers
  are exactly that case.
- Weak GPS gets no far-off overrule of its own. A supported fix means the phone hears the zone's own neighbours, so a
  weak fix kilometres away is the weak fix's error. The case that could put a link fix far from the phone, the router
  alone with nothing nearby, is outside D3 and keeps today's choice by accuracy.

**D5 - every plan through one keep.** The new order of `keepBetter`, which TOGETHER, LOCATE and LEARNED_FIRST's GPS
branch use:

```
gps == null                                  -> Wi-Fi, its check
gpsOverrules(gps, fix, release)              -> GPS, disagreed            (D4, unchanged)
!gpsCounted(gps)                             -> Wi-Fi, its check or gnss  (D1, held = NOSAT)
supported && !gpsStrong(gps, release)        -> Wi-Fi, link               (D3, held = WEAK)
gpsWins(fix.accuracyM, gps.accuracyM)        -> GPS
else                                         -> Wi-Fi, its check or gnss
```

Here `supported` means `check == LINK` and the neighbours' fix was inside (D3). The judging hands it to the keep.

GPS_FIRST (`attemptKeep`) keeps "GPS when it came" except in two cases. Against a supported link fix, and when the
GPS fix is uncounted, it goes through `keepBetter` like TOGETHER does. A refused Wi-Fi fix still leaves GPS:

```
gps != null && step != REFUSE && (supported || !gpsCounted(gps)) -> keepBetter's choice (RENEW stays RENEW)
gps != null                                                      -> GPS
...                                                              (the rest as today)
```

Against a supported link fix, a strong fix always reaches `gpsWins` (it is more accurate than any Wi-Fi fix). So in
GPS_FIRST it still wins, and when far off it now also counts its disagreement there, as in TOGETHER.

- **LEARNED_FIRST**: a used link fix runs no GPS at all (`runsGps`, unchanged). Its fallback branch keeps as TOGETHER.
- **LOCATE** (the parent's `locate`): through `keepBetter`. At home on a supported link fix a weak GPS fix leaves the
  link fix, whenever it came. Elsewhere, D1 alone applies.

**D6 - against a Wi-Fi fix, the stream's best is a counted fix** (QA L2, the narrow form). `gpsTry` keeps all its
accepted fixes; where a Wi-Fi fix is in hand and not refused, the keep weighs the most accurate fix *with* a satellite
count, and only when none has one the most accurate overall (`streamPick(fixes, preferCounted)`, pure). With no Wi-Fi
fix (or a refused one) the pick is today's - the most accurate fix, counted or not: nothing changes where there is
nothing to weigh against. The teaching fix (D8) picks counted, since only a counted fix can be strong.

- The Jelly's first fix is uncounted (0/0/0) in nearly every stream. Without D6, D1 would discard a stream whose
  uncounted first fix was as accurate as its counted second.
- The log's warm starts show the counted fix a second later at the same accuracy or better: `0/0/0@18` then
  `7/32/26@18`, `0/0/0@7` then `6/33/27@6`, `0/0/0@59` then `13/34/28@24`.
- A stream of one uncounted fix (06:24) stays uncounted, and D1 leaves the Wi-Fi fix.
- A stream of 5 or more fixes with no counted one logs `gps uncounted fixes=N` (QA L1): a phone whose GNSS gives no
  satellite extras shows up. On such a phone GPS never beats a Wi-Fi fix, so an Apple fix always wins beside it.
  Acceptable: a Wi-Fi fix comes only from scans heard after the last motion fire, so it describes where the phone is
  now, and GPS still answers wherever no Wi-Fi fix is in hand.

**D7 - the passive feed keeps no echo of our own stream** (`PassiveFixes.offer`, before `passiveFixWorth`). A passive
fix doesn't go to the kept slot in two cases:

- (a) it is `fused` while the network provider is off. It is our or another app's GNSS fix, stripped of its satellite
  extras, and the same fix also arrives as `gps`.
- (b) it is `gps` (or `fused`) and its elapsed realtime lies within one of our own GPS streams (`ownEcho`). That is
  any `GpsStream`: an attempt's or the teaching fix's. Streams overlap (QA H1: at 16:11:29.7 one stream ended and the
  next, ending 33.7, opened with its last two fixes - the teaching alarm beside an attempt; `onTeachAlarm` checks
  `ownTeaching` only at its start), so the spans are a synchronized list, one per stream:
  - the start is stamped *before* `requestLocationUpdates`, and a span covers from `OWN_ECHO_LEAD_MS` (1 s) before it,
    so a fix up to a second old at the registration is covered;
  - the stop is stamped in `GpsStream.stop` (from `gpsTry`'s `finally`) and when `start` fails;
  - an open span counts at most to its start + the request's duration (`boundMs + SCAN_WAIT_MS`), so a lost stop
    never opens it for good; every span ends `OWN_ECHO_TAIL_MS` (2 s) after its stop (or that cap);
  - spans whose end has passed are pruned at each stamp and each read.

  The stream's own owner already decided what of it is reported.

The same chip makes the fix for every app at that moment, so nothing is lost. The teaching path is unchanged:
`offerPassive` already skips while our own attempt teaches, and `fused` never teaches. (b) is what makes (a) matter. With
(a) alone, the 06:26:54 row would have been the stream's `gps ±80` instead of `fused ±81` (§1.3).

Why (b) ignores our own stream rather than judging each passive fix as the attempt does:

- **Judging needs the attempt's state.** The passive listener would need the attempt's Wi-Fi fix, its check and its
  support. It runs on its own executor, often after the attempt ended and its state was gone. It would also judge
  again a fix the attempt already judged.
- **The span is exact.** Each is two elapsed times. Every fix in one is a fix the attempt or the teaching fix saw in
  its own stream and decided on.
- **It covers more.** An echo arriving after the attempt (the 1-s later fused one) is covered by the tail, and
  another app's GPS fix outside our stream is kept as before.

**D8 - the teaching fix keeps a weak fix only off a linked router.** `onTeachAlarm` puts its best fix (strong first,
then counted, `streamPick`) in the kept slot on a zones phone when it is strong (D2), or - code QA M1 - when the phone
is connected to no router linked to a watched zone (`teachKeeps`, `onLinkedRouter`: a parent's confirmation or a
learned link, `zoneLink`).

- On a linked router this path has no Wi-Fi fix to weigh against. A weak fix there would reach the trail at the next
  `KEPT` heartbeat, over the router, the same leak as D7. It is not kept; the next heartbeat's `FIX` runs its own
  attempt, which weighs Wi-Fi and GPS.
- Off one there is nothing for a weak fix to beat, and dropping it could hide a departure (rc.8 kept it): it is kept.
- The teaching stream's passive echo is still dropped (D7(b)): its owner decided what of it is kept - the strong fix,
  a weak one off a router, nothing on one - so the echo adds nothing, and on a linked router it would undo the
  decision.

**D9 - the last-known fallback with the network provider off** (`LocateCommands.freshOrLastKnown`, reached only when
the attempt returned nothing and wasn't withheld):

- It reads `gps` only. With the network provider off, `network` is disabled and returns nothing, and `fused` is the
  same GNSS fix relabelled without its extras.
- It takes no last-known fix that an attempt's keep held back. The last `gps` fix is often the weak one an earlier
  attempt held back under D1/D3. It also carries a newer time than the link fix reported then, because a Wi-Fi fix
  carries its oldest result's time, so a time check against the cached fix would not keep it out.
  - The stamp (code QA M1, verification M-a): the attempt's `keep()` stamps when it held GPS back or kept a Wi-Fi fix
    over a GPS fix (`keepHeldGps`), and the teaching fix when D8 dropped a weak fix on a linked router - the newest
    elapsed time of that run's fixes (`ownNewestFixElapsedMs`, memory only, this process). No stream stamps by
    itself; a teaching fix kept (strong, or weak off a linked router) stays a last-known the fallback may report
    (rc.8's, a departure's), and one taken while still connected to a linked router is no departure evidence.
  - `getLastKnownLocation(gps)` is the newest `gps` fix of anyone, so one at or before that stamp is the held run's,
    and its keep already decided on it (`ownLastKnown`).
  - Another app's later GPS fix is newer and still taken. A new process has no stamp and skips nothing.
- With the network provider on, the fallback is as today.

**D9b - the moving series with the network provider off** (QA M2; the coordinator's decision within the owner's
"fused without Google's location counts as GPS of unknown quality"): a series check's fix from `fused` while the
network provider is off is a **trigger only** (`seriesTriggerOnly`, pure). It is never kept, promoted, queued or
stamped as a fresh fix. A side change it shows takes the fence crossing's path instead - `markMoved`, a balanced
fresh fix through the sync (the places attempt: TOGETHER after the move, which weighs it against Wi-Fi) and the
confirm in 2 min; staying on the same side does nothing.
- Why this form, not asking `gps` directly: a `gps` series fix would still be kept and reported with no Wi-Fi fix to
  weigh against, and a GPS stream every 3-30 min of a series is the battery the series was made to save. The
  trigger keeps the series' one job - noticing a side change cheaply - and leaves the position to the attempt that
  weighs. With the network provider on, the series is as today.
- The trade (code QA L4): the series' own fix is given up for the following attempt's re-measure, which comes with
  GNSS warm from the check that just ran.

**D10 - the log** (counts and signal only, never coordinates):

- `WifiPlaces: gps held reason=weak|nosat sig=<sig> wifi=<acc> check=link|gnss|none supported=yes|no`, at the keep
  when D1 or D3 held a GPS fix back. The attempt line follows as today, `result=vibb_wifi|vibb_apple`.
- `ZoneWatch: Passive fix dropped reason=fused|own`, built in `places/` (`WifiPlaces.passiveDropped`) so the places
  log scan covers it.
- `WifiPlaces: teaching fix weak, not kept`.
- `WifiPlaces: gps uncounted fixes=N` (D6).
- `ZoneWatch: Series check: <verdict> trigger only` (D9b).

## 5. The question "is fused asked with the network provider off?"

- **The heartbeat, a crossing's fix, `locate`**: no. With the network provider off, `freshOrLastKnown` runs the
  attempt, whose stream is `gps` directly. `balancedFirst` asks fused only while the network provider is on, and the
  sync always passes `places`, so the precise `fused`-first path for `locate` isn't reached.
- **The last-known fallback**: yes. `getLastKnownLocation(FUSED_PROVIDER)` is among its three providers. Changed by
  D9.
- **The passive feed**: it hears fused echoes. Changed by D7.
- **The moving series' checks** (`LocateCommands.seriesFix` -> `requestBalancedFix`): **yes, with no network-on
  gate.** AOSP's fused provider turns GPS on for a balanced request while the network provider is off
  (`updateRequirementsLocked`: the GPS interval is set when `quality < QUALITY_LOW_POWER`). The check's fix is then a
  GNSS fix labelled `fused` with no satellite extras, and a side change reports it at once. What Google's provider
  does on the Jelly is unknown. Changed by D9b: the fix is a trigger only, and the crossing's own attempt weighs.
  Whether the series should use the places attempt itself with GLA off is Q2, a design of its own.

## 6. Code touch points

- `places/PlacesPlan.kt`:
  - `gpsCounted(g)` and `gpsStrong(g, release)` (= `teachQuality`). No new constant; `gpsOverrules` unchanged.
  - `keepBetter` and `attemptKeep` take `supported: Boolean = false` (D3; it counts only with `check == LINK`). The
    default keeps every existing caller and row as it is.
  - `Keep` and `AttemptKeep` gain `held: Held?` (`WEAK`, `NOSAT`) for the log.
  - `keepBetter` in D5's order; `attemptKeep`'s GPS_FIRST branch.
  - `streamPick(fixes: List<TeachFix>, preferCounted: Boolean): Int?` (D6).
  - `LearnedFix.neighbours: Boolean = false` - a router fix whose neighbours' fix lies inside its zone (D3).
- `places/ZoneLinks.kt`: `routerFix` sets `neighbours = rest is Rest.Fix` on its fix (it already returns `others`
  when that fix is outside); `RouterAnswer.supported` reads it, for the log.
- `places/WifiPlaces.kt`:
  - `judged`: `Judged.supported` = `check == LINK && (fix.router && fix.neighbours || !fix.router && rest is
    Rest.Fix)`. Nothing of it goes on the wire, and `FixCheck` stays `link`.
  - `GpsTry` carries its accepted fixes; `pick(preferCounted)` through `streamPick`. `keep()` picks counted when a
    Wi-Fi fix is in hand and not refused (D6), passes `supported`, logs `gps held` (D10). `gpsTry` logs
    `gps uncounted fixes=N` (D6).
  - `GpsStream.start` stamps its span (`ownStreams`, synchronized, D7) before `requestLocationUpdates`, closes it when
    the request throws; `stop` closes it. `keep()` stamps `ownNewestFixElapsedMs` through `stampHeld` when
    `keepHeldGps` (D9); the gnss check reads `run.pick(false)` (code QA L1), a supported link's pick strong first (L2).
  - `internal fun ownEchoNow(elapsedMs)`, `internal fun ownLastKnown(elapsedMs)` and `internal fun
    passiveDropped(reason)` - the accessors `PassiveFixes` and `LocateCommands` use (`GpsStream` stays private).
  - `onTeachAlarm` keeps a strong fix, and a weak one too off a linked router (`teachKeeps`; a failed read counts
    as off); a weak one dropped on a linked router is stamped for D9 (`stampHeld`), so the fallback never reports it
    (D8).
- `zones/ZonePlan.kt` (pure): `StreamSpan(fromMs, toMs?, durationMs)` with its `endMs` (the stop, or the start + the
  request's duration for an open span, + the tail), `ownEcho(fixElapsedMs, spans)`, `spansPruned(spans,
  nowElapsedMs)`, `OWN_ECHO_LEAD_MS = 1_000L`, `OWN_ECHO_TAIL_MS = 2_000L`; `passiveDropReason(provider, networkOff,
  ownEcho)` (D7: `fused`, `own` or `null`); `lastKnownProviders(networkOff)`, `ownLastKnown(fixElapsedMs,
  ownNewestElapsedMs)` (D9); `seriesTriggerOnly(provider, networkOff)` (D9b).
- `zones/ZoneSensors.kt` (`PassiveFixes.offer`): `passiveDropReason` before `passiveFixWorth`; a dropped fix is neither
  kept nor counted. `offerPassive` still runs first (it notes the last GNSS fix and may teach as today).
- `zones/ZoneSeries.kt` (`check`): a trigger-only fix (D9b) skips `keepFix`, the fresh stamps and `promoteKept`/
  `enqueue`; a side change calls `ZoneWatch.crossingFix` - the fence crossing's `markMoved`, `want(BALANCED)`, sync
  and `armConfirm`, factored out of `onFence`.
- `server/LocateCommands.kt` (`freshOrLastKnown`): the fallback's providers and the `ownLastKnown` skip (D9).
- Docs in the build: `docs/notes/launcher/wifi-places.md` (the attempt's keep, "The verdict"), `zones-and-power.md`
  ("The passive feed", the series), and `docs/testing/emulator.md` (§11's rows, not run).

## 7. What does not change

- **The server, the contracts and the report.** The providers, `check` and `extra_locations` are as before. There is
  no migration (and no phone-side compat, per the no-backwards-compat rule).
- **With the network provider on**: design 124 D9's balanced path, the precise path and the fallback over three
  providers.
- **The Wi-Fi side's judging**: `wifiVerdict` (a link fix is USE before the jump gate), `standsAlone`, the router
  fix's gates, `locateStopsShort`, `runsGps` and the Wi-Fi teach.
- **`gnssConfirms`**. Any `gps` fix of <= 50 m within both accuracies still gives an unchecked Wi-Fi fix its `gnss`
  check, an uncounted one included. A confirmation is two sources agreeing, and the Jelly's uncounted first fix gets
  its *position* right as often as the next (the warm starts in D6). What it gets wrong is its weight against
  another source.
- **The jump gate and `LastGnss`.** These are fed by every `gps` fix of <= 50 m. A link fix is judged before the jump
  gate, so a weak fix there changes nothing D3 decides.
- **D15's learned contradiction and the leave-one-out counts.** They read only teaching fixes, which are strong by
  definition.
- **D7's motion contradiction (`VOUCHING_PROVIDERS = gps, fused`).** With the network provider off, a `fused` fix
  reaches a report only when another app's GNSS fix relayed as `fused` arrived outside our streams and is not dropped
  by D7(a) - which drops every `fused` passive fix then - so in practice none: D7 drops it from the passive feed, D9
  from the fallback, D9b from the series. `fused` still vouches when the network provider is on.
- **Teaching (D1-D3 of design 125)** and the GPS stream's timing, bounds and early stops.
- **Where no Wi-Fi fix is in hand.** A weak or uncounted GPS fix is reported as before: it is better than nothing,
  and §8's departure case needs it.

## 8. Edge cases

1. **The phone leaves home and stays connected at the edge of the router's range.**
   - Outdoors the sky is open, so a fix is strong within seconds (the taught fixes reach ±6-25 m). A strong fix 80 m
     off at ±12 against a link ±60 wins by accuracy: the trail follows.
   - In a neighbour's house with a weak fix, a supported link fix stays. Its error is bounded by the router's reach,
     and the neighbours' own fix has to be inside the zone.
   - Once the connection drops there is no link. D1 alone applies, and D3 holds nothing back.
2. **The router heard with nothing else nearby.** D3 needs the zone's own neighbours, with the router left out, to
   place the phone inside the zone. A link check that stood on the router alone (`rest=one|nothing`, the router-only
   fix) gives no support, and a counted GPS fix keeps today's choice by accuracy there. The router plus its known
   neighbours is stronger evidence than the router alone, and D3 relies only on the former.
3. **A strong fix far off.** It overrules, counted, as in design 131 (D4). It is never held back.
4. **The parent's `locate`.** At home on a supported link fix a weak GPS fix never wins, whenever it came: a fix
   within 20 s ends the try as before (the short stop, `stopEarly`, matters only when no fix came within 20 s - then
   the link fix within 60 m stops it there, else GPS runs to 60 s). Before, a weak GPS fix could win. Away from the
   router, a counted GPS fix wins by accuracy as before. Only an uncounted one gives way to a Wi-Fi fix.
5. **A crossing's confirm at home** (06:26). A supported link fix is kept unless GPS is strong, so a false series or
   fence crossing no longer confirms itself on a weak fix.
6. **Satellite extras missing** (a vendor without them, a test provider without extras, the emulator's own GNSS):
   - Every fix is uncounted, so GPS never beats a Wi-Fi fix and never teaches (design 125's check 1 already).
   - It still is the fix wherever no Wi-Fi fix is in hand.
   - On such a phone, Wi-Fi places has no teacher anyway. Design 125's §8 list catches that at setup.
7. **No Wi-Fi fix at all, a weak GPS fix** (the woods, a bus). It is reported as before.
8. **The router fix and an unchecked fix at the same time.** The keep sees one judged fix (`withRouter`). The rule
   reads its check and its support.
9. **An uncounted fix against a refused Wi-Fi fix** (an impossible jump, outside the still vouch). GPS is kept, as
   today: the refusal says the Wi-Fi fix is wrong, and the uncounted fix is all there is.

## 9. Android 14 and 16

- **The extras.** The `satellites`, `meanCn0` and `maxCn0` extras come from the framework's `GnssLocationProvider`
  (its location extras, set from the satellite status, since Android 12), not from the vendor's HAL. So 14 and 16
  attach them the same way.
  - The Jelly (16) shows them, and `0` before the stream's first satellite status.
  - The emulator's own GNSS sets `satellites=0` on every `geo fix` (the 131 gate on 14, `PlacesDebugReceiver`'s
    note).
  - D1 reads missing and 0 alike, so a version or vendor difference between "absent" and "0" changes nothing.
- **The passive provider** gets every provider's fixes, ours included, on 14 and 16 (`LocationProviderManager`
  hands each reported fix to the passive manager).
- **`FUSED_PROVIDER`** is API 31, under minSdk 34.
- **AOSP's fused provider** turns GPS on for a balanced or high-accuracy request when the network provider is off, on
  14 and 16 alike (§5). Google's provider on the Jelly is closed.
- No new API, so no SDK gate. Lint's NewApi has nothing to catch.

## 10. Unit tests (pure, lean)

`PlacesTest`. The log's contests become rows of `wifi_places.json`'s `checks`: `gps.sats` may be `null` (the harness
reads it with `intOrNull`), and two optional fields - `"plan"` (default TOGETHER) and `"supported"` (default false, so
the existing 21 rows stay as they are). Every row goes through `attemptKeep` with its plan (QA L5), not `keepBetter`
alone. Each row is the log's accuracies at a distance of 170 m:

| Row | Plan | Wi-Fi fix | GPS fix | Kept |
|---|---|---|---|---|
| 06:24 | TOGETHER | link ±69, supported | 0 sats ±66 | Wi-Fi link, `held=NOSAT`, not disagreed |
| 06:24, extra missing | TOGETHER | link ±69, supported | `null` sats ±66 | the same |
| 06:24, unsupported | TOGETHER | link ±69, router alone | 0 sats ±66 | Wi-Fi link (D1 holds for any check) |
| 06:26 | GPS_FIRST | link ±67, supported | 5 sats ±131 | Wi-Fi link, `held=WEAK` |
| 16:11 | TOGETHER | link ±60, supported | 10 sats ±47 | Wi-Fi link |
| 16:11, unsupported | TOGETHER | link ±60, router alone | 10 sats ±47 | GPS by accuracy (today's rule) |
| 16:13 | GPS_FIRST | link ±60, supported | 12 sats ±63 | Wi-Fi link |
| 16:15 [assumed], neighbours made a fix | GPS_FIRST | router-only fix ±86, neighbours inside (supported) | 11 sats ±38 | Wi-Fi link |
| 16:15 [assumed], one neighbour network | GPS_FIRST | router-only fix ±86, no neighbours' fix | 11 sats ±38 | GPS (today's rule) |
| GPS_FIRST uncounted, router alone | GPS_FIRST | link ±67, unsupported | 0 sats ±40 | Wi-Fi link, `held=NOSAT` |
| RENEW, uncounted | TOGETHER | Apple fix within the still vouch | 0 sats ±40, 200 m | the vouch renewed, `held=NOSAT` |
| 16:13:52 | TOGETHER | link ±90, supported | 13 sats ±13 | GPS (strong) |
| GPS_FIRST uncounted | GPS_FIRST | link ±67, supported | 0 sats ±40 | Wi-Fi link, `held=NOSAT` |
| A departure at the edge | TOGETHER | link ±60, supported | 12 sats ±21, 80 m | GPS |
| Strong far | GPS_FIRST | link ±60, supported | 15 sats ±14, 900 m | GPS, disagreed |
| Weak far | TOGETHER | link ±67, supported | 5 sats ±131, 3 km | Wi-Fi link, not disagreed |
| Uncounted against unchecked | TOGETHER | unchecked ±90 | 0 sats ±7, 20 m | Wi-Fi with `gnss` |
| Uncounted against refused | TOGETHER | refused | 0 sats ±40 | GPS |
| Locate | LOCATE | link ±60, supported | 9 sats ±32 | Wi-Fi link |

- **The existing 21 `checks` rows and the `attemptKeep` asserts** stay. None has a link fix against GPS or an
  uncounted GPS fix; the GPS_FIRST `far` assert is strong and is still GPS.
- **`streamPick`** (counted preferred):
  - `[0@18, 7@18]` gives the second;
  - `[0@7, 6@6]` gives the second;
  - `[0@66]` gives the first;
  - `[0@7, 6@60]` gives the second (counted first), and without the preference the first;
  - `[]` gives `null`.
- **`ZonePlanTest`**:
  - `passiveDropReason`: `fused` with the network provider off, and with it on nothing; an own echo `own`.
  - `ownEcho`: inside a span true; 0.5 s before its start true (the lead), 1.5 s before false; 1.5 s after its stop
    true, 2.5 s after false; two overlapping spans (the 16:11 pair) - a fix in either, and in the gap of neither
    after the first closed, judged by each; an open span true up to its cap + tail, false after (a lost stop); a
    failed start (closed at once) covers only its lead and tail; `spansPruned` drops a span past its end.
  - `lastKnownProviders(true) == [gps]`, `(false) == [network, gps, fused]`.
  - `ownLastKnown`: at or before the stamp true; after it false; no stamp false.
  - `seriesTriggerOnly`: `fused` with the network provider off true; `fused` with it on, and `gps`, false.
- **The log scan** (`PlacesTest` checks every `Log` call in `places/`) covers D10's new lines; the `ZoneWatch` drop
  line is built in `places/` for it.

## 11. A small emulator gate (worth it once; Android 16, `aosp36`, about 20 minutes, with the owner's OK)

The rules are pure and tested above. Only the glue is new: the stream's pick, the passive filter, the teaching
alarm's keep and the fallback. No row depends on the Android version, so one image is enough (14 is not owed). The
setup is `base138`'s snapshot: Home 150 m, `Net-A` confirmed and connected (`--es connect`), the network provider
off. GPS comes from the satellite feed (`--es gps "lat,lng,acc,sats,seconds"`, a `gps` test provider with the
extras set); the emulator's own GNSS is always uncounted.

| Row | Do | Expect |
|---|---|---|
| a | Feed 170 m north at ±30, 6 sats (weak: over 25 m); Locate | `zone link confirmed rest=fix`, `wifi fix check=link`, `gps held reason=weak supported=yes`, `result=vibb_wifi`; the server's newest row `vibb_wifi`, `check=link` |
| a2 | As a, with the made-up scan cut to `Net-A` alone (the router-only fix, unsupported; at -45 dBm about ±39) | `result=gps` (today's rule, by accuracy) |
| b | The same feed at ±12, 8 sats, 80 m north; Locate | `result=gps` |
| c | ±12, 8 sats, 3 km north; Locate | `satellites overruled a Wi-Fi fix`, `wifi_disagreed` +1 |
| d | 170 m at ±20, 0 sats; Locate | `gps held reason=nosat`, `vibb_wifi` |
| e | After a, a heartbeat (a PWA save as the nudge, the clock past the interval) | `Passive fix dropped reason=own` (and `reason=fused` from AOSP's fused, if it relays the test fix); no new `gps` or `fused` row on the server |

This round doesn't test D8 or D9 on the emulator. Both are one-line conditions over the pure functions above. The
real check is the owner's Jelly after rc.9: at home a day with `-s WifiPlaces -s ZoneWatch`, no `gps` or `fused`
row away from home in the trail, and `gps held` lines where rc.8 had outliers.

## 12. Questions for the owner

- **Q1.** §4 adds three rules beyond the approved list. All three close the same leak, a weak GPS fix reaching the
  trail over the router:
  - D7(b), our own stream's `gps` echo out of the kept slot. Without it, dropping `fused` alone moves the 06:26:54
    outlier from `fused` to `gps`.
  - D8, the teaching fix keeps a weak fix only off a linked router.
  - D9's skip of our own stream's last-known fix.
  - D9b (the coordinator's decision): a fused series fix with the network provider off is a trigger only.

  They are in rc.9 unless you say no. On a phone without satellite extras D1 also stops GPS from arbitrating against
  a Wi-Fi fix after a step jump (a FAST jump's `WifiStep.GPS`): the Wi-Fi fix is reported unchecked (code QA L3).
- **Q2.** The moving series' checks ask `fused` at balanced power with the network provider off (§5). On AOSP that's
  GPS without a satellite count; D9b now makes it a trigger only. Should it get its own follow-up, the series using
  the places attempt when the network provider is off? A day's `adb logcat -s ZoneWatch` (`Series check:` lines)
  shows whether the Jelly's series gives fixes with GLA off.
- **Q3.** Was the 15:13:53 UTC `gps ±14` row (13 satellites, against a supported link fix of ±90) at home on the
  trail? If it too was off, the strong bar doesn't stop it: a strong fix wins over the router by design (D3), and the
  bar would need a second look with more data. D2 has nothing to tighten from today's log.
  *Answered 2026-11-30 (the owner): at home, and the point lay about right - not an outlier. The strong bar stands.*
- **Q4.** D3 applies to a supported link fix only - a learned fix with `rest=fix`, or the router-only fix whose
  neighbours' fix lies inside (16:15 [assumed]: only if its neighbours made a fix - rc.9's `router fix ... supported=`
  line tells). A router heard with nothing else placed keeps today's rule, so
  a weak GPS fix can still win there. Is that right, or should D3 cover the router alone too (weaker evidence, §8.2)?

## 13. Design QA (2026-11-28, 1H 3M 6L) and rev 2

All taken.
- **H1** (overlapping streams, a failed start): one span per stream in a synchronized list, the start before the
  request with a 1-s lead, the stop in `stop` and on a failed start, an open span capped at its request's duration,
  pruned after the tail; `ZonePlanTest` rows (D7(b), §10).
- **M1** (16:13:52 was a supported link fix, `rest=fix` at 16:13:40.360): the table, the test row and Q3 corrected;
  the outcome stands (strong GPS wins).
- **M2** (the series puts a fused fix in the kept slot and promotes it): the 06:26:54 cause marked [assumed] on both
  paths; D9b makes a fused series fix a trigger only with the network provider off; §7 corrected; Q2 stays.
- **M3** (16:15's router fix had neighbours): `RouterAnswer`/`LearnedFix.neighbours` carry the support; D3 covers it;
  Q4 updated.
- **L1** the `gps uncounted` line and the Apple note (D6); **L2** D6 narrowed to "a Wi-Fi fix in hand"; **L3** §8.4
  reworded; **L4** internal accessors on `WifiPlaces` (§6); **L5** the harness (`intOrNull`, plans through
  `attemptKeep`, the GPS_FIRST uncounted row, the drop line built in `places/`, `supported = false` by default);
  **L6** §1.3's throttle wording.

## 14. Code QA (2026-11-29) and its fixes

All taken.
- **M1** (a weak teaching fix dropped on every path could hide a departure): the D9 stamp moved into the attempt's
  `keep()` (`keepHeldGps`, `stampHeld`), never a stream's own; D8 keeps a weak fix off a linked router
  (`teachKeeps`, `onLinkedRouter`); D7(b) still covers the teaching stream (its owner decided, D8). Source asserts and
  pure rows in `PlacesTest`.
- **M2** 16:15 marked [assumed] in §1, §10 and Q4; rc.9's `router fix ... supported=` line tells.
- **M3** the emulator rows are §6co (§6cm is design 144's on main, §6cn design 143's).
- **L1** the gnss check reads the stream's most accurate fix (`gnss` on `keepBetter`/`attemptKeep`); **L2** strong
  first in D8's pick and against a supported link (`streamPick(.., strongFirst)`); **L3** Q1's line on phones without
  extras; **L4** D9b's trade; **L5** rows: GPS_FIRST unsupported + uncounted, `routerFix`'s `neighbours`
  (`ZoneLinksTest`), RENEW with a held fix.
- Verification of the fixes (2026-11-29): **M-a** a weak teaching fix dropped on a linked router is stamped for D9;
  **L-a** a failed linked-router read counts as off (the fix is kept); **L-b** strong first only against a supported
  link that isn't refused; **L-c** §6's D8 line matches `teachKeeps`.

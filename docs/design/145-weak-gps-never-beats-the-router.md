# Design 145: a weak GPS fix never beats the router

Status: design rev 1 (2026-11-28), not built; PLAN "Fix backlog" 1r, approved for launcher rc.9 by the owner. It is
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
| 16:13:52 | TOGETHER | ±90, no link (the scan lacked the connected router, `noconnected`) | `13/31/24@13` | gps ±14 | gps ±14 (no link; strong anyway) |
| 16:15:44 | GPS_FIRST | router-only fix ±86 (link, no neighbours) | `11/32/25@38` | **gps ±39** | gps ±39 (D3's scope) |

The excerpt carries the `zone link ... rest=` line for 06:24 and 06:26:13 only, and both say `rest=fix`. The
afternoon's link fixes came from scans of 3 networks (`networks=3`), so their neighbours most likely made a fix of
their own too. The owner's full log tells.

What caused each one:

1. **TOGETHER** (`keepBetter`): GPS wins at equal or better self-reported accuracy (`gpsWins`). At 06:24 the stream's
   only fix said ±66 against the router's ±69. It was the stream's first fix, and like nearly every first fix on the
   Jelly it carried `satellites=0`.
2. **GPS_FIRST** (`attemptKeep`): GPS is kept whenever it came, so ±131 from 4-5 satellites won over a link fix.
3. **The `fused` row at 06:26:54**: the GPS stream's last fix (`6/27/22@80`) a second earlier, echoed. With the
   network provider off, the platform's fused provider is GNSS only. It passes our own GPS fixes on with the
   satellite extras stripped. Our passive feed (`PassiveFixes`) heard the echo. The Wi-Fi fix had been reported with
   its oldest scan result's time, so the echo was newer: `keepFix` took it into the kept slot, and the crossing's sync
   promoted it (`promoteKept`). The same path carries our stream's `gps` fixes. The passive provider is handed every
   provider's fixes, ours included. That night the fused echo just came last and overwrote the `gps` one.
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

**D3 - against a supported link fix only a strong GPS fix wins.** A link fix is *supported* when its link check
came from `linkCheck` with the neighbours' fix inside the zone (`Rest.Fix`, logged `zone link ... rest=fix`).
Against a supported link fix, a GPS fix can win by accuracy or overrule (D4) only when it is strong. A weak counted
fix is held back, and the Wi-Fi fix is kept with its `link` check. It counts as no disagreement.

- **Supported only.** A link check that stood on the router alone gives no support: `rest=one|nothing|unknown`, the
  router-only fix (`LearnedFix.router`), and a fix with no rest computed. A router seen with nothing else nearby is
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
- **LOCATE** (the parent's `locate`): through `keepBetter`. At home on a supported link fix, a weak GPS fix after 20
  or 60 s leaves the link fix. Elsewhere, D1 alone applies.

**D6 - the stream's best is a counted fix.** `gpsTry` now returns the most accurate accepted fix *with* a satellite
count. Only when no fix in the stream has one does it return the most accurate fix overall (`streamBest`, pure).

- The Jelly's first fix is uncounted (0/0/0) in nearly every stream. Without D6, D1 would discard a stream whose
  uncounted first fix was as accurate as its counted second.
- The log's warm starts show the counted fix a second later at the same accuracy or better: `0/0/0@18` then
  `7/32/26@18`, `0/0/0@7` then `6/33/27@6`, `0/0/0@59` then `13/34/28@24`.
- A stream of one uncounted fix (06:24) stays uncounted, and D1 leaves the Wi-Fi fix.

**D7 - the passive feed keeps no echo of our own stream** (`PassiveFixes.offer`, before `passiveFixWorth`). A passive
fix doesn't go to the kept slot in two cases:

- (a) it is `fused` while the network provider is off. It is our or another app's GNSS fix, stripped of its satellite
  extras, and the same fix also arrives as `gps`.
- (b) it is `gps` (or `fused`) and its elapsed realtime lies within one of our own GPS streams. That is any
  `GpsStream`: an attempt's or the teaching fix's, from its start to its stop plus `OWN_ECHO_TAIL_MS` (2 s). The
  stream's own owner already decided what of it is reported.

The same chip makes the fix for every app at that moment, so nothing is lost. The teaching path is unchanged:
`offerPassive` already skips while our own attempt teaches, and `fused` never teaches. (b) is what makes (a) matter. With
(a) alone, the 06:26:54 row would have been the stream's `gps ±80` instead of `fused ±81` (§1.3).

Why (b) ignores our own stream rather than judging each passive fix as the attempt does:

- **Judging needs the attempt's state.** The passive listener would need the attempt's Wi-Fi fix, its check and its
  support. It runs on its own executor, often after the attempt ended and its state was gone. It would also judge
  again a fix the attempt already judged.
- **The span is exact.** It is two elapsed times. Every fix in it is a fix the attempt or the teaching fix saw in
  its own stream and decided on.
- **It covers more.** An echo arriving after the attempt (the 1-s later fused one) is covered by the tail, and
  another app's GPS fix outside our stream is kept as before.

**D8 - the teaching fix keeps only a strong fix.** `onTeachAlarm` puts its best fix in the kept slot on a zones phone
only when that fix is strong (D2).

- This path has no Wi-Fi fix to weigh against. A weak fix there would reach the trail at the next `KEPT` heartbeat,
  over the router, the same leak as D7.
- A weak teaching fix is simply not kept. The next heartbeat's `FIX` runs its own attempt, which weighs Wi-Fi and GPS.

**D9 - the last-known fallback with the network provider off** (`LocateCommands.freshOrLastKnown`, reached only when
the attempt returned nothing and wasn't withheld):

- It reads `gps` only. With the network provider off, `network` is disabled and returns nothing, and `fused` is the
  same GNSS fix relabelled without its extras.
- It takes no last-known fix that is one of our own stream's fixes. The last `gps` fix is often the weak one an
  earlier attempt held back under D3. It also carries a newer time than the link fix reported then, because a
  Wi-Fi fix carries its oldest result's time, so a time check against the cached fix would not keep it out.
  - The test: `GpsStream` stamps the elapsed time of its newest fix (`ownNewestFixElapsedMs`, memory only, this
    process).
  - `getLastKnownLocation(gps)` is the newest `gps` fix of anyone, so one at or before that stamp is ours, and the
    stream's owner already decided on it (`ownLastKnown`).
  - Another app's later GPS fix is newer and still taken. A new process has no stamp and skips nothing.
- With the network provider on, the fallback is as today.

**D10 - the log** (counts and signal only, never coordinates):

- `WifiPlaces: gps held reason=weak|nosat sig=<sig> wifi=<acc> check=link|gnss|none supported=yes|no`, at the keep
  when D1 or D3 held a GPS fix back. The attempt line follows as today, `result=vibb_wifi|vibb_apple`.
- `ZoneWatch: Passive fix dropped reason=fused|own`.
- `WifiPlaces: teaching fix weak, not kept`.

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
  does on the Jelly is unknown. **Not changed here** (Q2): the series has no Wi-Fi fix to weigh, and with GLA off it
  needs the places attempt in its place, which is a design of its own. Design 145 bounds what follows from it: the
  series' crossing starts a confirm (GPS_FIRST), and at home on a supported link fix that confirm now keeps the link
  fix.

## 6. Code touch points

- `places/PlacesPlan.kt`:
  - `gpsCounted(g)` and `gpsStrong(g, release)` (= `teachQuality`). No new constant; `gpsOverrules` unchanged.
  - `keepBetter` and `attemptKeep` take `supported: Boolean` (D3; true only with `check == LINK`).
  - `Keep` and `AttemptKeep` gain `held: Held?` (`WEAK`, `NOSAT`) for the log.
  - `keepBetter` in D5's order; `attemptKeep`'s GPS_FIRST branch.
- `places/WifiPlaces.kt`, `judged`: `Judged` gains `supported`, set to `by != null && rest is Rest.Fix`. It is false
  for the router-only fix, which computes no rest. `keep()` passes it on. Nothing of it goes on the wire, and
  `FixCheck` stays `link`.
- `places/PlacesPlan.kt`, also: `streamBest(fixes: List<TeachFix>): Int?`, the index into the accepted fixes (D6).
- `places/WifiPlaces.kt`:
  - `gpsTry` returns `streamBest`'s fix.
  - `GpsStream.start`/`stop` stamp a `@Volatile` own-stream span (start elapsed ms, stop elapsed ms or `null`
    while running), read by `ownStreamSpan()`.
  - `keep()` logs D10's `gps held`.
  - `onTeachAlarm` keeps only a strong fix (D8).
- `zones/ZonePlan.kt`: `passiveKeeps(provider, networkOff, fixElapsedMs, spanFrom, spanTo, nowElapsedMs): Boolean`
  (D7, pure), with `ownEcho(fixElapsedMs, spanFrom, spanTo, nowElapsedMs)` inside it, and `OWN_ECHO_TAIL_MS = 2_000L`.
  `lastKnownProviders(networkOff)` and `ownLastKnown(fixElapsedMs, ownNewestElapsedMs)` (D9, pure). `GpsStream`
  also stamps `ownNewestFixElapsedMs` at each fix.
- `zones/ZoneSensors.kt` (`PassiveFixes.offer`): `passiveKeeps` before `passiveFixWorth`, and D10's line. A dropped
  echo is neither kept nor counted. `offerPassive` still runs first (it notes the last GNSS fix and may teach as
  today).
- `server/LocateCommands.kt` (`freshOrLastKnown`): the fallback's providers and the `ownLastKnown` skip
  from D9. The `SDK_INT >= S` check before `FUSED_PROVIDER` is always true at minSdk 34. It stays, or goes, as the
  builder likes.
- Docs in the build: `docs/notes/launcher/wifi-places.md` (the attempt's keep, "The verdict"), `zones-and-power.md`
  ("The passive feed"), and `docs/testing/emulator.md` (the gate's rows, §11).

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
- **D7's motion contradiction (`VOUCHING_PROVIDERS = gps, fused`).** With the network provider off, no `fused` fix
  reaches a report any more (D7, D9), and `fused` still vouches when the network provider is on.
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
4. **The parent's `locate`.** At home on a supported link fix it reports the link fix after the 20-s short stop when
   the link fix is within 60 m, or after 60 s when GPS stays weak. Before, a weak GPS fix could win. Away from the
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

`PlacesTest`. The log's contests become rows of `wifi_places.json`'s `checks` (`gps` gains `"sats"` 0, plus two
fields: `"plan"` for GPS_FIRST rows and `"supported"` for D3). Each row is the log's accuracies at a distance of
170 m:

| Row | Plan | Wi-Fi fix | GPS fix | Kept |
|---|---|---|---|---|
| 06:24 | TOGETHER | link ±69, supported | 0 sats ±66 | Wi-Fi link, `held=NOSAT`, not disagreed |
| 06:24, extra missing | TOGETHER | link ±69, supported | `null` sats ±66 | the same |
| 06:24, unsupported | TOGETHER | link ±69, router alone | 0 sats ±66 | Wi-Fi link (D1 holds for any check) |
| 06:26 | GPS_FIRST | link ±67, supported | 5 sats ±131 | Wi-Fi link, `held=WEAK` |
| 16:11 | TOGETHER | link ±60, supported | 10 sats ±47 | Wi-Fi link |
| 16:11, unsupported | TOGETHER | link ±60, router alone | 10 sats ±47 | GPS by accuracy (today's rule) |
| 16:13 | GPS_FIRST | link ±60, supported | 12 sats ±63 | Wi-Fi link |
| 16:15 | GPS_FIRST | router-only fix ±86 (unsupported) | 11 sats ±38 | GPS (today's rule) |
| 16:13:52 | TOGETHER | unchecked ±90 | 13 sats ±13 | GPS (unchanged) |
| A departure at the edge | TOGETHER | link ±60, supported | 12 sats ±21, 80 m | GPS |
| Strong far | GPS_FIRST | link ±60, supported | 15 sats ±14, 900 m | GPS, disagreed |
| Weak far | TOGETHER | link ±67, supported | 5 sats ±131, 3 km | Wi-Fi link, not disagreed |
| Uncounted against unchecked | TOGETHER | unchecked ±90 | 0 sats ±7, 20 m | Wi-Fi with `gnss` |
| Uncounted against refused | TOGETHER | refused | 0 sats ±40 | GPS |
| Locate | LOCATE | link ±60, supported | 9 sats ±32 | Wi-Fi link |

- **The existing 21 `checks` rows and the `attemptKeep` asserts** stay. None has a link fix against GPS or an
  uncounted GPS fix; the GPS_FIRST `far` assert is strong and is still GPS.
- **`streamBest`**:
  - `[0@18, 7@18]` gives the second;
  - `[0@7, 6@6]` gives the second;
  - `[0@66]` gives the first;
  - `[0@7, 6@60]` gives the second (counted first);
  - `[]` gives `null`.
- **`ZonePlanTest`**:
  - `passiveKeeps`: `fused` with the network provider off is false, and with it on true; `gps` inside a span is
    false, and 2.5 s after its stop true; with no span it is true.
  - `lastKnownProviders(true) == [gps]`.
  - `ownEcho`: inside the span true; before its start false; a running span (`spanTo` null) up to now true.
  - `ownLastKnown`: at or before the stamp true; after it false; no stamp false.
- **The log scan** (`PlacesTest` checks every `Log` call in `places/`) covers D10's new lines.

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
  - D8, the teaching fix keeps only a strong fix.
  - D9's skip of our own stream's last-known fix.

  They are in rc.9 unless you say no.
- **Q2.** The moving series' checks ask `fused` at balanced power with the network provider off (§5). On AOSP that's
  GPS without a satellite count, reported at once on a side change. Should it get its own follow-up, the series using
  the places attempt when the network provider is off? A day's `adb logcat -s ZoneWatch` (`Series check:` lines)
  shows whether the Jelly's series gives fixes with GLA off.
- **Q3.** Was the 15:13:53 UTC `gps ±14` row (13 satellites, no link: the scan lacked the router) at home on the
  trail? If it too was about 170 m off, the teaching bar is not enough even for strong fixes, and the bar needs a
  second look with more data. D2 has nothing to tighten from today's log.
- **Q4.** D3 applies only to a supported link fix (`rest=fix`). The 16:15 router-only fix (±86 against `gps ±39`,
  11 satellites) therefore keeps today's rule, and GPS wins it. Is one such row in the trail acceptable? The
  alternative, D3 for the router alone too, leans on weaker evidence (§8.2).

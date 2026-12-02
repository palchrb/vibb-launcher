# 146 - Location plausibility: what is left after 145, and whether to build it

Status: the data step, D4 and the extras fallback, with 145's keep for the passive feed, built 2026-12-02 (§11; not
gated). Design and assessment rev 2, 2026-11-28 night (PLAN 1s), branch `worktree-agent-adc042243a0edb6b8`, docs
only. The owner (2026-11-28): "ta design og vurdering av den større løsningen i natt". Rev 1 (e556368ee)
had a design QA, "needs a revision first" (2H 5M 4L); all of it is taken (§10). Read against `main` b9bc1967c and
**design 145 rev 1** (`docs/design/145-weak-gps-never-beats-the-router.md`, 8164fdf30), assumed built as written.

Marks: **[log]** the Jelly Star's `WifiPlaces` log of 2026-11-28 with the server rows of the same minutes and the
afternoon's `rest=` lines (Android 16, rc.8, Google Location Accuracy off; kept outside the repo); **[code]** this repo
at b9bc1967c; **[145]** design 145 rev 1; **[aosp]** AOSP's `FusedLocationProvider.java` (frameworks/base
`packages/FusedLocation`, read 2026-11-28); **[assumed]** not checked.

## 0. Plain-language summary

- Tonight's outliers came from our own choice between GPS and Wi-Fi. 145 fixes it at home: with the router and its
  known neighbours placing the phone (`rest=fix`), weak GPS no longer wins, and our own GPS echo, as `fused` or as
  `gps`, no longer reaches the trail through the passive feed. **Most of the value is in 145.**
- One case in tonight's log stays open after 145: at 16:15 the only Wi-Fi fix was the router alone (2 networks,
  `rest=unknown`). An 11-satellite ±38 GPS fix, not strong, won it. 145 keeps today's rule there on purpose (its Q4:
  one router is weaker evidence).
- Away from home there is no example in the log. School or a friend's home, with Wi-Fi that no router confirms, is
  the same mechanism without the router. How often it happens is unknown.
- 146 proposes a data step that measures every attempt's GPS fix against every Wi-Fi fix it had, anywhere. It also
  proposes three small phone rules for after the data. No server layer, no UI change.
  - D2: a Wi-Fi fix of three networks or more is an anchor too; against the router alone the GPS stream runs on for a
    strong fix.
  - D4: counts a contradiction between the router and the Wi-Fi fix, and does nothing else.
  - D1: weak GPS from other apps while at home; only if the data shows any.
- The rules never hide a real departure. A strong GPS fix always passes, and an outdoor sky (max C/N0 >= 35 dB-Hz)
  is never held.
- Rev 1's still guard (D3) is dropped: done safely it covers almost nothing (§3).
- **Recommendation:** the data step and D4's count with 145 in rc.9 or just after (S). Decide D2 and D1 on one or two
  weeks of data. Don't build a server-side filter or muted outliers.

## 1. What 145 fixes and what it doesn't

### 1.1 Tonight's contests [log], with 145's answer [145]

| CET | Plan | Wi-Fi fix | GPS fix | rc.8 kept | 145 keeps |
|---|---|---|---|---|---|
| 06:24:25 | TOGETHER | link ±69, `rest=fix` | `0/0/0@66` | **gps** | Wi-Fi (145 D1: uncounted) |
| 06:26:27 | GPS_FIRST | link ±67, `rest=fix` | `5/27/22@131` | **gps** | Wi-Fi (145 D3) |
| 06:26:53 | TOGETHER | link ±65 | `6/27/22@80` | Wi-Fi, then **fused ±81** by the passive feed | Wi-Fi, no echo (145 D7) |
| 16:11:33 | TOGETHER | link ±60, `rest=fix` | `10/31/25@47` | **gps** | Wi-Fi (145 D3) |
| 16:13:38 | GPS_FIRST | link ±60, `rest=fix` | `12/30/24@63` | **gps** | Wi-Fi (145 D3) |
| 16:13:52 | TOGETHER | unchecked ±90, 3 networks (`noconnected`: the scan lacked the router) | `13/31/24@13` | gps | gps (strong) |
| 16:15:44 | GPS_FIRST | router-only fix ±86, 2 networks, `rest=unknown`, no `link` | `11/32/25@38` | **gps ±39** | **gps ±39** (145 Q4: today's rule) |

The phone lay at home all day, connected to the confirmed router. Not every contest had a `link`-checked fix: at
16:13:52 the scan missed the router, and at 16:15 only the router itself was placed. Whether the 16:15 fix was off,
and by how much, isn't in the log [assumed: it is the afternoon's pattern]. The 16:13:52 fix passed the teaching bar
and its error is also unknown (145's Q3). That is the teaching bar's question, not 146's.

That the `fused` ±81 was our own stream's last fix echoed is 145's reading of the timing, not proven [assumed].

### 1.2 Scenarios after 145

| Scenario | After 145 | Left for 146 |
|---|---|---|
| At home, router and neighbours (`rest=fix`), weak GPS | Wi-Fi kept | No |
| Our own stream's echo (`fused` or `gps`) in the passive feed | Dropped (145 D7) | No |
| At home, the router alone (`rest=one/nothing/unknown`, the router-only fix), weak counted GPS | Today's rule: the lower claimed accuracy wins (145 Q4) | **Yes, seen at 16:15.** D2 (b) |
| Indoors away from home, a learned or Apple fix of >= 3 networks, weak counted GPS | Today's rule | Yes, not seen yet. D2 (a) |
| The same with 2 networks, no router | Today's rule | Gap, stated (§3) |
| Only GPS, no Wi-Fi fix, the phone still | Reported as before (145 §7) | Not by 146 (rev 1's D3 dropped, §3) |
| Another app's GPS, or the fence's own GPS poll, in the passive feed while at home | Kept as before (145 D7 skips only our own) | D1, small |
| Connected to a zone's router, the Wi-Fi fix outside that zone | Reported unchecked | D4, count only |
| Outdoors on the move, GPS strong | Reported | No: it must pass |
| City multipath outdoors, many satellites, 30-80 m off | Reported | No: nothing on the phone tells it from a turn |
| Google Location Accuracy on | Google's fused provider decides | Out of scope |

### 1.3 How often it matters

- At home with `rest=fix`, 145 covers it. The afternoon's link checks were `rest=fix` three times and `unknown` once
  [log]; the day before, `unknown` and `one` once each. So the router-alone case is a real share of the home attempts,
  not a corner.
- Away from home, a GPS attempt runs after a move, at a crossing, at the cap try and the 24-h refresh while still, at
  a Locate and on low battery. The outlier windows are the minutes after the phone is picked up indoors.
- The trail is hidden by default (`locate::TRAILS`, "Ingen spor"). An outlier matters while it is the newest dot,
  until the next fix: tonight 2-3 minutes in the morning, up to 2 in the afternoon.
- Zone events have their own guard: two fixes 60 s apart, each surely outside by its own accuracy (`zones::step`). One
  outlier never raises a "left". No false departure was reported tonight.

## 2. Where the layer lives

| | Phone | Server |
|---|---|---|
| Knows | satellites, max/mean C/N0, the stream's fixes one by one, the scan, the connected router, `rest`, the motion sensor | the history, provider, accuracy, `fix_check`, `still_since`; the parent's page |
| When it judges | before the fix is reported, so nothing wrong reaches the map | after: the newest fix is judged only when the next one comes, so the dot is wrong until then |
| Cost | pure rules beside 145's keep, `PlacesTest` rows | a column or a view, and every reader of `device_locations` (about 20 queries in `server/src` [code]: Locate, the trail, the zones, the weather, zone networks' "surely outside") taught to skip a muted row |

**Recommendation: the phone,** in 145's keep (`keepBetter`/`attemptKeep`) and 145's passive filter (`passiveKeeps`),
each with one owner. The server keeps what it has (the pair rule, the coarse rule, design 131's Wi-Fi-alone rule).

## 3. The rules

145's predicates are used as they are: **counted** (`gpsCounted`: `satellites` >= 1) and **strong** (`gpsStrong` =
`teachQuality`: >= 5 satellites, <= 25 m). In this note **weak** means counted and not strong. 146 adds **open sky**: a
counted fix whose `maxCn0` is >= 35 dB-Hz (`gpsOpenSky`). The log's outdoor streams reach 35-40 on their first counted
fix (`6/40/31@114`, `6/36/29@144`). The indoor fixes stay at 27-32 (`11/33/29@35` at 16:23 is the one outdoor-looking
fix under it). No 146 rule holds an open-sky fix: it goes by today's accuracy rule. The 35 is provisional; §6's data
sets it.

**Fallback for phones without the extras** (QA M4). Strong, weak and open sky all need the `satellites` and `maxCn0`
extras. They come from the framework's `GnssLocationProvider` on 14-16 [145 §9]; 17 isn't run here. When 20 streams in
a row bring no counted fix (`uncounted_streams`), 146's rules switch off and today's rule applies, until a counted fix
comes. The state goes in the dump (`extras=absent since=<date>`). On such a phone 145's D1 also makes every GPS fix lose
to any Wi-Fi fix, and its overrule can't fire: that is 145's own edge case (its §8.6), and it should take the same
switch.

**D2. More anchors than the supported link fix** (phone, S; after the data).
- (a) **Three networks or more.** In `keepBetter` (TOGETHER, LOCATE) and `GPS_FIRST`, a weak GPS fix doesn't beat a
  fresh Wi-Fi fix (own or Apple, unchecked or unsupported) of >= 3 networks from the same attempt when it lies outside
  both accuracies of it. The Wi-Fi fix is kept as it is and the event is counted (`weak_gps_held`, dump only). When they
  agree, the usual choice by accuracy stands.
  - It is the near side of design 125 D15's learned contradiction: same class (>= 3 networks), same window
    (`CONTRADICTION_WINDOW_MS`, 10 min), and D15 still counts a GPS fix over 500 m away (`LEARNED_CONTRADICTION_M`).
  - A strong fix over `max(500 m, 3 x both)` away still overrules (`gpsOverrules`).
- (b) **The router alone** (`rest` not `fix`, or the router-only fix). Not a hold: when the stream's best is weak and
  outside both accuracies, the stream runs on once more, up to `GPS_MS` (15 s), for a strong or open-sky fix, which then
  goes by today's rule. Still weak at the end, it is today's rule too: the weak fix wins by accuracy. So (b) shrinks
  145's Q4 case and doesn't close it. One router stays one witness. It costs up to 15 s of GPS in that case only.
- **The 2-network gap.** Two networks with no router: no rule. Two placed networks are a fix that can't stand alone
  after a move (design 125 H2), and they are too thin to weigh GPS down.
- *Evidence:* (b) is 16:15. (a) is the same mechanism without the router, with no example yet.
- *Never:* a strong or open-sky fix is never held. Once the phone hears fewer than three placed networks, (a) is gone.
  *The honest cost:* a walk out of a building with a weak cold start (the log's first counted fixes are ±79-181 m, and
  ≤ 25 m came only at fixes 4-8) and max C/N0 under 35 keeps the Wi-Fi fix for that one attempt. The next attempt
  (the crossing's confirm, the series, the next beat) has GPS warm.

**D4. Connected to a zone's router, a Wi-Fi fix outside that zone: counted** (phone, S; with the data step). The
connected router holds a link to zone Z (a parent's confirmation or a learned link, design 138's `routerOf`), and the
attempt's Wi-Fi fix is surely outside Z. The phone counts `router_disagreed`, a phone-only counter in the dump, never
`wifi_disagreed`, which raises the parent's "Wi-Fi and GPS disagreed" line (QA M3). Nothing else changes: no GPS run
is added, nothing is held, the fix is reported as today. After the data, Q4 decides whether it also runs GPS.

**D1. Another app's weak GPS while at home** (phone, S; only if the data shows it). In 145's `passiveKeeps` (one owner,
after 145's own-echo span), a weak `gps` passive fix isn't kept when three things hold: the cached (reported) fix is a
supported link fix of the last `CONTRADICTION_WINDOW_MS`; the same router is connected now (`connectedNow`); and the fix
lies outside both accuracies. Counted (`passive_held`). A strong or open-sky fix is kept as today.
- Who sends such fixes: other apps (Maps), and possibly the fence's own GPS poll [assumed: that it reaches the
  passive feed as `gps` isn't checked].
- The `Passive fix kept provider=gps sig=` line already logs each one, so a week's log says whether D1 is worth
  building.

**Dropped from rev 1: D3, the still guard** (QA H2). Rev 1 held a weak GPS fix alone that came far from the still
vouch. While a fix is held, the cap-fail path re-sends the vouch with `still` (`stillVouched`, `capFails > 0`;
`MdmSyncWorker` around the beat's report). So after a car ride the sensor missed, the PWA would actively say "hasn't
moved" at the old place. The retry comes one served interval later (`capRetryMs`: `fails <= 2` gives the interval), not
4 h: one interval of a wrong "still", plus one GPS start. To be safe D3 may hold only when the attempt's scan matched
design 134's print or heard the vouch's learned networks. But a scan that hears them gives a learned fix, a zone-link
renewal or the connected-router witness, and then `LEARNED_FIRST` runs no GPS at all. What is left for D3 is close to
nothing, so it isn't proposed.

**Not proposed:** a server-side spike filter for the trail; a consistency window that delays every report (it delays
a real departure); finer per-source weights.

### 3.1 Why a real departure always shows

1. A strong fix and an open-sky fix are never held by any 146 rule, and a strong far fix still overrules.
2. D2 (a) needs three placed networks in the same scan. Leaving takes them out of reach. D1 needs the zone's router
   still connected. D2 (b) holds nothing. D4 only counts.
3. Nothing is carried over: each attempt weighs its own scan and stream.
4. The server's rules are untouched.

The cost is named in D2: one attempt's delay for a weak cold start under 35 dB-Hz. There is no "still" that outlives
the evidence, because there is no D3.

## 4. What the parent sees

Nothing new. A held fix isn't reported, so the map, the newest dot, "Here now" and the trail are as they are, with
fewer wrong dots. No word, no line, no (i): a held fix is the system working, not something wrong. Every 146 counter
lives in the phone's dump, none in the report.

Keeping outliers in the database and drawing them muted is possible: send the held fix with a flag, store it, leave
it out of the newest fix, the zones and the trail, and show it grey in the Locations list. It costs a contract key, a
migration and every `device_locations` reader. What it gives is a check of the rules, which §6's dump gives for less
(Q2).

## 5. Relation to the location stack review (2026-11-26)

- **Absorbs** the review's connected-router contradiction item, its phone half, as D4. It starts as a count; whether
  it runs GPS is Q4. The server half (a Wi-Fi-alone fix may start but not confirm a leave) stays with the review's
  server freshness round.
- **Shares data with** the review's teach-consistency item. §6's distances and signal per GPS fix are what a stricter
  teaching bar needs (145's Q3: the 16:13:52 teaching fix). The teach rules stay with the review.
- **Stays separate:** the order of the link check and the jump gate; the server freshness rules (`still_by`, one fresh
  rule for Seen and Here now); a router-only check class that never starts an arrival; "Hasn't moved since" for a phone
  left at home; and the simplification of dead paths. 146 hooks only into 145's keep and passive filter, which that
  simplification doesn't delete.

## 6. Data before thresholds

What the log shows (`sig` = satellites/maxC/N0/meanC/N0@accuracy):

| Fixes | Satellites | max C/N0 | mean C/N0 | Claimed |
|---|---|---|---|---|
| Indoor at home, won over the router (06:24-06:27, 16:11-16:15) | 0, 4-12 | 27-32 | 21-27 | ±38-184 |
| Indoor-looking, taught (16:13:52, 16:14:27) | 7-13 | 29-32 | 23-26 | ±13-18 (error unknown) |
| Outdoor-looking (16:08, 16:17, 16:23; 11-24 23:03) | 6-18 | 33-40 | 25-31 | first counted ±35-144, then ±21-26 |

- Mean C/N0 doesn't separate them. Max C/N0 separates the outdoor streams from the morning, but 32 sits on both sides
  of the afternoon (145 §2).
- The first fix of nearly every stream carries no count (0/0/0): the extras come from the last satellite status, and
  none has come yet [145 §9].

**The data step (phone only, no new upload; S-M, with or right after rc.9).** It covers every attempt, not just the
ones at home (QA M2):
- The `gps fixes=` line gains, for the stream's best fix, its distance (rounded to 10 m) from **each** Wi-Fi fix the
  attempt had, with that fix's class and whether the GPS fix lies outside both accuracies. The classes are `link` with
  its `rest`, `router`, `own` or `apple` unchecked, and the network count. Example:
  `vs=link/fix/n3:d170x,apple/n4:d20`. At home the supported link gives a labelled sample; elsewhere the disagreements by
  class are what D2 (a) waits for. Never a coordinate, a name or an address.
- A dumpsys section beside design 134's (`... still-print`). It holds a ring of the last 500 such pairs (satellites,
  max C/N0, claimed accuracy, rounded distance, class, network count, outside, plan, plus whether the next fresh fix
  agreed with the GPS fix or the Wi-Fi fix). It also holds the counters `router_disagreed` (D4), `uncounted_streams` and
  `extras=`. It is sealed like the print's ring and never sent.
- **Where the lines are checked** (QA L3): `PlacesTest` scans every `Log` call in `places/`. The new lines are built
  in `places/` (as `WifiPlaces.signal` is), so the scan covers them. D1, if built, logs from `zones/ZoneSensors.kt`
  through a formatter in `places/`, or the scan widens to that file.
- What it decides: the open-sky threshold (35?), whether D2 (a) fires away from home, whether D2 (b)'s extension
  reaches strong at home, and whether D1's passive case exists.

## 7. Size, versions, tests, gate

| Part | Where | Size | When |
|---|---|---|---|
| Data step (§6) and D4's count | `WifiPlaces`, `CommandListenerService.dump` | S-M | with or after rc.9 |
| Extras fallback (`uncounted_streams`) | `WifiPlaces`, pure in `PlacesPlan` | S | with the data step (145 should share it) |
| D2 (a), (b) | 145's `keepBetter`/`attemptKeep`, the stream's run-on in `gpsTry` | S | after the data |
| D1 | 145's `passiveKeeps` | S | only if the data shows it |
| Server, contracts, PWA | none | - | - |

**Versions:** Android 14 (the emulator) and 16 (the Jelly Star); 17 isn't runnable on this host. The extras, the
passive provider and the stream are platform behaviour [145 §9]. No API above 34.

**Tests:** `PlacesTest` rows in `wifi_places.json` beside 145's. D2 (a): hold; agree; strong; open sky; two networks
(no hold); the window. D2 (b): the run-on reaching strong; staying weak, so today's rule. D4: counted, kept as today.
The extras switch: 20 uncounted streams off, one counted fix on. D1, if built, a `ZonePlanTest` row.

**Emulator gate (sketch, lean, only with the owner's OK):** Android 14 and 16 (17 not runnable here). The emulator's
own `geo fix` sets `satellites=0` [145 §9], so the GPS comes from the debug satellite feed (`--es gps
"lat,lng,acc,sats,seconds"`), which sets the extras. Rows:
- (a) three made-up networks unchecked, a feed fix 170 m off at ±40 with 6 satellites gives `weak_gps_held` and the
  Wi-Fi fix;
- (a2) the same at open sky is GPS by accuracy (only if the feed can set `maxCn0`, else a unit row only);
- (b) the router alone with the feed going from ±40 to ±15 in 10 s: the run-on keeps the strong fix;
- (c) D4's count in the dump, the report unchanged;
- (d) the `vs=` line and the dump's ring.
About 30 min a version.

## 8. Relation to GrapheneOS

- **What follows GrapheneOS already:**
  - design 125's Apple Wi-Fi lookup: its request and answer format, the cache's shape, `normalizeBssid`;
  - the oldest result's time for a Wi-Fi fix;
  - design 125b's cell logic from GrapheneOS's NetworkLocation at 474472e: the per-axis median reference that drops a
    cell further than its range from the median, the `1/r^2` weighting, and every identified cell used. That is the
    cell outlier handling we inherited.
- **Wi-Fi is our own.** We did **not** take GrapheneOS's Wi-Fi estimator: its RANSAC was left for later, design 125
  A10. Our outlier handling there is the complete-link cluster with its majority of networks, the per-band move, the
  two-move block and the stale-scan guard. It comes from the research into microG, Local NLP Backend and Déjà Vu
  (design 125 revision 3).
- **Tonight's outliers are outside what GrapheneOS covers.** Its NetworkLocation is a network provider: it never
  chooses between GPS and Wi-Fi, and it keeps no trail. That choice belongs to the platform's fused provider. AOSP's
  `chooseBestLocation` takes a fix more than 11 s newer, else the lower claimed accuracy [aosp]. GrapheneOS keeps that
  rule; it is our rc.8 rule, and it picked ±66 over ±69. On a phone with Google services the fused provider is
  Google's own, and an app, Device Owner included, can't be the platform's network provider.
- **Reuse:** none of D1, D2 and D4 has a GrapheneOS rule to take. The median reference fits a set of emitters at one
  moment, not a choice between two fixes. If the Wi-Fi estimator is ever revisited, GrapheneOS's RANSAC is the first
  reference to read.

## 9. Open questions for the owner

- **Q1 What to build now.** (a) Nothing beyond 145. (b) The data step, D4's count and the extras fallback, with or
  right after rc.9. (c) Also D2 now.
  *Recommendation: (b).* It changes no decision and tells within two weeks whether D2 and D1 are worth it.
- **Q2 Held fixes on the server.** (a) Counted on the phone only. (b) Sent and stored, muted in the Locations list.
  *Recommendation: (a).*
- **Q3 Rev 1's still guard (D3) dropped.** (a) Agree. (b) Keep it with the scan condition, knowing it rarely fires.
  *Recommendation: (a).*
- **Q4 D4 after the data.** (a) Stay a count. (b) Also run GPS on a contradiction in `LEARNED_FIRST`, one GPS start
  each. *Recommendation: decide on the count;* if it is near zero, (a).
- **Q5 The router alone (145's Q4).** (a) Today's rule, as 145 has it. (b) D2 (b)'s run-on for a strong fix, after the
  data. (c) Hold weak GPS against the router alone too. *Recommendation: (b).* (c) leans on one router.
- **Q6 The review's server leave rule** (a Wi-Fi-alone fix may start but not confirm a leave). (a) With 146. (b) With
  the review's server freshness round. *Recommendation: (b).*

## 10. Design QA of rev 1 (2H 5M 4L), all taken

- **H1** 16:15 is a weak-GPS case with no link check: §0, §1.1 and §1.2 say so. D2 (b) covers the router alone with a
  run-on, and the 2-network gap is stated. The premise is reworked: one case in the log, at home; none away from home.
- **H2** D3 could show the old place as "still" after a missed ride: dropped (§3), with the corrected cost (one served
  interval and a GPS start, `capRetryMs`). Q3.
- **M1** 145 D7 covers rev 1's D1 (a) and the echo. D1 is now only another app's fix, inside 145's `passiveKeeps` as
  the one owner, after its own-echo span. Q1 and §7 are re-cut.
- **M2** The data step logs the distance to every Wi-Fi fix of the attempt with its class, anywhere. D4 is count-only.
- **M3** D4 counts a phone-only `router_disagreed`, never `wifi_disagreed`.
- **M4** The extras fallback (`uncounted_streams`, the dump's `extras=`), shared with 145's edge case. The gate uses
  the satellite feed, since `geo fix` gives `satellites=0`.
- **M5** "Strong within seconds" corrected. Open sky (max C/N0 >= 35) is never held, and the one-attempt delay is
  stated.
- **L1** The `fused` cause and the fence's poll are marked [assumed].
- **L2** D2 (a) is related to D15's learned contradiction and reuses `CONTRADICTION_WINDOW_MS`.
- **L3** Where the log lines are checked (§6).
- **L4** "14 and 16 (17 not runnable here)".

## 11. Build rev (2026-12-02, branch `loc-146-data`; code QA taken)

The owner approved Q1 (b), Q2 (a) and Q3 (a) on 2026-11-30. Built: the data step, D4's count and the extras fallback.
Also built: 145's keep for the satellite fixes no attempt of ours weighs (the passive feed, the kept slot, the
last-known fallback), after a finding on the owner's Jelly. Launcher only. No server, contract or upload change.
Nothing new reaches the report or the PWA. No coordinate, name or address is logged or stored.

**What was built**
- **Data step** (§6). Pure rules are in `places/GpsVsPlan.kt`; the store is `places/GpsVs.kt`.
  - Each attempt's weighed GPS fix (the keep's pick) is paired with every Wi-Fi fix the attempt judged, logged as its
    own line: `WifiPlaces: gps vs=link/fix/n3:d170x,apple/n4:d20 sig=.. plan=..`. It is not appended to `gps fixes=`:
    the Wi-Fi fixes are judged beside the stream and are known only at the keep.
  - Classes: `link/<rest>`, `router` (`router/fix` when its neighbours made a fix), `own` and `apple` (`/gnss` when
    gnss-checked). Distances are rounded to 10 m; `x` means outside both accuracies.
  - The ring holds the last 500 pairs, sealed like design 134's (`gps_vs_ring_v1`, `StillPrints.read`/`write`),
    cleared with the table, never sent. When the ring can't be read now, nothing is numbered or kept.
  - A later attempt's fresh fix judges a pair: `gps|wifi|both|neither`, plus whether that fix was GPS. Design 134
    D11's rule: unjudged after a fire, a boot, 24 h or a fix coarser than 100 m. Pending positions stay in memory only.
  - Dump: `dumpsys activity service ..CommandListenerService gps-vs`.
- **D4.** In `judged`, a Wi-Fi fix whose centre lies more than its accuracy outside **every** zone the connected router
  holds a link to (`zoneLink`; overlapping zones count once) counts `router_disagreed`, once per attempt
  (`routerDisagrees`). It is never `wifi_disagreed`, and nothing else changes.
- **Extras fallback.**
  - A GPS stream with fixes of which **none carries the `satellites` key** adds to `uncounted_streams`; any fix
    carrying it, `0` included, resets it (`extrasSeen`). The Jelly's 0/0/0 first fix carries the key, so a one-fix
    indoor stream never counts (code QA H1: counting `0` would have switched 145 off on the Jelly itself).
  - At 20 (`UNCOUNTED_STREAMS_OFF`), `keepBetter`/`attemptKeep` take `extras = false`: 145's D1 and D3 hold nothing,
    the choice is by accuracy, GPS_FIRST keeps GPS when it came (145 §8.6's switch). The passive rule reads it too.
  - The counters live in CE prefs `gps_vs`, are shown in the dump and are cleared with the table. Logged
    `gps extras absent uncounted_streams=N` / `gps extras back`.
  - 145's D8 (`teachKeeps`) is not switched: on such a phone the teaching fix never teaches anyway.

**The passive feed bypassed 145 (the owner's Jelly, Android 16, 2026-12-01)**
- What happened: a passive `gps` fix of ±119 m, `sig=0/0/0`, came while the phone was connected to the home router
  with a link-checked Wi-Fi fix reported. It was kept, and the next heartbeat reported it (`KEPT`).
- Cause: `PassiveFixes.offer` judged a passive fix only by `passiveFixWorth` (newer, <= 200 m, mock).
- Fix: the pure `passiveRefusal`, which calls 145's own `keepBetter` (not a fork). It applies with the network
  provider off, to a `gps` fix, and reads whether the router connected now holds a link to a zone whose radius
  contains the reported (cached) fix's centre (`RouterHolds`):
  - **YES, the reported fix a link Wi-Fi fix** (`vibb_wifi`/`vibb_apple`, `check=link`; `reportedLink`): 145's keep
    with the link fix's D3 support. An uncounted fix is refused (`nosat`); a weak one against a supported link fix
    (`weak`); otherwise by accuracy (`accuracy`); a strong one wins, and far off it overrules.
  - **YES, any other reported fix** (code QA M1: arriving home, a weak GPS fix may be the reported one): D1 at least,
    an uncounted fix is never kept.
  - **UNREADABLE** (the connection redacted after the callback, a read that threw, or the table's keys not open; code
    QA L1): against a link fix D1 still holds - fail closed. Otherwise as before.
  - **NO**: as before. Off the router the reported fix is a past fix, and a newer fix beats it (AOSP's recency). A phone
    without a Wi-Fi places key reads NO: the check never makes one (verification L5).
- **The support persists** (code QA M3): a link fix reported carries it in the `vibb_supported` extra
  (`withFixSupported`), stored with the cached and kept fix (`CachedFix.supported`, `QueuedFix.supported`, never
  sent). A new process weighs as the attempt did.
- Where it runs:
  - `offer`, after `passiveFixWorth` says KEEP: `ZoneWatch: Passive fix dropped reason=nosat|weak|accuracy sig=..`,
    counted `passive_held`.
  - Every sync with zones, before the heartbeat reads the kept slot (`WifiPlaces.keptRefused`): a kept fix refused now
    is removed (`LocateCommands.dropKept`, only that fix), so neither a `KEPT` beat nor a crossing promotes it. This
    covers a fix kept before the link fix came (a Wi-Fi fix carries its oldest result's time). The kept slot stores
    the `satellites` extra for it.
  - The last-known fallback (code QA M2): another app's last `gps` fix - often the passive fix just refused - goes
    through the same rule and the same read as the passive feed (`lastKnownRefused`, the callback when redacted) after
    the mock and reportable filters, before it can be cached.
  - The kept slot's other readers (code QA L3): the shutdown's record, the router fix's continuity gate and the fence's
    verdict read it through `keptChecked` / `newestKnownChecked` - the kept fix only when the rule doesn't refuse it
    now, on the plain read (they can't wait for the callback). Read only; the next sync drops it.
- Known limit (code QA L2): a mesh node or a band whose BSSID has no link of its own (no confirmation, no learned
  router row) reads as NO, and the passive feed works as before there. Inherent to the link; the next attempt weighs.

**Decided where the note was open**
- The `vs=` data is its own line. The ring adds the Wi-Fi accuracy and whether the next fix was GPS.
- "In hand" for the passive rule is the connection (the router still holds the reported fix's zone), not a time
  window. An uncounted passive fix against an unchecked Wi-Fi fix off a linked router is still kept.
- D1 as written in §3 (another app's weak GPS at home) is covered by the rule above with 145's thresholds. D2 is not
  built.

**Versions.** No API above 34, so there is no SDK gate.
- `Location.getExtras()` (`satellites`, `maxCn0`), the passive provider, `getLastKnownLocation` and the
  location-info callback (design 134 D25) behave alike on 14-17 for this use, per 145 §9. The extras fallback covers a
  vendor or version without the `satellites` key.
- Unit tests only: no emulator round (not approved), and 17 isn't runnable on this host. The real check is the
  owner's Jelly (16): `adb logcat -s WifiPlaces ZoneWatch` for `Passive|Kept|Last-known fix dropped` and `gps vs=`,
  and the `gps-vs` dump after a week.

**Tests.** `GpsVsTest`: `reportedLink` by table; the passive rows (the Jelly's no-sat ±119 refused, a missing extra
too; strong kept, strong far off overrules; weak refused against a supported link fix, by accuracy against the router
alone; M1's other reported fix; L1's unreadable connection; router gone, `fused`, the fallback); H1's one-fix 0/0/0
stream; D4 with overlapping zones; the pairs, the outcome, the ring codec and cap, the dump; by source the glue and a
log scan of the new files. `PlacesTest` and `PowerEventsTest` pins follow the changed lines.

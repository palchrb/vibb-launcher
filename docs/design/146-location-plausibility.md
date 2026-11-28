# 146 - Location plausibility: what is left after 145, and whether to build it

Status: design and assessment, 2026-11-28 night (PLAN 1s), branch `worktree-agent-adc042243a0edb6b8`. Docs only; no
code, not gated, no design QA yet. The owner (2026-11-28): "ta design og vurdering av den større løsningen i natt".
Read against `main` b9bc1967c, with design 145 (PLAN 1r, the narrow fix for rc.9) **assumed built** as PLAN 1r words it.
145's own note was not on disk when this was written; where 146 depends on a detail of 145, it says so (§1.3).

Marks: **[log]** the Jelly Star's `WifiPlaces` log of 2026-11-28 with the server rows of the same minutes (Android 16,
rc.8, Google Location Accuracy off; kept outside the repo); **[code]** this repo at b9bc1967c; **[aosp]** AOSP's
`FusedLocationProvider.java` (frameworks/base `packages/FusedLocation`, read 2026-11-28); **[assumed]** not checked.

## 0. Plain-language summary

- Tonight's outliers were our own choice between GPS and Wi-Fi, and 145 fixes that choice: with the home router
  confirming the Wi-Fi fix, weak indoor GPS no longer wins, and the `fused` echo is gone. **Most of the value is in 145.**
- One hole of the same kind may stay open: our own GPS fixes come back through the passive feed as `gps`, land in the
  kept slot and are reported at the next crossing or kept beat, past the attempt that just turned them down (§1.3).
  If 145 doesn't close it, D1 does (S). This is the one part I would build soon.
- What stays after that: weak indoor GPS where no router confirms the Wi-Fi (school, a friend's home), and the first
  fix of a GPS stream, which carries no satellite count. **The log has no example of these**, so how often they happen
  is unknown.
- 146 proposes four small phone rules (D1-D4) and no server layer. The rules never hide a real departure: strong GPS
  always passes, and a fix that is held back is held only while something says the phone is where it was.
- Cost: launcher only, S each, about M in all. No server, contract or UI change.
- **Recommendation:** build the data line (§6) and D1 with 145 or just after it. Hold D2-D4 until one or two weeks of
  data show weak GPS that disagrees with Wi-Fi away from home. Don't build a server-side trail filter or any
  muted-outlier UI now.

## 1. What 145 fixes and what it doesn't

### 1.1 What happened [log]

| When (CET) | Attempt | What won | Why |
|---|---|---|---|
| 06:24 | `TOGETHER` (heartbeat after a move) | `gps` ±66, `sig=0/0/0` | `keepBetter` -> `gpsWins`: GPS at equal or better accuracy (66 <= 69) beat a router-confirmed Wi-Fi fix |
| 06:26:27 | `GPS_FIRST` (a crossing's confirm) | `gps` ±131, 4-5 satellites | `attemptKeep`: GPS_FIRST keeps any GPS that came |
| 06:26:54 | (passive) | `fused` ±81, ~170 m out | our own stream's last fix (6 sats @80) echoed through `fused` into the passive feed, then promoted to the reported fix by the crossing's sync |
| 16:11-16:15 | `TOGETHER`, `GPS_FIRST` | `gps` ±47 (10 sats), ±63 | the same two rules, against link-checked ±60 |

In every case the phone lay at home, connected to the confirmed home router, and a `link`-checked Wi-Fi fix was in
hand. Nothing failed in Android; we picked the wrong fix.

### 1.2 Scenarios after 145

| Scenario | After 145 | Left for 146? |
|---|---|---|
| At home, router confirmed, weak indoor GPS | Wi-Fi kept, GPS only when strong | No |
| The `fused` echo (network provider off) | Dropped from the passive feed | The `gps` echo of the same stream: see 1.3 |
| Indoors at school or a friend's, **no router link**, a learned or Apple Wi-Fi fix of >= 3 networks, weak GPS of 4-10 satellites | Old rule: the lower claimed accuracy wins | Yes - D2 |
| The same, but only GPS (no Wi-Fi fix: unknown APs, Apple off, Wi-Fi scanning off) | GPS reported, nothing to compare in the attempt | Partly - D3 while `STILL`; otherwise nothing to judge against |
| The first fix of a stream with no satellite count, no Wi-Fi fix to compare | Reported as any GPS fix | Small - folded into D3's "weak" |
| Outdoors on the move, GPS strong | Reported | No: it must pass, and does |
| City multipath outdoors: many satellites, 30-80 m off, one fix | Reported (strong by count) | Not by 146: no rule on the phone can tell it from a real turn; the trail is off by default (§4) |
| Connected to a zone's router while the learned Wi-Fi fix is outside that zone | Reported unchecked; on the server a Wi-Fi fix outside counts as fine | Yes - D4 |
| Google Location Accuracy on | Google's fused provider decides; Vibb's Wi-Fi places don't run | No: out of scope |

### 1.3 The passive `gps` echo (check against 145)

Android's passive provider delivers every fix of every provider, ours included. `PassiveFixes.offer`
(`zones/ZoneSensors.kt`) puts a passive fix into the kept slot when it is at most 200 m and **newer than the newest
fix known** (`passiveFixWorth`) [code]. A kept Wi-Fi fix carries the time of its **oldest** scan result
(design 125 D9), so the GPS stream's last fix of the same attempt is newer, and it passes. A crossing's sync
(`ZoneSeries`, `MdmSyncWorker`: `beat == KEPT || crossing`) or the next `KEPT` beat then promotes it (`promoteKept`)
[code]. That is how the 06:26:54 row got in, by way of `fused`. PLAN 1r drops `fused` only. Unless 145 also keeps our own
`gps` echo out of the kept slot, the 06:26 window shows the same outlier again under `gps`, with 6 satellites @80.
**D1 is written for that case; if 145 already covers it, D1 falls away.** The same rule also judges another app's
GPS fixes and the fence's own GPS poll, which reach the kept slot the same way.

Two more things 145's build should confirm, not 146's: that `LOCATE` (which shares `keepBetter`) gets 145's rule too,
and that 145's "strong" is one pure predicate D1-D3 can reuse (§3).

### 1.4 How often it matters

- At home, the phone's most common still place, the router is confirmed: 145 covers it.
- Away from home, a GPS attempt runs only after a move (`MOVED`, `TOGETHER`), at a crossing (`GPS_FIRST`), at the 4-h
  cap try and the 24-h refresh while `STILL`, at a Locate and on low battery. A kid sitting in class is `STILL` and is
  mostly re-sent, so there are few attempts. The outlier windows are the minutes after the phone is picked up indoors.
- The trail is hidden by default (`locate::TRAILS`, "Ingen spor"); the parent sees the newest fix only. An outlier
  matters when it is the newest fix, until the next one replaces it: in tonight's log about 2-3 minutes in the
  morning and up to 2 minutes in the afternoon.
- Zone events have their own guard: two sure fixes 60 s apart, each surely outside by its own accuracy
  (`zones::step`), and a Wi-Fi fix alone never starts an arrival (design 131). A single outlier never raises a
  "left"; two in a row that are both surely outside could. No false departure was reported tonight.

So the honest size of what is left: an occasional wrong dot for a few minutes, away from home, after the phone is
picked up indoors. It is worth measuring before it is worth building.

## 2. Where the layer lives

| | Phone | Server |
|---|---|---|
| Knows | satellites, max/mean C/N0, the stream's fixes one by one, the scan, the connected router, the motion sensor, the attempt's Wi-Fi fix | the history, provider, accuracy, `fix_check`, `still_since`; the parent's page |
| Doesn't know | what comes after (it judges now) | satellites, C/N0, the router, the sensor (beyond `still`) |
| When it judges | before the fix is reported: nothing wrong ever reaches the map | after: the newest fix can only be judged once the next fix comes, so the dot is wrong until then |
| Cost | pure rules beside `keepBetter`/`attemptKeep`, `PlacesTest` rows | a column or a view, and every reader of `device_locations` (about 20 queries in `server/src` [code]: Locate, the trail, the zones, the weather, zone networks' "surely outside") taught to skip a muted row - easy to miss one |

**Recommendation: the phone.** The outliers are made at the moment of choosing, and only the phone has the facts
that separate them. A server filter would fix the trail after the fact, would never fix the newest dot in time, and
would spread one rule over many queries. The server keeps what it already does (the pair rule, the coarse rule,
design 131's Wi-Fi-alone rule), and 146 adds nothing there.

## 3. The rules

One predicate is shared by all four: **strong** = 145's bar for a GPS fix that may beat a link-checked Wi-Fi fix
(satellites in the extras, at or near the teaching bar). **Weak** = a `gps` fix that isn't strong, including one with
no satellite count. Every rule below lets a strong fix through unchanged. None holds a fix while the phone is moving
by the sensor's word, and none drops one silently (each holds back and counts).

**D1. The passive feed passes the attempt's judge** (phone, S). A passive fix enters the kept slot only when it would
have been kept against the anchor: (a) a `gps` fix whose elapsed time lies inside one of our own attempts' GPS
windows is ours, already judged - never kept (the attempt's choice stands); (b) any other weak `gps` fix, while the
phone is connected to the router that link-checked the newest Wi-Fi fix of the last 10 min, and lying outside that
fix's circle plus its own accuracy, is not kept (counted `passive_held`). The teaching path (`offerPassive`) is
unchanged: it has its own bar.
*Evidence:* 1.3, the 06:26:54 row. *Never:* a strong passive fix is kept as today; with no router link, (b) does nothing.

**D2. A Wi-Fi fix of three networks or more is an anchor too** (phone, S). In `keepBetter` (TOGETHER, LOCATE) and in
`GPS_FIRST`, a weak GPS fix does not beat a fresh Wi-Fi fix (own or Apple) of >= 3 networks from the same attempt's
scan when it lies outside both accuracies of it; the Wi-Fi fix is kept unchecked, the attempt counts `weak_gps_held`.
When they agree, the usual choice by accuracy stands. 145's rule against a link-checked fix stays as it is; D2 extends
it, with the bar set by data (§6).
*Evidence:* the same mechanism as tonight's, without the router: a fresh scan that hears three placed networks says the
phone is within their reach, of the order of 100 m; a weak GPS fix 150 m off and claiming ±60 is the indoor pattern
tonight's log shows. No away-from-home case is in the log yet. *Never:* it can't hide a walk away - outdoors GPS is
strong within seconds (the log's outdoor streams reach 9-18 satellites at 35-39 dB-Hz max), and once
fewer than three placed networks are heard D2 no longer applies.

**D3. While still, a weak GPS fix alone doesn't move the phone** (phone, S). In a cap try or the 24-h refresh
(not a Locate, not the low-battery fix), while `motion` is `STILL` with a vouch that qualifies
(`stillVouchQualifies`: satellites of teaching quality or a checked fix), a weak GPS fix with no Wi-Fi fix in the
attempt, further than both accuracies + 50 m from the vouch, is **held**: the try counts as failed (the existing
cap-fail path re-sends the vouch with `still`), the fix is kept in memory, and the event is counted. The next try
releases it: a fix that agrees with the held one (within both accuracies) is reported, and D7's contradiction is
counted as if the fix had come at once. One that agrees with the vouch drops the held fix.
*Evidence:* design 131 already does this for an unchecked Wi-Fi fix; GPS has no such guard and the Jelly's indoor GPS
claims ±50-130 m while off by more. Rare: GPS runs while still only every 4 h. *Never:* a strong fix passes and is a D7
contradiction as today; a fire ends `STILL` and with it D3; two consistent fixes pass; the parent's Locate is never held.
The first stream fix with no satellite count (the Jelly's "0/0/0" on nearly every stream) is weak here by definition,
and so never moves a still phone on its own.

**D4. Connected to a zone's router, a Wi-Fi fix outside that zone is a contradiction** (phone, S). When the connected
router holds a link to zone Z (a parent's confirmation or a learned link, design 138's `routerOf`) and the attempt's
Wi-Fi fix is surely outside Z: counted `router_disagreed` (into `wifi_disagreed`'s rise), and GPS runs, in
`LEARNED_FIRST` too. A strong GPS fix decides; without one the Wi-Fi fix is reported unchecked, as today. The router fix
never replaces it (one router is one witness; the fix of several networks stays the evidence).
*Evidence:* a contradiction in our own evidence that today passes silently. *Never:* it reports nothing less than
today; it only adds a GPS try and a count.

**Not proposed:** a server-side spike filter for the trail (an out-and-back fix with impossible speed between agreeing
neighbours - only the trail, hidden by default, gains); a consistency window that delays every report by minutes (it
would delay a real departure); per-source weights beyond "strong/weak" (the data doesn't support finer classes yet).

### 3.1 Why a real departure always shows

1. A strong GPS fix is never held by any rule (and still overrules a far Wi-Fi fix, `gpsOverrules`).
2. D1 (b) and D4 hold only while connected to the zone's router; leaving the house drops the connection within its
   range. D3 holds only while the motion sensor says still; a walk fires it. D2 holds only while three placed networks
   are heard in the same scan.
3. A held fix is released by a second fix that agrees with it (D3) or is weighed again at the next attempt (D1, D2:
   nothing is carried over, the next scan decides).
4. The server's rules are untouched: whatever is reported is judged as today.
The gap in this guarantee: a ride the sensor misses (design 124's "moving car") with only weak GPS all the way, which
can't happen outdoors in practice. D3 then delays the change by one try (4 h at worst), and 124's 24-h ceiling bounds it.
That is the cost to name to the owner (Q3).

## 4. What the parent sees

Nothing new. A fix that is held back is not reported, so the map, the newest dot, "Here now" and the trail are as
they are, with fewer wrong dots. No word, no line and no (i): a held fix is the system working, not something wrong
("speak only when something is wrong", `CLAUDE.md`). The counts go to the phone's log and dumpsys, not to the PWA.

The owner's idea of keeping outliers in the database and drawing them muted is possible (send the held fix with a
flag, store it in a column, leave it out of the newest fix, the zones and the trail line, show it as a grey dot in the
Locations list with an (i)). It costs a contract key, a migration and changes to every `device_locations` reader. What
it gives is the owner's own check of the rules, which §6's counts give on the phone for much less. Q2.

## 5. Relation to the location stack review (2026-11-26)

- **Absorbs** the review's connected-router contradiction item, its phone half (D4). The server half (a Wi-Fi-alone fix
  may start but not confirm a leave) stays with the review: it changes the zone rule's timing and belongs with the
  server freshness work.
- **Shares a predicate with** the review's teach-consistency item: "strong" (§3) and §6's distance data are exactly
  what a stricter teaching bar needs. The teach rules themselves (a teach that would move many trusted rows at once, a
  second consistent fix before a teach) stay with the review; 146 doesn't touch teaching.
- **Stays separate:** the order of the link check and the jump gate; the server freshness rules (`still_by`, one fresh
  rule for Seen and Here now); a router-only check class that never starts an arrival; "Hasn't moved since" for a phone
  left at home (a product choice); and the simplification of dead paths. 146 hooks only into `keepBetter`/`attemptKeep`,
  the passive keep and the cap try, none of which that simplification deletes; doing the simplification first would
  not change 146.

## 6. Data before thresholds

What the log shows (`sig` = satellites/maxC/N0/meanC/N0@accuracy):

| Fixes | Satellites | max C/N0 | mean C/N0 | Claimed |
|---|---|---|---|---|
| Indoor, at home, wrong (06:24-06:27) | 0, 4-8 | 27-29 | 21-23 | ±66-184 |
| Indoor, at home, wrong (16:11-16:15) | 6-10 | 28-31 | 24-27 | ±47-131 |
| Indoor-looking, taught (16:13:52, 16:14:27) | 7-13 | 29-32 | 23-26 | ±13-18 (error unknown) |
| Outdoor-looking (16:08, 16:17, 16:23; 11-24 23:03) | 9-18 | 35-39 | 26-29 | ±14-35 |

Mean C/N0 doesn't separate them; max C/N0 (around 33 dB-Hz) and the satellite count look better, but the sample is
four windows on one phone. Two fixes at 13 satellites and ±13 passed the teaching bar indoors, and whether they were
right is unknown. That matters to the review's teach item as much as to 146.
The first fix of nearly every stream carries no satellite count. Most likely the extras come from the last GNSS
status and none has come yet at the first fix [assumed; read AOSP's `GnssLocationProvider` before using it]. So "0" means
unknown, not none. Two such first fixes claimed ±7 and ±18 and were followed by agreeing fixes.

**The cheap way to learn more (phone only, no new upload):**
- In every attempt that has a `link`-checked Wi-Fi fix, the `gps fixes=` line gains per fix its distance from that
  fix, rounded to 10 m, and whether it lies outside both accuracies: `sig=6/29/27@100:d140x`. At home the confirmed
  router makes this a labelled sample every time the phone is picked up. No coordinates, no names.
- A dumpsys section beside design 134's (`... still-print`): a ring of the last 500 such pairs (satellites, max C/N0,
  claimed accuracy, rounded distance, outside yes/no, plan), and counts by class, sealed like the print's ring and
  never sent. One `adb shell dumpsys` gives the owner a table a week later.
- The counters D1-D4 add (`passive_held`, `weak_gps_held`, `still_held`, `router_disagreed`) go into the same dump,
  and into the status report only if the owner wants them on the PWA (not proposed).
- The data step can go into rc.9 with 145: it changes no decision.

## 7. Size, versions, tests, gate

| Part | Where | Size |
|---|---|---|
| Data line and dumpsys ring (§6) | `WifiPlaces`, `CommandListenerService.dump` | S-M (the ring like `StillPrints`) |
| D1 passive judge | `PassiveFixes.offer`, a pure `passiveKeep` in `ZonePlan` | S |
| D2 multi-network anchor | `keepBetter`, `attemptKeep` | S |
| D3 still guard | `attemptKeep` / the cap-try path, `MotionFlags` held fix in memory | S |
| D4 router contradiction | `judged`, `runsGps` | S |
| Server, contracts, PWA | none | - |

**Versions:** the passive provider's delivery of our own fixes and the `satellites`/`maxCn0`/`meanCn0` extras are
platform behaviour: check on Android 14 (the emulator) and 16 (the Jelly Star); no API above 34 is needed. The
significant-motion sensor and `getConnectionInfo()` are as designs 124 and 134 checked them.

**Tests:** `PlacesTest` rows in `wifi_places.json` - for each D, the hold, the strong pass, the agreeing pair, and the
departure (sensor fired / router gone / two networks left); a `ZonePlanTest` row for `passiveKeep` with our own window;
the log lines checked as `PlacesTest` already checks every `Log` call in `places/` (no coordinates).

**Emulator gate (sketch, lean; only with the owner's OK for an emulator round):** Android 14 and 16. The debug hooks
(`PlacesDebugReceiver`: a made-up scan and connection, `--es motion`) plus `geo fix` with a satellite count.
(a) link fix at home, `geo fix` 200 m off with 4 satellites -> Wi-Fi kept, the passive echo not kept, the next crossing
reports the Wi-Fi fix; (b) 600 m off with 12 satellites at ±10 -> GPS kept; (c) `STILL`, no scan, weak fix far -> held,
the second agreeing try reports it; (d) motion fire and a strong fix walking away -> reported at once. About 30 min a
version.

## 8. Relation to GrapheneOS

- **What follows GrapheneOS already:** design 125's Apple Wi-Fi lookup (its request and answer format, the cache's
  shape, `normalizeBssid`), the oldest result's time for a Wi-Fi fix, and design 125b's cell logic from GrapheneOS's
  NetworkLocation at 474472e: the per-axis median reference that drops a cell further than its range from the median,
  the `1/r^2` weighting, every identified cell used. That is the cell outlier handling we inherited. For Wi-Fi we
  did **not** take GrapheneOS's estimator (its RANSAC was left for later, design 125 A10): our own outlier handling
  is the complete-link cluster with its majority of networks, the per-band move and the two-move block, and the
  stale-scan guard (from the research into microG, Local NLP Backend and Déjà Vu, design 125 revision 3).
- **Tonight's outliers are outside what GrapheneOS covers.** GrapheneOS's NetworkLocation is a network location
  provider: it gives Wi-Fi and cell fixes and never chooses between GPS and Wi-Fi, and it keeps no trail. That choice
  is the platform's fused provider's. AOSP's `FusedLocationProvider.chooseBestLocation` takes the newer fix when it is
  more than 11 s newer, else the lower claimed accuracy [aosp]; GrapheneOS keeps that rule unchanged. That is the
  rule our old `gpsWins` matches, and it is what picked the ±66 GPS fix over the ±69 Wi-Fi fix. On a phone with Google
  services the fused provider is Google's own. An app, Device Owner included, can't be the platform's network provider.
- **Reuse:** none of D1-D4 has a GrapheneOS rule to take. The one candidate, the median reference, fits a set of
  emitters at one moment, not a choice between two fixes, and D2's "three networks" leans on our cluster, which
  already rejects the odd emitter. If the Wi-Fi estimator is ever revisited, GrapheneOS's RANSAC is the reference to
  read first.

## 9. Open questions for the owner

- **Q1 What to build now.** (a) Nothing beyond 145; (b) the data step and D1 with 145 or right after; (c) all of D1-D4.
  *Recommendation: (b).* D1 closes the same outlier as tonight's if 145 leaves the `gps` echo open; the data decides D2-D4.
- **Q2 Held fixes on the server.** (a) Counted on the phone only; (b) sent and stored, muted in the Locations list.
  *Recommendation: (a).* (b) touches every location query for an audit the dump gives for less.
- **Q3 D3's cost.** A ride the sensor misses, with only weak GPS, shows up one try (up to 4 h) later. (a) Accept;
  (b) skip D3. *Recommendation: decide after the data;* if weak GPS while still turns out rare, (b).
- **Q4 D4's extra GPS try.** A contradiction costs one GPS start in `LEARNED_FIRST`. (a) Yes; (b) count only.
  *Recommendation: (a)* when D2-D4 are built - it is rare by nature.
- **Q5 The review's server leave rule** (a Wi-Fi-alone fix may start but not confirm a leave). (a) With 146; (b) with
  the review's server freshness round. *Recommendation: (b).*

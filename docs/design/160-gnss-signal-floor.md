# Design 160: A GNSS signal floor - a weak satellite fix claims no more than 50 m

Status: design note, **revision 2**, 2026-12-14, on branch `design-160` (from `main` d97b14b96). Revision 1: 6293cb293.
Revision 2 takes the design QA of rev 1 (0H 4M 6L, all taken; §10). PLAN's inbox item "A GNSS signal floor", approved
by the owner 2026-12-14 ("Høres bra ut"), next after design 159's build. It also closes the older (4a) item of
2026-11-23 (an indoor fix of 5 satellites at 25/22 dB-Hz taught APs 30-40 m off; PLAN's (b): "a C/N0 floor for
teaching ... the same floor in the choice"). Launcher only: no server, contract, policy or migration change.

Marks: **[code]** this repo at d97b14b96; **[log]** the owner's Jelly Star trace of 2026-12-14 (Android 16, indoors at
home on the linked home router, read-only, the coordinator's reading) and the server row of the same minute;
**[145]**, **[146]** those designs' tables; **[aosp]** platform behaviour from memory, not re-read; **[assumed]** not
checked.

L paths are under `launcher/app/src/main/java/com/kidslauncher/mdm/`. `sig` is `satellites/maxCn0/meanCn0@accuracy`
(`WifiPlaces.signal`). "The claim" is the accuracy the platform gave; "the floored accuracy" is the one this design
uses.

## 0. Verdict

Buildable as approved, with corrections from the code (§1) and the design QA (§10):

1. **A pure floor** (`gnssAccuracyFloor`). A counted `gps` fix (`satellites` >= 1) is **weak** when it has fewer than 6
   satellites or a max C/N0 under 30 dB-Hz. Its floored accuracy is `max(claim, 50 m)`. Uncounted fixes stay as 145 D1
   has them. Both thresholds are provisional.
2. **Applied at the source.** Every `gps` Location that enters our decisions is copied with the floored accuracy, the
   claim and the signal riding along: our own stream, the passive feed, the last-known fallback and the precise path.
   - Teaching, "strong", the keep, the pick, the kept slot, the still vouch and the report all read the floored value.
     The PWA never shows ±8 for such a fix.
   - **Weakness is decided from the signal, never from the accuracy** (`gnssWeak`), so a fix re-read from storage
     judges the same.
3. **Three readers keep the claim on purpose:**
   - **the overrule** (D5): a far-off fix of >= 6 satellites still overrules a wrong Wi-Fi fix;
   - **the satellite check** (D4): a weak checker confirms only when it lies inside the Wi-Fi fix's own accuracy;
   - **the jump gate** (D4).
4. **A stream's uncounted first fix shares the sky of its first counted fix** (D3).
5. **The teaching run goes into 146's ring** as a `teach` pair (D6): its best fix against one side-effect-free learned
   fix from the teaching scan, taken against the table before the teach.

Not built: the 2-3 s extended teaching wait (D7), an AP purge (D8), the `GnssStatus` fallback (§5).

With the floor, the 09:20 fix doesn't teach, isn't kept on the linked router and isn't reported (§3).

Size: launcher **S-M**. Unit tests and the Jelly's check (§7); no emulator round of its own.

## 1. What the code says

- **"Strong" is the teaching bar, and nothing reads C/N0 [code].**
  - `teachRefusal` (`places/PlacesPlan.kt:387`) and `teachQuality`/`gpsStrong` (:1143, :1169) need `satellites >= 5`
    (`TEACH_SATELLITES_MIN`, :35) and `<= 25 m` (`TEACH_ACCURACY_MAX_M`, :29).
  - `maxCn0` is read only for the log (`WifiPlaces.signal`, :1105) and 146's ring (`WifiPlaces.pairs`, :1687).
- **The 09:20 path [code, log].** The teaching alarm (`onTeachAlarm`, :1951) runs `gpsTry(.., untilTeaches = true)`.
  - Its wait (`teachingOrFast`, :1433-1437) breaks on the first fix that `teaches`: `5/26/24@8`, about 13 s after the
    scan.
  - `teachWith` taught from it at full sighting weight (`accEff` = 8 m): 11 AP rows, 3 new.
  - `pick(strongFirst)` found it strong, so `teachKeeps` (:1977-1987) kept it without reading the router (145 D8).
  - The 09:22 `KEPT` beat reported it: server row `gps` ±8.0, `fix_check` NULL. The owner measured it 20+ m off.
- **The same fix wins elsewhere too [code]:**
  - `gpsWins` (:1041) lets ±8 beat any Wi-Fi fix (floor 30 m, `LEARNED_ACCURACY_FLOOR_M`);
  - `gpsOverrules` (:1158) lets it overrule a Wi-Fi fix 500 m+ away;
  - `stillVouchQualifies` (:1082) makes it a still vouch.
- **Where a `gps` Location enters [code]:**
  - `GpsStream.onLocationChanged` (`WifiPlaces.kt:1370`): every attempt (TOGETHER, LEARNED_FIRST, GPS_FIRST = the
    crossing's confirm, LOCATE = the parent's `locate`), the teaching fix, and with 159 the series check.
  - The passive feed: `PassiveFixes.offer` (`zones/ZoneSensors.kt:80`) to `offerPassive` (teach),
    `passiveRefused`, `keepFix`.
  - The last-known fallback (`LocateCommands.freshOrLastKnown`, :259-275).
  - With Google Location Accuracy on: `requestFreshFix` (:548), the one-shot `getCurrentLocation(gps)` (:589) of the
    precise path and `balancedFirst`.
  - With the network provider off, the sync always passes `places` (145 §5), so `locate` and the confirm are
    attempts.
- **`TeachFix` is built positionally outside `teachFix` [code]:**
  - `judged`'s `gnssNow` from `LastGnss` (`WifiPlaces.kt:1819`);
  - `stillVouchQualifies` (`PlacesPlan.kt:1084`);
  - `queuedTeachFix` (`WifiPlaces.kt:353`) for a kept fix;
  - the tests' JSON harness.

  `CachedFix` (`LocateCommands.kt:71`) and `QueuedFix` (`zones/ZonePlan.kt:211`) store `satellites` and the reported
  accuracy only. A rule that compared "accuracy against claim" would judge a re-read kept fix differently (QA M2).
- **`GNSS_CHECK_ACCURACY_M` is inclusive [code].** `gnssConfirms` (:1148) refuses only `acc > 50`, and `lastGnssWith`
  (:1255) keeps `acc <= 50`. A fix floored to exactly 50 would still pass both, with a 50 m radius instead of its
  claimed 8. So reading the floored value there would *widen* the check (D4).
- **Weak GPS checks Wi-Fi [code].** Where the keep holds a weak fix or lets a Wi-Fi fix win, `keepBetter`'s `wifi()`
  (`PlacesPlan.kt:1201`) still gives that Wi-Fi fix the `gnss` check from the stream's most accurate fix. So the floor
  turns some reports of weak GPS into Wi-Fi fixes *checked by* weak GPS (D4, §6).
- **The uncounted sibling [code, 145 D6].** The Jelly's first fix of nearly every stream is `0/0/0`. With no Wi-Fi fix
  in hand (or a refused one), `streamPick` takes the most accurate fix overall. After a floor, a stream
  `[0/0/0@9, 5/26/24@8]` would report the uncounted ±9 under the same sky (D3).
- **The extras switch is implied [code].** 146's `extras = false` comes after 20 streams with no `satellites` key. A
  counted fix carries that key, so a fix the floor can judge never meets the switch. The floor takes no
  `extrasPresent` parameter (D1).

## 2. Decisions

- **D1 - Weak, and its floor** (pure, `places/PlacesPlan.kt`):
  - `GNSS_WEAK_SATELLITES = 6`, `GNSS_WEAK_CN0 = 30` (dB-Hz), `GNSS_WEAK_FLOOR_M = 50f`, all provisional (§4).
  - `gnssWeak(satellites, maxCn0): Boolean?`:
    - `null` when uncounted (`satellites` missing or 0; 145 D1 decides those);
    - `true` when `satellites < 6`, or when `maxCn0` is present and under 30;
    - else `false`.
  - With `satellites` present and `maxCn0` missing, only the satellites half judges. That is the only "extras missing"
    case a counted fix can have.
  - `gnssAccuracyFloor(claim, satellites, maxCn0): Float?` is `max(claim, 50)` when weak, else the claim.
    - A missing accuracy stays missing.
    - It is idempotent: a floored copy floors to itself.
  - `maxCn0` is the platform's `int` extra: the strongest C/N0 among the satellites used in the fix [aosp].
- **D2 - At the source: the Location copy and `TeachFix`.**
  - **`WifiPlaces.floored(l: Location): Location`** (internal). For a `gps` fix that D1 floors upward it returns a copy
    (`Location(l)`, which keeps the extras, times, provider and mock flag). The copy has the floored accuracy, and the
    claim in a `vibb_claimed_m` float extra, like `vibb_check`/`vibb_supported`. Any other fix comes back as it is.
  - **It is called at:**
    - `GpsStream.onLocationChanged`: `fixes += floored(location)`, so the teaching wait, `teaching()` and `teachWith`
      see it mid-stream;
    - `PassiveFixes.offer`, first: before `offerPassive`, the drop reasons, `passiveFixWorth`, `passiveRefused` and
      `keepFix`;
    - the last-known fallback's candidates, before the filters;
    - `requestFreshFix`'s result (Google Location Accuracy on).
  - **One-shot reads are almost never floored** (QA L2):
    - `getCurrentLocation(gps)`, a one-fix passive delivery and a last-known fix are usually a stream's first fix,
      `0/0/0`;
    - D3 needs a counted fix in the same stream, so it can't reach a lone fix.

    These sites floor what they can. The places attempt (our own stream) is where the floor does its work.
  - **`TeachFix`** gains `maxCn0: Int?` and `claimedM: Float?`, plus `fun TeachFix.claim() = claimedM ?: accuracyM`.
    So a positional `TeachFix` (§1) reads its accuracy as its claim, which is right for `LastGnss`.
    - `teachFix(l)` (`WifiPlaces.kt:1087`) sets the claim from the extra (else the accuracy), and `accuracyM` to
      `gnssAccuracyFloor(claim, satellites, maxCn0)`.
    - A raw Location that skipped `floored` (a path added later) is still judged floored.
  - **Floored readers.** Every pure reader of `accuracyM` takes the floor with no change of its own:
    - `teachQuality`/`gpsStrong`, `teachKeeps`' strong;
    - `keepBetter`/`attemptKeep` (145 D3: a weak fix is held against a supported link; `gpsWins` at 50);
    - `streamPick`, `passiveRefusal`;
    - `pairings`' `accEff` (a weak fix never teaches anyway).
  - **`teachRefusal`** (QA L3): today's reasons are computed **on the claim** first: `provider`, `mock`, `coarse`,
    `nosat`, `fast`. Only when none applies does it check weakness: `gnssWeak(satellites, maxCn0) == true` -> `weak`.
    - So a 1-4 satellite fix stays `nosat`.
    - `weak` counts exactly the fixes the floor alone took out: `gps fixes=.. taught=false weak=N`.
  - **The kept slot** (QA M2):
    - `CachedFix` and `QueuedFix` gain `maxCn0` and `claimedM`, stored by `keepFix`;
    - `queuedTeachFix` builds the same `TeachFix` the Location did, so a re-read weak kept fix refuses as `weak`;
    - the `Kept fix dropped` line names `cn0=`;
    - no phone back-compat: an old row reads `null`.
  - **The still vouch:** `stillVouchQualifies` reads the reported (floored) accuracy, so a weak fix is never a still
    vouch (a cost, §4). No code change.
  - **The still print** (QA L5): `PRINT_ACCURACY_MAX_M = 50` is inclusive (`StillPlan.kt:142, 221`), so a weak fix
    still vouches a design 134 print at ±50. That is honest: the print stores the fix's accuracy, now the floored one.
- **D3 - A stream's uncounted fixes share its sky.** At `gpsTry`'s end, before `noteGnss`, the log and `GpsTry`, the
  stream's Locations pass `floorStream`. Its pure part is `streamWeak(signals): List<Boolean>`:
  - a counted fix uses its own `gnssWeak`;
  - an uncounted fix takes the verdict of the first counted fix after it, else of the last one before it;
  - a stream with no counted fix floors nothing (145 D1; the emulator, a phone without extras).

  An uncounted fix judged weak is copied with the floor and with the inherited signal, so `gnssWeak` reads it the same
  later. The uncounted fix is the stream's first second, on the same antenna under the same roof. Its extras say 0
  only because no satellite status had come yet (145 §9). The first counted fix, a second or two later, is the best
  witness of its sky. A stream of one uncounted fix (06:24's `0/0/0@66`) stays unknown, as today.
- **D4 - The satellite check: a weak checker confirms only inside the Wi-Fi fix's accuracy** (QA M4, the tighter
  rule).
  - `gnssConfirms` keeps today's bound, read on the claim (`claim <= 50`), and the window.
    - A non-weak checker: `d <= claim + W`, as today.
    - **A weak checker: `d <= W`.** Its own claim drops out of the radius. A weak fix may confirm a Wi-Fi fix only by
      lying inside it.
    - One pure line, by `gnssWeak(satellites, maxCn0)`.
  - **The carried check.** `LastGnss` gains `satellites` and `maxCn0`, and stores the claim (`lastGnssWith`).
    `judged`'s `gnssNow` (:1819) builds its `TeachFix` with them, so the carried check takes the same rule.
  - **Why not the floored radius:** a 50 m radius (`50 + W`) would let a weak fix certify Wi-Fi fixes it never agreed
    with today. A check certifies a Wi-Fi fix twice over: design 131's fine class, and design 159's GPS-backed start
    under its Q2 "yes" (§6).
  - **Why not no check at all:** see §9.
  - **A count** (QA M4): a `gnss` check from a weak checker logs `wifi fix check=gnss by=weak` (in `judged`, and at
    the keep when `wifi()` adds it). It counts `gnss_by_weak` in 146's counters (the `gps-vs` dump).
  - **The jump gate keeps the claim** (QA L1). `LastGnss` stores one accuracy, the claim, for both its readers.
    - In the jump gate (`jumpGate`; the router fix's `impossible` veto, `WifiPlaces.kt:1259`), the floored value
      would be the cautious one. A smaller accuracy makes more jumps look fast or impossible, so a weak fix's claim
      can send a Wi-Fi fix to GPS, or veto the router fix, a little more often than its truth would.
    - This is today's behaviour, kept for one stored value. "Never lends reach" holds for the check only.
- **D5 - What a weak fix then does** (the keep's order, 145 D5, unchanged):
  - **Teach:** never (`weak`). The wait runs on to a non-weak fix of <= 25 m, or to its bound (`GPS_MS`, 15 s, as
    today).
  - **Strong:** never. Against a supported link fix it is held (`gps held reason=weak`). On a linked router the
    teaching fix doesn't keep it (`teaching fix weak, not kept`, stamped for 145 D9).
  - **The overrule** (QA M3). `gpsOverrules` gates on today's quality **read on the claim**, with >= 6 satellites:
    `gps`, not mock in a release build, `claim <= 25`, `satellites >= GNSS_WEAK_SATELLITES`, C/N0 not read.
    - The distance term takes the floored accuracy: `d > max(500, 3 x (50 + W))` for a weak fix.
    - So a 13-satellite fix at 29 dB-Hz still overrules a Wi-Fi fix kilometres away (a wrong table, a moved router,
      a bad Apple answer), counted `wifi_disagreed`.
    - A 5-satellite fix can't (§4's cost).
  - **By accuracy:** a Wi-Fi fix under 50 m wins; at 50 m or more GPS wins (today's tie, `gpsWins`). Against the
    router alone (±60-90), a weak fix still wins, at ±50.
  - **Reported:** at ±50, or at its own claim when that is over 50. That covers the trail, Locate, the kept slot's
    `KEPT` beat, and with 159 the mirror and the server's zone rule (§6).
- **D6 - The teaching run in 146's ring** (QA M1).
  - **One learned fix per run, with no side effects.** Inside `gpsTry`, for the teaching run (`untilTeaches`) only:
    - **when it teaches:** right before `teachWith`, from the snapshot it has already awaited;
    - **when it doesn't:** after `stream.stop()`, so no GPS time is added, from `first` awaited at most
      `SCAN_WAIT_MS`;
    - computed as `hearing(.., remember = false)` -> `scanView` -> `learnedFix` against the table as it is before the
      teach, then the cell veto (`cellVetoes`, pure).

    That is what `lookup` (:850) computes, without its writes: the `touchSeen` save, `lastLearned`, `remember = true`
    and its `scan` line. It is always the **whole first scan**, taught or not, so the class holds one population.
    `GpsTry` carries it (`wifiBefore: LearnedFix?`). `onTeachAlarm` still cancels the snapshot after `gpsTry` (on
    `build-159`, inside `tryWithSlot`).
  - **The pair.** In `onTeachAlarm` the run's best fix (`pick(preferCounted, strongFirst)`, the one 145 D8 keeps or
    drops) is paired once with `wifiBefore` under a new id (`askIds.incrementAndGet()`). So a later attempt's fresh
    fix judges it (`vsRingAfterFix` judges only `askId < next.askId`). No learned fix: no pair; the `sig=` line already
    logs the run.
  - **The ring (QA L4):**
    - `vsPair` reads the **claim** for `gpsAccuracyM`, `outside` and `VsPending.gpsAccuracyM`
      (`GpsVsPlan.kt:165-182`), so old and new rows compare.
    - The flags byte gains **the value 4**, `floored`.
    - The plan byte gains a `teach` value: the ring's own `VsPlan`, the four plans plus `TEACH`, so `AttemptPlan`
      keeps its exhaustive `when`s.
    - The byte layout is unchanged, so `VS_FORMAT_VERSION` stays 1.
  - **Judging (QA L4).** A weak fresh fix judges no pending pair (`afterFreshFix`, `WifiPlaces.kt:1774`, skips
    `GpsVs.afterFix` for it). At ±50 its verdict would say little. The pairs wait for the next fresh fix and age to
    `unjudged` as today.
  - **Logs:** logcat `gps vs=own/n5:d30 sig=5/26/24@8>50 plan=TEACH` (upper case, as the attempts' `plan=TOGETHER`);
    the dump's `plan=teach sig=5/26@8f` (lower case, as every plan there).

  The distance is to a Wi-Fi fix, not to the truth; the owner's spot checks stay the ground truth.
- **D7 - No extended teaching wait** (item 4: wait 2-3 s past the first passing fix and keep the best). Not built:
  - the floor removes the trigger: the 09:20 wait no longer stops at `5/26/24@8`;
  - teaching has no "best" to pick. `teachWith` pairs each scan result with the teaching fix nearest in time (within
    `PAIR_STREAM_MS`, 1 s) and teaches from all of them. When the scan has no result within 1 s of the stream, the
    re-scan already keeps the stream running up to 8 s past the first passing fix (`gpsTry`, :1445-1452) [code]. The
    09:20 scan came about 13 s before the fix, so the re-scan most likely ran there [assumed];
  - the cost is 2-3 s of GNSS on every teaching run, for a benefit no labelled point shows.

  If the ring's `teach` pairs later show non-weak teaching fixes off by 20 m or more, that is a new design with data.
- **D8 - No AP purge.**
  - A row carries no teacher quality, so the rows the weak fixes taught can't be told apart.
  - Dilution heals them: every later strong teach moves a row's weighted centre. The 3 new rows of 09:20 are the
    exposed ones until then. Until they heal they can pull a Wi-Fi fix toward the weak fix's position (§6).
  - A full clear of the table is the owner's call: Location Off clears it (`WifiPlaces.clear`), and so does a new
    enrolment. Nothing new is built for it.
- **D9 - Logs** (no coordinates):
  - `signal()` shows the claim, plus `>50` when floored: `5/26/24@8>50`;
  - the `gps fixes=` line's `weak=N`;
  - `wifi fix check=gnss by=weak`;
  - D6's `plan=TEACH` pairs (`plan=teach` in the dump);
  - `Kept fix dropped ... cn0=`.

  All of it is built in `places/`, so `PlacesTest`'s log scan covers it.

- **D-extra - A fix that counts no satellite checks nothing** (added at the build, the coordinator's brief; the
  owner's log of 2026-12-14 19:23: `gps vs=apple/gnss/n6:d10 sig=0/0/0@33`, then `wifi fix check=gnss`).
  - Today `gnssConfirms` gives the `gnss` check from an uncounted fix. Under 159's Q2 a `gnss` check makes a GPS-backed
    start, so a 0-satellite fix could start a server-side arrival.
  - **The rule:** a fix whose extras carry `satellites` but count 0 never confirms (`gnssZeroCounted`), and is never
    `LastGnss`'s stored place (its speed stamp still counts, as a coarse fix's does). A fix with no `satellites` extra
    at all (a phone or version without them, 146's `extras=absent`) is checked as before.
  - **The stream's checker:** the keep's `gnss` check reads the most accurate fix that may check (`checkerPick`), so a
    0-satellite first fix no longer hides a counted sibling's check.
  - **A weak checker** (>= 1 satellite) follows D4: its claim at most 50 m, and only within the Wi-Fi fix's accuracy.
    An uncounted fix that took a weak sky (D3) carries that sky's signal, so it is a weak checker, not a 0-satellite one.
  - **Cost:** the 14 emulator's own GNSS (`satellites=0` on every `geo fix`) gives no `gnss` check any more; the debug
    feed's fixes (`--es gps`) still do. When the only recent satellite fixes count 0, the jump gate measures from an
    older stored place. A 0-satellite fix that is itself reported (no Wi-Fi fix, or a refused one) is still `gps` and
    still backs a server start - the older behaviour, out of scope here. Tests: `PlacesTest`'s D-extra rows and the
    `checks` row of an uncounted fix.
  - **A borrowed sky** (code QA L1, L2): a fix that took its stream's sky (D3, `TeachFix.sky`, kept in the slot) judges
    weak and checks as that sky (a weak checker, within W), but never counts as its own: teaching says `nosat`, it never
    overrules, and on a floored tie the pick and the checker take the fix with its own count. `gnss_by_weak` counts
    once an attempt, when its reported fix carries the weak check (L3).

## 3. The two cases, replayed

- **2026-12-14 09:20 (the teaching fix, at home on the linked router):**
  - `5/26/24@8` is weak on both halves and floored to ±50, so it doesn't teach and the wait runs on.
  - If no non-weak fix of <= 25 m comes within 15 s: `teaching fix none`, no AP rows.
  - The best fix is weak, and `onLinkedRouter` is true: `teaching fix weak, not kept`, stamped (145 D9).
  - The ring gets a `teach` pair: the fix against the home scan's learned fix.
  - The 09:22 `KEPT` beat has nothing to promote. The next `FIX` beat runs its own attempt:
    - a supported link fix holds the weak fix (`reason=weak`);
    - an unsupported Wi-Fi fix wins when under 50 m;
    - a Wi-Fi fix it keeps is `gnss`-checked by the weak fix only when that fix lies inside it.

    Nothing at ±8 reaches the server.
- **2026-11-23 07:57 (TOGETHER after rc.7's start, Apple ±81):** `5/25/22@8` is floored to ±50.
  - It doesn't teach (then: 4 APs, 2 new).
  - In the keep, ±50 against Apple's ±81 still wins by accuracy. GPS is reported at ±50 instead of ±8; it was 30-40 m
    off, so the claim now covers it.
  - That is the honest answer for one weak fix against a coarse Apple fix. 146's D2 (a), not built, would weigh it
    further.

## 4. The thresholds against every labelled point, and the costs

Labelled points: 145 §1-2, 146 §6, PLAN (4a) and the 09:20 trace. "Weak" is D1's verdict. The floored accuracy changes
only when the claim is under 50 m.

| Fix | Where | Label | < 6 sats | max < 30 | Weak | Floored |
|---|---|---|---|---|---|---|
| `5/26/24@8` | 12-14 09:20, teaching | **20+ m off** (measured) | yes | yes | **yes** | **50** |
| `5/25/22@8` | 11-23 07:57 | **30-40 m off** | yes | yes | **yes** | **50** |
| `13/29/23@14` | taught 11-24..28 [145 §2] | error unknown | no | yes | **yes** | **50 (the cost)** |
| `13/31/24@13` | 11-28 16:13:52 [145 Q3] | about right (the owner) | no | no | no | 13 |
| `7/32/26@18` | taught; a warm start [145 D6] | taught, kept | no | no | no | 18 |
| `22/34/28@21` | the brief's kept list | kept | no | no | no | 21 |
| `6/33/27@6` | warm start [145 D6] | position as its sibling's | no (6) | no | no | 6 |
| `13/34/28@24` | warm start [145 D6] | - | no | no | no | 24 |
| `11/33/29@35` | 16:23, outdoor-looking [146 §6] | - | no | no | no | 35 |
| `6/40/31@114`, `6/36/29@144` | outdoor first counted [146 §6] | outdoor | no | no | no | as claimed |
| `5/27/22@131`, `7/29/23@73`, `6/27/22@80` | won over the router [145 §1] | indoor, weak by claim | some | yes | yes | as claimed (over 50) |
| `10/31/25@47`, `12/30/24@63`, `11/32/25@38` | won over the router [145 §1] | indoor | no | no | no | as claimed (145 D3) |
| `0/0/0@66` | 11-28 06:24 | uncounted | - | - | `null` | 145 D1 |

- **Satellites < 6** is the only cut between the bad 5s and the known-good 6 (`6/33/27@6`) and 7 (`7/32/26@18`).
- **Max C/N0 < 30.** At 32 or more the cut would floor a fix the owner confirmed (`13/31/24@13`). At 26 or less it would
  miss the bad 26. 30 is the approved value and stays.
  - An option, not a change: `< 29` would spare `13/29/23@14` and still catch both bad points.
  - **Max C/N0 is the right statistic.** Mean C/N0 can't separate `13/31/24` (good) from `5/26/24` (bad): both are 24.
- **OR, as approved, not AND.** Each half alone catches both bad points. AND would spare `13/29/23@14`; OR floors it.
  The ring's `floored` rows with 6+ satellites (D6) show how often the C/N0 half fires alone. That is the data for
  `< 29` or AND.
- **What OR costs** (QA M3), for a fix weak by C/N0 alone (>= 6 satellites, under 30 dB-Hz):
  - it doesn't teach (`13/29/23@14`'s teach);
  - it is reported at ±50 instead of its claim;
  - it is no still vouch (`stillVouchQualifies`), so a still phone whose only fresh fix was such a fix has no vouch
    until a strong fix or a checked Wi-Fi fix comes;
  - it checks a Wi-Fi fix only inside the Wi-Fi fix's own accuracy (D4).

  The overrule is **not** lost: D5 keeps it on the claim for >= 6 satellites. For a fix weak by its satellites (5):
  - all of the above apply;
  - it can no longer overrule a Wi-Fi fix 500 m+ away; it still wins by accuracy against any unsupported Wi-Fi fix
    over 50 m.
- **The floor is no indoor detector.** Indoor fixes with 10-12 satellites at 30-32 dB-Hz are not weak. They are
  145/146's case, by their own coarse claims. The floor targets one corner: few or faint satellites claiming a tight
  accuracy.
- **50 m:** the two bad fixes were 20+ and 30-40 m off. Android's accuracy is a 68 % radius [aosp], so 50 covers both
  with room. It equals `GNSS_CHECK_ACCURACY_M` by value, but D4 keeps the two apart, so it is its own constant.
- **All provisional.** There are two bad points and one confirmed good one. The ring (D6), the `weak=` and
  `gnss_by_weak` counts and the Jelly's check (§7) decide any change.

## 5. Android 14-17

- **The extras** (`satellites`, `meanCn0`, `maxCn0`) come from the framework's `GnssLocationProvider`, set from the
  last satellite status, not from the vendor's HAL [145 §9, aosp].
  - The Jelly (16) shows them. 14 does the same in AOSP.
  - The 14 emulator's own GNSS always gives `satellites=0`, so nothing there is counted or floored.
  - 17 is unverified and isn't runnable on this host.
- **The extras lag** (QA L6). They describe the last satellite status before the fix, so a fix can carry the previous
  second's signal. At 1 Hz that is noise against these thresholds: no change.
- **A version or vendor without them** reads uncounted. The floor never fires there, and 146's `extras=absent` shows
  it in the `gps-vs` dump. On such a phone nothing teaches anyway (design 125's check 1), so the floor's absence costs
  only the report's honesty.
- **The `GnssStatus.Callback` fallback** (API 30, under minSdk 34, no gate) would compute the used-satellite count and
  max C/N0 itself during our own stream.
  - Not now: no phone we know of lacks the extras. It would be the floor's only Android glue (a callback per stream
    and its threading), testable only on a device.
  - Build it if a phone, 17 included, shows `extras=absent` or `gps uncounted fixes=N` lines. It would also restore
    teaching there.
- **`Location(Location)`** copies the extras bundle, times and the mock flag on every version (API 1), and
  `setAccuracy` and a float extra are API 1 too. No new API, no `SDK_INT` gate, nothing for lint's NewApi.
- **The passive feed and `getLastKnownLocation`** hand over the platform's `gps` Location with its extras on 14-17, with
  the fine permission we hold [145 §9].

## 6. With design 159 (being built on `build-159`)

- **The floor sits below 159.** 159's series check runs `WifiPlaces.attempt`, whose stream is `GpsStream`. Its fixes
  are floored before the keep, the report, `ZoneMirror` and the server see them. The mirror and the server read the
  same reported accuracy, so they can't diverge on it.
- **A sure fix.** The server's side is sure only when `d + a <= r` (inside) or `d - a >= r` (outside)
  (`server/src/zones.rs:190`, mirrored by `ZoneMirror`). A weak fix reported at ±50 is sure only 50 m deep, so a ±8
  claim 20-40 m off can no longer make a sure side at an edge. The server learns of the floor only this way: no wire
  change.
- **What moves to Wi-Fi** (QA M4). The floor turns some reports from weak GPS into Wi-Fi fixes, and the keep's
  `wifi()` gives those the `gnss` check from the same weak fix.
  - Under 159's Q2 "yes", such a fix is a **GPS-backed start at ±W** (the Wi-Fi fix's accuracy). So more `gnss` checks
    and more GPS-backed starts come from weak fixes than before. The `gnss_by_weak` count measures how many.
  - D4's tighter rule bounds it: the weak fix must lie inside the Wi-Fi fix.
  - **Residual, common-mode.** Rows taught by weak fixes before the floor (D8) can pull the Wi-Fi fix toward the weak
    fix's multipath position. Then the weak fix lies inside it and "confirms" it.
    - D4 doesn't remove this; dilution heals the rows over time.
    - The start still needs the Wi-Fi fix surely inside at ±W, and the arrival a second fix 1-10 min later.
- **A GPS-backed start from the weak fix itself.** A floored fix is still provider `gps`. It can start a pending side
  only when surely on it at ±50; its position is then about right (the bad fixes were 20-40 m off). Telling the server
  "weak" would need a wire field (§9).
- **NEWS** (159 D6) is decided by the mirror on the reported fix, so a floored fix is NEWS only when its ±50 starts or
  confirms.
- **The teaching fix.** 159 wraps `onTeachAlarm` in `PlacesSlot.tryWithSlot`. D6's learned fix lives in `gpsTry` and
  the pair in that block. Build after 159 merges.
- **Files both touch:**
  - `places/WifiPlaces.kt`: 159 puts the sync's attempt in `withSlot` and the teaching fix in `tryWithSlot`. 160
    changes `teachFix`, `signal`, `GpsStream`, `gpsTry`, `judged`'s `gnssNow` and log, `afterFreshFix`'s judging,
    `onTeachAlarm` and `floored`.
  - `server/LocateCommands.kt`: 159 adds `stampSeriesFetch`. 160 changes `CachedFix`, `keepFix`, the fallback and
    `requestFreshFix`.
  - `zones/ZonePlan.kt`: 159 changes `checkVerdict` and `CheckSeries`. 160 adds `QueuedFix.maxCn0`/`claimedM` only.
  - The notes `docs/notes/launcher/wifi-places.md` and `zones-and-power.md`.

  `zones/ZoneSensors.kt` is 160's alone.

## 7. Files, tests, the device check

**Launcher (S-M):**
- `places/PlacesPlan.kt`:
  - D1's constants, `gnssWeak`, `gnssAccuracyFloor`, D3's `streamWeak`;
  - `TeachFix.maxCn0`/`claimedM` and `claim()`;
  - `teachRefusal`'s `weak` after the claim's reasons;
  - `gpsOverrules`' gate on the claim (D5);
  - `gnssConfirms`' weak radius;
  - `LastGnss.satellites`/`maxCn0`.
- `places/WifiPlaces.kt`:
  - `floored`, `teachFix`, `signal`'s `>50`;
  - `GpsStream.onLocationChanged`; `floorStream` at `gpsTry`'s end;
  - `gpsTry`'s side-effect-free `wifiBefore` (D6);
  - `queuedTeachFix`;
  - `judged`'s `gnssNow` and its `by=weak`;
  - `afterFreshFix` skips the ring's judging for a weak fix;
  - `onTeachAlarm`'s `teach` pair.
- `places/GpsVsPlan.kt`: `vsPair` on the claim with `floored`, `VsPlan`, the flags value 4, `vsPairText`'s `f`,
  `VsCounts.gnssByWeak`.
- `places/GpsVs.kt`: the `gnss_by_weak` counter.
- `zones/ZoneSensors.kt`: `offer` floors first.
- `server/LocateCommands.kt`: `CachedFix.maxCn0`/`claimedM`, `keepFix`, the fallback's `floored`, `requestFreshFix`'s
  result.
- `zones/ZonePlan.kt`: `QueuedFix.maxCn0`/`claimedM`.
- Debug only, `PlacesDebugReceiver`:
  - the `gps` feed's optional 6th field `maxCn0` (default 38, as now);
  - its `meanCn0` becomes `min(32, maxCn0)`.
- Notes:
  - `wifi-places.md`: "Who teaches", 145's section ("strong" and the overrule under the floor), 131's check (the weak
    radius) and 146's ring (`teach`, `floored`, `gnss_by_weak`);
  - `zones-and-power.md`: the passive feed floors first;
  - `docs/testing/emulator.md`: E1 below, not run.

**Unit (pure, no Robolectric):**
- `PlacesTest`:
  - `gnssWeak`/`gnssAccuracyFloor` by §4's table, row for row;
  - the edges: 6 satellites and 30 dB-Hz not weak; `maxCn0` missing judged by satellites only; 0 or missing
    satellites `null`; no accuracy stays `null`; idempotence;
  - `streamWeak`: `[0@9, 5/26@8]` both weak; `[0@7, 6/33@6]` neither; `[0@66]` none; an uncounted fix after a weak one
    weak;
  - `teachRefusal`: 5/26@8 `weak`; a 4-satellite fix `nosat`; a claim of 30 `coarse`.
- `wifi_places.json` `checks` rows (through `attemptKeep`, 145's harness, with `cn0` and `claimed` fields):
  - 09:20's fix: not taught (`weak`), not strong, and `teachKeeps(false, linked = true)` is false;
  - TOGETHER against a supported link ±60: held, `weak`;
  - against the router alone ±86: GPS at ±50;
  - against own unchecked ±40: Wi-Fi; at ±50: GPS (the tie);
  - **the overrule:** `13/29/23@14` 3 km off overrules, `wifi_disagreed`; `5/26/24@8` 3 km off doesn't;
    `13/29/23@14` at 400 m doesn't (under `max(500, 3 x (50 + W))`);
  - GPS_FIRST against a supported link: held;
  - a strong `13/31/24@13`: wins as before.
- D4:
  - a non-weak checker claiming 8 checks a ±60 Wi-Fi fix at 60 m, as today;
  - a weak checker claiming 8 checks it at 55 m and not at 65 m;
  - a claim of 60 checks nothing;
  - **a `LastGnss` carried check still confirms:** a non-weak stored fix within its claim + W;
  - a weak stored fix only within W;
  - `lastGnssWith` stores the claim and the signal.
- M2's rows:
  - a weak kept fix re-read through `queuedTeachFix` refuses as `weak` and isn't strong;
  - a positional `TeachFix` without a claim reads its accuracy as its claim;
  - `stillVouchQualifies` is false for a floored fix.
- `GpsVsTest`:
  - `passiveRefusal` with a floored passive fix: `weak` against a supported link; kept by accuracy off the router at
    ±50;
  - the `teach` pair: the claim in all three places, `floored` set, its own id;
  - a weak next fix judges nothing;
  - the codec round-trips `TEACH` and the value 4;
  - `vsPairText`; the `gnss_by_weak` counter in the dump.
- Source asserts (as 145/146's glue rows):
  - `onLocationChanged` floors;
  - `gpsTry` calls `floorStream` before `noteGnss`, and computes `wifiBefore` with `remember = false` before
    `teachWith`;
  - `offer` floors before `passiveFixWorth`;
  - the fallback floors before its filters;
  - `requestFreshFix` floors;
  - `keepFix` stores `maxCn0` and `claimedM`;
  - `onTeachAlarm` records a `teach` pair with `askIds.incrementAndGet()`.

**The Jelly's check** (the coordinator's choice of Q1 (a), to be confirmed with the owner), on the next RC: a day at
home and one trip out, with `adb logcat -s WifiPlaces ZoneWatch`. Look for:
- `weak=` counts on `gps fixes=` lines and `>50` in `sig=`, including on a kept fix (`Kept fix` / `Passive fix kept`
  lines);
- a server `KEPT` row at ±50 for a weak kept fix off the linked router;
- no ±8-class `gps` row while at home;
- `plan=TEACH` on `gps vs=` lines in logcat; `plan=teach` pairs and `gnss_by_weak` in the `gps-vs` dump.

**Emulator:** no round of its own. If 159's emulator gate runs anyway, fold in E1 on **16 only**: `base138`'s setup as
in 145 §11 (Home 150 m, `Net-A` confirmed and connected, the network provider off). `geo fix` can't set the extras, so
the debug feed is used:
- `--es gps "<home>,8,5,20,26"` and `--es motion fire`, then wait for the teaching alarm. Expect:
  - `gps fixes=.. taught=false weak=N sig=5/26/26@8>50`, `teaching fix weak, not kept`;
  - no new rows in the places dump;
  - a `plan=teach ... f` pair in the `gps-vs` dump.

## 8. Questions to the owner

None open. Q1 (the emulator rows) is decided by the coordinator as (a), unit tests and the Jelly's check, to be
confirmed with the owner (§7).

## 9. Not chosen

- **One floored accuracy everywhere** (the brief's reading). It would widen a weak fix's check radius from its claim
  to 50 m, and lose a far-off overrule for every C/N0-weak fix. D4, D5.
- **The weak check at today's radius** (`claim + W`, rev 1). Safe against today, but it keeps certifying, as
  GPS-backed, Wi-Fi fixes that lie outside the Wi-Fi fix's own accuracy. Rev 2 takes `d <= W`.
- **A weak fix gives no `gnss` check at all.** Stricter than today, and it changes 145 §7's choice. Fewer indoor Wi-Fi
  fixes would be checked, so the server's design 131 Wi-Fi-alone rule would slow arrivals.
- **"Weak" from accuracy against claim** (rev 1's `accuracyM > claimedM`). It breaks for any `TeachFix` built
  positionally or re-read from storage (QA M2).
- **A floor above 50** (60-75 m). No labelled error needs it.
- **Flooring uncounted fixes** (all of them, without D3). The emulator and phones without extras would report ±50 on
  every GPS fix, against no evidence.
- **Telling the server a fix is weak** (a wire field or a `fix_check` value, so 159's `gps_start` skips it). It needs
  a contract and server change during 159's build. The honest ± already makes the server's sure-side rule do the work,
  and D4 bounds the checked Wi-Fi fixes (§6).
- **An AP purge or a teacher-quality column** (D8). **The extended wait** (D7). **The `GnssStatus` fallback now** (§5).

## 10. Design QA of rev 1 (2026-12-14, on 6293cb293: 0H 4M 6L, all taken)

| # | Finding | Taken in rev 2 |
|---|---|---|
| M1 | The `teach` pair had no Wi-Fi fix where it matters: the snapshot is cancelled after `gpsTry`, `first` awaited only when teaching, `lookup` writes, two populations, no `askId` | D6: one side-effect-free learned fix per run in `gpsTry` (`remember = false` -> `scanView` -> `learnedFix`, the table before the teach, the whole first scan), before `teachWith` or after `stop` with a bounded await; the pair under `askIds.incrementAndGet()` |
| M2 | `claimedM`'s default trap: positional `TeachFix`s; `CachedFix`/`QueuedFix` store no claim | `claim()`; weakness from `gnssWeak(satellites, maxCn0)` only; `claimedM` and `maxCn0` stored beside each other; tests (the carried check, the re-read weak kept fix) |
| M3 | OR's real cost: a C/N0-weak 13-satellite fix couldn't overrule a far wrong Wi-Fi fix | D5: `gpsOverrules` gates on the claim with >= 6 satellites, the distance on the floored accuracy; §4 lists the costs (the still vouch included), the `< 29` option, max C/N0 as the statistic |
| M4 | §6 misstated what reaches 159: Wi-Fi checked by weak GPS becomes a GPS-backed start; common-mode poisoning | D4: a weak checker confirms only within `d <= W`; §6 rewritten; `by=weak` log, `gnss_by_weak` count |
| L1 | D4's jump-gate wording backwards | D4: the floored value is the cautious one there; the single stored claim kept; "never lends reach" for the check only |
| L2 | One-shot GPS reads are almost never floored; "honest numbers" overclaimed | D2: said so, the overclaim dropped |
| L3 | `weak` swallowed `nosat` | D2: today's reasons on the claim first, `weak` only when none applies |
| L4 | The ring: the claim in `vsPair`'s three places; a floored next fix judging at ±50; "bit 4"; the debug `meanCn0` | D6: the claim throughout, a weak fresh fix judges nothing, "the value 4"; §7: `meanCn0 = min(32, maxCn0)` |
| L5 | A floored fix sits on `PRINT_ACCURACY_MAX_M = 50`, inclusive | D2: a weak fix still vouches a still print at ±50 (honest) |
| L6 | The extras lag | §5: one sentence, no change |

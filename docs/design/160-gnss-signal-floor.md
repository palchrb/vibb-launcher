# Design 160: A GNSS signal floor - a weak satellite fix claims no more than 50 m

Status: design note, **revision 1**, 2026-12-14, on branch `design-160` (from `main` d97b14b96). PLAN's inbox item "A
GNSS signal floor", approved by the owner 2026-12-14 ("Høres bra ut"), next after design 159's build. It also closes
the older (4a) item of 2026-11-23 (an indoor fix of 5 satellites at 25/22 dB-Hz taught APs 30-40 m off; PLAN's (b): "a
C/N0 floor for teaching ... the same floor in the choice"). Launcher only: no server, contract, policy or migration
change.

Marks: **[code]** this repo at d97b14b96; **[log]** the owner's Jelly Star trace of 2026-12-14 (Android 16, indoors at
home on the linked home router, read-only, the coordinator's reading) and the server row of the same minute;
**[145]**, **[146]** those designs' tables; **[aosp]** platform behaviour from memory, not re-read; **[assumed]** not
checked.

L paths are under `launcher/app/src/main/java/com/kidslauncher/mdm/`. `sig` is `satellites/maxCn0/meanCn0@accuracy`
(`WifiPlaces.signal`).

## 0. Verdict

Buildable as approved, with three corrections from the code (§1):

1. **A pure floor** (`gnssAccuracyFloor`): a counted `gps` fix (`satellites` >= 1) with fewer than 6 satellites or a
   max C/N0 under 30 dB-Hz is **weak**. Its effective accuracy is `max(claimed, 50 m)`. Uncounted fixes stay as
   145 D1 has them. Both thresholds are provisional.
2. **Applied once, at the source.** Every `gps` Location that enters our decisions is copied with the effective
   accuracy: our own stream, the passive feed, the last-known fallback and the precise path. `TeachFix` carries it
   too. Teaching, "strong", the keep, the pick, the kept slot, the still vouch and the report all read the floored
   value; the PWA never shows ±8 for such a fix. The **satellite check and the jump gate keep the claimed accuracy**
   (D4): the floor takes weight from a weak fix and never lends it reach.
3. **A stream's uncounted first fix shares the sky of its first counted fix** (D3). Otherwise the floor would hand the
   pick to the Jelly's `0/0/0` sibling at ±9 wherever no Wi-Fi fix is in hand.
4. **The teaching fix goes into 146's ring** as a `teach` pair against the table's own fix from the same scan. The ring
   keeps the claimed accuracy and a `floored` flag, so the thresholds can be tuned from data.

Not built: the 2-3 s extended teaching wait (D7), an AP purge (D8), the `GnssStatus` fallback (§5).

With the floor, the 09:20 fix doesn't teach, isn't kept on the linked router and isn't reported (§3).

Size: launcher **S-M**. Unit tests; the emulator rows are optional (§7, Q1).

## 1. What the code says

- **"Strong" is the teaching bar, and nothing reads C/N0 [code].** `teachRefusal` (`places/PlacesPlan.kt:387`) and
  `teachQuality`/`gpsStrong` (:1143, :1169) need `satellites >= 5` (`TEACH_SATELLITES_MIN`, :35) and `<= 25 m`
  (`TEACH_ACCURACY_MAX_M`, :29). `maxCn0` is read only for the log (`WifiPlaces.signal`, :1105) and 146's ring
  (`WifiPlaces.pairs`, :1687).
- **The 09:20 path [code, log].** The teaching alarm (`onTeachAlarm`, :1951) runs `gpsTry(.., untilTeaches = true)`.
  - Its wait (`teachingOrFast`, :1433-1437) breaks on the first fix that `teaches`: `5/26/24@8`, about 13 s after the
    scan.
  - `teachWith` taught from it at full sighting weight (`accEff` = 8 m): 11 AP rows, 3 of them new.
  - `pick(strongFirst)` found it strong, so `teachKeeps` (:1977-1987) kept it without reading the router (145 D8: a
    strong fix skips the linked-router check).
  - The 09:22 `KEPT` beat reported it: server row `gps` ±8.0, `fix_check` NULL. The owner measured it 20+ m off.
- **The same fix would have won elsewhere too [code].** `gpsWins` (:1041) lets ±8 beat any Wi-Fi fix (floor 30 m,
  `LEARNED_ACCURACY_FLOOR_M`). `gpsOverrules` (:1158) lets it overrule a Wi-Fi fix 500 m+ away. `stillVouchQualifies`
  (:1082) makes it a still vouch.
- **Where a `gps` Location enters [code]:**
  - `GpsStream.onLocationChanged` (`WifiPlaces.kt:1370`): every attempt (TOGETHER, LEARNED_FIRST, GPS_FIRST = the
    crossing's confirm, LOCATE = the parent's `locate`), the teaching fix, and with 159 the series check.
  - The passive feed: `PassiveFixes.offer` (`zones/ZoneSensors.kt:80`) to `offerPassive` (teach),
    `passiveRefused`, `keepFix`.
  - The last-known fallback (`LocateCommands.freshOrLastKnown`, :259-275).
  - With Google Location Accuracy on: `requestFreshFix` (:548), the precise path's GPS-first `getCurrentLocation`, and
    `balancedFirst`'s GPS.
  - With the network provider off, the sync always passes `places` (145 §5), so `locate` and the confirm are attempts.
  - The kept slot is re-read as a `QueuedFix` (`queuedTeachFix`, `WifiPlaces.kt:352`). It stores `satellites` but no
    `maxCn0` (`CachedFix`, `LocateCommands.kt:71`).
- **`GNSS_CHECK_ACCURACY_M` is inclusive [code].** `gnssConfirms` (:1148) refuses only `acc > 50`, and `lastGnssWith`
  (:1255) keeps `acc <= 50`. A fix floored to exactly 50 would still pass both, with a 50 m radius instead of its
  claimed 8. **Correction 1:** the brief's "applied in `teachFix` so it reaches `lastGnssWith`" would widen the
  satellite check. D4 keeps the claimed value there.
- **The uncounted sibling [code, 145 D6].** The Jelly's first fix of nearly every stream is `0/0/0`. With no Wi-Fi fix
  in hand (or a refused one), `streamPick` takes the most accurate fix overall. After a floor, a stream
  `[0/0/0@9, 5/26/24@8]` would report the uncounted ±9, the same sky. **Correction 2:** D3.
- **The extras switch is implied [code].** 146's `extras = false` comes after 20 streams with no `satellites` key. A
  counted fix carries that key, so a fix the floor can judge never meets the switch. **Correction 3:** the floor
  takes no `extrasPresent` parameter (D1).

## 2. Decisions

- **D1 - Weak, and its floor** (pure, `places/PlacesPlan.kt`):
  - `GNSS_WEAK_SATELLITES = 6`, `GNSS_WEAK_CN0 = 30` (dB-Hz), `GNSS_WEAK_FLOOR_M = 50f`, all provisional (§4).
  - `gnssWeak(satellites, maxCn0): Boolean?`:
    - `null` when uncounted (`satellites` missing or 0; 145 D1 decides those);
    - `true` when `satellites < 6`, or when `maxCn0` is present and under 30;
    - else `false`.
  - With `satellites` present and `maxCn0` missing, only the satellites half judges. That is the only "extras missing"
    case a counted fix can have.
  - `gnssAccuracyFloor(claimedM, satellites, maxCn0): Float?` is `max(claimed, 50)` when weak, else the claim. A
    missing accuracy stays missing. It is idempotent: a floored copy floors to itself.
  - `maxCn0` is the platform's `int` extra: the strongest C/N0 among the satellites used in the fix [aosp].
- **D2 - At the source: the Location copy and `TeachFix`.**
  - `WifiPlaces.floored(l: Location): Location` (internal). For a `gps` fix that D1 floors upward it returns a copy
    (`Location(l)`, which keeps the extras, times, provider and mock flag) with the effective accuracy and the claim
    in a `vibb_claimed_m` float extra, like `vibb_check`/`vibb_supported`. Any other fix comes back as it is.
  - It is called at:
    - `GpsStream.onLocationChanged`: `fixes += floored(location)`, so the teaching wait, `teaching()` and `teachWith`
      see it mid-stream;
    - `PassiveFixes.offer`, first, before `offerPassive`, the drop reasons, `passiveFixWorth`, `passiveRefused` and
      `keepFix`;
    - the last-known fallback's candidates, before the filters;
    - `requestFreshFix`'s result (Google Location Accuracy on: the precise and balanced paths' GPS). The floor reads
      only the fix. It isn't one of 145's choice rules, so it holds with the network provider on too, and
      `gpsBetter` then compares honest numbers.
  - `teachFix(l)` (`WifiPlaces.kt:1087`): `TeachFix` gains `maxCn0: Int?` and `claimedM: Float?` (the extra, else the
    accuracy). Its `accuracyM` is `gnssAccuracyFloor(l.accuracy, satellites, maxCn0)`. A raw Location that skipped
    `floored` (a path added later) is still judged floored.
  - Every pure reader of `accuracyM` then takes the floor with no change of its own:
    - `teachRefusal`/`teaches`, `teachQuality`/`gpsStrong`, `gpsOverrules`;
    - `keepBetter`/`attemptKeep` (D3 of 145: a weak fix is held against a supported link; `gpsWins` by 50);
    - `streamPick`, `teachKeeps`' strong, `passiveRefusal`;
    - `pairings`' `accEff` (a floored fix never teaches anyway).
  - `teachRefusal` gains the reason `weak` before `coarse`: the floor raised the accuracy (`accuracyM > claimedM`).
    The `gps fixes=.. taught=false weak=N` count shows the floor's work apart from fixes coarse by their own claim.
  - **The kept slot**: `CachedFix` and `QueuedFix` (`zones/ZonePlan.kt:211`) gain `maxCn0`. `keepFix` stores it, and
    `queuedTeachFix` builds the same `TeachFix` as the Location did. The stored accuracy is already floored; `maxCn0`
    makes the recheck total and lets the `Kept fix dropped` line name the signal. No phone back-compat: an old row
    reads `null`.
  - **The still vouch**: `stillVouchQualifies` reads the reported (floored) accuracy, so a weak fix is never one.
    No code change.
- **D3 - A stream's uncounted fixes share its sky.** At `gpsTry`'s end, before `noteGnss`, the log and `GpsTry`, the
  stream's Locations pass `floorStream`. Its pure part, `streamWeak(signals): List<Boolean>`:
  - a counted fix uses its own `gnssWeak`;
  - an uncounted fix takes the verdict of the first counted fix after it, else of the last one before it;
  - a stream with no counted fix floors nothing (145 D1; the emulator, a phone without extras).

  An uncounted fix judged weak is copied with the floor as in D2. Why: the uncounted fix is the stream's first second
  on the same antenna under the same roof. Its extras say 0 only because no satellite status had come yet (145 §9).
  The signal rarely drops in the next second, so the first counted fix is the best witness of its sky. A stream of
  one uncounted fix (06:24's `0/0/0@66`) stays unknown; that is today's case, and D1 of 145 handles it against Wi-Fi.
- **D4 - The satellite check and the jump gate keep the claim.**
  - `gnssConfirms` reads `claimedM`: the bound (`<= 50`, inclusive) and the radius (`claimed + Wi-Fi`) are today's. A
    weak fix claiming ±8 still checks a Wi-Fi fix within 8 m + its accuracy, never within 50 m + it.
  - `lastGnssWith` stores the claim. The jump gate and the carried check (`judged`'s `gnssNow`, :1817) are today's.
  - Why: a check certifies a Wi-Fi fix (design 131's fine class; design 159's GPS-backed start under its Q2 "yes"). A
    50 m radius would let a weak fix certify Wi-Fi fixes it never agreed with today. 145 §7 kept the check for
    uncounted fixes for the same reason: the weak fix's position is about right, its weight is what's wrong. A fix
    whose claim is over 50 m checks nothing, as today.
- **D5 - What the floored fix then does** (the keep's order, 145 D5, unchanged):
  - **Teach:** never (`weak`). The wait runs on to a fix of >= 6 satellites, >= 30 dB-Hz and <= 25 m, or to its bound
    (`GPS_MS`, 15 s, as today).
  - **Strong:** never. So it never overrules a Wi-Fi fix far off (it no longer counts `wifi_disagreed`). Against a
    supported link fix it is held (`gps held reason=weak`). On a linked router the teaching fix doesn't keep it
    (`teaching fix weak, not kept`, stamped for D9).
  - **By accuracy:** a Wi-Fi fix under 50 m wins; at 50 m or more, GPS wins (today's tie, `gpsWins`). Against the
    router alone (±60-90), a weak fix still wins at ±50, now reported as ±50.
  - **Reported:** at ±50, or at its own claim when that is over 50. That covers the trail, Locate, the kept slot's
    `KEPT` beat, and with 159 the mirror and the server's zone rule (§6).
- **D6 - The teaching fix in 146's ring.** In `onTeachAlarm` the run's best fix (`pick(preferCounted, strongFirst)`,
  the one D8 of 145 keeps or drops) is paired, once a run, with **the table's own fix from the teaching scan, before
  this teach**:
  - `teachWith`'s `before` when it taught (it already computes it for D16's counts, `WifiPlaces.kt:1151`);
  - else the snapshot's `learnedFix` (nothing was taught, so the table is as it was);
  - no Wi-Fi fix: no pair (the `sig=` line already logs the run).

  The ring:
  - `vsPair` takes the claimed accuracy (`claimedM`), so old and new rows compare.
  - Flags bit 4 is `floored`. The plan byte gains a `teach` value (the ring's own `VsPlan`: the four plans plus
    `TEACH`), so `AttemptPlan` keeps its exhaustive `when`s. The byte layout is unchanged, `VS_FORMAT_VERSION` stays 1.
  - The pair is judged by the next fresh fix as any other (`gps|wifi|both|neither`).
  - The log `gps vs=own/n5:d30 sig=5/26/24@8>50 plan=teach` and the dump's `plan=teach sig=5/26@8f`.

  The distance is to a Wi-Fi fix, not to the truth; the owner's spot checks stay the ground truth.
- **D7 - No extended teaching wait** (item 4: the wait 2-3 s past the first passing fix, keeping the best). Not built:
  - the floor removes the trigger: the 09:20 wait no longer stops at `5/26/24@8`;
  - teaching has no "best" to pick. `teachWith` pairs each scan result with the teaching fix nearest in time (within
    `PAIR_STREAM_MS`, 1 s) and teaches from all of them. When the scan has no result within 1 s of the stream, the
    re-scan already keeps the stream running for up to 8 s past the first passing fix (`gpsTry`, :1445-1452) [code].
    The 09:20 scan came about 13 s before the fix, so the re-scan most likely ran there [assumed];
  - the cost is 2-3 s of GNSS on every teaching run, for a benefit no labelled point shows.

  If the ring's `teach` pairs later show unfloored teaching fixes off by 20 m or more, that is a new design with data.
- **D8 - No AP purge.**
  - A row carries no teacher quality, so the rows the weak fixes taught can't be told apart.
  - Dilution heals them: every later strong teach moves a row's weighted centre. The 3 new rows of 09:20 are the
    exposed ones until then.
  - A full clear of the table is the owner's call: Location Off clears it (`WifiPlaces.clear`), and so does a new
    enrolment. Nothing new is built for it.
- **D9 - Logs** (no coordinates):
  - `signal()` shows the claim, plus `>50` when floored: `5/26/24@8>50`;
  - the `gps fixes=` line's new `weak=N`;
  - D6's `plan=teach` pairs;
  - `Kept fix dropped ... cn0=`.

  All of it is built in `places/`, so `PlacesTest`'s log scan covers it.

## 3. The two cases, replayed

- **2026-12-14 09:20 (the teaching fix, at home on the linked router):**
  - `5/26/24@8` is weak on both halves and floored to ±50, so it doesn't teach and the wait runs on.
  - If no fix of >= 6 satellites, >= 30 dB-Hz and <= 25 m comes within 15 s: `teaching fix none`, no AP rows.
  - The best fix is weak, and `onLinkedRouter` is true: `teaching fix weak, not kept`, stamped (145 D9).
  - The 09:22 `KEPT` beat has nothing to promote. The next `FIX` beat runs its own attempt, where a supported link fix
    holds the weak fix (`reason=weak`), and an unsupported one wins at under 50 m. Nothing at ±8 reaches the server.
- **2026-11-23 07:57 (TOGETHER after rc.7's start, Apple ±81):** `5/25/22@8` is floored to ±50.
  - It doesn't teach (4 APs, 2 new, then).
  - In the keep, ±50 against Apple's ±81 still wins by accuracy. GPS is reported at ±50 instead of ±8; it was 30-40 m
    off, so the claim now covers it.
  - That is the honest answer for one weak fix against a coarse Apple fix. 146's D2 (a), not built, would weigh it
    further.

## 4. The thresholds against every labelled point

Labelled points: 145 §1-2, 146 §6, PLAN (4a) and the 09:20 trace. "Floored" means D1 says weak; the effective accuracy
changes only when the claim is under 50 m.

| Fix | Where | Label | < 6 sats | max < 30 | Weak | Effective |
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
- **Max C/N0 < 30** is the highest cut that spares the known-good 31 (`13/31/24@13`, the owner's "about right"). At 32 or
  more it would floor a fix the owner confirmed; at 26 or less it would miss the bad 26. Between those, 30 is the approved value.
- **OR, as approved, not AND.** Each half alone catches both bad points. AND would spare `13/29/23@14`; OR floors it.
  That fix is good only by its own claim, and OR is the side that never lets a 5-satellite fix teach. The cost is
  that fix's teach and its ±14, nothing else in the labelled data. The ring's `floored` rows with 6+ satellites
  (D6) show how often the C/N0 half fires alone; that is the data for moving to AND.
- **The floor is no indoor detector.** Indoor fixes with 10-12 satellites at 30-32 dB-Hz are not weak. They are
  145/146's case, by their own coarse claims. The floor targets one corner: few or faint satellites claiming a tight
  accuracy.
- **50 m:** the two bad fixes were 20+ and 30-40 m off. Android's accuracy is a 68 % radius [aosp], so 50 covers both
  with room. It equals `GNSS_CHECK_ACCURACY_M` by value, but D4 keeps the two apart. It is its own constant.
- **All provisional.** Two bad points and one confirmed good one. The ring (D6) and a few weeks of `weak=` counts
  decide any change.

## 5. Android 14-17

- **The extras** (`satellites`, `meanCn0`, `maxCn0`) come from the framework's `GnssLocationProvider`, set from the
  last satellite status, not from the vendor's HAL [145 §9, aosp].
  - The Jelly (16) shows them. 14 does the same in AOSP.
  - The 14 emulator's own GNSS always gives `satellites=0`, so nothing there is counted or floored.
  - 17 is unverified and isn't runnable on this host.
- **A version or vendor without them** reads uncounted. The floor never fires there, and 146's `extras=absent` shows
  it in the `gps-vs` dump. On such a phone nothing teaches anyway (design 125's check 1), so the floor's absence costs
  only the report's honesty.
- **The `GnssStatus.Callback` fallback** (API 30, under minSdk 34, no gate) would compute the used-satellite count and
  max C/N0 itself during our own stream.
  - Not now: no phone we know of lacks the extras, and it would be the floor's only Android glue (a callback per
    stream and its threading), testable only on a device.
  - Build it if a phone, 17 included, shows `extras=absent` or `gps uncounted fixes=N` lines. It would also restore
    teaching there, so it would be design 125's fix as much as this one's.
- **`Location(Location)`** copies the extras bundle, times and the mock flag on every version (API 1). `setAccuracy`
  and a float extra are API 1. No new API, no `SDK_INT` gate, nothing for lint's NewApi.
- **The passive feed and `getLastKnownLocation`** hand over the platform's `gps` Location with its extras on 14-17,
  with the fine permission we hold [145 §9]. The floor reads them as the stream's.

## 6. With design 159 (being built on `build-159`)

- **The floor sits below 159.** 159's series check runs `WifiPlaces.attempt`, whose stream is `GpsStream`. Its fixes
  are floored before the keep, the report, `ZoneMirror` and the server see them. The mirror and the server read the
  same reported accuracy, so they can't diverge on it.
- **A sure fix.** The server's side is sure only when `d + a <= r` (inside) or `d - a >= r` (outside)
  (`server/src/zones.rs:190`, mirrored by `ZoneMirror`). A weak fix reported at ±50 is sure only 50 m deep, so a ±8
  claim 20-40 m off can no longer make a sure side at an edge. This is the only way the server learns of the floor:
  no wire change.
- **A GPS-backed start** (159 D10, `gps_start`: provider `gps`, or a `gnss`-checked Wi-Fi fix).
  - A floored fix is still provider `gps`. It can start a pending side only when surely on it at ±50. Its position is
    then about right (the bad fixes were 20-40 m off), and 159 asks for that: GPS saw the place.
  - Telling the server "weak" would need a wire field, so it is not chosen (§9).
  - The `gnss` check is unchanged by D4, so 159's Q2 "yes" was decided against exactly today's check.
- **NEWS** (159 D6) is decided by the mirror on the reported fix, so a floored fix is NEWS only when its ±50 starts or
  confirms. Fewer NEWS from weak fixes, never more.
- **The teaching fix.** 159 wraps `onTeachAlarm` in `PlacesSlot.tryWithSlot`. D6 here adds the ring pair inside the
  same block. Build after 159 merges.
- **Files both touch:**
  - `places/WifiPlaces.kt` (159: the sync's attempt in `withSlot`, the teaching fix in `tryWithSlot`; 160:
    `teachFix`, `signal`, `GpsStream`, `gpsTry`'s end, `onTeachAlarm`, `floored`);
  - `server/LocateCommands.kt` (159: `stampSeriesFetch`; 160: `CachedFix`, `keepFix`, the fallback, `requestFreshFix`);
  - `zones/ZonePlan.kt` (159: `checkVerdict`, `CheckSeries`; 160: `QueuedFix.maxCn0` only);
  - the notes `docs/notes/launcher/wifi-places.md` and `zones-and-power.md`.

  `zones/ZoneSensors.kt` is 160's alone.

## 7. Files, tests, emulator

**Launcher (S-M):**
- `places/PlacesPlan.kt`:
  - D1's constants, `gnssWeak`, `gnssAccuracyFloor`, D3's `streamWeak`;
  - `TeachFix.maxCn0`/`claimedM`;
  - `teachRefusal`'s `weak`;
  - `gnssConfirms` and `lastGnssWith` read `claimedM` (D4).
- `places/WifiPlaces.kt`:
  - `floored`, `teachFix`, `signal`'s `>50`;
  - `GpsStream.onLocationChanged`, and `floorStream` at `gpsTry`'s end;
  - `queuedTeachFix` with `maxCn0`;
  - `onTeachAlarm`'s ring pair (D6, through `pairs`' recorder with `teach`);
  - `teachWith` hands back its `before`.
- `places/GpsVsPlan.kt`: `vsPair` with the claim and `floored`, `VsPlan`, the flags bit, `vsPairText`'s `f`.
  `places/GpsVs.kt` unchanged.
- `zones/ZoneSensors.kt`: `offer` floors first.
- `server/LocateCommands.kt`: `CachedFix.maxCn0`, `keepFix`, the fallback's `floored`, `requestFreshFix`'s result.
- `zones/ZonePlan.kt`: `QueuedFix.maxCn0`.
- Debug only, `PlacesDebugReceiver`: the `gps` feed's optional 6th field `maxCn0` (default 38, as now), so the
  emulator can feed a weak fix.
- Notes:
  - `wifi-places.md`: "Who teaches", 145's section ("strong" now under the floor) and 146's ring (`teach`, `floored`);
  - `zones-and-power.md`: the passive feed floors first;
  - `docs/testing/emulator.md`: §7's rows, not run.

**Unit (pure, no Robolectric):**
- `PlacesTest`:
  - `gnssWeak`/`gnssAccuracyFloor` by §4's table, row for row;
  - the edges: 6 satellites and 30 dB-Hz not weak; `maxCn0` missing judged by satellites only; 0 or missing
    satellites `null`; no accuracy stays `null`; idempotence;
  - `streamWeak`: `[0@9, 5/26@8]` both weak; `[0@7, 6/33@6]` neither; `[0@66]` none; an uncounted fix after a weak one
    weak.
- `wifi_places.json` `checks` rows (through `attemptKeep`, 145's harness, with `cn0` and `claimed` fields):
  - 09:20's fix is not taught (`weak`), not strong, and `teachKeeps(false, linked = true)` is false;
  - TOGETHER against a supported link ±60: held, `weak`;
  - against the router alone ±86: GPS at ±50;
  - against own unchecked ±40: Wi-Fi; at ±50: GPS (the tie);
  - a weak fix 3 km off: no overrule, no disagreement;
  - GPS_FIRST against a supported link: held;
  - a strong `13/31/24@13`: wins as before.
- D4:
  - a weak fix claiming 8 checks a ±60 Wi-Fi fix at 60 m and not at 100 m (a 50 m radius would have);
  - a claim of 60 checks nothing;
  - `lastGnssWith` stores the claim.
- `stillVouchQualifies` false for a floored fix.
- `GpsVsTest`:
  - `passiveRefusal` with a floored passive fix: `weak` against a supported link; kept by accuracy off the router at
    ±50;
  - the `teach` pair: the claim kept, `floored` set;
  - the codec round-trips `TEACH` and the bit; `vsPairText`.
- Source asserts (as 145/146's glue rows):
  - `onLocationChanged` floors;
  - `gpsTry` calls `floorStream` before `noteGnss`;
  - `offer` floors before `passiveFixWorth`;
  - the fallback floors before its filters;
  - `requestFreshFix` floors;
  - `keepFix` stores `maxCn0`;
  - `onTeachAlarm` records a `teach` pair.

**Emulator** (optional, Q1; Android 14 and 16 only; the owner's OK first; the gate recipe; `base138`'s snapshot
setup as 145 §11 - Home 150 m, `Net-A` confirmed and connected, the network provider off). `geo fix` can't set the
extras, so the debug feed with its new `maxCn0` field (above) is used:
- **E1, the teaching fix on the linked router.** `--es gps "<home>,8,5,20,26"` and `--es motion fire`, then wait for
  the teaching alarm. Expect:
  - `gps fixes=.. taught=false weak=N sig=5/26/32@8>50`, `teaching fix weak, not kept`;
  - no new rows in the places dump;
  - the `gps-vs` dump has a `plan=teach ... f` pair.
- **E2, Locate against the router alone.** Cut the made-up scan to `Net-A` and feed `<170 m north>,8,5,20,26`;
  Locate. Expect `result=gps` and the server's newest row `gps` ±50, the PWA's ±50.
- **E3, the control.** As E2 with `..,8,8,20,38`. Expect `gps` ±8, as today.
About 20 min a version.

## 8. Questions to the owner

- **Q1 - The emulator rows.**
  - (a) Unit tests, then the Jelly's check on the next RC: a day at home with `adb logcat -s WifiPlaces ZoneWatch` for
    `weak=` and `>50`, the `gps-vs` dump's `teach` pairs, and no ±8-class `gps` row on the server while at home.
  - (b) Also E1-E3 on 14 and 16 (about 40 min), together with 159's gate if that runs.

  *Recommendation: (a).* The rules are pure and tested. The glue is a copy at four sites and is source-asserted. Only
  the Jelly shows real C/N0.

## 9. Not chosen

- **One floored accuracy everywhere, the satellite check included** (the brief's reading). It widens a weak fix's
  check radius from its claim to 50 m, so it certifies Wi-Fi fixes it never agreed with. D4.
- **A weak fix gives no `gnss` check at all.** That would be stricter than today and change 145 §7's choice. Fewer
  indoor Wi-Fi fixes would be checked, so the server's design 131 Wi-Fi-alone rule would slow arrivals.
- **A floor above 50** (60-75 m). That would put the floor apart from every bound by value, but no labelled error
  needs it.
- **Flooring uncounted fixes** (all of them, without D3). The emulator and phones without extras would report ±50 on
  every GPS fix, against no evidence.
- **Telling the server a fix is weak** (a wire field or a `fix_check` value, so 159's `gps_start` skips it). It needs
  a contract and a server change during 159's build. The honest ± already makes the server's sure-side rule do the
  work (§6).
- **An AP purge or a teacher-quality column** (D8). **The extended wait** (D7). **The `GnssStatus` fallback now** (§5).

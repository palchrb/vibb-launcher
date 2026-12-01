# 152 - Sonos: dead rows in a share link's queue, the volume pushed by the speaker

Status: DESIGN rev 2 2026-12-01 (rev 1 c42c6546b, its design QA in §9); BUILT on `music-152` (§10), awaiting code QA.
Q1 and Q2 not built (the recommended "no"). §5 (the
volume push) is decided (the owner, 2026-12-01: the app follows what is done right on the speaker - track change,
pause, volume). Music app only (`sonos/`, `logic/`). No server, contract or DIDL change: nothing we send changes (the
owner's "Ikke endre noe i didl!!"). §1 and §2 only read the `flags=` in the `res` the speaker already returns to the
queue Browse we already do. Prior art: palchrb/vibb 8705eed + 274e1de (AM-127), 1b4c4e5 (AM-122), 8f09ead (AM-123),
e4b05df (AM-124) - a reference, not a constraint (the owner, 2026-11-30: "jeg ønsker best funksjon"). Paths are under
`music/app/src/main/java/me/vibb/music/`; line numbers are main at 028f128ed.

## 0. Is the trim needed? No. Two gaps in our own paths, both closed by reading the flags.

### 0.1 Measured (2026-12-01, on the owner's speakers)

By the agent of palchrb/vibb and on the owner's Pi:
- **Queue flags.** After a Spotify ShareLink each queue row's `res` is
  `x-sonos-spotify:spotify%3atrack%3a<id>?sid=9&flags=NNNN&sn=6`. The values are 8232 (a playable track), 8240 (a dead
  row, grey in the Sonos app: 1 of 30 and 15 of 289 rows, so 3-5 %) and 4104 (a podcast episode, playable: 9 of 9).
- **A dead row X.** A play of X shows the next row at the first read (0.0 s, TRANSITIONING); X is never reported. Sonos'
  own previous from the row after X lands on X and jumps straight back.
- **vibb's bug.** vibb counted rows: crossing X it played the next track twice and then stayed one row behind.
- **The volume.** `playerVolume:1 subscribe` on a lone player answers success, then an event with the current volume
  (0.02 s). Events come 10-20 ms after a SetVolume (5 -> 0 -> 5).
- **Playback.** `playback:1` + `playbackMetadata:1` on the coordinator report play, pause, next, previous and seek as
  BUFFERING/PLAYING/PAUSED with `positionMillis`, and the new track within ~0.5-1.5 s.
- **Not measured yet:** a member's `playerVolume:1` (another player's id on the coordinator's socket). The owner has a
  script for it; §5.4 keeps both outcomes.

### 0.2 Every path across a dead row, against our code

`QueueMap` gives each of our listed items its queue slot by uri (`logic/SonosQueue.kt:88-97`). A dead row our list
doesn't name has no item. C, X and D are at slots k, k+1 and k+2, with C and D one after the other in our list:

| Path | What happens | Safe? |
|---|---|---|
| The speaker's own advance C -> X -> D | The poll shows Track k+2 = D. `queueMoved` takes `itemAt(k+2)`, checked by its uri (`SonosController.kt:2560-2564`), so `index` = D. `ourNext` (`:2575`) is D = idx, so no correction (`:2620`). | yes |
| Our next from C, previous from D, a pick, a mash | Our item -> `slotOfItem` -> its slot (`:2235`, `:2268`), never `Track + 1`. | yes |
| The landing check | `shareLanded` (`logic/SonosQueue.kt:358-362`, `SonosController.kt:1720`): the asked slot, or a later slot the map names. | yes |
| A follow, adopt, resume | `learn` -> `fixIndexFromTrack` (`:2440-2477`), `itemAt(Track)` checked by uri; a resume plays a stored item's slot. | yes |
| The at-end timer, our list's end, repeat | `atEndAction` (`logic/SonosQueue.kt:283`) only asks whether a row follows our last item's slot. | yes |
| Queue arithmetic | `QueueMap.follows` (`slot + 1`, `:147-150`) has no caller outside its tests; the socket's `nextUri` is never read. | yes |
| **A dead row that IS in our list** (the server's Spotify account lists it; the household's Sonos account can't play it): C (k), D (k+1, 8240, listed), E (k+2) | The natural advance shows E; `ourNext` = D (`advanceIndex`, `:2575`), idx = E != D -> `correct(D)` (`:2620`, `:2797-2809`). The speaker skips D to E again and E restarts: **E plays twice at every pass**. Our previous from E asks for D's slot and Sonos jumps back to E: **previous never passes D**. | **no** (rev 1 missed this; QA M1) |
| **Context mode** (`spotifyMode = context` on a room) | `stepContext` steps by row: `to = from ± 1` (`:2680`). **Next from C** asks for X and the speaker plays D. The context's map names only the context track (`:2223`), so the play lands only after `SETTLE_MS` (8 s, `:3542`). Meanwhile `ctxBase` = k+1 (`:2686`), so a second next asks for k+2 = D and restarts it: **D twice, one row behind**, until `contextMoved` clears `ctxBase` (`:2641`). **Previous from D** asks for X and Sonos returns to D. A second previous within that 8 s does pass X (from `ctxBase` = X to C); after it, one previous never does. | **no** |
| The speaker's own previous button, the Sonos app's previous | From D: X, then D again, so Sonos restarts D. Our poll sees the same Track and uri, so nothing changes (`:2541`); the bar goes to 0. | our app unharmed; the kid can't go back past X with Sonos' own previous |
| Storytel, NRK, RSS | Direct uris with our DIDL: no queue rows. | n/a |

**Verdict.** Our app has two gaps, both in our own paths, and both are closed by **reading** the flag; no row is
removed:
- a listed dead row in list mode (§1);
- context mode's steps by row (§2).

Trimming the queue would add only two things: Sonos' own previous gets past a dead row, and the grey rows leave the
Sonos app (§4, Q1). **Recommended: no trim.**

## 1. A dead row never gets a slot (list mode) - S

1. `QueueRead` gets `dead: Set<Int>`: the positions whose `res` is a Spotify queue uri (`trackSpotifyUri` != null) and
   whose `flags` is exactly 8240.
   - `readPage` (`sonos/SonosTransport.kt:386-390`) reads the flag from the same `page.res` string, kept whole by
     `Soap.parseQueuePage` (`sonos/Soap.kt:201-205`). Today the query is dropped (`logic/SonosQueue.kt:32`).
   - Pure: `queueFlags(res): Int?` (vibb's `_flags_of`: the `flags` query value as an int, else null). Any other value
     (8232, 4104, unknown, none) is playable.
   - `withPage` (`logic/SonosQueue.kt:54`) adds each page's dead positions. `readRest`'s restart from nothing
     (`SonosTransport.kt:426`) builds a new `QueueRead`, so it resets `dead` with it.
   - A release log line per read gives the counts per flag value: numbers only, never an id.
2. `QueueMap` skips dead positions when it matches by uri (`logic/SonosQueue.kt:94`), so a listed item whose only row is
   dead has no slot.
   - Our existing rule for an item without a slot then applies (`SonosController.kt:2268-2283`): a step or our advance
     goes to the next item that has a slot in its direction (`slottedFrom`, `:2238`); a pick is refused ("Kan ikke
     spilles på Sonos"), or one transfer if the item was added since the read.
   - A duplicate whose other occurrence is playable keeps that occurrence's slot.
3. `queueMoved`'s `ourNext` (`:2575`) is the next item that has a slot: `slottedFrom(m, advanceIndex(..), forward =
   true)`. If our last item with a slot is followed only by dead rows, `ourNext` is null and the "past our last item"
   end applies (`:2615-2618`). With repeat all it wraps to the first item with a slot.
4. A transfer's start search (`findInQueue`, `SonosTransport.kt:365-381`) keeps matching on the raw uri. A start on a
   listed dead item seeks to its row, Sonos plays the next row, and the landing accepts a later row the map names
   (`shareLanded`). After it, `index` follows the poll as any pressed move.

## 2. Context mode skips a dead row - S

1. `stepContext` (`SonosController.kt:2679-2682`): `to` = the first position in the step's direction that isn't in the
   map's `dead`. Pure: `contextStep(from, forward, length, dead): Int?` in `logic/`. If none comes before the queue's
   end, nothing happens and the step logs "past the queue's end", as today.
2. The repeat-all wrap (`:2267`, position 1) goes to the first position that isn't dead. If every row is dead: nothing,
   the end.
3. The dead set counts only from a map that is trusted for this entry and room (QA L1): `qmap` with the same
   `entryId`/`uid` and `trusted`. A version moved by an outside edit untrusts it (`shareVersion`, `:2491-2495`), and the
   steps go back to ±1 as today. While the read is still running, a position not yet read counts as playable.

## 3. Tests for §1 and §2 - S

Fixture `browse_queue_dead.xml`: the shape of `browse_queue_page.xml` with `&flags=` added, fake ids (the fake values
rule, `docs/notes/music/test-fakes.md`).
- `SonosQueueTest`:
  - `queueFlags` (8232, 8240, 4104, none, junk);
  - `dead` across pages and reset by a restart;
  - `QueueMap` with a listed dead row: no slot;
  - with a duplicate: the playable occurrence keeps its slot;
  - `contextStep`, including every row dead.
- `SonosShareTest`, unlisted dead row (C 8232, X 8240 not listed, D, E):
  - natural advance C -> D: `index` D, no jump, C done;
  - next from C -> D's slot, then E (never D again);
  - previous from D under 5 s -> C, over 5 s -> D from 0;
  - a mash: the leading jump plus the held want, never D twice;
  - adopt on D -> D.
- `SonosShareTest`, listed dead row (QA M1: C, D 8240 listed, E):
  - natural advance C -> E sends **no jump** and marks C done;
  - previous from E -> C;
  - our last item followed only by dead rows -> the end, paused.
- `SonosShareTest`, context:
  - next from C -> D's position, one jump, landed at once;
  - previous from D -> C;
  - dead rows at the end -> nothing;
  - the wrap past a dead first row;
  - an untrusted map -> ±1 as today.

## 4. The trim, if the owner wants it anyway (Q1) - M, not recommended

If Q1 says yes, these are the bounds; departures from vibb's measured way are named.
- **Which rows.** Only in share-link sessions (`Kind.SPOTIFY_SHARELINK`, list or context): never `shareOne`, adopt or
  a follow, and never Storytel, NRK or RSS, which have no rows. Only positions first..length of the add, and only rows
  in §1's `dead`. Nothing at all when the dead rows are half of the rows read or more, so a Sonos change of meaning
  can never empty a queue (measured: 3-5 %). A dead row is never the playing row: Sonos never reports one.
- **When.** After the play has started, as its own actor job behind the rest of the read. The map is `reading`
  meanwhile, so jumps look their slot up in the actor (N6). Before play (vibb's order) delays the first sound by the
  full read plus the removes (~0.3 s for 30 rows, ~2.5 s for 289 with 15 dead). After play, the edits come while the
  first song plays. Whether removing rows before the playing one cuts the sound is not measured (an R-row).
- **How, and the guard.**
  - Highest row first.
  - Before each `RemoveTrackFromQueue(InstanceID 0, ObjectID Q:0/<pos>, UpdateID <current>)`, one `BrowseMetadata`
    checks the `UpdateID` and `childCount` the last step left (`childCount` exactly one less each time). Any other
    answer stops the trim.
  - vibb passes UpdateID 0. Whether Sonos enforces a real one is not measured: if it does, each remove is atomic; if
    not, the real one is harmless.
  - Afterwards the whole queue is read again, and that read is the map. `host.shared` stores its `UpdateID`.
  - Socket `queueVersion`s during the job are ignored (the map is `reading`). The next one is checked against the new
    read by the existing `REREAD` (`SonosController.kt:2490-2503`).
- **A group.** The queue is the coordinator's: one job on our session's uid.
- **A podcast show link.** Episodes are 4104 and stay; a dead (8240) episode would go like any dead row.

## 5. The volume pushed by the speaker - M, decided (members +S if the measurement succeeds)

### 5.1 What the speaker's own changes reach today

The socket subscribes our coordinator's `playback:1` (state, position, `itemId`, `queueVersion`, modes) and
`playbackMetadata:1` (`SonosEvents.kt:283-289`, parsed at `:300-331`). In `SonosController.onSocket` (`:1885-1918`):
- a pause or play on the speaker (its buttons, the Sonos app) is a PAUSED or PLAYING event; it wakes a confirm poll and,
  outside our own verb's window, is the effective transport (`playback`, `confirmFor` `:1985`);
- a track change is a new `itemId` (`:1896`), polled every second until UPnP's TrackURI shows it (design 53-d), and
  `queueMoved` (`:2554`) follows it;
- playback is per group, so a press on a member's buttons acts on the group our coordinator's subscription covers;
- with no session of ours there is no socket (`socketWanted`, `SonosSocket.kt:58`), which is correct;
- while the socket is down (the Wi-Fi changing, the backoff up to 300 s, a park), the polls' 5/15 s cadence picks up a
  pause or a track change.

**The volume does not reach us, and our own base hides outside changes, socket or not** (QA M3; rev 1's claim that
the reads cover it was wrong):
- `volumeOf` (`:727`), `adjustVolume`/`stepVolume` (`:3337`, `:3340`) and `deviceVolume` (`:716`) all put our last own
  set (`volOpts`) above any read. So the 60 s aux GetVolume (`SonosSession.kt:609-625`) never becomes the base while a
  set of ours exists.
- The 53-d read before a key press runs only while `volOpt` is null (`:3322`).
- So after a parent turns the room down in the Sonos app (40 -> 15), the kid's next "+" sends 43 and the slider shows
  40.

### 5.2 The subscription

1. `SonosEvents.Plan` (`sonos/SonosEvents.kt:215-298`): once our `player` is known (`:274`), at every connection (also
   after a reconnect), it sends `playerVolume:1 subscribe` with `playerId` = our player.
2. Its reply is routed **before** the early `return Step()` for every non-playback subscribe reply (`:247-251`).
3. The Plan keeps `volumeSubscribed` (acknowledged) and the controller reads it. `Health` stays playback's only: the
   volume is extra and never part of health. A refused subscribe is logged.
4. A `playerVolume` message for a subscribed player becomes `SocketEvent.Volume(playerId, volume, muted, fixed, at)`.
   Today `else -> Step()` (`:261-267`) drops it.

### 5.3 One verdict for every source (QA M2, M3)

Per room u, pure in `logic/GroupVolume.kt` (`RoomVolumeState`, `volumeFact(...)`), on main:

- **Our sets, stamped at send time** (QA M2). Each `SetVolume` of ours is recorded in the actor right before it goes
  out, as `sent[u] = (value, at)` in a small thread-safe `OwnVolumes` map that the transport writes and main reads. The
  writers are:
  - `SonosTransport.volume` (`:802`);
  - `capVolume` (`:644-651`, inside the play job - so the start's cap is ours even before `tookVolume` (`:1604`)
    reaches main);
  - the join cap in `GroupVerbs` (`:100-111`);
  - the members' `RoomVolumes` sets;
  - the sleep ramp's sets and its restore.

  `queued[u]` (today's `volOpts`) is a press's value until it is sent.
- **The speaker's values, stamped at their time**: an event (receipt), the aux read and the 53-d read (the actor's
  read time - the actor orders them exactly against our sets), and a member's read.
- **A value v at t:**
  - v == `sent[u].value` -> confirmed, whenever it comes;
  - otherwise within `VOLUME_HOLD_MS` (3 s, vibb's) of `sent[u].at` -> "in between" (a step on its way: 33 while 36 is
    held), remembered as the hold's last value, not taken;
  - otherwise -> the room's value. If it differs from the base, it is an outside change, logged as numbers only.
- **The end of a hold** (3 s, one timer): if the last value seen during it differs from `sent[u].value` and nothing
  confirmed it, that value is taken as an outside change. An outside change made inside the hold is never lost.
- **The base**, used for the next press, the slider, the group mean and "Begge"/"Alle": `queued` while a press is
  unsent; else the newest of `sent` and the speaker's value by time; during a hold, `sent`. `deviceVolume`,
  `adjustVolume`, `stepVolume`, `roomVolumes` and `withRoomVolumes` all read it through `volumeOf`.
- **The cap** (26a §5.3, unchanged): an outside value is never pulled down. `capChanged` (`:3432-3440`) lowers only
  rooms whose base is our own `sent` value above the new cap. A room a parent's override raised is still pulled down
  when the override ends, because its value is ours (rev 1's drop of `volOpts` would have left it at 80; QA M2).
- **No push** (the socket down, or the subscription refused): the same verdict over the reads. The aux read (60 s)
  becomes the base when it is newer than our last send. A key press reads GetVolume first when the room's newest value
  is older than `AUX_MIN_MS` and no live subscription covers it; that replaces `volOpt == null` at `:3322`.
  `volumeStale()` (`:3350`) counts a live subscription (acknowledged, socket open) as fresh.
- **Sessions**: a follow or a new session clears all of it (`:2145`), so an old session's value never outranks a fresh
  read.
- `muted` is ignored (our hush mutes at every play); `fixed` is logged once.
- **A group** (QA L5): an outside change on our coordinator while grouped also drops the members' unconfirmed `queued`
  and `sent` bases unless the push covers them. The next group press then reads them first (`withRoomVolumes`,
  `:3296-3300`).

### 5.4 Members

The socket dials our coordinator. Whether it takes `playerVolume:1 subscribe` for another player's id is not measured
(the owner has a script). The playback subscribe for another group answered MOVED (design 53 §0.1).
- **If it succeeds**: at each `groups` change every member of our group is subscribed, members who left are ignored,
  and §5.3 covers them; their reads (`absorb`'s `volGen` race) become the fallback (+S).
- **If it is refused**: members keep today's reads (the sheet opening, a member change, a group press with one unknown)
  under §5.3's verdict. No second socket per member: that would double design 53's dials and parks for a slider.

### 5.5 Tests

- `SonosEventsTest`, fixture `ws/player_volume.json` (the measured shape, a fake player id):
  - the subscribe goes out once the player is resolved;
  - its reply takes the new path, and a refusal leaves `healthy` alone;
  - an event is parsed.
- `SonosControllerTest`:
  - own 30, event 27 within 3 s is in between, event 30 confirms;
  - after 3 s an event of 15 -> the next "+" sends 18 and the slider shows 15;
  - **a delayed own set**: the press is queued behind a 4 s actor job, and its event, when it comes, confirms it (no
    outside log);
  - **the start's cap event** before `tookVolume` reaches main: confirmed;
  - **an outside change inside a hold** (15 during our 36's hold, then nothing): taken at the hold's end;
  - **the socket down**: the aux read of 15 newer than our set is the base;
  - an outside 80 over a cap of 60 is never pulled down, and our own raise over an override's cap is pulled down when
    it ends;
  - with the subscription live, a key press sends no GetVolume;
  - a group: an outside change on the coordinator makes the next group press read the members.

R-rows on the owner's speakers: the member subscription (§5.4), and the event fields after the Sonos app's slider.

## 6. vibb AM-122, AM-123, AM-124 against our code

### AM-122 (1b4c4e5): unplugged rooms grey in the picker; a failed hand-off says "could not play there"

**Ours:**
- a "+" that fails shows "Fikk ikke kontakt med X - er den på?" for 30 s (`ui/OutputRows.kt:119`,
  `PlaybackService.kt:2741`, `GROUP_FAILED_MS` `:3279`);
- a switch or start that fails ends in `Lost` (`SonosController.kt:1675-1678`, `SonosRenderer.kt:603`) and shows "Kan
  ikke spilles på Sonos" (`PlaybackService.kt:3241`), which blames the music, not an unplugged room.

**Take the word (S, QA L4).**
- A START that fails with `SpeakerUnreachable` whose cause is a connection failure or timeout (`ConnectException`,
  `NoRouteToHostException`, `SocketTimeoutException`) shows `room_no_contact` with the room's name.
- After `lost` the player comes home (`:3238-3246`), so the message must carry the name (`PlayerHub.Message` gets an
  entry with the room's name).
- An HTTP error without XML from a speaker that did answer is also `SpeakerUnreachable` (`Soap.kt:187-188, 196`); it
  keeps "Kan ikke spilles på Sonos".
- No new string.

**Skip the knock (Q2).**

### AM-123 (8f09ead): a Spotify start that never starts gets one re-jump; the clock is held

**Ours:**
- no stall retry for a share link (`SonosSession.kt:778-781`);
- while TRANSITIONING the phase is BUFFERING (`SonosController.kt:763-764`) and polls are 5 s apart
  (`SonosSession.kt:736`);
- under a healthy socket, a start that reports PLAYING but is frozen is polled only every 60 s.

**Take (S).** After a share play or jump of ours lands (list or context), check polls at +4 s and +8 s.
- **Frozen** (QA L2): the same Track, PLAYING or TRANSITIONING at both, and `RelTime` not past the landing's + 1 s
  (RelTime has 1 s resolution). With a healthy socket, a `positionMillis` event that moved clears it at once.
- **The re-jump** (QA M4): one `queuePlay` of that position with the play's own start offset (a resume's place, not
  0), gated by `mayPlay`, hushed as any jump, once per generation, logged. It is sent only if all of these still hold:
  - `effectiveTransport(now)` is PLAYING;
  - `verbAt` is unchanged since the landing (`pause()` doesn't bump `gen`, `:1111-1136`);
  - `uid`, `gen` and `pending` (null) are unchanged.
- **A cost**: a slow real buffer (over 8 s) gets one restart at the same place.

**Tests**: frozen -> one re-jump at the start offset; moving -> none; a pause in flight -> none; a second freeze -> none.

### AM-124 (e4b05df): the socket's `playbackError` logged, the poll woken

**Ours:**
- dropped unread (`SonosEvents.kt:261-267`);
- `failureReason` logs a UPnP fault's code and a description of at most 40 chars (`sonos/FailureReason.kt:12`); joins
  log it (`GroupVerbs.kt:74`).

**Take (S, QA L3).**
- `playbackError` of our subscribed group -> one line and a confirm poll. The line has:
  - `errorCode` and `httpStatus`;
  - `reason` only if it matches `[A-Z0-9_]+`, else "other";
  - `itemId` as "the current item: yes/no".
- The same for any socket answer with `success: false`: namespace, command and `errorCode`.
- `releaseLogLine` only rewrites `scheme://` URLs (`logic/LogRedact.kt:10-17`), so nothing free-form goes in (design 54
  §2.14).
- It is diagnosis for the grouping failure we can't explain yet: a join is UPnP, so its reason is in the fault code we
  already log or in a socket error we drop today.

**Test**: `SonosEventsTest` fixtures, including a `reason` with a url -> "other".

## 7. Android 14-17, sizes, order

Nothing depends on the version: UPnP over OkHttp, the existing WebSocket, `Handler` timers. No platform API,
permission or behaviour change on 14, 15, 16 or 17. Nothing needs the emulator (no Sonos on it): every check is a JVM
test with recorded fixtures. The owner's speakers: §5.4's measurement, §5.5's R-row, and §4's R-row if Q1 says yes.

| Part | Size | Recommendation |
|---|---|---|
| §1 a listed dead row gets no slot | S | build |
| §2 context skips dead rows | S | build |
| §3 tests | S | build |
| §4 the trim | M | not built unless Q1 says yes |
| §5 volume push + one verdict, coordinator | M | decided (the owner, 2026-12-01) |
| §5.4 members' push | S | if the measurement succeeds |
| §6 AM-122 word / AM-123 re-jump / AM-124 log | S each | build; the knock skipped (Q2) |

Order: §1-§3, §6, §5 on one branch `music-152`. Docs at the build: `docs/notes/music/renderers-and-sonos.md` (Spotify
on a room, volume on a room, the event socket).

## 8. Owner questions (visible cost first)

Q1. **The trim.** Recommended: **no**.
- Without it, our app goes past every dead row (after §1 and §2), but the speaker's own previous button and the Sonos
  app's previous restart the song after a dead row instead of going back past it, and the grey rows stay in the Sonos
  app.
- With it (M), the household's queue is edited, so the rows go from the Sonos app too. The cost is either a later first
  sound (~0.3-2.5 s, edits before play) or edits while the first song plays (not measured whether that cuts the sound:
  one R-row before the build).

Q2. **AM-122's grey rows** for an unplugged room. Recommended: **skip**. A tap on one says "Fikk ikke kontakt med X -
er den på?" after §6. Greying costs a connection to every room at each sheet opening.

A note, not a question: the push now shows a raise above the cap made on the speaker's own buttons, but it can't tell a
kid from a parent. The cap keeps 26a §5.3's meaning: only our own sets are capped; an outside raise is never pulled down.

## 9. Design QA (rev 1 -> rev 2: 0H 4M 5L 7 nits, all taken; each checked against the code)

- **M1**, a listed dead row breaks list mode (`:2575`, `:2620`): confirmed, §0.2's row and §1.2-§1.4; Q1's wording.
- **M2**, own sets taken for outside changes (cap inside the play job, a busy actor): confirmed, §5.3 stamps sets at
  send time in the actor; an equal value always confirms.
- **M3**, without the socket the bug stays: confirmed (`:716`, `:727`, `:3340`). §5.3 is one verdict by time for every
  source, with the hold's last value taken at its end.
- **M4**, the AM-123 re-jump could override a pause (`:1111-1136`): confirmed, §6's guards.
- **L1**: the dead set only from a trusted map (§2.3).
- **L2**: the start offset, two polls and the 1 s resolution, a slow buffer's one restart (§6).
- **L3**: no free-form text in the log (§6).
- **L4**: the message carries the room's name; connection failures and timeouts only (§6).
- **L5**: the members' bases at an outside change (§5.3).
- Nits:
  - the subscribe reply's routing (§5.2);
  - `deviceVolume`/`adjustVolume` through `volumeOf` (§5.3);
  - the subscription's ack in `volumeStale` (§5.2, §5.3);
  - `withPage` and the restart's reset (§1.1);
  - the wrap when every row is dead (§2.2);
  - the second previous within 8 s (§0.2);
  - the cap note (§8);
  - the tests (§3, §5.5, §6).

## 10. The build (branch `music-152`)

Built: §1-§3, §5 (with §5.4 as measured, below), §6's AM-122 word, AM-123 re-jump and AM-124 log lines. Not built: the
trim (Q1) and the grey rooms (Q2). Deviations and choices:

- **§5.4, measured before the build (the owner, 2026-12-01, two grouped speakers, the coordinator's socket).**
  `playerVolume:1 subscribe` with a member's player id is refused; with the coordinator's own id it succeeds and pushes.
  `groupVolume:1 subscribe` on the group succeeds, pushes the group's value at once and again at every member's change
  (a member 5 -> 3: group 4; the coordinator 5 -> 3: its own `playerVolume` 3 and the group 4) within 10-40 ms. So the
  refused branch is built - no member subscription, no second socket (`MEMBER_VOLUME_PUSH` false; the other branch is
  that one line) - plus one addition: while grouped, our group's `groupVolume:1` is subscribed, and a value outside the
  mean of the volumes we know (its floor and ceiling: Sonos' rounding is no difference) makes the members stale - one
  read of them, debounced to one per 300 ms burst, never while a set of ours is in its hold.
- **The members' queued sets** resolve when their value went out after the press (`OwnVolumes`' order); our
  coordinator's when its actor job answered.
- **The at-end timer and the advance** count "our last item" and "our next" by slot too (§1.3's rule applied there):
  a list whose only rows after our item are dead rows of ours ends paused at its end, and repeat all wraps to the first
  item with a slot.
- **A context's wrap with every row dead** ends the session as our list's end does (nothing is sent).
- **`PlayerHub.Message`** is a sealed type now, so the no-contact word carries the room's name (§6, QA L4).
- **AM-123's watch** gives up 30 s after its first frozen look (or the landing) when no poll came to decide it; a first
  frozen look that comes at +8 s or later asks for its second look 4 s on, and the two looks are always 4 s apart.

Code QA (0H 1M 3L 4 nits), all taken:
- **M1**: "Til slutten" at the at-end timer holds on the next item that plays (a listed dead row is passed); with only
  dead rows of ours after it, our list ends paused.
- **L1**: while the read runs or the map is untrusted, our next passes an item whose read rows are all dead, so a
  natural advance over a listed dead row is never corrected to it.
- **L2**: a group value that comes during our own hold is looked at once when the hold ends.
- **L3**: with `groupVolume:1` acknowledged, an outside change on our coordinator leaves the members alone (measured: a
  coordinator-only change leaves them as they were; a member's change shows in the group's value); without it the
  members' bases go and they are read at once.
- Nits: the all-dead context wrap ends as our list's end does (`endPaused`, our sleep timer cleared); OkHttp's call
  deadline (`InterruptedIOException` "timeout") and our own spent budget are timeouts for AM-122's word; the late first
  look above; the tests named.

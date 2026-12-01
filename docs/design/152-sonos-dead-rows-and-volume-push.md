# 152 - Sonos: dead rows in a share link's queue, the volume pushed by the speaker

Status: DESIGN 2026-12-01 (rev 1), awaiting the owner's answers (§7) and design QA. §4 (the volume push) is decided (the
owner, 2026-12-01: the app follows what is done right on the speaker - track change, pause, volume). Music app only (`sonos/`, `logic/`);
no server, contract or DIDL change - nothing we send changes (the owner's "Ikke endre noe i didl!!"); §2 only reads the
`flags=` of the `res` the speaker already returns in the queue Browse we already do. Prior art: palchrb/vibb
8705eed + 274e1de (AM-127), 1b4c4e5 (AM-122), 8f09ead (AM-123), e4b05df (AM-124) - a reference, not a constraint (the
owner, 2026-11-30: "jeg ønsker best funksjon"). Paths are under `music/app/src/main/java/me/vibb/music/`; line numbers
are main at 028f128ed.

## 0. Is the trim needed? No - for our app. One real gap is in context mode, and a read-only fix closes it.

**What vibb measured (2026-12-01, the owner's speakers).** After a Spotify ShareLink each queue row's `res` is
`x-sonos-spotify:spotify%3atrack%3a<id>?sid=9&flags=NNNN&sn=6`: 8232 a playable track, 8240 a dead row (grey in the Sonos
app; 1 of 30 and 15 of 289 rows, so 3-5 %), 4104 a podcast episode (playable). A play of a dead row X shows the next row
D at the first read (0.0 s, TRANSITIONING); X is never reported. Sonos' own previous from D lands on X and jumps
straight back to D. vibb needed the trim because it **counted rows**: crossing X it played D twice and then stayed one
row behind.

**Our app maps by uri, not by counting rows.** `QueueMap` gives each of our listed items its queue slot by its uri
(`logic/SonosQueue.kt:88-97`). X is a queue row with no item: `itemAt(X)` is null and no item's slot is X. Every path
that crosses X, checked in the code (C, X, D at queue slots k, k+1, k+2; C and D listed one after the other):

| Path | What happens | Safe? |
|---|---|---|
| The speaker's own advance C -> X -> D | The poll shows Track k+2 = D: `queueMoved` takes `itemAt(k+2)` checked by its uri (`SonosController.kt:2560-2564`) -> `index` = D. Natural boundary by C's anchor; `ourNext` (D) == idx, so no correction (`:2620`). C is marked done. | yes |
| Our next from C | `stepTo` -> our next item D -> `slotOfItem` -> k+2 (`:2268`). Never `Track + 1`. | yes |
| Our previous from D | Item C -> slot k. Over 5 s into D: D from 0 (`logic/Transport.kt`). | yes |
| A pick of D, a mash | A slot by item (`:2268`); a mash sends the last want's slot (design 151 §4). | yes |
| The landing check | `shareLanded` (`logic/SonosQueue.kt:358-362`, `SonosController.kt:1720`) accepts the asked slot, or a later one the map names by uri. | yes |
| A follow, adopt, resume | `learn` -> `fixIndexFromTrack` (`:2440-2477`): `itemAt(Track)` checked by its uri. A resume plays a stored item by its slot. | yes |
| The at-end timer, our list's end, repeat | `atEndAction` uses only "a row exists after our last item's slot" (`logic/SonosQueue.kt:283`); a wrap jumps to the first item's slot. | yes |
| Queue arithmetic | `QueueMap.follows` (`itemAt(slot + 1)`, `:147-150`) has no caller outside its tests; the socket's `nextUri` is parsed and never read. | yes |
| The speaker's own previous button, the Sonos app's previous (list mode) | On D, previous -> X -> D again: Sonos restarts D. Our poll sees the same Track and uri, so nothing changes (`:2541`); the bar goes to 0. | no harm to our app; the kid can't go back past X with the speaker's own previous button |
| **Context mode** (`spotifyMode = context` on a room) | `stepContext` steps by row: `to = from ± 1` (`SonosController.kt:2680`). **Next from C** asks for X; the speaker plays D; the play waits for k+1, and the context's map names only the context track (`:2223`), so it lands only when `SETTLE_MS` (8 s, `:3542`) has passed. Meanwhile `ctxBase` = k+1 (`:2686`), so **a second next asks for k+2 = D and restarts D: D twice, one row behind** (vibb's bug) until the settle runs out and `contextMoved` clears `ctxBase` (`:2641`). **Previous from D** asks for X, and Sonos goes back to D: previous never gets past a dead row. | **no** |
| Storytel, NRK, RSS | Direct uris with our DIDL: no queue rows. | n/a |

**Verdict.** In list mode (the default for a Spotify entry) our app is safe: a dead row is a queue row without an
item, and no path counts rows. Context mode is not safe. The smallest fix needs no queue edit (§2): read the flags we
already receive, and let a context step skip a dead row. Trimming would also help the speaker's own previous button
and the Sonos app's previous, and would take the grey rows out of the Sonos app. That costs edits to the household's
queue, plus either a later first sound or edits while the first song plays (§3). **Recommended: no trim** (Q1). What
earns a place: §1 (one pinning test), §2 (the context fix), §4 (the volume push), §5 (what of AM-122/123/124 we lack).

## 1. The pinning test (list mode) - S

`SonosShareTest`: a recorded queue `C (8232), X (8240, not in our list), D (8232), E` with C, D, E listed, read from a
Browse fixture (`browse_queue_dead.xml`: the shape of `browse_queue_page.xml` with `&flags=` added, fake ids under
the fake values rule in `docs/notes/music/test-fakes.md`). Each case is a separate test:
- natural advance: C plays to its end, the poll shows Track = D's slot -> `index` D, no jump sent, C done, D bookmarked
  once;
- next from C -> one jump to D's slot; then next -> E (never D again);
- previous from D under 5 s -> C's slot; over 5 s -> D from 0;
- a mash C -> next, next within 400 ms -> one leading jump (D) and the held want E, never D twice;
- adopt with the speaker on D -> `index` D.

## 2. Context mode skips a dead row (read-only) - S

1. `QueueRead` gets `dead: Set<Int>`, the positions whose `res` is a Spotify queue uri (`trackSpotifyUri` != null)
   **and** has `flags` exactly 8240. `readPage` (`sonos/SonosTransport.kt:386-390`) reads the flag from the same
   `page.res` string that `trackSpotifyUri` already decodes. Today the query is dropped (`logic/SonosQueue.kt:32`), and
   `Soap.parseQueuePage` keeps `res` whole (`sonos/Soap.kt:201-205`). Pure: `logic/SonosQueue.kt` `queueFlags(res): Int?`
   (vibb's `_flags_of`: the `flags` query value as an int, else null). Any other value (8232, 4104, unknown, none) is
   playable. A release log line once per read gives the counts per flag value, numbers only (vibb logs unknown values;
   ours logs counts, never an id).
2. `stepContext` (`SonosController.kt:2679-2682`): `to` = the first position in the step's direction that isn't in
   the map's `dead` (`logic/` `contextStep(from, forward, length, dead): Int?`); none before the queue's end -> "past
   the queue's end: nothing", as today. A repeat-all wrap (`:2267`, position 1) goes to the first position that isn't dead.
   While the read is still running, a position not yet read counts as playable (today's behaviour).
3. List mode needs nothing: our items are never dead rows. A listed track whose row is 8240 (the server's account
   could play it, the household's can't) is a slot Sonos skips. Our jump there lands on the next row and follows it as
   design 151 B already does. Unchanged.
4. Tests (`SonosQueueTest`, `SonosShareTest`): `queueFlags` (8232, 8240, 4104, none, junk); the dead set from the
   fixture; context next from C -> D's position (one jump, landed at once); previous from D -> C; dead rows at the end
   -> nothing; the wrap past a dead first row.

## 3. The trim, if the owner wants it anyway (Q1) - M, not recommended

If Q1 says yes, the bounds are these, with each departure from vibb's measured way named:
- **Which rows.** Only share-link sessions (`Kind.SPOTIFY_SHARELINK`, list or context; never `shareOne`, adopt or a
  follow, and never Storytel, NRK or RSS, which have no queue of rows). Only positions first..length of the add, and
  only rows in §2's `dead` (flag exactly 8240). Nothing at all when the dead rows are half the rows read or more (a
  Sonos change of meaning must never empty a queue; measured 3-5 %). A dead row is never the playing row (Sonos never
  reports it).
- **When.** After the play has started, as its own actor job behind the rest of the read (the map is `reading`
  meanwhile, so jumps look up their slot in the actor, N6). Before play (vibb's order) would delay the first sound by
  the full read plus the removes (~0.3 s for 30 rows, ~2.5 s for 289 rows with 15 dead). After play, the edits happen
  while the first song plays. Removing rows before the playing one is not measured: it must not cut the sound (R-row).
- **How, and the guard.** Highest row first. Before each `RemoveTrackFromQueue(InstanceID 0, ObjectID Q:0/<pos>,
  UpdateID <current>)`, one `BrowseMetadata` checks that `UpdateID` and `childCount` are what the last step left
  (`childCount` exactly one less each time); anything else stops the trim. vibb passes UpdateID 0. Whether Sonos
  enforces a real one is not measured: if it does, each remove is atomic, and if not, it is harmless. Afterwards the
  whole queue is read again, and that read is the map (vibb's rule: trust the new read). `host.shared` stores its
  UpdateID. Socket `queueVersion`s during the job are ignored (the map is `reading`), and the next one is checked
  against the new read by the existing `REREAD` (`SonosController.kt:2490-2503`).
- **A group.** The queue is the coordinator's: one job on our session's uid, nothing per member.
- **A podcast show link.** Its episodes are 4104 and are kept. An 8240 episode would go, like any dead row.

## 4. The volume pushed by the speaker - M, decided (members +S after a measurement)

**What is done right on the speaker reaches us today, except the volume.** The socket subscribes our coordinator's
`playback:1` (state, position, `itemId`, `queueVersion`, modes) and `playbackMetadata:1` (`SonosEvents.kt:283-289`,
parsed at `:300-331`). In `SonosController.onSocket` (`:1885-1918`), a pause or a play on the speaker (its buttons, the
Sonos app) is a PAUSED or PLAYING state. It wakes a confirm poll, and outside our own verb's window it is the effective
transport (`playback`, `confirmFor` `:1985`). A track change is a new `itemId` (`:1896`), polled every second until
UPnP's TrackURI shows it (design 53-d). Then `queueMoved` (`:2554`) follows it. Playback is per group, so a press on a
member's buttons acts on the group our coordinator's subscription covers. Three gaps:
- the volume is per player and isn't subscribed at all (below);
- while the socket is down (Wi-Fi changing, the reconnect backoff up to 300 s, a park; `SonosSocket.kt`), the polls'
  normal 5/15 s cadence picks up a pause or a track change, and the 60 s aux the volume. After a reconnect, the
  volume subscription's first event brings the current value (item 2 treats it as an outside change when it
  differs);
- with no session of ours there is no socket (`socketWanted`, `SonosSocket.kt:58`), and nothing is followed. That is
  correct: nothing of ours plays.


**Today.** Our coordinator's base is our own last set (`volOpts[uid]`, `SonosController.kt:402-405`). It never gives
way to an outside change during a session: it is cleared only at a follow (`:2145`), and a read replaces only a
member's set (`absorb`, `:3413-3420`). The 53-d read before a key press runs only while `volOpt` is null (`:3322`). So
**after a parent turns the room down in the Sonos app (40 -> 15), the kid's next "+" sends 43**. The slider shows 40
too (`deviceVolume`, `:716`). The aux reads GetVolume at most every 60 s (`SonosSession.kt:609-625`, `AUX_MIN_MS`
`:884`).

**The push** (measured by vibb on the owner's speakers: subscribe -> success, then an event with the current volume;
`type: playerVolume`, `playerId`, body `{volume 0..100, muted, fixed}`; 10-20 ms after a SetVolume):
1. `SonosEvents.Plan` (`sonos/SonosEvents.kt:215-298`): once our `player` is known (`:274`), it sends `playerVolume:1
   subscribe` with `playerId` = our player, at every connection (also after a reconnect). A `playerVolume` message for
   a subscribed player becomes `SocketEvent.Volume(playerId, volume, muted, fixed, at)`. A refused subscribe is
   logged and leaves `healthy` alone: the volume is extra, never part of health. Today `else -> Step()` (`:261-267`)
   drops it.
2. The controller, per room u (pure in `logic/GroupVolume.kt`: `volumeEvent(hold, now, v): VolumeVerdict`):
   - every own set (`setVolume` `:3260`, `ownMemberSet` `:3403`, the start's cap `tookVolume` `:1604`, the sleep
     ramp's steps and restore) sets `hold[u] = (value, at)`;
   - an event within `VOLUME_HOLD_MS` (3 s, vibb's) of the hold: equal to the hold's value -> confirmed, the hold
     ends; any other value -> ignored (a step on its way, e.g. 33 while 36 is held after quick presses);
   - outside a hold, an event that differs from what the app knows is an **outside change**. It becomes the room's
     value: `volLive[u] = v`, `volOpts[u]` dropped. `volumeOf` (`:727`) reads `volOpts ?: volLive ?: snap/volRead`.
     The next press steps from it and the slider shows it. Logged as "sonos: volume changed outside the app (a -> b)",
     numbers only. As 26a §5.3 says, it is never pulled down to the cap. Because the value goes to `volLive` and not
     `volOpts`, `capChanged` (`:3432-3440`, which lowers only our own sets) never touches it.
   - `muted` is ignored (our hush mutes on every play), and `fixed` is logged once.
3. While the subscription is acknowledged and the socket open, `volumeStale()` (`:3350`) counts the last event as a
   read. A key press then sends at once, without the 53-d GetVolume first. Without the socket everything is as today.
   The aux GetVolume stays (60 s, cheap, the fallback).
4. **A group** (design 53 §2.12). The socket dials our coordinator. Whether its socket takes `playerVolume:1
   subscribe` for another `playerId` is **not measured**: the playback subscribe for another group answered MOVED
   (design 53 §0.1, the probe's `--all`). R-row on the owner's speakers: a group of two, subscribe for the member
   through the coordinator's socket. If it succeeds, every member in our group is subscribed at each `groups` change,
   and the same hold rule replaces `absorb`'s read race (`volGen`) for those rooms (+S). If it fails, members keep
   today's reads (the sheet opening, a member change). No second socket per member: that would double the dials and
   parks of design 53 for a slider.
5. Tests: `SonosEventsTest` with a fixture `ws/player_volume.json` (vibb's shape, a fake player id): the subscribe
   after the player is resolved, the event parsed, a refusal leaving `healthy` unchanged. `SonosControllerTest`: own
   30, event 27 within 3 s ignored, event 30 confirms; after 3 s an event of 15 -> the next "+" sends 18 and the
   slider shows 15; an outside 80 over a cap of 60 is never pulled down, and `capChanged` leaves it; with the
   subscription live a key press sends no GetVolume. R-rows (owner's speakers): event timing and fields after a set
   and after the Sonos app's slider; the member measurement in item 4.

## 5. vibb AM-122, AM-123, AM-124 against our code

| vibb | Ours today | Verdict |
|---|---|---|
| AM-122 1b4c4e5: unplugged rooms grey in the picker (a 1 s TCP knock per room at each look); a failed hand-off says "could not play there" | A "+" that fails shows "Fikk ikke kontakt med X - er den på?" for 30 s (`ui/OutputRows.kt:119`, `playback/PlaybackService.kt:2741`, `GROUP_FAILED_MS` `:3279`). A switch to a room that fails at START ends in `Lost` (`SonosController.kt:1675-1678`, `SonosRenderer.kt:603`) -> "Kan ikke spilles på Sonos" (`PlaybackService.kt:3241`). For an unplugged room that word blames the music, not the room. No knock. | **Take the word, S**: a START that fails with `SpeakerUnreachable` (switch, start) shows the existing `room_no_contact` line for that room. No new string. **Skip the knock** (Q2): it costs one connect per room at each sheet opening, a tap that fails already says why, and Sonos drops an unplugged room from its topology after a while. |
| AM-123 8f09ead: a Spotify start the speaker accepted but never started (same Track, position frozen 8 s) -> one re-jump; the clock held while buffering | No stall retry for a share link (`SonosSession.kt:778-781`, design 54 §2.5); the retry for our own uris is Stop/Play (`SonosTransport.kt:888-900`). While TRANSITIONING the phase is BUFFERING (`SonosController.kt:763-764`) and polls stay at 5 s (`SonosSession.kt:736`). A PLAYING-but-frozen start under a healthy socket is polled only every 60 s (53-d). | **Take, S**: after a share play or jump of ours lands (list or context), one check poll 8 s later. Same Track, `RelTime` not moved, PLAYING or TRANSITIONING -> one `queuePlay` of that position (gated by `mayPlay`, hushed as any jump), once per generation, logged. The bar: while PLAYING the anchor extrapolates, so it is re-based to the frozen value at that poll (no new rule). Test: `SonosControllerTest`, frozen -> one re-jump; moving -> none; a second freeze -> none. |
| AM-124 e4b05df: the socket's `playbackError` logged (named fields only), the poll woken | Dropped unread (`SonosEvents.kt:261-267`). `failureReason` logs a UPnP fault's code and a description up to 40 chars (`sonos/FailureReason.kt:12`); joins log it (`GroupVerbs.kt:74`). | **Take, S**: `playbackError` of our subscribed group -> one log line with `errorCode`, `reason`, `httpStatus`, `itemId` (each cut to 60 chars, never a url) and a confirm poll. The same for any socket answer with `success: false` (its namespace, command and `errorCode`). This is diagnosis for the grouping failure we can't explain yet: a join is UPnP, so if the speaker says why, it is in the fault code we already log or in a socket error we drop today. Test: `SonosEventsTest` fixture. |

## 6. Android 14-17, sizes, order

Nothing here depends on the version: UPnP over OkHttp, the existing WebSocket, `Handler` timers, and no platform API,
permission or behaviour change on 14, 15, 16 or 17. Nothing needs the emulator: there is no Sonos on it, and every
check is a JVM test with recorded fixtures. The R-rows (§3 if chosen, §4.4, §4 timing) need the owner's speakers and
come in one session.

| Part | Size | Recommendation |
|---|---|---|
| §1 pinning test (list mode) | S | build |
| §2 context mode skips dead rows | S | build |
| §3 the trim | M | not built unless Q1 says yes |
| §4 volume push, coordinator | M | decided (the owner, 2026-12-01) |
| §4.4 members' push | S | after the R-row, if it succeeds |
| §5 AM-122 word / AM-123 re-jump / AM-124 log | S each | build; the knock skipped (Q2) |

Order: §1 + §2, §5, §4 (one branch `music-152`); docs at the build: `docs/notes/music/renderers-and-sonos.md`
(Spotify on a room, volume on a room, the event socket).

## 7. Owner questions (visible cost first)

Q1. **The trim.** Recommended: **no**. Without it, the speaker's own previous button and the Sonos app's previous
restart the song after a dead row instead of going back past it, and the grey rows stay in the Sonos app. Our app's
own buttons go past it either way (after §2, context mode too). With it (M): the household's queue is edited, so
those rows are gone in the Sonos app too. The cost is either a later first sound (~0.3-2.5 s, edits before play) or
edits while the first song plays (not measured whether that cuts the sound - one R-row before the build).

Q2. **AM-122's grey rows** for an unplugged room: recommended **skip**. A tap on one says "Fikk ikke kontakt med X -
er den på?" after §5's fix. Greying costs a connect to every room at each sheet opening.

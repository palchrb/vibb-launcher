# 151 - Sonos: a moved speaker redials, steps past an unlisted row, a mash plays twice

Status: rev 2 BUILT 2026-11-30 on `music-151` with variant B (§9 Build notes; A not built), awaiting code QA (rev 1
8f2a0bdd2, its design QA in §8). Music app only, `sonos/`,
`playback/` + `logic/`; no server, contract or DIDL change - the DIDL, `ShareLink`'s metadata and `PlayBodies` are
untouched (the owner's "Ikke endre noe i didl!!"). Prior art: vibb main 102b2ae (AM-115), df5e050 + 36bb199 (AM-119) -
a reference, not a constraint (the owner, 2026-11-30: "jeg ønsker best funksjon"); §6 says where we differ. Paths are
under `music/app/src/main/java/me/vibb/music/`.

## 1. Findings

- **AM-115.** `SonosSocket.connect` (`sonos/SonosSocket.kt:566`) reads the ip only when it dials; a changed ip resets
  the refused streak (`:579`) but not the wait already scheduled (`schedule`, `:625`: up to 300 s, or the park
  re-check). `Target` (`:525`) has no ip, so `want()` (`:554`) never re-fires on a move. Every topology answer heals the
  cache (`RoomDirectory.answered`, `sonos/SpeakerCache.kt:471` -> `applyTopology` `:150` -> `update` `:183`), but nobody
  tells the socket: after a DHCP move (or a reboot at the same ip during a 300 s wait) the events are gone for up to
  5 minutes. A gate-refused ip (`:574`) is never dialled again for that target, even once the cache holds a good one.
- **AM-119.** The server's listing leaves out every Spotify row that isn't a playable `spotify:track:` for its account
  (`server/src/spotify.rs:2490-2501`: episodes, local files, `is_playable: false` - counted in `spotify_skipped`,
  `music_sweep.rs:883`); the speaker expands the share link with all of them. Our jumps go by slot and never land on
  one (`QueueMap`, `logic/SonosQueue.kt:88`); the speaker's own advance does. Then `queueMoved` keeps `index` on the old
  item (`sonos/SonosController.kt:2389-2393`, the unmapped look: the speaker's title in that item's place, no number,
  `SonosRenderer.kt:625-633`) and a next is `index + 1` (`logic/Transport.kt:47`): on a dead row Sonos skips on by
  itself, so a next pressed before our poll follows replays the song Sonos moved to; on a row that plays fine on the
  household's account the steps are relative to an item that isn't playing.
- **Mash.** `stepTo` (`SonosController.kt:1195`) flips `index` at once and starts `stepNext` (`:1227`) when nothing is
  in flight; presses during a play coalesce latest-wins, but the next want goes the moment the previous play lands. Each
  play is a hushed jump (~0.5-1 s), so a mash plays a snippet of each want current at a landing (the owner's log,
  2026-11-30: 2,3,6,10,8,9,8,9 in 9 s). The context path (`stepContext`/`ctxNext`, `:2476`/`:2504`) is the same. Every
  next/prev - the app, the notification, a headset, Bluetooth, the launcher's card, design 27's swipe, a pick on the
  loaded entry - reaches `stepTo` one way (`KidPlayer.seekToNext` -> `skipNext` -> `goTo` -> `SonosRenderer.seekTo`,
  `playback/PlaybackService.kt:740-743, 1871-1908`; `sonos/SonosRenderer.kt:384, 661-667`). **The phone's own player
  needs nothing**: `LocalRenderer.seekTo` is `exo.seekTo` (`playback/LocalRenderer.kt:179`), in process - ExoPlayer
  drops the previous load, a copy starts in tens of ms, the sound stops with the presses. The web player already
  coalesces (300 ms trailing, `logic/Spotify.kt:259`, `spotify/SpotifyRenderer.kt:731-757`); unchanged.

## 2. AM-115: a moved or returning speaker redials at once

1. `SpeakerCache` publishes `players: StateFlow<Map<String, Seen>>` (uid -> ip and `seenAt`), set inside `update` from
   the doc it just wrote. `SonosRenderer` collects `players.map { it[controller.uid] }.distinctUntilChanged()` in
   `watches` on the service's main scope (next to the Wi-Fi watch, `:251`) and calls `socket.cacheChanged(seen)`; the
   socket stays main-confined. No new traffic: the socket never triggers discovery.
2. `cacheChanged`: nothing without a target or while a connection is **open** (it answered; if it ends, the retry
   reads the cache), and nothing for an ip the gate refused (`refusedIp`, kept with `gateRefused`). Otherwise:
   - **another ip** than `lastIp`, or any ip but the refused one after a gate refusal (code QA L3): a connect still opening at the old ip is cancelled (not counted; its late callbacks
     carry an old id and are dropped - harmless), `gateRefused` cleared, `backoff.moved()` (step and refused streak to
     0), `retryToken++` (the wait or park re-check dropped), and a dial;
   - **the same ip, a `seenAt` more than `REBOOT_GAP_S` (90 s) newer** while we wait to retry (code QA L2: the 60 s
     group watch stamps it every answer, so only answers missed and then one again - a reboot at the same address):
     `retryToken++` and a dial, the step and the refused streak kept - five refusals still park it.
   - Either dial goes at once, or at the last dial + `REDIAL_FLOOR_MS` (1 s) if that is later, as one scheduled dial.
     `connect` reads the cache as today; a park at the old ip is void (`parkedUntil`), one earned at this ip holds.
3. Bounds: every redial needs a topology answer (groups events debounced 300 ms, the 60 s group watch, the sheet, the
   follow probe) and is 1 s after the last at the soonest. `moved()` resets the step only for an ip not dialled in the
   last 5 minutes, so an ip that flaps A/B/A keeps its step: each flap still dials once (>= 1 s apart), and a failure
   there waits the step it had reached, never 1 s again (code QA nit b).

## 3. AM-119: steps past an unlisted row - two variants, B the default

**B (default, no queue edits).** The speaker's queue stays as the link made it; the steps follow where it really is.
1. While the unmapped look holds (`playing.index == -1` with a polled `Track` p, share list mode), `index` is the
   listed item with the nearest slot before p (`QueueMap`; the first item when none) - where the screen shows the
   speaker's title, as today. A new `Renderer.stepFrom(forward): Int?` (null for every other case and renderer) gives
   `skipNext`/`skipPrevious` (`PlaybackService.kt:1871-1893`) the target before `nextAction`/`previousAction`: next =
   the first listed item whose slot is after p, previous = the last whose slot is before p (previous more than
   `PREV_RESTART_AFTER_MS` in restarts the row at 0, as today); past the ends, the usual wrap. Pure:
   `QueueMap.after(p)`/`before(p)` in `logic/SonosQueue.kt`.
2. The step's actor job reads `Track` once more (one `GetPositionInfo`, only for a step from the unmapped look): if the
   speaker moved on since the poll (a dead row it skipped), the target is taken from the live position - a next never
   replays the song Sonos moved to. The answer's position corrects `index` on main as a landing does.
3. What the kid hears: a row that plays on the household's account (an episode, a track only the server's account or
   market can't play) plays through, with the speaker's title and no number; a dead row is skipped by Sonos. Nothing is
   written for it (no bookmark, no done mark), as today.

**A (opt-in, only if the owner prefers; §7 Q1).** After a transfer of ours lands in list mode (never adopt, follow,
context, `shareOne`, or a list a sync changed meanwhile), unlisted rows leave the speaker's queue - in the Sonos app too.
- Guard (pure `deadRuns`): the read complete, `UpdateID` known, length = the add's new length and at most 1000 (the
  read's cut), every listed uri present (vibb's guard); a row is dead when its uri isn't in the listed set. At most 10
  runs, else nothing is touched (logged).
- One actor job: `GetPositionInfo` (the playing row is kept), `BrowseMetadata` pre-check (`UpdateID` and `childCount` as
  read), `RemoveTrackRangeFromQueue(InstanceID 0, UpdateID, StartingIndex 1-based, NumberOfTracks)` per run, highest
  first, `NewUpdateID` chained; the post-check (`childCount` as expected, `UpdateID` = the chain's) -> the spliced read
  is the map, `playing`/`pending.position` shifted; anything else -> a full re-read, no trim. A fault on the action is
  remembered as "unsupported" for the process.
- During it the map is "reading" (jumps look their slot up in the actor); a socket version that reads MOVED after it is
  confirmed by one UPnP `BrowseMetadata` before the map is untrusted.

## 4. A mash plays twice: the leading press and the final want

1. `MASH_QUIET_MS = 400` (`logic/`): above Android's double-tap timeout (300 ms) and a mash's tap gaps (150-300 ms, a
   child's a bit slower), below what a "listen, then next" takes; the final want sounds ~0.4 s + one jump after the last
   press. 300 ms (the web player's) is tight for a kid; 600 ms makes a deliberate "next, next" feel slow.
2. A press while playing (`stepTo`'s playing branch, a pick on the loaded entry, `stepContext`): `index`/`ctxBase`,
   `pending` and the screen take the want at once, as now. **Leading** - nothing in flight, no want held and the
   previous press `MASH_QUIET_MS` or longer ago - plays at once. Otherwise the want is held and sent once the play in
   flight has landed (`done`) and `MASH_QUIET_MS` passed since the **latest** press - or `MASH_HOLD_MAX_MS` (1.5 s)
   since the first held press, whichever is first (`work.after` on main, one timer, a token). The cap keeps a long mash
   from holding `pending` - which the belt (`pollTick`'s Pause when playing isn't allowed), `armAtEnd` and the time
   rule's pause wait behind - more than 1.5 s; a mash longer than that plays its want then and holds again. Pure:
   `mashDelay(now, lastPressAt, firstHeldAt, leading)`. A held want whose send finds `mayPlay()` false is dropped
   (`playIndex`'s gate) and the belt runs at the next poll.
3. **Other presses while a want is held** (the last intent wins, `:981`, `:1062`): play or the tile -> sent at once.
   Pause -> not sent: its `pending` dropped, `index` stays on it with `startPending` at 0, the pause goes to what plays
   (bookmarked as today); play later starts the want. A seek -> sent with that start (clamped by its listed duration
   less `SEEK_TAIL_S`). `stepTo`'s not-playing branch (`:1198-1209`), stop, a load, a follow, close: the token dropped
   (`endSession` already clears the want).
4. The share link needs nothing more: its steps are `queuePlay` jumps, or transfers on an untrusted map - where the
   debounce saves the most (one transfer per burst instead of one per landing).

## 5. Tests (JVM, the existing fakes: `FakeWork`/`FakeClock`/`FakeSpeaker`, `SonosSocketTest`'s `Main`)

- `SonosSocketTest`: at the 60 s step a moved ip dials at once, the old timer never fires; the same ip and seenAt,
  nothing; a newer seenAt while waiting dials, the streak kept (the park still comes); a move within 1 s of a dial waits
  the rest; the new ip refused -> 1 s; A/B/A within 5 minutes keeps the step; an open socket stays, an opening one is
  redialled; a refused ip again, nothing; parked at the old ip -> dials. `SpeakerCacheTest`: `players` per write.
- `SonosQueueTest`: `after`/`before` - gaps, duplicates, before the first slot, past the last. `SonosShareTest`: a
  natural advance onto an unlisted row -> the unmapped look, `index` on the slot before; next -> the first slot after;
  previous within 5 s -> the slot before; the speaker moved on before the step's job -> no replay; nothing written.
- `SonosControllerTest` (+ `mashDelay`): presses 100 ms apart -> the leading play plus one of the last want 400 ms after
  the last press; 3 s of presses -> a play at 1.5 s, then the last; `index` follows every press; pause in the window ->
  no play, index on the want; play -> sent at once; `mayPlay` false at the send -> nothing; the context path the same.
- Variant A only if chosen: `deadRuns`, the checks and the chain against `FakeSpeaker.removeTrackRange`, a
  `fake-sonos.py` action, and on the real room the action's answer and a stale UpdateID (design 54 R6).

## 6. Deviations from vibb; Android 14-17

- AM-115: vibb kicks the socket from `_save_cache` on an ip change; ours also redials a returning speaker at the same
  ip, keeps a 1 s floor and the flap rule, cancels the dial still opening, retries a gate-refused target.
- AM-119: vibb drops the unlisted rows before Play. Ours by default edits nothing and steps from the speaker's real
  position (rows that play for the household stay playable); A is vibb's idea with our checks.
- Mash: vibb has none on Sonos (its AM-118, a play press mid-mash, is §4.3's last-intent rule).
- Android 14-17: nothing version-dependent (UPnP over OkHttp, a `StateFlow`, `Handler` timers; no platform API,
  permission or behaviour change on 14, 15, 16 or 17). Docs at the build: `docs/notes/music/renderers-and-sonos.md`.

## 7. Owner question (one)

Q1. Unlisted rows: B (default) leaves the speaker's queue as Spotify's link made it and steps from where the speaker
is; A removes from it - in the Sonos app too - every row our list lacks: tracks Spotify can't play, podcast episodes in
the playlist, and tracks unplayable only for the server's Spotify account or market that play fine on the household's
Sonos account. Recommended: B.

## 8. Design QA (rev 1 -> rev 2, 1H 4M 6L 4 nits)

H1, M1, M2, M4: the trim removes more than dead rows and needs chunk positions, an UpdateID pre-check and a socket
race rule -> §3 is two variants, B (no edits) the default, A cut to one job with those checks. M3: the hold is capped at
1.5 s (§4.2). L1: the collector is per uid and distinct, a refused ip is remembered. L2: a same-ip topology answer
redials. L5: a pick is a press, the not-playing branch drops the token. L6: the flap rule (§2.3). Nits: StartingIndex
1-based and the 1000 cut in A only; the cancelled dial's race (§2.2); the title.

## 9. Build notes (2026-11-30, `music-151`, variant B; A not built, no `RemoveTrack*` anywhere)

Built as §2, §3 B and §4, with these choices where the code asked for one (the owner's "best funksjon"):
- §2: `SpeakerCache.players` holds `Seen(ip, seenAt)` per uid and starts from the file, so the collector's first value
  equals what the socket dialled (no redial). The collector hands `(uid, seen)`; the socket checks the uid against its
  target. The flap rule keeps the step only; the refused streak starts over on any move, as qa-53c-code 1 already did.
- §3 B: `SonosController.stepFrom` (the renderer's `stepFrom`) needs a trusted map read whole; else the service's own
  rule. The re-read is a `retarget` lambda handed to `queuePlay`: one `GetPositionInfo` in the same actor job, after
  the hush and the cap, right before `Seek TRACK_NR`; a failed read keeps the asked target. Only next and previous
  from the look re-read - a pick is the kid's own choice. Under the look a pick (or a previous) to the place-holding
  `index` is a step, not a seek (`SonosRenderer.seekTo`, `unmappedNow`). The landing's position corrects `index`; the
  tail cadence's hint stays the asked item's until the next confirmed change. A natural advance from our item onto an
  unlisted row was already corrected toward our next (§2.6 of design 54), so the look comes from a pressed move, a mode
  we didn't set or a guessed boundary - the tests use a pressed move.
- §4: one timer and token for the list and the context; a timer that fires sends (a newer press re-arms with a new
  token). A follow keeps a held want: it goes to the room the stream moved to, as a want in flight always has (dropping
  it would leave the screen on a want nobody sends). A context's held want is dropped at a pause (a context has no
  index of ours to start it from later: play resumes what plays); at a seek it goes at once, the seek after it.
- Tests: `SonosSocketTest` (4), `SpeakerCacheTest` (1), `SonosQueueTest` (1), `TransportTest` (1), `SonosShareTest`
  (3, one updated: the look's index), `SonosControllerTest` (3, one updated: a new burst waits out the quiet),
  `GuardsTest` (the renderer's `seekTo` line).

Code QA (2M 5L 3 nits), all fixed on `music-151`:
- M2 - **§3 B.2 changed** (best behaviour over the note): the re-read takes `RelTime` too (`QueueMap.retarget`, before
  the hush). The speaker still on the polled row, or nothing read: as asked. Moved onto another row less than
  `PREV_RESTART_AFTER_MS` (5 s) ago: as asked - and when that row is the asked one, nothing is sent (`PlayResult.sent`
  false, no event owed): Sonos skipped the dead row and just started D, D plays on. On the new row 5 s or more: from
  there (next after it, previous before it). Never a song twice, never a song skipped unheard.
- M1: a held step refused at its send (`mayPlay()` false) is `dropped` - no pending left to hold the poll at the settle.
- L1: a reorder with a held want keeps it when it is the kept item (now 0), else drops it.
- L2, L3, nit b: §2.2 and §2.3 above.
- L4: `Renderer.offQueue` (a room's unmapped look): `startedPlaying` clears no news and marks nothing for the
  place-holding index.
- L5: a seek while a context's want is held starts the held jump there (`queuePlay`'s start), never a seek of the
  track in flight.
- Nit a: `stepFrom`'s answer counts only while the speaker's row is the one it was asked from. Nit c: play/tile/seek
  send the held want without the quiet once (`flushNow`); a press after it keeps the quiet rule.
- Tests added: the refused send and the belt, the retarget rule (pure) and the three re-read outcomes (no jump, from
  live, a failed read keeps the target), a reorder and a follow with a held want, the 60 s watch never redials, the old
  ip back after a gate refusal, the context's held seek, `startedPlaying`'s guard.

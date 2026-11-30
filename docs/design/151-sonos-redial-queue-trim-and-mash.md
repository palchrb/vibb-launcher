# 151 - Sonos: a moved speaker redials, dead rows leave the queue, a mash plays once

Status: design, 2026-11-30 (no code). Music app only, `sonos/` + `logic/`; no server, contract or DIDL change - the
DIDL, `ShareLink`'s metadata and `PlayBodies` are untouched (the owner's "Ikke endre noe i didl!!"). Prior art: vibb
main 102b2ae (AM-115), df5e050 + 36bb199 (AM-119) - a reference, not a constraint (the owner, 2026-11-30: "jeg ønsker
best funksjon"); where this differs, §5 says why. Paths below are under `music/app/src/main/java/me/vibb/music/`.

## 1. Findings

- **AM-115.** `SonosSocket.connect` (`sonos/SonosSocket.kt:566`) reads the ip only when it dials; a changed ip resets
  the refused streak (`:579`) but not the wait already scheduled (`schedule`, `:625`: up to 300 s, or the park
  re-check). `Target` (`:525`) has no ip, so `want()` (`:554`) never re-fires on a move. Every topology answer heals the
  cache (`RoomDirectory.answered`, `sonos/SpeakerCache.kt:471` -> `applyTopology` `:150` -> `update` `:183`), but nobody
  tells the socket: after a DHCP move the events are gone for up to 5 minutes. A gate-refused ip (`:574`) is never
  dialled again for that target, even once the cache holds a good one.
- **AM-119.** The server leaves a track Spotify marks `is_playable: false` out of the listing
  (`server/src/spotify.rs:2501`, counted in `spotify_skipped`, `music_sweep.rs:883`); the speaker expands the share
  link with it. Nothing removes a row: our only queue edits are `RemoveAllTracksFromQueue` and `AddURIToQueue`
  (`sonos/SonosTransport.kt:267`). Our jumps go by slot and never land on it (`QueueMap`, `logic/SonosQueue.kt:88`);
  the speaker's own advance does: `queueMoved` keeps `index` on the old item (`sonos/SonosController.kt:2389-2393`, the
  unmapped look), Sonos skips the row by itself, and a next pressed before our poll follows replays the song Sonos
  moved to. The map's read is cut at 1000 positions (`readPage` clamps `length`, `SonosTransport.kt:385`); the
  server's list cap is 1000 too (`spotify.rs:106`).
- **Mash.** `stepTo` (`SonosController.kt:1195`) flips `index` at once and starts `stepNext` (`:1227`) when nothing is
  in flight; presses during a play coalesce latest-wins, but the next want goes the moment the previous play lands. Each
  play is a hushed jump (~0.5-1 s), so a mash plays a snippet of each want current at a landing (the owner's log,
  2026-11-30: 2,3,6,10,8,9,8,9 in 9 s). The context path (`stepContext`/`ctxNext`, `:2476`/`:2504`) is the same. Every
  next/prev - the app, the notification, a headset, Bluetooth, the launcher's card, design 27's swipe - reaches `stepTo`
  one way (`KidPlayer.seekToNext` -> `skipNext` -> `goTo` -> `SonosRenderer.seekTo`, `playback/PlaybackService.kt:740-743,
  1871-1908`; `sonos/SonosRenderer.kt:384, 661-667`). **The phone's own player needs nothing**: `LocalRenderer.seekTo`
  is `exo.seekTo` (`playback/LocalRenderer.kt:179`), in process - ExoPlayer drops the previous load, a copy starts in
  tens of ms, the sound stops with the presses; no hush, no round trip. The web player already coalesces (300 ms
  trailing, `logic/Spotify.kt:259`, `spotify/SpotifyRenderer.kt:731-757`); unchanged.

## 2. AM-115: a moved speaker redials at once

1. `SpeakerCache` publishes `ips: StateFlow<Map<String, String>>` (uid -> ip), set inside `update` from the doc it just
   wrote (and on the first `load`). Every topology answer, SSDP round and the debug `seed` pass there; an equal map
   emits nothing. No new traffic: the socket never triggers discovery.
2. `SonosRenderer` collects it in `watches` on the service's main scope, next to the Wi-Fi watch (`SonosRenderer.kt:251`),
   and calls `socket.cacheChanged(ips[controller.uid])`. The socket stays main-confined (no lock; the flow is set on IO).
3. `SonosSocket.cacheChanged(ip)`: nothing without a target, for a null ip, or for `ip == lastIp` while not
   gate-refused. An **opened** connection stays (it answered; if it ends, the retry reads the cache). A connect at
   another ip that hasn't opened is cancelled (not counted). Then `gateRefused = false`, `backoff.moved()` (the step
   and the refused streak to 0: a new address starts the sequence over), `retryToken++` (the scheduled wait or park
   re-check dropped) and `connect()` - at once, or at the last dial + `REDIAL_FLOOR_MS` (1 s, the first delay) if that
   is later, as one scheduled dial. `connect` reads the cache as today; a park at the old ip is void (`parkedUntil`),
   a park earned at this ip holds.
4. Bounds: one dial per distinct ip (each needs a topology answer: debounced 300 ms, the 60 s group watch, the sheet,
   the follow probe), never sooner than 1 s after the last; a new ip that also refuses takes the backoff (1, 2, 5 ...)
   and parks after five refusals at that ip, as today. No tight loop, also with an ip that flaps.

## 3. AM-119: unlisted rows leave our queue

1. **When.** Only after a transfer of ours lands (`takeMap`, `SonosController.kt:2221`): with the start's read complete
   at once, else after `readRest` (`:2228`). List mode only - never `shareContext` (no listing), `shareOne` (one row),
   `learn()`/adopt/a follow (`:2248`; adopt sends nothing), a re-read after a moved version, or when `m.listed !=
   m.readListed` (a sync changed our list meanwhile). Every transfer re-adds the rows, so each one is trimmed.
2. **The guard** (pure, `logic/SonosQueue.kt`: `deadRuns(listed, read, first, length): List<IntRange>?`, null = touch
   nothing): the read complete, its `UpdateID` known, the queue exactly what our add left (`read.length ==
   ShareStart.length`, the add's new queue length), not cut (`length <= 1000`; a longer queue is never trimmed), and
   **every listed uri on the speaker** (vibb's guard: one missing means the sides name tracks differently - relinked
   ids - and the unknown rows may be ours). A row is dead when it lies in `first..length` and decodes
   (`trackSpotifyUri`) to a Spotify uri not in the listed **set** - a second copy of a listed track stays (playable;
   vibb's rule), a row that doesn't decode stays. Runs of adjacent dead rows, highest first.
3. **The removes** (`SonosTransport.trimQueue(ifUid, listed, start)`, under the mutex like every job; session checks as
   `readQueue`'s): one `GetPositionInfo` - the row the speaker plays now is never removed (the run is cut around it);
   then `RemoveTrackRangeFromQueue(InstanceID 0, UpdateID, StartingIndex, NumberOfTracks)` per run, the read's
   `UpdateID` in, its `NewUpdateID` chained into the next (`RemoveTrackFromQueue` returns no new id, so not that); a
   speaker that checks it refuses a stale one (owed on the real room), and step 4's check catches an edit either way.
   New `SpeakerControl.removeTrackRange` (`Soap.av`). At most `TRIM_CHUNK` (10) calls per actor job; the controller
   submits the next chunk, so a press or a poll queued meanwhile runs between chunks (~0.5-1 s each).
4. **After.** The read is spliced locally (rows renumbered) and checked with one `BrowseMetadata`: `childCount` as
   expected and `UpdateID` equal to the last `NewUpdateID` -> it is the session's `shareRead` and the map. Anything else
   - a mismatch, a UPnP fault (stale id: the queue isn't only ours now), a network failure mid-way - is a full
   `readRest` from nothing (its restart rule) and no more trimming this transfer; that read failing untrusts the map
   (the next press transfers), as a failed read does today. Logs: counts and positions only.
5. **Meanwhile.** `m.reading = true` while the trim runs: a jump looks its slot up in the actor (N6, `queuePlay`), so it
   lands by the trimmed read; `shareVersion` (`:2299`) ignores the moving version, and after it the read has no socket
   version -> one `BrowseMetadata` -> SAME. Each chunk's result reaches main before the next job (the actor's rule):
   `playing.position` and `pending.position` move down by the removed rows above them (pure `shiftedPosition`), so the
   next poll's `Track` doesn't read as a move. `host.shared(target, updateId)` gives renderer.json the trimmed baseline.
6. The unmapped look (`:2389`) stays: with the rows gone it is rare, and no step rule knows Sonos skipped before a poll.

## 4. A mash plays once

1. `MASH_QUIET_MS = 400` (`logic/`): above Android's double-tap timeout (300 ms) and a mash's tap gaps (150-300 ms, a
   child's a bit slower), below what a "listen, then next" takes; the final want sounds ~0.4 s + one jump after the last
   press. 300 ms (the web player's) is too tight for a kid; 600 ms makes a deliberate "next, next" feel slow.
2. A press while playing (`stepTo`'s playing branch; `stepContext`): `index`/`ctxBase`, `pending` and the screen take
   the want at once, as now. **Leading** - nothing in flight, no want held and the previous press `MASH_QUIET_MS` or
   longer ago - plays at once (unchanged). Otherwise the want is held and sent once both hold: the play in flight has
   landed (`done`) and `MASH_QUIET_MS` passed since the **latest** press (`work.after` on main, one timer, a token;
   each press moves it). No maximum wait: a long mash plays nothing until it stops - the old sound plays on, the
   screen shows the target. Pure: `mashDelay(now, lastPressAt, leading)`. A held want's `pending` has no uri, so it
   never expires, and the polls and the advance wait for it as for a press today.
3. **Other presses while a want is held** (the last intent wins, `:981`, `:1062`): play or the tile -> the want is sent
   at once (the kid arrived). Pause -> the want is not sent: its `pending` dropped, `index` stays on it with
   `startPending` at 0 (the paused-skip rule, `:1199`), the pause goes to what plays (bookmarked as today); play later
   starts the want. A seek -> the want is sent with that start (clamped by its listed duration less `SEEK_TAIL_S`).
   Stop, a pick, a load, a follow, close: the token dropped (`endSession` already clears the want).
4. The share link needs nothing more: its steps are `queuePlay` jumps, or transfers on an untrusted map - where the
   debounce saves the most (one transfer per burst instead of one per landing).

## 5. Deviations from vibb

- AM-115: vibb kicks the socket from `_save_cache`; ours adds the 1 s floor, the not-yet-open dial cancelled, the
  gate-refused target retried and the backoff started over at the new ip.
- AM-119: vibb drops rows one by one (`RemoveTrackFromQueue`, UpdateID 0) before Play, given vibbd's `listed_uris` only
  for a complete, fresh list. Ours runs after Play (no start latency; the map makes it safe), by range with the chained
  UpdateID, keeps the current row and verifies the splice; with no `complete` flag in our listing, the 1000 cut and
  the length check stand in.
- Mash: vibb has none on Sonos (its AM-118, a play press mid-mash, is §4.3's last-intent rule).

## 6. Tests (JVM, the existing fakes: `FakeWork`/`FakeClock`/`FakeSpeaker`, `SonosSocketTest`'s `Main`)

- `SonosSocketTest`: at the 60 s step a moved ip dials at once, the old timer never fires; the same ip, nothing; a move
  within 1 s of a dial waits the rest; the new ip refused -> 1 s; an opened socket stays, a not-yet-open dial is
  redialled; gate-refused then a private ip dials; parked at the old ip -> dials. `SpeakerCacheTest`: `ips` emits on an
  ip change only.
- `SonosQueueTest`: `deadRuns` - each guard, a second copy kept, an undecodable row kept, rows before `first` kept, runs
  merged, highest first; the splice; `shiftedPosition`. `FakeSpeaker.removeTrackRange` (UpdateID +1, a stale id faults).
- `SonosShareTest`: two dead rows gone from the map, no DIDL change; the current row kept; a row above removed ->
  `playing.position` shifted, no `queueMoved`; a step during the trim lands by the new slot; a socket version during it
  doesn't untrust; a stale id mid-way -> full re-read, no more removes; 25 runs -> three chunks, a poll between; adopt,
  follow, context and `shareOne` never remove.
- `SonosControllerTest` (+ `mashDelay`): presses 100 ms apart -> the leading play plus one of the last want 400 ms after
  the last press; `index` follows every press; pause in the window -> no play, index on the want; play -> sent at once;
  the context path the same.
- `scripts/fake-sonos.py`: `RemoveTrackRangeFromQueue` (provisional answer) and a dead-row option (`test-fakes.md`).
  Owed on the real room (design 54 R6): the action's answer and whether a stale UpdateID is refused.

## 7. Android 14-17

Nothing version-dependent: UPnP over OkHttp, a `StateFlow`, `Handler` timers; no platform API, permission or
behaviour change on 14, 15, 16 or 17. Docs at the build: `docs/notes/music/renderers-and-sonos.md` (the socket's
reconnect sentence, the Spotify paragraph's queue edits, the mash rule).

## 8. Owner question (one)

Q1. The trim also removes rows our listing doesn't name **yet** - tracks added to the playlist since the server's last
read - and the Sonos app shows the queue without the dead rows. Recommended: yes - the kid's screen is the list, the
next sweep lists the new tracks and the next transfer has them; until then they would play unmapped, under the
speaker's title.

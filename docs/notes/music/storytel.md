# Music notes: Storytel (design 26b, 58)

Moved from music/CLAUDE.md on 2026-11-01.

## Rules that are easy to break (continued): Storytel

- **Storytel on the phone: the copy first, else a stream** (design 158 D16-D23; before it, 26b's download-only). A book
  is listed by the server with `url: null`; every listed book shows on both renderers (`Snapshot.visible`;
  `forRenderer(remote)` keeps its signature and call sites, with no Storytel difference left). `mediaItem` gives it the
  uri `storytel:book:<cid>`, the sealed cache key and `ItemTag(cacheKey, publicOnly = true)`; `itemRoute` sends it to
  `MediaCache.storytelStreamFactory`: the sealed copy read through `SealDataSource` (a partial or done copy's spans play
  from the phone), the holes from `StorytelStreamSource` behind the `StreamGate`, **no sink** (the download job stays a
  sealed book's one writer, design 117) and `FLAG_IGNORE_CACHE_ON_ERROR` (a span that can't be read is skipped for the
  stream). The source **mints at each open** (`openStream`): a URL of the same book minted less than 60 s ago is reused
  (`StreamUrls`, in memory, dropped on a new generation, never past a URL's own `expires`/`exp` less 10 s), else one
  mint - single-flight per book - with the stream's budget `(6 s, now + 17 s)`; a reused URL answered 401/403/410 is
  dropped and one fresh mint tried in the same open; the CDN client is the download's (`publicDownloads()`: public-only
  but for the debug fake, no redirect, the `LengthGuard` with the sealed key on the spec); `getUri()` is the source id.
  So a seek, a Range resume and a dropped connection's retry each open with a valid URL, and an expired token never
  ends a book. **Playable** (`itemPlayable(kind, entry, item, hasCopy, caps, streamMobileData, mintBlocked)`): a copy,
  else a stream the gate allows, unless `storytelMintBlocked` - the account `none`/`refused` (`Store.storytelState`,
  kept with its end and written by the sync, a Storytel queue's load and the stream's own mint; the tiles dim) or `no_audio` within its day (`Active.noAudio`, from
  `item_errors`: the queue skips it). **Failures** (`onError`'s Storytel branch, `logic/PlayFailure.kt`): the gate, the
  network, a 5xx/408/429 after Media3's retries, a JWT not had (`STORYTEL_LOGIN`) and the account (`STORYTEL_ACCOUNT`)
  **pause at the place** - never another book, the bookmark unmoved; only `no_audio` and a fresh URL refused (and
  `http_416`, `bad_media`) move on. The fatal ones (`StorytelStreamException.fatal`) aren't retried
  (`SourceChangedPolicy`); `MediaCache.errorCode` reads the exception's own code. **The JWT kept warm** (D22): the
  service calls `StorytelAccount.prefetchIfDue()` off main at a Storytel queue's load, at each move to a book without
  a copy and on the 15 s save tick. "Del N av M", `started` and the progress line count the series' reading order
  (`snap.listed`), as before. Nytt: a new book shows at once (it is visible); more than 3 new books at once to an
  entry the phone had are all seen and only the first in reading order joins the tray (design 158 Q2,
  `STORYTEL_NEWS_BURST`).
- **The Storytel account and the mint** (design 26b §4.1-§4.2, design 58 §5.1-§5.3): **the phone never logs in and
  never holds the family's login** - the JWT is the server's, through the launcher's `getStorytelToken`
  (`StorytelBridgeToken`, 10 s; the launcher asks `POST /api/devices/music/storytel/token` and keeps nothing), in
  memory only. One `StorytelAccount.get(context)` for the process holds one `StorytelSession` and one `StorytelApi`. The
  session uses a JWT while the managed config's `storytel_generation` is the one it was asked under and it hasn't
  expired (the server took its margin off); generation 0 is off, with no ask; a new generation drops the JWT and every
  wait. One ask at a time, in the session's own scope with the bridge's whole 10 s: a waiter shares it and waits
  `min(10 s, deadline - now - timeoutMs)` (a room 4 s, a download 10 s; under 1 s, `deadline` with no ask); an answer
  its waiter gave up on is kept. The waits, with no ask inside: `off` 2 min (`NotConfigured`), `refused` the server's
  wait (`Refused`), `busy` its wait and `key` 10 min (`LoginFailed`), and a 30 s hold after an `unreachable`; one
  prompt retry 5 s after an `unreachable` inside a mint when it still fits (a download's always does). Storytel's 401:
  the JWT is dropped and asked for once with `stale` = its session; another JWT is retried once, a declined force is
  its wait, the same JWT back is `Failed(401)` at once; a second 401 drops the new one too. `mint(cid, timeoutMs,
  deadlineMs)` is a plain suspend, never on main: downloads `(15 s, +60 s)`, a room `(6 s, +10 s)`; only the asset
  request is `runInterruptible`, so a download job WorkManager stops ends at once and the ask runs on. A room's actor
  never cancels a job (a superseded play is dropped by its token, a running mint finishes). The asset call never
  follows the 302 (`follow = false`); a `Location` counts only on a 3xx and only through `mintedUrl` (OkHttp's
  canonical form). A URL is minted per download attempt (the `http_416` refetch too) and per Sonos play, used once,
  never stored.
- **Storytel downloads** (design 26b §3.3, §4.3, §4.5; design 158 D14, D24): the keep set is the copies only - 0 none,
  -1 all, N the bookmarked book and the books after it in play order, N in all and at least the bookmark and the next,
  never past the series' end; without a bookmark the first N in play order. A held Storytel book (the one streaming and the next) is
  planned and downloaded meanwhile (its stream takes no lock); the bookmarked book downloads first, then reading order, one book at a time, none
  below `STORYTEL_FREE_FLOOR` (1.5 GB). Download rows, failures and `mayRetry` name the book by `sourceId`
  (`storytel:book:<cid>`), never the minted URL, so a partial copy resumes with Range against a fresh token. A
  Storytel book's CDN request never follows a redirect (Media3 would write the target, a token, into `exo_redir`).
  `NotConfigured`, `Refused` and `LoginFailed` stop Storytel for the run with no item error, and the job comes back by
  itself at `DownloadRun.storytelBackAt` (a refusal's end, `LoginFailed.backAtWallMs` - 2 min after an outage, doubling
  to 30 over consecutive outages until a JWT comes, `busy`'s
  wait, 10 min for `key` -, 2 min after a 401 stop; design 58 §5.3); `NoAudio` is `no_audio`
  (a day); `Failed`/`Unreachable` are transient (`http_<n>`/`network`, 2 min doubling, at most 6 h). A failure after
  the partial grew by at least max(1 MiB, 1 %) since the last one counts as the first again (`grewEnough`,
  `GROWTH_FLOOR_BYTES`; every source). **With the parent's "Download on mobile data" switch on, Storytel books
  download over mobile data like every other download** (often several hundred MB each; the phone's Music page in the PWA says so). The report's
  `storytel` is `StorytelAccount.state()` (`none` while off or `off` answered, `refused` in the server's cooldown,
  else `ok`) and a Storytel entry's `waiting` is
  `storytelWaiting` (`login`, `storage` below the floor, else the shared rule).
- **Sealed books** (design 117): no Storytel byte is ever on the phone's storage plain. A book is the CDN's bytes
  sealed with AES-256-CTR at their own offset (`logic/Seal.kt` `SealCipher`: the counter of the block holding byte `p`
  is `nonce || be64(p / 16)`), so the cache's offsets, the Range resume, `cachedBytes`, the limit and the `LengthGuard`
  are unchanged. The cache key is `sealed:<entry key>:<cid>` (`sealedCacheKey`): whether a book is sealed follows from
  its key. Each book has its own random data key, wrapped (AES-GCM, AAD = the record's header + the cache key) by one
  TEE Keystore key `music_books_<8 hex>` (no StrongBox, no user auth, no `setUnlockedDeviceRequired`) and kept in a
  78-byte record, the resource's `vibb_seal` content metadata (`SealRecord`). `media/BookKeys.kt` owns the Keystore
  (`AndroidKeyStore`/`KeyGenParameterSpec` nowhere else, `containsAlias` never: `SourceScanTest`): "missing" is only
  `getKey` reading null; a new key always gets a new id (never the stored id, one a record names, or one that reads),
  made key, canary, id in that order; the prefs `music_seal` hold the id, the canaries and the Unclassified counters,
  never a key. **Lost only on definite signals** (§7, `sealFailure`): a key that reads null, permanently invalidated,
  `ERROR_KEY_DOES_NOT_EXIST` not transient, an unreadable record, a bad tag while the same key's canary unwraps, or an
  unnamed fault 3 times over 24 h with a good canary; anything else is Transient and deletes nothing. A key that is
  present but broken (its canary fails with a definite code that isn't "does not exist" - an OTA's corrupted key,
  `keyBroken`) is replaced: a fresh alias, its canary wrapped and unwrapped, becomes current (a new alias destroys
  nothing) and stands in as the canary, so the broken key's books count 3 over 24 h and then download again; with no
  working fresh key nothing is counted (code QA M1). The check unwraps each record once per process (its own set, not
  the 4-key memo) and drops a book only while its record is still the bytes it judged (code QA L3, L4). The sync runs
  `CacheThrough.dropPlainStorytel` (a plain copy from before 117 goes with its row - no migration, the user 2026-11-18)
  and `dropLostBooks` (`BookKeys.check`) before the plan; a lost book's row goes, the plan wants it again and it comes
  back by the parent's download rules (mobile data too when that switch is on; §16 ASK 1, yes), at its bookmark. The
  download prepares the seal before the mint (`DownloadIo.prepareSeal`; Transient = `network`, nothing minted). A
  readable record is kept, spans or not (code QA M2: a stopped writer's uncommitted hole isn't a span yet and may still
  commit under it); a record that is absent or Lost gets a new data key, and every start-over (the 416, the lost path)
  removes the resource with its record, so it gets a new key too; a Lost record over held spans is Transient (never one
  book under two keys). A new record and a pruned book clear the book's Unclassified count. On the player a lost key is `SealLostException`: not retried (`SourceChangedPolicy`), `RendererEvent.Error`'s
  `lost` -> "Ikke lastet ned" and a sync at once. The cipher checks itself against `seal_vectors.json`'s `self_check`
  case once per process (`SealSelfCheck`). The emulator's lost-key check deletes the key with the debug-only
  `DebugSealReceiver` (`docs/testing/emulator.md` §6bz). On an emulator updated from before 117, a queue the player
  loaded before the update still names the book's plain key: it reads "Ikke lastet ned" until the queue is loaded again
  (code QA L6; no real phone held a plain book). Not protected: code running as our app, root on a running
  phone, the audio while it plays.
- **Storytel secrets** (design 26b §0, §6.1, design 58 §7.1): the JWT (a bearer for the family's whole account), its
  session and a minted URL (its `token=` is a bearer for the book) never reach a file, a log, Room, `renderer.json`,
  `music_state`, the report or a `toString`: `JwtResult.Ok`, `StorytelSession.Jwt`, `StorytelRequest`,
  `StorytelResponse` and `Mint.Url` print redacted (an explicit `toString()` each, pinned by `SourceScanTest`, with the
  Sonos holders below); no `Log.` in `storytel/`, and no log line in `sync/` names a secret; `Authorization`/`Bearer`
  appear only in `StorytelApi.kt` (and `SpotifyApi.kt`), and `MediaCache` never adds an `Authorization`, so no bearer
  reaches the CDN. The e-mail and the password never reach the phone at all.
- **The Storytel debug switch** (design 26b §4.6): `StorytelEndpoints.debugBase` is null unless the debug feed's
  `config.json` sets `storytel_base` (no feed in a release, so always null there). Only `src/debug`'s
  `DebugStorytel.kt` assigns it - from the receiver and from `DebugStartup` (a non-exported provider,
  `android:initOrder="1000"`, before WorkManager's), at every process start, since a download job often runs in a
  fresh process. Exactly five readers, all in `StorytelEndpoints.kt`: `endpoints()`, `apiOverLan()`,
  `publicDownloads()`, `privateMintAllowed()`, `debugJwt()` (the fake's `/fake/jwt`, asked instead of the launcher only
  while the app is unmanaged, under `DEBUG_GENERATION` 1; a managed phone's JWT always comes through the bridge), each
  taking the base only for `10.0.2.2` or loopback. With the switch set only a `FAKE-JWT-` goes on, whichever way it
  came (`debugSwitchJwt`): a `config.json` left on a real phone never sends the family's JWT elsewhere.
- **Storytel on a room** (design 26b §5): a book is speaker-playable downloaded or not (`speakerDropReason`); its
  URL is minted **inside the play's actor job** (`StorytelAccount.mint`, 6 s for the asset call, 10 s in all), never
  for a resume, a seek, the stall retry, adopt or a follow. Every play job carries a token (`!closed && mayPlay()`,
  for a book also its generation), asked before the job's work, after the mint and right before `SetAVTransportURI`
  (`transport.play`'s `gate`): a superseded, released or suspended play sends nothing. The minted URL gets the
  speaker filter's address checks (`mintedDropReason`; a private literal only with the debug switch). A failed mint
  sends nothing, touches no volume and is 1b's failed play (`no_audio` the book's item error). The actor never
  cancels a job, so everything behind a mint waits up to 10 s: `HANDOFF_MS` 25 s, `SonosTail.MAX_MS` 26 s,
  `SWITCH_WAIT_MAX_MS` 35 s. **The prefetch** (design 58 §5.1, QA 58-1): `SonosRenderer` calls
  `StorytelAccount.prefetchIfDue()` (on IO, off the actor) at a start (`load` with `playNow`, `play()`) before the job
  is queued, and at every poll tick while a Storytel book shows playing - an ask when the kept JWT has less than
  `min(10 min, its life / 3)` left (never for a life of 240 s or less) or none is kept, with no ask in flight and no wait
  running, backing off 2, 4, 8 minutes after a failed one or the same JWT back - so a book's natural end finds the JWT
  in memory and the advance asks nothing; the room's 4 s ask is the rare path. Each service call site reads the renderer's view (`load(remote)`, §5.6): the room's for
  the look, adopt, phone -> room (a series re-planned over the room's order) and the standalone suspension; the
  phone's coming home. **On the phone a Storytel place on a book with no copy that can't stream now starts nothing**
  (design 158 D18) - the cover tap, RESUME, `restoreThen`, a headset's play, coming home: "Ikke lastet ned", never
  another book, the bookmark unmoved (`bookNotOnPhone(entry, key, copies, listed, playable)`); with the gate open the
  book streams. A signed URL is never logged or printed (`redactUri`; the `toString`s of `PlayBody`,
  `PlayResult`, `Fields`, `Moved`, `PositionInfo`).

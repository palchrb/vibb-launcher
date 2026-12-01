# Music notes: the per-package part of the stack and layout list

Moved from music/CLAUDE.md on 2026-11-01 (the `sonos/` to `src/debug/` part) and 2026-11-27 (the `model/` to `playback/` part; the core keeps one line per package).

## Stack and layout: the `model/`, `logic/`, `data/`, `sync/`, `media/` and `playback/` packages

- `model/` - the library and listing documents (lenient: a bad element is dropped, a non-`v: 1` document refused).
- `logic/` - every rule, pure and unit-tested: resume (`Bookmarks`), play order, queue/shuffle, previous/next,
  keep/prune (`Offline`), NY/Nytt, the network gate, cache keys, the public-address guard, the report, the screens'
  words. Put new rules here, not in the Android classes.
- `data/` - `Store` (files: library, received listings, covers, own-file copies in noBackupFilesDir - each with the
  SHA-256 checked on arrival in `own/<id>.sha256`, so a copy under a reused file id is fetched again, design 29 step
  4, `logic/OwnFiles.kt` - the report),
  Room (`MusicDb`), `Snapshot` (what the screens and the player read; `visible()` hides url-null items without a copy;
  `forRenderer(remote)` is the view for a renderer - on a room every Storytel book, on the phone only those with a copy;
  a listed Spotify item shows in both views, a context-mode Spotify entry as one synthetic item). Spotify's own files
  in noBackupFilesDir: `spotify_state.json` (the account word), `spotify_context.json` (a context's live track), both
  the store's, and the web player's `spotify_page_account`.
- `sync/` - the sync and download workers (WorkManager; never a dataSync FGS, QA #1), `DownloadPlan` and the pure
  `DownloadRun` (the worker's decisions behind a `DownloadIo` seam), `ArtPlan` (the art want set), `Inbox` (what the
  bridge hands over, checked), the Nytt notification, `CacheThrough` (design 30: a played stream settled into a
  copy, the extras' eviction, the orphan sweep, a new queue's stale bytes).
- `media/` - the one `SimpleCache` (no evictor; item keys, an HLS key factory), the guarded OkHttp clients, and design
  30's wrappers: `ThroughSink` (the player's cache sink), `StreamGate` (the player's upstream asks the streaming
  switch), `LengthGuard` (a changed source at a resume is a synthetic 416); design 117's sealed books: `BookKeys` (the
  Keystore key, the per-book data keys, the check) and `SealStreams` (the sealing sink and source, the plain sinks'
  guard), their pure rules in `logic/Seal.kt`.
- `playback/` - `PlaybackService` (MediaSessionService; FGS only from a tap or a media command - a media button
  puts it in the foreground at once and it lets go by `logic/ForegroundHold.kt`: Media3's notification once it plays,
  else silent and stopped, compat-fix-1; every resumption refusal is a `ResumptionRefused`; its notification
  through `SecretMediaNotification` - Media3's default provider's notification made `VISIBILITY_SECRET`, also the one
  the artwork's callback hands back, so a secure lock screen shows none of it; 2026-11-04, the launcher's lock tile
  reads the session; not device-checked), `PlayerHub` (the
  live state for the screens, same process) and the renderer axis (26a §0, §3): `Renderer` (who makes the sound),
  `LocalRenderer` (the ExoPlayer, the phone's 10 s sleep fade, audio focus) and `RendererGate` (the startup gate).
  The output axis (`Output` keys `phone`/`dev:<id>`/`sonos:<uid>`, `setPreferredAudioDevice`, the headset callbacks)
  stays the phone's and always goes to `LocalRenderer`. "Spill av på"'s rows: the phone, the routed outputs, the paired
  headsets not routed now ("Koble til" / "Bytt til", design 52), the rooms of the current Wi-Fi's household only - on a live room session our group's block
  and a "+" on every other row (design 53 §2.7, `groupSheet`) -, "Se etter høyttalere" (`outputSheetRows`/`outputSheetItems`). The third renderer is `spotify/SpotifyRenderer` (26c §5);
  `RendererRules.kt` holds the pure rules of which renderer an entry gets, a Spotify item's playability, the queue's
  kind and its claim, and the call test (`RendererRulesTest`).

## Stack and layout (continued): the `sonos/`, `storytel/`, `spotify/`, `bluetooth/`, `ui/` and `src/debug/` packages

- `sonos/` - the Sonos port (26a §1-§2, from vibb `pi/sonosd.py`, `pi/vibb/renderer.py` and `pi/daemon.py`'s
  `_sonos_*`): Android-free `Ssdp`, `Soap` (OkHttp + javax.xml DOM, our own UPnP client, no library; a reply at most 1 MiB, every
  call within a deadline - 10 s without a budget -, a DOCTYPE/ENTITY refused before parsing: security review S-L1), `Topology`,
  `SpeakerCache` (`noBackupFilesDir/sonos.json`; players merge, each household's groups replace its own, each answer
  recorded with its Wi-Fi network, 30-day prune) + `RoomDirectory` (the sheet's rows - the current Wi-Fi's household -,
  stale + one background SSDP round), `Didl`, `SonosUris`, `NrkService`, `PlayBody` (the speaker-playable filter),
  `SonosSession` (vibb's poll machine: classify, cadence, stall, migration probe, disarm), `SonosTransport` (play with
  the hush and the settled seek, verbs, adopt, the park), `SonosBookmarks` (holds and the regression guard),
  `SonosController` (the controller, main-thread, pure), `SonosLifecycle` (the startup and suspension verdicts),
  `RoomScope`, `RendererChoice`; the Android side `SonosRenderer` (a Media3 `SimpleBasePlayer`), `SonosActor` +
  `SonosPoller`, `SonosHome` (Wi-Fi tracking as a gate; no socket is ever bound to a `Network`: the launcher's
  always-on VPN allows no bypass, so the bind is EPERM - 26a §6.5, `SourceScanTest`), `SsdpScanner` (MulticastLock for
  the round only), `SonosLocks`, `SonosSuspension`, `SonosTail`; the event socket (design 53 §2.2): pure `SonosEvents`
  (the messages, the handshake reducer `Plan`, `SocketEvent`) and `SonosSocket` (OkHttp's own WebSocket: `socketWanted`,
  the host gate, the speaker's pinned trust (53-c), the backoff, the parks, the liveness rule); the bar's anchor is
  `logic/SonosAnchor.kt`. Grouping (design 53-b): `GroupVerbs` (soco's join/leave on other rooms, off the actor, one
  Mutex) and `RoomVolumes` (the members' volumes, latest-wins per room, off the actor); `OwnVolumes` (design 152: our
  SetVolumes as they went out, the process's one); the group's volume rules and the one volume verdict are
  `logic/GroupVolume.kt`; the scope's and the sheet's belts (`sessionAllowed`, `groupingOffered`, `joinOffered`,
  `leaveOffered`) are in `RoomScope.kt`, the sheet's rows in `ui/OutputRows.kt` (`groupSheet`). `HandOverTiming` logs a
  room hand-over's steps under `VibbHandover` (`#n +N ms`: each tap's or play's numbered timeline, the play job carrying its own; step names, kinds, counts and positions only -
  measurement, it decides nothing; `SourceScanTest` bans titles, uris, ids and tokens in its calls; design 54 "Hand-over
  timing (2026-10-25)").
- `storytel/` - the phone's Storytel client (26b §4, from vibb `pi/vibb/storytel.py`; the server reads the shelf and
  lists it, the phone never does; since design 58 the phone never logs in either): `StorytelApi` (pure: the asset
  call's 302 captured as a `Mint`, the fake's `/fake/jwt` and `jwtAnswer`), `StorytelSession` (pure: the server's JWT
  in memory, the one ask, the waits, the 401 rule, the room's prefetch), `StorytelHttp` (the seam and
  `OkHttpStorytelHttp`), `StorytelEndpoints` (Storytel's API host and the debug switch), `StorytelAccount` (Android: the
  process's one session and API, `mint`, `prefetchIfDue`, `state`). `bridge/StorytelBridgeToken.kt` is the AIDL
  session call. The rules are in `logic/Storytel.kt`.
- `spotify/` - the phone's Spotify player (26c §4-§5; the server lists, the phone never does): pure `SpotifyRef` (the
  stored target `spotify:<kind>:<id>`, `uriOf`), `SpotifyApi` + `SpotifyHttp` (the Web API's play, transfer, queue,
  shuffle and repeat calls behind a seam, their outcomes and the start's retries), `SdkState` (the page's compact
  state, capped), `SpotifyTracker` (the state machine: what is ours, ends, unplayable, elsewhere, context mode),
  `SpotifyHosts` + `WebPolicy` (the host list = `spotify_hosts.json`; what the WebView may load; the page's CSP and
  bridge names), `SpotifyEndpoints` (Spotify's bases and the debug switch), `TokenCache` (the access token, memory
  only), `RemoteSpotifyHost` (design 120: the renderer's host - one page per process, the exit wait, the clear kept
  until a page opened with it; pure, `RemoteSpotifyHostTest`); Android: `SpotifyWebService` (the `:web` process's bound
  service holding the page, and `AndroidWebConnector`, the main side's binder glue; the private AIDL in
  `src/main/aidl/me/vibb/music/spotify/web/`), `SpotifyWebHost` (the one headless WebView, in `:web` only),
  `SpotifyRenderer` (the `Renderer` with its
  `SimpleBasePlayer`, focus, noisy, the fade), `SpotifyLocks`, `SpotifyRecording` (the debug-only recorder's hook).
  `assets/spotify/player.html` + `player.js` are our page and its glue (GPL; the SDK is loaded from Spotify at run
  time, never copied); `bridge/SpotifyBridgeToken.kt` is the AIDL token call. The rules are in `logic/Spotify.kt`.
- `bluetooth/` - design 52 (connect a paired headset from "Spill av på"): `BluetoothAudio` (pure: the A2DP-sink
  filter matched against the routed outputs' addresses, the rows, the connect reducer, `headsetTapPlan`,
  `failureWords`; 2026-11-20 "Telefonen" under the web player: `webOutputMove`, `phoneRowLine`, `bluetoothOffTook`) and `BluetoothLink` (Android: the A2DP proxy awaited off main, `BluetoothA2dp.connect` /
  `setActiveDevice` by reflection on IO, `makeInactive` its null device). The view model holds the state (`headsetConnect`), the A2DP broadcast
  receiver and the routed-output callback; the proxy lives while the sheet is open or a call runs.
- `ui/` - the screens of `Main.dc.html` v12; `MusicGlyphs.kt` and `res/drawable/music_glyph_*` are generated by
  `scripts/material-symbols.sh`. The launch splash (music rounds r13, M1, M1b): the theme's `windowSplashScreen*` shows
  `res/drawable/splash_vibb_mark.xml` (the launcher's Home splash at rest) alone - no branding image, which Android pins
  to the screen's foot - and goes at the app's first frame, which is the app's own splash (`ui/LaunchSplash.kt`, the
  whole window, no insets): the night ground, the same drawable at the splash's place and size (`SPLASH_MARK_DP` 288 dp
  centred: WMShell's 192 dp icon view, its drawable drawn 1.5x) and `splash_wordmark.xml` ("vibb music", Nunito
  ExtraBold as paths) 24 dp under the rings' lowest ink (`SPLASH_RINGS_BOTTOM_DP` 83.24) - `logic/Splash.kt`,
  `SplashTest` reads both drawables; both written by `scripts/music-splash.py` (`--selftest`). `MainActivity` fades the
  system splash itself (`setOnExitAnimationListener` -> `systemSplashExit`, 250 ms, always `remove()`: the shell's
  default exit slides the app's window up 20 dp); the app's splash covers the screens until `MusicRoot`'s first content
  frame - the snapshot in, the stored row read and the carousel on its start tile (`contentReady`; an empty library's
  empty state at once; 3 s cap, the backstop only) - **and** "vibb music" has stood whole `SPLASH_HOLD_MS` (400 ms;
  round M1b, the user) after the system splash's fade ended (none handed over within 500 ms - a start without one - the
  hold and that wait run concurrently from the first frame: 500 ms; the 3 s cap, from the first frame, wins over the
  hold), then fades over it (`splashHoldEnd`, `splashFadeDue`: pure, the composable feeds it ms since its first frame;
  once due it never turns back), so the wordmark is seen whole and still. Whether it is owed is
  `MusicViewModel.contentShown`: a configuration change shows none, a restored task after a process death shows it again.
  The rings are still (the launcher's breathe AVD is one inhale; a loop would snap back each breath). The app icon
  (2026-11-16, the user's own drawing `vibb-music-e2`, after q7; asked for identical): night rings on `vibb_peach`, the
  Vibb mark's outer three rings (the launcher's `ic_launcher_foreground.xml` paths, each at its own scale and stroke -
  1.5333/1.4567/1.3187 and 3.600/3.789/4.186, so every ring is drawn 5.52 units wide and the spacing is even) and a play
  triangle, about 20% larger than q7's, its round corners a 4.32 round-join stroke, nudged right where the inner ring
  and the dot were. `mipmap-anydpi-v26/ic_launcher.xml`:
  background `@color/vibb_peach`, foreground and monochrome (themed icons) `res/drawable/ic_launcher_foreground.xml` -
  the drawing's 100-unit canvas on the 72 dp visible area (0.72 dp a unit), the outer ring's outer edge 30.1 dp from the
  centre, inside the 66 dp safe zone. The notification small icon (the media notification, `PlaybackService`, and the
  new-episodes one, `sync/NewNotifier.kt`) is the same shape in white, `res/drawable/ic_stat_vibb_music.xml`. Both are
  written by `scripts/music-icon.py` (`--selftest`); rendered at 1024 px the foreground differs from the drawing's PNG in 0.001% of its pixels
  (anti-aliasing). A failed item's
  real cause is logged (`VibbPlayer`, `logic/PlayFailure.kt`'s `failureLine`: Media3 and `Log` hide an
  `UnknownHostException`), and a name that can't be looked up says "Trenger internett" instead of "Kan ikke spilles nå"
  (`noNetwork`, `failureMessage`; never the guard's `PrivateAddressException`). Accepted residual: a host the parent's Web
  Filter blocks fails the same way, so it says "Trenger internett" too. On a room the player's seek line shows
  "Kobler til høyttaleren…" instead of the times from the tap until the room plays, and the phone's web player
  "Kobler til…" until its first playing state (`logic/HandOver.kt` `timeRow`, `PlayerHub.State.connecting` =
  `SonosController.connecting` or `SpotifyRenderer.starting`; no source named).
- `src/debug/` - the debug feed (`DebugFeedReceiver`, docs/testing/emulator.md §6f; `debug-feed/sonos.json` seeds the
  speaker cache with ip and port for the fake speakers, §6h; `DebugStorytel.kt`: `config.json`'s `storytel_base` for the
  fake Storytel, §6i; `DebugSpotify.kt`: `config.json`'s `spotify_base` for the
  fake Spotify and `record_spotify_states` for the state recorder, §6l). Never in a release
  (`checkReleaseHasNoDebugFeed` scans the APK; `SourceScanTest`).

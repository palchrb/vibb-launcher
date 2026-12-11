# Notice

This repository (`palchrb/vibb-launcher`) combines two programs, both modified by palchrb since
2026-10-04 (see the git history for every change), and the Vibb music app (`music/`, written here
since 2026-10-09 under the GPL-3.0 (or later)):

- **`launcher/`** is a modified version of
  [siesta5787/kids-launcher-mdm](https://github.com/siesta5787/kids-launcher-mdm), licensed under
  the GNU General Public License v3.0 (or later). Its app-list code (`launcher/app/src/main/java/com/kidslauncher/mdm/ui/list/`
  and `.../apps/`) comes from Josia Pietsch's µLauncher, itself descended from Finn Glas's
  Launcher, and stays under the MIT license - see
  [`launcher/LICENSE-MIT-UPSTREAM`](launcher/LICENSE-MIT-UPSTREAM) and
  [`launcher/LICENSE`](launcher/LICENSE).
- **`server/`** is a modified version of
  [siesta5787/kid-phone-server](https://github.com/siesta5787/kid-phone-server), licensed under
  the GNU General Public License v3.0 (or later) - see [`server/LICENSE`](server/LICENSE).

The repository as a whole is distributed under the GNU General Public License v3.0 (or later),
in [`LICENSE`](LICENSE). The MIT notice above is preserved for the portion it covers.

The bundled Nunito font (in the launcher and the music app) is licensed under the SIL Open Font License 1.1 - see
[`launcher/app/src/main/assets/licenses/OFL.txt`](launcher/app/src/main/assets/licenses/OFL.txt) (the same text in
`music/app/src/main/assets/licenses/OFL.txt`). The admin server's copy (`server/static/fonts/nunito-latin-wght.woff2`,
Nunito's variable font from [google/fonts](https://github.com/google/fonts/tree/main/ofl/nunito) cut to weights
700-900 and Latin) is under the same licence, in `server/static/fonts/OFL.txt`.

The app icons and music category icons a parent can pick (`launcher/app/src/main/res/drawable/app_glyph_*.xml`,
`server/static/app-icons/*.svg`, `server/static/music-icons/*.svg` and `music/app/src/main/res/drawable/music_glyph_*.xml`,
made by `scripts/material-symbols.sh`) are converted from Google's
[Material Symbols](https://github.com/google/material-design-icons) (Rounded, filled), licensed
under the Apache License 2.0 - see
[`launcher/app/src/main/assets/licenses/Apache-2.0.txt`](launcher/app/src/main/assets/licenses/Apache-2.0.txt)
and `server/static/app-icons/LICENSE.txt` (the same text in `server/static/music-icons/LICENSE.txt` and
`music/app/src/main/assets/licenses/Apache-2.0.txt`). Each converted file says what it was converted from.

The server's UnifiedPush push server and Matrix gateway (`server/src/unified_push/`, design 108) are ported in part
from [ntfy](https://github.com/binwiederhier/ntfy), commit `a098f52`, Copyright Philipp C. Heckel and contributors,
licensed under the Apache License 2.0 (ntfy is dual Apache-2.0/GPLv2; the Apache-2.0 option is used) - see
[`server/src/unified_push/Apache-2.0.txt`](server/src/unified_push/Apache-2.0.txt), shipped as
`LICENSES/Apache-2.0.txt` with this `NOTICE.md` in the server's tarball and image. Each ported file says so, and the
directory's `README.md` lists every ported function and what changed; the rest of that directory is under the
GPL-3.0 (or later).

The server's key attestation check (`server/src/attestation/`, design 129) follows the rules of Google's
[Android key attestation verifier](https://github.com/android/keyattestation) (commit `c391708`, Copyright 2024 Google
LLC, Apache License 2.0 - see [`server/src/unified_push/Apache-2.0.txt`](server/src/unified_push/Apache-2.0.txt)): no
code is copied; the checks were rewritten in Rust and are GPL-3.0 (or later). Its test chains are copied unchanged
into `server/testdata/attestation/chains/` (test data only, never shipped; `server/testdata/attestation/NOTICE.md`
says where each came from). GrapheneOS's verified-boot key list (`server/src/attestation/grapheneos_boot_keys.json`)
is data from GrapheneOS's signed `https://grapheneos.org/attestation.json`.

The launcher's MMS PDU codec (`launcher/app/src/main/java/com/kidslauncher/mdm/sms/vendor/pdu/`, design 77 D9) is
vendored from [AOSP Messaging](https://android.googlesource.com/platform/packages/apps/Messaging)'s
`src/com/android/messaging/mmslib/` at commit `de315b762312dd1a5d2bbd16e62ef2bd123f61e5`, Copyright (C) 2007-2008
Esmertec AG and The Android Open Source Project, licensed under the Apache License 2.0 - see
[`launcher/app/src/main/assets/licenses/Apache-2.0.txt`](launcher/app/src/main/assets/licenses/Apache-2.0.txt). It was
modified here (made pure JVM and hardened); each file keeps its header and says it was modified, and the package's
`README.md` lists every change. The few files written here in that package are under the GPL-3.0 (or later) and say so.

The launcher's raise of a UnifiedPush app to the foreground
(`launcher/app/src/main/java/com/kidslauncher/mdm/push/up/vendor/RaiseToForeground.kt`, design 108 §5.4) is adapted
from [UnifiedPush's android-distributor](https://codeberg.org/UnifiedPush/android-distributor)'s
`RaiseAppToForeground.kt` at commit `6daaf14`, by the UnifiedPush contributors, licensed under the Apache License 2.0 -
see [`launcher/app/src/main/assets/licenses/Apache-2.0.txt`](launcher/app/src/main/assets/licenses/Apache-2.0.txt). It
was changed here (no message is ever dropped: a failed bind sends at once, every unbind path sends what is queued, a
message is acknowledged only after its broadcast was sent); its header keeps the attribution and lists every change.
The rest of `push/up/` is written here under the GPL-3.0 (or later); the UnifiedPush connector is not a dependency.

The launcher's release build embeds Tailscale's [tsnet](https://github.com/tailscale/tailscale) (`tailscale.com`
v1.104.0, Copyright (c) 2020 Tailscale Inc & contributors) and [wlynxg/anet](https://github.com/wlynxg/anet) (v0.0.5,
Copyright (c) 2023, wlynxg), both under the BSD 3-Clause License, built with Go (Copyright 2009 The Go Authors, BSD
3-Clause) into `launcher/app/libs/tsnet.aar` by `.github/actions/build-tsnet/` from `launcher/mobile/go.mod`. The three
notices are [`launcher/app/src/main/assets/licenses/BSD-3-Clause-tsnet.txt`](launcher/app/src/main/assets/licenses/BSD-3-Clause-tsnet.txt),
shown on the app's Open Source Licenses page. The Go modules tsnet depends on, pinned in `launcher/mobile/go.mod` and
`go.sum`, are compiled in under their own licences. The wrapper package `launcher/mobile/tsembed/` is part of this
repository, under the GPL-3.0 (or later).

The launcher's on-device DNS filter (`launcher/app/src/main/java/com/kidslauncher/mdm/server/KidVpnService.kt`) follows
the architecture of [DNS66](https://github.com/julian-klode/dns66) by Julian Andres Klode (GPL-3.0 or later): a VPN that
routes only a fake DNS server's address from a documentation-only range, so every other packet stays on the real
network. No code is copied; the service is written here under the GPL-3.0 (or later).

The launcher's list of moving Wi-Fi networks (`launcher/app/src/main/assets/places/moving_ssids.json`, design 125 D4)
takes its words, prefixes, suffixes and exact names from [Local NLP Backend](https://github.com/Helium314/Local-NLP-Backend)'s
`RfEmitter.kt` (`ssidBlacklisted`) at commit `f052047`, Copyright (C) 2017 Tod Fitch, (C) 2023 Helium314, licensed under
the GPL-3.0 (or later), and the transport list `MOVING_WIFI_HOTSPOTS` and the phone keywords `PHONE_HOTSPOT_KEYWORDS`
from [microG](https://github.com/microg/GmsCore)'s
`MovingWifiHelper.kt` at commit `f686900`, Copyright 2023 microG Project Team, licensed under the Apache License 2.0 -
see [`launcher/app/src/main/assets/licenses/Apache-2.0.txt`](launcher/app/src/main/assets/licenses/Apache-2.0.txt).
Each section of the file names its source; they are kept as data, lower-cased when matched. The rest of the Wi-Fi
places (`launcher/app/src/main/java/com/kidslauncher/mdm/places/`) is written here under the GPL-3.0 (or later),
following ideas from those projects, Déjà Vu and GrapheneOS's NetworkLocation (design 125 §10); no code is copied.

The server's Apple Wi-Fi lookup (`server/src/integrations/wifi_lookup/codec.rs`, design 125 §4a A8) ports the request
and answer format of Apple's Wi-Fi location service - the binary header, `ALSLocationRequest`/`ALSLocationResponse`, the
macOS `locationd` meta and headers, the leading-zero `mac_id` normalisation and the unknown latitude - from
[GrapheneOS NetworkLocation](https://github.com/GrapheneOS/platform_packages_apps_NetworkLocation) (branch 17, commit
`474472e`: `proto/apple_wps.proto`, `ApplePositioningService.kt`, `AppleWifiPositioningService.kt`; for the cell lookup,
design 125b, also `cell/AppleCellPositioningService.kt`, `cell/CellTowerScanner.kt`, `cell/CellPositioningServiceCache.kt`
and `LocationReportingTask.kt`'s cell estimate - in `server/src/integrations/wifi_lookup/cells.rs` and the launcher's
`places/CellPlan.kt`), and
`scripts/wifi-lookup-fixtures.py` encodes the same requests independently. The ported files carry this notice or point to it:

> Copyright © 2024-2025 GrapheneOS
>
> Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
> documentation files (the "Software"), to deal in the Software without restriction, including without limitation the
> rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit
> persons to whom the Software is furnished to do so, subject to the following conditions:
>
> The above copyright notice and this permission notice shall be included in all copies or substantial portions of the
> Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
> WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
> COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
> OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

The port is written in Rust by hand (no protobuf code is copied) and is distributed with the rest of the server under
the GPL-3.0 (or later), which the MIT license permits.

The server's list of MMS servers (`server/testdata/mmsc_hosts.txt`, made by `scripts/mmsc-hosts.py`, design 83) is
extracted from AOSP's APN list, [`device/sample`](https://android.googlesource.com/device/sample)'s
`etc/apns-full-conf.xml` at commit `73f904fbeb872f5675cb5f18cd9dfb15856425a6`, Copyright 2006, The Android Open Source
Project, licensed under the Apache License 2.0 - see
[`launcher/app/src/main/assets/licenses/Apache-2.0.txt`](launcher/app/src/main/assets/licenses/Apache-2.0.txt). It was
changed here: only each operator's MMS server hosts are kept (lower-cased, with a port other than 80, 443 or 8080),
grouped by MCC/MNC in two classes, the hosts on the script's skip list left out; the file's header says so.
`scripts/mmsc-hosts-sample.xml`, the script's self-test input, is written here (GPL-3.0 or later).

The launcher's weather symbols (`launcher/app/src/main/res/drawable/weather_*.xml`, their names in
`res/values*/weather_symbols.xml` and the table `weather/WeatherSymbols.kt`, made by `scripts/yr-symbols.py`, design 75;
and `scripts/yr-symbols-11.svg`, upstream's `symbols/darkmode/11.svg` unchanged, the script's self-test input)
are converted from [Yr's weather symbols](https://github.com/nrkno/yr-weather-symbols) (darkmode, commit
`34039b509167ba1701f1729df5cc95488813dd5f`), "Yr weather symbols © 2015 by Yr/NRK", licensed under
[CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) - see
[`launcher/app/src/main/assets/licenses/CC-BY-4.0.txt`](launcher/app/src/main/assets/licenses/CC-BY-4.0.txt). Changes:
converted from SVG to Android VectorDrawables, the soft blurred cloud shading removed, the multiply blend layers merged into the
shapes they shade; each file says so. The forecast the lock screen shows is MET Norway's
([CC BY 4.0](https://api.met.no/doc/License)): the server fetches it, the launcher shows it; it is not bundled. (No
place names are shown: Kartverket's lookup went on 2026-11-04.)

The Norwegian keyboard dictionary the setup hands to HeliBoard (design 154) is `main_nb__experimental.dict` from
[Helium314/aosp-dictionaries](https://codeberg.org/Helium314/aosp-dictionaries) (commit `5fc377b7d1bd`; the
repository is licensed under the GNU General Public License v3.0, its `LICENSE`), built from
word lists of the [Leipzig Corpora Collection](https://wortschatz.uni-leipzig.de) (Universität Leipzig), whose
downloadable corpora are licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) - see
[`launcher/app/src/main/assets/licenses/CC-BY-4.0.txt`](launcher/app/src/main/assets/licenses/CC-BY-4.0.txt). The
repository's word lists were passed through a hunspell spellcheck there. The server streams the file through from its
pinned URL to the phone (`server/src/keyboard_dictionary.rs`); it is not bundled, stored or changed here, and the
phone's Open Source Licenses page names it beside the weather.

The server's table of Windows time zone names (`server/src/windows_zones.txt`, read by `server/src/ics.rs` for a
calendar link's Outlook/Exchange TZIDs, design 72) is the territory "001" rows of the Unicode CLDR's
`common/supplemental/windowsZones.xml`, CLDR release 49, Copyright © 1991-2025 Unicode, Inc., under the Unicode
License v3 (a permissive licence, compatible with the GPL; its copyright and permission notice, from
https://www.unicode.org/license.txt, is [`LICENSE-UNICODE`](LICENSE-UNICODE)); the file's header says where it is from.

The launcher's emoji list for SMS reactions (`launcher/app/src/main/assets/sms/emoji-16.0.txt`, made by
`scripts/emoji-list.py`, design 81) is Unicode's `emoji-test.txt` version 16.0 stripped to its sequences, statuses and
groups, Copyright © 2024 Unicode, Inc., under the same Unicode License v3 ([`LICENSE-UNICODE`](LICENSE-UNICODE)); the
file's header says so.

The launcher's app icon and Home launch splash
(`launcher/app/src/main/res/drawable/ic_launcher_foreground.xml`, `splash_vibb_breathe.xml`,
generated by `launcher/scripts/vibb-icon.py`) are the Vibb mark ©
palchrb, from [palchrb/vibb](https://github.com/palchrb/vibb) `pi/art`, used here by its owner. So is the launcher's
notification small icon (`launcher/app/src/main/res/drawable/ic_stat_vibb.xml`), the mark's two-ring variant from
palchrb's own logo set (Logo_design_request5, 2026-11-17), taken as a source file. So are the PWA's
iPhone start-up images (`server/static/startup/`, drawn by `scripts/pwa-startup-images.py` from the same rings), the
PWA lock screen's breathing mark and its resting picture (`server/templates/partials/vibb_breath.html`,
`server/static/vibb-rest.svg`, written by `vibb-icon.py` too), and
the music app's launch splash (`music/app/src/main/res/drawable/splash_vibb_mark.xml`, `splash_wordmark.xml`, drawn by
`scripts/music-splash.py`) and its app icon and notification small icon, three of the mark's rings with a play button
(`music/app/src/main/res/drawable/ic_launcher_foreground.xml`, `ic_stat_vibb_music.xml`, drawn by
`scripts/music-icon.py` after palchrb's own drawing). The splash's wordmark "vibb music" is Nunito's glyph outlines as
filled paths: artwork made with the font, which the OFL permits and doesn't cover (it is not Font Software); the Nunito
paragraph above and the OFL text stand for the font itself.

The server's music sweep (`server/src/music_sweep.rs`, `server/src/music_sources.rs`, design 21b) reimplements in
Rust, under the GPL-3.0 (or later), the behaviour of [palchrb/vibb](https://github.com/palchrb/vibb)'s
`pi/vibb/content.py` (`_catalog`, `_new_episodes`, `_psapi_episodes`, `_episode_stub`, `_pick_image`, `_manifest_url`,
`_series`, `_parse_feed`, `_feed_episode_id`, `sync_feed`) and `pi/vibb/library.py` (`_cache_sweeper` and its
timings): NRK's psapi catalog walk, the playback manifests, the RSS fallback and feed parsing. Its episode art
(design 27) follows branch `pipewire`'s `_episode_image_file`, `_download_image` and `_sync_episode_images`. vibb is
licensed under the MIT License, Copyright (c) 2026 palchrb.

The music app (`music/`, design 21 step 2) reimplements in Kotlin, under the GPL-3.0 (or later), the behaviour of
[palchrb/vibb](https://github.com/palchrb/vibb)'s `pi/vibb/bookmarks.py` (resume positions, `rotate_to_bookmark`),
`pi/vibb/library.py` (`_natural_order`, `_mark_new_seen` and the new-content badge), `pi/vibb/content.py` (`sync`,
`sync_feed`, `prune_cache`: what stays offline), `pi/player.py` (queue planning) and `pi/daemon.py` (previous/next
with the queue wrap and the long-form rule, `_settle_position`, `_resume_overlap`), and of `pi/ui.py`'s carousel
and category rules; its unit tests port vibb's `tests/` of the same behaviour. Each ported file says so in its
header. vibb is licensed under the MIT License, Copyright (c) 2026 palchrb; its permission notice is in
[`music/app/src/main/assets/licenses/MIT-vibb.txt`](music/app/src/main/assets/licenses/MIT-vibb.txt), shipped in the
app, and covers the server's port above too. The music app uses AndroidX Media3,
Room, WorkManager and Jetpack Compose (Apache License 2.0), OkHttp (Apache License 2.0) and kotlinx.serialization
(Apache License 2.0).

The music app's Sonos control (`music/app/src/main/java/me/vibb/music/sonos/`, design 26a) reimplements in Kotlin,
under the GPL-3.0 (or later), the behaviour of [palchrb/vibb](https://github.com/palchrb/vibb)'s `pi/sonosd.py` (the
Sonos sidecar: the uid -> ip cache, discovery and the zone topology with the background rescan, the DIDL and the NRK
Radio service recipe, the session's poll machine with its stall, migration and disarm rules, and the transport
sequences: the hushed play, the settled seek, adopt and the verbs), `pi/vibb/renderer.py` (the two axes, output and
renderer, and the persisted renderer state) and the Sonos controller in `pi/daemon.py` (the `_sonos_*` fields and
methods: `_sonos_body` and the speaker-playable filter, `_sonos_play_entry` and `sonos_start_target`,
`_sonos_position`, `_sonos_bookmark_now` with its holds and regression guard, the coalesced step and seek workers,
`_sonos_command`, `pause`/`unpause`, `play`'s same-tile rule, the switches `_renderer_to_sonos`/`_renderer_to_box`,
`_sonos_stream_moved`, the volume base, `_sonos_poller`'s adopt-on-start and its tick, `_sonos_on_term`, and
`status`'s renderer fields); its unit tests port vibb's `tests/sonos_*.py` and the non-Storytel parts of
`tests/storytel_sonos.py`. Each ported file says so in its header. Written here, not ported: the Android glue
(`SsdpScanner`, `SonosRenderer`, its actor and poller, the Wi-Fi binding, the wake locks, the standalone suspension
stop, the room scope) and the renderer axis in `music/app/src/main/java/me/vibb/music/playback/`, which follows
`renderer.py`'s split; there is no third-party UPnP library. `scripts/fake-sonos.py`, the fake speakers for the
emulator, is modelled on vibb's test fakes (`tests/sonos_renderer.py`'s fake sidecar and `tests/sonos_contract.py`'s
rule that both fakes answer from one source of truth). vibb's MIT License, Copyright (c) 2026 palchrb, and its notice
above cover these too.

Storytel (design 26b) reimplements, under the GPL-3.0 (or later), the behaviour of
[palchrb/vibb](https://github.com/palchrb/vibb)'s Storytel code:
- `pi/vibb/storytel.py` - the login with the AES-encrypted password, the JWT and its one re-login on a 401, the
  refused-login cooldown, the bookshelf and `normalize_shelf`'s grouping into series and standalone books, `sync`
  minus the downloads and `write_shelf` - in Rust in `server/src/storytel.rs` and `server/src/music_sweep.rs` (the
  server lists each Storytel entry); and the login, the cooldown, the asset call's 302 captured (never followed),
  `sync`'s downloads (one book at a time, a fresh URL every attempt, the disk floor) and `entries_for(remote)` in
  Kotlin in `music/app/src/main/java/me/vibb/music/storytel/`, `logic/Storytel.kt`, `sync/DownloadRun.kt` and
  `data/Snapshot.kt`;
- the Storytel parts of `pi/vibb/library.py` (a Storytel entry's cache 0 read as every book, `_natural_order`'s oldest
  first, the sweep's Storytel branch, `_mark_new_seen`) and `pi/vibb/content.py` (`newest_episode_id`,
  `cache_key_for`, `collection_image`, `expand_entries` with `PREFER_REMOTE`) - in the server's save, library and
  import (`storytel::cache_value`, `server/src/music_import.rs`) and in the music app's `logic/` and `data/Snapshot.kt`;
- the Storytel parts of `pi/daemon.py` - `_sonos_body`'s Storytel branch (the URL minted late, right before the
  speaker is told to play), `sonos_start_target`'s exemption from the http-only filter, `_sonos_known_duration` and
  the poller's duration lookup by `consumableId`, and adopt matching a signed URL by its `consumableId` - in
  `music/app/src/main/java/me/vibb/music/sonos/` (`PlayBody.kt`, `SonosController.kt`, `SonosLifecycle.kt`).

Their unit tests port vibb's `tests/storytel_*.py` (all but the bookmark mirror, which is not ported);
`scripts/fake-storytel.py` is modelled on vibb's test fakes. Each ported file says so in its header. vibb's MIT
License, Copyright (c) 2026 palchrb, and its notice above cover these too. vibb's `storytel.py` follows storytel-player
1.3.0 ([debba/storytel-player](https://github.com/debba/storytel-player), `server/storytelApi.ts` and
`server/passwordCrypt.ts`: the endpoints, the request quirks and the password encryption), licensed under the MIT
License, Copyright (c) 2025 Andrea Debernardi (debba); its permission notice is in
[`music/app/src/main/assets/licenses/MIT-storytel-player.txt`](music/app/src/main/assets/licenses/MIT-storytel-player.txt),
shipped in the app, and covers the server's port too.

Spotify (design 26c) is new ground - the Pi's go-librespot path doesn't carry over - but it keeps
[palchrb/vibb](https://github.com/palchrb/vibb)'s rules for what a Spotify link is and how a Spotify entry behaves, and
reimplements them under the GPL-3.0 (or later):
- `pi/vibb/spotify.py`'s link grammar - `URI_RE`, `LINK_RE` and `to_uri` (the `open.spotify.com` links with their
  `intl-xx/` prefixes, `spotify:<kind>:<id>` URIs, the `spotify.link` short links resolved once) - in Rust in
  `server/src/spotify.rs` (`parse_link`, `parse_target`, `resolve_short_link`, and the import in
  `server/src/music_import.rs`), and the stored target's grammar in Kotlin in
  `music/app/src/main/java/me/vibb/music/spotify/SpotifyRef.kt`;
- its per-context bookmark rule - `bookmark_step`, `save_bookmark` and `read_bookmark` (one bookmark per context:
  the track and where; the entry keyed like `state_key` by the canonical URI's hash) and `pi/daemon.py`'s
  `play_origin` rule (only a session we started writes a bookmark) - in the music app's resume per entry and track
  (phase 1's port of `bookmarks.py`), its context mode's live track and `spotify/SpotifyTracker.kt` (a state we didn't
  command is paused and never saved);
- the Spotify parts of `pi/vibb/library.py` - the precache gate's politeness (a playlist's items re-read only when
  its `snapshot_id` changed, the immutable kinds daily) and `context_tracks`' "Title — Artists" rows - in
  `server/src/music_sweep.rs` (`spotify_check`) and `server/src/spotify.rs`'s listing parsers.

The ported code names vibb where it lands (`server/src/spotify.rs`'s header, `SpotifyRef.kt`, `SpotifyTracker.kt`,
`spotify_check`). Written here, not ported: the developer-app setup and the PKCE logins, the
token route, the Web API listing, the headless WebView player (`music/app/src/main/java/me/vibb/music/spotify/`,
`music/app/src/main/assets/spotify/`), the launcher's token courier and DNS exemption, and `scripts/fake-spotify.py`
(modelled on vibb's test fakes and their one-source-of-truth rule). vibb's MIT License, Copyright (c) 2026 palchrb,
and its notice in [`music/app/src/main/assets/licenses/MIT-vibb.txt`](music/app/src/main/assets/licenses/MIT-vibb.txt)
cover these too. Spotify's Web Playback SDK (`https://sdk.scdn.co/spotify-player.js`) is not in this repository or
any APK: the music app's page loads it from Spotify at run time, under Spotify's Developer Terms.

The Spotify Icon (`music/app/src/main/res/drawable/player_spotify_icon.xml`, the path of Spotify's white primary logo
icon from the Design & Branding page of Spotify for Developers, unmodified but for the vector's crop) is a trademark of
Spotify AB. It is not covered by the GPL-3.0 (or later) or any other licence in this repository: it is used under
Spotify's Developer Terms (III.1.4, the Spotify Marks) and its Branding Guidelines, only to attribute Spotify's content
in the music app's player (design 26c §7.3). Anyone who forks this code needs Spotify's terms for it, not ours.

Spotify on a Sonos room (design 54) reimplements in Kotlin, under the GPL-3.0 (or later), parts of
[SoCo](https://github.com/SoCo/SoCo) (the Python Sonos library vibb's Sonos sidecar uses): the ShareLink plugin's share
types and its `AddURIToQueue` request and metadata template (`soco/plugins/sharelink.py`), and `play_from_queue`,
`clear_queue`, `queue_size`, `get_queue`, `play_mode`, `set_sleep_timer` and `get_sleep_timer` (`soco/core.py`) - in
`music/app/src/main/java/me/vibb/music/sonos/ShareLink.kt`, `Soap.kt` and `SonosTransport.kt`, each header naming it.
The grouping in "Spill av på" (design 53, `GroupVerbs.kt`) uses SoCo's `join` and `unjoin` requests, and the SOAP
actions the music app sends (`Soap.kt`) are the ones vibb reaches through SoCo, with SoCo's envelope.
SoCo is licensed under the MIT License, Copyright (c) Rahim Sonawalla and individual contributors; its notice is in
[`music/app/src/main/assets/licenses/MIT-SoCo.txt`](music/app/src/main/assets/licenses/MIT-SoCo.txt), shipped in the
app. vibb's `spotify_sharelink` (`pi/sonosd.py`) behind it is covered by vibb's notice above.

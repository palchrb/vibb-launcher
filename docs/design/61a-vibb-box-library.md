# 61a - Vibb boxes: the library from the server

Design only (2026-12-06). Nothing is built. Follows design 61 (`61-vibb-boxes-assessment.md`, option (a)); 61b
(settings and status) and 61c (the box PWA retired) come after it.

`V/` = palchrb/vibb, branch `main`, commit `856a56e` (AM-178's plan rows, after AM-174..178 of 2026-12-06). `S/` =
`server/src/`. Line numbers are today's. vibb is MIT and handy GPL-3.0-or-later: **no handy source goes into vibb's
tree.** The two talk HTTP; vibb's agent is written fresh in vibb from this note. Only the contract files (test data, the
owner's own) are copied into vibb's `tests/` (§6.6).

No launcher or music app change: Android 14-17 is not touched.

## 0. Decided (the owner, 2026-12-06)

1. **No Tailscale on the box.** The box reaches the server's public device listener over HTTPS (`server/DEPLOY.md`
   option (c): `DEVICE_BIND_ADDR` behind Caddy, the admin PWA tailnet-only).
2. **Instant updates:** while on, the box holds an SSE stream and is nudged when its library changes; at every start it
   pulls once (ETag/304). The SSE cost on the Pi is negligible.
3. **Enrolment from the Vibb One PWA, with the box's QR**; the parent confirms the box by name.
4. **The box key:** the box makes its own key pair, bound to the SoC by a random secret written once into its customer
   OTP rows; a copied SD card is useless in another Pi. Not protected against someone with the box in hand (no secure
   boot on the Zero 2 W) - accepted. A box is its own kind: its key reaches only box routes, never a phone route; no
   attestation. Remove in the PWA kills the key.
5. **Spotify profile-follow sections (`spotify_user`): dropped from 61a.** Not important. What happens to one on a box
   at the switch: §5.6.
6. **NRK live channels (`radio.nrk.no/direkte/...`): dropped.** Not important. §5.6.

## 1. Facts (checked)

**vibb (V/ at `856a56e`)**
- The library: `/etc/vibb/library.json`, `sections[] {id, name, image?, spotify_user?, entries[] {id, name, target,
  order, cache, resume}}` (`V/pi/vibb/library.py:47-104`, `normalize_library`). A missing entry id is `sha1(target)[:8]`,
  a missing section id the name's slug. `cache` absent = `_default_cache(target)`: 1 for Spotify under Soloist, else 0
  (`library.py:595-600`); Storytel 0 becomes -1 (`:84-88`).
- `PUT /library` (`V/pi/daemon.py:4458-4490`): normalise, save under `LIB_LOCK`, `prune_cache(keep)` deletes every
  offline cache whose target is no longer kept (`V/pi/vibb/content.py:383-420`), then `wake_sync()`. Token-gated (not in
  `SAFE`, `daemon.py:5036`).
- **What keys on the target string, not the entry id:** bookmarks (`state_key(target)`, `library.py:32-40`;
  `V/pi/vibb/bookmarks.py`, `<STATE_DIR>/<key>.json`), the episode caches (`content.feed_key(target)`,
  `content.py:320`; NRK by slug), the "new episode" marks (`library.py:868-935`, by target), RFID cards (`V/pi/rfid.py:23`,
  `/etc/vibb/cards.json` maps a card to a target), the sweep's seen-set (`library.py:325-331`). The entry id is used only
  in the moment (the screen's play call `V/pi/ui.py:2712`, `GET /library/status`'s keys). **So a target string that
  changes costs the bookmark, the offline cache (pruned and fetched again) and any card.**
- AM-174 (`2705306`): `GET /library` adds `image` and `image_v` per entry and section (`library.py:140-174`), computed
  from local files, never stored (`normalize_library` drops them). AM-175/176 (`a5b2e6d`): any section can be renamed in
  the box PWA, its id kept. AM-177 (`6bd9eff`): `GET /library/status` = `{entries: {<entry id>: {unit, have, want,
  state, ...}}}` from local files only, token-free (`library.py:1648-1691`, `daemon.py:4054`). AM-178 (`2611961`):
  `GET /lookup?target=` names a pasted link, token-gated (`daemon.py:4220`). All four are the box PWA's Library tab.
- vibbd's HTTP API is also the box's IPC: the screen, buttons, idle, RFID call it on loopback with the box token
  (`V/pi/vibb/boxapi.py`, `V/pi/vibb/token.py`). `VIBB_BIND` defaults to `0.0.0.0` (`daemon.py:441`).
- The box shows a QR today: Settings › "Link phone" (`V/pi/ui.py:3004`, `:3177`), `http://<host>.local:3679/#t=<token>`
  (`render_link`, `ui.py:3658-3730`). The box has no camera and four buttons: it can show, not read.
- vibbd runs as root on the system Python (`V/pi/install.sh:1287`); `openssl` is installed for Storytel's AES
  (`install.sh:146`, `V/pi/vibb/storytel.py:224`). The stdlib has no Ed25519 and no AES.
- Storytel: the family's e-mail and password on the box, `login()` -> JWT (`storytel.py:299-327`).
- Spotify: `to_uri` accepts `spotify:` URIs and `open.spotify.com` links (`V/pi/vibb/spotify.py:18-48`); a box entry can
  hold either spelling.
- Wi-Fi auto-off blocks the radio only when no known network is found (`V/pi/vibb/netmgmt.py:168-180`, `:285-297`): an
  idle stream on a joined network changes nothing there.

**Server (S/)**
- Device routes: `S/device_routes.rs:26-215`; enrol public, everything else behind `security::require_device_token`
  (`S/security.rs:1445-1606`), all behind `limits::device_edge`. Any device token reaches every device route today.
- Signatures (design 129): `Vibb-Signature: v1;k=;t=;n=;s=`, `Vibb-Body-SHA256`, canonical
  `vibb-req-v1\n<key id>\n<t>\n<nonce>\n<METHOD>\n<path from /api/devices>\n<content-encoding>\n<body sha256>`
  (`S/device_key/mod.rs:30-41`, `:577-590`), P-256, window `-60 s..+30 s` on the server's signature clock, 4096 nonces a
  key, `Vibb-Time` on every device answer (`docs/notes/server/device-key.md`, "Keys, routes and the edge").
- The stream: `GET /api/devices/commands/stream` (`S/handlers/device_api.rs:3021-3075`), content-free events from the
  `command_notify` broadcast of device ids, `KeepAlive` every `SSE_KEEPALIVE_SECS` (default 240, `S/config.rs:86`),
  counted per device in `CommandStreams` (`S/streams.rs:43`, at most 2 a device, `:34`).
- Music: the phones' library `GET /api/devices/music/library` (`S/handlers/music_api.rs:66-84`), built by
  `music::library_for` from `device_music_entries` behind the Storytel and Spotify gates (`S/music.rs:964-1001`,
  `:1032-1185`), kept per phone under `music_library_revision` (`:1213-1229`), ETag/304/gzip (`versioned_json`). PWA
  writes nudge the phones through `handlers::music::nudge` (`S/handlers/music.rs:58`). Own files:
  `GET /api/devices/music/files/{id}` with Range (`music_api.rs:172`). Storytel JWT: `POST
  /api/devices/music/storytel/token` (`music_api.rs:339-350`, design 58).
- `devices` is read by 121 queries in 49 files outside the tests (`grep "FROM devices\|JOIN devices"`); every one
  assumes a phone.
- The phones' setup address: `provisioning::server_url` (`S/handlers/provisioning.rs:35-46`), possibly a tailnet one.
- Caddy for option (c): `write_idle 5m`, no `encode`, the path passed raw (`server/DEPLOY.md:110-140`, `:229-238`).
- `ring` 0.17 is a direct dependency (`server/Cargo.toml:80`); it verifies Ed25519 (`ring::signature::ED25519`). No new
  crate.

## 2. Enrolment

The box must learn the server's address and a one-time code; the parent must see which box asks.

| | How the address and code reach the box | Parent's steps | Cost |
|---|---|---|---|
| **A: paste into the box PWA** (recommended) | The Vibb One PWA makes a link `https://<server>/box-enrol#<code>`; the parent scans the box's QR, the box PWA opens on its "Vibb One" card, paste, Connect. | Add box › Copy › scan the box › paste › Confirm in Vibb One. | Small: one card in the box PWA, one screen row. |
| B: address at install, code on the box screen | `install.sh --handy https://<server>` (SSH) writes the address; the box shows a code; the parent types it into Vibb One. | SSH once per box, then type 8 characters. | SSH for every box; the server must keep unauthenticated "claims" from anyone on the internet until a parent types one. |
| C: the PWA scans the box's QR | The PWA reads a box-made code with the camera; the address still comes as in B. | Scan in Vibb One. | A camera scanner in the PWA (none today), and B's claims and SSH. |

**Recommendation: A.** The box already shows a QR that opens its own PWA on the parent's phone, and both pages are on
the same phone, so one copy and one paste carry the address and the code together. Nothing waits unauthenticated on the
server: the code is made by the parent first. When 61c retires the box PWA, the same paste field moves to the
hotspot-only setup page.

### 2.1 The flow

1. **Vibb One PWA:** Phones › Vibb boxes › Add. A name (<= 40), then the box page shows the link once (the code's
   plaintext exists only on that page, as the phone's setup code, `S/enrollment.rs:7-10`), with Copy. The code is
   `enrollment.rs`'s QR kind (26 base32, 130 bits), valid 30 minutes, stored hashed on the box row. The link's address:
   the phones' setup address when it is `https://` and not a tailnet name (a box has no Tailscale), else the Add page
   asks for one, saved as `box_server_url` (Q6).
2. **The box:** Settings › "Vibb One" (a new screen row beside "Link phone") shows the "Link phone" QR with `&go=vibb-one`
   in the fragment; the box PWA opens on its Vibb One card. The parent pastes the link and taps Connect.
3. **The box enrols** (the agent, §7.1): it derives its key (§3), then `POST /api/devices/box/enroll {code, key,
   proof, host}` - `key` the Ed25519 public key (Base64url), `proof` its signature over
   `vibb-box-key-v1\n<SHA-256(normalised code), Base64url>\nenroll`, `host` the box's mDNS name (<= 63, `[a-z0-9-]`).
   The server checks the proof, uses the code (one atomic `UPDATE ... RETURNING`, as phones), stores the key
   `pending` under a random 16-byte key id, and answers `202 {state: "pending", key_id, box_id, check}`. `check` = 4
   characters of `enrollment::TYPED_ALPHABET` from `SHA-256("vibb-box-check-v1" || key)`; the box computes the same.
4. **The box screen and its PWA card** say "Bekreft i Vibb One · 4F7K".
5. **Vibb One PWA**, on the box page (it polls while waiting, as the phone setup page does): "vibb-a1b2 vil kobles til ·
   4F7K" with **Bekreft** / **Ikke denne**. Confirm makes the key `active`; Not this one deletes the key, clears the code
   (a new link is needed) and logs `box_declined`.
6. **The box** asks a signed `GET /api/devices/box/enroll` every 5 s while pending (the one route a pending key reaches):
   `{state: "pending" | "active"}`, 401 `unknown_key` once declined or expired. Active: the first pull (§4), the stream.

A pending key not confirmed within 30 minutes is dropped and the box row goes back to "Add" (new link). A lost answer
in step 3: the box asks again with the same code within 10 minutes and the same key; the server answers the same
`pending` (the code row keeps the key's hash for that). Any other key on a used code is a 401.

Leaving from the box (the box PWA card's "Koble fra", or `sudo vibb-handy leave`): a signed `POST
/api/devices/box/leave`, then the box forgets its key (§3) - best effort; the server deletes the box as Remove does.

## 3. The box key and signatures

- **The OTP secret.** The Zero 2 W's customer OTP is 8 rows of 32 bits, read by the firmware mailbox (`vcmailbox`, tag
  get-customer-OTP `0x00030021`, set `0x00038021` [assumed: the tags and that `vcmailbox` ships with Trixie's
  `raspi-utils` are checked on a box in step V1 before any write; the write is permanent]). The agent reads the rows.
  All zero: it programs 256 random bits once, reads them back and uses what reads back. All eight non-zero: used as they
  are (this box's earlier enrolment - an SD card re-flashed). Some zero, some not: refused (`otp_in_use`, the screen
  says so) - a partial or foreign value is never a secret. The rows are never locked (no OTP lock call).
- **The key is derived, never stored.** `seed = HMAC-SHA256(otp_secret, "vibb-box-key-v1" || serial || nonce)`,
  `serial` from `/proc/device-tree/serial-number`, `nonce` 32 random bytes made at enrolment in
  `/etc/vibb/handy/key-nonce` (root, 0600). The Ed25519 key is `from_private_bytes(seed)`, in the agent's memory only.
  A copied SD card in another Pi derives another key: every request `bad_sig`. Leave/Remove deletes the nonce; a new
  enrolment makes a new one, so a new key, on the same OTP secret.
- **The crypto:** `python3-cryptography` from apt (system Python, security updates with the rest; added to
  `install.sh`'s `PKGS`). Not pip, and not `openssl` per request (the key would have to reach a file or a pipe).
- **Why Ed25519, not the phones' P-256:** any 32 bytes are a key (the HMAC output is the seed as it is), signatures are
  deterministic (no RNG at sign time on a box just booted), and `ring` verifies it.
- **Requests** carry the phones' two headers, `Vibb-Signature: v1;k=<key id>;t=<ms>;n=<nonce>;s=<Base64url 64-byte
  sig>` and `Vibb-Body-SHA256`, over design 129's canonical form with its own first line, **`vibb-box-req-v1`**, so a
  box signature can never be a phone's and back (domain separation, a contract row). The same server signature clock,
  window and nonce rules; `t` from the `Vibb-Time` offset (the first answer, any status, gives it; a `stale` answer
  re-reads it and retries once). No bearer: a box holds no token at all.
- **TLS** with the system trust store (`ssl.create_default_context()`); `https://` only (the link refuses `http://`). The
  agent waits for vibb's `clock_trusted()` before its first call: a Zero without a PiSugar boots with an old clock, and
  certificate dates would fail.

## 4. Transport

- **Start:** after `clock_trusted()` and a network, one `GET /api/devices/box/library` with `If-None-Match` (304: done).
- **While on:** `GET /api/devices/box/stream` held open. The server sends `event: library` when the box's library
  version moved, and one at the open when the box's last fetched version is not the current one (a nudge missed while
  off or between streams). On `library`: the pull above. Reconnect after 300 s of silence (the keepalive is 240 s) or a
  dropped stream, backoff 5 s doubling to 5 min with jitter; reset on an answered stream.
- **No other polling.** A missed nudge is caught at the next start or reconnect.
- **The proxy:** nothing new. Option (c)'s Caddy already passes `/api/devices/*` to the device listener, raw path, no
  `encode`, `write_idle 5m` above the 240 s keepalive (`DEPLOY.md:110-140`). Another proxy needs what the phones need
  (`DEPLOY.md:229-238`): unbuffered, no compression on the stream, a read timeout over 300 s. DEPLOY.md's paragraph
  says "phones and Vibb boxes".
- **Cost on the box:** one idle TCP connection and one keepalive every 4 minutes over a Wi-Fi already joined (it never
  holds Wi-Fi on by itself, §1). The stream never holds the idle auto-off.

## 5. The mapping: the server's library -> the box's `library.json`

### 5.1 The box's document (`GET /api/devices/box/library`)

Built from the same rows as the phones' (§6.3), smaller - the box expands every source itself
(`V/pi/vibb/content.py`), so no `items`, `lan`, `spotify` mode, `audiobook` or Sonos rooms:

```
{"v": 1, "version": "<16 hex>",
 "categories": [{"id", "name", "sort"}],
 "entries": [{"id", "key", "name", "category", "source", "target", "order", "cache", "resume", "sort"}],
 "files": [{"id", "entry", "title", "ext", "size", "sha256", "art", "sort"}]}
```

- `version`: 16 hex of SHA-256 over the document without `version` (as the phones').
- `order`: the stored `play_order` (`auto`/`newest_first`/`oldest_first`, vibb's `ORDERS`), **not** the phones'
  `effective_order` - the box applies its own `auto`.
- `cache`: the stored value; own -1; Storytel as `storytel::cache_value`; **Spotify `null`** (the box decides, below).
- `target`: null for own. `files`: own entries' files not `missing`, in `sort` order.
- Categories with no entry for this box are left out (as the phones').

### 5.2 Entries and sections

| Server | Box `library.json` |
|---|---|
| category, in `sort` order | section `{id: "h<category id>", name}`, in that order; no `image` (the box's own default; Q7) |
| entry, in `sort` order | entry `{id: "h<entry id>", name, target, order, cache, resume}` in its category's section |
| nrk / rss / storytel / spotify | `target` per §5.3 |
| own | `target` = `/var/lib/vibb/handy/<key>` (the entry's `own-<12 hex>` key: stable, so its bookmark is), `cache` -1 (§5.5) |
| Spotify `cache: null` | the box's current value for that target if it has one, else left out (`_default_cache`: Soloist warms on add) |

`h`-prefixed ids are stable across renames on either side and never collide with a section a box made itself. AM-177's
`/library/status` is keyed by these ids, so 61b can report it straight back (§12 Q2).

### 5.3 Targets: keep the box's spelling (bookmarks, caches, cards)

The server's target is normalised (`spotify:playlist:<id>`, `https://radio.nrk.no/podkast/<slug>`, `storytel:series:<id>`);
a box's may be spelled otherwise (an `open.spotify.com/...?si=` link, a trailing slash). Since bookmarks, caches and
RFID cards key on the string (§1), **the agent writes the box's own spelling whenever it names the same source**:

1. The agent keeps `/etc/vibb/handy/targets.json`, server `key` -> the target string it wrote. Once chosen, always that.
2. A key not in the map: match it against the box's library as it was before the switch
   (`/etc/vibb/library.pre-handy.json`, §5.6) and as it is now: `state_key(box target) == key`; or the same source by
   kind - Spotify `to_uri(box) == server target` (short links skipped, no network), NRK same kind and slug, Storytel
   equal, RSS equal after trimming whitespace and one trailing `/`. Found: the box's string; else the server's.
3. A target the box never had starts fresh, as an added entry does today.

### 5.4 What the box keeps local

Bookmarks and positions, the offline caches, Spotify's cache and login, `new` marks, RFID cards, the per-entry Spotify
`cache` choice (§5.2), `settings.json` (61b), the box token and its PWA links. Covers: the box finds its own as today
(`content.collection_image`); a cover the parent set on an entry in handy is not used in 61a (own files' art is,
§5.5).

### 5.5 Own files

The agent downloads each listed file through `GET /api/devices/box/files/{id}` (Range resumes) to
`/var/lib/vibb/handy/<key>/<sort, 3 digits> <title>.<ext>.part`, checks `sha256`, renames. The folder plays in natural
order (`library.py:1273`); `art` of the first file as `cover.jpg` through `GET /api/devices/box/covers/{hash}` (folders
are artwork roots, `library.py:1694-1703`). One file at a time, never while something plays (vibbd's `/status`, the
sweep's own rule), stopped above vibb's `MEDIA_FREE_FLOOR`. Files and folders the document no longer lists are deleted,
only under `/var/lib/vibb/handy/`. The entry goes into the library at once; its folder fills as files land (AM-177 shows
"files N"). While downloading, the agent counts as a sweep for idle auto-off (`library.sweeping()` reads the agent's
`/run/vibb/handy-busy`; bounded and battery-gated in `idle.py` as the sweep is).

### 5.6 The switch (first apply) and what leaves the box

- Before its first `PUT /library` the agent copies the library to `/etc/vibb/library.pre-handy.json` (kept; the field
  trial's way back, and §5.3's match source).
- The library is then **replaced wholesale** by the server's. What has no counterpart leaves the box's menus:
  - **A Spotify profile-follow section (decided: dropped).** It goes with its entries; `sync_profile_sections` then has
    no `spotify_user` and does nothing (`library.py:202-210`). Spotify's cache is engine-global and not pruned. The
    bookmark files stay on disk; a playlist the parent adds in handy gets its old bookmark back through §5.3 (the
    pre-handy copy still names it). design 21a's import already skips these sections (`docs/notes/server/music.md`).
  - **An NRK live channel (decided: dropped).** It goes; nothing is cached for live.
  - **A local folder entry (`/...`)**: Q1. Recommended: dropped - upload it in handy as own files, which come back to
    the box by §5.5.
  - Section logos (`image`): dropped; the uploaded files stay in `ART_DIR` (Q7).
- `PUT /library`'s prune then frees the caches of what left (`content.prune_cache`).
- The agent writes only when the document's `version` differs from the last it applied (`/etc/vibb/handy/state.json`),
  so a 200 with the same version, or a restart, never rewrites the library or re-runs the prune.

## 6. Server

### 6.1 A box is its own table, not a `devices` row

"Its own device kind" is built as **its own table** (`boxes`), not `devices.kind`: 121 queries over `devices` assume a
phone (Attention, offline pushes, setup steps, policies, nudges, retention, the backup's phone pages), and each would need
`kind = 'phone'`; one missed is a phone rule firing for a box, or worse, a phone route reaching a box. A separate table
makes "a box key reaches only box routes" true by construction: the phones' auth never looks at it (§6.4).

### 6.2 Migration (`0192_boxes.sql`, or the next free number)

- `boxes`: `id`, `name` (<= 40), `state` (`waiting` / `pending` / `active`), `enrol_code_hash` UNIQUE, `enrol_code_expires_at`,
  `enrol_key_hash` (a lost answer, §2.1), `host`, `storytel` (0/1, default 0), `fetched_version`, `applied_version`,
  `applied_result` (`ok`/`refused`), `applied_error` (<= 200), `applied_at`, `created_at`, `enrolled_at`, `last_seen_at`.
- `box_keys`: `key_id` UNIQUE (16 random bytes, Base64url), `box_id` -> `boxes` ON DELETE CASCADE, `public_key` (32
  bytes), `state` (`pending`/`active`), `created_at`, `last_signed_at`; one key a box (unique index on `box_id`).
- `box_music_entries (box_id -> boxes CASCADE, entry_id -> music_entries CASCADE, PRIMARY KEY both)`, with the
  triggers that move `music_library_revision` (music.md, "Library cache": a new library source needs them), and the
  `boxes.storytel` change too.
- `settings`: `box_server_url` (nullable).
- The backup carries `boxes`, `box_keys`, `box_music_entries` (`backup_schema.rs`); a restored box keeps working.

### 6.3 The library for a box

- `music::Listener { Phone(i64), Box(i64) }`. `library_for`/`cached_library` take it; `LibraryCache` is keyed by it.
  For a box: the ticks from `box_music_entries`; **no Spotify gate** (the box plays as its own Spotify login, design 61
  §4); the Storytel gate is the box's switch and a stored server login. The rows are shared; `BoxLibrary::build`
  serialises §5.1.
- `tick_fits` counts a box's ticks against the 500 entries (no 3 MB question: the document is small).
- The sweep is unchanged: a box expands its sources itself, so box ticks do not count as "ticked" for the sweep's cadence.
- `files`/`covers`: `music_api::file` and `cover` take the `Listener`; a box gets only files and art of entries it has
  ticked.

### 6.4 Routes, auth and scoping

All under `/api/devices/box/`, in `S/device_routes.rs` as `box_routes(state)`, merged beside the phones':

| Route | Auth | Body | What |
|---|---|---|---|
| `POST /api/devices/box/enroll` | none (the code) | 1 KiB | §2.1 step 3 |
| `GET /api/devices/box/enroll` | box key, pending or active | - | `{state}` |
| `POST /api/devices/box/leave` | box key | 0 | deletes the box |
| `GET /api/devices/box/library` | active | - | §5.1, ETag/304/gzip (`versioned_json`); notes `fetched_version` on 200 and 304 |
| `GET /api/devices/box/stream` | active | - | §6.5 |
| `GET /api/devices/box/files/{id}` | active | - | own file, Range |
| `GET /api/devices/box/covers/{hash}` | active | - | a ticked own entry's art |
| `POST /api/devices/box/library/applied` | active | 1 KiB | `{version, result: "ok"\|"refused", error?}` |
| `POST /api/devices/box/storytel/token` | active, the box's Storytel switch | 256 B | design 58's route for a box (§7.4) |

- **The edge** (`limits::device_edge`) sends a request whose path starts `/api/devices/box/` to `BoxKeys::check`
  (Ed25519, `vibb-box-req-v1`, own nonce sets, the shared `SigClock`), every other path to the phones' `DeviceKeys`
  as today. A box key id on a phone path is unknown there; a phone key id on a box path is unknown here: both
  `unknown_key`, counted against the client like any failure.
- **`security::require_box`**, a middleware of its own on the box routes: a valid box signature authenticates as
  `AuthedBox(BoxRef)`; a pending key only `GET /enroll`; no bearer is read. `require_device_token` never sees a box key
  and `require_box` never a phone bearer or key: the scoping is two separate indexes, two separate extensions
  (`AuthedDevice` vs `AuthedBox`), and no route that takes both.
- **Limits:** the same per-route classes and buckets in a second `Limits` keyed by box id (`state.box_limits`), so a
  box can never spend a phone's slots. The enrol route takes `enrollment.rs`'s QR-kind guards (`IN_FLIGHT`,
  `PER_CLIENT`) and the client failure bucket.
- `BoxKeys` reloads after every box key write (enrol, confirm, decline, expiry, leave, Remove), as `KeyIndex` does;
  stale -> 503 with `Retry-After`, never `unknown_key` (the box treats `unknown_key` as removed, §9).
- Events: `box_added`, `box_enrolled` (host, the address), `box_declined`, `box_removed`, `box_left`,
  `box_library_refused` (once per version); a refused signature is `device_auth_failed` with the fact `box`.

### 6.5 The stream and the nudge

- `state.box_streams`: a second `CommandStreams` (its own id space; at most 2 a box; closed at shutdown and on Remove).
- `state.box_notify`: a broadcast of box ids. The handler is `commands_stream`'s shape with one event, `library`, and
  the open nudge when `fetched_version` is not the box's current version (at most once a minute a box, as
  `open_nudge_due`).
- `boxes::nudge(state)`: for each box with an open stream, its library (cached, so cheap) against `fetched_version`;
  a difference sends `library`. Called from `handlers::music::nudge` (the funnel of the Music pages' writes,
  `S/handlers/music.rs:58`; the build checks that every write that moves `music_library_revision` reaches it, and adds
  the sweep's and the import's ends if not), and from the box page's own handlers. A spurious call costs a comparison,
  never a box pull.

### 6.6 The contract

New root **`contracts/box/`** (the server and vibb; vibb copies the files into its `tests/` with a `v` field and a
note of the commit, design 61 Q6), README rows:

| File | Design | Written by | Read by |
|---|---|---|---|
| `box/box_library.json` | 61a | by hand | server `tests::boxes::box_library_snapshot`; vibb `tests/handy_mapping.py` (a copy) |
| `box/box_auth.json` | 61a | `scripts/box-auth-vectors.py` (a throwaway key from a fake phrase, `--check` in `server-ci.yml`'s changes job) | server `tests::boxes::the_contract_rows`; vibb `tests/handy_sign.py` (a copy) |

`box_auth.json`: the seed derivation from a fake OTP secret, serial and nonce; the check code; enrol proofs; signed
requests with their canonical strings (a query, an empty body, a gzip'd body), and the refusals (`stale`, `replay`,
`bad_sig`, a phone-form signature `vibb-req-v1` by a box key, `unknown_key`). The README's layout list gains `box/`.

### 6.7 The PWA

Phones (`/devices`) gets a group **Vibb-bokser** below the phones: a row per box (name, a quiet state), and **Legg til
Vibb-boks**. A box's page `/boxes/{id}`:

- **Header:** the name (renamable as a phone's).
- **State** (one line, quiet unless wrong): `Tilkoblet` while a stream is open; else `Sist sett {when}` - a box is off
  most of the day, so never orange for that. `Venter på boksen` (quiet) while `applied_version` is not the current
  version. **Orange** only for `Boksen avviste biblioteket` (`applied_result = refused` for the current version), the
  error behind the (i).
- **Waiting/pending** (`#enrol`): the link and Copy, the how-to behind the (i); then `{host} vil kobles til · {check}`
  with Bekreft / Ikke denne.
- **Musikk** (`#music`): the categories with an auto-saving switch per entry, the phone Music page's list partial
  (`templates/device_music.html:63-69`); each form returns to its row (`#box-entry-<id>`). Storytel: one switch
  (`#box-storytel`), shown when a Storytel login is stored.
- **Fjern boks** at the bottom, with a confirm; back to `/devices#boxes`.
- **A save never jumps to the top**: every form posts to its own anchor and the page restores the scroll, or
  `data-autosave` (memory rule); QA checks it on every form here.
- nb and en through `i18n` like every new page.

Copy (checked against root CLAUDE.md, "Words in the UI"):

| Where | nb | en |
|---|---|---|
| Group heading | Vibb-bokser | Vibb boxes |
| Add button | Legg til Vibb-boks | Add Vibb box |
| Name field | Navn | Name |
| Link label / button | Lenke til boksen / Kopier | Link for the box / Copy |
| (i) by the link | Åpne Vibb One på boksen (Innstillinger), skann koden og lim inn lenken. Gjelder i 30 minutter. | Open Vibb One on the box (Settings), scan the code and paste the link. Valid for 30 minutes. |
| No address (orange) | Mangler adresse for boksene | No address for the boxes |
| Pending | {host} vil kobles til · {check} | {host} wants to join · {check} |
| Pending buttons | Bekreft / Ikke denne | Confirm / Not this one |
| State | Tilkoblet / Sist sett {when} / Venter på boksen | Connected / Last seen {when} / Waiting for the box |
| Refused (orange) | Boksen avviste biblioteket | The box refused the library |
| Remove | Fjern boks | Remove box |
| Remove confirm | Fjerne {name}? Boksen beholder musikken den har. | Remove {name}? The box keeps the music it has. |

## 7. vibb

### 7.1 The agent (`pi/vibb/handy/`, unit `vibb-handy`)

Root (OTP and the nonce), system Python plus `python3-cryptography`; started after `vibb-daemon`; restarts on failure.
Modules: `otp.py` (read, program once, §3), `key.py` (derive, sign, check code), `client.py` (signed HTTPS with
`http.client`, the `Vibb-Time` offset, backoff), `sse.py` (a small line reader), `mapping.py` (§5), `files.py` (§5.5),
`agent.py` (the loop). States in `/etc/vibb/handy/state.json` (server URL, box id, key id, state, last applied version):
`none` -> `pending` -> `active` -> (`removed`).

- **Enrol:** vibbd's new `POST /handy/enrol {link}` (token-gated; vibbd hands it to the agent over the root-only
  socket `/run/vibb/handy.sock`) - the box PWA card uses it, SSH has `sudo vibb-handy enrol <link>`.
- **Apply:** pull -> `mapping.py` -> `PUT /library` through `boxapi.py` (vibb's own validation and prune rule) -> the
  `applied` ack with `ok`, or `refused` and vibbd's error (the old library stays).
- **Removed** (`unknown_key` on any call while active, or a confirmed leave): forget the key (delete the nonce), keep
  the last library, state `removed`; the box is a plain box again.

### 7.2 vibbd and the box PWA in 61a

- **The Library tab is read-only while the box is active** (Q3). vibbd refuses `PUT /library`,
  `/library/section-logo`, `/media/upload`, `/media/delete` with `409 {code: "managed"}` unless the peer is loopback (the
  agent; the PWA comes from the LAN, so the shared box token is not enough). The tab keeps AM-174's rows and covers,
  AM-177's per-entry status and "play" from an entry's sheet; it hides Add (AM-178's lookup goes unused while managed),
  rename, category, order, resume, offline, remove and AM-176's category rename, and says `Fra Vibb One` (quiet) at the
  top. Unenrolled or removed: the tab as today.
- **A "Vibb One" card** in Settings: none - a link field and `Koble til`; pending - `Bekreft i Vibb One · {check}`;
  active - `Tilkoblet` and the server's host, `Koble fra`; removed - `Fjernet i Vibb One` (quiet) and the field again.
- **The screen:** Settings › `Vibb One`: the QR (§2.1 step 2), the check code while pending, `Tilkoblet` when active.
- With Storytel from the server (§7.4), the Storytel account card is hidden while active.
- The rest of the box PWA (Player, Settings, Bluetooth, Wi-Fi, backup, Soloist) is unchanged until 61b/61c.

### 7.3 Licensing

New code in vibb, MIT, written from this note; the contract copies are data. No line of `server/` goes into vibb.

### 7.4 Storytel (Q4: recommended now, as the last step)

The server's Storytel entries come from the server's account's shelf; a box with its own login must be on the same
account. With the box's switch on, `storytel.py`'s `login()` becomes a signed `POST /api/devices/box/storytel/token`
(design 58's answers: `ok` with `jwt` and `expires_in_s`, `off`, `busy`, `refused`, `unreachable`; `stale` after a
401), through the agent's `client.py` in vibbd's process (vibbd is root too and derives the same key). The box deletes
`/etc/vibb/storytel.json` and its session at the switch; `storytel_sync` (positions to Storytel) keeps working on the
JWT. The family's password leaves the SD card. If it slips, the box keeps its own login meanwhile (same account),
and nothing else in 61a depends on it.

## 8. Security

- **The public listener's new surface:** one unauthenticated route (`box/enroll`: 130-bit one-time codes, live only
  for a box the parent just added, hashed, the enrol guards), and the signed routes. A box request is checked from its
  headers alone before its body (one Ed25519 verify), an unknown key takes an unauthenticated slot and the failure
  bucket, as for phones.
- **Scoping:** §6.4 - separate tables, indexes, middleware and extensions; domain-separated signatures. A test walks
  every phone route with a valid box signature (401) and every box route with a valid phone bearer and phone signature
  (401).
- **What a box key gets:** its library (mostly public links), its ticked own files and their art, a Storytel JWT while
  its switch is on. Never a policy, a phone's data, an APK, a command.
- **Replay:** the window, the nonce set per key, the server clock that never steps back. No bearer to lift from a log.
- **Key loss:** a dead SD card or a re-flash loses the nonce: the box can't sign; the parent removes the box and adds
  it again (the OTP secret is reused, the key is new). A copied card: `bad_sig` everywhere. A stolen box: Remove; the
  thief has what the key gets until then, and a Storytel JWT for its lifetime (change the Storytel password if it
  matters). The box in hand with root: everything (accepted, §0.4).
- **The OTP write** is permanent and spends the box's 8 customer rows (Q9). Root, and the `video` group through
  `vcgencmd otp_dump`, can read them: the binding is to the SoC, not a secret from the box's own users.

## 9. Failure modes

| Case | What happens |
|---|---|
| Server down / box offline | The box plays from its last library; the agent backs off (§4) and pulls on reconnect. Nothing on the screen. |
| Box off when the parent edits | Nudge lost; the pull at start brings it. The page says `Venter på boksen`. |
| A bad library (vibbd's 400) | The old library stays; `applied refused` -> the orange line; next version tried as it comes. |
| Disk full during own files | The download stops above the floor; the rest waits; the entry plays what landed. |
| `unknown_key` | Removed: §7.1. A stale server index is a 503 and never this. |
| `bad_sig` (a cloned card, a broken OTP read) | Logged on the server; the agent backs off to the 5-minute cap and keeps trying; the box's Vibb One card and screen row say `Feil nøkkel`. |
| Clock not trusted | The agent waits; nothing is signed before. |
| Pending never confirmed | Dropped after 30 min; the box card returns to the link field. |
| The server's target spelled otherwise | §5.3 keeps the box's. |

## 10. Steps (each one implementer, one sitting, its tests, the suites green)

| Step | Side | What | Size |
|---|---|---|---|
| S1 | server | Migration; `boxes` module; `BoxKeys`, the edge's path dispatch, `require_box`, `box_limits`; enrol (POST/GET), leave, confirm/decline/expiry; `box_auth.json` + its script; events | L (~1,400 lines with tests) |
| S2 | server | `Listener`; the box document + `box_library.json`; library, files, covers, applied; `box_streams`/`box_notify`, the stream, `boxes::nudge`; DEPLOY.md's proxy line; server notes | M (~900) |
| S3 | server | PWA: the Boxes group, Add, the box page (enrol, pending, ticks, Storytel switch, state, Remove), i18n, the no-jump check | M (~700) |
| S4 | server | `box/storytel/token` behind the box's switch | S (~150) |
| V1 | vibb | On one box first: the OTP tags read only. Then `otp.py`, `key.py`, `client.py`, enrol/leave, the socket, the box PWA card, the screen row, `install.sh` (`python3-cryptography`, the unit) | M (~900 with tests) |
| V2 | vibb | `sse.py`, `mapping.py`, `agent.py`; the read-only gate in vibbd; the Library tab read-only; the pre-handy copy | M (~800) |
| V3 | vibb | `files.py` (own files), `handy-busy` in `sweeping()` | S-M (~400) |
| V4 | vibb | Storytel through the server | S (~250) |
| T | both | The field trial (§11.3); a server release before vibb's agent ships | - |

Order: S1 -> S2 -> V1 -> V2 -> S3 (the page can follow the routes) -> V3 -> S4 + V4 -> T. A server tag carries S1-S4
before any box enrols.

## 11. Tests

### 11.1 Server (`tests::boxes`, `boxes::tests`, `music::tests`)

- Enrol: a code makes a pending key; the same code again with the same key within 10 min answers the same; another key
  401; an expired code 401; a bad proof 401; decline and the 30-minute expiry drop the key (`unknown_key` next).
- A pending key reaches only `GET /enroll`; an active one every box route.
- `box_auth.json`'s rows through the real routes (crypto, window, nonce, `stale`, `replay`, `bad_sig`, the phone-form
  signature refused, `unknown_key`).
- Scoping: every route in `device_routes` walked with a valid box signature -> 401; every box route with a phone bearer
  and a phone signature -> 401 (route lists read from the router, so a new route is covered).
- The box document: `box_library_snapshot` pins `contracts/box/box_library.json`; the Spotify gate skipped for a box,
  kept for a phone; the box's Storytel switch gates; `order` is the stored one; ETag/304; box ticks move the revision.
- The stream: a tick nudges an open box stream once; a write that changes nothing in a box's document nudges none; the
  open nudge when `fetched_version` is old, none when current; Remove closes the stream.
- Remove: the next signed request is 401 `unknown_key` at once; cascades ticks and key.
- The PWA: each form's redirect carries its anchor (no jump); the orange line only for `refused` at the current
  version; offline never orange; the copy in nb and en.
- The backup round-trips the three tables.

### 11.2 vibb (no network: a fake server in-process, a fake `vcmailbox`)

- `handy_sign.py`: the derivation, check code, proofs and signatures from the copied `box_auth.json`.
- `handy_otp.py`: zero rows are programmed once and read back; eight non-zero rows used as they are; mixed refused; no
  test ever calls the real `vcmailbox`.
- `handy_mapping.py`: from the copied `box_library.json`: ids `h<id>`, order, cache (Spotify keeps the box's value),
  own folders; §5.3's matches (link vs URI, slug, trailing slash, Storytel) and the targets map's stability; profile,
  live and folder sections dropped at the switch with the pre-handy copy written once; the same version twice writes
  nothing.
- `handy_agent.py`: 304 writes nothing; a refused library keeps the old one and acks `refused`; the stream's `library`
  pulls; silence 300 s reconnects with backoff; `unknown_key` -> removed, library kept; nothing before
  `clock_trusted()`.
- `api_auth_gate.py` (existing, extended): while active, a LAN `PUT /library` is 409 `managed`, a loopback one passes;
  unenrolled, all as before. `pwa_library_rows.py` (extended): the tab read-only while managed, as today otherwise.
- `handy_files.py`: a sha mismatch is deleted and retried; the floor stops downloads; only `/var/lib/vibb/handy/` is
  ever deleted.
- Every existing vibb test passes on an unenrolled box.

### 11.3 Field trial (one box)

Import the box's `library.json` into handy (design 21a) and tick it on the box page; add a Storytel book and an own-files
entry. Enrol by §2.1. Check: three bookmarks survive (an NRK podcast, a Storytel book, a Spotify playlist saved as an
`open.spotify.com` link), an RFID card still plays, no offline cache is fetched again; an edit in the PWA reaches the
box within seconds while on; an edit while off arrives at the next start; the server stopped -> the box plays offline
and stays quiet; the SD card in a second Pi (if one is at hand) -> refused; Remove -> the box keeps its music and its
Library tab is editable again.

## 12. Open questions for the owner

1. **Local folders** (`/...` entries copied onto the SD card): drop them at the switch and upload what you want as own
   files in handy (recommended - they come back to the box by download), or keep them as a box-local section the agent
   never touches?
2. **The per-entry box status (AM-177)** - "8 of 10 on the box", "downloading", a parked list - shown on the box's page
   in Vibb One: now in 61a, or with 61b's status (recommended: 61b; the `h<id>` ids make it a straight report)?
3. **The box PWA's Library tab while the box gets its library from Vibb One:** read-only (recommended: rows, covers,
   status and play stay; adding and editing go) or gone?
4. **Storytel:** the password leaves the box now, as 61a's last step (recommended), or later (the box keeps its own
   login on the same account until then)?
5. **Enrolment:** A - paste the link from Vibb One into the box's own app after scanning the box's QR (recommended), or B -
   the server address set over SSH at install and a code from the box screen typed into Vibb One?
6. **The box address:** the phones' setup address when it is a public `https://` one, else a separate field on the Add
   page - OK?
7. **Category pictures:** a box's uploaded section logos disappear at the switch (handy's categories have an icon and a
   colour, not a picture). OK for 61a, or draw handy's icon as the box's logo?
8. **Repo:** vibb stays separate and copies the two contract files into its `tests/` (design 61 Q6) - confirm.
9. **The OTP write is permanent:** each box's 8 customer OTP rows are spent on this, once. OK?

## 13. Not verified here

- The `vcmailbox` tags and package on Trixie for the Zero 2 W (V1 reads before any write).
- `python3-cryptography` in Raspberry Pi OS Trixie's archive for armhf/arm64 (V1's install check).
- That every PWA music write reaches `handlers::music::nudge` (S2 checks and adds the missing ends).
- The phone setup page's polling, reused for the pending confirm (S3).
- Storytel's view of a second consumer of the server's JWT session from a box (V4 with the field trial).

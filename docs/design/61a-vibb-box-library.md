# 61a - Vibb boxes: the library from the server

Design only. Revision 2 (2026-12-06): design QA of rev 1 (1H 9M ~12L + nits) taken in, §14 says where. Nothing is
built. Follows design 61 (`61-vibb-boxes-assessment.md`, option (a)); 61b (settings and status) and 61c (the box PWA
retired) come after it.

`V/` = palchrb/vibb, branch `main`, commit `856a56e` (AM-178's plan rows, after AM-174..178 of 2026-12-06). `S/` =
`server/src/`. Line numbers are today's. vibb is MIT and handy GPL-3.0-or-later: **no handy source goes into vibb's
tree.** The two talk HTTP; vibb's agent is written fresh in vibb from this note. The contract files under
`contracts/box/` are test data; whether vibb may copy them needs a licence mark first (Q8).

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
5. **Spotify profile-follow sections (`spotify_user`): dropped from 61a.** Not important. At the switch: §5.6.
6. **NRK live channels (`radio.nrk.no/direkte/...`): dropped.** Not important. At the switch: §5.6.

## 1. Facts (checked)

**vibb (V/ at `856a56e`)**
- The library: `/etc/vibb/library.json`, `sections[] {id, name, image?, spotify_user?, entries[] {id, name, target,
  order, cache, resume}}` (`V/pi/vibb/library.py:47-104`). A missing entry id is `sha1(target)[:8]`, a missing section
  id the name's slug. `cache` absent = `_default_cache(target)`: 1 for Spotify under Soloist, else 0
  (`library.py:595-600`); Storytel 0 becomes -1 (`:84-88`).
- `PUT /library` (`V/pi/daemon.py:4468-4490`): normalise, save under `LIB_LOCK`, then **`prune_cache(keep)` deletes every
  offline cache whose target no kept entry with `cache != 0` owns** (`V/pi/vibb/content.py:383-422`) - Storytel books,
  "keep all" podcast episodes no longer in the feed, everything. Then `wake_sync()`. Token-gated (not in `SAFE`,
  `daemon.py:5036`).
- **What keys on the target string, not the entry id:** bookmarks (`state_key(target)`, `library.py:32-40`, the NRK
  slug **as typed** - `re.I`, no lowercasing; `V/pi/vibb/bookmarks.py`), the episode caches (`content.feed_key(target)`,
  `content.py:320`; NRK by slug), the "new episode" marks (`library.py:868-935`), RFID cards (`V/pi/rfid.py:23`,
  `/etc/vibb/cards.json`), the sweep's seen-set (`library.py:325-331`). The entry id is used only in the moment (the
  screen's play call `V/pi/ui.py:2712`, `/library/status`'s keys). **A changed target string costs the bookmark, the
  offline cache and any card.**
- AM-174 (`2705306`): `GET /library` adds `image`/`image_v`, computed, never stored (`library.py:140-174`). AM-175/176
  (`a5b2e6d`): any section renamed in the box PWA, id kept. AM-177 (`6bd9eff`): `GET /library/status` = `{entries:
  {<entry id>: {unit, have, want, state, ...}}}`, local files only, token-free (`library.py:1648-1691`,
  `daemon.py:4054`). AM-178 (`2611961`): `GET /lookup?target=`, token-gated (`daemon.py:4220`). All four are the box
  PWA's Library tab (`V/pi/web/index.html:26-28`: Player, Library, Settings); own-file upload/delete sit in its Add sheet.
- vibbd's HTTP API is the box's IPC: the screen, buttons, idle, RFID call it on loopback with the box token
  (`V/pi/vibb/boxapi.py`; `V/pi/vibb/token.py`, `/etc/vibb/api-token`, root 0600). **The same token is held by every
  phone linked to the box PWA, the kid's too.** `VIBB_BIND` defaults to `0.0.0.0` (`daemon.py:441`).
- The box's QR today: Settings › "Link phone" (`V/pi/ui.py:3004`, `:3177`), `http://<host>.local:3679/#t=<token>`
  (`render_link`, `ui.py:3658-3730`). No camera, four buttons: the box can show, not read. Its PWA is plain `http:`.
- vibbd runs as root on the system Python (`V/pi/install.sh:1287`); `openssl` is installed for Storytel's AES
  (`install.sh:146`). The stdlib has no Ed25519 and no AES.
- Storytel: the family's e-mail and password on the box, `login()` -> JWT (`V/pi/vibb/storytel.py:299-327`);
  `configured()` = credentials present (`storytel.py:136`). **`POST /storytel/logout` also calls `forget_downloads()`**
  (`daemon.py:4620-4624`).
- Own uploads: `_media_safe_name` - basename, `[^A-Za-z0-9._ '()\-]` -> `_`, <= 120, no leading dot, a known extension
  (`daemon.py:5197-5203`); `content.AUDIO_EXTS` (`content.py:552`).
- The backup (restic) whitelist: library, settings, BT, `cards.json`, `rfid.conf`, section logos
  (`V/pi/vibb/backup.py:50-56`, `:104-108`, `:225-235`) - a restore can rewrite `library.json` behind vibbd.
- Spotify: `to_uri` takes URIs and `open.spotify.com` links, resolves `spotify.link` short links with a request
  (`V/pi/vibb/spotify.py:18-48`).
- Wi-Fi auto-off blocks the radio only when no known network is found (`V/pi/vibb/netmgmt.py:168-180`, `:285-297`).

**Server (S/)**
- Device routes: `S/device_routes.rs:26-215`, enrol public, the rest behind `security::require_device_token`
  (`S/security.rs:1445-1606`), all behind `limits::device_edge`. Any device token reaches every device route today.
- The edge does three things **only for `SigCheck::Valid`** (`S/limits.rs:500-551`): gives back the unauthenticated
  slot, wraps the body in `HashingBody`, takes the device's in-flight class from `route_class` (`limits.rs:58-74`:
  `commands/stream` = Stream, `music/files/` = Long). `require_device_token` authenticates **any** `SigCheck::Valid` it
  finds (`security.rs:1465-1489`).
- Signatures (design 129): `Vibb-Signature: v1;k=;t=;n=;s=`, `Vibb-Body-SHA256`, canonical
  `vibb-req-v1\n<key id>\n<t>\n<nonce>\n<METHOD>\n<path from /api/devices>\n<content-encoding>\n<body sha256>`
  (`S/device_key/mod.rs:30-41`, `:577-590`), P-256, window `-60 s..+30 s` on the server's signature clock, 4096 nonces
  a key, `Vibb-Time` on every device answer.
- The stream: `GET /api/devices/commands/stream` (`S/handlers/device_api.rs:3021-3075`), content-free events from the
  `command_notify` broadcast, `KeepAlive` every `SSE_KEEPALIVE_SECS` (default 240, `S/config.rs:86`), counted in
  `CommandStreams` (`S/streams.rs:43`; a vanished peer counts until TCP gives up, `streams.rs:7-10`).
- Music: the phones' library (`S/handlers/music_api.rs:66-84`), `music::library_for` over `device_music_entries` behind
  the Storytel and Spotify gates (`S/music.rs:964-1001`, `:1032-1185`), kept under `music_library_revision`
  (`:1213-1229`), ETag/304/gzip. `parse_link` reduces `podkast/<slug>/...` to the podcast root (`music.rs:374`), gives
  RSS through `url::Url` (`:389-391`); `state_key` lowercases the slug (`:398-411`). An entry's `key` survives a restore,
  its id may repeat (`:414-417`). Own files `GET /api/devices/music/files/{id}` with Range (`music_api.rs:172`); Storytel
  JWT `POST /api/devices/music/storytel/token` (`:339-350`, design 58).
- design 21a's import (`S/music_import.rs`) skips: short links, folders, `parse_link` refusals (NRK live among them),
  bad Storytel targets, no name, profile sections, already in the library, repeats, past the cap (`:48-62`).
- `devices` is in about 180 statements in about 80 files outside the tests; every one assumes a phone.
- PWA: `static/auto-reload.js` refreshes a page carrying `[data-waits]` (`templates/device_app.html:107`). The backup is
  the database file; `handlers/backups.rs:297-306` strips secrets from it.
- Caddy for option (c): `write_idle 5m`, no `encode`, the path raw (`server/DEPLOY.md:110-140`, `:229-238`).
- `ring` 0.17 is a direct dependency (`server/Cargo.toml:80`) and verifies Ed25519. No new crate.
- CI: `server-ci.yml:60` lists the scripts that make the server job run; `:91-94` checks `device-key-vectors.py`.
  `launcher.yml:76` runs the launcher on any `contracts/` change; `music.yml:72` only on its own roots.

## 2. Enrolment

| | How address and code reach the box | Cost |
|---|---|---|
| **A: paste into the box PWA** (recommended) | Vibb One makes a link; the parent scans the box's QR, the box PWA opens on its "Vibb One" card, paste, Connect. | One card, one screen row. |
| B: address at install, code on the box screen | `install.sh --handy https://<server>` over SSH; the box shows a code typed into Vibb One. | SSH for every box; the server keeps unauthenticated claims from anyone. |
| C: the PWA scans the box's QR | A box-made code read by a camera scanner in Vibb One. | A scanner (none today), and B's SSH and claims: a QR from the box dead-ends at the address. |

**Recommendation: A**, with the check of §2.2. Nothing waits unauthenticated on the server: the parent makes the code
first. In 61c the paste field moves to the hotspot-only setup page.

### 2.1 The flow

1. **Vibb One:** Phones › Vibb-bokser › Legg til. A name (<= 40); the box page shows the link
   `https://<server>/box-enrol#<code>` once (the plaintext only on that render, as the phone's setup code,
   `S/enrollment.rs:7-10`), as **non-tappable text** with Copy (the device listener's `/box-enrol` is a bare 404, so a
   tap leads nowhere). The code is `enrollment.rs`'s QR kind (26 base32, 130 bits), 30 minutes, hashed on the row. The
   address: `provisioning_settings.box_server_url` - set on the Add page the first time, checked `https://`, not a
   tailnet name or a Tailscale IP, offered from the phones' setup address when that passes (Q5).
2. **The box:** Settings › `Vibb One` on the screen shows the "Link phone" QR with `&go=vibb-one` in the fragment; the
   box PWA opens on its Vibb One card: one field, long-press paste (the PWA is `http:`, no clipboard read, so no "Paste"
   button), **Koble til**.
3. **The box enrols** (the agent, §7.1): `POST /api/devices/box/enroll {code, key, proof, host}` - `key` the Ed25519
   public key (Base64url), `proof` its signature over `vibb-box-key-v1\n<SHA-256(normalised code), Base64url>\nenroll`,
   `host` the mDNS name (<= 63, `[a-z0-9-]`). The server checks the proof, uses the code (one atomic `UPDATE ...
   RETURNING`), stores the key `pending` under a server-random 16-byte key id, answers `202 {state: "pending", key_id,
   box_id}`.
4. **Only now** the box's **screen** shows `Bekreft i Vibb One` and the check (§2.2). The box PWA card says only
   `Venter på Vibb One` - never the check.
5. **Vibb One**, on the box page (refreshing itself while waiting: `[data-waits]` + `static/auto-reload.js`): `{host}
   vil kobles til · {check}`, behind the (i) `Samme kode står på boksens skjerm.`, buttons **Bekreft** (key `active`,
   back to `#music`) and **Ikke denne** (key deleted, code cleared, `box_declined`, back to `#enrol`).
6. **The box** asks a signed `GET /api/devices/box/enroll` every 5 s while pending: `{state: "pending" | "active",
   switch}`; 401 `unknown_key` once declined or expired.

A pending key not confirmed in 30 minutes is dropped; the row goes back to Add. A lost 202: the same code with the same
key within 10 minutes answers the same (the row keeps the key's hash); another key 401. `/handy/enrol` on the box is a
409 while the box is pending or active (§7.2).

**The parent's phone and `.local`:** the box's QR names `<host>.local`; a phone whose VPN or Android exit node blocks
LAN access can't open it. The (i) beside the link says so in a few words; the field trial checks it.

### 2.2 The check (QA M2)

The link crosses the LAN in clear (the box PWA is `http:`), so someone on the network could race the box with the same
code. The parent's comparison is what stops it:
- `check` = 6 characters of `enrollment::TYPED_ALPHABET` (31 symbols, ~30 bits) from `SHA-256("vibb-box-check-v1" ||
  key || key_id)`. The `key_id` is the server's random, given only in the 202: a racer can't grind a key whose check
  matches anything, and gets one try per code.
- The box computes it from its own 202 and shows it **on its screen only**. A box that lost the race gets a 401 and
  its screen says `Koden er brukt`; the parent then sees a pending row whose check is on no box screen and answers
  Ikke denne.

### 2.3 Leaving

No "disconnect" in the box PWA (QA M3: its token is every linked phone's, the kid's too). A box leaves by its screen
(Settings › Vibb One › `Koble fra`, A to confirm) or `sudo vibb-handy leave`: a signed `POST /api/devices/box/leave`
(a pending key may too: it cancels), then the box deletes its nonce. The server deletes the key and the ticks and keeps
the row as `Koblet fra på boksen` (orange: the box no longer gets its music; (i): add it again or remove it).

## 3. The box key and signatures

- **The OTP secret** (QA M6). The Zero 2 W's customer OTP: 8 rows of 32 bits (rows 36-43 in `vcgencmd otp_dump`), read
  and set through the firmware mailbox (`vcmailbox`, get `0x00030021`, set `0x00038021`; each answer's code must be
  `0x80000000`, anything else is a failure) [assumed until step 0, §10]. Rules:
  - The agent **programs only while `state.json` says `none` and an enrolment is running** (step 3 of §2.1). Active or
    removed with zero rows: `Feil nøkkel`, no write.
  - All eight zero: one set call with all eight rows of random bits, then a read; what reads back is the secret.
  - All eight non-zero and not all equal: used as they are (this box's earlier enrolment, an SD card re-flashed).
  - Mixed zero and non-zero, all `0xFFFFFFFF`, or all eight identical: `otp_in_use`, refused - a partial or foreign
    value is never a secret. The rows are never locked.
- **The key is derived, never stored.** `seed = HMAC-SHA256(otp_secret, "vibb-box-key-v1" || serial || nonce)`:
  `serial` the 16 lower-case hex of `/proc/device-tree/serial-number` with its NUL stripped (pinned in the vectors),
  `nonce` 32 random bytes made at enrolment in `/etc/vibb/handy/key-nonce` (0600, the agent's user). Ed25519
  `from_private_bytes(seed)`, in the agent's memory only. A copied SD card in another Pi derives another key. The nonce
  is deleted only on an explicit leave or a new enrolment - never on `unknown_key` (§7.1) - and is in vibb's backup
  (§7.5): a restored card in the same box keeps its enrolment; in another box it is useless.
- **The crypto:** `python3-cryptography` from apt (system Python, updated with the rest).
- **Why Ed25519:** any 32 bytes are a key (the HMAC output as it is), deterministic signatures (no RNG at sign time on a
  box just booted), and `ring` verifies it.
- **Requests** carry the phones' two headers, `Vibb-Signature: v1;k=<key id>;t=<ms>;n=<nonce: 16 random bytes,
  Base64url>;s=<Base64url 64-byte sig>` and `Vibb-Body-SHA256`, over design 129's canonical form with its own first
  line, **`vibb-box-req-v1`** (a box signature is never a phone's, and back - a contract row). The server's signature
  clock, window and nonce rules; `t` = server time from the last `Vibb-Time` plus `time.monotonic()` elapsed since
  (never the wall clock); a `stale` answer re-reads it and retries once. No bearer.
- **TLS** with the system trust store; `https://` only. Nothing is sent before vibb's `clock_trusted()` (a Zero without
  a PiSugar boots with an old clock; certificate dates would fail). Answers may be `Content-Encoding: gzip`; the agent
  inflates them.

## 4. Transport

- **Start:** after `clock_trusted()` and a network, `GET /api/devices/box/enroll` (state and `switch`), then `GET
  /api/devices/box/library` with `If-None-Match`.
- **While on:** `GET /api/devices/box/stream`. `event: library` when the box's document changed, and one at the open
  when the box's last fetched version is not current. Reconnect after 300 s of silence (keepalive 240 s) or a drop:
  5 s doubling to 5 min with jitter, reset by an answered stream. No other polling: a missed nudge is caught at the next
  start or reconnect.
- **The proxy:** nothing new for option (c)'s Caddy (`/api/devices/*`, raw path, no `encode`, `write_idle 5m`). Another
  proxy needs what the phones need (`DEPLOY.md:229-238`); that paragraph says "phones and Vibb boxes".
- **Cost on the box:** one idle connection, a keepalive every 4 minutes over a Wi-Fi already joined. It never holds
  Wi-Fi on or the idle auto-off.

## 5. The mapping: the server's library -> the box's `library.json`

### 5.1 The box's document (`GET /api/devices/box/library`)

From the same rows as the phones' (§6.3), smaller - the box expands every source itself:

```
{"v": 1, "version": "<16 hex>", "switch": {"let_go": ["<box target>", ...]} | null,
 "categories": [{"id", "name", "sort"}],
 "entries": [{"key", "name", "category", "source", "target", "box_target", "order", "cache", "resume", "sort"}],
 "files": [{"id", "entry", "title", "ext", "size", "sha256", "art", "sort"}]}
```

- `version`: 16 hex of SHA-256 over the document without `version`.
- `order`: the stored `play_order` (vibb's `ORDERS`), not the phones' `effective_order`: the box applies its own `auto`.
- `cache`: the stored value; own -1; Storytel `storytel::cache_value`; **Spotify `null`** (§5.2).
- `target`: null for own. `box_target`: the box's own spelling of this source when the import matched one (§5.3), else
  null. `files`: own entries' files not `missing`, in `sort` order; `entry` is the entry's `key`.
- `switch`: null until the parent pressed Ta i bruk (§5.6); then the box targets the parent let go.
- Categories with no entry for this box are left out.

### 5.2 Entries and sections

| Server | Box `library.json` |
|---|---|
| category, in `sort` order | section `{id: "h<category id>", name}`; no `image` (Q6). A section id is used only in the moment on the box, so a restore that renumbers categories costs nothing. |
| entry, in `sort` order | entry `{id: "h<key>", name, target, order, cache, resume}` - `key` survives a restore, the id may not (`S/music.rs:414-417`) |
| nrk / rss / storytel / spotify | `target` = `box_target`, else the agent's map, else `target` (§5.3) |
| own | `target` = `/var/lib/vibb/handy/<key>`, `cache` -1 (§5.5) |
| Spotify `cache: null` | the box's value for that target from before the switch, else left out (`_default_cache`) |

**Spotify's per-entry offline choice is frozen while managed** (the box PWA can't change it, handy has no such
setting for a box); 61b can add it. AM-177's `/library/status` is keyed by `h<key>`, so 61b's report needs no mapping.

### 5.3 Targets: keep the box's spelling (QA M7)

Bookmarks, caches and cards key on the string (§1), so the box keeps its spelling of every source it had:

1. **At the switch the server matches** (§5.6): the import runs the box's `library.json` through `parse_link` as 21a
   does and records, per entry it creates or finds, the box's original string in `box_targets` (§6.2). The server's own
   rules decide; nothing is guessed on the box.
2. **The agent freezes what it wrote** in `/etc/vibb/handy/targets.json` (server `key` -> string). Once chosen, always
   that.
3. **Later additions** (an entry added in handy after the switch, e.g. a playlist re-added): the agent matches against
   `library.pre-handy.json` by the server's rules, pinned by `contracts/box/target_match.json` (pairs written through the
   server's `parse_link`, both sides test them): NRK **root to root only** (a box target `podkast/<slug>/<episode>` never
   takes the podcast root's bookmark), slugs compared case-insensitively but the box's case written; RSS after
   `url::Url`'s normalisation (scheme and host lower case, default port, fragment dropped) as the vectors show; Spotify
   `to_uri` equal; Storytel equal. Short links were resolved at the switch (§5.6), not later.
4. Anything else starts fresh, as an added entry does today.

### 5.4 What the box keeps local

Bookmarks, the offline caches, Spotify's cache and login, `new` marks, RFID cards, the frozen Spotify `cache` values,
`settings.json` (61b), the box token and its PWA links. Covers: the box finds its own (`content.collection_image`); a
cover set in handy is not used in 61a (own files' art is, §5.5).

### 5.5 Own files (QA M5)

- Paths are built from server strings only after checks: the folder is the `key`, which must match `^own-[0-9a-f]{12}$`;
  a file is `<sort, 3 digits> <title>.<ext>`, the title through vibb's `_media_safe_name` rule (`daemon.py:5197-5203`:
  the charset, <= 120, no leading dot), `ext` in `content.AUDIO_EXTS`; the final `realpath` must be under
  `/var/lib/vibb/handy/`. A file that fails is skipped and reported (`files` in the ack, §6.4).
- The agent downloads through `GET /api/devices/box/files/{id}` (Range resumes) to `.part`, checks `sha256`, renames;
  the first file's `art` as `cover.jpg` (`GET /api/devices/box/covers/{hash}`). One file at a time, never while
  something plays (vibbd's `/status`, the sweep's rule), stopped above vibb's `MEDIA_FREE_FLOOR`.
- The folder is made before the `PUT /library` that names it, and an own entry goes into the library **only once its
  first file is verified** (never an empty or "missing" folder in the menus). Files and folders no longer listed are
  deleted, only under `/var/lib/vibb/handy/`.
- While downloading, the agent counts as a sweep for idle auto-off (`library.sweeping()` reads
  `/run/vibb/handy-busy`; bounded and battery-gated in `idle.py` as the sweep is).

### 5.6 The switch (QA H1)

`PUT /library` prunes every cache no kept target owns, so a careless first apply deletes Storytel books, kept episodes
and every cache of an entry the import skipped. **The first apply waits for the parent:**

1. **Enrolled, not switched.** The agent copies `library.json` to `/etc/vibb/library.pre-handy.json` (once, kept),
   resolves each `spotify.link` short link in it once (one request each; the answer goes into the upload), and sends the
   box's library: signed `POST /api/devices/box/import` (<= 1 MB, `{library, resolved: {<short link>: <uri>}}`). The
   server keeps it on the box row (`import_json`) until Ta i bruk or Remove.
2. **The box page** shows 21a's preview of it (`music_import`'s parser and skips), every importable entry ticked for
   this box; `Kommer ikke med: N` (orange while N > 0) with the list behind the (i) - folders, Liked Songs
   (`spotify:user:<id>:collection`), profile sections, NRK live, bad links, past the cap - and the parent may untick
   entries. The Storytel switch is **on** when the server holds a Storytel login (`boxes.storytel` defaults to 1 then),
   else the page says `Storytel mangler innlogging` (orange) and its books are in "Kommer ikke med".
3. **Ta i bruk** (the parent): one transaction - 21a's confirm for this box (new categories and entries, its ticks,
   `box_targets` from the import's matches), `switch_let_go` = the box targets not coming along (skipped or unticked),
   `switch_ok` = 1, `import_json` cleared; `box_switched` logged; the box nudged.
4. **The agent's first apply** checks the document: **every** entry of `library.pre-handy.json` must be in it (by
   `box_target`, or §5.3 step 3) or in `switch.let_go`; else it applies nothing and acks `refused: unmatched` with the
   count (the page: `Boksen avviste biblioteket`). Only then the `PUT /library`.

What leaves the box at the switch, all of it listed on the page before the parent presses Ta i bruk:
- **A Spotify profile-follow section (decided: dropped):** its entries go; `sync_profile_sections` then has nothing to
  follow (`library.py:202-210`). Spotify's cache is engine-global and not pruned. Its bookmark files stay; a playlist
  added later in handy gets its bookmark back by §5.3 step 3.
- **An NRK live channel (decided: dropped):** goes; nothing is cached for live.
- **Liked Songs, local folders (Q1):** go unless kept by Q1's answer. A folder's files stay on the SD card (only caches
  under vibb's `CACHE_DIR` are pruned).
- Section logos: dropped; the files stay in `ART_DIR` (Q6).

After the switch the agent writes only when the document's `version` differs from the last it applied **or the file
on disk is not the one it wrote**: `state.json` keeps the SHA-256 of `library.json` as vibbd saved it (read back after
the PUT), checked at start and at every pull; a restic restore or an SSH edit is re-applied (QA M8).

## 6. Server

### 6.1 A box is its own table

"Its own device kind" is **its own table** (`boxes`), not `devices.kind`: about 180 statements over `devices` assume a
phone (Attention, offline pushes, setup steps, policies, nudges, retention), and each would need `kind = 'phone'`; one
missed is a phone rule firing for a box, or a phone route reaching one. A separate table, index, middleware and
extension make "a box key reaches only box routes" true by construction. Box ids overlap phone ids: **a box id never
goes into a `device_id` slot** - events carry the fact `box {id}`, never a device id; links go to `/boxes/{id}`.

### 6.2 Migration (`0192_boxes.sql`, or the next free number)

- `boxes`: `id`, `name` (<= 40), `state` (`waiting` / `pending` / `active` / `left`), `enrol_code_hash` UNIQUE,
  `enrol_code_expires_at`, `enrol_key_hash`, `host`, `storytel` (0/1), `import_json` (<= 1 MB), `switch_ok`,
  `switch_let_go` (JSON), `fetched_version`, `applied_version`, `applied_result`, `applied_detail` (<= 200),
  `applied_at`, `created_at`, `enrolled_at`, `last_seen_at`.
- `box_keys`: `key_id` UNIQUE (16 random bytes, Base64url), `box_id` -> `boxes` ON DELETE CASCADE, `public_key` (32
  bytes), `state` (`pending`/`active`), `created_at`, `last_signed_at`; one key a box.
- `box_music_entries (box_id, entry_id, PRIMARY KEY both)`, both CASCADE, with the triggers moving
  `music_library_revision`; `boxes.storytel` and `switch_ok` changes move it too.
- `box_targets (box_id, entry_id, target)`, both CASCADE: the box's own spelling from the import.
- `provisioning_settings.box_server_url` (nullable), checked by its own rule (`https://`, not a tailnet name or IP).
- The backup is the database file: all of it comes along; nothing here is a secret (public keys), so the strip list
  (`handlers/backups.rs:297-306`) gains nothing. After a restore `BoxKeys` is rebuilt at start; a test restores a
  backup made before the migration (check-backup) and one after.

### 6.3 The library for a box

- `music::Listener { Phone(i64), Box(i64) }` for `library_for`/`cached_library`; `LibraryCache` keyed by it. For a
  box: ticks from `box_music_entries`; **no Spotify gate** (the box plays as its own Spotify login); the Storytel gate is
  the box's switch and a stored server login; nothing until `switch_ok` (§6.4). `BoxLibrary::build` serialises §5.1.
- `tick_fits` counts a box's ticks against the 500 entries.
- The sweep is unchanged: box ticks do not count as "ticked" for its cadence (the box expands its sources itself).
- `files`/`covers` take the `Listener`; a box gets only files and art of entries it has ticked.

### 6.4 Routes, auth and scoping (QA M1)

All under `/api/devices/box/`, `box_routes(state)` in `S/device_routes.rs`:

| Route | Key state | Body | Class | What |
|---|---|---|---|---|
| `POST /box/enroll` | none (the code) | 1 KiB | - | §2.1 step 3 |
| `GET /box/enroll` | pending, active | - | General | `{state, switch}` |
| `POST /box/leave` | pending, active | 0 | General | §2.3 |
| `POST /box/import` | active, not switched | 1 MiB | General | §5.6 step 1 |
| `GET /box/library` | active, switched | - | General | §5.1, ETag/304/gzip; notes `fetched_version` on 200 and 304; 409 `not_switched` before |
| `GET /box/stream` | active | - | **Stream** | §6.5 |
| `GET /box/files/{id}` | active, switched | - | **Long** | own file, Range |
| `GET /box/covers/{hash}` | active, switched | - | General | own entry's art |
| `POST /box/library/applied` | active | 1 KiB | General | `{version, result, detail?, files?}` |
| `POST /box/storytel/token` | active, the Storytel switch | 256 B | General | design 58's route for a box (§7.4) |

(Paths are `/api/devices/box/...`.)

- **The edge** (`limits::device_edge`): a path under `/api/devices/box/` goes to `BoxKeys::check` (Ed25519,
  `vibb-box-req-v1`, its own nonce sets, the shared `SigClock`), whose verdict is **its own type, `BoxSigCheck`** - never
  a `SigCheck`, which `require_device_token` would authenticate. For `BoxSigCheck::Valid` the edge does the same three
  things it does for a phone's valid signature: gives back the unauthenticated slot, wraps the body in `HashingBody`,
  and takes the box's in-flight class from `route_class` (`/box/stream` Stream, `/box/files/` Long, the rest General).
  Every other path goes to the phones' `DeviceKeys` as today. A box key id on a phone path, or a phone's on a box path,
  is unknown there: `unknown_key`, counted against the client.
- **`security::require_box`** on the box routes: `BoxSigCheck::Valid` -> `AuthedBox(BoxRef)`, the key's state checked
  against the route's; no bearer is read. `require_device_token` never sees a `BoxSigCheck`, `require_box` never a
  `SigCheck` or a bearer; no route takes both `AuthedDevice` and `AuthedBox`.
- **Limits:** `state.box_limits` holds only the per-box token buckets and in-flight slots, keyed by box id. The IP
  failure bucket and the unauthenticated semaphore stay `state.limits`' (one bucket per client, whatever it
  pretends to be). The enrol route takes `enrollment.rs`'s QR-kind guards (`IN_FLIGHT`, `PER_CLIENT`) and the failure
  bucket.
- `BoxKeys` reloads after every box key write (enrol, confirm, decline, expiry, leave, Remove); stale -> 503 with
  `Retry-After`, never `unknown_key` (the box reads `unknown_key` as removed).
- `applied`: `result` is `ok`, `refused` (vibbd's 400: `detail` is vibbd's own message, raw, <= 200) or `unmatched`
  (§5.6 step 4: `detail` the count); `files` the own files skipped (`bad_name`, `sha`, `disk`), at most 20.
- Events (fact `box {id}`): `box_added`, `box_enrolled` (host, the address), `box_declined`, `box_switched` (counts),
  `box_removed`, `box_left`, `box_library_refused` (once per version); a refused box signature is
  `device_auth_failed` with the fact `box`.

### 6.5 The stream, the nudge, "Tilkoblet"

- `state.box_streams`: a second `CommandStreams` (its own id space; at most 2 a box; closed at shutdown, Remove and
  leave). The handler is `commands_stream`'s shape with one event, `library`, and the open nudge when `fetched_version`
  is not current (at most once a minute a box).
- **The nudge is a tick, not a caller list:** a task reads `music_library_revision` every 2 s (one row); on a change,
  each box with an open stream gets its document built (cached) and compared with `fetched_version`; a difference
  sends `library`. No PWA handler has to remember boxes.
- **`Tilkoblet`** only while a stream is open **and** its last write (keepalive or event) went out within
  `SSE_KEEPALIVE_SECS` + 60 s (the stream records each successful write); else `Sist sett {when}`. A box that vanished
  without a FIN never reads as connected for long.

### 6.6 The contracts (`contracts/box/`, a new root; QA L)

| File | Design | Written by | Read by |
|---|---|---|---|
| `box/box_library.json` | 61a | by hand | server `tests::boxes::box_library_snapshot`; vibb `tests/handy_mapping.py` (a copy, Q8) |
| `box/box_auth.json` | 61a | `scripts/box-auth-vectors.py` (stdlib only, RFC 8032 Ed25519 written out as `device-key-vectors.py` writes P-256; throwaway keys from fake phrases; `--check`) | server `tests::boxes::the_contract_rows`; vibb `tests/handy_sign.py` (a copy) |
| `box/target_match.json` | 61a | `scripts/box-target-match.py` through a server test binary's `parse_link` (`--check`) | server `tests::boxes::target_match`; vibb `tests/handy_mapping.py` (a copy) |

- `box_auth.json`: the seed from a fake OTP secret, serial (16 hex, the NUL stripped) and nonce; the check from key and
  key id; enrol proofs; signed requests (a query, an empty body, a gzip'd body); refusals (`stale`, `replay`,
  `bad_sig`, a `vibb-req-v1` signature by a box key, `unknown_key`); OTP read answers (all zero, all set, mixed, all
  `0xFFFFFFFF`, a non-`0x80000000` code).
- README: the layout gains `box/` ("read by the server and vibb; vibb copies"), three rows, and the licence line of Q8.
- **CI:** `server-ci.yml:60`'s changes regex gains `scripts/box-(auth-vectors|target-match)\.py`; a step after
  `:91-94` runs both `--check`. `launcher.yml:76` narrows `contracts/` to `contracts/(core|integrations|music|shipped)/`
  (a box contract change must not build the launcher; `music.yml:72` already lists its roots). `docs/notes/ci.md`
  says both.

### 6.7 The PWA

Phones (`/devices`) gets a group **Vibb-bokser** below the phones (`#boxes`): a row per box (name, a quiet state) and
**Legg til Vibb-boks**. A box's page `/boxes/{id}`:

- **Header:** the name (renamable as a phone's).
- **State** (one line): `Tilkoblet` / `Sist sett {when}` (quiet; a box is off most of the day, never orange for it);
  `Venter på boksen` (quiet) while `applied_version` is not current. Orange only for: `Boksen avviste biblioteket`
  (the current version refused or unmatched, the detail behind the (i)); `Koblet fra på boksen` (§2.3).
- **`#enrol`:** the link (non-tappable) and Copy, the how-to behind the (i); then the pending row (§2.1 step 5). The
  page carries `[data-waits]` while waiting or pending.
- **`#switch`** (enrolled, not switched): the import preview with its ticks, `Kommer ikke med: N`, **Ta i bruk**
  (§5.6). Before the box has sent its library: `Venter på boksen`.
- **`#music`** (switched): the categories with an auto-saving switch per entry, the phone Music page's list partial
  (`templates/device_music.html:63-69`), each form back to its row (`#box-entry-<id>`); Storytel one switch
  (`#box-storytel`) when a login is stored.
- **Fjern boks** at the bottom with a confirm; back to `/devices#boxes`. Remove deletes the row, keys, ticks and
  `box_targets`, closes the box's streams, reloads `BoxKeys`.
- **A save never jumps to the top**: every form posts to its own anchor and the page restores the scroll, or
  `data-autosave`; QA checks every form here.
- nb and en through `i18n`.

Copy, the PWA (checked against root CLAUDE.md, "Words in the UI"):

| Where | nb | en |
|---|---|---|
| Group heading | Vibb-bokser | Vibb boxes |
| Add | Legg til Vibb-boks | Add Vibb box |
| Name / address fields | Navn / Adresse for boksene | Name / Address for the boxes |
| Link / Copy | Lenke til boksen / Kopier | Link for the box / Copy |
| (i) by the link | Skann koden under Vibb One på boksen og lim inn lenken. Gjelder i 30 min. Telefonen må nå hjemmenettet. | Scan the code under Vibb One on the box and paste the link. Valid 30 min. The phone must reach the home network. |
| Pending | {host} vil kobles til · {check} | {host} wants to join · {check} |
| (i) by pending | Samme kode står på boksens skjerm. | The same code is on the box's screen. |
| Pending buttons | Bekreft / Ikke denne | Confirm / Not this one |
| Switch | Kommer ikke med: {n} / Ta i bruk | Not coming along: {n} / Use |
| No Storytel login (orange) | Storytel mangler innlogging | Storytel has no login |
| State | Tilkoblet / Sist sett {when} / Venter på boksen | Connected / Last seen {when} / Waiting for the box |
| Orange states | Boksen avviste biblioteket / Koblet fra på boksen | The box refused the library / Disconnected on the box |
| Remove / confirm | Fjern boks / Fjerne {name}? Boksen beholder musikken den har. | Remove box / Remove {name}? The box keeps the music it has. |

## 7. vibb

### 7.1 The agent (`pi/vibb/handy/`, unit `vibb-handy`; QA M4)

- **Not root:** a system user `vibb-handy`, `SupplementaryGroups=video` (`/dev/vcio` for the mailbox),
  `ProtectSystem=strict`, `ReadWritePaths=/etc/vibb/handy /var/lib/vibb/handy /run/vibb`, `NoNewPrivileges=yes`,
  `RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6`, `ProtectHome=yes`, `PrivateTmp=yes`. The box token reaches it as
  `LoadCredential=api-token:/etc/vibb/api-token` (vibbd's token rotation restarts `vibb-handy`). System Python plus
  `python3-cryptography`; after `vibb-daemon`; restarts on failure.
- Modules: `otp.py` (§3), `key.py` (derive, sign, check), `client.py` (signed HTTPS over `http.client`, the clock
  offset, gzip, backoff), `sse.py`, `mapping.py` (§5), `files.py` (§5.5), `agent.py` (the loop), `sock.py` (the socket
  below). `state.json`: server URL, box id, key id, state (`none` / `pending` / `active` / `removed`), switched, last
  applied version, the library file's SHA-256.
- **The socket** `/run/vibb/handy.sock` (owner `vibb-handy`, group root, 0660): vibbd's only way in - `enrol {link}`,
  `state`, `storytel_jwt {stale?}`. vibbd never derives the key.
- **Enrol:** vibbd's `POST /handy/enrol {link}` (token-gated; 409 while pending or active) hands the link to the socket;
  `sudo vibb-handy enrol <link>` does the same. The link must be `https://`.
- **Apply:** pull -> `mapping.py` -> `PUT /library` through vibbd (loopback, the token) -> read the file back, keep its
  SHA-256 -> ack.
- **`unknown_key` while active** (Remove in Vibb One): state `removed`, the last library kept, **the nonce kept**
  (only a leave or a new enrolment deletes it: a server restored from a backup may know the key again). The Library tab is editable again; the box is a plain box.

### 7.2 vibbd and the box PWA in 61a

- **The Library tab is read-only while the box is active** (Q3). vibbd refuses `PUT /library`,
  `/library/section-logo`, `/media/upload`, `/media/delete` with `409 {code: "managed"}` unless the peer is loopback -
  `ipaddress.ip_address(peer).is_loopback`, an IPv4-mapped `::ffff:127.0.0.1` included - **and** the request has no
  `X-Forwarded-For` (`V/docs/remote-access.md` puts a proxy in front on demand; `boxapi.py:16-19` already reasons so).
  The tab keeps AM-174's rows and covers, AM-177's status and "play"; it hides Add (with its own-file upload and AM-178's
  lookup), the entry sheet's edits and removal, own-file delete, and AM-176's category rename; at the top `Fra Vibb One`
  (quiet). Not active: the tab as today.
- **The Vibb One card** in Settings: `none` - the link field and `Koble til`; `pending` - `Venter på Vibb One`; `active`
  - `Tilkoblet` and the server's host; `removed` - `Fjernet i Vibb One` and the field again. No disconnect (§2.3).
- **The screen:** Settings › `Vibb One`: the QR when `none`; `Bekreft i Vibb One` and the check when pending; `Tilkoblet`
  and `Koble fra` (A to confirm) when active.
- With Storytel from the server (§7.4), the Storytel account card is hidden while active.
- Player, Settings, Bluetooth, Wi-Fi, backup and Soloist unchanged until 61b/61c.

Copy, the box (screen and PWA; fewest words):

| Where | nb | en |
|---|---|---|
| Screen row / card title | Vibb One | Vibb One |
| Field / button | Lenke fra Vibb One / Koble til | Link from Vibb One / Connect |
| Pending (screen) | Bekreft i Vibb One · {check} | Confirm in Vibb One · {check} |
| Pending (PWA card) | Venter på Vibb One | Waiting for Vibb One |
| Active | Tilkoblet | Connected |
| Removed | Fjernet i Vibb One | Removed in Vibb One |
| Library tab | Fra Vibb One | From Vibb One |
| Leave (screen) | Koble fra | Disconnect |
| Errors | Koden er brukt / Koden er utløpt / Må være https / OTP i bruk / Feil nøkkel / Får ikke kontakt | Code used / Code expired / Must be https / OTP in use / Wrong key / Can't reach the server |

### 7.3 Licensing

New code in vibb, MIT, written from this note. No line of `server/` goes into vibb. The contract copies wait for Q8.

### 7.4 Storytel (Q4: recommended now, as the last step; QA M9)

The server's Storytel entries come from the server's account; a box with its own login must be on the same account.
With the box's switch on and the box switched:
- `storytel.py`'s `login()` asks the agent (`storytel_jwt` on the socket), which calls the signed `POST
  /api/devices/box/storytel/token` (design 58's answers: `ok` with `jwt`, `expires_in_s`, session; `off`, `busy`,
  `refused`, `unreachable`; `stale` after a 401).
- `storytel.configured()` is true while the server's Storytel is on for the box, so nothing treats it as logged out.
- The box's own login (`/etc/vibb/storytel.json` and its session) is deleted **only after the first server JWT has
  worked**, and **directly** - never through `/storytel/logout`, which also forgets the downloads
  (`daemon.py:4620-4624`).
- `storytel_sync` keeps working on the JWT. The family's password leaves the SD card. If this step slips, the box keeps
  its own login meanwhile (same account); nothing else in 61a depends on it.

### 7.5 vibb's backup

The whitelist (`backup.py:104-108`, `:225-235`) gains `/etc/vibb/handy/key-nonce`, `targets.json`, `state.json`: a new SD
card restored in the same box keeps its enrolment and its spellings; the restored `library.json` is re-applied by §5.6's
file check.

## 8. Security

- **New surface on the public listener:** one unauthenticated route (`box/enroll`: 130-bit one-time codes, live only
  for a box just added, hashed, the enrol guards) and the signed routes, checked from the headers before the body (one
  Ed25519 verify); an unknown key takes an unauthenticated slot and the failure bucket.
- **Scoping:** §6.4 - separate tables, indexes, verdict types, middleware and extensions; domain-separated signatures.
  A test walks every phone route with a valid box signature (401) and every box route with a phone bearer and a phone
  signature (401).
- **The enrolment race:** §2.2.
- **The box PWA token** (every linked phone's) can't enrol, leave, edit the managed library or read the check.
- **What a box key gets:** its library (mostly public links), its own files and art, a Storytel JWT while its switch is
  on, and - before Ta i bruk - room for one 1 MB upload. Never a policy, a phone's data, an APK, a command.
- **Replay:** the window, the nonces, the server clock. No bearer to lift from a log.
- **The agent** runs unprivileged and sandboxed (§7.1); vibbd never holds the key.
- **Key loss:** a dead card without a backup: Remove and add again (same OTP secret, new key). A copied card: `bad_sig`.
  A stolen box: Remove; the thief has what the key gets until then and a Storytel JWT for its lifetime. Root on the box
  in hand: everything (accepted, §0.4).
- **The OTP write** is permanent and spends the box's 8 customer rows (Q7). Root and the `video` group (`vcgencmd
  otp_dump`) can read them: the binding is to the SoC, not a secret from the box's own users.

## 9. Failure modes

| Case | What happens |
|---|---|
| Server down / box offline | The box plays from its last library; the agent backs off and pulls on reconnect. Nothing on the screen. |
| Box off when the parent edits | The nudge is lost; the pull at start brings it. The page: `Venter på boksen`. |
| A bad library (vibbd's 400) | The old library stays; ack `refused` -> orange; the next version is tried as it comes. |
| An unmatched first apply | Nothing applied; ack `unmatched` -> orange; the parent fixes the ticks. |
| `library.json` changed behind the agent | Re-applied at the next start or pull (§5.6). |
| Disk full during own files | Downloads stop above the floor; the entry shows once its first file is there. |
| `unknown_key` | Removed (§7.1). A stale server index is a 503, never this. |
| `bad_sig` (a cloned card, a broken OTP read) | Logged on the server; the agent backs off to 5 min; `Feil nøkkel` on the box. |
| Clock not trusted | The agent waits; nothing is signed before. |
| Pending never confirmed | Dropped after 30 min; the box card returns to the field. |

## 10. Steps (each one implementer, one sitting, its tests, the suites green)

| Step | Side | What | Size |
|---|---|---|---|
| 0 | vibb, one box, read-only | `vcmailbox 0x00030021` for rows 36-43 with the `0x80000000` code and agreeing with `vcgencmd otp_dump`; the Trixie package that ships `vcmailbox`; any `config.txt` flag the RP3A0 needs for customer OTP; `apt-cache policy python3-cryptography` and an Ed25519 round-trip against a `box_auth.json` vector. No write. | XS |
| S1 | server | Migration; `boxes` module; `BoxKeys`, `BoxSigCheck`, the edge's dispatch with its three steps, `require_box`, `box_limits`; enrol, leave, confirm/decline/expiry; `box_auth.json` + script + CI; events | L (~1,500 with tests) |
| S2 | server | `Listener`; import + switch (`box_targets`, `let_go`, `switch_ok`); the box document + `box_library.json` + `target_match.json`; library, files, covers, applied; `box_streams`, the revision tick, "Tilkoblet"; DEPLOY.md's proxy line; server notes | L (~1,200) |
| S3 | server | PWA: the Boxes group, Add, the box page (enrol, pending, switch preview, ticks, Storytel, state, Remove), i18n, the no-jump check | M (~800) |
| S4 | server | `box/storytel/token` behind the box's switch | S (~150) |
| V1 | vibb | `otp.py`, `key.py`, `client.py`, `sock.py`, enrol/leave, the user and unit, the box PWA card, the screen row | M (~1,000 with tests) |
| V2 | vibb | `sse.py`, `mapping.py`, `agent.py`; the upload and the first-apply guard; the read-only gate; the Library tab read-only; the file check; the backup whitelist | M (~1,000) |
| V3 | vibb | `files.py` (own files), `handy-busy` in `sweeping()` | S-M (~450) |
| V4 | vibb | Storytel through the agent | S (~250) |
| T | both | The field trial (§11.3) | - |

Order: 0 -> S1 -> S2 -> V1 -> V2 -> S3 -> V3 -> S4 + V4 -> T. A server tag carries S1-S4 first.

**Before any real box enrols** (not only the field trial): step 0 passed; S1's `BoxSigCheck` with the edge's three
steps and the scoping walk green; S2's switch gate and V2's first-apply guard built and tested.

## 11. Tests

### 11.1 Server (`tests::boxes`, `boxes::tests`, `music::tests`)

- Enrol: a code makes a pending key; the same code and key within 10 min answers the same; another key 401; expired
  401; a bad proof 401; decline and the 30-minute expiry drop the key; a pending key may leave.
- A pending key reaches only `GET /enroll` and `POST /leave`; an active, unswitched one also `/import`, `/stream`,
  `/applied` and gets 409 `not_switched` from `/library`.
- `box_auth.json`'s rows through the real routes; a `BoxSigCheck::Valid` frees the unauthenticated slot, its body is
  hashed (a changed byte -> 400 `bad_body`), and `/box/stream` and `/box/files/` take the Stream and Long classes.
- Scoping: every route in `device_routes` walked with a valid box signature -> 401; every box route with a phone bearer
  and a phone signature -> 401 (route lists read from the router).
- The switch: the preview from a fixture `library.json` (folder, Liked Songs, a short link with and without
  `resolved`, NRK live, a profile section, a Storytel book with and without a server login); Ta i bruk writes ticks,
  `box_targets`, `let_go`; `boxes.storytel` is 1 when a login exists.
- `target_match.json` through `parse_link` (NRK root vs episode, slug case, RSS normalisation).
- The document: `box_library_snapshot`; no Spotify gate for a box, kept for a phone; the box's Storytel switch gates;
  `order` stored; ETag/304; box ticks move the revision.
- The stream: a tick reaches an open box stream within the 2 s tick, once; a change outside a box's document sends
  nothing; the open nudge on an old `fetched_version`; `Tilkoblet` falls to `Sist sett` when writes stop; Remove closes
  the stream and the next request is 401 `unknown_key`.
- No box id in any `device_id` column or event slot (the events' facts).
- The PWA: each form's redirect carries its anchor; `[data-waits]` while waiting/pending; orange only for the three
  states; offline never orange; nb and en.
- check-backup on a backup made before 0192 and after; `BoxKeys` after a restore.

### 11.2 vibb (no network: a fake server in-process, a fake `vcmailbox`)

- `handy_sign.py`: derivation (the serial's encoding), check, proofs and signatures from the copied `box_auth.json`.
- `handy_otp.py`: zero rows programmed once, in one call, only while enrolling; all set used; mixed, all `0xFFFFFFFF`
  and all identical refused; a non-`0x80000000` code is a failure; active with zero rows writes nothing. No test calls
  the real `vcmailbox`.
- `handy_mapping.py`: from the copied `box_library.json` and `target_match.json`: `h<key>` ids, order, cache (Spotify's
  frozen), `box_target` first, the targets map frozen; the first-apply guard refuses a pre-handy entry neither matched
  nor let go; the same version and file twice write nothing; a changed file is re-applied.
- `handy_files.py`: a bad key, a traversal title, an unknown extension skipped; a sha mismatch deleted and retried; the
  floor stops downloads; an entry appears only after its first verified file; only `/var/lib/vibb/handy/` is deleted.
- `handy_agent.py`: 304 writes nothing; a refused library is kept out and acked; `library` pulls; 300 s of silence
  reconnects; `unknown_key` -> removed, library and nonce kept; nothing before `clock_trusted()`; gzip answers.
- `api_auth_gate.py` (extended): while active a LAN `PUT /library` is 409, a loopback one passes, a loopback one with
  `X-Forwarded-For` is 409, `::ffff:127.0.0.1` passes; `/handy/enrol` 409 while pending/active.
- `pwa_library_rows.py` (extended): read-only while managed, as today otherwise.
- Storytel: the box's login deleted only after a working server JWT, never through `forget_downloads`; `configured()`
  true meanwhile.
- Every existing vibb test passes on an unenrolled box.

### 11.3 Field trial (one box)

With step 0 done: enrol by §2.1 from a phone on the home Wi-Fi (and once with the phone's VPN/exit node on, to see the
`.local` note); check the check on the screen; the switch page lists what won't come along; Ta i bruk. Check: three
bookmarks survive (an NRK podcast, a Storytel book, a Spotify playlist saved as an `open.spotify.com` link), an RFID
card still plays, no offline cache is fetched again and no Storytel book is deleted; an edit reaches the box within
seconds while on; an edit while off arrives at the next start; a restic restore of an old `library.json` is re-applied;
the server stopped -> the box plays and stays quiet; the SD card in a second Pi (if at hand) -> refused; Remove -> the
box keeps its music and its Library tab is editable again.

## 12. Open questions for the owner

(Already decided, §0: Spotify profile-follow and NRK live channels are dropped.)

1. **Local folders and Liked Songs** (`/...` entries copied onto the SD card, `spotify:user:<id>:collection`): let them
   go at the switch - folders uploaded in handy as own files come back by download (recommended) - or keep them as a
   box-local section the agent never touches?
2. **The per-entry box status (AM-177)** - "8 of 10 on the box", "downloading", a parked list - on the box's page in
   Vibb One: now in 61a, or with 61b's status (recommended: 61b; the `h<key>` ids make it a straight report)?
3. **The box PWA's Library tab while the box gets its library from Vibb One:** read-only (recommended: rows, covers,
   status and play stay; adding and editing go) or gone?
4. **Storytel:** the password leaves the box now, as 61a's last step (recommended), or later (the box keeps its own
   login on the same account until then)?
5. **The box address:** one field for the boxes' public `https://` address, filled in from the phones' setup address
   when that is a public one - OK?
6. **Category pictures:** a box's uploaded section logos disappear at the switch (handy's categories have an icon and a
   colour, not a picture). OK for 61a, or draw handy's icon as the box's logo?
7. **The OTP write is permanent:** each box's 8 customer OTP rows are spent on this, once. OK?
8. **Licence of `contracts/box/`:** vibb (MIT) wants copies of the three contract files in its tests. Mark
   `contracts/box/*` MIT or CC0 in `contracts/README.md` and `NOTICE.md` (they are data the owner writes), or keep vibb
   from copying them (its tests then carry their own vectors, and drift is caught only in the field)?
9. **Repo:** vibb stays separate (design 61 Q6) - confirm.

## 13. Not verified here

- Step 0's items (the mailbox tags and code, the package, a config flag, `python3-cryptography`).
- The phone setup page's wait reused for the box page - assumed through `[data-waits]` (S3 checks).
- Storytel's view of a box sharing the server's JWT session (V4 with the field trial).
- That `vcmailbox` works for the `video` group without root on Trixie (step 0; else the unit gets a narrow helper).

## 14. Design QA rev 1 -> rev 2

- H1 (the switch destroys caches): §5.6 - the import upload, the preview, Ta i bruk, `switch_ok`, `let_go`, the
  first-apply guard, Storytel's default; Liked Songs added; §6.2, §6.4, §6.7.
- M1 (the edge): §6.4 - `BoxSigCheck`, the three steps, the classes, the limits split.
- M2 (the check): §2.2. M3 (the shared token): §2.3, §7.2. M4 (no root): §7.1, §7.4. M5 (own-file paths): §5.5.
  M6 (OTP): §3. M7 (matching): §5.3, `target_match.json`. M8 (restores): §5.6's file check, §7.5. M9 (Storytel): §7.4.
- L: the nonce kept on `unknown_key` (§3, §7.1); the revision tick (§6.5; rev 1's §13 item dropped); `Tilkoblet`
  (§6.5); `h<key>` (§5.2); own entries after their first file (§5.5); Spotify cache frozen (§5.2); box ids never in a
  device slot (§6.1); the loopback test (§7.2); the media controls hidden (§7.2); CI and `ci.md` (§6.6); the licence
  question (Q8); enrol UX - A kept, no Paste button, the link non-tappable, the `.local` note (§2.1); the box copy table
  (§7.2); `[data-waits]` and the anchors (§2.1, §6.7).
- Nits: the backup is the DB file, check-backup and `BoxKeys` after a restore (§6.2); the `devices` count (§1, §6.1);
  a pending key may leave (§2.3); `box_server_url` in `provisioning_settings` with its own rule (§2.1, §6.2); the
  `applied` codes (§6.4); gzip, the 16-byte nonce, the monotonic offset (§3); step 0 and the must-haves (§10).

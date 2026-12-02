# Server notes: connectivity

Moved verbatim from server/CLAUDE.md on 2026-10-19; the core file's 'Where the rest is' lists every note.

## Connectivity and exposure (design 22, `docs/design/22-connectivity-and-docker.md`, server 0.23.0)

- **Two listeners** (S1, `main::serve`, one `try_join!`): `BIND_ADDR` (default `127.0.0.1:3100`) =
  `build_admin_router` (admin, onboarding, public routes, `/static`, the device API unless `ADMIN_DEVICE_API=off`,
  `/healthz`, empty-404 fallback), and `DEVICE_BIND_ADDR` (unset = none) = `build_device_router` (`device_routes()`
  + `/healthz` + empty-404 fallback; no session layer, no `/static`). `ADMIN_DEVICE_API=off` without `DEVICE_BIND_ADDR` refuses to
  start (QA 22 Low 2). `/login` and `/auth/verify-2fa` take 4 KiB bodies.
  Equal addresses refuse to start; one exposure line is logged (`NetConfig::exposure_line`). SIGTERM/Ctrl-C: graceful
  stop, `CommandStreams::close_all` ends every SSE stream (each stream merges its close signal, a `watch`), 8 s grace.
- **`src/net.rs`** (`AppState.net`, `NetConfig::from_vars`): `BIND_ADDR`, `DEVICE_BIND_ADDR`, `ADMIN_DEVICE_API`
  (on), `ADMIN_PUBLIC` (off), `TRUSTED_PROXIES` (`127.0.0.1,::1`; IPs or CIDRs, a bad entry is dropped, never
  widened), `ADMIN_TAILSCALE_USERS`. `NetConfig::client`: `X-Forwarded-For` only from a trusted peer, walked from the
  right skipping trusted entries (all trusted: the left-most); an entry that isn't an address stops the walk and
  makes the client unknown (`Client::ip` is `None`, keyed `unknown via <peer>` by `Client::key`) - never the peer,
  which is the proxy (QA 22 H1); IPv4-mapped peers are canonical.
  `limit_key`: IPv4 address or IPv6 /56 (a /64 until design 74 step 2: a home line has at least a /56, so fresh /64s
  of it were fresh keys - qa-passkeys-1 A-R1), a tailnet address (100.64.0.0/10, `fd7a:115c:a1e0::/48`) the whole
  address (every node's IPv6 is in one /64 there, qa-passkeys-2 limiter L2); `crowd_key` (IPv4 /24, IPv6 /48, a
  tailnet node itself) only orders the sign-in challenge pool's room. **Release note (the server with design 74 step
  2):** IPv6 bans and their 15-minute counts running at the upgrade are lifted (their rows are keyed by the old /64
  and match no key; stale rows show under Blocked Addresses until they run out, Unblock still works). Login uses it (the old `security::client_ip` took the left-most XFF entry
  from anyone - §0 #1).
- **Admin gate** (`src/gate.rs`, outermost layer of the admin router): passes loopback and tailnet
  (100.64.0.0/10, fd7a:115c:a1e0::/48) clients and a trusted peer without XFF; an unknown client and any forward
  from an untrusted peer are refused (QA 22 H1); `Tailscale-Funnel-Request` is refused;
  `ADMIN_PUBLIC=on` passes everyone. `ADMIN_TAILSCALE_USERS`: admin pages also need a listed `Tailscale-User-Login`,
  believed only from a forwarder passing on a tailnet client (`NetConfig::login_forwarder`: loopback, or an exact
  non-tailnet `TRUSTED_PROXIES` address such as Docker's bridge gateway; a direct tailnet peer's header is ignored -
  2026-11-25), and with a non-loopback `BIND_ADDR` and only loopback trusted every admin page is refused
  (`NetConfig::login_list_misplaced`: one error line and one `admin_login_list_closed` security-log line per start,
  the 403 one line pointing to the server's log; fail closed); `/api/devices/*` skips that check (tagged phones have no login). `/healthz`
  (`SELECT 1`, "ok") skips every guard. Refused: empty 403 + `admin_refused` through `AppState.audit`
  (`src/audit.rs`: one row per kind and client key per minute, counts flushed into the detail every 30 s by
  `audit::run_flusher`; at most `ROWS_PER_MINUTE` = 60 such rows per kind and minute across all keys, the rest
  counted into one summary row - QA 22 M3).
- **Device edge** (S2, on both listeners, in `device_routes()`): `limits::device_edge` (a request without a valid token -
  looked up in memory - takes one of 64 slots, 503 past it; a valid token takes none, QA 22 M2; 30 s timeout except the SSE stream and file downloads; `Cache-Control` `no-store` unless the route set
  one, `private, no-cache` for an `ETag` route, `private` added to anything else; `nosniff`; CSP `default-src 'none';
  sandbox`), a 512 KiB body limit (enroll reads its own body: at most 4 KiB, within 5 s, inside its cap of 8). `security::require_device_token`: the token is looked up in
  `AppState.tokens` (`TokenIndex`, `token_hash -> id`, rebuilt at start and by `refresh` after enroll and delete -
  never a DB query per request); `AuthedDevice` now carries only `DeviceRef { id }`. A bad or missing token counts
  against the client's failure bucket (`limits`, key `net::limit_key`: 30 per 10 min, then 429 for 10 min) and a
  throttled `device_auth_failed`; a valid token never touches it: its own bucket (600, 2/s), then an in-flight slot
  (`route_class`: APK/music file downloads 4, others 8, `policy`/`status`/`command-result`/`command-receipt` and the SSE stream always
  admitted - the stream is bounded by its cap of 2, QA 22 Low 3),
  held until the response body ends (`limits::hold_until_done`). Maps capped at 10k keys. Last access per phone
  (when, tailnet/loopback/outside, the last 5 outside IPs) in memory, About This Phone's "Network" row (`Via::label`, the IPs behind its ⓘ).
  `CommandStreams`: 2 live streams per phone (a third closes the oldest), `close_device` on delete and re-enroll.
  Warnings: a wide bind with only loopback trusted (startup), an untrusted peer sending XFF (logged once,
  `Limits::exposure_warning` for the Connection page).
- **Enrollment** (S3, `src/enrollment.rs`, migration `0052_enrollment_codes.sql`): one live code per phone, stored
  only as SHA-256 of the normalised code (upper-case, no spaces/dashes) in `devices.enrollment_code_hash` with
  `enrollment_code_kind` - `qr` (26 chars base32, 30 min, only in the setup QR) or `typed` (8 chars of
  `TYPED_ALPHABET`, 15 min, shown as ABCD-EFGH); the plaintext column is cleared and never written (open codes died
  with the migration). A new device has no code; "New Setup Code" (`POST /devices/{id}/regenerate-code`) renders
  `enroll_code.html` once (`no-store`), Connect (`/devices/{id}/provision`) makes a QR code. `enroll`: not code-shaped -> 401;
  typed-shaped -> 429 while paused or the client's failure bucket is full, 401 uncounted with no typed code live, a
  miss counts toward the bucket and `Enrollment::typed_failed` (while a typed code is live: 10 an hour from one client
  pause that client's typed codes until the hour ends, `client_paused_until`; 60 an hour server-wide, the backstop,
  pause everyone's: `enroll_typed_paused`, the summary's Connect This Phone, Connect and the code
  page say so and offer the QR); QR-shaped always
  checked. Enrolment: fair slots per client (2026-11-25) - a client holds at most 2 enrollments at once
  (`Enrollment::enter_client`), its body read within 5 s, and only a body that has arrived takes one of the 8 code checks
  (`Enrollment::gate`), so slow bodies hold none. Use = one `UPDATE ... WHERE
  enrollment_code_hash = ? AND not expired RETURNING`; then the token index, streams, `device_enrolled` (with IP).
  Failures: throttled `enroll_failed`. Advanced › Connection (`/devices/{id}/advanced#connection`, the device page's
  "Access" card until design 31 step 3; a phone not set up has the summary's Connect This Phone group instead): the live
  code's kind and local expiry, New Setup Code (re-enroll: disconnects the enrolled phone), Set Up with QR Code,
  Disconnect Phone… (a `<details>` confirm with the required box; `POST /devices/{id}/revoke`; `token_hash = NULL`,
  index, streams closed, `access_revoked`; back to `/devices/{id}/advanced?notice=…#connection`, the flash in the group; the revoked state is a quiet line in the group, no Attention row, 2026-11-18).
- **Admin auth** (S4, `src/admin_auth.rs`, migration `0053_admin_auth.sql`; no step-up, user decision U2): argon2
  (verify and change) runs in `spawn_blocking` behind `AppState.passwords` (`PasswordGate`: 1 running, 4 queued, else
  429), an unknown username verifies a dummy hash. Wrong passwords never lock the account (only the per-IP ban, now
  keyed by `net::limit_key`; unban is `POST /security/unban` with an `ip` field since a key can be a /56). TOTP:
  `check_totp` accepts a step within +-1 that is later than `admin_users.totp_last_step` (stored in the same UPDATE;
  setup too); `take_totp_attempt` (one conditional `UPDATE ... RETURNING`, taken *before* the code is checked, so parallel
  requests can't slip past it - QA 22 H2; locked = no code checked): 5 attempts lock 15 min, each further lock doubles
  (`lock_count`) up to 24 h, a lock running out resets nothing, only a complete login does (`reset_after_login`); a correct password on a locked
  account says so (`login_locked` event). The pending state (`pending_admin_id` + `pending_at`) lasts 5 min. After a
  complete login with earlier failures the session carries a banner (`login_warning`, a short orange row on Devices
  and the full sentence on Account, `POST /account/dismiss-warning`, back to the page it was on); a signed-in session
  also sees wrong codes entered since its sign-in and the lock (`auth::live_warning`, from the `AdminUser` row - QA 22
  Low 9), and a password change lifts the counter and the lock. Sessions: `cycle_id()` after each step; the
  session stores `session_epoch`, and a password change, a 2FA reset (asks for the current password - user
  decision on QA 22 M5; other sessions) and `POST
  /account/sign-out-everywhere` (all) bump it (`load_active_admin` compares); cookie `__Host-handy` (Secure, Path=/,
  HttpOnly, Strict) or `handy` with `INSECURE_COOKIES` (`security::session_layer`); `SESSION_INACTIVITY_DAYS`
  (`NetConfig`, default 30), and since 0.55.0 (security review L6) `SESSION_MAX_DAYS` (default 90, 1-3650): the sign-in's
  time (`admin_auth::SIGNED_IN_AT_KEY`, set at the sign-in's last step) ends the session that long after, however
  often it is used (`load_active_admin`, `SignInWhy::TooOld`); a session without the time is past it
  (`admin_auth::a_session_ends_after_its_absolute_lifetime`). `kid_phone_server reset-2fa <user>` (`main::run_command`) clears TOTP, lock and counter,
  bumps the epoch and replaces the password with a new one in `data/initial-admin-password-<id>` (QA 22 M4; one file per
  account since design 62, which also restores a removed account and clears a one-time password's expiry). `admin_headers`: HSTS, nosniff, Referrer-Policy, X-Frame-Options, COOP, Permissions-Policy,
  CSP (`ADMIN_CSP`; phase 2 since 0.55.0, design 22 S7 and security review L5: `script-src 'self'`, no
  `'unsafe-inline'` - the last inline handler, the rule editor's Type, is `static/rule-kind.js`;
  `tests::admin_auth::no_template_has_inline_script` fails on an inline `<script>`, an `on*=` attribute or a
  `javascript:` link in any template, partials too; inline styles stay allowed); HTML `private, no-cache`, `no_store_path` (locations
  JSON, backups, provision, the code page, provisioning settings, account, auth; since design 35 the inbox) `no-store`. `csrf_guard` (unsafe
  methods, not `/api/devices/`, not `/notifications/receipt` - the push receipt's token is its proof): `Sec-Fetch-Site` same-origin/none, else `Origin` host[:port] = `Host` (or
  `X-Forwarded-Host` from a trusted peer), neither header passes; refused = 403 + throttled `csrf_refused`.
  Provisioning: `GET /devices/{id}/provision` (Connect) is the form only, `POST` makes the QR (Wi-Fi password never in a URL);
  the Tailscale key is write-only (`settings::key_hint`, empty keeps, `clear_tailscale_auth_key` removes). The QR's
  server address (Phone Setup's field and `.env`'s `PHONE_SERVER_URL`, one rule, `config::check_server_url`; since the
  launcher's security review S-M1 and the user's decision of 2026-11-04 the same rule as the phone's, which replaced
  L8's four classes of 2026-10-26): `https://` and a host - fine, silent; `http://` to a Tailscale IP literal
  (100.64.0.0/10, `fd7a:115c:a1e0::/48`; `ServerUrl::TailnetHttp`) - saved and put in the QR, with "The phones will
  use plain http to <host>, only through their own tailnet connection. ... Prefer an https:// name from tailscale serve, like
  https://vibb.your-tailnet.ts.net." under the field and on the Connect page (`.env`'s: a log line); any other `http://` (a LAN or loopback
  address, a `*.ts.net` or other name - nothing is looked up) - the form refuses it (400, `url_plain_http` under the
  field, nothing saved), `.env`'s is ignored with a log line; a bad shape (userinfo, query, fragment, `%`, `\`, a
  numeric last label, another scheme) - `url_shape`. The grammar and the rows are shared with the launcher
  (`contracts/core/server_url_vectors.json`, which the launcher runs too;
  `config::tests::the_server_url_vectors` runs every row). A saved one the rule refuses (saved
  before it) is never put in a QR (`provisioning::server_url`) and Phone Setup says so under the field, with how to
  fix the phones already set up with it - they stop reaching the server once Vibb One is updated (QA L-e;
  `provisioning::the_server_address_is_judged_on_save_and_shown`).
  The setup QR's preflight (design 86, `launcher_check.rs`): the server downloads the APK `LAUNCHER_APK_URL` names
  (the catalog's redirect rule, size cap and stall timeout, `tracked_apps::stream_to_file`, into
  `data/launcher-check.<random>.apk`, deleted once read; a crash's leftover is removed at start), reads it
  (`apk::read_identity`, which reads `android:versionName` too) and judges it: `Works`, `Older` (a newer
  `launcher-v*` versionCode in the launcher row's stored release or its GitHub repo's list, **prereleases included**,
  `install_now::launcher_tag_version_code`), `WrongSigner` (no v2/v3 signer, or not the checksum - the checksum's
  URL-safe base64 and apk.rs's hex are both decoded to the 32 bytes, `checksum_matches`), `WrongPackage`, `NotAnApk`,
  `Unreachable`, `TimedOut` (past the catalog's 30-minute `DOWNLOAD_TOTAL_TIMEOUT`; a page with no ZIP header is
  `NotAnApk`, `tracked_apps::NOT_A_ZIP`). In memory (`AppState.launcher_check`, keyed by the address and the checksum;
  an hour, 5 minutes after `Unreachable`/`TimedOut`; `running` cleared by a drop guard, so a panic never leaves
  Checking), started at boot after the leftover sweep, before any listener and by a page that finds it due, never awaited by a page. Phone Setup and the
  Connect page show it in `partials/launcher_check.html` (`#launcher`, Check Again: `POST
  /settings/provisioning/launcher-check`, waits up to 10 s, back to `#launcher`); the Connect page makes no QR and no
  code while it checks or for a refusing verdict (`launcher_blocks`), and shows the QR with the warning for `Older`.
  A page a GET drew reloads itself while it checks (`auto-reload.js`); one a POST drew shows Check Again instead. Tests: `launcher_check::tests` (a fake GitHub on
  loopback serving `testdata/apk/`), `provisioning::the_launcher_check_decides_the_qr`,
  `check_again_comes_back_to_the_row`; `TestApp` sets `Works` for its own config, so no test downloads anything.
  Design 140 §6 (Q1 (a)): `NeedsServer { version, server }` (after `WrongPackage`/`WrongSigner`/`TooOld`) when the
  APK's `assets/vibb/min_server` names a newer server than this one (`catalog_holds::needs_server`, `Known.own_server`;
  no readable value from `LAUNCHER_MIN_SERVER_FIRST_CODE` on is `NotAnApk`): orange (`needs_server`), "No QR code
  until the server is updated.", the fix behind the (i); `Line::blocks_qr`. A result older than 5 minutes
  (`FRESH_FOR`) is compared before Phone Setup or the Connect page shows it (`refresh_if_moved`, awaited, at most 5 s)
  with the release GitHub serves as `releases/latest` (`GET /repos/{repo}/releases/latest`, at most once per 5
  minutes) for a `github.com/<owner>/<repo>/releases/latest/...` address: another version forgets the result, so the
  page reads Checking and makes no QR until the APK the address now serves is checked; a failed read keeps it. Tests:
  `launcher_check::tests::a_launcher_that_needs_a_newer_server_makes_no_qr`, `a_moved_latest_release_is_checked_again`.
  For a launcher a phone would take the row adds the Android it needs, from the APK's `<uses-sdk minSdkVersion>`
  (`apk::ApkIdentity::min_sdk`, `launcher_check::android_release`). The QR also carries
  `PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED: true` (AOSP's default false disables the phone's own apps with a
  launcher icon at QR setup; adb setup disables none), and the Connect form refuses a raw 64-hex Wi-Fi key (AOSP
  quotes the password, so the key would be read as a passphrase).
  `security_events` pruned after 180 days, a phone's own lines sooner (`retention::prune`, `retention-and-crashes.md`). The TOTP secret stays in the DB (QA b, DEPLOY.md).
- **Docker and startup** (D1, `src/startup.rs`, `Dockerfile`, `deploy/image-smoke.sh`): `DEPLOY_KIND` (`NetConfig`,
  systemd default, the image sets docker). Startup for every kind: `check_data_writable` ("data/ is not writable by
  uid N", exit 1); `apply_restore_request` (every restore: `data/restore_request`
  written by `backups::restore_in_container`, which exits 3 a second later for the restart policy, or on a systemd
  install by the owner over SSH before `systemctl restart` - DEPLOY.md, "Backups"; startup deletes the marker
  first, checks the name/zip/`kidphone.db` (at most `RESTORE_MAX_BYTES`, 1 GiB), copies the DB +
  wal/shm to `backups/prerestore-<ts>/` (`PRERESTORE_KEEP` = 3, the new one always kept), swaps, and `undo_restore` puts it back if `try_connect_db` fails;
  `backup_restored` event); `try_connect_db` = `connect_db` without the panic, taking
  `<db dir>/backups/pre-migrate-<from>-<to>.db` (`VACUUM INTO`, 3 kept, a failure stops the start) when migrations
  are pending on an existing DB (`MIGRATOR` static); `bootstrap_admin` takes `ADMIN_PASSWORD`, else
  `ADMIN_PASSWORD_FILE`, else generates `data/initial-admin-password` (0600; the log names the file; deleted by the
  first account's forced password change); `ADMIN_USERNAME` (only read while `admin_users` is empty) is trimmed and must
  be `security::valid_username`, else the start stops with the reason (design 62 §2). Logging defaults to `info` without `RUST_LOG` (tracing-subscriber's own default was
  errors only, so the startup lines never reached the journal). Subcommands (`main::run_command`): `healthcheck`
  (`/healthz` on `BIND_ADDR`, 0.0.0.0 -> 127.0.0.1, :: -> ::1, 3 s), `selftest-tls` (api.github.com through
  reqwest/rustls, any status passes), `reset-2fa <user>`. **The server never acts on its host**, in Docker or on a
  systemd install (the user, 2026-11-04): the root-helper routes (`/update/*`, `/system/*`, `/backups/format-drive`),
  the live mirror, the app-update scheduler and the external drive are gone, and Software Updates (`updates::page`,
  pure) shows versions only - in docker "Version X is out" with Watchtower (automatic, unchecked) or `./update-image.sh X.Y.Z`
  (the host script that checks the image's attestation before it pulls it by digest; privacy review 2026-11-17 H1,
  both supported by the user's choice; since 2026-11-19 also `--auto` on the host's `deploy/handy-update.timer`, the
  newest stable release only after its attestation verifies, never from `latest`, never back - DEPLOY.md "Automatic,
  verified updates", the page doesn't name it yet) behind its ⓘ, on a systemd install the `update.sh`
  command. Backups' Restore… restarts the container in docker and shows the SSH command on a systemd install.
  Image: distroless static nonroot (uid 65532) pinned by digest, a busybox stage seeds `data/` and `data/keys/`
  (0700) owned by 65532, `BIND_ADDR=127.0.0.1:3100`, `HEALTHCHECK` = `healthcheck`. CI `server-image` (only when the
  Dockerfile, `.dockerignore`, the smoke script or the workflow change) and the release's `server-release-image`
  (a matrix, each architecture natively on its own runner - `ubuntu-24.04`, `ubuntu-24.04-arm`, no QEMU since
  2026-10-24: push by digest and smoke; then `server-release-image-merge` joins the two digests and tags `X.Y.Z`, and
  `latest` only when X.Y.Z is the highest `server-v*` tag, provenance attestation, release published last; `workflow_dispatch` = dry run, on a tag ref too:
  `RELEASE` needs a push event) run `deploy/image-smoke.sh`.
- Tests: `src/tests/docker.rs` (the pre-migration backup once and 3 kept, from a real older DB; the restore marker
  with a good zip, bad names, a zip without a DB, and a DB that won't open put back; the healthcheck; the Docker
  Updates page on both kinds; no route asks the host for anything and the old host files go at the start), `startup::tests`.
- Tests: `src/tests/admin_auth.rs` (the lock and its doubling, the banner, no password lock, a code works once,
  pending expiry, the epoch on password change/2FA reset/sign out everywhere, `reset-2fa`, 20 parallel logins while
  an SSE keepalive keeps its 1 s beat, CSRF, headers and cache rules, the cookie, the write-only key, pruning, IPv6
  bans by /56), `admin_auth::tests`. `TestApp::next_totp_code` picks a step not used yet; `admin_cookie` uses it.
  `src/tests/enrollment.rs` (QR once, no plaintext stored, a race of 8 gives one token, expiry, typed
  failures without a live typed code count for nothing, the pause with QR codes still enrolling after 200 junk QR
  codes, the shared failure bucket, New code once and replacing, revoke, the setup QR's kind), `enrollment::tests`.
  `src/tests/edge.rs` (a valid token behind a full failure bucket, IPv6 /64, throttled events; policy and
  command-result past full slots; a stream holds its slot; a third stream closes the first, delete ends the rest and
  the token; re-enroll retires the old token; 413s and headers on both listeners; last access on the page),
  `limits::tests`. `src/tests/listeners.rs` (no `"/api/devices` literal in `main.rs`; the device router 404s every admin path,
  sets no cookie and answers every route it reads from `device_routes.rs`; `ADMIN_DEVICE_API=off`; the gate matrix
  and its throttled event; `/healthz` past every guard; shutdown ends streams on both listeners), `net::tests`,
  `gate::tests`, `streams::tests`.

## Parent accounts (design 62 steps 1-2, `docs/design/62-parent-accounts.md`)

- **Several equal accounts in one family** (migration `0087_parent_accounts.sql`): `admin_users.display_name` (NULL
  reads as the username, `AdminUser::name`), `invited_by`, `invite_expires_at` (a one-time password's onboarding ends
  then; written in SQL, `datetime('now', '+72 hours')`), `removed_at` (a soft remove: the row and its username stay,
  `password_hash = '!removed'`, no 2FA). **Ready** = not removed, own password set, 2FA on (`AdminUser::ready`).
  Since design 74 step 1 that is **the one readiness predicate**: `AdminUser::ready` (also no `invite_expires_at`) and
  its SQL twin `ready_sql!()` (`models.rs`), used by the actor condition (`parents::actor_ok!`, `passkeys::add`/
  `remove`), Remove's "another ready parent", the passkey sign-in and `/api/session`; step 2 added its passkey-only
  arm: "(2FA on and not passkey-only) or (passkey-only and at least one passkey)". `AdminUser::passkey_count` is no
  column: every query that reads an `AdminUser` starts with `admin_select!()`, which counts it.
- **Usernames** `security::valid_username` (`[a-z0-9._-]{1,32}`): Add lowercases and trims; `ADMIN_USERNAME` is only
  trimmed (sign-in is an exact match) and refused at the first start when invalid (`bootstrap_username`); existing
  installs are untouched. Add refuses a name whose `lower(username)` is taken, removed ones included. **Display
  names** `security::display_name`: trimmed, 1-32 characters, no control, line-break or Unicode format (Cf)
  character, so a "by" line can't be spoofed. The TOTP label replaces `:` with `_` (it panicked the setup before).
- **Sessions:** `load_active_admin` reads only rows with `removed_at IS NULL` and an unexpired `invite_expires_at`;
  `login` and `verify_2fa` read `removed_at IS NULL` (a removed name takes the dummy hash, the same message). A right
  password past the expiry says "This invitation has expired - ask for a new one." (`login_expired`); a password-only
  sign-in of an account that must change its password logs `login_success` with "one-time password".
- **The five self-service writes** (the forced change, `update_account_password`, `reset_totp`, `setup_2fa_form`,
  `setup_2fa_verify`) carry `AND session_epoch = ? AND removed_at IS NULL`; no row = signed out. The forced change
  (`admin_auth::change_first_password`) also compares the hash it verified, so of two sessions on one one-time
  password the first wins; `setup_2fa_form` writes a secret only onto an account without one (`COALESCE`). The
  2FA setup (GET and POST) sends an account that must still change its password to `/auth/change-password` first,
  and `invite_expires_at` is cleared only by the write that makes the account ready (`setup_2fa_verify` when the
  password is changed, `change_first_password` when 2FA is on; qa-62-step12-code P62-1). A request held past a
  Reset or a removal writes nothing.
- **Files:** `reset-2fa <user>` writes `data/initial-admin-password-<id>`, clears `invite_expires_at` and restores a
  removed account (`parent_restored`) - also past Add's cap of 8, which its line then says (P62-3: the shell must stay
  the way back); the forced change deletes its own `-<id>` file, and `initial-admin-password` only for the first
  account (`invited_by IS NULL`).
- **Account's Name and Parents groups** (`handlers::parents`, the statements in `src/parents.rs`): your display name
  (`POST /account/name`, PRG `#name`, `display_name_changed`); the Parents rows (every account not removed: "You",
  "Signed in 14:02 · from …", "Waiting · until Sun 20:51" plus the one-time password's sign-in, "One-time password
  expired", "Waiting for sign-in"); **Add Parent…** (`POST /account/parents`: `new_username` with
  `autocomplete="off"`, the name, a hidden own-username field and your password; the one-time password's hash comes
  from the same gated `PasswordGate::change` job as the password check, then `record_reauth`; a wrong one logs
  `parent_change_refused` "add"; the `INSERT` carries the actor condition, the cap of 8 and the taken check); the
  answer is the page itself (no-store, `data-post-answer`) with the password in `.secret-once` blocks, a Copy button
  and `static/reveal.js` (a reload is a GET of `/account/parents`, it is removed when the page is left, the CSS hides
  it after 5 minutes and reveal.js removes it then too, so Copy ends with it - P62-4); `parent_added` "pappa (Pappa)".
  **Reset…** ("New One-Time Password…" on a not-ready row; `POST /account/parents/{id}/reset`, step 3): your password
  and the new one-time password's hash in one gated job, `parents::reset_parent` (§4.3's statement, never yourself, the
  target's push subscriptions in the same transaction, the name from its `RETURNING`), `parent_reset` (logged
  before the answer renders), the target's Spotify login in progress dropped, the answer shown as Add's ("New one-time
  password for Pappa"), its reload the GET of the same path. **Remove…** ("Withdraw…" on a not-ready row) is the soft Remove
  (`POST /account/parents/{id}/remove`, `admin_auth::reauth`, the guarded `UPDATE` + its push subscriptions in one
  `BEGIN IMMEDIATE` transaction with its prefs and reads, `parent_removed`, its Spotify login in progress dropped
  (`spotify::Accounts::forget_pending`), PRG `/account?parents=removed#parents`); the only ready account can't remove
  itself, and your own row has no action (the route still answers yourself by the same guard, then `/login`). The
  Backups restore confirm says "Parent accounts and passkeys come back as they were in this backup." (design 74,
  `backups.restore.accounts`).
- **"By <name>"** (step 4): `device_commands.requested_by` (0087) is set by Locate's commands, Unlock/Lock again/Allow
  these apps (`window_relock`), Install Now and the Child PIN's queue rule after a parent's save (`kid_lock::
  queue_pin_command(.., Some(admin))`; a status report's queue passes `None`). Locate's Requests and the summary's
  Activity add "· Pappa" (`parents::Names::requester`) once the family has more than one account (removed ones count,
  their names stay); never in the policy (`pending_command` is still `{id, command, requested_at}`). Lifts show the
  creator's display name (`Names::of_username`), the security log "Mamma (mamma) · 10.0.0.3" (`Names::logged`). `GET /account/parents/{id}/reset` serves Account for step 3's Reset answer. Every refusal
  renders Account (400) with its form open and the reason under the field, at `#parents`.
- Tests: `src/tests/parents.rs`, `admin_auth::reset_2fa_from_the_command_line_clears_the_lock_and_the_totp`,
  `jstest/reveal.test.js`.

## Passkeys (design 74 step 1, `docs/design/74-passkeys.md`)

- **The verifier** `src/webauthn.rs` (D5.1, no new crate: `ring`, `sha2`, `base64`, `serde_json`): a bounded CBOR
  reader (definite lengths, at most 4 containers deep, major types 0-5, no duplicate map key, no trailing bytes; a
  length past the input is refused before anything is allocated), COSE keys ES256 (the point checked on P-256 by an
  ECDH agreement against a throwaway key - ring has no other public check), EdDSA and RS256 (2048-4096 bit modulus, no leading zero, an odd exponent 3..2^33-1 - what ring verifies),
  alg/kty/crv agreeing and the alg one of the three asked for; `Registration::verify` (type, the origin exactly one of
  the request's and its host under the RP ID, `crossOrigin` false, `fmt`/`attStmt` present and ignored, rpIdHash, UP
  and UV, BS without BE refused, the attested data in order with the extensions map after it when ED is set and
  nothing left over - `true`/`false` read there -, the authData id = `rawId` = `id`, 16-512 bytes so every assertion fits `/auth/passkey`'s 4 KiB) and `Assertion::verify` (the same plus AT
  refused, BE equal to the stored one, the signature over `authenticatorData || sha256(clientDataJSON)`, the counter
  rule: a stored non-zero counter needs a higher one, a 0 included). `webauthn::Refused` is one code per rule, the log's facts. Tests: `webauthn::tests` (every refusal; an RS256
  vector made once with a throwaway key by `scripts/webauthn-rs256-vector.py`, public data only, in
  `testdata/webauthn/rs256.json`), the fake authenticator `webauthn::fake` (ring keys signing real authData).
- **RP ID and origins** (D4.1, D4.2, `webauthn::PasskeyConfig`, `AppState.passkeys`): the RP ID is the request's host
  (`Host`, or `X-Forwarded-Host` from a trusted peer - the host `csrf_guard` compares), lowercased, the port and one
  trailing dot dropped; an IP or a name that isn't a DNS name with a dot (or `localhost`) gets no passkey UI.
  `PASSKEY_RP_ID` (checked at start: lower case, a DNS name with a dot or localhost, not an IP, not one of a short list
  of public suffixes; a bad value refuses to start) sets one RP ID: at its own host the origin is `https://<rp_id>`
  (+ its port when not 443); **every other host under it must be in `PASSKEY_ORIGINS`** (an unlisted one gets no
  passkey UI) - no origin is ever built from another Host, so a client that forges Host can't make a sibling's origin
  "this request's" (qa-passkeys-1 A-M1). Without `PASSKEY_RP_ID` the origin is `https://` + the host, which is also the
  RP ID (a forged one can't match a stored `rp_id`). `http://localhost[:port]` only with `INSECURE_COOKIES`;
  `PASSKEY_ORIGINS` (each an https origin under `PASSKEY_RP_ID`, which it requires, no default port) also lets a
  proxy's other host name (not an IP) offer the RP ID - only the list passes there. Each passkey keeps its `rp_id`
  and an assertion is checked against it: a forged Host only proposes an RP ID. `passkeys::Ceremony` (an extractor)
  is a request's RP ID, origins, route, client and the User-Agent's device name (the add form's prefilled Name).
- **Challenges** (D1.7, `passkeys::Challenges`): in memory (a `Mutex<HashMap>`, 5 minutes, swept on insert, at most 8
  per session - a ninth drops the session's oldest; two pools: sign-in challenges at most 500, the oldest dropped, at
  most 3 live per client key; signed-in ones at most 500, refused past it - signed-out traffic can never refuse them), 32 random bytes bound to the kind
  (`register`/`login`/`reauth`), the session id, the account and its epoch (none for `login`), the RP ID and the route
  that consumes it; `take` removes the entry under the lock and answers it only when all match (a mismatch spends it
  too). A restart drops them. A signed-out options call without a session saves one first (10 minutes, `cycle_id`
  and the usual lifetime at the sign-in).
- **Storage** (migration `0116_passkeys.sql`): `admin_passkeys` (credential id unique, the COSE key, alg, rp_id, the
  name - `security::display_name`'s rule, empty is "Passkey" -, sign_count, backup_eligible fixed at registration,
  backed_up updated per use, transports, created/last used and from where) and `admin_users.webauthn_user_id` (16
  random bytes made at the first add, never the row id or the username; a UNIQUE index). Up to 10 per parent (the cap
  and the actor condition in the `INSERT`). The counter store is one `UPDATE ... WHERE id = ? AND ((sign_count = 0 AND
  ?1 = 0) OR sign_count < ?1)`: no row is a refusal, so two uses of one counter value can't both pass; a stored
  non-zero counter and a new one not higher (0 included) = `passkey_cloned`.
- **Routes** (`handlers::passkeys`, `static/passkey.js`): `POST /auth/passkey/options` (signed out, through
  `csrf_guard`; a session's first call writes a hidden `passkey_started` row the ban counts, its id kept in the
  pre-session (`passkeys::PRE_SIGN_IN_KEY`); a later call of that session gets its live challenge back, uncounted; the
  row goes at the next `POST /auth/passkey` or `POST /login` of that session (`passkeys::end_sign_in_attempt`), so a
  wrong password costs one as before passkeys; hidden from the Security Log, pruned after a day; the ban's words count
  failures and started passkey sign-ins apart (`security.detail.ban.failed_and_started`); a banned key gets 429) and `POST /auth/passkey` (form `assertion`, 4 KiB): the
  user handle is required and finds the account, which must be ready; the credential must be that account's; success
  is `verify_2fa`'s completion (counters reset, `login_success` "passkey · <name>", `cycle_id`, the session's account,
  epoch and sign-in time; a failed `cycle_id` refuses it), no TOTP page, a running TOTP lock and its doubling kept
(`admin_auth::reset_after_passkey`); any refusal is one red line, `passkey_refused` with the code, counted in the
  ban. `POST /account/passkeys/reauth-options` (form `route`, one of `passkeys::reauth_route`'s): a `reauth`
  challenge with `allowCredentials` = this parent's passkeys at this RP ID. `POST /account/passkeys/options` (the
  name and the re-auth; JSON creation options: ES256/EdDSA/RS256, resident key and UV required, attestation none,
  excludeCredentials) and `POST /account/passkeys` (form `credential`, 8 KiB; PRG
  `/account?done=passkey_added#passkey-<id>`, `passkey_added`, and `parent_events::Kind::PasskeyAdded` - no phone, no
  switch: pushed to every parent and in every inbox). `POST /account/passkeys/{id}/remove` (the re-auth; the row and
  the epoch in one transaction, this session keeps it, every push subscription goes; PRG
  `/account?done=passkey_removed#passkeys`). JSON refusals are `{error, field}` or `{signed_out: true}`.
- **The re-auth by passkey** (D1.6): `admin_auth::Proof` (the password, or a non-empty `assertion`), taken by
  `admin_auth::reauth` and `reauth_and_hash` (the forms that also hash a new secret: the password change, Add Parent's
  and Reset's one-time password - with a passkey the hash is a separate gated `PasswordGate::hash`). The credential must
  be the signed-in parent's, a user handle when sent must be the account's; a bad one is logged `passkey_refused`
  ("Confirming it's you" + the code) and counts in `reauth_wrong` like a wrong password; a wrong password at a passkey's
  add or removal is `passkey_change_refused`. Add Passkey's form names its re-auth route
  (`data-reauth-route="/account/passkeys/options"`, which takes it). Every re-auth form - Show
  Child PIN, the password change, Reset Two-Factor Login, Add Parent, Withdraw/Remove, Reset…, a passkey's add and
  removal - includes `partials/reauth_passkey.html` ("Confirm with passkey" + "or", shown by `passkey.js` only when
  the parent has a passkey for this host and the browser supports them); the password change and the 2FA reset list
  the passkeys that still work (`partials/passkeys_still_work.html`).
- **Erase Phone and Remove Phone ask for re-auth** (2026-12-01), as Show Child PIN and a backup's Download, Restore
  and Upload do: `admin_auth::Who` (the account, session and `Ceremony`) and `admin_auth::confirm` (over `reauth`;
  three wrong in a row end the sessions), both routes in `passkeys::reauth_route`. Erase (`locate::wipe`) checks the
  typed name first, then the re-auth (a refused re-auth keeps the matched name in its field); Remove
  (`devices::delete_device`, the form's action now `#remove`) the re-auth alone. A refusal renders the page (400) with
  the confirm open and the reason under the field; an unknown phone is a 404 before any password. Done:
  `device_wipe_queued` / `device_removed` (the parent and the phone's name; Remove's line stays,
  `security::delete_phone_lines` takes only the phone's own) and `parent_events::Kind::EraseSent` / `PhoneRemoved`
  (no switch: pushed to every parent - the one who acted too, as `backup_restored` - and in every inbox; Remove's has
  no phone id). Only the Remove whose `DELETE` took the row logs and tells (two at once: the second is a 404); a
  failed `DELETE` is a 500 before any cleanup.
- **The ways back delete passkeys** (D1.3b): `parents::reset_parent` and `remove_parent` in their transaction,
  `reset-2fa <user>` (and its alias `reset-sign-in <user>`, `main::is_reset_command`) in one with its `UPDATE`; Reset's
  and Remove's confirms (a waiting row's New One-Time Password… and Withdraw… too) say "Pappa's passkeys are removed
  too." on a row with any; the Parents rows add "· 2 passkeys" on a ready account with any.
- **Pages**: Account's Passkeys group between Two-Factor Login and Sessions (`#passkeys`; a row per passkey, its
  summary the Remove confirm `#passkey-<id>`; Add Passkey… `#add-passkey`, hidden until `passkey.js`; "Passkeys
  don't work at this address" at an IP; `[data-passkey-unsupported]` says "need https" / "this browser can't"; the
  footer names the RP ID); the sign-in page's "Sign In with Passkey" under an "or" divider (shown whenever the browser
  supports passkeys at a host with an RP ID, D4.3; the username field `autocomplete="username webauthn"` and a
  conditional get where available). The sign-in page itself stays English until slice 3e, so its passkey words follow
  the request's language meanwhile.

## Passkey only (design 74 step 2, `docs/design/74-passkeys.md` §2, §6.1, §6.4)

- **Storage** (migration `0118_passkey_only.sql`; 0117 is the CalDAV write-back's, built at the same time):
  `admin_users.passkey_only`. While it is 1 the account has `password_hash = '!passkey'` (no argon2 string matches it),
  no TOTP, and at least one passkey (D2.3).
- **The switch** (`POST /account/passkey-only`, `handlers::passkeys::passkey_only_on`, Account's `#passkey-only`): only a
  passkey confirms it (a `reauth` challenge bound to the route; a password or an empty assertion is refused, a bad one
  counts in `reauth_wrong`), then `passkeys::switch_on`'s one `UPDATE` - the password and the TOTP (and its lock) go,
  `session_epoch + 1` with this session keeping it, every push subscription goes (but this browser's, since
  2026-11-04: notifications.md, "Push never lost silently") - for this session's epoch, an account
  not removed and ready, **with at least one passkey counted in the statement**. `passkey_only_on`, PRG
  `/account?done=passkey_only_on#passkey-only`. The confirm says what it does and the way back; with one passkey "We
  recommend two passkeys…" (+ "…, or else the server's command line is the way back" with no other ready parent,
  `passkeys::another_ready_parent`, read for the words only); with no passkey the row is disabled ("Add a passkey
  first."), with none for this host it says so. On, the row is a link to the switch-off page.
- **While on**: `/auth/setup-2fa`, `/auth/change-password` (GET and POST), `/account/password` and `/account/reset-2fa`
  answer `/account#passkey-only` and write nothing (their `UPDATE`s also carry `passkey_only = 0`);
  `require_full_auth` never sends the account to the TOTP setup; Account's Password and Two-Factor groups are one
  ("Password and code: Off", "Turn the Password On Again…", the shell's line); every re-auth field takes only the
  passkey (`partials/reauth_passkey.html`: no "or", the password field and the form's own submit hidden, the reason
  where the passkey can't be used here; `[data-passkey-only]` on its button makes the form's submit - Enter in a field
  included - start the passkey). A password sent anyway is `admin_auth::Reauth::NeedsPasskey` in `reauth` and
  `reauth_and_hash`: nothing checked, nothing counted, "Confirm with a passkey. Nothing was changed." under the field
  (qa-passkeys-2 M1). `/login` with a passkey-only name verifies `PasswordGate`'s dummy hash
  (`handlers::auth::login_hash`, the unknown name's path) and says the usual refusal; its `login_failed` row says
  "Passkey only: no password" (written in the same `INSERT`, before argon2). The Parents rows add "· Passkey Only".
- **The last passkey** stays: `passkeys::remove`'s `DELETE` refuses a passkey-only account's last one in its own
  condition (`Removed::Last`, "Turn the password on first…", 400 under the row); the row's confirm has no form then,
  and the footer says so. Going down to one with no other ready parent, the confirm says the shell is the way back;
  removing the only passkey for one address while others are elsewhere says signing in there stops (`Shown::
  last_for_host`, qa-passkeys-2 L1). The switch's confirm names the addresses its passkeys are for (sessions keep no
  host, so the passkeys are the signal - qa-passkeys-2 L2); the shell's line says "Passkey Only for <user> is turned
  off" (L3).
- **The ways back** (D2.4): another parent's Reset… (`parents::reset_parent`), a soft Remove and `reset-2fa`/
  `reset-sign-in` set `passkey_only = 0` in their statement (and delete the passkeys, step 1). None needs the password.
- **The switch-off page** `GET`/`POST /account/password-sign-in` (`templates/password_sign_in.html`, only while on, else
  `/account#password`): a new password twice and a TOTP QR (its secret in the session until the write, so a reload
  shows the same one) with its code, confirmed by a passkey. The fields are checked first (the code read only,
  `admin_auth::totp_step`), the passkey last (a typo doesn't spend its challenge), the hash behind the gate, then
  `passkeys::switch_off`'s one `UPDATE` (password, TOTP secret, on, the code's step as `totp_last_step`) - the account
  is never in between. The passkeys stay; no session ends. `passkey_only_off`, PRG `/account?done=password_on#password`.
- **The sign-in page without passwords** (§6.4, `handlers::auth::LoginView`): when at least one parent is passkey-only,
  every parent not removed is, and no one-time password is pending (an expired one isn't), `/login` shows only a
  filled "Sign In with Passkey" (`[data-passkey-only]`: no username, no password, no "or", no autofill get, nothing on
  its own); a browser without passkeys reads "This browser can't use passkeys. Open the page in Safari or Chrome."; a
  refused passkey's line doesn't mention a password. `POST /login` still answers the usual refusal.
- **From step 1's revision checks**: the ban and the sign-in pool's per-client cap count by the IPv6 /56
  (`net::limit_key`); a full sign-in pool drops the oldest challenge of the crowd holding the most (`net::crowd_key`,
  IPv4 /24, IPv6 /48), so a flood from one range evicts its own and a parent's one challenge stays unless 500
  neighbourhoods ask at once (qa-passkeys-1 A-R1). A session's live sign-in challenge is handed out again only while
  younger than 4 minutes (`passkeys::LIVE_REUSE`), with the time it has left as its options' `timeout`; `passkey.js`
  restarts the autofill's get with fresh options 30 s before that time ends (4.5 minutes after a fetch at most; a
  timer, `visibilitychange`, `pageshow`; B-RN2, qa-passkeys-2 limiter L1) and the button fetches anew under a minute
  left. A session's open `passkey_started` rows are a list (`PRE_SIGN_IN_KEY`, at most 4): a new options call deletes
  those past that age (their ceremony is over), a younger one whose challenge was evicted keeps counting (churning
  sessions still costs one each, B-RN1), a POST takes back the newest, and a sign-in that succeeds (a right password or
  a passkey, `passkeys::sign_in_done`) takes back all (limiter L4). A banned key (a shared address) still gets one live
  sign-in challenge, uncounted, and `/auth/passkey` verifies first: a valid passkey signs in through the ban, a refusal
  is counted and answered 429; `/login` stays banned (limiter L3). `passkey.js` counts only a 401 or a redirect that lands
  on `/login` as signed out - `csrf_guard`'s 403 page is an error shown where the parent is (B-RN3).
- Tests: `src/tests/passkey_only.rs`, `passkeys::tests` (the crowd, the reuse window), `net::tests`,
  `jstest/passkey.test.js`.

## The app lock (design 74 step 3, `docs/design/74-passkeys.md` §3, §6.1, §6.5)

- **The setting** (`POST /account/lock`, `handlers::lock::set`, Account's `#app-lock`): this browser's lock time - the
  session's `lock_minutes` (1, 5, 15 or 60; none = off, `lock::MINUTES_KEY`) and the cookie `__Host-handy-lock`
  (`handy-lock` with `INSECURE_COOKIES`; the minutes only, Secure, HttpOnly, Strict, 400 days; Off deletes it). Every
  change - on, another time, off - is confirmed by a passkey that works here (a `reauth` challenge bound to
  `/account/lock`; a bad one counts in `reauth_wrong`; without a passkey for this RP ID the row is dimmed "Add a
  passkey on this device first."). Off, the row is a switch that turns it on at 5 minutes (D3.1's "5 min first" - a
  native select can't open on another value than its own); on, a picker Off / 1 min / 5 min / 15 min / 1 hour.
  `app_lock_set` "5 min", PRG `/account?done=lock#app-lock` ("Saved"). A new sign-in in this browser (`verify_2fa`,
  the passkey sign-in) copies the cookie's time into its session only while that parent has a passkey for this RP ID
  (`lock::carry`); the last passkey for this RP ID removed, this session's lock goes off and the cookie is deleted
  (`lock::off_without_passkey`; the other sessions ended with the removal's epoch).
- **"Uten bruk"** (`lock::check`, from `security::admin_or_why`): the session's `used_at` (Unix seconds) moves only by a
  navigation with `Sec-Fetch-User: ?1`, an unsafe method, and the page's beacon `POST /api/used` (always written; the
  others only when it moved 30 s). A scripted reload, a script's GET, `/ping` and `/api/session` never move it.
  Locked at `used_at + minutes + 1 min` (the beacon's minute of slack); a lock-on session whose `used_at` is missing
  is locked (fail closed).
- **Enforcement** (`security::Why::Locked`): `require_full_auth`, `require_session` and `/api/session` read the session
  through `admin_or_why`, which asks `lock::check` unless the matched route is in `lock::EXEMPT` (`/lock`,
  `/lock/options`, `/logout`, and the routes that read no session: the sign-in steps, `/sw.js`, `/healthz`,
  `/notifications/receipt`, `/phone-avatars/{hash}`, Spotify's callback and done; `/static/*` and the device API are
  no admin routes). A locked navigation (`Sec-Fetch-Mode: navigate`, or an `Accept` with `text/html` without
  `Sec-Fetch-*`) is a 303 to `/lock?next=<path?query>` (a GET's; a form's POST goes to `/lock`), anything else 423 with
  no body, `/api/session` 423 always; all `no-store`. `tests::app_lock::every_route_is_locked_or_exempt` walks every
  `.route(` of `build_admin_router` with a locked session.
- **The page's side** (`static/app-lock.js?v=1`, from the head, not deferred): pages of a lock-on session carry
  `<html data-lock-ms data-lock-idle>` (`lock::mark_page`, the server's numbers, relative); the last input in
  sessionStorage `handy-used` (the later of it and the server's last use counts); due = lock time since the last input
  → `html.locked` (style.css hides `body > *`) and `location.replace("/lock?next=…")`, at load, visible again, back from
  the back-forward cache, on screen when the time runs out, or at a late input; hidden → `html.veiled`. The beacon on
  an input while visible, at most once a minute (`handy-used-sent`). `window.handyLock.due()`/`.lock(next)`:
  auto-reload.js, install-now.js (also a poll's 423), pull-refresh.js and reconnect.js (the return reload, a restart,
  `handyReconnect.reload`, a ping's 423, the sign-in page's session check 423) go to the lock instead of reloading;
  passkey.js's `post` sends a 423 to the lock and ends its flow.
- **The lock screen** (`GET /lock`, `templates/lock.html`; no tab bar, `no-store`, `<title>Vibb</title>`, nothing
  private): with the lock off it goes on to `next` or Devices; on, it shows whether the server already locks or the page
  locked first. `POST /lock/options` is an `unlock` challenge (`passkeys::Kind::Unlock`, bound to `/lock`) with the
  signed-in parent's passkeys here. The screen (since 2026-11-03, the user's pick A "Pust"): vibb's night edge to edge
  in both schemes, the breathing Vibb mark (`partials/vibb_breath.html`, written by `launcher/scripts/vibb-icon.py`
  from the pust SVG; CSS keyframes, still under `prefers-reduced-motion`), "Vibb is locked", the hint "Tap anywhere to
  unlock" and Sign Out. The whole screen is the Unlock button (`.lock-tap`, a full-screen `<button>`, aria-label
  "Unlock"; Sign Out is its own form above it). Each showing asks once on its own (since server 0.65.1, back from Pust's
  tap-first: on the user's iPhone iOS's own passkey sheet came after the tap anyway, so the tap only added one): on load
  while visible, else the first time the page is shown, and again after it was hidden with no try open, or back from
  the back-forward cache (`pagehide`, then the first of `visibilitychange` and `pageshow` takes the showing). A passkey
  sheet that hides the page while its try is open is no new showing, so a cancel there never loops. The automatic try
  asks with `hint` = the passkey this browser unlocked with last (localStorage `handy-lock-passkey`, its `rawId`, kept
  after an unlock): `handlers::lock::offered` narrows `allowCredentials` to it only when it is one of the parent's
  passkeys here, else all (another parent's, unknown, junk, over the route's 1 KiB). Cancelled, timed out, refused
  for want of a gesture, or without its options (a fetch that fails - the network back late - or the server refusing
  them) it stays quiet: no red line, "Tap anywhere to unlock" stays; anything before its answer is quiet, a failure
  after it (the unlock's post) is a try. Safari (16 on) gives each tab one
  `credentials.get` without a gesture and refuses the later ones with `NotAllowedError` (Apple in w3c/webauthn#1293,
  2022-10-21: "Each tab gets a 'freebie' attempt"), so the automatic try of a later showing in the same document may be
  refused - quietly, and the tap works. The tap always asks with every passkey (a removed or lost one never strands the
  parent); its challenge is fetched ahead, so its prompt opens within the tap, and fetched anew after every automatic
  try's (the old options stay ready until the new ones come; the 3.5-minute refresh the same): the server keeps a
  session's 8 newest challenges (`passkeys::PER_SESSION`), so many showings never leave the tap one it dropped
  (qa-lock-auto M1). reconnect.js does nothing on `/lock` on a return (its ping's 423 would replace the page under the
  automatic prompt; a dead session shows as `/lock/options`' 401), and its way to the lock from a `/lock` address keeps
  that address's own `next`. A tap's cancel or failure, or a refused
  unlock (the automatic try's too), shows the red line over the hint, which turns to "Tap to try again"; the next
  showing clears both. A tap while the automatic try waits for its answer aborts it (its end is then ignored) and asks
  itself - never two prompts; a tap while a tap's try is open, or while an answered one posts, is dropped, unless the
  page was hidden and shown since (a prompt WebKit never settles): that tap aborts the old try and asks afresh. A
  showing with a try open starts nothing on its own and aborts nothing (on Android the sheet can hide the page). The
  button's `aria-describedby` reads the title, the red line and the hint. Without a passkey here or
  without WebAuthn the note shows and there is no tap target.
  The sign-in pages never start a prompt on their own.
  `POST /lock` (`assertion`, `next`): the parent's own credential only (`passkeys::unlock`); done: `record_reauth`
  right, `cycle_id`, `used_at` now, `app_unlocked` (one row per parent and hour, "×N"), answer `{next}` (a local path,
  `lock::local_next`: one leading `/`, printable ASCII, never `/lock`, `/login`, `/logout`, `/auth/…`; else `/`) and
  the page replaces itself with it; a bad assertion is `app_unlock_failed` (its code; a copied counter also
  `passkey_cloned`) and counts in `reauth_wrong` (the third ends every session: `{signed_out: true}`). **What counts**
  (Push never lost silently, 2026-11-04: three stale challenges - a lock screen shown again after a while, each
  automatic try posting a challenge the store had dropped - signed the parent out and ended every device's
  notifications): only an assertion the browser answered that fails on its own - a credential that isn't the parent's
  here (`unknown_credential`, `user_handle`), a bad signature, origin, RP ID hash or flags (`user_presence`,
  `user_verification`, `backup_*`), a counter that didn't move (`counter`, a possible copy), or JSON/CBOR that doesn't
  read. The server's own refusals (`webauthn::Refused::servers_own`) don't count: `challenge` - expired, dropped from
  the session's 8 newest, already used, or bound to another session or epoch - and `database` (a read or store error,
  its own code since then; it was `unknown_credential` before). They answer 400 with the same words and are logged
  `app_unlock_failed` with their code, nothing else - one line per parent, client and code each 10 minutes, "challenge
  ×N" past the first (`handlers::lock::log_servers_own`; review I-3: they aren't bounded by the third wrong try, so a
  held locked cookie could otherwise fill the log). A wrong try still counts 1 of 3 in a row, reset by any right
  re-auth; the re-auth forms (password or passkey) are unchanged. The red line
  shows after a tap's failed or cancelled try. "Sign Out" is Settings' Sign Out with `next`, behind an in-page confirm since 2026-11-04 ("Logge ut? Varsler på denne
  telefonen slås også av."): `/logout` then answers
  `/login?next=…`, and the passkey sign-in (`POST /auth/passkey`'s `next`, the sign-in page's hidden field) goes on
  there (step 3: D1.5's Devices only without one). The unlock is no sign-in: `SIGNED_IN_AT_KEY` stays.
- **The fix round** (`docs/review/qa-passkeys-3-*`, the coordinator's copies in the scratchpad): a lock-on session's
  HTML is served `no-store` (`lock::mark_page`; a Back past the bfcache goes to the server and is sent to /lock), and
  turning the lock on answers `Clear-Site-Data: "cache"`; app-lock.js counts only the stored input on a history or
  HTTP-cache load (none = due), times within the page by the longer of `performance.now()` and the wall clock, takes
  only `isTrusted` input, and shows the title "Vibb" while veiled or locked; the lock screen refreshes its challenge
  every 3.5 minutes on screen. Every sign-in completion starts unlocked (`lock::carry` clears first; the not-ready
  password sign-in too). A locked form POST's `next` is its `Referer`'s path when that names this host. `/lock` takes 6
  KiB. calendar-preview.js never swaps a redirected answer into the page (an old Safari's fetch could get the lock's
  303). The router walk pins the router's merges and services, every phone route under `/api/devices/`, and probes the
  exempt routes by their own methods.
- No migration (the lock lives in the session and the cookie).
- Tests: `src/tests/app_lock.rs`, `lock::tests`, `jstest/app-lock.test.js`, and the lock's cases in
  `jstest/{reconnect,auto-reload,install-now,pull-refresh,passkey}.test.js`. Owed by hand: the iPhone PWA (the app
  switcher's picture under the veil, the back-forward cache, the standalone WebAuthn prompt on its own at each showing and from the tap), Android
  Chrome's WebAPK, Mac Safari.

## Leave Tailnet (security review S-L10, launcher round L4b)

Advanced › Connection has "Leave Tailnet…" (a `details.confirm` with a required box, like Disconnect Phone; while the
phone has a token): `POST /devices/{id}/leave-tailnet` (`handlers::devices::leave_tailnet`) queues `leave_tailnet`
through `locate::queue_command` (logged `device_command_queued`) and returns to `#connection` with
`?notice=tailnet_leave_queued`; without the box `?notice=tailnet_unconfirmed` and nothing is queued. The row shows
only while the phone's last status report says `tailnet_joined: true` (migration `0125_tailnet_joined.sql`,
`device_status.tailnet_joined`, `DeviceStatus.tailnet_joined`; the contract's `report`): a phone with no field or not on the tailnet doesn't see it. The confirm says the phone then reaches the server only at its direct
address; a phone whose server URL is a Tailscale address refuses ("Stayed on the tailnet",
`locate.answer.tailnet_only`). It never expires (like a lock). The launcher's answers are the shared contract
`contracts/core/leave_tailnet.json` (`tests::leave_tailnet`), worded by `locate::reword` (`locate.answer.left_tailnet`,
`not_on_tailnet`, `leave_tailnet_failed`, `tailnet_only`).

## The phones' certificate check (design 76, `docs/design/76-server-issuer-pin.md`)

The launcher checks the chain Android validated for this server against its built-in set
(Let's Encrypt, ZeroSSL's Sectigo - the launcher's alone, `ServerPins.kt`; the server never judges a chain) and
enforces it only once this server says so. `src/server_tls.rs` (migration `0129_server_tls.sql`, `device_server_tls`,
one row per phone, no row = `watching`):
- **Intake** (`server_tls::intake`, from `device_api::status`): the report's raw `server_tls` through `sanitize` (at
  most 8 `outside` rows, names 64 characters, pins 44 characters of base64, networks `wifi`/`mobile`/`other`; junk
  drops a row, never the report; control and bidi characters are dropped from names and hosts, code QA L-4), then
  `next_state` at the **receive time**. `watching` -> `on` when in-set `seen`
  sightings span 72 hours, on 3 distinct (UTC) days, on Wi-Fi and mobile data when the phone has reported mobile at
  all (R-3); a phone reporting `enforcing: true` with an in-set `seen` is adopted as `on` (it stored that only from a
  pinned `true`) and written as the security line `server_tls_on` with no parent (verification L-b) - never while
  `stopped_at` is set: then the security line `server_tls_phone_on` (once per change, code QA L-3) and the page says
  so. An outside sighting (a new `outside` row, or `seen.in_set: false`) sets
  `stopped_at`: never switched on by itself, the window isn't restarted (R-2). `on` is sticky against outside rows. A
  new outside row of a phone that has shown an in-set chain at all (`in_set_seen`, R-2(c), code QA L-2) raises
  `server_tls_seen` (`parent_events`, no switch, "Anna's phone saw a server certificate from …"), at most one a day
  per phone, never while `off`. Each kept row is `open` while the phone's last report still carries it (it drops a
  row only after a 2xx over a working connection); past 8 rows `seen` rows go first, then refusals no longer sent and
  older than a week, only then the oldest refusal (verification L-a). The last report's `seen` is kept
  (`seen_in_set`, `None` for a report without one - the tailnet -, `seen_name`).
- **Policy** (`server_tls::policy`, in `build_policy`): always sent - `{}` watching (no `enforce`: the phone keeps its flag, R-1), `{"enforce": true}` on, `{"enforce": false}` off; each
  with `recovery_url` when the server knows its tailnet recovery address (`server_tls::recovery_url`: `PHONE_RECOVERY_URL`,
  else the setup QR's address when it is tailnet http, else this box's tailnet address - the source picked toward
  100.100.100.100 / `fd7a:115c:a1e0::53` on a connected UDP socket, nothing sent, never in the tests, and only while
  a Tailscale interface is up (an `fd7a:115c:a1e0::/48` address in `/proc/net/if_inet6`, or `tailscale0`;
  verification n2) - on a listener bound to it, to `0.0.0.0` for IPv4, or to `[::]` for IPv6 and for IPv4 only when
  that socket's `IPV6_V6ONLY` read off at its bind (`note_listener`, verification n3); code QA H-1); a read error fails the policy. Pinned by
  `policy_json_keys_snapshot`.
- **Device › Advanced › Certificate check** (`#server-tls`, after Connection): the state as
  one row, from the server's state and what the phone reports (code QA M-1: "on - only Let's Encrypt or ZeroSSL" only
  while the phone says it enforces, "on - the phone takes it at its next sync", "on here, but this phone can't take
  it - … comes from X"; "watching - on from …"; "not on - this phone saw a certificate from … - not switched on by
  itself"; "Off since …, by …" and, while the phone still enforces, how to reach it), the recovery address or where
  to find it, the last `refused` row as an alarm while the phone still sends it and a week after (`off` included;
  the phone's own time when it is plausible, else "reported at", L-5), and the parent's one-shots
  `POST /devices/{id}/server-tls/{off|watch|on}` (`handlers::devices::server_tls`): "Turn off the certificate check"
  (behind a ticked box) while watching or on, "Turn it on again" (back to `watching`, a new window) only while off (the
  route refuses it otherwise, `?notice=server_tls_unchanged`), "Turn
  the check on now" while off or stopped. Each at once: stored, its own security event (`server_tls_off` /
  `server_tls_on`, the parent's username, `security.detail.server_tls.*` naming the phone - never the settings log's
  `settings_saved`), for off the `server_tls_off` event pushed to every parent ("Certificate check for Anna's phone
  turned off by Mamma"), and an SSE nudge (R-4). Each returns to `#server-tls` with `?notice=`.
- **Contract**: `contracts/core/server_tls_report.json` (root `CLAUDE.md`); `tests::server_tls` posts its `report` and
  produces its `policy` rows.
- Recovery for a phone that refuses this server's certificate: its Server URL set to the tailnet recovery address on
  the phone (the tailnet path is never pinned), then "Turn off the certificate check" here if the server stays outside
  the set (DEPLOY.md, "Tailnet recovery address": something must answer the phones' API on plain http at the box's
  tailnet IP - nothing does in the loopback setups by default).

## The saved Wi-Fi network (2026-11-22, migration 0162)

The user: "skal vi tillate lagring av wifi passord på serveren vår? Kan det gjøres trygt?" - yes, sealed. Connect's QR
form (`templates/provision_qr.html`) has "Remember network" (`remember`, drawn only while the music key is loaded, its
explanation behind its (i)): the QR's network is saved for the family, replacing any saved one - `provisioning_settings.wifi_ssid` in the clear (shown
on the page), `wifi_password_sealed` sealed with the music key (`MusicKey::seal_text`, the Child PIN's one-text form
`v1:<fingerprint>:<nonce>:<ciphertext>`, associated data `wifi-v1:<fingerprint>:provisioning`; NULL = an open
network). Opened only in `provisioning::qr_password`, to build the QR: an empty password field under the saved name
uses it, anything typed wins. The page shows the saved name in the field, "Saved" as the password's placeholder (only
while it opens with this server's key) and "Forget <name>" (`POST /devices/{id}/provision/wifi/forget`, back to `#qr`,
a 404 for an unknown phone); the password is never in the HTML, a log line, a flash or an error. The security log
has `wifi_saved` and `wifi_forgotten` with the name only. A backup holds it sealed and no backup holds the key: a
restore elsewhere reads it as "type the password again" (`devices.qr.password_again`, no QR), and a password typed
under the saved name replaces the one that no longer opens, without "Remember". Test:
`tests::provisioning::a_remembered_wifi_network_is_sealed_reused_and_forgotten`.

Mobile data instead (design 142 N3, the owner 2026-11-28): the form's "Nett" ("Wi-Fi" / "Mobildata", the form field
`network`, not stored) is two radios before the rows, so Mobildata hides the Wi-Fi fields by sibling selectors. With
Mobildata the handler never reads the Wi-Fi fields - no `wifi_refusal`, no `qr_password`, nothing saved - and the QR
carries `android.app.extra.PROVISIONING_USE_MOBILE_DATA: true` (`setup_payload`: only with no Wi-Fi in the QR, as a
Wi-Fi SSID wins on the phone; left out otherwise). Without an SSID and with the flag the phone offers no Wi-Fi picker,
so it is never a default. Whether CloudDPC honours it is design 142 §5 row 11. Tests:
`mobile_data_goes_into_the_qr_only_without_wifi`, `mobile_data_ignores_the_wifi_fields_and_saves_nothing`.

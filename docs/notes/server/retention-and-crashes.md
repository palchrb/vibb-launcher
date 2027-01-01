# Server notes: retention-and-crashes

Moved verbatim from server/CLAUDE.md on 2026-10-19; the core file's 'Where the rest is' lists every note.

## Retention (cleanup 2026-10-06, `src/retention.rs`, migration `0039_retention.sql`)

- **Blocked-domain log**: `device_policy.dns_log_enabled`, **default off** (the migration deleted every existing
  entry), sent as `PolicyResponse.dns_log_enabled` (always; the launcher records and reports only while it is on).
  `POST /api/devices/dns-events` stores nothing for a phone with the log off (204).
  Since 0.55.0 (security review L3) each event is checked (`DnsEventReport::checked`, the wire shape unchanged): the
  domain only as a lowercased hostname of at most 253 characters (labels of 1-63 letters, digits, `-`, `_`; anything
  else skipped), the category without control characters and at most 64, `blocked_at` as RFC 3339 clamped to the
  log's 7 days before the arrival (an offline phone's queue keeps its times, QA L-d) and 5 minutes after it, stored as UTC `...T...mmmZ` (the arrival when it doesn't parse;
  `intake_limits::dns_events_are_stored_checked`).
  Switch "Keep a log" on the phone's Web Filter page (design 31 step 5; `POST /dns/log/{device_id}`, back to `/devices/{id}/filter`, auto-saving checkbox, missing = off, 404 unknown
  device, nudges, security event `dns_log_changed`); off deletes the phone's log at once. Entries are kept
  `DNS_LOG_RETENTION_DAYS` = 7 (by `received_at`).
- **Location history**: `device_policy.location_retention_days` (1/7/14/30, default 7; was a fixed 30), Locate tab
  `POST /devices/{id}/location-retention` (400 other values, 404, security event `location_retention_changed`,
  prunes at once). By `received_at` (server time), or a still fix's last re-send (`resent_at`, design 64 Q-3: the
  phone's position as of that report). **Each phone's newest fix outlives the window while its location is not Off**
  (the last known position, the owner's decision on M1 of round S3: "vi må alltid beholde last known location til
  neste login"; replaced the moment the phone sends a newer one): Locate shows it with "Last seen 9 days ago"
  (`FixView.aged`, past the window) and the shutdown line when it is the shutdown fix. **Off erases every fix at
  once** (security review P1, 0.57.0; before, the newest was kept for good, Off or not): the location policy's Off
  save runs the pruning pass, which deletes every fix of a phone whose `location_mode` is `off` - the newest too, also
  one that arrives another way (a restored backup) - and the `params`/`detail` of its `phone_off`s (the shutdown
  position); `cleanup::off_erases_every_fix_and_on_keeps_the_last_known`. A phone with no fix reads "No position yet."
  (QA N1 of S3), an Off phone "No position kept while location is off.". Zone events keep their own window. A cached fix the phone re-sends
  in every report under "Regularly" without a new one (same `captured_at`, no `still`, so no `resent_at`) is its
  newest, so the keeper holds it past its first `received_at` and the re-sends find it stored (QA N4; it would have
  aged out and been stored again as a new row without the keeper). **Nothing is stored while the phone's location is Off**
  (`zones::takes_fixes` in `zones::intake` - a report's `location` and `extra_locations` - and in the power route:
  the shutdown's position is neither a fix nor in the `phone_off`'s parameters; a phone without a policy row reads
  as "Only when asked", a read that fails stores nothing; `locations::no_fix_is_stored_while_location_is_off`,
  `power::location_off_keeps_no_shutdown_position`). "Only when asked" keeps taking every fix the phone sends:
  the launcher sends one only for an Update Location, at low battery and at shutdown (2026-10-25), each one asked
  for - the review's "only within a window after a `locate`" would drop the last two, so it wasn't built.
- **Status history** (`device_status`: screen time in `time_state_json`, call state, app lists): **48 hours** since
  0.57.0 (`STATUS_HISTORY_HOURS`; was 30 days, which nothing read - security review P2), and kept besides: each
  phone's newest report from before the 48 hours (its newest at all while it is silent), so a phone's newest report
  always stays. Every
  page, Attention, the intake's comparisons (`app_updated`, new apps, foreign access, unseen boots) and the policy read
  the newest report; the storage budget counts a rolling 24 hours of them, hence two days. The report from before the
  window is the power route's "newest report before the boot" for a phone back after days off: kept however many
  reports and prune passes come before its power report (QA L2 of S3; counting the 48 hours from the phone's own
  newest report instead would still drop it once the first report after the start is in;
  `power::a_long_off_phones_last_report_outlives_the_prune`). There is no server-side blocked-call log; the phone deletes blocked calls from its call log
  after 30 days (launcher `calls/BlockedCallLog`).
- **Screen time history** (design 161, 0194, `screen_time_days`): the days before the Monday of the week
  `screen_time::KEEP_WEEKS` (12) weeks before the current one, in Phone Setup's zone (`screen_time::prune`), so the
  summary's card reaches 12 whole weeks back; a deleted phone's go with it. Today so far
  (`device_status.screen_today_json`) is on the phone's newest status row only: storing a row clears the older rows'.
- **The parents' notes** (design 162, 0195, `parent_notes`, `parent_note_ticks`): one-off notes and the ticks with a
  day before UTC's date - 3 days (`parent_notes::prune`: plain UTC dates cover any zone's "today - 1" the policy and the
  tick route still use); a weekly note until the parent removes it; a removed note's ticks and a deleted phone's
  notes cascade.
- **The security log** (`security_events`): 180 days (`SECURITY_EVENT_DAYS`: sign-ins, refusals, enrollments, the
  parents' changes). Since 0.57.0 (security review P7) a phone's own lines go with what they describe: every one is
  a `security::PhoneLine` (`record_phone_event` takes no other kind; declared with its wire name and window in one
  list, `phone_lines!`, so a new kind can't come without a window - QA L3 of S3): `app_installed`,
  `play_install_mode`, `boot_unseen`, `phone_app_blocked`, `phone_foreign_access`, `phone_relock_findings`,
  `mock_location_ignored`, `phone_lines_dropped` after `PHONE_LOG_DAYS` (30, an unseen boot's Attention window; the
  status they come from is 48 hours), `parent_pin_used`, `parent_pin_lockout` after `PIN_EVENT_DAYS` (90, as the PIN
  events); an old `storytel_login_sent` row (the retired login route's, design 58 step 3) keeps the log's 180 and its
  label. Deleting a phone deletes its own security-log lines at once (`devices::delete_device`, `security::delete_phone_lines`: a `PhoneLine` kind, no username, no
  address, `device {id}` as `record_phone_event`'s match); the parents' lines and the server's own about it stay their 180 days
  (`tests::edge::delete_removes_the_phones_own_security_lines`). `prune` runs one statement per
  window shorter than 180; `admin::every_written_event_has_a_label` checks every `PhoneLine::ALL` label. A wrong sign-in's typed username is cleared after `SIGN_IN_NAME_HOURS`
  (24; a password typed into the name field), its line and address kept; `music_entry_added` names a feed by its host
  only (`feed at example.org`: a private feed's URL may carry a token). The Security Log's footer says the windows.
- **Three small tables** (security review P6, 0.57.0): `time_lifts` `LIFT_DAYS` (90, the inbox's) after the lift's
  `expires_at`; `banned_ips` once the ban expired (nothing reads an expired one; the security log keeps the ban's
  line); `device_install_progress` past `INSTALL_PROGRESS_MINUTES` (10, the window `devices::view_device` reads it
  in). `Pruned.lifts`/`bans`/`install_progress`; `cleanup::pruning_follows_what_each_row_describes`.
- **Commands** (`device_commands`, design 48 §1.6): `COMMAND_DAYS` = 30 by `requested_at`, counted in
  `Pruned.commands` - except one that may still reach its phone: never delivered, never cancelled, never acknowledged
  and not in `models::EXPIRING_COMMANDS` (the pop's rule in SQL). So an undelivered `lock`, `wipe`, `end_windows`,
  `allow_blocked` or `install_update` waits at any age (a lost phone back weeks later is still locked or wiped); a
  cancelled or answered one goes like the rest. The summary's Activity week is a query filter, not retention.
- `retention::run_pruning` (spawned from `main` only) runs `prune` at startup and hourly - it replaced the old
  `run_dns_event_pruning` (60 days) and `run_location_pruning` (30 days). Connections use `secure_delete`. Since
  0.55.0 (security review L9) every statement of the pass runs on its own: one that fails is logged with its table
  and named in `Pruned.failed` (the log only, no page shows it), the rest are pruned all the same (`prune` returns `Pruned`, no error;
  `cleanup::a_failing_table_leaves_the_rest_of_the_pass`).
- **A phone's storage budget** (0.55.0, security review L4, `retention::Budget`, `STATUS_ROWS_A_DAY`, `CRASH_HASHES`):
  what one token can add in a rolling day, far above what a phone sends. Past 500 status reports a day (the shortest location interval alone is 144; QA L-c) each new one
  replaces the one before it (`replace_over_budget`: the newest stays current, never the phone's newest report); past 3000 fixes (`zones::intake`, the newest of a report that fit), 10 000 blocked domains or 500
  parent-PIN events a day the new ones aren't stored (logged); at most 50 crash hashes per phone, the oldest reported
  going first. A count that can't be read is logged and drops nothing. Security-log lines and inbox events have their own hourly budgets (L1). `intake_limits::a_phones_storage_has_a_budget`.
- Tests: `src/tests/cleanup.rs`.
- **Backups** keep everything past these windows until the backup itself goes ("Backups to keep", default 14;
  DEPLOY.md, "Backups"). They stay in `data/backups/`: since 2026-11-04 the server never acts on its host, so nothing
  copies them off the machine (the root copy to a USB drive, `backup_sync.sh`, which pruned the drive to the same
  count, is gone) - a copy the owner keeps elsewhere is theirs to prune. The live mirror (`data/live_mirror.db`, a
  whole database refreshed every 90 s for that drive) is gone too.

## Crash reports (cleanup 2026-10-06, `src/crashes.rs`, migration `0040_device_crashes.sql`)

- `POST /api/devices/crashes` (bearer): `{crashes: [{hash, trace, count, first_at_ms, last_at_ms, app_version_code}]}`, at
  most 10 (else 400), 204 once stored (the launcher clears its copy only then), 500 on a DB error. `crashes::sanitize`
  keeps a report only with a 16-lowercase-hex hash and drops every trace line that isn't an exception class, `    at
  class.method(File:line)`, `Caused by: class` or `    ... N more` (so no free text - the launcher never sends
  messages), cuts the trace to 4000 chars and clamps counts/times. `device_crashes` is one row per phone and hash
  (counts add up), shown on About This Phone › Diagnostics (newest 5, each a row whose ⓘ has the trace), pruned 30
  days after the phone last reported it (`retention::prune`). It replaced upstream's on-phone crash screen.

## What the server collects

Collect only what's needed to manage the phone, delete on a schedule, never store notification or message content. Connections run with `secure_delete` on so deleted rows are overwritten. Vibb One is the UnifiedPush distributor (design 108) with no third-party relay: pushes ride the one event stream to the family's own server, bodies are held seconds to 24 h and never logged, Matrix bodies minimised - see `docs/notes/server/unified-push.md`. Design 161 adds which apps the kid used and how long, per day, with the
phone's app labels, for 12 weeks (`screen_time_days`), and today so far on the newest status row - packages, labels and
seconds only, never a URL, a title, a message or anything an app showed; in every backup like the rest of the database.
Design 167 (Følg) adds, while a parent follows a phone, a fix every 15-30 s for up to an hour - ordinary
`device_locations` rows kept as the trail is ("Keep history for") - and the sessions themselves (who started one,
when, how long, no coordinates) for as long as the history; Off erases both.
Design 162 adds the parents' notes as they wrote them and, per note and day, whether and when the kid ticked it, kept
about two days past the day (weekly notes until removed); the texts are never logged (ids and counts only) and never in
the Security Log.

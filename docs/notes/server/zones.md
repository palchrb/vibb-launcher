# Server notes: safe zones

Since design 135 (migration 0182, "Zones shared by the family" at the end) a zone is the family's (`family_zones`: the
name and the circle) and a phone links to the zones it uses (`device_zones`, the link: the rule's state and the id the
phone and the events see). The sections below describe design 64's per-phone zone; where they say "the zone's row"
for the state or the id, read "the link"; the name, centre and radius are the family zone's.

## Safe zones, step 1: the server judges every fix (design 64, `docs/design/64-safe-zones.md`, migration `0091_safe_zones.sql`)

Server only; works with every launcher (zones judged at each fix the phone already sends). Step 2 (the launcher's
fences, `location_policy.zones`, `extra_locations`, `zone_watch`, the 30-min floor on the served interval) is the
next section; without a launcher that reports a watch the policy's interval stays the parent's and the zones are judged
at each fix, as below.

- **Data** (0091): `device_zones` - one row per zone (`device_id` cascade, `name`, `latitude`/`longitude`, `radius_m`,
  `notify_arrive`/`notify_leave` default 1, `created_by`, `created_at`/`updated_at`) **with the rule's state on the
  same row** (one row per phone + zone, so a save and an evaluation are one row): `side` (NULL = not known),
  `side_since`, `pending_side`/`pending_at`, and the cursor `evaluated_at` + `evaluated_fix_id` (the newest fix judged,
  `(captured_at, id)` of `device_locations`; no foreign key, retention prunes fixes). `notification_prefs.push_zones`
  (default 1). `parent_events.params` (JSON; NULL for the older kinds). The ranges are code's, never the migration's:
  `zones::RADIUS` 100..=2000 m (default 150, slider step 10), `MAX_ZONES` 10, `NAME_MAX` 40 (the user's decisions 1-2,
  2026-10-24); a name is unique per phone ignoring case (`to_lowercase`, checked in the save's transaction).
- **The fix is stored once** (`zones::store_fix`): `INSERT ... SELECT ... WHERE NOT EXISTS` (same phone,
  `captured_at` as stored - normalised UTC ms, so `+01:00` and `Z` spellings of one instant are one - latitude and
  longitude); the launcher re-sends its cached fix in every report and each copy used to be a row. Accuracy is not part
  of the key. Old duplicates are left to retention. A different time, or another place at that time, is another fix.
  Nothing is stored or judged while the phone's location is Off (`zones::takes_fixes`, security review P1, 0.57.0;
  `retention-and-crashes.md`, "Location history"); the newest fix is kept past the window while location is on, Off
  erases every fix at once, and a zone's cursor needs no row (no foreign key).
- **The rule** (`src/zones.rs`, pure): `side(circle, lat, lng, accuracy)` - haversine on 6 371 008.8 m, everything in
  whole millimetres (`d + a <= r` inside, `d - a >= r` outside, else unsure; no accuracy, NaN or negative = unsure) so
  the boundary is exact and reproducible on the launcher in step 2; pinned by `testdata/zone_vectors.json` (15 rows:
  inside, outside, both straddles, the cell fix, no accuracy, `d + a == r` and one mm past it, `d - a == r` and one mm
  short, centre with `a == r`, antimeridian, pole, a 2 km zone; `zones::tests::the_shared_vectors`). `step(state,
  circle, fix)`: a fix not after the cursor `(captured_at, id)` changes nothing; else the cursor moves to it and -
  unsure: nothing more; sure and the zone's side: the pending side is forgotten; sure, other than the side, equal to
  the pending side and >= `CONFIRM_GAP` (60 s) after it: the side changes, `side_since` = the pending fix, a
  `Crossing {to, at: pending fix, confirmed_at}` **unless the old side was unknown** (the first side is silent); the
  same under 60 s: nothing; sure and neither: it becomes the pending side. `evaluate(zones, fixes)` sorts by
  `(captured_at, id)` and steps every zone through every fix.
- **The intake** (`zones::intake`, from `device_api::status` where the plain insert was, after `checked_location`), two
  steps (code QA Q-6: a zone's error never costs the trail its fix): (1) the fix stored once, on its own; (2)
  `zones::judge`, one `BEGIN IMMEDIATE` transaction - `evaluate_stored` (the phone's zones; the stored fixes after the
  oldest cursor, at most 1000, in order, the tie at the cursor's instant by id; each zone skips what is at or before
  its own cursor; the changed states written), `parent_events::raise` for each event, commit, then `push.wake()`. A
  failure or a crash in step 2 rolls back step 2 only: the cursors didn't move, so the next report with a location
  judges the fix, once (`a_zone_error_keeps_the_fix_and_judges_it_later`,
  `a_stored_fix_the_zones_have_not_judged_is_judged_next_time_once`); two parallel reports take turns, and whichever
  judges first leaves nothing for the other. Step 2 runs on every report with a fix, also when the fix was a duplicate.
  A late fix older than a zone's cursor is stored for the trail and never judged.
- **A new or moved zone** (`zones::start_over`, in the save's transaction; the pure part `zones::seed`): side NULL,
  the cursor at the phone's newest fix - the history before the zone is never judged against it (no "arrived at
  School" from last week) - and that fix as the **pending** side when it is younger than `SEED_WITHIN` (30 min) and
  sure for the new circle (the coordinator's decision on the code QA's open question 2). A pending side raises
  nothing, and the next sure fix on that side 60 s or more later confirms it silently (the first side): "Here now"
  after one new location, not two. A moved centre or a changed radius starts over; a rename or a switch keeps the side. A new phone enrolled into the row
  (`device_api::enroll`, `zones::forget_sides`): the sides go, the cursors stay (the old phone's fixes are never judged
  again).
- **Events** (`parent_events`): `Kind::ZoneArrived` (`zone_arrived`) and `Kind::ZoneLeft` (`zone_left`), after
  `PhoneOn` in `Kind::ALL`; not urgent, foldable, TTL 3600, urgency normal; **one switch for both**,
  `("push_zones", "Zones: arrived and left")` - `Kind::switches()` lists each switch once (Notify Me About's rows, its
  save, its read). Until design 135 raised only when the zone's switch for that direction was on; since then every
  crossing is an event and each parent's own switches filter only the push (the last section). Key
  `<zone id>:<inside|outside>:<the first fix's captured_at>`, `happened_at` = the first fix of the pair. **Stored as a
  key plus parameters, never prose** (the user's decision 5, 2026-10-24): `title`/`summary` empty, `params` =
  `ZoneParams {zone_id, zone, phone, direction: arrived|left, at}` (the names as they were when raised);
  `parent_events::told(kind, title, summary, params, zone, now)` makes the words where they are shown or pushed - the
  inbox and the summary's Activity (`notifications::inbox_row`, `ROW_COLUMNS` gained `e.kind, e.params`) and the sender
  (`push::send_due`, whose `DueRow` is now a `FromRow` struct): "Anna arrived at Home" / "Anna left School" (the phone's
  name cut to fit 60), summary the first fix's time by `Zone::at`, capitalised ("14:02", "Yesterday 14:02") - told at
  read time, so it ages like the other times. A later translation adds strings to `told`. Every other kind keeps its
  stored words. Activity drops a summary that is only its own clock (`without_own_clock`), and both row templates
  leave out an empty summary's " · ". Target `/devices/locate?device={id}#location`.
- **Push only while news** (decision 8): `Push::Now` when the confirming fix is under `NEWS_FOR` (30 min) old at the
  intake, else `Push::No` - the inbox and Activity always. Each parent's `push_zones` filters the push as every switch
  does (`push::queue`). Pauses change nothing (decision 4: zones keep watching and pushing).
- **Retention** (decision 6): `retention::prune` deletes `zone_*` events older than the phone's
  `location_retention_days` (by `created_at`, at least 1 day; the default 7 for a phone without a policy row), counted
  in `Pruned::parent_events`; the other kinds keep 90 days. A zone and its state go with the zone or the phone
  (cascade); a deleted zone's events stay until retention takes them.
- **What the pages say of the phone** (code QA Q-1, Q-2): the rule's confirmed side is the state; the words are
  stricter. The newest fix's row and the map popup say "At Home" from **that fix's own** `zones::side` (never a
  confirmed side: a first fix outside keeps Home's side until its pair, and the page must not say "at Home" under a
  marker 1 km away). "Here now" (the zone's row) and the summary's "At Home since 15:42" need `Zone::here_now`: the side
  inside, **no other side pending**, and the newest fix **fresh** (`zones::fresh`: younger than 2 x the interval in
  Regularly, else 1 h; `zones::freshness_inputs`). Inside and nothing pending but stale: the row says "Last seen at
  Home 14:02" (the newest fix's time, `data-last-seen`), the summary nothing.
- **Pages**: the Locate page's `#zones` and the zone's page (`handlers::zones`, `family_zone.html` since design 135, `static/zones.js`)
  - see `pwa.md`, "Locate: zones (design 64 step 1)". The phone's summary header: "Home since 15:42" on its second
  line, before the battery (`devices::zone_now`, worded by `phone_status`, `data-zone-now`: the zones the phone is in
  now, the latest `side_since`; since 2026-11-01, `pwa.md`, "Tidier status").
- **A zone's name**: 1-40 characters after trimming, unique per phone ignoring case, any visible character (letters,
  digits, spaces, punctuation, emoji); refused: control characters (`Cc`) and Unicode's format characters (`Cf`:
  zero-width spaces and joiners, bidi overrides, the soft hyphen, the BOM - `handlers::zones::is_format`), which would
  make two names that look alike or turn a push's words around (code QA Q-8): "No line breaks or invisible
  characters."
- **Security log**: `zone_added` ("device 3 (Anna): Home, 150 m"), `zone_changed` ("device 3 (Anna): Home - renamed
  from Hjem, moved, radius 150 -> 250 m, arrive off"; a save that changed nothing logs nothing), `zone_deleted`
  ("device 3 (Anna): Home") - the phone and the zone's name, **never coordinates**; labels "Zone added/changed/deleted"
  (`handlers::admin`). Every save nudges the phone (`command_notify`), for step 2's fences.
- **Not in step 1** (step 2 built them, below): the served interval's floor `max(chosen, 30 min)` with zones (decision 3) comes with step 2, to
  every phone - the Locate page says nothing about it yet, its footer gives today's timing ("within
  about two intervals"); the mock-location flag (decision 7): the status body has none today (`models::LocationReport`
  is latitude, longitude, accuracy, time), so nothing is ignored or counted yet - step 2 adds the flag and the count;
  the kid's line (decision 6) is the launcher's.
- Tests: `zones::tests` (the vectors, the side table, the pair and its 60 s, one bad fix, unsure, the cursor, the
  first side silent, a moved zone, time order across zones, the distance), `parent_events::tests` (the kinds in
  `the_words_and_targets`, `a_zone_event_is_told_from_its_parameters`, `two_kinds_share_the_zones_switch`),
  `handlers::zones::tests` (the form's fields and edges, the log's words), `handlers::activity::tests`,
  `src/tests/zones.rs` (the dedupe, the pipeline with two parents, the switches and old news, move/rename and
  enrollment, the self-healing evaluation, retention, add/save/delete landing on the row, every refusal at
  `#zone-form` with nothing written, the 11th zone, the Locate page by mode, the badge and the summary line, the
  session; since the code QA's fix round: the confirming fix's age alone decides the push, the tie at a cursor's
  instant, a zone error keeping the fix, "Here now" needing an agreeing fresh fix, the seed),
  `zones::tests::a_new_zone_is_seeded_from_a_fresh_sure_fix_only` / `here_now_needs_a_fresh_fix`,
  `locate_page::every_form_on_the_locate_page_returns_to_its_group` and
  `shell::every_form_on_every_page_lands_on_its_own_group` (with a zone: Locate Regularly, the zone's two pages),
  `admin_auth::tests::no_store_paths`, `music_spotify::migrations_73_to_95_in_order`, `jstest/zones.test.js`,
  `jstest/locate.test.js` (the circles, their view after the locations).

## Safe zones, step 2: the phone watches (design 64 §4, migration `0092_zone_watch.sql`)

Both directories; the launcher's half is `launcher/CLAUDE.md`, "Safe zones on the phone". The server still decides every
arrival and departure from the stored fixes (decision 1): nothing new comes from the phone but fixes and the watch's
counts.

- **The policy** (`device_api::build_policy`): `location_policy` always has `zones`, `[{id, latitude, longitude,
  radius_m}]` while the mode is `interval`, `[]` otherwise (`zones::policy_zones`; **never a name**, decision 9);
  `interval_minutes` is the **served** interval, `zones::served_interval(mode, chosen, zones, watching)` =
  `max(chosen, HEARTBEAT_FLOOR_MINUTES = 30)` only while Regularly, the phone has zones and its latest report since its
  enrollment holds fences (`zones::last_zone_watch`, `zones::watching`: `zone_watch.fences > 0`) - the user's decision
  3: no separate heartbeat setting, the parent's choice never written, the last zone deleted gives it back. No watch, a watch without fences (a refused registration) or a choice of 30 min or more: as chosen.
  `zones::served_interval_of` reads the same for the pages (`freshness_inputs`, so "Here now" counts in the served
  interval). Pinned by `policy_json_keys_snapshot` (`location_policy`'s keys) and the launcher's
  `PolicyResponseCompatTest`.
- **The report** (`models::StatusReportRequest`): `extra_locations` - the fixes the phone queued since its last report
  the server took (a crossing's two in a tunnel, a report that failed), oldest first; read leniently
  (`models::lenient_locations`: not a list, or an entry that isn't a `LocationReport`, is dropped and logged, never the
  report); each through `checked_location`; the newest `MAX_EXTRA_LOCATIONS` (20) kept (`zones::report_fixes`). A fix's
  `provider` and `mock` keys are the phone's, stored on the fix since migration 0093 (`device_locations.provider` -
  `models::location_provider`: a short lowercase word or nothing - and `mock`; only a debug launcher ever sends
  `mock: true`), not part of its identity (the dedupe is unchanged) and shown only in the Locate page's newest-fix row's
  title ("... · gps", "... · fused · test location", `locate::fix_title`). `zone_watch` - `{fences, motion_sensor, location_on, background_location, mock_ignored}`, all five or nothing
  (`zones::sanitize_zone_watch`: types, fences 0..=100, mock 0..=10^9, at most 512 bytes; other keys dropped), stored in
  `device_status.zone_watch_json` (0092). The floor keys on the watch. `zone_watch.still` (Q-3, not stored with the watch -
  `zones::report_still`, a JSON `true` only): the report re-sends its cached fix while the phone's motion sensor says it
  hasn't moved since; `intake` then stamps that fix's row `device_locations.resent_at` (0093) with now, and "Here now"
  (`freshness_inputs`, `DeviceLocation::seen_at` on the Locate page) counts from the later of `captured_at` and it -
  the fix's own time and the trail are unchanged, a re-send without `still` stamps nothing. Beside `still`,
  `zone_watch.still_since_age_ms` (the owner's report, 2026-11-27; `zones::report_still_since`: how long ago the phone
  went still, read as the receipt minus it like a fix's `age_ms` - one clock, the server's (code QA M3) -, 0 up to
  `MAX_FIX_AGE_MS`, not before `devices.enrolled_at`; anything else is no value, never a refused report) says when the
  phone went still; `mark_resent`
  stamps it on the same row (`device_locations.still_since`, migration 0185; NULL for a re-send without it), never
  earlier than the newest stored fix of the phone after it and before the re-sent one that lies apart from it -
  further than both accuracies and 200 m, an accuracy known on both (`clamp_still_since`, code QA M4) - and Locate's
  "Hasn't moved since" is the earlier of it and the fix's time (`locate::still_since`, pwa.md "Locate's Alle view").
  Tests: `zones::tests::still_since_is_taken_only_beside_still_and_in_range`,
  `zone_watch::a_still_re_send_stores_since_when_the_phone_is_still` (with the clamp), the contract's value in
  `a_launcher_report_raises_the_arrival` (clamped to its own fix 1 km away),
  `locate::tests::hasnt_moved_since_is_when_the_phone_went_still`,
  `locate_page::hasnt_moved_since_shows_when_the_phone_went_still_in_both_views`.
- **The intake** (code QA N-4; `zones::intake(state, device, fixes, resent)`): every checked fix of the report - the extras,
  then the report's own - is stored first (`store_fix`, each on its own, the dedupe as step 1), then the zones are
  judged **once** (`judge`, one `BEGIN IMMEDIATE`); so a pair inside one report confirms at its first fix whatever the
  order it came in, and nothing is judged twice. A late extra older than a zone's cursor is stored for the trail and
  never judged (decision 3). Two parallel reports carrying the same fixes take turns: one crossing
  (`zone_watch::two_parallel_reports_raise_one_crossing`).
- **Mock fixes** (decision 14, the user's 7): a release launcher ignores a fix with `Location.isMock` and counts it;
  `zone_watch.mock_ignored` is the phone's **running** count since its data was created (not "since the last report":
  a lost report loses nothing; the phone counts a fix once by its time and place, Q-9). A rise against the count last
  logged (`zones::mock_rise`: `devices.mock_logged`, 0093, read and written, and the security line inserted, in one `BEGIN IMMEDIATE` transaction (the counter never moves without its line), so
  two parallel reports or a report without `zone_watch` in between log each rise once with its real size - F-5; a lower
  count - the data cleared - is taken silently and clears the date; an enrollment clears both, `device_api::enroll`) writes the security event `mock_location_ignored` ("Made-up locations ignored",
  "device 3: the phone ignored 2 made-up location(s) - an app pretended to be somewhere else (5 in all)" - never a
  place, `zones::mock_log_line`) and stamps `devices.mock_logged_at`; the Locate page shows the running count in the
  location group with when it last rose ("4 made-up locations ignored, the last 14:02").
- **Pages**: Locate's `#zones` footer and the watch's line, the "Every" row's note while the floor applies, the mock row
  - `pwa.md`, "Locate: zones", step 2.
- Tests: `zones::tests` (`the_served_interval_has_the_floor_only_while_watched`,
  `the_zone_watch_keeps_its_five_keys_only`, `the_mock_line_comes_with_each_rise`,
  `a_reports_fixes_are_checked_capped_and_ordered`, `the_policy_carries_the_zones_only_while_regularly`),
  `src/tests/zone_watch.rs` (the contract file both ways - `the_zone_contract_matches_the_launchers_copy`,
  `a_launcher_report_raises_the_arrival` -, the policy's zones and floor, every extra stored then one judging, two
  parallel reports, the mock counter and junk watches, the Locate page; the code QA's
  `a_watch_from_before_a_re_enrollment_gives_no_floor`, `a_location_older_than_its_extra_is_judged_in_order`,
  `here_now_counts_the_served_interval_and_a_still_re_send`), `device_api::policy_json_keys_snapshot`,
  `time_rules` (the policy's `location_policy` with `zones`), `music_spotify::migrations_73_to_95_in_order`,
  `zone_watch::a_fix_keeps_its_provider_and_mock_flag_in_the_title_only`.

## A coarse fix and the zones (design 125b C10, step 3a; `docs/design/125b-apple-cell-lookup.md`)

The user's cabin case (Q2, 2026-11-24): a phone switched off, driven to a cabin 200 km away, switched on with no Wi-Fi
- its only fixes are a cell's. No migration, no API change.

- **Coarse** = the stored `device_locations.provider` is one of `zones::COARSE_PROVIDERS` (`vibb_cell`,
  `vibb_apple_cell`; `zones::is_coarse`, the SQL filter `FINE_ONLY` kept equal by a test). A GLA-on phone's `network`
  fix is not coarse (Q8). `zones::Fix.coarse` carries it through the rule.
- **Inside: never** from a coarse fix. **Surely outside** only when `d - r >= max(3 x a, 20 km)`
  (`zones::coarse_side`, `COARSE_OUTSIDE_MIN_M`, whole millimetres as `side`); nearer it is unsure - it moves the cursor
  and nothing else. `zones::fix_side` picks the rule; `zone_vectors.json` has the coarse rows (a `provider` on the fix).
- **The pair**: a far coarse fix may be the first of it; when either fix of a pair is coarse the second must come at
  least `COARSE_CONFIRM_GAP` (10 min) after the first (fine pairs keep `CONFIRM_GAP`'s 60 s). Whether the pending side
  came from a coarse fix is `State.pending_coarse` - no column: `evaluate_stored` reads it from the pending fix's row
  (`captured_at = pending_at` with a coarse provider; a fix gone to retention reads as fine). A fine fix on the zone's
  side in between drops the pending side, as always.
- **The event's time is the first coarse fix's**, as for every pair: "left Home 18:05" says when the phone was first
  seen far away - after a drive with the phone off, hours after she left. The words are unchanged.
- **`seed`/`start_over`** take the pending side from the newest **fine** fix only (younger than `SEED_WITHIN`); the
  cursor still goes to the newest fix of any kind (the history before the zone is never judged).
- **"Here now"** and "At Home since" count from the newest fine fix (`zones::newest_fine_seen`, used by
  `freshness_inputs` and the Locate page's `PhoneZones.fine`): a cell fix never keeps them alive; a far coarse fix sets
  a pending side, which ends "Here now" anyway. The fix row's "At Home" badge (`locate::fix_badge`) is never shown for a
  coarse fix.
- The phone mirrors the side rule in `sureSide` as a guard only (`docs/notes/launcher/zones-and-power.md`).
- Tests: `zones::tests` (`a_coarse_fix_is_never_inside_and_outside_only_far`,
  `a_far_coarse_pair_needs_ten_minutes_and_crosses_at_the_first`, `a_fine_fix_inside_drops_a_coarse_pending_side`,
  `a_coarse_newest_fix_seeds_nothing`, the vectors), `tests::zone_watch::cell_fixes_leave_only_far_and_ten_minutes_apart`
  (across reports) and `a_cell_fix_never_keeps_here_now`.

## A zone stands in for the weather (design 75, migration `0122_lock_weather.sql`)

Since design 135 the column is `device_policy.weather_family_zone_id` (a family zone, linked to the phone or not; the
last section); `weather_zone_id` stays, NULL and unread. Before it, `device_policy.weather_zone_id` named one of the
phone's zones whose centre gives the lock screen's weather when the
phone has no fresh fix (Lock Screen & PINs › Weather; `docs/notes/server/launcher-ui.md`, "Lock screen weather"). It is a foreign
key `ON DELETE SET NULL`: deleting the zone clears it (and the delete nudges the phone, as every zone save does).
**A future migration that rebuilds `device_zones`** (copy, drop, rename) runs with foreign keys on, so dropping the old
table would set every `weather_zone_id` to NULL without a word: such a rebuild must save the column first and restore
it after (server QA R2 of design 75).

## A Wi-Fi fix's check (design 131, migration 0176)

A Wi-Fi fix that no satellite fix or linked network confirms never starts an arrival.

- **Three classes** (`zones::FixClass::of(provider, check)`): `Coarse` (`COARSE_PROVIDERS`), `WifiAlone` (a
  `models::WIFI_PROVIDERS` fix, `vibb_wifi`/`vibb_apple`, without a check), `Fine` (the rest). The report's fixes carry
  `check` (`gnss`, `link`), stored as `device_locations.fix_check` only on a Wi-Fi provider and only those two words
  (`models::fix_check`); the shutdown's fix too (`PowerLocation.check`).
- **The rule** (`step`): a Wi-Fi fix alone surely inside never starts a pending side, never drops a pending outside and
  never seeds a zone (`seed` takes a `Fine` fix); it confirms a pending inside that a fine fix started from
  `CONFIRM_GAP` to `WIFI_CONFIRM_WITHIN` (10 min) after it - the satellites saw the approach. Outside it counts as a fine
  fix. The pending fix's class is read from its rows at its time, a fine one preferred (`pending_class`).
- **Rule 2: a link fix confirms a GPS-started arrival** (design 159 D10, D11, `docs/design/159-zone-detection-without-google.md`).
  A fix whose `fix_check` is `link` (`Fix.link`) that `fix_side` leaves unsure, with its **centre** inside (`d <= r`)
  of a zone that has an unblocked confirmed router (`State.confirmed_wifi`, `evaluate_stored` reads `zone_networks`),
  confirms a pending inside started by a GPS-backed fix (`State.pending_gps`) from `CONFIRM_GAP` to
  `WIFI_CONFIRM_WITHIN` after it - the crossing at the pending fix's time. It never starts, drops or seeds anything; a
  sure link fix stays a fine fix. GPS-backed (`zones::gps_start`): provider `gps`, or `fix_check = 'gnss'` (the owner's
  Q2, 2026-12-14); `fused`, a GLA `network` fix and a `link` fix never. From storage `pending_gps` is true only when
  every fine row at the pending time qualifies (`zones::pending_gps`; none - retention - false). Neither is a column.
  The phone mirrors the whole rule (`ZoneMirror`, `zones-and-power.md`) to send the fix the rule would act on.
- **"Here now"**: `FINE_ONLY` leaves out the Wi-Fi alone with the cell providers, so neither it nor its still re-send
  keeps "Here now" fresh.
- **Locate**: the fix row and the popup say "Wi-Fi estimate" / "Wi-Fi-anslag" (`locate.fix.wifi_estimate`) in place of
  the zone badge (`fix_badge`); a checked fix shows no word.
- **The count**: `zone_watch.wifi_disagreed` (0 when absent) through `wifi_disagreed_rise` as `mock_rise` does - one
  `phone_wifi_disagreed` line ("Wi-Fi and GPS disagreed", "{n} times ({total} in all)") at most every
  `WIFI_DISAGREED_LINE_EVERY` (24 h), the rises between summed; `devices.wifi_disagreed_logged`/`wifi_disagreed_at`,
  cleared at re-enrolment (`device_api::enroll`, `enrol_key`). No Attention row, no orange line (the owner,
  2026-11-24).
- **Locate's age and "Here now" can differ**: Locate's "Recent"/"Old" (`locate::Seen`) is how fresh the phone's newest
  fix is, of any class, while a zone's "Here now" needs a fine fix - so a phone indoors on Wi-Fi estimates can show a
  recent fix and no "Here now" at once. As intended.

## A zone's confirmed Wi-Fi (design 138, migration 0180)

`zone_networks.rs`, `docs/design/138-confirmed-zone-networks.md`. `zone_networks` holds one row per router address
(BSSID) a parent confirmed for a zone: the name and the multi-link address from the phone's report, `blocked_at` once
the phone saw that router far outside the zone; at most 16 a zone, blocked rows counted; the rows go with the zone.
**With family zones (design 135)** a row stays on the link (`zone_id` is the `device_zones` id, the id the phone's policy
names), but a confirmation is the family zone's: every write keeps the links of a family zone in step - a confirm
writes the router to every link, a remove takes the name from every link, a strike blocks the router on every link,
a move past the radius clears every link, and `zones::link` copies the zone's rows to a new link
(`zone_networks::copy_to_link`: per address the oldest unblocked confirmation's name, blocked when any copy is, at
most 16). So every phone that uses the zone is served the same routers, each under its own row ids (no schema change:
0180 is as built; 0182's fold copies each folded zone's routers to all its links the same way - a link's own rows
first, then unblocked before blocked, the oldest confirmation first, at most 16 - and blocks a router on every link
when one copy is blocked). An editor save makes its new links before it drops the unticked ones, so swapping the
phones keeps the routers; **unlinking the last phone of a zone drops its confirmations** (they live on the links). The
report's `zone_watch.wifi` (`{ssid, bssid, mld?}`, a named WPA2/WPA3 personal network, sent only while the policy has
zones) and `wifi_struck` (ids) are kept in their shape by `sanitize_zone_watch` (`clean_wifi`, `clean_struck`; a bad
one dropped alone; `ZONE_WATCH_MAX` 2048). The family zone's editor (`/zones/{zone_id}#zone-wifi`) lists each
confirmed name with Fjern..., offers Bekreft for the network of each linked phone's newest report with `wifi` (at most
an hour old, a report without it hides nothing; one row per router, the phone's name its quiet value, the form names
the phone as `phone`) when that
router isn't confirmed (the same name and the same router: the BSSID's first five octets or the multi-link address)
and that phone's newest fix isn't surely outside, and shows one orange line at most: "Sett et annet
sted" for a blocked row (revision 3 cut "Ukjent ruter": it invited confirming a router set up with the home's name
and password; a fix surely outside counts only from the last hour). `POST /zones/{zone_id}/wifi` confirms only what
the named phone's newest report says (the form's `bssid`/`mld` must match; the stored name is the report's; a phone
that doesn't use the zone lands on the group with no line, one surely outside on a fix under an hour with "The phone
is outside the zone now", `?wifi=outside`), a blocked row of that BSSID replaced by a new id; `.../wifi/{network_id}/delete` removes every row of
that name. Both land on `?wifi=saved|changed|full|outside#zone-wifi` (with `device` when the page came from a phone) and nudge
every phone using the zone; the log lines are `zone_wifi_confirmed` ("phone 3 (Telefon 1): Hjem", the phone whose
report it bound to) and `zone_wifi_removed` ("Hjem."). The status intake blocks a struck id of this phone's zones once,
and that router on the zone's other links (`block_struck`, the phone line `zone_wifi_blocked` with the zone's name),
and nudges every phone using the zone. A zone moved further than its old radius loses its rows (`moved_past_radius`,
the `zone_changed` detail "Wi-Fi removed"). The policy's `location_policy.zones[]` carries `networks` (unblocked rows, `{id, ssid, bssid, mld}`,
always present). The log never names a network or an address. Contract: `contracts/core/zone_networks.json`; tests
`tests::zone_networks` (two phones on one family zone: confirm, serve, relink, strike, remove, move),
`zone_networks::tests`.

## Zones shared by the family (design 135, migration `0182_family_zones.sql`; `docs/design/135-family-zones.md`)

Server only: no launcher code, no contract file, no change to the policy JSON. Needs phase D's 0181 first.

- **Data** (0182): `family_zones` (`name`, `latitude`/`longitude`, `radius_m`, `created_by`, `created_at`/
  `updated_at`) is the place. `device_zones` is the link: `device_id`, `zone_id` (FK, `ON DELETE CASCADE`; nullable in
  the schema because `ADD COLUMN` with a reference can't be `NOT NULL`, every write path sets it), the rule's state and
  cursor, `created_by`/`created_at` (who linked it, when); its `name`, circle and `notify_*` columns are dropped. Unique
  `(device_id, zone_id)` (`idx_device_zones_link`). `zone_alerts(admin_id, device_zone_id, arrive, leave)` - each
  parent's push switches per link, no row = both on (cascades with the link and the parent).
  `device_policy.weather_family_zone_id` (FK `ON DELETE SET NULL`).
- **The fold**: zones with the same name (ASCII `lower` and `trim`), the same centre and the same radius become one
  family zone, made from the group's oldest row; same-name zones elsewhere stay apart with their names (no rename, the
  owner's Q2). Each link keeps its id, state, cursor and `created_at`; the weather moves to the link's family zone;
  every switch that was off becomes a `zone_alerts` row for **every** parent, removed ones too (a `reset-2fa` restores
  them as they were). Nothing is judged again, nothing raised. No table rebuild (the weather's FK). The policy's
  `zones` are equal value for value (`tests::family_zones::migration_0182_folds_and_keeps_every_phone`).
- **Code**: `zones::list` joins the link to its family zone (`Zone.id` the link, `Zone.zone_id` the family zone;
  `notify_*` gone), `zones::links_of`, `zones::family`, `zones::family_zone`, `zones::FamilyZone`, `zones::link`
  (insert + `start_over`, never a replay). The rule, `evaluate_stored`, `policy_zones`, `served_interval_of`,
  `forget_sides` and the intake are unchanged and work on links. `MAX_ZONES` (10) caps links per phone,
  `MAX_FAMILY_ZONES` (50) the family (a family over it after the fold loses only Add Zone).
- **Every crossing is an event** (decision 7): `zones::event_of` no longer checks a switch. The push is filtered at
  queueing (`push::queue_as`, `ZONE_ALERTS_ON`): for a zone kind, no delivery to a subscriber whose `zone_alerts` row
  for the event's `params.zone_id` has that direction off. A retry re-sends what was queued; a switch turned off later
  recalls nothing; a removed parent gets nothing (`removed_at`, as every push); a new parent starts with every link on.
  Notify Me About's `push_zones` stays each parent's switch for all zones.
- **Editing a shared zone**: a moved centre or a changed radius runs `start_over` on every link of the zone in the
  save's transaction and nudges each phone; a rename changes the name only (no nudge: the name never reaches a phone).
  Every phone sees the new circle at its next sync, re-registers that fence and relearns its Wi-Fi zone link for it.
- **Unlink** deletes the link (state and alerts with it); **relink** is a new id and a silent first side. Neither
  touches the weather. **Delete** of a family zone cascades to its links, their alerts and the weather's
  `weather_family_zone_id`, and nudges the phones that used it. Past events stay until retention.
- **The weather** (`weather.rs` `cell_of`, `weather_page.rs`): the family zone's centre; the picker lists every family
  zone; the save checks the id against `family_zones`.
- **Names**: the rules (1-40, no `Cc`/`Cf`, unique in the family by `to_lowercase`) apply only to a new or changed name
  (decision 5); a migrated over-long or duplicate name saves other changes as it is.
- **Security log**: `zone_added` ("Hjem, 150 m"), `zone_changed` ("Hjem. Renamed from Home. Moved. Radius 150 -> 250
  m."), `zone_deleted` ("Hjem (Telefon 1, Telefon 2)" or "Hjem") - the family's lines, with no facts
  (`handlers::zones::family_line`: the log shows any fact that doesn't name a phone; `security.detail.zone.family_*`); `zone_linked`/`zone_unlinked` ("phone 3 (Telefon 1): Hjem",
  `security.detail.zone.link`, labels "Zone linked"/"Zone unlinked"). Never a coordinate. The old keys stay for old
  rows. An alert switch alone is the settings log's `settings_saved`.
- The pages are `pwa.md`, "Zones shared by the family". Tests: `tests::family_zones` (the migration, judging per phone,
  move/rename, unlink/relink/delete, the weather, the caps from both pages, the stale forms, the push filter),
  `tests::zones` (adapted), `handlers::zones::tests` (`a_save_writes_only_what_differs_from_the_page`), `jstest/zones.test.js`.
- The phone: nothing changes (`docs/notes/launcher/zones-and-power.md`): a policy zone's id is the phone's link to a
  family zone.

## Følg: a live location for a while (design 167, migration `0197_location_follows.sql`; `docs/design/167-live-location.md`)

- **The session** (`follow.rs`): a `location_follows` row, one live per phone (live = `ended_at IS NULL AND until_at >
  now`), started by a parent for 10, 30 or 60 min (`FOLLOW_MINUTES`), stopped early by any parent (`end_reason`
  `stopped`), ended by a switch to Off (`location_off`, in `update_location_policy`), or by time alone (no job). The
  start is one conditional `INSERT ... WHERE NOT EXISTS` a live one: two parents pressing at once get one session,
  the first press's length. No extend; one tap after the end starts a new one. State, not a command (D1): the policy
  carries it, so a missed nudge or a restart converges at the next sync; start and Stop nudge (`command_notify`).
- **The policy**: `location_policy.follow {id, until_ms}` only while a session is live and the mode isn't Off
  (`follow::policy_follow`), else absent - never `null` (`skip_serializing_if`), so `policy_json_keys_snapshot`'s
  fixture has none; `tests::location_follow` checks the key against `contracts/core/location_follow.json`.
- **The batches**: `POST /api/devices/follow` (`handlers::follow::batch`, device-api.md): fixes through
  `report_fixes` + `intake` unchanged (Off stores nothing, each fix once, the zones judged as usual - an arrival during
  a Følg is an arrival), only those captured inside the session's window (start - 1 min to end + 1 min), for 24 h
  after the end. Its answer is the second stop path: `on` with `until_ms`, or `over`. The daily storage budget
  (`retention::Budget::Locations`, 3000) holds: an hour of fixes every 15 s is 240.
- **The states** (`follow::state`, pure): `waiting` (no batch yet, under 2 min), `no_answer` (no batch yet, 2 min or
  more), `searching` (batches, no fix of the session yet, under 2 min into it), `live` (a fix and a batch, both under 2
  min old), `stale` (else), `over`, `none`; `follow::view` words them (the time left, the state's line, orange for
  `no_answer` and `stale`). The Locate row and `follow.json` are in `pwa.md`, "Locate's Følg row".
- **The parents hear of each start** (D13, as Regularly's, privacy review 2026-11-17 M2): `parent_events::location_follow`,
  kind `location_follow`, pushed to every parent at once (no switch), dedup key = the session's id, target Locate's
  `#follow`, "{parent} følger {phone} i {minutes} min". Stop and the end by time raise nothing. Security log:
  `location_follow_started` (the minutes) and `location_follow_stopped`, the phone in their detail; both routes in
  `settings_log::NOT_SAVES`.
- **Retention** (Q3): the session's fixes are ordinary `device_locations` rows under the phone's "Keep history for";
  the session rows (no coordinates) go with the history (by `until_at`) and at once under Off (`retention::prune`).
- Tests: `follow::tests` (the states at their edges, the words), `tests::location_follow` (start, serve, push once,
  Stop by another parent, Off refused and ending, the batches - another phone's 404, Off stores none, the window, the
  24 h -, `follow.json` by row id, the live row), `tests::locate_page` (the row's forms land on `#follow`).

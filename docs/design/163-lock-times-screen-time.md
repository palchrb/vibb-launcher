# Design 163: Lock Times and Screen Time - Device › Time Rules split in two

Status: design note, **revision 3**, 2026-12-17, branch `design-163` (from `main` 28f4f02f4). **Built** on branch
`lock-screen-time` (§14, as built), awaiting code QA. Nothing pending the owner: Q1 (D3) is answered (§11).
Revision 3 folds in the owner's answer to Q1 (2026-12-17, "b høres bra ut"): Today and the phone page's Screen Time
value show one number - what is left while a limit is set, what is used when there is none (D3).
Revision 1: d07e64076. Revision 2 (0b6d19b1c) takes the design QA of rev 1 (0 H, 1 M, 8 L, all taken; §13): the three Settings
footers that name the old page (M1), the tests that follow the moved forms (L1), the CI sentence (L2), the page key
`screen-time` (L3), the (i) "as set up for the phone" (L4), a shorter Week (i) (L5), the fallback zone's row value
(L6), the "Next:" line as a pure function (L7), the Screen Time tile's colour (L8); D3 rewritten for the owner's
answer.
PLAN's queue item "Time Rules / Screen Time split", approved 2026-12-16 and its mockup the same day (three boards on a
private Design canvas, not in the repo: the phone page's Settings, Lock Times, Screen Time). The owner: the phone page
("Telefon 1") got design 161's week card, which takes room on the summary, and Device › Time Rules mixes two things
under unclear words. So: the one "Time Rules" row becomes **"Lock Times"** (when the phone locks) and **"Screen Time"**
(how much, and what the child sees); the week card leaves the phone page for the Screen Time page; Quick Actions stay
as they are. Declined by the owner: a per-app "Still works" choice for the daily limit (§12).

Marks: **[code]** this repo at 28f4f02f4 (the launcher read for §2's D8, the rest server/PWA); **[mockup]** the
approved boards. Server/PWA only: no phone code, no API, no migration (D11).

## 0. Verdict

A move of sections between pages, two new row values and one new page; nothing new underneath. The server already
has every part: the Time page's groups (`device_time.html`), the week card (`screen_time::card`, design 161), the
kid's switch (`handlers::screen_time::kid_switch`), the Quick Actions' "Next:" line (`quick_actions::build`), the
setup warnings by page and anchor (`setup_status::warnings`). New:

1. **The phone page**: the Settings group's "Time Rules" row becomes "Lock Times" (value "Bedtime 21:00") and a new
   "Screen Time" row follows it (value "55 min left today", or "40 min today" without a limit); the `#screen-week`
   card and its script leave the page.
2. **Lock Times** = `GET /devices/{id}/time` (the route kept, D1): Now ("Locked by a rule": "No", the "Next: School
   08:15" line), Bedtime, Everyone's Rules, {name}'s Own Rules - the old page without its screen-time parts.
3. **Screen Time** = `GET /devices/{id}/screen-time` (new, `device_screen_time.html`): Today (Left, or Used without a limit), Week (161's
   card as it is), Daily Limit (with an (i) that says what still works), App Groups, For the Child ("Show on the
   phone").
4. **Every link that pointed at a moved section** points at the new page (§4's table), old Monday-report links
   included (D6); the usage-access line moves with the card (D7).

Size: server **S-M** (mostly moving markup and tests), contracts XS (two `features` rows' page and anchor, no reader's
code). No emulator rows (§10).

## 1. What the code says

- **Device › Time Rules [code].** `GET /devices/{id}/time` (`schedules::view_device_time` → `render_device_time`,
  `device_time.html`). Top notes (`warnings`): the screen-time record unreadable, storage full, the phone's clock, the
  phone's other zone. Sections: `#now` (rows "Time lock" = the badge words or "None" or "No report yet", and "Screen
  time" = `ScreenTime::text` "42 of 90 min today" with the sub-line "Includes 30 min extra"; footer: the old report's
  age, the parent-code (i)), `#bedtime`, `#everyone`, `#own-rules`, `#screen-time` (Daily Limit: the Own limit switch
  `section=limit`, the 7 limits `section=budget`, or "Limit for everyone"; no (i)), `#groups` (App groups, the usage
  access line `setup_warnings.at("groups")`), `#weekly-report` (161's kid switch).
- **The phone page [code].** `device_detail.html`: `#screen-week` (161's card, after `#quick`, before
  `#blocked-apps`; built only for an enrolled phone; a read error leaves it out, logged), the step's line
  `setup_warnings.at("screen-week")` (the page's only use of `setup_warnings`), `static/screen-week.js?v=2`. The
  Settings row `data-row="time"`: `time_value` = "Needs attention" (orange) for the ledger, storage full, the clock,
  a rule or the own limit that doesn't read; else the rule count ("3 rules") or "None" (`devices.rs:2826`).
- **The card's links [code].** `screen_time::card` builds `?st_week=…[&st_day=…]#screen-week` on
  `base = /devices/{id}` (`screen_time.rs:576`); `screen-week.js` swaps `a[data-st-link]` in place
  (`handySwap.refresh`, any path) and `replaceState`s the address.
- **Stored links [code].** `parent_events.target` is stored with the event (0078). `screen_week` events target
  `/devices/{id}?st_week=<monday>#screen-week` (`parent_events.rs:672`); `storage_full` targets `/devices/{id}/time`
  (`:645`). The Monday push carries the same URL. Attention targets (`attention.rs:496`): the ledger, storage full and
  the clock → `/devices/{id}/time`.
- **Setup features [code].** `setup_status::FEATURES` = `contracts/core/setup_steps.json`'s top-level `features`
  (`the_features_are_the_contracts`): `app_groups` → page `time`, anchor `groups`; `screen_week` → page `summary`,
  anchor `screen-week`. The `usage_access` step's features are `["app_groups", "lock_front", "screen_week"]`; on one
  page its line goes once, to the first of them in that order the parent has on (`warnings`, `setup_status.rs:1505`).
  The launcher reads the contract's `features` rows by **key only** (`SetupStepsTest:64`); a step's own `features`
  list it compares in order (`:56`).
- **"Next: School 08:15" [code].** `quick_actions::build` (`:340-366`): the schedule's next start within 24 h from
  the policy and the phone's clock (`lock_now::next_start`, the running pauses), "tomorrow" and "(phone's time)" as
  needed, none while a rule is turned on now. Only the "Turn on rule" tile shows it.
- **The words [code].** `device.page.time` ("Time Rules"/"Tidsregler") names the page and the back links of the
  bedtime, rule and group editors. `device.time.lock` ("Time lock"/"Tidslås") is also About This Phone's diagnostics
  row (`device_pages.rs:962`) - it stays there. `settings.time_rules.budget_info` is Settings › Daily Limit's (i)
  (`schedule_budget.html`): "Calls don't count. When it's used up, only calls and the contacts' message apps still
  work." `i18n::tests::every_key_is_used` fails on a key left behind.
- **What still works when the day's time is used up [code, launcher].** `decideTimeLock` (`TimeRules.kt:243-274`):
  the used-up budget alone locks with `callsAllowed = true` and `usableApps = messagingApps + musicApps` -
  `messagingAppPackages` (the contacts' messaging apps and the default SMS app, `TimeRulesRuntime.kt:173`) and the
  Vibb music app with our signer (`MusicTrust.installed`, security review S-L8); `calendarUsable` is false under the
  budget alone. `LockActivity.render` → `timeLockRows`: the phone book while calls are managed, Meldinger while calls
  are allowed and Home shows its tile (`messagesUsableUnder`), the usable apps, and always Emergency call; a ringing
  alarm's row first. What doesn't count (`ScreenTime.kt:266-299`): the phone book, our in-call screen, the lock, Vibb
  Settings, and listening in the music app (playing, in front). So the existing (i) leaves out Meldinger, music and
  emergency calls, and "only calls" is wrong.

## 2. Decisions

- **D1 - Lock Times keeps `/devices/{id}/time`; Screen Time is `/devices/{id}/screen-time`.** Lock Times keeps the
  page's first four sections, their ids and every link to them (the rule switches, the bedtime and rule editors,
  Settings › Time Rules' phone rows, `#own-rules`, `?notice=bedtime_removed#bedtime`): nothing to move. What moves is
  what changes page anyway. The app-group editor keeps its routes (`/devices/{id}/time/groups/new`, `…/{gid}`,
  `…/{gid}/delete`): a path the parent never reads, and renaming it moves three routes and their tests for nothing;
  only its back link and its delete's landing change (§4). `/devices/{id}/screen-time` doesn't clash: everyone's limit
  is `/schedules/screen-time`, the kid's switch `POST /devices/{id}/screen-week/kid` (kept).
- **D2 - The Screen Time page's ids**: `#today` (new), `#screen-week` (the card's own, kept so its links, the setup
  anchor and the Monday target keep their fragment), `#screen-time` (Daily Limit, kept: its two forms' actions don't
  change), `#groups` (kept), `#for-child` (was `#weekly-report`; the heading changed, so the id follows).
- **D3 - Today is one number** (the owner, Q1, 2026-12-17: "b høres bra ut"). Today and the phone page's "Screen
  Time" value read the daily limit's count (`time_state.used_minutes`, the number the phone enforces, as the Quick
  Actions tile), never 161's screen-on total. **With a limit, only what is left**: Today's "Left" ("55 min", "Used
  up"), the phone page "55 min left today" (`device.summary.qa.left`) or "Used up today"
  (`device.summary.qa.used_up`) - the tile's own words. **Without a limit, only what is used**: Today's "Used"
  ("40 min"), the phone page "40 min today". So the page never shows the limit's "used" beside the Week's today bar
  (161's count: all screen-on time, calls included); the Week's (i) says the limit counts differently (L5).
- **D4 - Lock Times' Now says only what a rule does.** "Locked by a rule": the badge words while a rule (or a rule
  turned on now) locks - "School until 14:00 · calls off" as today; **"No"** when nothing locks **or** only the used-up
  daily limit does (the badge's `name_key == devices.status.lock.screen_time`; that is Screen Time's "Left: Used up",
  never a rule); "No report yet" without a report. While the row says "No", the footer's first line is the Quick
  Actions' "Next: School 08:15" (the same function, D10); under a rule it is absent. The report's age line (old
  reports only) and the parent-code (i) stay below it.
- **D5 - The phone page's two row values.**
  - **Lock Times**: "Needs attention" (orange, as today) for the phone's clock or a rule in force that doesn't read;
    else **"Bedtime 21:00"** - the phone's bedtime window starting today (Phone Setup's zone, the bedtime rule's
    window for today's weekday); else, on a day without one or a phone without a bedtime, today's value: the rule
    count ("3 rules") or "None". One quiet value, no lock state (Quick Actions say what holds now).
  - **Screen Time**: "Needs attention" (orange) for the screen-time record unreadable, storage full, or the own limit
    that doesn't read (the three warnings that now live on that page); else D3's one number: with a limit **"55 min
    left today"** / "Used up today"; without one **"40 min today"** (`devices.status.screen.today`, the Devices list's
    words; in Phone Setup's fallback zone, where `ScreenTime.day` is set, "40 min on 13 Oct",
    `devices.status.screen.on_day`); no value when there is no count for today (no report
    today, or no limit and nothing used - `time_state::screen_time` is `None`). Usage access off is not an orange value
    here: Attention already counts it (161 D20), as the old row never showed setup lines.
- **D6 - Old Monday-report links still land on the week.** The `screen_week` target becomes
  `/devices/{id}/screen-time?st_week=<monday>#screen-week`. Events raised before (stored rows, pushes already on a
  parent's phone) carry the summary's URL: `GET /devices/{id}` with `st_week` in its query answers **303** to
  `/devices/{id}/screen-time?st_week=…[&st_day=…]` (the browser keeps the request's `#screen-week` across a redirect
  without one). A few lines in the summary's handler, no data migration: the server's data is real and a migration
  file is frozen; the redirect costs nothing to keep. Old `storage_full` rows (`/devices/{id}/time`, no fragment) land
  on Lock Times - residue, the next day's event points right.
- **D7 - The usage-access line goes to the Week, once.** Both features move to the new page with one anchor:
  `app_groups` → page `screen-time`, anchor `screen-week`; `screen_week` → page `screen-time`, anchor `screen-week`
  (the page key is the sub-page's path segment, `/devices/{id}/<page>`, as `Feature.page`'s doc says; L3).
  With `app_groups` at `#groups` the step's line would sit at App Groups (below Daily Limit) whenever groups exist and
  the card above it would show "–" days unexplained; one anchor puts it on the card in both cases. The groups' own
  "Can't count" value and its (i) (`device.groups.cant_count_fix`) still say it at a group. The step's `features`
  list (which the launcher compares in order) doesn't change: only the two `features` rows' `page` and `anchor`, which
  the launcher doesn't read (§1). The Week section renders its line whether or not the card is built.
- **D8 - The Daily Limit (i) names what still works** (verified, §1): calls, Meldinger, the contacts' message apps,
  music, and emergency calls; calls and listening to music don't count. One key for both places that explain the limit
  (Settings › Daily Limit and the phone's Daily Limit): `settings.time_rules.budget_info`, its words fixed (§5). Kalender
  is not named: it stays only under a rule that allows it, never under the used-up limit alone. The list is the
  general case, worded "as set up for the phone" (L4): the phone book and the contacts' message apps only while calls
  are managed (`messagingAppPackages` is empty without call rules, `MessageButtons.kt:101-102`; the phone book row,
  `TimeLockModel.kt:133`), Meldinger only while Home shows its tile, music only the signed Vibb app when installed. One
  sentence for every phone, not a per-phone list (Words in the UI: say it once, short).
- **D9 - The kid's switch**: heading "For the Child", switch "Show on the phone", the (i) from the mockup; the column,
  route and handler stay (`device_policy.screen_time_kid`, `POST /devices/{id}/screen-week/kid`, `kid_switch`); only
  its landing changes (`/devices/{id}/screen-time#for-child`). Off is a choice: no line.
- **D10 - One "Next:" line, two readers, no extra reads** (L7). The next-start block of `quick_actions::build`
  (`:340-366`) becomes a pure function in `quick_actions.rs`:
  `pub(crate) fn next_rule_line(zone: &Zone, rules: &[TimeRuleRow], local_pauses: &[(Option<i64>, NaiveDateTime)],
  tz: Option<Tz>, now_local: Option<NaiveDateTime>) -> Option<String>` - the next start within 24 h, "tomorrow" and
  "(phone's time)" as now, over exactly what `build` has already read. `build` calls it only while no rule is turned
  on now (`on_line` is `None`), as today; the summary reads nothing more. The pause rows → `local_pauses` step
  (`:294-303`) becomes `pub(crate) fn local_pauses(rows, tz)` beside it. Lock Times reads `lock_now::running` and the
  running rule pauses itself (two queries, on that page only), skips the line while a rule is turned on now, and
  calls the same two functions. Same words, same rule; the line's cases are unit tests of the pure function.
- **D11 - Nothing on the phones.** No launcher or music code, no API, no policy key, no migration. The one file in
  `contracts/` that changes is `core/setup_steps.json`'s two `features` rows (D7) - data only the server reads by
  page and anchor; the launcher's `SetupStepsTest` compares the feature keys, which stay. A push to
  `contracts/core/` starts `server-ci` and `launcher.yml` by their path filters (not `music.yml`, whose filter takes
  only `contracts/music/` and `contracts/shipped/bridge-aidl/`; L2); the launcher build passes unchanged. Android
  versions: nothing to check, no phone behaviour changes.
- **D12 - The Own Rules (i) stays as today**, not the mockup's "Calls to the contacts you allow and emergency calls
  still work": a rule can turn calls off (`callsAllowed` per rule), so that sentence would be wrong for those; today's
  "They apply as well as everyone's rules that are on." and "Emergency calls always work." are right.
- **D13 - The card moves as it is** (the owner: "moved as-is"): week nav, numbers, bars, legend, Groups, Most used, its
  (i), its empty states. Its heading becomes "Week". A read error now answers the page's 500 (`read_failed_in`), as
  every other read on a page of its own does; on the summary it was left out so the summary stood.

## 3. The pages

### 3.1 The phone page (`device_detail.html`, `handlers::devices`)

- `#screen-week` removed, with the `screen_week` and `setup_warnings` fields, `screen_week_card` (moves to the new
  page's handler), its read of the app logos and own names, and the `screen-week.js` script tag.
- Settings group, where "Time Rules" was (after Music, before Calendar):
  - **Lock Times** - `href="/devices/{id}/time"`, `data-row="time"` (kept), the clock tile (`tile-indigo`), D5's value.
  - **Screen Time** - `href="/devices/{id}/screen-time"`, `data-row="screen-time"`, **`tile-orange`** with a
    bar-chart glyph (three rounded bars in the 17 px box, as the mockup), D5's value. Not the mockup's teal (L8):
    Calendar, the row below, is `tile-teal`, and teal's nearest other (`tile-green`, #3A7552) is too close to it;
    orange (#B4532C, the identity's peach) sits between indigo (Lock Times) and teal (Calendar) and is two rows from
    Home's orange. Calendar keeps its colour.
- `GET /devices/{id}?st_week=…` → 303 (D6). Nothing else on the page changes; Quick Actions, the ask cards (`#ask`,
  `#ask-g{gid}`, `#ask-login`) and their answer route stay.

### 3.2 Lock Times (`device_time.html`, `schedules::render_device_time`)

Band title "Lock Times" (`device.page.time`, new words), back to the phone. Top notes: the clock and the other zone
only (the ledger and storage full move, §3.3). Sections, ids as today:

1. `#now` "Now": one row "Locked by a rule" (D4). Footer: the "Next:" line (D4, D10), the old report's age line, the
   parent-code (i) - each as today but the first.
2. `#bedtime`: as today.
3. `#everyone` "Everyone's Rules": switches, "Change everyone's rules", its (i) - as today.
4. `#own-rules` "{name}'s Own Rules": rows, "Add Rule…", the notices, its (i) - as today (D12).

The template struct loses `screen`, `own_limit`, `everyone_limit`, `budget*`, `groups*`, `group_notice`,
`setup_warnings` (the page has no feature now) and `screen_time_kid`; it gains `next: Option<String>` (D10).

### 3.3 Screen Time (`device_screen_time.html`, new; `handlers::screen_time::view_page`)

`GET /devices/{id}/screen-time`; `render_page(state, id, query, entered, lang)` beside it, which
`schedules::save_device_schedule`'s refused `budget` save calls (400, as typed, as it called `render_device_time`).
It reuses `schedules::{budget_inputs, budget_entered, budget_summary, group_rows, RefusedBudget}` (made
`pub(crate)` where they aren't) and the card's builder. Band "Screen Time", back to the phone. Top notes: the
screen-time record unreadable, storage full (as on today's Time page). Sections:

1. `#today` "Today" - only when `time_state::screen_time` has a count for today (else the group is absent, as the old
   row was), one row (D3): with a limit **Left** "55 min", or "Used up" once used ≥ the limit (quiet: a reached limit
   is not wrong), its sub-line "Includes 30 min extra" while the report has extra minutes; without a limit **Used**
   "40 min" (`display_time::duration`; in Phone Setup's fallback zone "40 min on 13 Oct",
   `devices.status.screen.on_day`). Footer: the old report's age line, as Lock Times'.
2. `#screen-week` "Week" - the step's line (D7), then 161's card as it is (D13); a phone not enrolled (no card)
   shows the card's empty row "No data yet". `screen-week.js?v=2` at the page's end (`data-swap-ready`). The card's
   `base` becomes `/devices/{id}/screen-time`.
3. `#screen-time` "Daily Limit" - as on today's page (the corrupt-limits alarm, the Own limit switch, the 7 limits and
   Save with its flash, or "Limit for everyone"), plus a footer (i) with `settings.time_rules.budget_info` (D8).
4. `#groups` "App groups" - as today without its `setup_warnings` line (D7): rows, "Add group", the flash, its (i).
5. `#for-child` "For the Child" - the switch "Show on the phone" (auto-save, no sub-line) and its (i) (D9).

Every form here answers at its own group (§4): a save never lands at the top.

## 4. Links and anchors that move

| Where | Today | After |
|---|---|---|
| Own limit switch (`POST /schedules/device/{id}`, `section=limit`) | `/devices/{id}/time#screen-time` | `/devices/{id}/screen-time#screen-time` |
| The 7 limits (`section=budget`) | `/devices/{id}/time?saved=budget#screen-time` | `/devices/{id}/screen-time?saved=budget#screen-time` |
| A refused limits save (400) | renders Device › Time | renders Screen Time |
| A group's delete, a group gone (`app_groups::to_groups`) | `/devices/{id}/time?notice=…#groups` | `/devices/{id}/screen-time?notice=…#groups` |
| The group editor's back (`device_group.html`) | `/devices/{id}/time#groups`, "Time Rules" | `/devices/{id}/screen-time#groups`, "Screen Time" |
| The kid's switch (`kid_switch`, the form's action) | `/devices/{id}/time#weekly-report` | `/devices/{id}/screen-time#for-child` |
| The card's ‹ › and bars (`screen_time::card`, `data-st-link`) | `/devices/{id}?st_week=…[&st_day=…]#screen-week` | `/devices/{id}/screen-time?st_week=…[&st_day=…]#screen-week` |
| The Monday report (`parent_events::Phone::screen_week`, its push) | `/devices/{id}?st_week=<monday>#screen-week` | `/devices/{id}/screen-time?st_week=<monday>#screen-week` |
| Old Monday links (stored rows, delivered pushes) | the summary | 303 to the line above (D6) |
| Storage full (`parent_events::Phone::storage_full`) | `/devices/{id}/time` | `/devices/{id}/screen-time` |
| Attention: the ledger, storage full (`attention.rs`) | `/devices/{id}/time` | `/devices/{id}/screen-time` |
| Attention: the clock | `/devices/{id}/time` | unchanged (Lock Times) |
| Setup feature `app_groups` (server + contract) | page `time`, `#groups` | page `screen-time`, `#screen-week` (D7) |
| Setup feature `screen_week` (server + contract) | page `summary`, `#screen-week` | page `screen-time`, `#screen-week` |
| The Settings footers that name the page (`settings.time_rules.{rules,when,budget}_footer`) | "Time Rules page" / "Time page" | "Lock Times page", "Screen Time page" (§5, M1) |
| `screen-week.js` | the summary | the Screen Time page |
| The phone page's Settings | one row to `/time` | `/time` and `/screen-time` |

Unchanged: `/devices/{id}/time` and its `#now`, `#bedtime`, `#everyone`, `#own-rules`; the rule switch
(`/devices/{id}/time/rules/{rule_id}` → `#everyone`/`#own-rules`); Remove Bedtime (`?notice=bedtime_removed#bedtime`);
the bedtime editor's and the rule editor's back to `/devices/{id}/time` (their label is `device.page.time`, now "Lock
Times"); an own rule's delete (`?notice=deleted#own-rules`); Settings › Time Rules' phone rows; the group editor's
routes and its own saves (`?saved=1#group`); the Quick Actions tile `?open=time#quick` (a sheet on the summary); the
ask cards and `/devices/{id}/time-request/answer`; the time-request push targets (`#ask`, `#ask-g{gid}`).
`settings_log::NOT_SAVES`: nothing to add (no new POST); the Security Log's `settings_saved` page comes from the
redirect's path, so the limit and kid saves now log `/devices/{id}/screen-time`. No launcher, music or contract
reader holds a PWA URL (grepped).

## 5. Words (nb / en)

Checked against "Words in the UI": headings of a word or two, no sub-line under a switch or choice, explanations only
behind the (i), quiet values for states that are as they should be ("No", "Used up", "Bedtime 21:00"), orange only for
what is wrong (the existing "Needs attention" and notes), the parent's choice (the kid's switch off, no own limit)
never a warning. Nothing on the kid's phone changes.

| Key | en | nb | |
|---|---|---|---|
| `device.page.time` | Lock Times | Låsetider | words changed |
| `device.page.screen_time` | Screen Time | Skjermtid | new |
| `device.time.locked_by_rule` | Locked by a rule | Låst av en regel | new (`device.time.lock` stays: About This Phone) |
| `device.time.not_locked` | No | Nei | new |
| `device.summary.value.bedtime` | Bedtime {at} | Leggetid {at} | new |
| `devices.status.screen.today` | {used} today | {used} i dag | reused (the row's value without a limit) |
| `device.summary.qa.left` | {left} left today | {left} igjen i dag | reused (the row's value with a limit, D3) |
| `device.summary.qa.used_up` | Used up today | Brukt opp i dag | reused (the row's value, limit used up) |
| `device.summary.qa.next` | Next: {rule} {at} | Neste: {rule} {at} | reused (Lock Times' footer) |
| `device.screen_time.today` | Today | I dag | new |
| `device.screen_time.used` | Used | Brukt | new (Today without a limit) |
| `device.screen_time.left` | Left | Igjen | new |
| `device.screen_time.used_up` | Used up | Brukt opp | new |
| `device.screen_week.title` | Week | Uke | words changed (the card's heading) |
| `device.screen_time.for_child` | For the Child | For barnet | new (was `device.weekly_report.title`) |
| `device.screen_time.show_on_phone` | Show on the phone | Vis på telefonen | new (was `device.weekly_report.kid`) |
| `device.screen_time.for_child_info` | A Screen Time page in the phone's Settings, and a quiet notice about last week each Monday. | En Skjermtid-side under Innstillinger på telefonen, og et stille varsel om forrige uke hver mandag. | new (was `device.weekly_report.info`) |
| `settings.time_rules.budget_info` | Calls and listening to music don't count. When it's used up, calls, Messages, the contacts' message apps and music still work, as set up for the phone, and emergency calls always do. | Anrop og musikklytting teller ikke. Når den er brukt opp, virker fortsatt anrop, Meldinger, kontaktenes meldingsapper og musikk, slik telefonen er satt opp, og nødanrop virker alltid. | words fixed (D8, L4); both Daily Limits |
| `device.screen_week.info` | Time with the screen on and the phone unlocked, calls included. The daily limit counts differently, so the numbers can differ. Days are kept 12 weeks. | Tid med skjermen på og telefonen låst opp, samtaler med. Dagsgrensen teller annerledes, så tallene kan være ulike. Dagene lagres i 12 uker. | words cut (L5): the Daily Limit (i) on the same page says what the limit counts; the old "exempt apps" claim was wrong (`screenTimeCounts` has no such exemption) |
| `settings.time_rules.rules_footer` | Each rule is on for every phone until it is switched off on that phone's Lock Times page. | Hver regel er på for alle telefoner til den slås av på telefonens Låsetider-side. | words changed (M1; Settings › Time Rules) |
| `settings.time_rules.when_footer` | … A night past midnight goes in Bedtime, on each phone's Lock Times page. | … En natt over midnatt hører hjemme under Leggetid, på hver telefons Låsetider-side. | last sentence changed (M1; the rule editor), the rest as is |
| `settings.time_rules.budget_footer` | A phone with Own limit on has its own, on its Screen Time page. | En telefon med Egen grense på har sin egen, på telefonens Skjermtid-side. | words changed (M1; Settings › Daily Limit, beside `budget_info`): the own limit hangs on the Own limit switch, not on own rules |

Removed (no reader left; `every_key_is_used`): `device.time.screen_time`, `device.weekly_report.title`,
`device.weekly_report.kid`, `device.weekly_report.info`. Kept as they are: "Now"/"Nå", "Bedtime"/"Leggetid",
"Everyone's Rules", "{name}'s Own Rules", "Change everyone's rules", "Add Rule", "Daily Limit"/"Daglig grense", "Own
limit", "Limit for everyone", "App groups"/"Appgrupper", "Add group", "Includes {extra} extra", "No report yet", every
`device.screen_week.*` but the title and the (i), every (i) of Lock Times. "Messages" in the (i) is the PWA's name for
Meldinger (`device.screen_week.vibb.messages`); a parent's own name for it is not looked up here (one sentence for
every phone). A grep of `en.json` for "Time Rules page", "Time page" and "Tidsregler-side" after the build finds none
(the global Settings › Time Rules keeps its name, §12).

## 6. What shows when

| State | Phone page | Lock Times | Screen Time |
|---|---|---|---|
| Phone not set up (no report) | Lock Times: "Bedtime 21:00"/count/"None"; Screen Time: no value | Now "No report yet", no Next | no Today; Week "No data yet"; Daily Limit, App groups, For the Child as usual |
| No limit, nothing used today | Screen Time: no value | - | no Today |
| No limit, used | "40 min today" | - | Today: Used only |
| Limit, time left | "55 min left today" | "No" + Next | Today: Left "55 min" only (+ "Includes … extra") |
| Limit used up | "Used up today" | "No" + Next | Today: Left "Used up" only |
| A rule locks | unchanged | badge words, no Next | unchanged |
| 161 sent nothing yet | - | - | Week "No data yet" (grey) |
| Usage access off | Attention (as today) | - | the step's orange line at the Week (D7) |
| Record unreadable / storage full | Screen Time "Needs attention" | - | the note at the top |
| Clock off / unchecked | Lock Times "Needs attention" | the note at the top | - |
| Own limits don't read | Screen Time "Needs attention" | - | the alarm in Daily Limit |
| A rule doesn't read | Lock Times "Needs attention" | the rule's row in red, as today | - |
| No groups | - | - | App groups: "Add group" only; the card one tone, no legend |
| Kid's switch off | - | - | the switch off, nothing else |

## 7. Tests (lean)

Server, in the existing files (no new test module):
- `tests::time_pages`: Lock Times' title and band ("Lock Times · Anna"); Now reads "Locked by a rule" / "No" with the
  "Next:" line, a rule's badge without it, **the used-up limit reads "No"**; the page has no `#screen-time`,
  `#groups`, `#today`, `#for-child`; the refused budget save renders Screen Time (400) with the field's error.
  **`every_form_on_the_time_pages_returns_to_its_group`**: its `pages` list (`:519-528`) gains
  `/devices/{id}/screen-time` - without it the limit, budget and kid forms are never posted and the test still passes
  (it posts only the forms it finds; L1) - and its `weekly-report` arm (`:582-585`) becomes `for-child` on the new
  page.
- `tests::time_rules` (`:193`): the Own limit switch lands on `/devices/{id}/screen-time#screen-time`.
- `tests::screen_time`: the card's states (`the_card_states`) on `/devices/{id}/screen-time` and its links' base; the
  summary has no `#screen-week`; **`/devices/{id}?st_week=…&st_day=…` answers 303 to the Screen Time page with both**;
  Today's one row (D3): with a limit Left ("55 min", "Used up", the extra line) and no Used; without one Used and no
  Left; no Today without a count; the kid's switch lands `#for-child`; the page's sections in order.
- `tests::app_groups` (`:69`, `:424`, `:841` read `#groups` through `Section::Time`; they move to
  `Section::ScreenTime`): the usage-access line on Screen Time at `#screen-week`, none at `#groups`; a group's delete
  lands `/screen-time?notice=group_deleted#groups`.
- `tests::devices_list` (`:375-378`, "Device › Time's warnings sit at its top: the page answers"): GETs
  `/screen-time` too.
- The phone page's two rows (`tests::devices_list` or `time_pages`): "Bedtime 21:00" on a bedtime day, the rule count
  on a day without one, "Needs attention" on Lock Times for the clock and on Screen Time for storage full; "55 min
  left today" and "Used up today" with a limit, "40 min today" without, and "40 min on 13 Oct" in the fallback zone
  (L6).
- Targets: `attention.rs`'s `target("screen-time-record")`, `parent_events`' `storage_full` and `screen_week` tests;
  `notifications.rs:1115` reads the storage-full note on Screen Time; `clock_skew.rs` keeps it on Lock Times.
- `quick_actions`: `next_rule_line` as a pure function (unit: a start today, tomorrow, another zone's "(phone's
  time)", a pause that moves it, none within 24 h); the tile's line unchanged (the existing `lock_now` tests).
- `setup_status::the_features_are_the_contracts` over the edited contract; `tests::shell` and `tests::mod`'s
  `Section` gain the new page (`Section::ScreenTime`); `i18n_pages::nb_pages_have_no_english` gains `/screen-time`;
  `i18n.rs`'s template list gains `device_screen_time.html`; `pages_restore_scroll_after_auto_save` and the i18n tests
  as they stand.

No launcher or music test changes (`SetupStepsTest` reads the feature keys, unchanged).

## 8. Files

`server/templates/device_detail.html`, `device_time.html`, `device_screen_time.html` (new), `device_group.html`;
`server/src/handlers/devices.rs` (rows, the `st_week` redirect, the card's builder out), `schedules.rs` (Lock Times'
render, the limit's redirects and refusal, helpers `pub(crate)`), `screen_time.rs` (the page, the kid's landing),
`app_groups.rs` (`to_groups`), `quick_actions.rs` (`next_rule_line`, `local_pauses`); `server/src/main.rs` (the route),
`screen_time.rs` (the card's `base`), `parent_events.rs` (two targets), `attention.rs` (targets), `setup_status.rs`
(two features), `i18n.rs` (template list), `i18n/{en,nb}.json`; tests as §7. `contracts/core/setup_steps.json` (two
`features` rows), `contracts/README.md` (the row's designs gain 163). No `style.css` change (the card's `.st-*`
classes and the rows are page-independent; `tile-orange` exists). The three Settings footers (§5, M1) are words only:
`schedules.html`, `schedule_rule.html` and `schedule_budget.html` don't change. Docs: `docs/notes/server/time-rules.md` (Device ›
Time Rules → Lock Times and Screen Time, the redirects, Attention), `pwa.md` (161's card and "Ukesrapport" → the
Screen Time page; the phone page's Settings), `setup-status.md` (the two features), `notifications.md` (the Monday
target, D6).

## 9. Design 162 (Husk!, building in `parent-notes`)

162 changes the phone page's `#quick` (a fourth tile, the grid to two columns), `quick_actions.rs` (`notes`, `open`),
`devices.rs` (the sheet's data), `style.css` (`?v`), the i18n files and migration 0195. 163 touches the same
template (other sections: the card below `#quick`, the Settings rows), `devices.rs` (other blocks), `quick_actions.rs`
(D10's extraction of the next-start block, which 162 doesn't edit) and the i18n files. **163's build branches from
`main` after 162 merges**, so it starts on 162's code and conflicts can't arise; no migration and no `style.css` change
here, so no number or `?v` to coordinate. The mockup's Quick Actions already show 162's four tiles.

## 10. Size, build, PWA checks

**Size:** server **S-M** - one new template made of moved markup, one page handler, two row values, one redirect,
D10's extraction, targets and redirects in seven places, ~18 keys, and the tests that follow the sections (the
larger part). Contracts XS. No migration, no launcher/music change, one server release (a minor bump; no app needs it,
so no `min_server` change).

**PWA check list** (a local `cargo run` with a seeded family, a browser at 360 px; no emulator - no phone behaviour
changes):
1. The phone page: the two rows and their values (a bedtime day, a day without, "Needs attention" for each side); no
   week card; Quick Actions as 162 left them.
2. Lock Times: "No" + "Next: …"; a rule turned on now from Quick Actions shows its badge and no Next; a rule's switch
   lands at its group.
3. Screen Time: Today's rows with a limit and extra time; ‹ › and a bar tap swap in place (address replaced, no
   jump, Back leaves the page); the Own limit switch, Save of the limits (flash), a refused limit (field error), a
   group's delete (flash at App groups), the kid's switch - each lands at its own group, never the top.
4. An old Monday link (`/devices/{id}?st_week=<monday>#screen-week`) opens the Screen Time page at the week.
5. Usage access off (a seeded report): one orange line at the Week, none at App groups; Attention's rows for storage
   full and the clock open the right page.
6. All of it in nb (`?lang=nb`) and en; the Daily Limit (i) on both Daily Limit pages.

## 11. Questions for the owner

- **Q1 (D3) - answered 2026-12-17** ("b høres bra ut"): one number for today - "Left" while a limit is set, "Used"
  only when there is none, the phone page's value the same. Taken in D3, §3.3, §5, §6, §7.

Decided here, for the owner to know: the Lock Times row shows tonight's bedtime, falling back to the rule count (D5);
the usage-access line sits at the Week, not at App groups (D7); the Own Rules (i) keeps today's words, not the
mockup's, because a rule can turn calls off (D12); the Screen Time tile is orange, not the mockup's teal, so it doesn't
repeat Calendar's below it (§3.1).

## 12. Not in scope

- A per-app "Still works" choice for the daily limit (declined by the owner, 2026-12-16).
- Settings › Time Rules (`/schedules`, everyone's rules and everyone's daily limit) keeps its name and layout.
- Renaming the app-group editor's routes (D1) or the kid's switch route.
- Anything on the kid's phone (the Skjermtid page, the Monday notice, the time-rule screen).

## 13. Design QA of rev 1 (2026-12-17, on d07e64076: 0 H, 1 M, 8 L, all taken in rev 2)

| # | Finding | Taken |
|---|---|---|
| M1 | Three Settings footers name "Time Rules page" / "Time page" (`rules_footer`, `when_footer`, `budget_footer`) | §5: new words, "Lock Times page" / "Screen Time page"; `budget_footer` says Own limit, not own rules |
| L1 | Tests §7 didn't name: the form-landing test's page list, `time_rules.rs:193`, `app_groups.rs` via `Section::Time`, `devices_list.rs:375` | §7 |
| L2 | A push to `contracts/core/` doesn't start the music CI | D11 reworded |
| L3 | Page key `screen_time` against `Feature.page`'s doc (the path segment) | `screen-time` (D7, §4) |
| L4 | The (i) promises more than a phone without managed calls gives | "as set up for the phone" / "slik telefonen er satt opp"; D8 names the conditions |
| L5 | Two (i)s on one page describe what the limit counts; "exempt apps" wrong | `device.screen_week.info` cut to "The daily limit counts differently…" (§5) |
| L6 | The row value in Phone Setup's fallback zone | `devices.status.screen.on_day` (D5) |
| L7 | `next_rule_line` read the database again on every summary | a pure function over what `build` read; Lock Times reads its own (D10) |
| L8 | `tile-teal` repeats Calendar's below it | `tile-orange` (§3.1) |
| Owner | D3's two "today" numbers | Q1, answered in rev 3: one number (D3) |

## 14. As built (2026-12-17, branch `lock-screen-time`)

Built as §1-§8 say, on `main` after design 162 merged; 162's code needed no change (D10's extraction is the
next-start block only; the notes tile, the two-column grid and `build`'s notes input are untouched). Small
deviations, none visible:

- `quick_actions` also gains `pause_rows(db, device_id)` (the running pauses' query, so Lock Times doesn't copy its
  SQL) beside `local_pauses` and `next_rule_line`; `schedules::old_report` is the report-age footer both pages share.
- The card's builder is `handlers::screen_time::week_card` (was `devices::screen_week_card`).
- `time_state::ScreenTime::text` and its four keys `device.time.screen.*` ("42 of 90 min today") are removed with the
  old "Screen time" row - no reader left (`every_key_is_used`); §5's removed list didn't name them.
- Code QA (0 H, 0 M, 7 L, all taken): one `quick_actions::left_words` for the tile and the phone page's row; in Phone
  Setup's fallback zone a limit's words name the phone's day too ("55 min left on 13 Oct", "Used up on 13 Oct", new
  keys `device.summary.value.left_on_day`/`used_up_on_day`; Today's "Left" "55 min on 13 Oct"); Lock Times' row shows
  the Quick Actions' "Skole on until 14:00 · waiting" (`quick_actions::on_line`, plain, no Next) while a rule turned
  on now has no badge yet; tests for the group editor's back link, the 303's encoding and `st_day` alone, and the
  storage-full and clock Attention targets.
- `tests::app_groups`: a group with no limit on any day no longer means "no line" - the usage access line is the
  Week's now (`screen_week` is always on, D7), so that case checks only that App groups has none.


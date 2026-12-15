# Design 161: Screen time history and the Monday report

Status: design note, **revision 3**, 2026-12-15, branch `design-161c` (from `main` 2efa14ee9). Not built. The owner's
questions are answered (§13): **ready to build**.
Revision 1: ca84096a1. Revision 2 (f51707f84) takes the design QA of rev 1 (0H 7M 12L, test gaps and nits, all taken;
§15) and records Q1 and Q2 of rev 1 as settled by the approved mockups (D22, D23). Revision 3 folds in the owner's
answers to Q3-Q6 (2026-12-15): the parent's Monday push is one Notify Me About switch per account, not a per-phone
switch (D18); usage access is required on every phone (D20); "Ukesrapport" is Device › Tid's last group (§7.2); a call
held to the ear counts (D1).
PLAN's inbox item "Screen time history and a Monday report", asked 2026-12-15 (the owner: "Teller vi skjermtid per dag
og lagrer det btw? ... med alternativet om å gi en ukentlig update hver mandag til både barn og forelder ... akkurat som
iphone gjør"), answered and its mockups approved the same day ("Ser bra ut!"): per group **and** top apps ("begge deler
er bra"); **all** screen-on time counts ("det handler jo om hvor mye telefonen blir brukt"); days kept 12 weeks; the
parent's Monday push on by default (the mockup's per-phone switch moved to Notify Me About by Q3's answer); one
per-phone switch "Barnet ser skjermtiden" (off) gives the kid a Skjermtid page under Kid Settings and a plain Monday
notification. The mockups (five screens: the PWA card, the "Ukesrapport" group, the parent's push, the kid's
notification, the kid's page) are described here in words and copy tables; the "Ukesrapport" mockup's parent switch is
superseded by D18.

Marks: **[code]** this repo at f8db20f32; **[docs]** developer.android.com as we know it, not re-read for this note;
**[aosp]** AOSP from memory, not re-read; **[assumed]** not checked. Each [aosp]/[assumed] that matters is an emulator
row in §12.

## 0. Verdict

Buildable on what is there. The launcher already reads Android's usage events for the app groups (design 139's fold,
`timerules/AppGroups.kt`, gated on 14 and 16), holds usage access as a setup step, and reports a status every sync;
the server already has per-phone tables, a parent event with Web Push per parent (gated by each parent's Notify Me
About switches, `notification_prefs`), and a retention pass. New:

1. **The count** (launcher): each local day's **unlocked screen-on time** - total, per app, per app group - from
   Android's usage events, with the fold's state machine generalised to say which app is in front. A finished day is
   counted once, chained from the previous day's end state, from the events alone (no live ledger), so a reboot, a
   dead process or a phone off over midnight loses nothing; missed days are backfilled up to 7 days back.
2. **The wire**: `POST /api/devices/screen-time` with the finished days (answered per day, retried until acked),
   today's running value as a heartbeat field (`screen_today`), the policy's `launcher_ui.screen_time_kid`; contract
   `core/screen_time.json`.
3. **The server**: migration 0194 (`screen_time_days`, 12 weeks; the kid switch; Notify Me About's
   `push_screen_week`), the Skjermtid card on the phone's summary, the "Ukesrapport" group on Device › Time (the kid's
   switch), and the Monday report (raised when Sunday's row is in or at 12:00 Monday in Phone Setup's zone, pushed no
   earlier than 08:00, to each parent whose `push_screen_week` is on).
4. **The kid** (only while "Barnet ser skjermtiden" is on): a Skjermtid row and page in Kid Settings (the card's twin
   in the kid's look, from the phone's own days) and a quiet Monday notification at the first unlock outside a rule.

Size: server **M**, launcher **M**, contracts S. One migration. Emulator rows on 14 and 16, two of them across a
midnight (an overnight gate). Nothing pending the owner (§13).

## 1. What the code says

- **The daily limit's minutes are not this [code].** `ScreenTime.kt`/`ScreenTimeTracker` count in-process from screen
  and activity callbacks, leave out exempt apps and our free screens (`FREE_SCREENS`: the lock, the phone book, our
  in-call screen, Settings), and keep only today in the ledger (`time_rules_state`); `time_state.used_minutes` is
  overwritten each report and the server keeps the status 48 hours (`retention.rs`, `STATUS_HISTORY_HOURS`). No
  per-day history exists anywhere.
- **The fold [code].** `groupScreenMs` (`AppGroups.kt`) replays `queryEvents` output (RESUMED, PAUSED, STOPPED,
  SCREEN_(NON_)INTERACTIVE, KEYGUARD_SHOWN/HIDDEN, DEVICE_SHUTDOWN/STARTUP) into "which packages are on" with the
  rules design 139's gates found (the kill rule and its fallback, on-paused, a move inside an app, the reboot reset,
  the late-event overlap, a first fold from an empty carry). It counts a **group** while any of its apps is on and the
  screen is on and unlocked. It runs only while the policy has groups (`AppGroupUsage.fold` returns early otherwise).
  Its live check (design 139 §4.1, rev 5) turns the state to counting at `to` because a phone with no keyguard sends
  no KEYGUARD_HIDDEN after a reboot; a replay of a past day has no such check (D24).
- **Usage access [code].** `UsageAccess.granted` (the app-op the usage service's way), read before and after each query
  (`readOutcome`): without it `queryEvents` returns nothing and throws nothing. A device owner can't grant it to
  itself: the parent turns it on by hand on the phone during a pause (`UsageAccess.kt:13-15`, setup step
  `usage_access`). The step applies `when: "groups_or_front_reads"` (`contracts/core/setup_steps.json`) - in practice
  every phone with Android's lock, since design 144's front reads are on by default.
- **Our own screens [code].** Home, Meldinger, the phone book, the in-call screen, Kalender, Kid Settings, the
  time-rule screen (`LockActivity`), the parent's Settings and the setup flow are all activities of Vibb One's one
  package: to the events they are one app.
- **The heartbeat [code].** `status_heartbeat::HEARTBEAT_FIELDS` (`status_heartbeat.rs:26-42`; the launcher's
  `StatusReports.HEARTBEAT_FIELDS`) are the fields a heartbeat carries and the report's hash leaves out (`time_state`
  among them); any other key that changes turns the sync into a full report. `REPORT_KEYS` lists every top-level key a
  kept body may hold.
- **Parent events [code].** `parent_events::raise` dedups on `(device_id, kind, dedup_key)`. A kind's push is gated by
  `Kind::switch()` (`parent_events.rs:273`): its `notification_prefs` column and English label, or `None` = always.
  `push::queue_as` turns the column into `COALESCE(p.<column>, <default>) = 1` (`Kind::switch_default`: on, but App
  updates). `Kind::switches()` lists Notify Me About's switches once each in `Kind::ALL`'s order; the page reads and
  writes exactly those columns (`handlers/notifications.rs`: `read_switches`, `save_settings`), and `switch_key` maps
  each column to its `settings.notifications.switch.*` key (`every_switch_is_worded`). Each such column was added
  `INTEGER NOT NULL DEFAULT 1` (`0091_safe_zones.sql:34`, `0145_abroad.sql:18`). Zones alone add a per-phone filter
  (`zone_alerts`, `ZONE_ALERTS_ON`). A raise can hold its push (`Push::Held(at)`) or skip it (`Push::No`);
  `logins::night_push` holds a night raise to the morning. Each kind has a push `ttl()`. A parent's removal is soft
  (`admin_users.removed_at`); `queue_as` skips removed parents.
- **Setup warnings [code].** A step's `features` (`setup_steps.json`) name the pages and anchors where its missing
  state shows as the step's orange line (`setup.warn.<step>`, `setup_status::warnings`, `setup_status.rs:1505`).
- **The summary [code].** `device_detail.html`: header, Attention, ..., `#quick` (Quick Actions), `#blocked-apps`,
  `#relock`, `#activity`. Device › Time (`device_time.html`) has `#now`, `#bedtime`, `#everyone`, `#own-rules`,
  `#screen-time` (the limit), `#groups`.
- **Kid Settings [code].** Its sub-pages are `KidPageActivity`s in Kid Settings' own task (design 111); a page leaves
  when its feature goes (`SubPageGuard`); Kid Settings checks the time rule on resume. `KidSettingsTaskTest` pins the
  task's five activities and that one intent opens it. While a rule locks the phone the kiosk takes the shade away
  (`featuresWhileLocked`). The unlock reaches `lock/PinLockRuntime`'s exported `userPresentReceiver`
  (`PinLockRuntime.kt:407-416`; the not-exported screen receiver never hears SystemUI's `USER_PRESENT`).
- Next free migration on `main`: **0194** (`server/CLAUDE.md`).

## 2. Decisions

- **D1 - What counts: the phone unlocked with its screen on.** Time counts while the last screen event says
  interactive and the keyguard is hidden (D24 for a phone without one) - Android's own two signals, the fold's
  `screenOn && keyguardHidden` - and Vibb's front screen isn't a lock or the parent's (D3). Everything else is a
  consequence (§3). It is not the daily limit's count: exempt apps, the phone book, the in-call screen and Kid
  Settings count here. The card's (i) says so. A call held to the ear counts too (the owner, Q6: §3, E7).
- **D2 - Attribution: one app at a time, the one in front.** Each counted instant goes to the package most recently
  RESUMED among those on and not paused (else the most recent on-paused one); with none on, to "no app" (in Annet). So
  the apps' times plus "no app" add up to the total exactly, and a group's time is the sum of its apps'. In split screen
  or picture-in-picture the last-resumed side takes the time (the limit's fold counts a group while any of its apps is
  on; for a report one owner per instant reads better). A second output of the fold (D6), not a new state machine.
- **D3 - Vibb One's own screens, split by activity.** One "Vibb One" row would hide what the parent wants to see
  (Meldinger). The day count maps our activity classes to stable keys, worded by each side in its own language:
  `vibb:messages` (Meldinger, a thread, its picture), `vibb:phone` (Telefonbok, our in-call screen), `vibb:calendar`
  (Kalender and its event pages), `vibb:home` (Home, the app list, Kid Settings and its pages, anything else of ours),
  and **not counted**: the time-rule screen, the rule pause screen, the legacy PIN lock, the boot cover, the parent's
  Settings, the setup flow and Koble til (a lock isn't use; the parent's screens aren't the kid's). One pure table,
  `vibbScreenOf(cls)`; a new activity falls to `vibb:home` unless listed.
- **D4 - A finished day is counted once, from the events alone, chained.** For local date D: one `queryEvents` on an
  IO thread, replayed through the fold, then stored with the fold's carry at the day's end (`end_carry`, `end_ms`,
  the boot count). The next day's read continues from that point and carry - the fold's ordinary `planRead` path, its
  30 s overlap and applied keys included - so no lookback is needed. Only after a gap (no stored previous day, or one
  whose end isn't D's start) does the read start 6 h before D's start from an empty carry, the count from the start
  (the fold's first-fold path); a screen on and unlocked for 6 hours straight before such a start would be
  under-counted (residue). No running ledger feeds it: a reboot, a killed process, a crash or a phone off over
  midnight changes nothing, Android's record is the source.
- **D5 - Day boundaries.** `end` = D+1's midnight in the phone's zone at counting time (`ZoneId.systemDefault()`),
  on the wall clock that stamps the events; DST makes a day 23 or 25 hours (`atStartOfDay`). `start` = the previous
  counted day's `end` when that lies within 14 hours of D's midnight (a zone change: spans stay back to back, nothing
  counted twice or lost), else D's midnight; never before `history_from` (D8). A day whose `end` is not after the
  previous `end` (flying east over a date already counted) is not counted. So a day spans at most 39 hours (the
  server's bound, §5). A day is finished once the wall clock is a minute past `end` (the fold's 2 s settle and the 30 s
  late-event overlap). Days backfilled after travel (D9) are cut in the zone the phone has when it counts them, so
  their edges sit off by the zone difference (residue; the totals across the days stay whole).
- **D6 - The fold, generalised, the groups' path untouched.** `groupScreenMs`'s event loop moves into a private
  `foldEvents` with a sink; `groupScreenMs` keeps its output byte for byte, and a sibling `screenUse(events, plan,
  carry, noKeyguard)` returns the total's spans and each front package's spans. The front package is tracked beside
  `on` (a resume sequence per package). Our package's events are re-keyed to D3's keys **only in `screenUse`'s input**
  (a copy of the list), never in what `groupScreenMs` reads, so the kill rule and the class checks see each of our
  areas as an app in the history and the groups see Vibb One as before. Guards: `AppGroupsTest` unchanged, and an
  oracle test over generated event streams against a copy of the pre-refactor `groupScreenMs` kept in the test
  sources (§12). Nothing of the live group fold (`AppGroupUsage`, the ledger, the alarms) changes.
- **D7 - Today, incrementally.** The card's "today" and the kid's page need the day so far: `ScreenTimeToday` folds
  from the last stored day's end point and carry (D4), then on from its own last point (`[point - 30 s overlap,
  now - 2 s)`), in memory only; a new process or a new day starts again from the stored end point (or D4's fallback).
  Refreshed at most every 15 minutes for the report, and on opening the kid's row or page. A unit test pins that the
  incremental folds over a day equal one whole-day replay. Sent as a heartbeat field (D25), minutes rounded down.
- **D8 - Where history starts.** `history_from` (wall ms, stored once): the end of the phone's first setup hold, or the
  first accepted policy when it had none. Days before it aren't counted; the enrolment day counts from it. A later
  "Åpne for oppsett" hold counts as use (residue: minutes, the parent's).
- **D9 - Backfill: 7 days.** Android keeps usage events in daily files it prunes after about 10 days [aosp:
  `UsageStatsDatabase.prune`, daily interval]; 7 leaves a margin. At each sync the phone counts every finished,
  uncounted day from `max(today - 7, history_from's date)`; an older gap stays unknown.
- **D10 - Unknown is never 0.** A read whose access isn't granted before and after (`readOutcome` != APPLY) or that
  throws counts nothing and stores nothing; the day is tried again at the next sync. Android records events whatever
  our access [aosp], so a day read later (within D9's 7) is complete: turning access back on backfills the gap. A day
  never read is absent on the server and shown as "–", never as 0.
- **D11 - A true 0 only when it is known.** A day whose read holds any event of any type inside it (Android's record
  covers it) is counted, 0 included. A day with no event inside it is sent as 0 only when it lies between a
  DEVICE_SHUTDOWN before its start and a DEVICE_STARTUP after its end (the phone was off all day); otherwise nothing is
  sent and the day shows "–".
- **D12 - Send once, answered per day, never stuck.** Counted days wait in the phone's store, `sent: false`. After the
  status report of each sync the phone posts the unsent days, oldest first, at most 8 a request; the server answers
  each day stored or refused, and either marks it sent for good. No answer or a 5xx leaves the days for the next sync.
  A whole-body 400 or 413 (which the bounds make impossible, §5) splits the request into single days; a single day
  answered 400 or 413 on three syncs is dropped (marked sent, logged), so one bad day never blocks the others. The
  backstop syncs at least every 30 minutes, so a phone with power sends yesterday by about 00:31.
- **D13 - The phone's store.** One file, `screen_time_days.json` in credential-protected storage (`AtomicFile`): the
  counted days of the last 35 (the current week and four before, for the kid's page), the newest day's `end_ms`,
  `end_carry` and boot count (D4), `history_from`, `kid_notified_week`, and the per-day send tries (D12). A write that
  fails leaves the day uncounted (counted again next sync; the count is idempotent). Re-enrolment clears it (no
  backwards compatibility on phones, root CLAUDE.md).
- **D14 - Top apps: 20 a day, each at least a minute.** A day carries its 20 longest apps of at least 60 s and
  `other_s` (the rest, and "no app"); the week's top 5 on the card is summed from the days' lists, exact unless an app
  stayed under every day's top 20 (then shown low; residue). Labels are the phone's (`PackageManager`), at most 60
  characters; D3's keys carry no label (each side words them).
- **D15 - Groups by the phone's groups at counting time.** A day carries `[{id, s}]` for the policy's groups then (an
  app in two groups - D2 of design 139 forbids it - counts in both). The server stores the group's name beside its id
  at intake; a group deleted later shows under its stored name. A phone without groups sends `[]`.
- **D16 - The week.** Monday to Sunday (ISO, both languages; the time rules' days are Monday first). **Average** =
  the week's total over its **counted** days (days with a row; today and future days aren't counted days, so the
  current week's average is over its finished days). **Totalt** is over the same counted days (today's bar shows today
  apart, D27). **Change** = the average against the week before's, rounded to a whole per cent; shown only when both
  weeks have at least 3 counted days; 0 % reads "Som uka før". A week with no counted day yet (the current one on a
  Monday) shows today's total as the big number with "i dag" under it, no Totalt or change. Both sides compute it by
  the contract's vectors.
- **D17 - The kid's switch is a policy key; the parent's push is the server's.** `launcher_ui.screen_time_kid` (bool,
  always sent, default false) turns the kid's row, page and notification on and off live. The parent's push switch
  (D18) never reaches the phone.
- **D18 - The parent's push is one Notify Me About switch, per account** (the owner, Q3): a `notification_prefs`
  column `push_screen_week INTEGER NOT NULL DEFAULT 1`, the existing pattern exactly - `Kind::ScreenWeek.switch()` ->
  `Some(("push_screen_week", "Screen time each Monday"))`, so `Kind::switches()` puts it on Notify Me About in
  `Kind::ALL`'s order, `read_switches`/`save_settings` carry it, `switch_key` maps it to
  `settings.notifications.switch.screen_week`, and `push::queue_as` gates it with the ordinary `COALESCE` condition.
  It applies to every phone, for that parent; no per-phone filter, no route of its own. The event is raised once per
  phone and week (inbox, Activity) whatever the switches say, as every kind; the switch gates only the push.
- **D19 - The Monday report waits for Sunday, with a cut-off and a quiet window.** The job raises `screen_week` for
  last week as soon as **Sunday's row is in**, or at **12:00 Monday** (Phone Setup's zone) without it, whichever comes
  first - so the parent's numbers are the kid's (same days, same vectors) unless the phone was off or out of touch past
  noon. Its push: held to 08:00 when raised before (`Push::Held`, `logins::night_push`'s shape), at once from 08:00 to
  23:00 Monday, none after 23:00. A week the server didn't raise on its Monday (the server down) is raised at the next
  tick within the following six days, **inbox only** (`Push::No`): a late report is never pushed. Fewer than 3
  counted days: no event. Idempotent by the event's dedup key, the week's Monday. §8 has the table.
- **D20 - Usage access on every phone** (the owner, Q4). The setup step's `when` becomes `"always"`: without the access
  there is no history. It stays a manual toggle on the phone during a pause (a device owner can't grant it,
  `UsageAccess.kt:13-15`), a required step counted in Attention on every phone where it isn't done, and there is no
  switch to turn the history off.
- **D21 - The kid's notice: Monday, the first unlock outside a rule, Sunday counted first.** Not an alarm: at the first
  `USER_PRESENT` on Monday (phone time) the phone first counts its due days locally (D4, no network; the send waits
  for the next sync), then posts when no time rule locks the phone, the switch is on, last week has at least 3 counted
  days, and `kid_notified_week` isn't that week. Missed on Monday, dropped. A new channel at `IMPORTANCE_LOW`: no
  sound, no vibration, no heads-up, in any mode. Tapping opens the page; opening the page or the switch going off
  cancels it.
- **D22 - The kid's row is there while the switch is on** (rev 1's Q1, settled by the approved mockup): a row under
  Kid Settings, not only a page behind the notification.
- **D23 - The kid sees per-app times** (rev 1's Q2, settled by the approved mockup): the page is the PWA card's twin,
  "Mest brukt" included.
- **D24 - A phone without a keyguard counts its screen as unlocked.** When `KeyguardManager.isDeviceSecure()` is false
  at counting time, `screenUse` ignores the keyguard (`noKeyguard`: time counts while the screen is interactive). Why
  not "count nothing that day": the phone is in use, and a missing Child PIN is already a required setup step shown in
  orange; counting nothing would hide the use behind a second problem. Why not trust the events: a phone with no
  keyguard (or with Swipe after a reboot) sends no KEYGUARD_HIDDEN, so a replay would read a whole day of use as a true
  0 - the one wrong answer. With Swipe the lit swipe screen then counts its seconds (residue). The state is read when
  the day is counted: a Child PIN set or removed mid-day applies to the whole day (residue).
- **D25 - Today is a heartbeat field.** `screen_today` joins `HEARTBEAT_FIELDS` and `REPORT_KEYS` on both sides (the
  server's `status_heartbeat.rs`, the launcher's `StatusReports.kt`; the `fields_tag` changes with the list), so it
  rides every heartbeat and the hash leaves it out: today's minutes never turn a sync into a full report.
- **D26 - The card's access line is the setup step's own warning.** The `usage_access` step's `features` gain
  `screen_week` (page `summary`, anchor `screen-week`), and the card shows `setup.warn.usage_access` there through
  `setup_status::warnings` - no new key, the same words and link as everywhere else. The step applies to every phone
  (D20), so a card without access always says why.
- **D27 - Today's bar.** From `screen_today` for its own date when that date has no row; a row for the date wins (the
  finished count is the truth). Today's bar is drawn but is not a counted day (D16).

## 3. What counts, case by case (D1-D3, D24)

| Case | Counts? | Why |
|---|---|---|
| An app in front, unlocked | yes, that app | D1, D2 |
| Home, the app list, Kid Settings | yes, `vibb:home` | D3 |
| Meldinger, Telefonbok, Kalender | yes, each its own key | D3 |
| A call, phone unlocked, screen lit | yes, `vibb:phone` or the dialer | use |
| A call held to the ear (proximity darkens the screen) | yes (Q6) | Android stays interactive under the proximity screen-off [aosp]; E7 |
| A call taken at the lock screen without unlocking | no | the keyguard still shows under the call [aosp]; E7 |
| A VoIP call (Element X) unlocked | yes, that app | as any app |
| Android's lock screen lit, the glance page | no | keyguard shown |
| A phone with no secure lock (no Child PIN) | yes, while the screen is on | D24; E8 |
| The boot cover, before the first unlock | no | keyguard shown; and D3's not-counted list |
| The time-rule screen, the rule pause screen | no | D3: a lock isn't use |
| An alarm ringing over the lock screen | no | keyguard shown |
| An alarm or timer screen while unlocked | yes, the clock app | in front, unlocked |
| The music app playing, screen off | no | not interactive |
| The music app in front, unlocked | yes, Vibb Musikk | in front |
| Music under another app | the app in front | D2 |
| The shade pulled down over an app | that app | the shade brings no activity event [aosp]; the app stays in front |
| Split screen, picture-in-picture | the last resumed side | D2 |
| The parent's Settings, setup flow, Koble til | no | D3 |
| The setup hold after enrolment | no (the first); later holds yes | D8 |
| Another user or Android 15's private space | in the total, as "no app" (Annet) | the device's screen events reach every user, the apps' don't [aosp]; residue |
| The phone off all day | a true 0 | D11 |
| A day with no events and no shutdown around it | not sent ("–") | D11 |

## 4. The launcher

### 4.1 Count, store, send

- `timerules/AppGroups.kt`: `foldEvents` (private, the existing loop with a sink), `groupScreenMs` (unchanged output),
  `screenUse` (new: total spans, front spans per key, D2, D24). Pure.
- `timerules/ScreenUseDays.kt` (new, pure): `vibbScreenOf(cls)` (D3), `rekey(events)` (D6, `screenUse`'s input only),
  `dayWindow(date, zone, prevEnd, historyFrom)` (D5, D8), `dayRead(window, stored)` (D4: chained or the fallback),
  `dueDays(today, store, historyFrom)` (D9), `knownDay(read, window)` (D11), `dayOf(spans, window, groups, labels)` ->
  `ScreenDay` (D14, D15: seconds floored from ms, top 20, `other_s` = total - the listed apps), `weekSummary(days)`
  (D16), `sendPlan(store, answer)` (D12), `kidNoticeDue(now, store, locked, switchOn)` (D21).
- `timerules/ScreenUseHistory.kt` (new, Android): the reads on one IO thread (one in flight), the store (D13), the send
  (D12) called by `MdmSyncWorker` after the status report, `ScreenTimeToday` (D7) and the notice (D21). Reads
  `UsageAccess.granted` before and after each query (D10) and `isDeviceSecure` at each count (D24).
- `MdmSyncWorker`: after the report, `ScreenUseHistory.countAndSend()`; the report builder takes
  `ScreenTimeToday.forReport()` (cached up to 15 min, `null` without access or before `history_from`).
- `history_from` is written once at the first sync with an accepted policy and no setup hold (D8).

### 4.2 The kid's row and page

- **Row** (D22): a card of its own right under Snarveier's, one row "Skjermtid" with today's total as a quiet value and
  a chevron; shown while `screen_time_kid` is on, gone at once when it goes off (the cached policy's listener, as Kid
  Settings' other parts).
- **Page** `ui/kidsettings/ScreenTimeActivity` (a `KidPageActivity`, Kid Settings' sixth activity, in its task;
  `SubPageGuard` closes it when the switch goes off or a rule locks). The PWA card's twin (D23) in the kid's look (Mørk
  or Lys, design 78; night by default): the week label with ‹ ›, the average large with "om dagen" under it (D16's
  "i dag" on a week with no finished day), the total and the change on one grey line, the seven bars stacked by the
  week's top three groups and Annet with a dashed average line, then "Grupper" and "Mest brukt" (top 5, icon, name,
  time) for the week or the tapped day. ‹ goes back as far as the store holds a day (four weeks at most). The change
  line is plain text in the page's secondary colour: no arrow, no green or red, no praise, no streak.
- **Empty and missing on the kid's phone**: a missing day, no access, or nothing yet all show a quiet "–" (in the
  bars and as the big number); never orange, never an instruction - the fix is the parent's. Bars are one small custom
  `View` (`WeekBarsView`), page tokens only (`PageTokensScanTest`).
- Today on the page comes from `ScreenTimeToday` (refreshed on open).

### 4.3 The Monday notification

- Channel `launcher:screen_time` "Skjermtid", `IMPORTANCE_LOW`, made with the others (`Notifications.kt` at the package
  root, `notify/NotificationChannels.kt`'s `ReportedChannel`); a row in `contracts/core/notification_channels.json`
  (feature `screen_time`, not orange) so About This Phone names it when the kid turns it off. Vibb never raises it again
  (design 107).
- Posted from `lock/PinLockRuntime`'s exported `userPresentReceiver`, hooked before its `if (!AndroidLock.faceOn)
  return` (`PinLockRuntime.kt:407-416`), so every unlock reaches it; `ScreenUseHistory.onUnlock` counts the due days
  first, then asks `kidNoticeDue` (D21). Under a time rule the phone is locked, the shade gone, and the notice waits for
  the first unlock after the rule; bedtime is a rule, so a Monday spent locked until 07:00 posts at the first unlock
  after. `IMPORTANCE_LOW` is silent in Do Not Disturb and outside it alike, so the silent rule's DND needs no special
  case.
- Content: title "Skjermtid forrige uke", text "1 t 42 min om dagen"; small icon the Vibb mark; `setAutoCancel`; one
  fixed id (a new Monday replaces it). The tap: an immutable `PendingIntent` of a `TaskStackBuilder` with
  `KidSettingsActivity.intent(context)` under the page, so Back lands in Kid Settings - a second caller of the one
  intent builder, which `KidSettingsTaskTest` must allow (§12).
- The switch off: the notification is cancelled, the row and page go.

## 5. The wire (one commit with both sides and the contracts)

- **`POST /api/devices/screen-time`** (bearer; `src/device_routes.rs`; `handlers::screen_time::days`):
  `{"days": [ScreenDay, ...]}`, 1-8 days, body at most **96 KiB** (413 above). One day's worst case is about 10.7 KB
  (20 apps with 255-character packages and 60-character labels of four-byte characters, 50 groups), so 8 days fit
  with room; the contract's `limits` pins the worst case and a test posts it (§12).
  `ScreenDay` = `{"day": "2026-12-14", "total_s": 6120, "groups": [{"id": 3, "s": 2400}], "apps": [{"pkg":
  "com.mojang.minecraftpe", "label": "Minecraft", "s": 2400}, {"pkg": "vibb:messages", "s": 600}], "other_s": 720}`.
  - **A day is refused** only for its own fields: `day` not a date within `[server today - 13, server today + 1]`
    (Phone Setup's zone; a phone's date is at most a zone apart), `total_s` outside `0..=140400` (D5's 39 h), or the
    listed apps' sum above `total_s`.
  - **An entry is folded, never the day refused**: an app entry whose `pkg` isn't a package name (`device_api`'s rule)
    or one of D3's four keys, whose `s` is outside `60..=total_s`, or whose `pkg` came earlier in the list, is dropped
    and its seconds added to `other_s`; past 20 entries the same. Labels: control, format and bidi characters (Unicode
    Cc and Cf: U+200E/F, U+202A-202E, U+2066-2069 among them) removed, then cut to 60 characters; none kept for a
    `vibb:` key. Groups: at most `app_groups::MAX_REPORTED`, each `0 <= s <= total_s`, a repeated id or one not of
    this phone dropped. `other_s` is then stored as `total_s - sum(apps)`.
  - -> 200 `{"days": [{"day": "2026-12-14", "stored": true}, {"day": "2026-11-20", "stored": false, "reason":
    "too_old"}]}` (reasons `too_old`, `future`, `invalid`), one entry per posted day in its order; 400 only for a body
    that isn't JSON or has no `days` array, 413 above the cap (D12 handles both).
- **Heartbeat field `screen_today`** (D25): a `ScreenDay` of today so far, minutes rounded down (D7), in
  `HEARTBEAT_FIELDS` and `REPORT_KEYS` on both sides; through the same checks (`screen_time::sanitize_today`; one that
  fails is dropped, never the report); stored in `device_status.screen_today_json` on the newest row only (§6). Left
  out without access or before `history_from`.
- **Policy: `launcher_ui.screen_time_kid`** (bool, always, never `null`). Launcher DTO `LauncherUi.screenTimeKid:
  Boolean = false`. `policy_json_keys_snapshot` (`launcher_ui`'s list, default `false`) and `PolicyResponseCompatTest`
  (true, false, missing = false, through the cache).
- **Contracts**:
  - `core/screen_time.json` (new; README row: `core/screen_time.json` | 161 | by hand | server `screen_time::tests`,
    `tests::screen_time`; launcher `ScreenTimeContractTest`): `day`, `post`, `answer`, `today`, `limits` (with the
    worst-case day), `vibb_screens` (the four keys and their nb/en words), `refusals` (a day each and its reason),
    `folds` (an entry each that is folded into `other_s`), `weeks` (D16's vectors: days -> `avg_s`, `total_s`,
    `counted`, `change_pct` or null, `today_only`).
  - `core/status_heartbeat.json`: `screen_today` in `heartbeat_fields` and the examples; its README row gains 161.
  - `core/setup_steps.json`: the `usage_access` row's `when: "always"` (D20) and `features` + `screen_week`;
    the top-level `features` gains `{"key": "screen_week", "page": "summary", "anchor": "screen-week"}` (D26); its
    README row gains 161.
  - `core/notification_channels.json`: the `screen_time` row; its README row gains 161.
- `min_server` (design 140): the launcher RC names the server release that has the route; the server ships first.

## 6. Server storage, retention, privacy

**Migration `0194_screen_time.sql`:**

```sql
CREATE TABLE screen_time_days (
    device_id   INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    day         TEXT    NOT NULL,            -- the phone's local date, YYYY-MM-DD
    total_s     INTEGER NOT NULL,
    groups_json TEXT    NOT NULL DEFAULT '[]', -- [{id, name, s}]
    apps_json   TEXT    NOT NULL DEFAULT '[]', -- [{pkg, label, s}], at most 20
    other_s     INTEGER NOT NULL,
    received_at TEXT    NOT NULL DEFAULT (datetime('now')),
    PRIMARY KEY (device_id, day)
);
ALTER TABLE device_status ADD COLUMN screen_today_json TEXT;
ALTER TABLE device_policy ADD COLUMN screen_time_kid INTEGER NOT NULL DEFAULT 0;
-- Notify Me About's "Screen time each Monday" switch (per parent, every phone), on by default.
ALTER TABLE notification_prefs ADD COLUMN push_screen_week INTEGER NOT NULL DEFAULT 1;
```

- **A resent day replaces** (`INSERT ... ON CONFLICT (device_id, day) DO UPDATE`): the phone sends a stored day
  unchanged, so this only matters for a re-enrolled phone, whose newer count wins.
- **`screen_today_json` on the newest status row only**: storing a status row clears the column on the phone's older
  rows in the same transaction, so the 48-hour history holds one today, not one per report.
- **Retention** (`retention::prune`, the daily pass): days before the Monday of the week 12 weeks before the current
  one (Phone Setup's zone), so the card's ‹ reaches 12 whole weeks. A deleted phone cascades. The parent's switch is a
  column of their `notification_prefs` row, so a parent's Remove needs nothing new.
- **Privacy.** New: which apps the kid used and how long, per day, with the phone's app labels, for 12 weeks; and
  today's so far on the newest status row. Both are in every backup like the rest of the database
  (`backups::snapshot`; the schema check compares structure, so nothing to add).
  `docs/notes/server/retention-and-crashes.md` gains both under "Retention" and "What the server collects";
  `data-model.md` the migration. Never a URL, a title, a message or anything an app showed: packages, labels and
  seconds only. Phone data never reaches the PWA as HTML (labels escaped by Askama, as every phone string).

## 7. The parent (PWA)

### 7.1 The card (`#screen-week`, the phone's summary)

On `/devices/{id}`, after Quick Actions and before Blocked Apps. A group with the heading "Skjermtid" and its (i).
Top to bottom:

- **The week line**: ‹ "Denne uka" (or "Forrige uke", or "30. nov.–6. des.") ›; › gone on the current week; ‹ gone at
  the oldest week that holds a row, and never before the phone's enrolment week.
- **The numbers** (D16): the average large, "om dagen" beside it; under it one grey line "Totalt 11 t 54 min · 12 %
  mindre enn uka før" (the change part only when D16 allows). A week with no counted day yet: today's total large with
  "i dag", no grey line.
- **The bars**: Monday to Sunday, each stacked by the week's three largest groups (three of the identity's tones, in
  rank order) and Annet (the muted tone: the other groups, ungrouped apps, "no app"); a dashed line at the average;
  the day's letter under each bar. Today's bar per D27; a future day is empty; a past day without a row shows "–". A
  phone without groups: one tone, no legend. The legend under the bars: the three groups' names and "Annet", only when
  there are groups.
- **Below**: "Grupper" (each group of the week or day with its time, Annet last) and "Mest brukt" (the top 5 apps:
  the logo or glyph as on Apps, the name as the PWA names that app elsewhere - the parent's own name for it when set,
  else the phone's label; D3's keys in the reader's language - and the time).
- **A tapped day**: the bars are links (`?st_week=2026-12-07&st_day=2026-12-09#screen-week`); the tapped bar full
  tone, the others dimmed, the numbers line becomes "Onsdag 9. des. · 1 t 12 min" and the lists show that day; the
  same bar again clears it. ‹ › and the bars work as plain GET links without JS; `static/screen-week.js` takes the
  click, `history.replaceState`s the URL and calls `handySwap.refresh` (design 103), so the place stays and Back
  doesn't gather an entry per tap. The bars carry `aria-label`s ("Onsdag 9. des.: 1 t 12 min").
- **Empty states** (the words rule: speak up only when wrong):
  - a phone that has sent nothing yet, access fine: "Ingen data ennå" in grey, no bars;
  - a missing day: "–" in its slot, nothing else (a phone that was off is not wrong);
  - usage access missing: the step's own orange line and link (D26). Nothing else on the card changes.
- **(i)**: what counts (D1), that the daily limit counts differently, the 12 weeks.

### 7.2 "Ukesrapport" (Device › Time, `#weekly-report`; Q5)

The last group on Device › Time, after Grupper (the owner, Q5): heading "Ukesrapport", one auto-saving switch without
a sub-line - "Barnet ser skjermtiden" (per phone, off by default: `POST /devices/{id}/screen-week/kid`,
`device_policy.screen_time_kid`, the phone nudged) - and one (i). The heading stays with one switch: every group on
the page has one (`device_time.html`), a bare switch after Grupper would read as Grupper's, and the (i) needs a home.
The route answers 303 to `/devices/{id}/time#weekly-report` (never the top; `assert_lands`), 404 for an unknown phone,
500 on a DB error, and writes a Security Log `settings_saved` line as the page's others. Off is a choice: no orange,
no Attention (root CLAUDE.md, 2026-11-18). The parent's own push is not here: it is Notify Me About's (D18).

### 7.3 The parent's event and push

Kind `screen_week` (`parent_events`), raised by the job (§8) with params `{name, week, avg_s, change_pct?, counted}`,
dedup key the week's Monday, target `/devices/{id}?st_week=<monday>#screen-week`. Push (the approved mockup's words,
the house's name-first pattern in the body): title "Skjermtid forrige uke", body "{phone}: 1 t 42 min om dagen, 12 %
mindre enn uka før"; the inbox and Activity the same. `Kind::ScreenWeek` takes its place in `Kind::ALL` and every
exhaustive match (`switch()` -> `Some(("push_screen_week", "Screen time each Monday"))`, D18; `urgent()` false;
`ttl()` 12 hours - a Monday report a day late is no news). `push::queue_as` needs no change: the switch's column
gates it as every kind's does.

## 8. The Monday report job (`screen_week::run`)

A task spawned in `main` beside the others, run once at start and then every 10 minutes. For every enrolled phone not
removed, in Phone Setup's zone (UTC when unset), for last week (Monday to Sunday, the phone's dates):

| When (Phone Setup's time) | Sunday's row in? | Does | Push |
|---|---|---|---|
| Monday 00:00-08:00 | yes | raise | held to 08:00 |
| Monday 08:00-12:00 | yes | raise | now |
| Monday 12:00-23:00 | either | raise | now |
| Monday 23:00-24:00 | either | raise | none (`Push::No`) |
| Tuesday to Sunday (Monday missed) | either | raise | none, inbox only |

Each raise needs at least 3 counted days; `raise`'s dedup key makes a second tick, a restart or two servers on one
database raise nothing twice, and a Sunday that arrives after the 12:00 raise changes nothing. A phone enrolled
mid-week with under 3 days gets nothing. The days are read by the phone's dates, the hours by Phone Setup's zone: a
Monday in a DST change keeps 08:00 and 12:00 local (the zone's own conversion). The 20-events-an-hour cap can't bite
(one a phone a week).

## 9. Words (nb / en)

Checked against "Words in the UI": headings of a word or two, no sub-lines under a switch, explanations only behind
the (i), the kid's surfaces in few words, the change line neutral, orange only for missing access (the step's own
line). `{phone}` is the phone's name.

| Where | nb | en | Key |
|---|---|---|---|
| Card heading | Skjermtid | Screen time | `device.screen_week.title` |
| Week label | Denne uka / Forrige uke / 30. nov.–6. des. | This week / Last week / 30 Nov–6 Dec | `device.screen_week.this_week`, `.last_week` (`time.*` for dates) |
| Average | 1 t 42 min om dagen | 1 h 42 min a day | `device.screen_week.avg` |
| No finished day yet | 42 min i dag | 42 min today | `.today_only` |
| Totals line | Totalt 11 t 54 min · 12 % mindre enn uka før | Total 11 h 54 min · 12 % less than the week before | `.total`, `.less`, `.more` |
| No change | Som uka før | Same as the week before | `.same` |
| A tapped day | Onsdag 9. des. · 1 t 12 min | Wednesday 9 Dec · 1 h 12 min | `.day` |
| Legend's rest | Annet | Other | `.other` |
| Lists | Grupper / Mest brukt | Groups / Most used | `.groups`, `.top_apps` |
| Our screens | Hjem / Meldinger / Telefon / Kalender | Home / Messages / Phone / Calendar | `device.screen_week.vibb.*`; contract `vibb_screens` |
| Missing day | – (spoken: ikke målt) | – (spoken: not counted) | `.missing_spoken` |
| Nothing yet | Ingen data ennå | No data yet | `.empty` |
| Access off (orange) | the step's own line | the step's own line | `setup.warn.usage_access` (exists) |
| Card (i) | Tid med skjermen på og telefonen låst opp, samtaler med. Dagsgrensen teller ikke unntatte apper, telefonboka eller samtaleskjermen, så tallene kan være ulike. Dagene lagres i 12 uker. | Time with the screen on and the phone unlocked, calls included. The daily limit leaves out exempt apps, the phone book and the call screen, so the numbers can differ. Days are kept 12 weeks. | `.info` |
| Settings heading | Ukesrapport | Weekly report | `device.weekly_report.title` |
| Switch | Barnet ser skjermtiden | Child sees screen time | `.kid` |
| Settings (i) | Når barnet ser skjermtiden, får det et stille varsel om forrige uke hver mandag og en side under Innstillinger. | When the child sees screen time, they get a quiet notice about last week each Monday and a page in Settings. | `.info` |
| Notify Me About switch | Skjermtid hver mandag | Screen time each Monday | `settings.notifications.switch.screen_week` |
| Push / inbox title | Skjermtid forrige uke | Screen time last week | `events.screen_week.push.title`, `.inbox.title` |
| Push / inbox body | {phone}: 1 t 42 min om dagen, 12 % mindre enn uka før | {phone}: 1 h 42 min a day, 12 % less than the week before | `events.screen_week.body*` |
| Kid Settings row | Skjermtid | Screen time | `kid_settings_screen_time` |
| Kid page title | Skjermtid | Screen time | (the row's) |
| Kid page week | Denne uka / Forrige uke / 30. nov.–6. des. | This week / Last week / 30 Nov–6 Dec | `screen_time_this_week`, `_last_week` |
| Kid page average | 1 t 42 min / om dagen (or / i dag) | 1 h 42 min / a day (or / today) | `screen_time_avg`, `_per_day`, `_today` |
| Kid page totals | Totalt 11 t 54 min · 12 % mindre enn uka før | Total 11 h 54 min · 12 % less than the week before | `screen_time_total`, `_less`, `_more`, `_same` |
| Kid page lists | Grupper / Mest brukt | Groups / Most used | `screen_time_groups`, `_top` |
| Kid page, nothing known | – | – | (none) |
| Kid notification | Skjermtid forrige uke / 1 t 42 min om dagen | Screen time last week / 1 h 42 min a day | `screen_time_notice_title`, `_text` |
| Channel | Skjermtid | Screen time | `notification_channel_screen_time`; contract row |

Durations: "1 t 42 min", "42 min", "0 min" (nb); "1 h 42 min" (en). Per cent with a space before %.

## 10. Android 14-17

- **Usage events [docs].** `queryEvents(begin, end)` (API 21) and every event type the fold reads (API 28/29) behave
  alike on 14-17 as far as the docs say; design 139's gate rows confirmed the fold's event order on 14 and 16. Android
  15's `queryEvents(UsageEventsQuery)` (API 35, type filter) is not used: one path on all four.
- **Recording and retention [aosp].** Android records events whatever any app's access; daily files, events
  included, are pruned after about 10 days (`UsageStatsDatabase.prune`), unchanged 14-16 as far as known; the events
  of an uninstalled package are deleted (`pruneUninstalledPackagesData`, Android 11+), so a backfilled day loses an
  app removed since (its time falls to "no app"). E5 checks the oldest event on 14 and 16. A hard power loss drops the
  events not yet flushed (written about every 20 minutes and at shutdown): residue.
- **Visibility [aosp].** Android 11+ filters events of packages the caller can't see; Vibb One holds
  `QUERY_ALL_PACKAGES` [code], so every app is visible.
- **Keyguard, calls and the shade [aosp].** KEYGUARD_SHOWN/HIDDEN follow the lock screen's shown state, which stays
  shown while a call or alarm occludes it; a phone with no keyguard sends no KEYGUARD_HIDDEN after a reboot (design
  139's gates) - D24; the proximity sensor's screen-off keeps the device interactive; the shade brings no activity
  event. E7 and E8 check them on 14 and 16.
- **The notification [docs].** `IMPORTANCE_LOW`: shown in the shade, no sound, vibration or heads-up, on 14-17.
  `POST_NOTIFICATIONS` is held already (Vibb One posts messages and calls). Android 16 groups four or more ungrouped
  notifications of one app by itself: harmless for one. Android 15+'s notification cooldown softens bursts only.
  `PendingIntent.FLAG_IMMUTABLE`, as every PendingIntent of ours.
- **Lock task [code].** The shade is gone while a rule locks (`featuresWhileLocked`), hence D21's first unlock outside
  a rule.
- **No API above 34** is used: no `SDK_INT` gate. **17 is not run**: the claims for 17 are from the docs only; this
  round's emulator rows are on 14 and 16 (the lowest and the Jelly Star's), and nothing new in 17 is used.

## 11. Files

**Launcher** (M): `timerules/AppGroups.kt` (`foldEvents`, `screenUse`), `timerules/ScreenUseDays.kt` (new, pure),
`timerules/ScreenUseHistory.kt` (new: reads, store, send, today, the notice), `lock/PinLockRuntime.kt` (the unlock
hook in `userPresentReceiver`), `server/MdmSyncWorker.kt` (count and send after the report), `server/StatusReports.kt`
(`HEARTBEAT_FIELDS`), `server/dto/StatusReportRequest.kt` (`screenToday`), `server/dto/ScreenTimeDays.kt` (new),
`server/MdmApi.kt` (the route), `server/dto/PolicyResponse.kt` (`screenTimeKid`),
`ui/kidsettings/ScreenTimeActivity.kt` + `WeekBarsView.kt` (new) + layouts, `KidSettingsActivity.kt` and
`activity_kid_settings.xml` (the card), `AndroidManifest.xml` (the page in Kid Settings' task), `Notifications.kt` (the
channel; package root) and `notify/NotificationChannels.kt` (`ReportedChannel`), `setup/SetupSteps.kt` (`usage_access`
always), `res/values*/strings.xml`.

**Server** (M): `migrations/0194_screen_time.sql`; `src/screen_time.rs` (new: checks, folds, intake, week summary, the
card's view), `src/handlers/screen_time.rs` (new: the route, the kid's switch), `src/screen_week.rs` (new: the job),
`src/device_routes.rs`, `src/main.rs` (the task, the admin route), `src/handlers/device_api.rs` (`screen_today`,
`launcher_ui.screen_time_kid`), `src/status_heartbeat.rs` (`HEARTBEAT_FIELDS`, `REPORT_KEYS`), `src/models.rs`,
`src/parent_events.rs` (`Kind::ScreenWeek` and its `switch()`), `src/handlers/notifications.rs` (`switch_key`'s
`push_screen_week` row), `src/retention.rs`, `src/setup_status.rs` (`always`; the `screen_week` feature on the
summary), `src/handlers/device_pages.rs`, `templates/device_detail.html`, `templates/device_time.html`,
`static/screen-week.js` (new), `static/style.css` (`?v` bumped), `src/i18n/{en,nb}.json`.

**Contracts**: `core/screen_time.json` (new, README row), `core/status_heartbeat.json`, `core/setup_steps.json`,
`core/notification_channels.json` (each README row gains 161).

**Docs**: `docs/notes/server/device-api.md`, `data-model.md` (0194), `retention-and-crashes.md`, `pwa.md`,
`notifications.md`, `setup-status.md`; `docs/notes/launcher/time-rules.md` (a section), `kid-settings.md` (the page),
`push-and-play.md` (the heartbeat field).

## 12. Tests, emulator rows, build order, sizes

**Unit (lean):**
- Launcher:
  - `AppGroupsTest` unchanged and green, plus the **oracle**: generated event streams (seeded; packages, our classes,
    screen and keyguard events, reboots) through the new `groupScreenMs` and a copy of the pre-refactor one in the test
    sources: equal outputs; and `screenUse`'s re-keying never reaches `groupScreenMs`.
  - `ScreenUseDaysTest` over synthetic events: front attribution with split screen; the lock screen and keyguard
    excluded; a call unlocked counted; our not-counted screens; **a day without a keyguard** (`noKeyguard`, D24) counts,
    where the plain replay reads 0; the chained day equals the 6 h-fallback day when nothing crosses midnight (D4);
    **incremental today equals the whole-day replay** (D7); a day across a reboot; DST 23/25 h; a zone change west and
    east (no gap, no double); D9's due days (7 back, not before `history_from`, a counted day never again); D10 (no
    access counts nothing); D11 (a true 0 only between shutdown and startup); D12's send plan (per-day answers, a
    400/413 split, a day dropped after three tries, the others still sent); **D21 at the Monday unlock before Sunday was
    counted** (counted first, the notice carries Sunday), not under a rule, once a week, under 3 days none.
  - `ScreenTimeContractTest` (the day's encoding, the four keys, the worst-case day, the `weeks` vectors);
    `StatusReportsTest` (the heartbeat carries `screen_today`; a changed today keeps the hash, so no full report);
    `PolicyResponseCompatTest`; `NotificationChannelsTest` and `SetupStepsTest` pick up their contract rows;
    **`KidSettingsTaskTest`**: six activities share the task, and the notice's `TaskStackBuilder` is an allowed caller
    of `KidSettingsActivity.intent`.
- Server:
  - `screen_time::tests`: every `refusals` and `folds` case (a **duplicate package** folded into `other_s`, a repeated
    group id dropped, a bidi label cleaned), the `weeks` vectors.
  - `tests::screen_time`: a POST stores and answers per day; a resent day replaces; a mixed post stores the good days;
    **the worst-case 8-day body (just under 96 KiB) is taken and one byte over is a 413**; `screen_today` kept on the
    newest row and cleared from the older; a bad today dropped with the report kept; **a heartbeat carrying a changed
    `screen_today` is expanded without a full-report request** (`tests::status_heartbeat`); retention keeps 12 weeks;
    the card's empty, missing-day and no-access states (the step's warning at `#screen-week`); ‹ stops at the oldest
    week with a row; the kid's switch lands at `#weekly-report`; Notify Me About shows and saves `push_screen_week`
    (`tests::notifications`, as `push_storage_full`'s `input_checked`).
  - The job (`screen_week::tests`, a fixed clock): raised when Sunday arrives at 00:31 with the push held to 08:00;
    raised at 12:00 without Sunday; **a Monday in a DST change** keeps 08:00 and 12:00 local; **a raise at 23:30** has no
    push; **a late Sunday** after the 12:00 raise raises nothing again; a missed Monday raised on Tuesday inbox-only; 2
    counted days raise nothing; the push skips a parent whose `push_screen_week` is off and reaches the other (the
    event stored for both); a removed parent gets nothing.
  - `policy_json_keys_snapshot`; `two_kinds_share_the_zones_switch`'s count goes from 17 to 18;
    `every_switch_is_worded`, the i18n tests and `nb_pages_have_no_english` as they stand.

**Emulator** (Android 14 and 16 only; the owner's OK first, timeboxed, the gate recipe; jelly36 for screenshots):
- **E1 - a stopwatch day.** Unlocked: app A 5 min, B 3 min, Meldinger 2 min, Home 1 min; the lock screen lit 2 min; a
  locked minute. `screen_today` within 10 s of each (rounded to minutes) and the lock screen absent.
- **E2 - over midnight** (overnight gate). Use before and after 00:00: yesterday's day reaches the server by the
  first sync after (`screen_time_days`), chained (the debug log says so), today starts at 0; the card's bars agree.
- **E3 - off over midnight** (overnight gate). Shut down at 23:50, boot at 00:20: yesterday sent at the first sync,
  ending at the shutdown.
- **E4 - access off.** `appops set <pkg> GET_USAGE_STATS deny` for a day boundary: nothing sent, the card shows the
  step's orange line; `allow`: the gap backfilled at the next sync, the line gone.
- **E5 - retention.** A debug-build broadcast queries `queryEvents(0, now)` and logs the oldest event's time
  (expected about 10 days back, D9).
- **E6 - the kid.** Switch on: the row and page appear without a restart; the page's bars match the card; switch off:
  both gone, the page closes. A debug-build broadcast makes `kidNoticeDue` read "Monday": the notification posts at the
  next unlock, silent, and opens the page over Kid Settings; under a rule it waits until the rule ends.
- **E7 - calls.** `adb emu gsm call`, answered unlocked, a minute with `adb emu sensor set proximity 0` (near), then
  `5` (far): counted under Telefon throughout (Q6), `dumpsys power` interactive while near; answered at the
  lock screen without unlocking: not counted.
- **E8 - no keyguard.** Screen lock None (a debug phone without a Child PIN), reboot, use 3 min: counted (D24).

**Build order:** the API change - the server's route, heartbeat field and policy key, the launcher's DTOs and sender,
and the four contract files - goes in **one commit** with both sides. The server is tagged and released first; the
launcher RC after it, its `min_server` naming that release.

**Sizes:** server **M** (the card the largest part), launcher **M** (the day count and its edge cases, the kid's page),
contracts S. One migration (0194). Eight emulator rows on two versions, E2 and E3 in an overnight gate.

## 13. Owner answers (2026-12-15)

Rev 1's Q1 (the kid's row) and Q2 (per-app for the kid) were settled by the approved mockups: D22, D23.

- **Q3** - the parent's Monday push: one Notify Me About switch per account, every phone (`push_screen_week`), not the
  recommended per-phone switch: D18.
- **Q4** - usage access required on every phone (`when: "always"`, counted in Attention, no switch to turn it off): D20.
- **Q5** - "Ukesrapport" is Device › Tid's last group, now only the kid's switch: §7.2.
- **Q6** - a call held to the ear counts: D1, §3.

## 14. Not chosen

- **The daily limit's minutes as the history** - they leave out exempt apps and our free screens; the owner wants all
  use (D1).
- **A live per-app ledger** beside the limit's - a second running count to keep right across reboots, process deaths
  and midnights; Android's own record counted once a day needs none (D4).
- **The server deriving groups from all apps** - it would need every app's time every day; the top 20 plus the groups
  is smaller (D14, D15).
- **A GET for the kid's page** - the phone already has its days; the page works offline (D13).
- **An alarm at 08:00 for the kid** - a notification the kid sees at the first unlock is the same, and never lands
  under a rule (D21).
- **`screen_today` as a plain report key** - it would turn every sync into a full report (D25).
- **Counting nothing on a phone without a keyguard** - a day of use would read as missing behind a setup problem
  already shown (D24).
- **Rev 1's D21, the Quick Actions tile showing the card's number** - outside the ask; a possible later idea (the tile
  says the limit's count, the card all use, and the card's (i) says why).
- **Praise, streaks, green or red on the change** - the owner's neutral line.
- **Rev 2's per-parent, per-phone push switch** (a `zone_alerts`-style table, its own route, on Device › Tid) - the
  owner chose one Notify Me About switch per account (Q3, D18).

## 15. Design QA of rev 1 (2026-12-15, on ca84096a1: 0H 7M 12L, all taken in rev 2)

| # | Finding | Taken |
|---|---|---|
| M1 | A new top-level `screen_today` turns every sync into a full report | D25: a `HEARTBEAT_FIELDS`/`REPORT_KEYS` entry on both sides; `core/status_heartbeat.json` in §5, §11; heartbeat tests in §12 |
| M2 | 8 worst-case days exceed 32 KiB; a 4xx could block history | §5: cap 96 KiB from the 10.7 KB worst case, per-day answers, bad entries folded; D12: split on 400/413, a day dropped after three tries; boundary test |
| M3 | No keyguard: no KEYGUARD_HIDDEN, the replay sends a false 0 | D24: with `isDeviceSecure` false the keyguard is ignored, with why; §3 row; unit test and E8 |
| M4 | The kid's notice could miss Sunday | D21: the Monday unlock counts the due days locally first; unit test |
| M5 | The parent's push could disagree with the kid's numbers | D19: raise on Sunday's row or at 12:00, push held to 08:00; a late week inbox-only; a decision, §8's table |
| M6 | Example names; the push words | `{phone}` everywhere; the mockup's title "Skjermtid forrige uke" and body "{phone}: …" (§7.3, §9); the house-rule remark dropped |
| M7 | (a) calls at the ear (b) rev 1's D21 outside the ask (c) as M5 | (a) Q6 with a default; (b) dropped, in §14 as a later idea; (c) D19 |
| L1 | Chain the carry instead of the 6 h lookback | D4: the end carry stored and chained; the lookback only after a gap; D13 stores it |
| L2 | Re-keying must not reach `groupScreenMs`; an oracle | D6: `screenUse`'s input only; the generated-stream oracle in §12 |
| L3 | Reuse the setup warning, not a new key; the step not applying | D26: feature `screen_week` on the summary, `setup.warn.usage_access`; no orange where the step doesn't apply |
| L4 | Hook `USER_PRESENT` in `userPresentReceiver` | §4.3: before its `faceOn` return; §1, §11 |
| L5 | Today's bar vs a row; Totalt and today | D27: a row wins; D16: Totalt over the counted days, today apart |
| L6 | Duplicates, bidi labels, one bad entry refusing a day | §5: duplicates and bad entries folded into `other_s`, Cc/Cf removed; `folds` in the contract; tests |
| L7 | A true 0 only when known | D11: an event inside the day, or between shutdown and startup; else nothing |
| L8 | `screen_today_json` on the newest row only; the privacy note | §6: older rows cleared in the same transaction; named under "What the server collects" |
| L9 | No 23:50 push | D19, §8: held to 08:00 before it; none after 23:00; late weeks inbox-only |
| L10 | `KidSettingsTaskTest`; the kid's empty states | §12: six activities, the notice an allowed caller; §4.2: a quiet "–", never orange |
| L11 | ‹'s stop; Monday's big number | §7.1: the oldest week with a row, not before enrolment; D16: today's total with "i dag" |
| L12 | Backfill after travel | D5: the residue stated |
| Android | Unverified claims | D10's recording and §3's shade marked [aosp]; §10 says 17 is docs only; E5 a debug query; E7 `adb emu sensor set proximity` |
| Tests | The QA's gaps | all in §12: incremental == replay, the oracle, the heartbeat path, body size and the 4xx batch, no keyguard, the notice before Sunday, the job's DST/late-night/late-Sunday, duplicates, `KidSettingsTaskTest` |
| Nits | `zone_alerts` pattern; soft removal; `Notifications.kt`; the limit's (i); the kind's TTL and matches; one commit | rev 2: a per-phone table the `zone_alerts` way, Remove deleting its rows (both dropped in rev 3 by Q3: D18); §1 fixed; §4.3, §11 paths; §9's (i); §7.3 `ttl()` 12 h and `Kind::ALL`; §12 build order |
| Questions | Q1/Q2 settled; Q4's full cost; Q6 | D22, D23; Q4 restated; Q6 added (all answered in rev 3, §13) |

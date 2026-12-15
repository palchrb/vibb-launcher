# Design 161: Screen time history and the Monday report

Status: design note, **revision 1**, 2026-12-15, branch `design-161` (from `main` f8db20f32). Not built.
PLAN's inbox item "Screen time history and a Monday report", asked 2026-12-15 (the owner: "Teller vi skjermtid per dag
og lagrer det btw? ... med alternativet om å gi en ukentlig update hver mandag til både barn og forelder ... akkurat som
iphone gjør"), answered and its mockups approved the same day ("Ser bra ut!"): per group **and** top apps ("begge deler
er bra"); **all** screen-on time counts ("det handler jo om hvor mye telefonen blir brukt"); days kept 12 weeks; the
parent's Monday push its own per-phone switch "Varsel til deg" (on); one per-phone switch "Barnet ser skjermtiden"
(off) gives the kid a Skjermtid page under Kid Settings and a plain Monday notification. The mockups (five screens: the
PWA card, the "Ukesrapport" group, the parent's push, the kid's notification, the kid's page) are described here in
words and copy tables.

Marks: **[code]** this repo at f8db20f32; **[docs]** developer.android.com as we know it, not re-read for this note;
**[aosp]** AOSP from memory, not re-read; **[assumed]** not checked. Each [aosp]/[assumed] that matters is an emulator
row in §12.

## 0. Verdict

Buildable on what is there. The launcher already reads Android's usage events for the app groups (design 139's fold,
`timerules/AppGroups.kt`, gated on 14 and 16), holds usage access as a setup step, and reports a status every sync;
the server already has per-phone tables, a parent event with Web Push per parent, and a retention pass. New:

1. **The count** (launcher): each local day's **unlocked screen-on time** - total, per app, per app group - from
   Android's usage events, with the fold's state machine generalised to say which app is in front. A finished day is
   counted once, from the events alone (no live ledger), so a reboot, a dead process or a phone off over midnight
   loses nothing; missed days are backfilled up to 7 days back.
2. **The wire**: `POST /api/devices/screen-time` with the finished days (retried until acked), today's running value in
   the status report (`screen_today`), the policy's `launcher_ui.screen_time_kid`; contract `core/screen_time.json`.
3. **The server**: migration 0194 (`screen_time_days`, 12 weeks; the kid switch; the parent's per-phone push switch),
   the Skjermtid card on the phone's summary, the "Ukesrapport" group on Device › Time, and the Monday job (08:00 in
   Phone Setup's zone, one event per phone and week, pushed to each parent whose switch is on).
4. **The kid** (only while "Barnet ser skjermtiden" is on): a Skjermtid row and page in Kid Settings (the card's twin
   in the kid's look, from the phone's own days) and a quiet Monday notification at the first unlock outside a rule.

Size: server **M**, launcher **M**, contracts S. One migration. Emulator rows on 14 and 16, one of them across a
midnight (an overnight gate).

## 1. What the code says

- **The daily limit's minutes are not this [code].** `ScreenTime.kt`/`ScreenTimeTracker` count in-process from screen
  and activity callbacks, leave out exempt apps and our free screens (`FREE_SCREENS`), and keep only today in the
  ledger (`time_rules_state`); `time_state.used_minutes` is overwritten each report and the server keeps the status
  48 hours (`retention.rs`, `STATUS_HISTORY_HOURS`). No per-day history exists anywhere.
- **The fold [code].** `groupScreenMs` (`AppGroups.kt`) replays `queryEvents` output (RESUMED, PAUSED, STOPPED,
  SCREEN_(NON_)INTERACTIVE, KEYGUARD_SHOWN/HIDDEN, DEVICE_SHUTDOWN/STARTUP) into "which packages are on" with the
  rules design 139's gates found (the kill rule and its fallback, on-paused, a move inside an app, the reboot reset,
  the late-event overlap, a first fold from an empty carry). It counts a **group** while any of its apps is on and the
  screen is on and unlocked. It runs only while the policy has groups (`AppGroupUsage.fold` returns early otherwise).
  A first fold (`plan.first`) from an empty carry, with events before `spanFrom` only moving the state, is exactly a
  whole-day replay.
- **Usage access [code].** `UsageAccess.granted` (the app-op the usage service's way), read before and after each query
  (`readOutcome`): without it `queryEvents` returns nothing and throws nothing. The setup step `usage_access`
  (`contracts/core/setup_steps.json`) applies `when: "groups_or_front_reads"` - in practice every phone with Android's
  lock, since design 144's front reads are on by default.
- **Our own screens [code].** Home, Meldinger, the phone book, the in-call screen, Kalender, Kid Settings, the
  time-rule screen (`LockActivity`), the parent's Settings and the setup flow are all activities of Vibb One's one
  package: to the events they are one app.
- **Parent events [code].** `parent_events::raise` dedups on `(device_id, kind, dedup_key)`; a kind's push is gated by
  `Kind::switch()` (a `notification_prefs` column per parent, or `None` = always). A per-phone switch is new.
- **The summary [code].** `device_detail.html`: header, Attention, ..., `#quick` (Quick Actions, whose Skjermtid tile
  says "25 min brukt i dag" without a limit, `handlers/quick_actions.rs:289`), `#blocked-apps`, `#relock`,
  `#activity`. Device › Time (`device_time.html`) has `#now`, `#bedtime`, `#everyone`, `#own-rules`, `#screen-time`
  (the limit), `#groups`.
- **Status fields [code].** A nested object the phone sends is kept only through its known keys
  (`device_api::known_fields`, `Field::Objects`); a new top-level object needs its own sanitizer (as `sms_state`).
- **Kid Settings [code].** Its sub-pages are `KidPageActivity`s in Kid Settings' own task (design 111); a page leaves
  when its feature goes (`SubPageGuard`); Kid Settings checks the time rule on resume. While a rule locks the phone the
  kiosk takes the shade away (`featuresWhileLocked`).
- Next free migration on `main`: **0194** (`server/CLAUDE.md`).

## 2. Decisions

- **D1 - What counts: the phone unlocked with its screen on.** Time counts while the last screen event says
  interactive and the last keyguard event says hidden - Android's own two signals, the fold's `screenOn &&
  keyguardHidden` - and Vibb's front screen isn't a lock or the parent's (D3). Everything else is a consequence (§3).
  It is not the daily limit's count: exempt apps, the phone book and Kid Settings count here. The card's (i) says so.
- **D2 - Attribution: one app at a time, the one in front.** Each counted instant goes to the package most recently
  RESUMED among those on and not paused (else the most recent on-paused one); with none on, to "no app" (in Annet). So
  the apps' times plus "no app" add up to the total exactly, and a group's time is the sum of its apps'. In split screen
  or picture-in-picture the last-resumed side takes the time (the limit's fold counts a group while any of its apps is
  on; for a report one owner per instant reads better). Implemented as a second output of the fold (D6), not a new
  state machine.
- **D3 - Vibb One's own screens, split by activity.** One "Vibb One" row would hide what the parent wants to see
  (Meldinger). The day count maps our activity classes to stable keys, worded by each side in its own language:
  `vibb:messages` (Meldinger, a thread, its picture), `vibb:phone` (Telefonbok, our in-call screen), `vibb:calendar`
  (Kalender and its event pages), `vibb:home` (Home, the app list, Kid Settings and its pages, anything else of ours),
  and **not counted**: the time-rule screen, the rule pause screen, the legacy PIN lock, the boot cover, the parent's
  Settings, the setup flow and Koble til (a lock isn't use; the parent's screens aren't the kid's). One pure table,
  `vibbScreenOf(cls)`; a new activity falls to `vibb:home` unless listed.
- **D4 - A finished day is counted once, from the events alone.** For local date D: one `queryEvents(start - 6 h,
  end)` on an IO thread, replayed from an empty carry with the count from `start` (the fold's first-fold path), then
  stored. No running ledger feeds it, so a reboot, a killed process, a crash or a phone off over midnight changes
  nothing: Android's record is the source. The 6 h lookback only rebuilds the state at `start` (every screen-off resets
  it); a screen on and unlocked for 6 hours straight before midnight would be under-counted (residue).
- **D5 - Day boundaries.** `end` = D+1's midnight in the phone's zone at counting time (`ZoneId.systemDefault()`),
  on the wall clock that stamps the events; DST makes a day 23 or 25 hours (`atStartOfDay`). `start` = the previous
  counted day's `end` when that lies within 14 hours of D's midnight (a zone change: spans stay back to back, nothing
  counted twice or lost), else D's midnight; never before `history_from` (D8). A day whose `end` is not after the
  previous `end` (flying east over a date already counted) is not counted. So a day spans at most 39 hours (the
  server's bound, §5). A day is finished once the wall clock is a minute past `end` (the fold's 2 s settle and the 30 s
  late-event overlap).
- **D6 - The fold, generalised, the groups' path untouched.** `groupScreenMs`'s event loop moves into a private
  `foldEvents` with a sink; `groupScreenMs` keeps its output byte for byte (`AppGroupsTest` unchanged is the guard), and
  a sibling `screenUse(events, plan, carry)` returns the total's spans and each front package's spans. The front
  package is tracked beside `on` (a resume sequence per package). Our package's events are re-keyed to D3's keys
  before the fold, so the kill rule and the class checks see each of our areas as an app. Nothing of the live group
  fold (`AppGroupUsage`, the ledger, the alarms) changes.
- **D7 - Today, incrementally.** The card's "today" and the kid's page need the day so far: `ScreenTimeToday` folds
  `[point - 30 s overlap, now - 2 s)` from its last point and carry (the fold's own `planRead` path), in memory only; a
  new process or a new day starts with one read of today from `start - 6 h`. Refreshed at most every 15 minutes for a
  status report, and on opening the kid's row or page. Rounded down to whole minutes in the report, so the heartbeat's
  hash moves at most once a minute of use (it already moves with `used_minutes`).
- **D8 - Where history starts.** `history_from` (wall ms, stored once): the end of the phone's first setup hold, or the
  first accepted policy when it had none. Days before it aren't counted; the enrolment day counts from it. A later
  "Åpne for oppsett" hold counts as use (residue: minutes, the parent's).
- **D9 - Backfill: 7 days.** Android keeps usage events in daily files it prunes after about 10 days [aosp:
  `UsageStatsDatabase.prune`, daily interval]; 7 leaves a margin for a phone whose clock or flush lags. At each sync
  the phone counts every finished, uncounted day from `max(today - 7, history_from's date)`; an older gap stays
  unknown. A phone off for a whole day has a true 0 (no events, access granted): it is sent as 0.
- **D10 - Unknown is never 0.** A read whose access isn't granted before and after (`readOutcome` != APPLY) or that
  throws counts nothing and stores nothing; the day is tried again at the next sync. Since Android records events
  whatever our access, a day read later (within D9's 7) is complete: turning access back on backfills the gap. A day
  never read is absent on the server and shown as "–", never as 0.
- **D11 - Send once, retry until acked.** Counted days wait in the phone's store, `sent: false`. After the status report
  of each sync the phone posts every unsent day (oldest first, at most 8 a request); a day the answer lists as stored or
  refused is marked sent and never posted again; no answer, a 5xx or a 4xx leaves it for the next sync. The backstop
  syncs at least every 30 minutes, so a phone with power sends yesterday by about 00:31.
- **D12 - The phone's store.** One file, `screen_time_days.json` in credential-protected storage (`AtomicFile`): the
  counted days of the last 35 (the current week and four before, for the kid's page), `last_end_ms`, `history_from`,
  `kid_notified_week`. A write that fails leaves the day uncounted (counted again next sync; the count is idempotent).
  Re-enrolment clears it (no backwards compatibility on phones, root CLAUDE.md).
- **D13 - Top apps: 20 a day, each at least a minute.** A day carries its 20 longest apps of at least 60 s and
  `other_s` (the rest, and "no app"); the week's top 5 on the card is summed from the days' lists, exact unless an app
  stayed under every day's top 20 (then shown low; residue). Labels are the phone's (`PackageManager`), at most 60
  characters; D3's keys carry no label (each side words them).
- **D14 - Groups by the phone's groups at counting time.** A day carries `[{id, s}]` for the policy's groups then (an
  app in two groups - D2 of design 139 forbids it - counts in both). The server stores the group's name beside its id
  at intake; a group deleted later shows under its stored name. A phone without groups sends `[]`.
- **D15 - The week.** Monday to Sunday (ISO, both languages; the time rules' days are Monday first). **Average** =
  the week's total over its **counted** days (days with a row; today and future days aren't counted days, so the
  current week's average is over its finished days). **Change** = the average against the week before's, rounded to a
  whole per cent; shown only when both weeks have at least 3 counted days; 0 % reads "Som uka før". Both sides compute
  it by the contract's vectors.
- **D16 - The kid's switch is a policy key; the parent's push is the server's.** `launcher_ui.screen_time_kid` (bool,
  always sent, default false) turns the kid's row, page and notification on and off live. "Varsel til deg" never
  reaches the phone.
- **D17 - "Varsel til deg" is each parent's, per phone** (Q3). Stored as an off-row `(admin_id, device_id)`; no row =
  on. The event is raised once per phone and week (inbox, Activity) whatever the switches say, as every kind; the
  switch gates the push, like `notification_prefs` does for the others. Notify Me About gets no row for it: the switch
  lives with the phone.
- **D18 - The Monday job: 08:00 in Phone Setup's zone.** The family's morning, after every phone with power has sent
  Sunday (D11), outside the no-push night. It sends what it has: no waiting for a missing Sunday (the average is over
  the counted days). Fewer than 3 counted days: no event, no push (the card shows why). Idempotent by the event's
  dedup key, the week's Monday; a server down all Monday skips that week (a Tuesday report would be stale).
- **D19 - The kid's notification: Monday, the first unlock outside a rule.** Not an alarm: posted by the phone, from
  its own days (D12), at the first user-present on Monday (phone time) when no time rule locks the phone, the switch is
  on, last week has at least 3 counted days, and `kid_notified_week` isn't that week. Missed on Monday, dropped. A new
  channel at `IMPORTANCE_LOW`: no sound, no vibration, no heads-up, in any mode. Tapping opens the page; opening the
  page or the switch going off cancels it.
- **D20 - Usage access on every phone.** The setup step's `when` becomes `"always"`: without the access there is no
  history (Q4).
- **D21 - One "today" on the summary.** With no daily limit, the Skjermtid tile's "25 min brukt i dag" takes the card's
  today total (one number on the page); with a limit it keeps "25 av 60 min", the limit's count, and the card's (i)
  says why the two differ.

## 3. What counts, case by case (D1-D3)

| Case | Counts? | Why |
|---|---|---|
| An app in front, unlocked | yes, that app | D1, D2 |
| Home, the app list, Kid Settings | yes, `vibb:home` | D3 |
| Meldinger, Telefonbok, Kalender | yes, each its own key | D3 |
| A call, phone unlocked (our in-call screen or the dialer's) | yes, `vibb:phone` or the dialer | Use. Held to the ear, the proximity sensor darkens the display but Android stays interactive [aosp], so it counts on; E7 |
| A call taken at the lock screen without unlocking | no | The keyguard still shows under the call [aosp]; E7 |
| A VoIP call (Element X) unlocked | yes, that app | as any app |
| Android's lock screen lit, the glance page | no | keyguard shown |
| The boot cover, before the first unlock | no | keyguard shown; and D3's not-counted list |
| The time-rule screen, the rule pause screen | no | D3: a lock isn't use |
| An alarm ringing over the lock screen | no | keyguard shown |
| An alarm or timer screen while unlocked | yes, the clock app | in front, unlocked |
| The music app playing, screen off | no | not interactive |
| The music app in front, unlocked | yes, Vibb Musikk | in front |
| Music under another app | the app in front | D2 |
| The shade pulled down over an app | that app | no activity event; the app stays in front |
| Split screen, picture-in-picture | the last resumed side | D2 |
| The parent's Settings, setup flow, Koble til | no | D3 |
| The setup hold after enrolment | no (the first); later holds yes | D8 |
| Another user or Android 15's private space | in the total, as "no app" (Annet) | the device's screen events reach every user, the apps' don't [aosp]; residue |

## 4. The launcher

### 4.1 Count, store, send

- `timerules/AppGroups.kt`: `foldEvents` (private, the existing loop with a sink), `groupScreenMs` (unchanged output),
  `screenUse` (new: total spans, front spans per key, D2). Pure.
- `timerules/ScreenUseDays.kt` (new, pure): `vibbScreenOf(cls)` (D3), `dayWindow(date, zone, prevEnd, historyFrom)`
  (D5, D8), `dueDays(today, store, historyFrom)` (D9), `dayOf(spans, window, groups, labels)` -> `ScreenDay` (D13,
  D14: seconds floored from ms, top 20, `other_s` = total - the listed apps), `weekSummary(days)` (D15),
  `kidNoticeDue(now, store, locked, switchOn)` (D19).
- `timerules/ScreenUseHistory.kt` (new, Android): the one IO thread's reads (shared with nothing else; one read in
  flight), the store (D12), the send (D11) called by `MdmSyncWorker` after the status report, and `ScreenTimeToday`
  (D7). Reads `UsageAccess.granted` before and after each query (D10).
- `MdmSyncWorker`: after the report, `ScreenUseHistory.countAndSend()`; the report builder takes
  `ScreenTimeToday.forReport()` (cached up to 15 min, `null` without access or before `history_from`).
- `history_from` is written once at the first sync with an accepted policy and no setup hold (D8).

### 4.2 The kid's row and page

- **Row**: a card of its own right under Snarveier's, one row "Skjermtid" with today's total as a quiet value and a
  chevron; shown while `screen_time_kid` is on (Q1), gone at once when it goes off (the cached policy's listener, as
  Kid Settings' other parts).
- **Page** `ui/kidsettings/ScreenTimeActivity` (a `KidPageActivity`, Kid Settings' fifth sub-page, in its task;
  `SubPageGuard` closes it when the switch goes off or a rule locks). The PWA card's twin in the kid's look (Mørk or
  Lys, design 78; night by default): the week label with ‹ ›, the average large with "om dagen" under it, the total and
  the change on one grey line, the seven bars stacked by the week's top three groups and Annet with a dashed average
  line, then "Grupper" and "Mest brukt" (top 5, icon, name, time) for the week or the tapped day. Weeks back as far as
  the store holds (four). The change line is plain text in the page's secondary colour: no arrow, no green or red, no
  praise, no streak. A missing day: "–" under its slot. Bars are one small custom `View` (`WeekBarsView`), page tokens
  only (`PageTokensScanTest`).
- Today on the page comes from `ScreenTimeToday` (refreshed on open).

### 4.3 The Monday notification

- Channel `launcher:screen_time` "Skjermtid", `IMPORTANCE_LOW`, made with the others; a row in
  `contracts/core/notification_channels.json` (feature `screen_time`, not orange) so About This Phone names it when the
  kid turns it off. Vibb never raises it again (design 107).
- Posted by `ScreenUseHistory` at the unlock (`ACTION_USER_PRESENT`, from `lock/PinLockRuntime`'s screen receiver,
  which already re-checks the rules there) when `kidNoticeDue` says so (D19). Under a time rule the phone is locked, the shade gone, and the notice waits for the
  first unlock after the rule; bedtime is a rule, so a Monday spent locked until 07:00 posts at the first unlock after.
  `IMPORTANCE_LOW` is silent in Do Not Disturb and outside it alike, so the silent rule's DND needs no special case.
- Content: title "Skjermtid forrige uke", text "1 t 42 min om dagen"; small icon the Vibb mark; `setAutoCancel`; one
  fixed id (a new Monday replaces it). The tap: a `PendingIntent` (immutable) of a `TaskStackBuilder` with Kid Settings
  under the page, so Back lands in Kid Settings.
- The switch off: the notification is cancelled, the row and page go.

## 5. The wire (one commit with both sides and the contract)

- **`POST /api/devices/screen-time`** (bearer; `src/device_routes.rs`; `handlers::screen_time::days`):
  `{"days": [ScreenDay, ...]}`, 1-8 days, body at most 32 KiB (413 above).
  `ScreenDay` = `{"day": "2026-12-14", "total_s": 6120, "groups": [{"id": 3, "s": 2400}], "apps": [{"pkg":
  "com.mojang.minecraftpe", "label": "Minecraft", "s": 2400}, {"pkg": "vibb:messages", "s": 600}], "other_s": 720}`.
  Checks per day (a day that fails is refused, the others stored): `day` a date within `[server today - 13, server
  today + 1]` (Phone Setup's zone; a phone's date is at most a zone apart), `0 <= total_s <= 140400` (D5's 39 h),
  at most 20 apps, each `pkg` a package name (`device_api`'s rule) or one of D3's four keys, a `label` of at most 60
  characters (control characters dropped; none for a `vibb:` key), `60 <= s <= total_s`; `other_s = total_s - sum(apps)`
  and `>= 0`; groups at most `app_groups::MAX_REPORTED`, each `0 <= s <= total_s`, an id not of this phone dropped.
  -> 200 `{"stored": ["2026-12-14"], "refused": [{"day": "2026-11-20", "reason": "too_old"}]}` (reasons `too_old`,
  `future`, `invalid`); 400 for a body that isn't JSON or has no `days` array (the phone keeps the days; D11).
- **Status: `screen_today`** (top level, optional): a `ScreenDay` of today so far, minutes rounded down (D7), through the
  same checks (`screen_time::sanitize_today`; one that fails is dropped, never the report), stored in
  `device_status.screen_today_json`. Left out without access or before `history_from`.
- **Policy: `launcher_ui.screen_time_kid`** (bool, always, never `null`). Launcher DTO `LauncherUi.screenTimeKid:
  Boolean = false`. `policy_json_keys_snapshot` (`launcher_ui`'s list, default `false`) and `PolicyResponseCompatTest`
  (true, false, missing = false, through the cache).
- **Contract `contracts/core/screen_time.json`** (new; README row: `core/screen_time.json` | 161 | by hand | server
  `screen_time::tests`, `tests::screen_time`; launcher `ScreenTimeContractTest`): `day`, `post`, `answer`, `today` (the
  status object), `limits`, `vibb_screens` (the four keys and their nb/en words), `refusals` (a day each and its
  reason), `weeks` (D15's vectors: days -> `avg_s`, `total_s`, `counted`, `change_pct` or null). Also changed:
  `core/setup_steps.json` (`usage_access` `when: "always"`, D20; its README row gains 161) and
  `core/notification_channels.json` (the `screen_time` row; its README row gains 161).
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
CREATE TABLE screen_week_push_off (
    admin_id  INTEGER NOT NULL REFERENCES admin_users(id) ON DELETE CASCADE,
    device_id INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    PRIMARY KEY (admin_id, device_id)
);
```

- **A resent day replaces** (`INSERT ... ON CONFLICT (device_id, day) DO UPDATE`): the phone sends a stored day
  unchanged, so this only matters for a re-enrolled phone, whose newer count wins.
- **Retention** (`retention::prune`, the daily pass): days before the Monday of the week 12 weeks before the current
  one (Phone Setup's zone), so the card's ‹ reaches 12 whole weeks. `screen_today_json` lives and dies with its status
  row (48 hours). A deleted phone cascades; removing a parent cascades their off-rows.
- **Privacy.** New: which apps the kid used and how long, per day, with the phone's app labels, for 12 weeks. It is
  in every backup like the rest of the database (`backups::snapshot`; the schema check compares structure, so nothing
  to add) - the Backups page needs no new words. `docs/notes/server/retention-and-crashes.md` ("Retention", "What the
  server collects") gains the table and its window; `data-model.md` the migration. Never a URL, a title, a message or
  anything an app showed: packages, labels and seconds only. Phone data never reaches the PWA as HTML (labels escaped
  by Askama, as every phone string).

## 7. The parent (PWA)

### 7.1 The card (`#screen-week`, the phone's summary)

On `/devices/{id}`, after Quick Actions and before Blocked Apps. A `.sheet`-style group, heading "Skjermtid" with its
(i). Top to bottom:

- **The week line**: ‹ "Denne uka" (or "Forrige uke", or "30. nov.–6. des.") ›; › gone on the current week, ‹ gone at the
  oldest kept week.
- **The numbers**: the average large, "om dagen" beside it; under it one grey line "Totalt 11 t 54 min · 12 % mindre
  enn uka før" (the change part only when D15 allows). The current week's average is over its finished days; on a
  Monday it has none, so the line shows today's total alone ("I dag 42 min").
- **The bars**: Monday to Sunday, each stacked by the week's three largest groups (three of the identity's tones, in
  rank order) and Annet (the muted tone: the other groups, ungrouped apps, "no app"); a dashed line at the average;
  the day's letter under each bar. Today's bar from `screen_today` while its `day` is today; a future day is empty; a
  past day without a row shows "–". A phone without groups: one tone, no legend. The legend under the bars: the
  three groups' names and "Annet", only when there are groups.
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
  - usage access missing (the setup step `usage_access` not done, `setup_status`): one orange line "Data om appbruk er
    av", its (i) saying how to turn it on, with the step's link to Device › Oppsett. Nothing else on the card changes.
- **(i)**: what counts (D1), that the limit counts differently (D21), the 12 weeks.

### 7.2 "Ukesrapport" (Device › Time, `#weekly-report`)

The last group on Device › Time, after Grupper: heading "Ukesrapport", two auto-saving switches without sub-lines -
"Varsel til deg" (this parent, this phone: `POST /devices/{id}/screen-week/push`, the off-row) and "Barnet ser
skjermtiden" (`POST /devices/{id}/screen-week/kid`, `device_policy.screen_time_kid`, the phone nudged) - and one (i).
Both answer 303 to `/devices/{id}/time#weekly-report` (never the top; `assert_lands`), 404 for an unknown phone, 500 on
a DB error; both write a Security Log `settings_saved` line as the page's others. Off is a choice: no orange, no
Attention (root CLAUDE.md, 2026-11-18).

### 7.3 The parent's event and push

Kind `screen_week` (`parent_events`), raised by the Monday job (§8) with params `{name, week, avg_s, change_pct?,
counted}`, dedup key the week's Monday, target `/devices/{id}?st_week=<monday>#screen-week`. Push title "Skjermtid
forrige uke · Anna", body "1 t 42 min om dagen, 12 % mindre enn uka før" (the mockup's words, approved, kept though the
house rule puts the name first); inbox and Activity the same words. Its push gate is new: `push::queue` sends it to
each parent without an off-row for that phone (D17), with the usual account and subscription filters.

## 8. The Monday job (`screen_week::run`)

A task spawned in `main` beside the others, ticking every 10 minutes. Each tick, in Phone Setup's zone (UTC when unset):
if it is Monday and at least 08:00, for every enrolled phone not removed: read last week's rows (Monday to Sunday,
the phone's dates), and with at least 3 counted days raise `screen_week` for that week (D18). `raise` dedups: a second
tick, a restart or two servers on one database raise nothing twice. A phone enrolled mid-week with under 3 days gets
nothing. No push before 08:00 and none after Monday; the 20-events-an-hour cap can't bite (one a phone a week).

## 9. Words (nb / en)

Checked against "Words in the UI": headings of a word or two, no sub-lines under a switch, explanations only behind
the (i), the kid's surfaces in few words, the change line neutral, orange only for missing access.

| Where | nb | en | Key |
|---|---|---|---|
| Card heading | Skjermtid | Screen time | `device.screen_week.title` |
| Week label | Denne uka / Forrige uke / 30. nov.–6. des. | This week / Last week / 30 Nov–6 Dec | `device.screen_week.this_week`, `.last_week` (`time.*` for dates) |
| Average | 1 t 42 min om dagen | 1 h 42 min a day | `device.screen_week.avg` |
| Totals line | Totalt 11 t 54 min · 12 % mindre enn uka før | Total 11 h 54 min · 12 % less than the week before | `.total`, `.less`, `.more` |
| No change | Som uka før | Same as the week before | `.same` |
| Monday, no finished day | I dag 42 min | Today 42 min | `.today_only` |
| A tapped day | Onsdag 9. des. · 1 t 12 min | Wednesday 9 Dec · 1 h 12 min | `.day` |
| Legend's rest | Annet | Other | `.other` |
| Lists | Grupper / Mest brukt | Groups / Most used | `.groups`, `.top_apps` |
| Our screens | Hjem / Meldinger / Telefon / Kalender | Home / Messages / Phone / Calendar | `device.screen_week.vibb.*`; contract `vibb_screens` |
| Missing day | – (spoken: ikke målt) | – (spoken: not counted) | `.missing_spoken` |
| Nothing yet | Ingen data ennå | No data yet | `.empty` |
| Access off (orange) | Data om appbruk er av | App usage data is off | `.no_access` |
| Access (i) | Skjermtiden telles fra Androids data om appbruk. Slå den på i Oppsett. | Screen time is counted from Android's app usage data. Turn it on in Setup. | `.no_access_info` |
| Card (i) | Tid med skjermen på og telefonen låst opp, samtaler med. Dagsgrensen teller ikke unntatte apper, så tallene kan være ulike. Dagene lagres i 12 uker. | Time with the screen on and the phone unlocked, calls included. The daily limit leaves out exempt apps, so the numbers can differ. Days are kept 12 weeks. | `.info` |
| Settings heading | Ukesrapport | Weekly report | `device.weekly_report.title` |
| Switch | Varsel til deg | Notify me | `.push` |
| Switch | Barnet ser skjermtiden | Child sees screen time | `.kid` |
| Settings (i) | Mandag morgen kommer et varsel om forrige uke. «Varsel til deg» gjelder bare deg. Når barnet ser skjermtiden, får det sitt eget varsel og en side under Innstillinger. | On Monday morning a notice about last week arrives. "Notify me" is just for you. When the child sees screen time, they get their own notice and a page in Settings. | `.info` |
| Push / inbox title | Skjermtid forrige uke · Anna | Screen time last week · Anna | `events.screen_week.push.title`, `.inbox.title` |
| Push / inbox body | 1 t 42 min om dagen, 12 % mindre enn uka før | 1 h 42 min a day, 12 % less than the week before | `events.screen_week.body*` |
| Kid Settings row | Skjermtid | Screen time | `kid_settings_screen_time` |
| Kid page title | Skjermtid | Screen time | (the row's) |
| Kid page week | Denne uka / Forrige uke / 30. nov.–6. des. | This week / Last week / 30 Nov–6 Dec | `screen_time_this_week`, `_last_week` |
| Kid page average | 1 t 42 min / om dagen | 1 h 42 min / a day | `screen_time_avg`, `screen_time_per_day` |
| Kid page totals | Totalt 11 t 54 min · 12 % mindre enn uka før | Total 11 h 54 min · 12 % less than the week before | `screen_time_total`, `_less`, `_more`, `_same` |
| Kid page lists | Grupper / Mest brukt | Groups / Most used | `screen_time_groups`, `_top` |
| Kid notification | Skjermtid forrige uke / 1 t 42 min om dagen | Screen time last week / 1 h 42 min a day | `screen_time_notice_title`, `_text` |
| Channel | Skjermtid | Screen time | `notification_channel_screen_time`; contract row |

Durations: "1 t 42 min", "42 min", "0 min" (nb); "1 h 42 min" (en). Per cent with a space before %.

## 10. Android 14-17

- **Usage events [docs].** `queryEvents(begin, end)` (API 21) and every event type the fold reads (API 28/29) behave
  alike on 14-17 as far as the docs say; design 139's gate rows confirmed the fold's event order on 14 and 16. Android
  15's `queryEvents(UsageEventsQuery)` (API 35, type filter) is not used: one path on all four.
- **Retention [aosp].** Daily files, events included, pruned after about 10 days (`UsageStatsDatabase.prune`), unchanged
  14-16 as far as known; the events of an uninstalled package are deleted (`pruneUninstalledPackagesData`, Android 11+),
  so a backfilled day loses an app removed since (its time falls to "no app"). E5 reads the oldest daily file on 14
  and 16. A hard power loss drops the events not yet flushed (Android writes them about every 20 minutes and at
  shutdown) [aosp]: residue.
- **Visibility [aosp].** Android 11+ filters events of packages the caller can't see; Vibb One holds
  `QUERY_ALL_PACKAGES` [code], so every app is visible.
- **Keyguard and calls [aosp].** KEYGUARD_SHOWN/HIDDEN come from the lock screen's shown state, which stays shown while
  a call or alarm occludes it; the proximity sensor's screen-off keeps the device interactive. E7 checks both on 14
  and 16.
- **The notification [docs].** `IMPORTANCE_LOW`: shown in the shade, no sound, vibration or heads-up, on 14-17.
  `POST_NOTIFICATIONS` is held already (Vibb One posts messages and calls). Android 16 groups four or more ungrouped
  notifications of one app by itself: harmless for one. Android 15+'s notification cooldown softens bursts only.
  `PendingIntent.FLAG_IMMUTABLE`, as every PendingIntent of ours.
- **Lock task [code].** The shade is gone while a rule locks (`featuresWhileLocked`), hence D19's first unlock outside
  a rule.
- **No API above 34** is used: no `SDK_INT` gate. **17 isn't run**: this round's emulator rows are on 14 and 16 only
  (the lowest and the Jelly Star's), and nothing new in 17 is used.

## 11. Files

**Launcher** (M): `timerules/AppGroups.kt` (`foldEvents`, `screenUse`), `timerules/ScreenUseDays.kt` (new, pure),
`timerules/ScreenUseHistory.kt` (new: reads, store, send, today, the notice), `lock/PinLockRuntime.kt` (the
unlock hook), `server/MdmSyncWorker.kt` (count and send after the report), `server/dto/StatusReportRequest.kt`
(`screenToday`), `server/dto/ScreenTimeDays.kt` (new), `server/MdmApi.kt` (the route), `server/dto/PolicyResponse.kt`
(`screenTimeKid`), `ui/kidsettings/ScreenTimeActivity.kt` + `WeekBarsView.kt` (new) + layouts, `KidSettingsActivity.kt`
and `activity_kid_settings.xml` (the card), `AndroidManifest.xml` (the page), `notify/NotificationChannels.kt` and
`Notifications.kt` (the channel), `setup/SetupSteps.kt` (`usage_access` always), `res/values*/strings.xml`.

**Server** (M): `migrations/0194_screen_time.sql`; `src/screen_time.rs` (new: checks, intake, week summary, the
card's view), `src/handlers/screen_time.rs` (new: the route, the two switches), `src/screen_week.rs` (new: the job),
`src/device_routes.rs`, `src/main.rs` (the task, the admin routes), `src/handlers/device_api.rs` (`screen_today`,
`launcher_ui.screen_time_kid`), `src/models.rs`, `src/parent_events.rs` (`Kind::ScreenWeek`), `src/push.rs` (its
gate), `src/retention.rs`, `src/setup_status.rs` (`always`), `src/handlers/quick_actions.rs` (D21),
`src/handlers/device_pages.rs`, `templates/device_detail.html`, `templates/device_time.html`,
`static/screen-week.js` (new), `static/style.css` (`?v` bumped), `src/i18n/{en,nb}.json`.

**Contracts**: `core/screen_time.json` (new, README row), `core/setup_steps.json`, `core/notification_channels.json`.

**Docs**: `docs/notes/server/device-api.md`, `data-model.md` (0194), `retention-and-crashes.md`, `pwa.md`,
`notifications.md`, `setup-status.md`; `docs/notes/launcher/time-rules.md` (a section), `kid-settings.md` (the page).

## 12. Tests, emulator rows, build order, sizes

**Unit (lean):**
- Launcher: `AppGroupsTest` unchanged and green (D6's guard); `ScreenUseDaysTest` over synthetic events - front
  attribution with split screen, the lock screen and keyguard excluded, a call unlocked counted, our not-counted
  screens, the 6 h lookback, a day across a reboot, DST 23/25 h, a zone change west and east (no gap, no double), D9's
  due days (7 back, not before `history_from`, a counted day never again), D10 (no access counts nothing), D19's
  timing (Monday first unlock, not under a rule, once a week, under 3 days none); `ScreenTimeContractTest` (the day's
  encoding, the four keys, the `weeks` vectors); `PolicyResponseCompatTest`; `NotificationChannelsTest` and
  `SetupStepsTest` pick up their contract rows.
- Server: `screen_time::tests` (every `refusals` case, the `weeks` vectors); `tests::screen_time` (a POST stores and
  answers, a resent day replaces, a mixed post stores the good days, 413, `screen_today` kept and a bad one dropped
  with the report kept, retention keeps 12 weeks, the card's empty, missing-day and no-access states, the two switches
  land at `#weekly-report`, the Monday job raises once per week at 08:00 Phone Setup's time with 3+ days and not with 2,
  its push skips a parent with the off-row and reaches the other); `policy_json_keys_snapshot`; the i18n tests and
  `nb_pages_have_no_english` as they stand.

**Emulator** (Android 14 and 16 only; the owner's OK first, timeboxed, the gate recipe; jelly36 for screenshots):
- **E1 - a stopwatch day.** Unlocked: app A 5 min, B 3 min, Meldinger 2 min, Home 1 min; the lock screen lit 2 min; a
  locked minute. `screen_today` within 10 s of each (rounded to minutes) and the lock screen absent.
- **E2 - over midnight** (overnight gate). Use before and after 00:00: yesterday's day reaches the server by the
  first sync after (`screen_time_days`), today starts at 0; the card's bars agree.
- **E3 - off over midnight.** Shut down at 23:50, boot at 00:20: yesterday sent at the first sync, ending at the
  shutdown.
- **E4 - access off.** `appops set <pkg> GET_USAGE_STATS deny` for a day boundary: nothing sent, the card's orange
  line; `allow`: the gap backfilled at the next sync, the line gone.
- **E5 - retention.** `dumpsys usagestats` lists the oldest daily file (expected about 10 days back, D9).
- **E6 - the kid.** Switch on: the row and page appear without a restart; the page's bars match the card; switch
  off: both gone, the page closes. A debug-build broadcast makes `kidNoticeDue` read "Monday": the notification posts
  at the next unlock, silent, and opens the page over Kid Settings; under a rule it waits until the rule ends.
- **E7 - calls.** `adb emu gsm call`, answered unlocked, a minute: counted under Telefon; answered at the lock screen
  without unlocking: not counted. The proximity screen-off kept interactive (`dumpsys power`).

**Build order:** one round, server first (migration, route, status field, policy key, card, switches, job; tagged and
released before the launcher), then the launcher RC whose `min_server` names it. The API change, the contract files
and the launcher's DTOs and sender go in one commit.

**Sizes:** server **M** (the card the largest part), launcher **M** (the day count and its edge cases, the kid's page),
contracts S. One migration (0194). Seven emulator rows on two versions, E2 and E3 in an overnight gate.

## 13. Questions to the owner

- **Q1 - The kid's row.** Recommended: the row "Skjermtid" stays in Kid Settings while "Barnet ser skjermtiden" is on
  (the kid can look any day). Alternative: no row; the page only from Monday's notification.
- **Q2 - Per-app times for the kid.** Recommended: yes, the page is the card's twin with "Mest brukt" (it is the kid's
  own use, as on an iPhone). Alternative: groups only on the kid's page.
- **Q3 - "Varsel til deg": each parent's or the phone's?** Recommended: each parent sets it for themselves, per phone
  (as Notify Me About is per parent). Alternative: one switch per phone for every parent.
- **Q4 - Usage access on every phone.** Recommended: yes, the setup step always applies (there is no history without
  it). The cost: a phone whose lock-screen reads you turned off and that has no app groups gets "Data om appbruk" as a
  new step left in its setup. Alternative: only with groups or front reads as today, and such a phone shows "Data om
  appbruk er av" on the card.
- **Q5 - Where "Ukesrapport" lives.** Recommended: Device › Tid's last group (with the limit and the groups).
  Alternative: right under the card on the phone's summary.

## 14. Not chosen

- **The daily limit's minutes as the history** - they leave out exempt apps and our free screens; the owner wants all
  use (D1).
- **A live per-app ledger** beside the limit's - a second running count to keep right across reboots, process deaths
  and midnights; Android's own record recounted once a day needs none (D4).
- **The server deriving groups from all apps** - it would need every app's time every day; the top 20 plus the groups
  is smaller (D13, D14).
- **A GET for the kid's page** - the phone already has its days; the page works offline (D12).
- **An alarm at 08:00 for the kid** - a notification the kid sees at the first unlock is the same, and never lands
  under a rule (D19).
- **Waiting for a late Sunday before the parent's push** - a phone off on Sunday night may stay off; the report says
  "om dagen" over the counted days (D18).
- **Praise, streaks, green or red on the change** - the owner's neutral line.

# Design 162: "Husk!" - the parents' notes on the kid's phone

Status: design note, **revision 1**, 2026-12-16, branch `design-162-husk` (from `main` 18cdb6203). Not built. Two
questions for the owner (§14); the build can start on the defaults given there.
PLAN's queue item "'Husk!' notes from the parents on the glance" (approved 2026-11-17, frozen until the consolidation,
mockups 2026-12-16 on a private Design canvas, not in the repo, approved the same day). The owner's choices with the
mockups: one-off notes are the main case, a weekly repeat a bonus; Husk lives on the phone's page in Quick Actions
(never on Enheter); the PWA route, not a shared calendar ("Husk:" calendar titles were considered and dropped for now,
§15); no push to the parent when the kid ticks, the parent sees the tick time in the PWA; ticking happens only in
Kalender (unlocked), never on the lock glance. The three screens are described in words and the copy table here (§10).

Marks: **[code]** this repo at 18cdb6203; **[docs]** developer.android.com as we know it, not re-read for this note;
**[assumed]** not checked. What matters among [docs]/[assumed] is an emulator row in §13.

## 0. Verdict

Buildable on what is there, with no new mechanism on either side. The policy already carries per-phone data that the
phone reads leniently field by field (`calendar`), a parent's change already reaches the phone in seconds (the SSE
nudge, `state.command_notify`), the phone already posts small idempotent records with per-item answers (design 161's
screen-time days, r13's time requests), the glance already has a calm row that opens Kalender on today
(`GlanceCalendarRow`, `GlanceTarget.Day`) and the rule logic for it (`glanceUsableUnderLock`), and Quick Actions
already opens sheets in place (`quick-sheets.js`, `?open=`). New:

1. **Server**: migration `0195_husk.sql` (`husk_notes`, `husk_ticks`), the fourth Quick Actions tile and its sheet
   (`POST /devices/{id}/husk`, `.../husk/{note}/remove`), the policy's `husk`, `POST /api/devices/husk/ticks`, a
   retention line. Contract `core/husk.json`.
2. **Launcher**: a pure model (`husk/Husk.kt`: which notes show now, the row's text, the tick queue's plan), a small
   store (the ticks file and the sender), the glance's Husk row (first among the rows), and Kalender's Husk card on
   today's page with a checkbox per note.

Size: server **M** (the sheet and its form the largest part), launcher **M** (S-M: the row and the card are small, the
queue and the boundaries need care), contracts **S**. One migration (0195). Emulator rows on 14 and 16 (§13), the
window's edges by a debug clock, no overnight gate.

## 1. What the code says

- **Quick Actions [code].** `device_detail.html`'s `#quick`: `.qa-grid` (`style.css:3455`, `repeat(3, minmax(0, 1fr))`)
  of `<a class="qa">` tiles - Skjermtid (teal), Pause regler (indigo, only while `qa.pause_tile`), Slå på regel
  (indigo) - each `?open=<sheet>#quick` with `data-sheet`; the sheets (`.qa-sheet`, `hidden` but the one `?open=`
  names) render below the grid with a head row (`.qa-head`: tile, title with `tabindex="-1"`, Lukk with
  `data-qa-close`). `quick_actions.rs` builds `QuickActions` (`open: Option<&'static str>`, the lines).
  `quick-sheets.js` (`?v=4`, ES5, `jstest/quick-sheets.test.js`) opens a tile's sheet in place, focuses
  `<sheet>-title`, closes on Lukk, and on `handy:swapped` reads the page again; a refresh in place brings "the sheets as
  the server draws them" (design 103). The Regler sheet's refusals return through `rules_now::back` to
  `/devices/{id}?done=<code>&open=rules...#quick`, so the sheet renders open with its reason.
- **Saves without a jump [code].** Every form posts and redirects to an element the answer still has
  (`TestApp::assert_lands`); `scroll-restore.js` and `swap.js` keep the place (`docs/notes/server/pwa.md`, "Fix round
  2026-10-06", "Saves in place"). axum's `Form` can't read repeated fields: `Bytes` + `form_urlencoded`
  (`handlers::devices::update_policy`).
- **The nudge [code].** `state.command_notify.send(device_id)` wakes the phone's SSE stream; the phone syncs and asks
  `GET /api/devices/policy` with its ETag (`policy_etag` over the served bytes, 304 when equal).
- **The policy's `calendar` [code].** Read on the phone as a `JsonElement`, field by field (`day/CalendarPolicy.kt`,
  `calendarPolicy`): anything it can't use is dropped, never the policy (`ServerJson` has no `coerceInputValues`, so a
  typed field with a bad value would fail the whole decode).
- **Text cleaning [code].** `calendar::clean(raw, max)` (`calendar.rs:196`): whitespace runs one space, control, bidi
  and invisible characters out (`is_dropped`), NFC, at most `max` code points, trimmed.
- **The phone's day on the server [code].** `device_api::phone_zone(report, setup)`: the phone's reported zone
  (`time_state.zone`), else Phone Setup's - already the zone of the time requests' "day" and the weather.
- **The glance's rows [code].** `GlancePanel.shownRows()` = `glanceRowsUnderLock(listOfNotNull(reminder) +
  glanceWithSms(kept, sms), rowLock)`; `GLANCE_MAX_ROWS` = 8, the compact music tile from 2 rows. `GlanceRow` is a
  sealed interface (`badges/GlanceRows.kt`); `glanceRowTarget` maps a `GlanceCalendarRow` to `GlanceTarget.Day(epochDay)`,
  and `glanceUsableUnderLock` lets a `Day` target through only when every rule in force allows Kalender
  (`lock.calendarUsable`) - never under the used-up budget alone. Kalender's reminder row is `SwipeMode.HELD` (no
  dismiss), one TalkBack node with "Lås opp og åpne Kalender" (`glance_reminder_action`), frosted like every row.
  Posts the glance doesn't show never wake or buzz (`GlanceStore.putPosted`); the calendar row is no post at all.
- **Dagen [code].** `DayActivity` (a task of its own; `DayActivity.intent(context, day)`), `ViewPager2` of days,
  `DayListAdapter` with item types (rows, the legend last), a minute tick, redirect to the time-rule screen unless every
  rule in force allows Kalender; `CalendarStore.tileShown()` = Dagen on Home, a readable provider, and a calendar shown
  or the kid's own to come; `dagenOn` closes Dagen when the policy turns it off.
- **Storage [code].** The accepted policy is `LauncherPreferences.mdm().kidModePolicy()` (`cachedPolicy()`, memoised
  decode), credential-protected: nothing of the policy is readable before the first unlock after a boot.
- Next free migration on `main`: **0195** (`server/CLAUDE.md`; `server/migrations/` ends at 0194 at 18cdb6203, and no
  branch has a 0195). The builder checks again before the first commit.

## 2. Decisions

- **D1 - A note belongs to one phone; "Også" makes copies.** One `husk_notes` row per phone, no link table. Each phone
  shows, ticks and loses its note on its own (the sheet is per phone, its × removes that phone's copy); nothing is
  shared after the add, so a link would only be a second key to keep. "Også Telefon 2" in the form inserts the same
  text and days for each ticked phone in one transaction.
- **D2 - A note is a date or weekly days; no edit.** A one-off has a date (the phone's local date); a weekly note has
  1-7 weekdays and no date. A change is remove and add (40 characters; an edit form would double the sheet).
- **D3 - Text: the calendar's cleaning, 1-40 code points.** `calendar::clean(raw, 40)`; empty after cleaning is a
  refusal. The field has `maxlength="40"` (UTF-16 units; the server's cut is the rule). The phone shows the text as it
  comes, plain text, cut by its layout; it doesn't apply the calendar's title rules (the parent wrote it).
- **D4 - Caps: 5 a day, 30 in all, per phone.** At the add, for every target phone: the notes due on any day the new
  note falls on (one-offs on that date plus weekly notes on that weekday; for a weekly note, every chosen weekday's
  weekly notes) stay at most **5**, and the phone's notes (one-offs from its today on, and weekly ones) at most **30**.
  One target over either cap refuses the whole add (one transaction, nothing stored) with a flash naming the phone
  (§7.4). A weekly note added later can still push one dated day to 6 (residue); the phone shows at most **8** a day
  (the first 8 by id) as its own ceiling. Why 5: the glance joins the texts on one line and the card should fit a
  screen at font 1.3; the owner's case is one or two.
- **D5 - The day is the phone's local date.** The phone shows a note when its own local date (`ZoneId.systemDefault()`)
  is the note's date, or its weekday is among the note's days. The wire carries plain dates (`YYYY-MM-DD`) and ISO
  weekdays (1 = Monday), never instants. The server's "today" for a phone is the date in `device_api::phone_zone`
  (its reported zone, else Phone Setup's), for the sheet, the tile's line, "I dag"/"I morgen" and the caps. "Også"
  copies get the same date: a date is a date on every phone.
- **D6 - The window: 06:00 to midnight, the phone's time.** A note of today shows on the glance and in Kalender from
  06:00 local time to 24:00 (`HUSK_FROM_MINUTE` = 360 in the contract); before 06:00 nothing, at midnight it is gone
  (the next day's notes wait for 06:00). The PWA shows today's notes all day (it is the parent's view).
- **D7 - The notes ride the policy, and a change nudges.** The policy gains `husk` (always): `{"notes": [...]}`, the
  phone's one-offs dated from its today - 1 on, and its weekly notes, in id order. Why the policy and not a route of
  its own: it is fetched every sync with ETag/304 already, cached atomically with the rest, readable offline, and a
  nudge brings it in seconds; the whole set is at most 30 small notes (about 8 KB worst case, §5). Every add and remove
  nudges each phone it touched. The day's turn needs no nudge: the phone picks today from what it holds; the server's
  filter (today - 1) changes the bytes once a day, one 200 instead of a 304.
- **D8 - The phone reads `husk` leniently.** `PolicyResponse.husk: JsonElement? = null`, read by the pure
  `huskPolicy(element)` as the calendar is: missing or not an object = no notes; a note without a positive id, without
  a text, with both or neither of a valid date and valid days, or with a day outside 1-7 is dropped alone. A bad note
  can never fail the policy (which would put the phone on its fallback plan).
- **D9 - The kid's tick has one writer: the phone.** The tick state lives on the phone (its file, D21) and is posted to
  `POST /api/devices/husk/ticks`; the policy does not echo ticks back. One writer means no merge between a pending
  untick and an older echo. The server stores the newest state per (note, day) by the phone's `at_ms`
  (last-writer-wins: a resent or older change changes nothing), so every post is idempotent.
- **D10 - Sending a tick: soon, and after each sync, never stuck.** A tick or untick is written to the file first
  (`sent: false`, a newer change of the same (note, day) replaces the queued one), then sent 2 s after the last change
  (one in flight, off the main thread; a quick tick-untick-tick sends once), and again after each sync's status report
  while anything is unsent (the backstop syncs every 30 minutes). The server answers each tick stored or refused; both
  mark it sent. No answer or a 5xx keeps it. A whole-body 400 or 413 (which the bounds make impossible) splits the
  post into single ticks; a single tick answered 400 on three tries is dropped (logged) - design 161's D12.
- **D11 - The tick time the parent sees.** "Huket av 07:42" is `min(at_ms, received)` in the phone's zone (D5): the
  phone's time of the tap, never later than the server got it (a phone clock ahead can't write the future). The phone's
  clock is network time and the kid can't change it (`DISALLOW_CONFIG_DATE_TIME`). An untick shows "Ikke huket av".
- **D12 - Remove is a delete.** The × deletes the note and its ticks (`ON DELETE CASCADE`); nothing reads a removed
  note, so nothing keeps it. A tick posted for it later is answered `gone` and dropped. In "I dag" only a one-off has a
  ×; a weekly note's × is in "Senere" and removes every week (skipping one day of a weekly note is not offered:
  later, §15). No confirm: a note is quick to write again.
- **D13 - Retention: two days.** The daily pass (`retention::prune`) deletes one-offs dated more than 2 days before
  today in Phone Setup's zone (a day's margin for a phone in another zone) and ticks of such days; a weekly note stays
  until removed, its ticks go after 2 days. A deleted phone cascades. Nothing older is shown anywhere.
- **D14 - The glance's Husk row: first, held, counted.** `GlanceHuskRow(epochDay, texts)` joins `GlanceRow` and goes
  first in `shownRows` - before Dagen's reminder row (`listOfNotNull(husk, reminder) + ...`) - and counts toward
  `GLANCE_MAX_ROWS`, the "more" line and the compact tile like any row. `SwipeMode.HELD` (no sideways dismiss, no
  "Fjern"): it goes when its notes are ticked, which is the point. Its tap is `GlanceTarget.Day(today)` through
  Android's pad, `GlanceOpen.DAY`, Kalender on today - the reminder row's exact path. It is no post: it never wakes
  the screen, buzzes or sounds, also not at 06:00 (the kid sees it when they look).
- **D15 - The row says what is left.** Title "Husk!", text the texts of today's notes **not yet ticked**, joined
  " · " ("Gymtøy · Ta med nøkkel"), one line, two from a 720 dp tall screen (`@integer/glance_row_text_lines`, as every
  row), ellipsised at the end. The icon slot: the mockup's peach ring (`kid_accent`) with the note glyph. With every
  note ticked the row goes; with none due or outside D6's window there is none.
- **D16 - Under a time rule: Kalender's own rule.** The row's target is `Day`, so `glanceRowShownUnderLock` shows it
  only where every rule in force allows Kalender, and never under the used-up budget alone - the house rule of
  2026-11-20 ("only what the lock allows"), as the brief and the reminder row have it. Cost: a morning note under a
  bedtime rule that runs past 06:00 shows only when the rule ends (Q1). Back as it was when the rule ends or is paused.
- **D17 - Kalender's Husk card: today's page, the kid ticks.** On today's page only, inside D6's window, a card first in
  the list (an item type of `DayListAdapter` before the events and the empty state): the heading "Husk!" with the peach
  ring, one row per note (D4's 8 at most, id order) with a checkbox and the text. A tap on the row or the box ticks
  and unticks at once (written, then sent, D10); ticked = struck through and dimmed (`kid_core_dim`). All ticked: the
  ring goes and "Alt klart" stands beside the heading in `kid_core_dim`; the rows stay (struck through), so an untick
  is always possible. No sound but the system's click, no confetti, no counter (`launcher-look`). The card leaves at
  midnight with the window (the page keeps its date, so it becomes yesterday's page, which has no card).
- **D18 - Ticking only in Kalender.** Never on the glance (the row has no checkbox, no action but the unlock), never in
  a notification. So a tick always comes from an unlocked phone, under a rule only where Kalender is allowed.
- **D19 - Husk needs Kalender.** The row and the card show only while Dagen is on (`dagenOn`, Kalender on Home): with
  Kalender off there is nowhere to tick. `CalendarStore.tileShown()` gains "or the policy has a Husk note", so a phone
  with no calendar still has the Kalender tile while it has notes (a tile that came and went with each day's notes would
  move Home around; with any note it stays). The PWA's sheet shows one orange line while the phone's Kalender is off
  (`device_policy.calendar_on_home` = 0): the switch stops the sheet's notes reaching the kid (root `CLAUDE.md`,
  "Words in the UI"), so it is not a choice to stay quiet about here; nowhere else.
- **D20 - The date chip "Annen dag".** The approved sheet's "Senere" list holds a dated note, so the form needs a way to
  write one beyond tomorrow: a fourth chip "Annen dag" that shows a native date field (`<input type="date">`, from the
  day after tomorrow to today + 60). Q2.
- **D21 - The phone's store.** Notes: the cached policy, nothing else (no copy to keep in step). Ticks:
  `husk_ticks.json` in credential-protected storage (`AtomicFile`), entries `{note, day, ticked, at_ms, sent, tries}`,
  kept 3 days, an entry for a note the policy no longer holds dropped once it is sent or answered `gone`. Re-enrolment
  clears it; no migration of any older form (root `CLAUDE.md`: no backwards compatibility on the phones). Before the
  first unlock after a boot the policy is unreadable, so there is no Husk row (the reminder row's case too).
- **D22 - The day's edges without an alarm.** `HuskNow` is computed from the cached policy and the ticks in memory,
  cheap and on the main thread: at every glance page start and screen-on (so the first frame at 06:01 already has the
  row - no stale frame, unlike the calendar's provider read), on every policy change and tick, and at the next
  boundary (06:00 or midnight, the pure `nextHuskBoundary(now, zone)`) by one main-thread callback while the glance
  page or Dagen is up. No alarm, no wake: a phone lying dark at 06:00 shows the row when it is next looked at. A
  time or zone change recomputes (the panel's and Dagen's existing listeners).
- **D23 - Nothing reaches the parent but the sheet.** No push, no inbox event, no Activity line, no Security Log line
  for a note or a tick (the owner: no push on a tick; a note is not a setting or a security matter). The tile's line and
  the sheet are the parent's view.
- **D24 - The PWA: a fourth tile, two columns.** `.qa-grid` becomes two columns at every width (2 x 2 with four
  tiles; with three - no rule, so no Pause regler - Husk! sits alone on the second row at half width, in the tiles'
  order Skjermtid, Pause regler, Slå på regel, Husk!). The sheet's forms land on `?open=husk#husk-sheet` (§7).

## 3. What shows when (D5, D6, D14-D19)

| Case | Glance row | Kalender card | PWA |
|---|---|---|---|
| Today 05:59, a note for today | none | none | listed under "I dag", "Ikke huket av" |
| Today 06:00-23:59, nothing ticked | "Husk!" + all texts | the card, all boxes empty | tile "0 av 2 huket av" (tint) |
| One of two ticked | the other's text | one struck through | "1 av 2 huket av"; "Huket av 07:42" |
| All ticked | none | "Alt klart", all struck through | "Alt huket av i dag" (quiet) |
| Unticked again | back | box empty | "Ikke huket av" |
| Midnight | gone | gone (today's page is yesterday's) | the new day's notes |
| A note for tomorrow | none | none (tomorrow's page has no card) | under "Senere": "I morgen" |
| A weekly note on its day | as a one-off | as a one-off | in "I dag" with its repeat line; in "Senere" with its × |
| A rule allowing Kalender | shown | Kalender usable | as above |
| A rule not allowing Kalender, or the budget used up | not shown | Kalender redirects to the time-rule screen | as above (Q1) |
| Kalender off on the phone | none | none (Dagen closed) | the sheet's orange line |
| Before the first unlock after a boot | none | - | as above |
| Phone offline at the add | arrives at the next sync | same | listed at once |
| Ticked offline | goes at once | struck through | the tick when the phone is back (D10) |

## 4. The launcher

### 4.1 Pure (`husk/Husk.kt`, `HuskTest`)

- `huskPolicy(element): List<HuskNote>` (D8); `HuskNote(id, text, date: LocalDate?, days: Set<DayOfWeek>)`.
- `huskDue(notes, date): List<HuskNote>` - the notes of `date` (D5), id order, at most `HUSK_DAY_MAX` = 8 (D4).
- `huskNow(notes, ticks, now: ZonedDateTime): HuskDay?` - `null` outside 06:00-24:00 or with nothing due, else the
  date, the notes and each one's ticked state from the newest local tick (D6, D9).
- `huskRowText(day): String?` - the unticked texts joined " · ", `null` when all are ticked (D15).
- `nextHuskBoundary(now, zone)` - the next 06:00 or midnight in local time (DST days included: a 06:00 that doesn't
  exist is the first minute after it; the zone's own rules) (D22).
- `huskTick(store, note, day, ticked, nowMs)` - the store with the change queued (D10's coalescing);
  `huskSendPlan(store, answer)` - what the answer marks sent, splits or drops (D10); `huskPrune(store, notes, today)`
  (D21's 3 days and gone notes).

### 4.2 Store and send (`husk/HuskStore.kt`, Android)

- One object: the ticks file (D21) read once into memory; `now()` = `huskNow(huskPolicy(cached), ticks, now)`;
  `tick(note, ticked)` (main thread: memory at once, the file and the send on one IO executor); listeners for the
  glance panel and Dagen.
- The sender: `MdmApi.huskTicks(body)` on the shared server client (the transport rule, `ServerClients.base`), at
  most 20 ticks a post, D10's timing; `MdmSyncWorker` calls `HuskStore.sendPending()` after the status report.
- `CalendarStore.tileShown()` gains `|| huskPolicy(...).isNotEmpty()` (D19).

### 4.3 The glance row

- `badges/GlanceRows.kt`: `GlanceHuskRow(epochDay, text)` (`timeMs` = the day's 06:00, unused for order: it is placed
  first). `glanceRowTarget` -> `GlanceTarget.Day(epochDay)`; so `glanceRowShownUnderLock` and the tap's checks follow
  Kalender's (D16) with no new branch.
- `GlancePanel.shownRows()`: `listOfNotNull(huskRow, reminder) + glanceWithSms(kept, sms)` before
  `glanceRowsUnderLock`; the panel listens to `HuskStore` between start and stop (a change that leaves the row as it
  was renders nothing) and posts D22's boundary callback.
- The view: `view_lock_glance_row.xml` as the reminder row binds it - title "Husk!", the text line, the peach ring in
  the icon slot (`bg_glance_husk_ring`: a 2 dp `kid_accent` ring around the glyph `ic_husk`, the note-with-tick of the
  mockup, Material Symbols, Apache-2.0); no time. `SwipeMode.HELD` (the gesture gets a cancel, no tap - the reminder
  row's E5 L2). Frosted with every row (`GlanceGlassCards`).
- TalkBack: one node, "Husk: Gymtøy, Ta med nøkkel" (`glance_husk_spoken`, the texts joined ", "), click label
  `glance_reminder_action` ("Lås opp og åpne Kalender"); `setAccessibilityDataSensitive(YES)` as every row; no "Fjern".

### 4.4 Kalender's card

- `DayListAdapter`: item type `HUSK` at position 0 of the page whose date is today, while `HuskStore.now()` is not
  `null`; `DayActivity` rebinds today's page on `HuskStore`'s listener and at D22's boundaries (its minute tick
  already runs).
- `item_day_husk.xml`: a card in Dagen's card look (the night ground, Dagen's radius and padding); the heading row
  "Husk!" in Dagen's label style (shown in capitals as the mockup's "HUSK!", the string itself "Husk!" so TalkBack
  says the word), the 16 dp peach ring before it while anything is unticked, "Alt klart" after it when all are; then
  one row per note: a `CheckBox` (48 dp target, tinted `kid_accent`) and the text (Dagen's row text size, wrapping to
  two lines, ellipsised after). Ticked: `Paint.STRIKE_THRU_TEXT_FLAG` and `kid_core_dim`.
- TalkBack: the heading `isAccessibilityHeading`, read with "Alt klart" when all are ticked; each row one checkable
  node ("Gymtøy, avkrysset" - Android's own state words), click toggles.
- The page's tokens only (`PageTokensScanTest`); `KidScreensEscapeTest` already scans `ui/day`.

## 5. The wire (one commit with both sides and the contract)

- **Policy `husk`** (always; `husk::policy_husk`): `{"notes": [{"id": 41, "text": "Gymtøy", "date": "2026-12-17",
  "days": []}, {"id": 42, "text": "Ta med nøkkel", "date": null, "days": [2, 4]}]}` - one-offs with `date` >= the
  phone's today - 1 (D7) and `days` `[]`; weekly ones with `date` `null` and 1-7 ISO days ascending; id order. At most
  30 + the few of yesterday; worst case about 8 KB (40 four-byte characters a note). A read error fails the policy
  (500, the phone keeps its cache), as `calendar` does. Launcher DTO `PolicyResponse.husk: JsonElement? = null` (D8).
  `policy_json_keys_snapshot` gains `husk` (a fresh phone `{"notes": []}`); `PolicyResponseCompatTest`: present,
  missing, `null`, not an object, one bad note among good ones (the others kept), all through the cache.
- **`POST /api/devices/husk/ticks`** (bearer; `src/device_routes.rs`; `handlers::husk::ticks`): `{"ticks": [{"note":
  41, "day": "2026-12-17", "ticked": true, "at_ms": 1797490920000}]}`, 1-20 ticks, body at most **4 KiB** (413 above).
  -> 200 `{"ticks": [{"note": 41, "day": "2026-12-17", "stored": true}, {"note": 9, "day": "2026-12-17", "stored":
  false, "reason": "gone"}]}`, one entry per posted tick in its order. Reasons: `gone` (no such note of this phone),
  `not_due` (the note isn't due that day: another date, or the weekday not among its days), `stale` (`day` outside
  the phone's today - 1 to today + 1 by D5's zone), `invalid` (a day that doesn't read, `at_ms` <= 0). A stored tick:
  `INSERT ... ON CONFLICT (note_id, day) DO UPDATE ... WHERE excluded.at_ms >= husk_ticks.at_ms` (D9). 400 only for a
  body that isn't JSON or has no `ticks` array, or one outside 1-20. Never an inbox event, a push or a nudge.
- **Contract `core/husk.json`** (new; README row: `core/husk.json` | 162 | by hand | server `husk::tests`,
  `tests::husk`; launcher `HuskContractTest`): `policy` (the example above), `post`, `answer`, `limits` (`text_max`
  40, `day_max` 5, `phone_max` 30, `phone_day_max` 8, `ticks_max` 20, `body_max` 4096, `from_minute` 360,
  `date_ahead_days` 60, the worst-case policy), `notes_read` (D8's vectors: a note each and whether it is kept),
  `due` (notes, date -> ids, weekly and DST days), `window` (local times -> shown or not), `refusals` (a tick each and
  its reason).
- `min_server` (design 140): the launcher RC names the server release that has the route; the server ships first. A
  launcher before it ignores `husk` (unknown keys); a server before it sends none (the DTO's default).

## 6. Server storage

**Migration `0195_husk.sql`:**

```sql
-- Design 162: "Husk!" - the parents' notes on a phone (one row per phone) and the kid's ticks.
CREATE TABLE husk_notes (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id  INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    text       TEXT    NOT NULL,           -- cleaned, 1-40 code points
    day        TEXT,                       -- a one-off's date, YYYY-MM-DD (the phone's); NULL for a weekly note
    weekdays   INTEGER NOT NULL DEFAULT 0, -- a weekly note's days: bit 0 Monday .. bit 6 Sunday; 0 for a one-off
    created_at TEXT    NOT NULL DEFAULT (datetime('now')),
    CHECK ((day IS NULL) = (weekdays <> 0)),
    CHECK (weekdays BETWEEN 0 AND 127)
);
CREATE INDEX idx_husk_notes_device ON husk_notes(device_id, day);
CREATE TABLE husk_ticks (
    note_id     INTEGER NOT NULL REFERENCES husk_notes(id) ON DELETE CASCADE,
    day         TEXT    NOT NULL,          -- the phone's date the tick is for
    ticked      INTEGER NOT NULL,          -- 1 ticked, 0 unticked again
    at_ms       INTEGER NOT NULL,          -- the phone's time of the change
    received_at TEXT    NOT NULL DEFAULT (datetime('now')),
    PRIMARY KEY (note_id, day)
);
```

- `AUTOINCREMENT` so an id is never reused: a phone's queued tick for a removed note can never land on a new one.
- **Retention** (D13) in `retention::prune`'s daily pass.
- **Privacy.** New: the parents' note texts (as the parents wrote them) and, per note and day, whether and when the kid
  ticked it, kept two days past the day (weekly notes until removed). In every backup like the rest
  (`backups::snapshot`). `docs/notes/server/retention-and-crashes.md` gains both under "Retention" and "What the server
  collects"; `data-model.md` the migration. The text reaches the PWA through Askama (escaped) and the phone as plain
  text; it is never logged (the routes log ids and counts only).

## 7. The parent (PWA)

### 7.1 The tile

`quick_actions.rs`: `QuickActions.husk: HuskTile { line: Option<String>, open: bool }`; `qa.open` takes `"husk"`. The
tile `<a class="qa">` to `/devices/{id}?open=husk#quick`, `data-sheet="husk-sheet"`, `aria-controls`,
`aria-expanded`, last in the grid; the tile's tone is the mockup's (`tile-orange`, the identity's peach, unless the
mockup's differs), the note glyph inline as the others. The line (D23's only parent view besides the sheet), from
today's notes in the phone's zone:
- some not ticked: "1 av 2 huket av" with `qa-on` (the tint, as a running pause);
- all ticked: "Alt huket av i dag", quiet;
- none today: nothing (`&nbsp;`, as the others keep their height).

`style.css`: `.qa-grid`'s `repeat(3, ...)` -> `repeat(2, minmax(0, 1fr))` (D24); `?v` bumped. At 360 px wide each tile
is about 159 px: the labels fit on one line, "1 av 2 huket av" on one.

### 7.2 The sheet (`#husk-sheet`)

Below the grid with the others, `hidden` unless `qa.open == Some("husk")`. Top to bottom:

1. **Head** (`.qa-head`): the tile, "Husk!" (`id="husk-sheet-title" tabindex="-1"`), the (i) (`<details class="info">`,
   the owner's text, §10), Lukk (`data-qa-close`).
2. **The orange line** (D19), only while the phone's Kalender is off: "Kalender er av på telefonen", a link to
   `/devices/{id}/calendar#dagen`.
3. **The flash** (`data-flash="husk"`), only after a refusal (§7.4).
4. **"I dag"** (only with notes due today): one row each, id order - the text, under it "Huket av 07:42" (green,
   `--green-text`) or, not ticked, "Ikke huket av" for a one-off / its repeat line ("Hver tirsdag") for a weekly note;
   a one-off's × at the row's end (D12).
5. **"Senere"** (only with any): tomorrow's and later one-offs by date ("I morgen", "Fredag 19. des.", the `time.*`
   formats), then the weekly notes ("Hver tirsdag", "Hver tirsdag og torsdag", "Hver dag" for all seven), each with
   its ×.
6. **The form** (`POST /devices/{id}/husk#husk-sheet`, `class="cell qa-form"`): the text field (`name="text"`,
   `maxlength="40"`, `required`, `autocomplete="off"`, `enterkeyhint="done"`, placeholder "Ny lapp", a visually hidden
   label "Lapp"); the chips - radios `when` = `today` (checked) / `tomorrow` / `date` / `weekly`, visually hidden first
   children of the form, their faces `label.segment` with `for` (the app page's `.mode-*:checked ~ ... .seg-*` pattern,
   `style.css:2982`), so `.when-date` (the date field) and `.when-weekly` (seven checkboxes `days` = 1..7, "M T O T F L
   S", each with its weekday's full name as `aria-label`) show with sibling selectors only, no JS (Chrome 80 / iOS 14,
   the Regler sheet's way); one checkbox chip `also` = `<id>` "Også Telefon 2" per other enrolled phone (`enrolled_at`
   set), none with one phone; "Legg til". Every chip a `.segment` face with a 44 px hit area.

Empty (no notes at all): the head and the form only - nothing to say otherwise (the words rule).

### 7.3 The routes (`handlers::husk`)

- `POST /devices/{id}/husk`: `Bytes` + `form_urlencoded` (repeated `days`, `also`). Clean the text (D3); the date from
  `when` and the phone's today (D5) - `date` within the day after tomorrow to today + 60 (D20); `weekly` needs 1-7
  days. Targets: this phone plus each `also` that is an enrolled phone other than this one (an id that isn't is left
  out: the list may have changed since the page was drawn). The caps per target (D4); one transaction; then a nudge per
  target. -> 303 `/devices/{id}?open=husk#husk-sheet`. 404 for an unknown phone, 500 on a DB error.
- `POST /devices/{id}/husk/{note}/remove`: deletes the note if it is this phone's (else 404), nudges. -> 303
  `/devices/{id}?open=husk#husk-sheet`.
- Both land on the sheet with it open (`TestApp::assert_lands`; `pages_restore_scroll_after_auto_save` covers the
  template): the swap brings the sheet as the server draws it, the place kept on the saved form (design 103), and a new
  note shows in its list without a reload or a jump. The sheet stays open after a save (the parent may add another),
  unlike the Skjermtid sheet, whose save closes it.

### 7.4 Refusals

The Regler sheet's way: `?done=<code>&open=husk` with the reason as the flash in the sheet. The text and the chosen
`when` go back too (`&husk_text=<cleaned, url-encoded>&husk_when=<..>`), and the sheet fills the field and the chip from
them, so a refused note is not lost (a refusal is a redirect, so the swap takes the server's values). Codes:
`husk_empty` "Skriv en lapp", `husk_days` "Velg minst én dag", `husk_date` "Velg en dag de neste 60 dagene",
`husk_day_full` "{phone} har 5 lapper den dagen", `husk_full` "{phone} har 30 lapper". These need no orange: the flash's
own refusal style (`flash-error`), as the Regler sheet's.

### 7.5 `quick-sheets.js` (`?v=5`)

Nothing new to do but count the fourth tile: it already opens any `a.qa[data-sheet]`'s sheet and closes on
`data-qa-close`. `jstest/quick-sheets.test.js` gains the Husk tile opening its sheet and Lukk closing it. The chips are
CSS (§7.2). `auto-reload.js` already holds while a `.qa-sheet` is shown.

## 8. The day on each side (D5, D6, D22)

- The phone: its own zone, its own clock. A trip abroad shows the note on the local date there.
- The server: `device_api::phone_zone` per phone for "today" (the sheet, the line, the chips, the caps, the ticks'
  `stale` check, the policy's today - 1); Phone Setup's zone for the retention pass (D13's margin covers the
  difference).
- DST: the window's 06:00 and midnight are local wall times; `nextHuskBoundary` uses the zone's rules (`DayModelTest`'s
  DST days as vectors in the contract's `window`).

## 9. Android 14-17

- **No API above 34** is used: `CheckBox`, `Paint.STRIKE_THRU_TEXT_FLAG`, `AtomicFile`, `Handler.postAtTime` for the
  boundary, `setAccessibilityDataSensitive` (34) as every glance row; no `SDK_INT` gate. No alarm, no notification, no
  new permission: nothing of 14-17's alarm, notification or background rules applies.
- **The glance** is the existing page on Android's lock (design 132): the row is one more row of the same view and
  path on every version; the tap goes through Android's pad as the reminder row's does (checked on 14 and 16 in
  design 132's gate). Android 15's edge-to-edge and 14's consumed insets are the page's and Dagen's existing handling.
- **TalkBack** [docs]: a `CheckBox` speaks its checked state on 14-17 alike; E6 checks it on 14 and 16.
- **17 is not run**: the claims for 17 are from the docs only; nothing new in 17 is used. Emulator rows on 14 (the
  lowest) and 16 (the Jelly Star's).

## 10. Words (nb / en)

Checked against "Words in the UI": the tile and headings a word or two; no sub-line under a choice; the explanation
only behind the sheet's (i) (the owner's approved text); state lines say the state ("1 av 2 huket av"); nothing
speaks up when all is well (no "Ingen lapper" anywhere); orange only for Kalender off (D19), which stops the notes
reaching the kid; the kid's surfaces in the fewest words. `{phone}` is the phone's name.

| Where | nb | en | Key |
|---|---|---|---|
| Tile, sheet title | Husk! | Remember! | `device.summary.qa.husk` |
| Tile line, some left (tint) | 1 av 2 huket av | 1 of 2 ticked off | `device.husk.line_some` |
| Tile line, all done | Alt huket av i dag | All ticked off today | `device.husk.line_done` |
| Sheet (i) | Lappen vises på låseskjermen og øverst i Kalender den dagen, fra kl. 06 til midnatt. Barnet huker av når det er gjort. | The note shows on the lock screen and at the top of Calendar that day, from 06:00 to midnight. The child ticks it off when it's done. | `device.husk.info` |
| Kalender off (orange, a link) | Kalender er av på telefonen | Calendar is off on the phone | `device.husk.calendar_off` |
| Groups | I dag / Senere | Today / Later | `device.husk.today`, `.later` |
| Ticked | Huket av 07:42 | Ticked off 07:42 | `device.husk.ticked_at` |
| Not ticked | Ikke huket av | Not ticked off | `device.husk.not_ticked` |
| Weekly | Hver tirsdag / Hver tirsdag og torsdag / Hver dag | Every Tuesday / Every Tuesday and Thursday / Every day | `device.husk.every`, `.every_day` (weekday names `time.*`) |
| Later dates | I morgen / Fredag 19. des. | Tomorrow / Friday 19 Dec | `device.husk.tomorrow` (`time.*` for dates) |
| Remove (aria) | Fjern «Gymtøy» | Remove "Gymtøy" | `device.husk.remove` |
| Field | Ny lapp (placeholder), Lapp (label) | New note, Note | `device.husk.placeholder`, `.label` |
| Chips | I dag / I morgen / Annen dag / Hver uke | Today / Tomorrow / Other day / Every week | `device.husk.when.*` |
| Weekday chips | M T O T F L S | M T W T F S S | `device.husk.day_letter.*` (aria: `time.*` names) |
| Another phone | Også {phone} | Also {phone} | `device.husk.also` |
| Button | Legg til | Add | `device.husk.add` |
| Refusals | Skriv en lapp / Velg minst én dag / Velg en dag de neste 60 dagene / {phone} har 5 lapper den dagen / {phone} har 30 lapper | Write a note / Pick at least one day / Pick a day in the next 60 days / {phone} has 5 notes that day / {phone} has 30 notes | `device.husk.refused.*` |
| Glance row title | Husk! | Remember! | `glance_husk_title` |
| Glance row spoken | Husk: Gymtøy, Ta med nøkkel | Remember: Gymtøy, Ta med nøkkel | `glance_husk_spoken` |
| Glance click label | Lås opp og åpne Kalender | Unlock and open Calendar | `glance_reminder_action` (exists) |
| Card heading | Husk! | Remember! | `husk_title` |
| All ticked | Alt klart | All done | `husk_all_done` |

## 11. Files

**Server** (M): `migrations/0195_husk.sql`; `src/husk.rs` (new, pure where it can be: cleaning via `calendar::clean`,
due-on, the caps, the policy part, the tick checks, the sheet's view), `src/handlers/husk.rs` (new: the two PWA routes,
the device route), `src/device_routes.rs`, `src/main.rs` (the admin routes), `src/handlers/device_api.rs`
(`policy_husk` in `build_policy`), `src/handlers/quick_actions.rs` (the tile, `open`), `src/handlers/devices.rs` (the
sheet's data, the `done` codes, the flash), `src/retention.rs`, `templates/device_detail.html`,
`static/style.css` (`?v` bumped), `static/quick-sheets.js` (`?v=5`, if it changes at all) and its jstest,
`src/i18n/{en,nb}.json`.

**Launcher** (M): `husk/Husk.kt` (new, pure), `husk/HuskStore.kt` (new), `server/dto/PolicyResponse.kt` (`husk`),
`server/dto/HuskTicks.kt` (new), `server/MdmApi.kt` (the route), `server/MdmSyncWorker.kt` (send after the report),
`badges/GlanceRows.kt` (`GlanceHuskRow`), `lock/LockGlance.kt` (`glanceRowTarget`), `lock/GlancePanel.kt` (the row,
the listener, the boundary), `calendar/CalendarStore.kt` (`tileShown`), `ui/day/DayListAdapter.kt` and
`ui/day/DayActivity.kt` (the card), `res/layout/item_day_husk.xml`, `res/drawable/bg_glance_husk_ring.xml`,
`ic_husk.xml`, `res/values*/strings.xml`.

**Contracts**: `core/husk.json` (new, README row).

**Docs**: `docs/notes/server/device-api.md` (the route, the policy key), `data-model.md` (0195),
`retention-and-crashes.md`, `pwa.md` (Quick Actions' fourth tile and the sheet); `docs/notes/launcher/lock-and-glance.md`
(the row), `dagen-and-calendar.md` (the card, the tile's rule).

## 12. Tests

**Server:**
- `husk::tests`: cleaning (bidi, control, whitespace, 41 code points cut to 40), due-on (one-off, weekly, the weekday
  bits), the caps (5 a day across one-offs and weekly, 30 in all, a weekly add against each chosen day), the policy's
  filter (yesterday kept, the day before not), the contract's `due`, `refusals` and `limits`.
- `tests::husk`: an add stores one row per target and nudges each (`command_notify` receives the ids); `also` with a
  phone that isn't enrolled leaves it out; a full target refuses the whole add, nothing stored, the flash names it and
  the text comes back; a remove of another phone's note is a 404; **both routes land on `#husk-sheet` with the sheet
  open** (`assert_lands`); the sheet's lists ("Huket av 07:42" in the phone's zone, `min(at_ms, received)`, "Ikke huket
  av", the repeat line, a weekly note's × only in "Senere"); the tile's three lines; the orange line only with
  `calendar_on_home` off; the policy carries `husk` (`policy_json_keys_snapshot`); the tick route: stored, the answer
  per tick in order, a resend changes nothing, an older `at_ms` loses, an untick, `gone` after a remove, `not_due`,
  `stale`, 20 ticks taken and 21 a 400, 4 KiB taken and one byte over a 413; retention keeps two days and weekly notes;
  `nb_pages_have_no_english` and the i18n tests as they stand.
- `jstest/quick-sheets.test.js`: the fourth tile opens and closes its sheet.

**Launcher:**
- `HuskTest`: `huskPolicy` (D8, every dropped case, the good notes kept); `huskDue` with weekly days and the 8 cap;
  the window at 05:59, 06:00, 23:59, 00:00 and on both DST days; `huskRowText` (unticked only, `null` when all);
  `nextHuskBoundary`; the queue (tick-untick-tick sends one, an answer marks sent, `gone` drops, a 400 split, a single
  400 dropped after three tries, the prune).
- `HuskContractTest` (the contract's vectors); `PolicyResponseCompatTest` (D8's cases through the cache);
  `LockGlanceTest` (the Husk row first, before the reminder row, counted toward `GLANCE_MAX_ROWS` and the compact tile,
  shown under a lock only where Kalender is usable, never under the budget alone, `HELD`); `CalendarStoreTest` or the
  pure `tileShown` rule (a note alone keeps the tile).

## 13. Emulator rows (Android 14 and 16; the owner's OK first, timeboxed, the gate recipe; jelly36 for screenshots)

A debug-build broadcast sets Husk's clock (`HuskStore`'s `now` only, debug builds only; the phone's clock is locked).

- **E1 - in seconds.** Screen on at the glance, the parent adds "I dag: Gymtøy" in the PWA: the row is there within
  10 s (SSE nudge, policy 200); the screen doesn't light for it when off; Kalender shows the card.
- **E2 - the window.** The debug clock at 05:59 with the page up: no row; past 06:00: the row comes without a screen-off;
  23:59 -> 00:00: the row and the card go, Dagen's page stays on its date.
- **E3 - ticking.** Two notes; in Kalender tick one: struck through, the glance's row shows the other's text only, the
  PWA "1 av 2 huket av" and "Huket av HH:MM" (the tap's time); tick the other: "Alt klart", the row gone, the tile "Alt
  huket av i dag"; untick: back everywhere.
- **E4 - offline.** Network off (the cgroup block), tick, then force-stop the app; network back: the tick reaches the
  server at the next sync with the tap's time, once.
- **E5 - rules.** A rule that allows Kalender: the row shows, its tap through Android's pad opens Kalender on today. A
  rule that doesn't, and the used-up budget: no row; it is back when the rule is paused.
- **E6 - TalkBack.** The row read "Husk: Gymtøy, Ta med nøkkel" with "Lås opp og åpne Kalender", no "Fjern"; the
  card's heading as a heading, each box with its state, a double tap toggles.
- **E7 - the PWA at 360 px** (Chromium and WebKit, the real-engine harness): 2 x 2 with four tiles, Husk! alone at half
  width with three; the sheet's chips (Hver uke shows the weekday chips, Annen dag the date field) without JS; "Legg
  til" and × keep the place with the sheet open; a refusal keeps the text.
- **E8 - two phones.** "Også" the second emulator: both show the note; a tick on one leaves the other unticked; a ×
  on one phone's page leaves the other's note.
- **E9 - Kalender off.** Turn Kalender off on Home: no row and no card on the phone, the sheet's orange line; on again:
  both back. A phone with no calendar and Kalender on: the Kalender tile is on Home while it has a note.
- **E10 - font scale 1.3 and 2.0** on jelly36: the row (one line, the cut at the end), the card with 5 notes, the
  compact music tile with the Husk row and the reminder row.

## 14. Questions for the owner

- **Q1 - The Husk row under a rule that doesn't allow Kalender.** Built as the house rule has it (D16): under bedtime
  or Skole without Kalender, and under the used-up budget, the row waits until the rule ends - so a note for a morning
  whose bedtime runs to 07:00 shows only from 07:00. The other way: show the row (text only) under any rule, its tap
  then the plain unlock with Kalender still closed by the rule. Default if unanswered: as built (the house rule).
- **Q2 - "Annen dag".** The approved sheet lists a dated note under "Senere" but has only I dag / I morgen / Hver uke as
  chips; D20 adds a fourth chip "Annen dag" with the phone's date picker, up to 60 days ahead. Default: add it; without
  it a note can be written only for today, tomorrow or weekly.

## 15. Not chosen, or later

- **A shared calendar with "Husk:" titles** (the owner considered it): a parent's note through CalDAV/ICS would need
  the calendar's sync to arrive (minutes, not seconds), a title convention parents must remember, and the ticks would
  have nowhere to go back. Dropped for now; possible later as a second source of notes on the same card.
- **Ticking on the glance** - the owner: only in Kalender, unlocked (D18).
- **A push or inbox line on a tick** - the owner: none; the tile and the sheet show it (D23).
- **Husk on the Enheter list** - the owner: on the phone's page only.
- **A link table for "Også"** - nothing stays shared after the add (D1).
- **Ticks echoed in the policy** - a second writer to reconcile (D9).
- **An alarm at 06:00** - the row is there when the kid looks; nothing should wake or sound (D14, D22).
- **Editing a note; skipping one day of a weekly note; a history of past notes** - not asked; remove and add (D2,
  D12); later if the owner wants them.
- **A "delivered" mark in the PWA** (the phone has the note) - not asked; the nudge brings it in seconds when the phone
  is online.
- **A tile that shows only while notes exist** - the Kalender tile stays while the phone has any note (D19).

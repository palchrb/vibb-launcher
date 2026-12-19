# Design 162: "Husk!" - the parents' notes on the kid's phone

Status: design note, **revision 2**, 2026-12-16, branch `design-162-husk` (from `main` 18cdb6203). In build on
`parent-notes`. The owner answered §14 on 2026-12-17 (Q1 "ja": the note row shows under any rule, its tap only
unlocks there; Q2 "nei": no "Annen dag" chip); D16, D20 and the rows that cited them are rewritten to match.
Revision 1: 8531ff021 (as `162-husk-notes.md`). Revision 2 takes the design QA of rev 1 (0 H, 7 M, 10 L, all taken,
each checked against the code; §16), renames the note and every identifier to English (L10), and records the
coordinator's three calls on QA's owner list as decided (the row order, the grid, the music tile: D14, D24).
PLAN's queue item "'Husk!' notes from the parents on the glance" (approved 2026-11-17, frozen until the consolidation,
mockups 2026-12-16 on a private Design canvas, not in the repo, approved the same day). The owner's choices with the
mockups: one-off notes are the main case, a weekly repeat a bonus; Husk lives on the phone's page in Quick Actions
(never on Enheter); the PWA route, not a shared calendar ("Husk:" calendar titles were considered and dropped for now,
§15); no push to the parent when the kid ticks, the parent sees the tick time in the PWA; ticking happens only in
Kalender (unlocked), never on the lock glance. The three screens are described in words and the copy table here (§10).

**Names.** "Husk!" is UI copy only (nb; en "Remember!"). Code, wire, contract and tables say **parent notes**:
tables `parent_notes` / `parent_note_ticks`, policy key `parent_notes`, route `/api/devices/parent-notes/ticks`,
contract `core/parent_notes.json`, server `parent_notes.rs`, launcher package `notes/` (`ParentNotes.kt`,
`ParentNotesStore`), the glance's `GlanceNoteRow`, i18n `device.parent_notes.*`.

Marks: **[code]** this repo at 18cdb6203; **[docs]** developer.android.com as we know it, not re-read for this note;
**[assumed]** not checked. What matters among [docs]/[assumed] is an emulator row in §13.

## 0. Verdict

Buildable on what is there, with no new mechanism on either side. The policy already carries per-phone data that the
phone reads leniently field by field (`calendar`), a parent's change already reaches the phone in seconds (the SSE
nudge, `state.command_notify`), the phone already posts small idempotent records with per-item answers (design 161's
screen-time days, r13's time requests), the glance already has a calm, held row that opens Kalender on today
(`GlanceCalendarRow`, `GlanceTarget.Day`) and the rule logic for it (`glanceUsableUnderLock`), and Quick Actions
already opens sheets in place (`quick-sheets.js`, `?open=`). New:

1. **Server**: migration `0195_parent_notes.sql` (`parent_notes`, `parent_note_ticks`), the fourth Quick Actions tile
   and its sheet (`POST /devices/{id}/notes`, `.../notes/{note}/remove`, both in `settings_log::NOT_SAVES`), the
   policy's `parent_notes`, `POST /api/devices/parent-notes/ticks`, a retention line. Contract
   `core/parent_notes.json`.
2. **Launcher**: a pure model (`notes/ParentNotes.kt`), a small store (the ticks file, the sender, the day's clock),
   the glance's note row (second, after Dagen's reminder row) with its touch points in `GlancePanel`, and Kalender's
   card on today's page with a checkbox per note, in both looks (Mørk and Lys).

Size: server **M** (the sheet and its form the largest part), launcher **M** (the row's touch points, the adapter's
items, the queue and the day's edges), contracts **S**. One migration (0195). Emulator rows on 14 and 16 (§13): 06:00
by a debug clock, midnight and a zone change on the emulator's real clock; no overnight gate.

## 1. What the code says

- **Quick Actions [code].** `device_detail.html`'s `#quick`: `.qa-grid` (`style.css:3455`, `repeat(3, minmax(0, 1fr))`)
  of `<a class="qa">` tiles - Skjermtid (teal), Pause regler (indigo, only while `qa.pause_tile`), Slå på regel
  (indigo) - each `?open=<sheet>#quick` with `data-sheet`; the sheets (`.qa-sheet`, `hidden` but the one `?open=`
  names) render below the grid with a head row (`.qa-head`: tile, title with `tabindex="-1"`, Lukk with
  `data-qa-close`). `quick_actions.rs` builds `QuickActions` (`open: Option<&'static str>`, the lines).
  `quick-sheets.js` (`?v=4`, ES5, `jstest/quick-sheets.test.js`) opens a tile's sheet in place, focuses
  `<sheet>-title`, closes on Lukk, and on `handy:swapped` reads the page again; a refresh in place brings "the sheets as
  the server draws them" (design 103). The Regler sheet's refusals return through `rules_now::back` to
  `/devices/{id}?done=<code>&open=rules...#quick`, so the sheet renders open with its reason. The segment chips are
  `label.segment` faces over hidden radios, switched by sibling selectors (`.mode-*:checked ~ ... .seg-*`,
  `style.css:2982`), with their `:focus-visible ~` rules beside them (`style.css:2989-2993`).
- **Saves without a jump [code].** Every form posts and redirects to an element the answer still has
  (`TestApp::assert_lands`); `scroll-restore.js` and `swap.js` keep the place (`docs/notes/server/pwa.md`, "Fix round
  2026-10-06", "Saves in place"). axum's `Form` can't read repeated fields: `Bytes` + `form_urlencoded`
  (`handlers::devices::update_policy`).
- **The Security Log's saves [code].** `settings_log.rs`'s middleware logs every admin POST answered 303 as
  `settings_saved` unless its route is in `NOT_SAVES` (`settings_log.rs:33`: commands, pauses, the Regler sheet's
  routes).
- **The nudge [code].** `state.command_notify.send(device_id)` wakes the phone's SSE stream; the phone syncs and asks
  `GET /api/devices/policy` with its ETag (`policy_etag` over the served bytes, 304 when equal).
- **The policy's `calendar` [code].** Read on the phone as a `JsonElement`, field by field (`day/CalendarPolicy.kt`,
  `calendarPolicy`): anything it can't use is dropped, never the policy (`ServerJson` has no `coerceInputValues`, so a
  typed field with a bad value would fail the whole decode). `MdmSyncWorker` tells the calendar of a new policy at
  `CalendarStore.policyChanged()` (`MdmSyncWorker.kt:243`).
- **Text cleaning [code].** `calendar::clean(raw, max)` (`calendar.rs:196`): whitespace runs one space, control, bidi
  and invisible characters out (`is_dropped`), NFC, at most `max` code points, trimmed.
- **Weekday words [code].** `time.weekday.*` are short ("tir."); `settings.time_rules.weekday.*` and
  `device.screen_week.weekday.*` are capitalised ("Tirsdag"). No key holds the lowercase full name "tirsdag".
- **The phone's day on the server [code].** `device_api::phone_zone(report, setup)`: the phone's reported zone
  (`time_state.zone`), else Phone Setup's - already the zone of the time requests' "day" and the weather.
- **The glance's rows [code].** `GlancePanel.shownRows()` (:1354) = `glanceRowsUnderLock(listOfNotNull(reminder) +
  glanceWithSms(kept, sms), rowLock)`; `GLANCE_MAX_ROWS` = 8, the compact music tile from 2 rows. `GlanceRow` is a
  sealed interface (`badges/GlanceRows.kt:413`); `glanceRowTarget` maps a `GlanceCalendarRow` to
  `GlanceTarget.Day(epochDay)`, and `glanceUsableUnderLock` lets a `Day` through only when every rule in force allows
  Kalender (`lock.calendarUsable`) - never under the used-up budget alone. The reminder row is held by places in
  `GlancePanel` that each name `GlanceCalendarRow`: `dragOf` (:743, no sideways drag), `commitDismiss`'s `when`
  (:917, `false`), `removeByAction` (:1005), the prompt's label (:1141, `day_title`), the re-read on tap (:1145,
  `calendar.refresh()`) and the bind's `when` (:1385); and its TalkBack delegate is `openAction` (:1588), while every
  other row's `describe` -> `rowActions` (:983-998) adds "Fjern". Posts the glance doesn't show never wake or buzz
  (`GlanceStore.putPosted`); the calendar row is no post at all.
- **Dagen [code].** `DayActivity` (a task of its own; `DayActivity.intent(context, day)`), `ViewPager2` of days, a
  minute tick, redirect to the time-rule screen unless every rule in force allows Kalender, and two looks: the night
  classes and their light twins (`ui/day/LightPages.kt`, design 78), so `ui/day` uses the page tokens only
  (`PageTokensScanTest`: `kid_page_*`). `DayListAdapter` (:35-50): `submit(view: DayView?)`, `null` = not read (no item
  at all), an empty day one EMPTY item, else the rows and a LEGEND last. `CalendarStore.dayBlocking` gives `null` for
  an unreadable provider and an empty day once Dagen is off. `CalendarStore.tileShown()` (:429-434) = `policy.usable
  && policy.onHome && now.readable && (a calendar shown || the kid's own to come)`.
- **Clock and storage [code].** The accepted policy is `LauncherPreferences.mdm().kidModePolicy()` (`cachedPolicy()`),
  credential-protected. `Application.ensureUnlockedInit` (:443) runs once CE storage is readable (the component factory
  or `ACTION_USER_UNLOCKED`). `Enrollment.kt` (:110-132) clears every per-enrolment store (`SetupTicks.clear`,
  `ScreenUseHistory.clear`, ...). `TrustedClockScanTest` scans `timerules`, `calls`, `zones`, `play`, `assistant`,
  `logins` and `lock` for wall-clock reads outside `TrustedClock` and its `knownReads`.
- **The clock lock [code].** `EnforcementPlan.lockDateTime` (:85-92): `DISALLOW_CONFIG_DATE_TIME` with automatic time
  and zone while managed; lifted under an offline override only when calls aren't managed and the policy has no time
  rule or budget.
- Next free migration on `main`: **0195** (`server/CLAUDE.md`; `server/migrations/` ends at 0194 at 18cdb6203, and no
  branch has a 0195). The builder checks again before the first commit.

## 2. Decisions

- **D1 - A note belongs to one phone; "Også" makes copies.** One `parent_notes` row per phone, no link table. Each
  phone shows, ticks and loses its note on its own (the sheet is per phone, its × removes that phone's copy); nothing
  is shared after the add, so a link would only be a second key to keep. "Også Telefon 2" in the form inserts the same
  text and days for each ticked phone in one transaction.
- **D2 - A note is a date or weekly days; no edit.** A one-off has a date (the phone's local date); a weekly note has
  1-7 weekdays and no date. A change is remove and add (40 characters; an edit form would double the sheet).
- **D3 - Text: the calendar's cleaning, 1-40 code points.** `calendar::clean(raw, 40)`; empty after cleaning is a
  refusal (the field's `required` catches the plain empty case first). The field has `maxlength="40"` (UTF-16 units;
  the server's cut is the rule). The phone shows the text as it comes, plain text, cut by its layout; it doesn't apply
  the calendar's title rules (the parent wrote it).
- **D4 - Caps: 5 a day, 30 in all, per phone.** At the add, for every target phone: the notes due on any day the new
  note falls on (one-offs on that date plus weekly notes on that weekday; for a weekly note, every chosen weekday's
  weekly notes) stay at most **5**, and the phone's notes (one-offs from its today on, and weekly ones) at most **30**.
  One target over either cap refuses the whole add (one transaction, nothing stored) with a line naming the phone
  (§7.4). A weekly note added later can still push one dated day to 6 (residue); the phone shows at most **8** a day
  (the first 8 by id) as its own ceiling. Why 5: the glance joins the texts on one line and the card should fit a
  screen at font 1.3; the owner's case is one or two.
- **D5 - The day is the phone's local date.** The phone shows a note when its own local date (`ZoneId.systemDefault()`)
  is the note's date, or its weekday is among the note's days. The wire carries plain dates (`YYYY-MM-DD`) and ISO
  weekdays (1 = Monday), never instants. The server's "today" for a phone is the date in `device_api::phone_zone`
  (its reported zone, else Phone Setup's), for the sheet, the tile's line, "I dag"/"I morgen", the caps and the ticks'
  check. "Også" copies get the same date: a date is a date on every phone.
- **D6 - The window: 06:00 to midnight, the phone's time.** A note of today shows on the glance and in Kalender from
  06:00 local time to 24:00 (`from_minute` = 360 in the contract); before 06:00 nothing, at midnight it is gone (the
  next day's notes wait for 06:00). The PWA lists today's notes all day (it is the parent's view), but its tile's line
  takes the tint only from 06:00 in the phone's zone: before then the kid can't have ticked, so it is no state.
- **D7 - The notes ride the policy, and a change nudges.** The policy gains `parent_notes` (always): `{"notes":
  [...]}`, the phone's one-offs dated from its today - 1 on, and its weekly notes, in id order. Why the policy and not
  a route of its own: it is fetched every sync with ETag/304 already, cached atomically with the rest, readable
  offline, and a nudge brings it in seconds; the whole set is at most 30 small notes (about 8 KB worst case, §5). Every
  add and remove nudges each phone it touched. The day's turn needs no nudge: the phone picks today from what it
  holds; the server's filter (today - 1) changes the bytes once a day, one 200 instead of a 304.
- **D8 - The phone reads `parent_notes` leniently.** `PolicyResponse.parentNotes: JsonElement? = null`, read by the
  pure `parentNotesPolicy(element)` as the calendar is: missing or not an object = no notes; a note without a positive
  id, without a text, with both or neither of a valid date and valid days, or with a day outside 1-7 is dropped alone.
  A bad note can never fail the policy (which would put the phone on its fallback plan). `MdmSyncWorker` calls
  `ParentNotesStore.policyChanged()` beside `CalendarStore.policyChanged()` (:243), so an open glance or Dagen redraws.
- **D9 - The kid's tick has one writer: the phone.** The tick state lives on the phone (its file, D21) and is posted to
  `POST /api/devices/parent-notes/ticks`; the policy does not echo ticks back. One writer means no merge between a
  pending untick and an older echo. The phone stamps each change `at_ms = max(now, the previous at_ms of that (note,
  day) + 1)`, so a later change always outranks an earlier one even if the clock stepped back between them. The server
  keeps the newest state per (note, day) by `at_ms` (last-writer-wins: a resent or older change changes nothing), so
  every post is idempotent.
- **D10 - Sending a tick: soon, and after each sync.** A tick or untick is written to the file first (`sent: false`;
  a newer change of the same (note, day) replaces the queued one), then sent 2 s after the last change (one in flight,
  off the main thread; a quick tick-untick-tick sends once), and again after each sync's status report while anything
  is unsent (the backstop syncs every 30 minutes). The server answers each tick stored or refused; both mark it sent.
  **No answer or a 5xx keeps the ticks** for the next try. **A 400 or 413** (which the bounds make impossible: at most
  20 ticks of about 90 bytes against 4 KiB) **drops the batch** and logs its count - a body the server refuses whole
  would be refused again, and a lost tick is a box to tick again, not lost data. No per-tick try count.
- **D11 - The tick time the parent sees.** "Huket av 07:42" is `min(at_ms, received)` in the phone's zone (D5): the
  phone's time of the tap, never later than the server got it (a phone clock ahead can't write the future). The phone's
  clock is network time with the date and time settings locked while managed (`DISALLOW_CONFIG_DATE_TIME`); under an
  offline override on a phone without managed calls and without any time rule the lock is lifted
  (`EnforcementPlan.kt:85-92`), and a wrong clock can then show a wrong tick time (residue: display only). An untick
  shows "Ikke huket av".
- **D12 - Remove is a delete.** The × deletes the note and its ticks (`ON DELETE CASCADE`); nothing reads a removed
  note, so nothing keeps it. A tick posted for it later is answered `gone` and dropped. In "I dag" only a one-off has a
  ×; a weekly note's × is in "Senere" and removes every week (skipping one day of a weekly note is not offered:
  later, §15). No confirm: a note is quick to write again.
- **D13 - Retention: about two days, in UTC.** The daily pass (`retention::prune`) deletes one-offs with `day <
  date('now', '-3 days')` and ticks with `day < date('now', '-3 days')` - plain UTC dates, no zone lookup: three days
  back from UTC's date covers any zone's "today - 1" that the policy and the tick route still use. A weekly note stays
  until removed. A deleted phone cascades. Nothing older is shown anywhere.
- **D14 - The glance's note row: second, held, counted like any row** (the coordinator, on QA's owner list).
  `GlanceNoteRow(epochDay, text)` joins `GlanceRow` and goes right after Dagen's reminder row - `listOfNotNull(reminder,
  noteRow) + glanceWithSms(kept, sms)`: the reminder has a deadline ("om 15 min"), the notes hold all day. It counts
  toward `GLANCE_MAX_ROWS`, the "more" line and the compact music tile like any row, with no special case. It is held
  as the reminder row is: no sideways drag, no "Fjern", never dismissed (a pure `glanceRowHeld(row)` = a calendar row
  or a note row, used by `dragOf` and `removeByAction`; §4.3 lists every touch point). Its tap is
  `GlanceTarget.Day(today)` through Android's pad, `GlanceOpen.DAY`, Kalender on today - the reminder row's exact path.
  It is no post: it never wakes the screen, buzzes or sounds, also not at 06:00 (the kid sees it when they look).
- **D15 - The row says what is left.** Title "Husk!", text the texts of today's notes **not yet ticked**, joined
  " · " ("Gymtøy · Ta med nøkkel"), one line, two from a 720 dp tall screen (`@integer/glance_row_text_lines`, as every
  row), ellipsised at the end. The icon slot: the mockup's peach ring (`kid_accent`, the glance's own token; the glance
  is no page) with the note glyph. With every note ticked the row goes; with none due or outside D6's window there is
  none.
- **D16 - Under a time rule: shown, its tap only unlocks** (the owner, Q1, 2026-12-17: "ja"). The note row (its text
  only) shows on the glance under any time rule and under the used-up budget too, inside D6's window:
  `glanceRowShownUnderLock` lets a `GlanceNoteRow` through whatever the lock, the one exception to the house rule of
  2026-11-20 ("only what the lock allows") - it is the parent's note, and its text opens nothing. Its tap keeps the
  row's target `Day(today)` and the tap's own test (`glanceTargetTaken` with `glanceUsableUnderLock`): where every rule
  in force allows Kalender it opens Kalender on today, as the reminder row; where one doesn't (or the budget is used
  up) the tap is the plain unlock, no target, Kalender stays closed by the rule - no path opens what the rule closes.
  The row's TalkBack click label follows the same test ("Lås opp og åpne Kalender", else "Lås opp"). Ticking stays in
  Kalender only (D18), so under such a rule the note can be read but not ticked until the rule ends or is paused.
- **D17 - Kalender's card: today's page, the kid ticks.** On today's page only, inside D6's window, a card first in
  the list, **independent of the day's read** (§4.4: before the read, on an empty day and with an unreadable provider
  alike): the heading "Husk!" with the peach ring, one row per note (D4's 8 at most, id order) with a checkbox and the
  text. A tap on the row or the box ticks and unticks at once (written, then sent, D10); ticked = struck through and
  dimmed. All ticked: the ring goes and "Alt klart" (the approved mockup's words) stands beside the heading, dimmed;
  the rows stay (struck through), so an untick is always possible. In both looks, by the page tokens (D25). No sound
  but the system's click, no confetti, no counter (`launcher-look`). The card leaves at midnight with the window (the
  page keeps its date, so it becomes yesterday's page, which has no card).
- **D18 - Ticking only in Kalender.** Never on the glance (the row has no checkbox, no action but the unlock), never in
  a notification. So a tick always comes from an unlocked phone, under a rule only where Kalender is allowed.
- **D19 - Notes need Kalender; notes keep its tile.** The row and the card show only while Dagen is on (`dagenOn`,
  Kalender on Home): with Kalender off there is nowhere to tick. The Home tile's rule becomes the pure
  `dayTileShown(policy, state, hasNotes)` = `policy.usable && policy.onHome && ((state.readable && (a calendar shown ||
  the kid's own to come)) || hasNotes)`: a phone with no calendar keeps the Kalender tile while it has any note (a tile
  that came and went with each day's notes would move Home around), and Kalender off means no tile whatever the notes.
  With notes and an **unreadable provider** Dagen still opens: the card shows above a day that isn't read (nothing
  else, as today's unread page), so the kid can tick. The PWA's sheet shows one orange line while the phone's Kalender
  is off (`device_policy.calendar_on_home` = 0): the switch stops the sheet's notes reaching the kid (root `CLAUDE.md`,
  "Words in the UI"); nowhere else.
- **D20 - (dropped: no "Annen dag" chip).** The owner, Q2, 2026-12-17: "nei". The form has I dag / I morgen / Hver
  uke only; a one-off is today's or tomorrow's, and "Senere" holds tomorrow's and the weekly notes.
- **D21 - The phone's store.** Notes: the cached policy, nothing else (no copy to keep in step). Ticks:
  `parent_note_ticks.json` in credential-protected storage (`AtomicFile`), entries `{note, day, ticked, at_ms, sent}`,
  kept 3 days, an entry for a note the policy no longer holds dropped once it is sent or answered `gone`. **Loaded in
  `Application.ensureUnlockedInit`** (the app's unlock hook; before it CE storage isn't readable - a direct-boot start
  of the glance has no policy either, so no row); nothing writes the file before the load (a tick before it is
  impossible - Kalender is not direct-boot aware; the sender and the prune wait for it). Cleared with the other
  per-enrolment stores in `Enrollment.kt` (`ParentNotesStore.clear`, beside `ScreenUseHistory.clear`); no migration of
  any older form (root `CLAUDE.md`: no backwards compatibility on the phones).
- **D22 - The day's edges without an alarm.** The day's view is computed from the cached policy and the ticks in
  memory, cheap and on the main thread: at every glance page start and screen-on (so the first frame at 06:01 already
  has the row - no stale frame, unlike the calendar's provider read), on every policy change and tick, on a time,
  date or zone change (the glance panel's and Dagen's existing listeners), and at the next boundary (06:00 or midnight,
  the pure `nextNotesBoundary(now, zone)`) by one main-thread callback while the glance page or Dagen is up. No alarm,
  no wake: a phone lying dark at 06:00 shows the row when it is next looked at. **The wall-clock read lives in the
  store** (`ParentNotesStore.now()`, the one place; `notes/` is outside `TrustedClockScanTest`'s directories, and the
  read is a display read by nature: the kid's day is the wall-clock day), so `lock/` and `ui/day` call the store and add
  no read of their own.
- **D23 - Nothing reaches the parent but the sheet.** No push, no inbox event, no Activity line, no Security Log line
  for a note or a tick (the owner: no push on a tick; a note is not a setting or a security matter): both PWA routes
  go into `settings_log::NOT_SAVES`, or the middleware would log each add as `settings_saved`.
- **D24 - The PWA: a fourth tile, two columns** (the coordinator: as the approved mockup showed). `.qa-grid` becomes
  two columns at every width (2 x 2 with four tiles; with three - no rule, so no Pause regler - Husk! sits alone on
  the second row at half width, in the tiles' order Skjermtid, Pause regler, Slå på regel, Husk!). The sheet's forms
  land on `?open=notes#notes-sheet` (§7).
- **D25 - The card in both looks.** `ui/day` takes only page tokens (`PageTokensScanTest`): the card on
  `kid_page_card`, its text `kid_page_ink`, a ticked row and "Alt klart" `kid_page_dim`, the ring and the checkbox tint
  `kid_page_accent`; Mørk and Lys follow from the tokens with no branch.

## 3. What shows when (D5, D6, D14-D19)

| Case | Glance row | Kalender card | PWA |
|---|---|---|---|
| Today 05:59, a note for today | none | none | listed under "I dag", "Ikke huket av"; the tile's line untinted |
| Today 06:00-23:59, nothing ticked | "Husk!" + all texts | the card, all boxes empty | tile "0 av 2 huket av" (tint) |
| One of two ticked | the other's text | one struck through | "1 av 2 huket av"; "Huket av 07:42" |
| All ticked | none | "Alt klart", all struck through | "Alt huket av i dag" (quiet) |
| Unticked again | back | box empty | "Ikke huket av" |
| Midnight | gone | gone (today's page is yesterday's) | the new day's notes |
| A note for tomorrow | none | none (tomorrow's page has no card) | under "Senere": "I morgen" |
| A weekly note on its day | as a one-off | as a one-off | in "I dag" with its repeat line; in "Senere" with its × |
| A Kalender reminder too | the reminder first, the notes second | - | - |
| A rule allowing Kalender | shown | Kalender usable | as above |
| A rule not allowing Kalender, or the budget used up | shown; its tap only unlocks (D16) | Kalender redirects to the time-rule screen | as above |
| Kalender off on the phone | none | none (Dagen closed, no tile) | the sheet's orange line |
| No calendar on the phone, a note | as above | as above; the Kalender tile on Home | - |
| Before the first unlock after a boot | none | - | as above |
| Phone offline at the add | arrives at the next sync | same | listed at once |
| Ticked offline | goes at once | struck through | the tick when the phone is back (D10) |
| A trip abroad | the local date there | the local date there | "today" by the phone's reported zone |

## 4. The launcher

### 4.1 Pure (`notes/ParentNotes.kt`, `ParentNotesTest`)

- `parentNotesPolicy(element): List<ParentNote>` (D8); `ParentNote(id, text, date: LocalDate?, days: Set<DayOfWeek>)`.
- `notesDue(notes, date): List<ParentNote>` - the notes of `date` (D5), id order, at most `NOTES_DAY_MAX` = 8 (D4).
- `notesNow(notes, ticks, now: ZonedDateTime): NotesDay?` - `null` outside 06:00-24:00 or with nothing due, else the
  date, the notes and each one's ticked state from the newest local tick (D6, D9).
- `noteRowText(day): String?` - the unticked texts joined " · ", `null` when all are ticked (D15).
- `nextNotesBoundary(now, zone)` - the next 06:00 or midnight in local time (DST days included: a 06:00 that doesn't
  exist is the first minute after it; the zone's own rules) (D22).
- `noteTick(store, note, day, ticked, nowMs)` - the store with the change queued and stamped (D9's `max(now, prev +
  1)`, D10's coalescing); `noteSendPlan(store, answer)` - stored/refused mark sent, a 5xx or none keeps, a 400/413 drops
  the batch (D10); `notesPrune(store, notes, today)` (D21's 3 days and gone notes).
- `dayTileShown(policy, state, hasNotes)` (D19, moved out of `CalendarStore.tileShown()`, which calls it).
- `dayItems(card: Boolean, view: DayView?): List<DayItem>` (§4.4).

### 4.2 Store and send (`notes/ParentNotesStore.kt`, Android)

- One object: the ticks file (D21) loaded in `Application.ensureUnlockedInit`; `now()` - the one wall-clock read
  (D22); `today()` = `notesNow(parentNotesPolicy(cached), ticks, now())`; `tick(note, ticked)` (main thread: memory at
  once, the file and the send on one IO executor); `policyChanged()` (called by `MdmSyncWorker` at :243, D8);
  `clear(context)` (`Enrollment.kt`); listeners for the glance panel and Dagen.
- The sender: `MdmApi.parentNoteTicks(body)` on the shared server client (the transport rule, `ServerClients.base`),
  at most 20 ticks a post, D10's timing and answers; `MdmSyncWorker` calls `ParentNotesStore.sendPending()` after the
  status report.

### 4.3 The glance row

- `badges/GlanceRows.kt`: `GlanceNoteRow(epochDay, text)` (`timeMs` = the day's 06:00; its place is fixed, not by
  time). `lock/LockGlance.kt`: `glanceRowTarget` -> `GlanceTarget.Day(epochDay)`, so the tap's checks follow
  Kalender's; `glanceRowShownUnderLock` is true for a note row under any lock (D16); the pure `glanceRowHeld(row)` =
  `row is GlanceCalendarRow || row is GlanceNoteRow`.
- `lock/GlancePanel.kt`, every place that names the reminder row today:
  - `shownRows()` (:1354): `listOfNotNull(reminder, noteRow) + glanceWithSms(kept, sms)`, `noteRow` from
    `ParentNotesStore.today()` and `noteRowText`;
  - `dragOf` (:743) and `removeByAction` (:1005): `glanceRowHeld(row)` in place of `is GlanceCalendarRow`;
  - `commitDismiss`'s `when` (:917): `is GlanceNoteRow -> false` (the exhaustive `when` needs it; never reached);
  - the bind's `when` (:1385): `is GlanceNoteRow -> bindNote(view, row)`, which sets the TalkBack text and
    `openAction(view.root, glance_reminder_action)` (`lock_media_unlock` where the rule leaves Kalender closed, D16) -
    never `describe`/`rowActions` (:983-998), so no "Fjern" action;
  - the prompt's label (:1141): `day_title` for a taken note row as for the reminder row;
  - the re-read on tap (:1145): unchanged - `calendar.refresh()` stays the reminder row's; a note row needs none (the
    store is memory, its next change re-renders);
  - the listener: the panel listens to `ParentNotesStore` between start and stop (a change that leaves the row as it
    was renders nothing), and posts D22's boundary callback with the store's `now()`.
- The view: `view_lock_glance_row.xml` as the reminder row binds it - title "Husk!", the text line, the peach ring in
  the icon slot (`bg_glance_note_ring`: a 2 dp `kid_accent` ring around the glyph `ic_parent_note`, the mockup's
  note-with-tick, Material Symbols, Apache-2.0); no time. Frosted with every row (`GlanceGlassCards`).
- TalkBack: one node, "Husk: Gymtøy, Ta med nøkkel" (`glance_note_spoken`, the texts joined ", "), click label
  `glance_reminder_action` ("Lås opp og åpne Kalender"; "Lås opp" under a rule that closes Kalender, D16);
  `setAccessibilityDataSensitive(YES)` as every row.

### 4.4 Kalender's card

- `DayListAdapter` (:35-50) builds its items from the pure `dayItems(card, view)` = `[CARD if card] + (nothing if
  view == null | [EMPTY] if view.empty | rows + [LEGEND if legendShown])`: the card is there before the day is read,
  over an empty day and over an unreadable provider (`dayBlocking`'s `null`), and the rest is exactly today's logic.
  `submit(view)` and a new `card(on: Boolean)` both rebuild the list; `getItemCount`/`getItemViewType` read it; a row's
  `position` maps through it (the row index is `position - (card ? 1 : 0)`).
- `card` is true on the page whose date is today while `ParentNotesStore.today()` is not `null`; `DayActivity` sets it
  on the store's listener, on its minute tick, at D22's boundaries and on a time, date or zone change.
- `item_day_notes.xml`: a card in Dagen's card shape (radius and padding as an event's), page tokens only (D25); the
  heading row "Husk!" in Dagen's label style (shown in capitals as the mockup's "HUSK!", the string itself "Husk!" so
  TalkBack says the word), the 16 dp `kid_page_accent` ring before it while anything is unticked, "Alt klart" after it
  when all are; then one row per note: a `CheckBox` (48 dp target, tinted `kid_page_accent`) and the text (Dagen's row
  text size, wrapping to two lines, ellipsised after). Ticked: `Paint.STRIKE_THRU_TEXT_FLAG` and `kid_page_dim`.
- TalkBack: the heading `isAccessibilityHeading`, read with "Alt klart" when all are ticked; each row one checkable
  node ("Gymtøy, avkrysset" - Android's own state words), click toggles.
- `PageTokensScanTest` and `KidScreensEscapeTest` already scan `ui/day`.

## 5. The wire (one commit with both sides and the contract)

- **Policy `parent_notes`** (always; `parent_notes::policy_notes`): `{"notes": [{"id": 41, "text": "Gymtøy", "date":
  "2026-12-17", "days": []}, {"id": 42, "text": "Ta med nøkkel", "date": null, "days": [2, 4]}]}` - one-offs with
  `date` >= the phone's today - 1 (D7) and `days` `[]`; weekly ones with `date` `null` and 1-7 ISO days ascending; id
  order. At most 30 + the few of yesterday; worst case about 8 KB (40 four-byte characters a note). A read error fails
  the policy (500, the phone keeps its cache), as `calendar` does. Launcher DTO `PolicyResponse.parentNotes:
  JsonElement? = null` (D8). `policy_json_keys_snapshot` gains `parent_notes` (a fresh phone `{"notes": []}`);
  `PolicyResponseCompatTest`: present, missing, `null`, not an object, one bad note among good ones (the others kept),
  all through the cache.
- **`POST /api/devices/parent-notes/ticks`** (bearer; `src/device_routes.rs`; `handlers::parent_notes::ticks`):
  `{"ticks": [{"note": 41, "day": "2026-12-17", "ticked": true, "at_ms": 1797490920000}]}`, 1-20 ticks, body at most
  **4 KiB** (413 above). -> 200 `{"ticks": [{"note": 41, "day": "2026-12-17", "stored": true}, {"note": 9, "day":
  "2026-12-17", "stored": false, "reason": "gone"}]}`, one entry per posted tick in its order. Reasons: `gone` (no such
  note of this phone), `not_due` (the note isn't due that day: another date, or the weekday not among its days),
  `stale` (`day` outside the phone's today - 1 to today + 1 by D5's zone), `invalid` (a day that doesn't read, `at_ms`
  <= 0). A stored tick: `INSERT ... ON CONFLICT (note_id, day) DO UPDATE SET ticked = excluded.ticked, at_ms =
  excluded.at_ms, received_at = datetime('now') WHERE excluded.at_ms > parent_note_ticks.at_ms` (D9; the same `at_ms`
  again is the same change). 400 only for a body that isn't JSON or has no `ticks` array, or one outside 1-20. Never an
  inbox event, a push or a nudge.
- **Contract `core/parent_notes.json`** (new; README row: `core/parent_notes.json` | 162 | by hand | server
  `parent_notes::tests`, `tests::parent_notes`; launcher `ParentNotesContractTest`): `policy` (the example above),
  `post`, `answer`, `limits` (`text_max` 40, `day_max` 5, `phone_max` 30, `phone_day_max` 8, `ticks_max` 20,
  `body_max` 4096, `from_minute` 360, the worst-case policy), `notes_read` (D8's vectors: a note
  each and whether it is kept), `due` (notes, date -> ids, weekly and DST days), `window` (local times -> shown or not),
  `refusals` (a tick each and its reason).
- `min_server` (design 140): the launcher RC names the server release that has the route; the server ships first. A
  launcher before it ignores `parent_notes` (unknown keys); a server before it sends none (the DTO's default).

## 6. Server storage

**Migration `0195_parent_notes.sql`:**

```sql
-- Design 162: the parents' notes on a phone ("Husk!" in the UI; one row per phone) and the kid's ticks.
CREATE TABLE parent_notes (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id  INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    text       TEXT    NOT NULL,           -- cleaned, 1-40 code points
    day        TEXT,                       -- a one-off's date, YYYY-MM-DD (the phone's); NULL for a weekly note
    weekdays   INTEGER NOT NULL DEFAULT 0, -- a weekly note's days: bit 0 Monday .. bit 6 Sunday; 0 for a one-off
    created_at TEXT    NOT NULL DEFAULT (datetime('now')),
    CHECK ((day IS NULL) = (weekdays <> 0)),
    CHECK (weekdays BETWEEN 0 AND 127)
);
CREATE INDEX idx_parent_notes_device ON parent_notes(device_id, day);
CREATE TABLE parent_note_ticks (
    note_id     INTEGER NOT NULL REFERENCES parent_notes(id) ON DELETE CASCADE,
    day         TEXT    NOT NULL,          -- the phone's date the tick is for
    ticked      INTEGER NOT NULL,          -- 1 ticked, 0 unticked again
    at_ms       INTEGER NOT NULL,          -- the phone's time of the change
    received_at TEXT    NOT NULL DEFAULT (datetime('now')), -- refreshed by each stored change
    PRIMARY KEY (note_id, day)
);
```

- `AUTOINCREMENT` so an id is never reused: a phone's queued tick for a removed note can never land on a new one.
- **Retention** (D13) in `retention::prune`'s daily pass, in UTC dates.
- **Privacy.** New: the parents' note texts (as the parents wrote them) and, per note and day, whether and when the kid
  ticked it, kept about two days past the day (weekly notes until removed). In every backup like the rest
  (`backups::snapshot`). `docs/notes/server/retention-and-crashes.md` gains both under "Retention" and "What the server
  collects"; `data-model.md` the migration. The text reaches the PWA through Askama (escaped) and the phone as plain
  text; it is never logged (the routes log ids and counts only), and not in the Security Log (D23).

## 7. The parent (PWA)

### 7.1 The tile

`quick_actions.rs`: `QuickActions.notes: NotesTile { line: Option<String>, tint: bool }`; `qa.open` takes `"notes"`.
The tile `<a class="qa">` to `/devices/{id}?open=notes#quick`, `data-sheet="notes-sheet"`, `aria-controls`,
`aria-expanded`, last in the grid; the tile's tone is the mockup's (`tile-orange`, the identity's peach, unless the
mockup's differs), the note glyph inline as the others. The line, from today's notes in the phone's zone:
- some not ticked: "1 av 2 huket av", with `qa-on` (the tint) only from 06:00 in the phone's zone (D6);
- all ticked: "Alt huket av i dag", quiet;
- none today: nothing (`&nbsp;`, as the others keep their height).

`style.css`: `.qa-grid`'s `repeat(3, ...)` -> `repeat(2, minmax(0, 1fr))` (D24); `?v` bumped. At 360 px wide each tile
is about 159 px: the labels fit on one line, "1 av 2 huket av" on one.

### 7.2 The sheet (`#notes-sheet`)

Below the grid with the others, `hidden` unless `qa.open == Some("notes")`. Top to bottom:

1. **Head** (`.qa-head`): the tile, "Husk!" (`id="notes-sheet-title" tabindex="-1"`), the (i) (`<details
   class="info">`, the owner's text, §10), Lukk (`data-qa-close`).
2. **The orange line** (D19), only while the phone's Kalender is off: "Kalender er av på telefonen", a link to
   `/devices/{id}/calendar#dagen`.
3. **A refusal's line** (§7.4), only after one: one short orange line (`.qa-warn`). As built after gate 162 F2: in
   the form, right above "Legg til" (item 6), not here.
4. **"I dag"** (only with notes due today): one row each, id order - the text, under it "Huket av 07:42" (green,
   `--green-text`) or, not ticked, "Ikke huket av" for a one-off / its repeat line ("Hver tirsdag") for a weekly note;
   a one-off's × at the row's end (D12).
5. **"Senere"** (only with any): tomorrow's one-offs ("I morgen"), then the weekly notes ("Hver tirsdag", "Hver tirsdag og torsdag", "Hver dag" for all seven), each with
   its ×.
6. **The form** (`POST /devices/{id}/notes#notes-sheet`, `class="cell qa-form"`): the text field (`name="text"`,
   `maxlength="40"`, `required`, `autocomplete="off"`, `enterkeyhint="done"`, placeholder "Ny lapp", a visually hidden
   label "Lapp"); the chips - radios `when` = `today` (checked) / `tomorrow` / `weekly` (D20: no other date),
   visually hidden first children of the form, their faces `label.segment` with `for` (the app page's
   `.mode-*:checked ~ ... .seg-*` pattern, `style.css:2982`, with its `:focus-visible ~` rules, `style.css:2989-2993`,
   so a keyboard focus shows on the face), so `.when-weekly` (seven checkboxes `days` = 1..7, "M T O T F L S", each
   with its weekday's full name as `aria-label`) shows with sibling selectors only, no JS (Chrome 80 / iOS 14, the
   Regler sheet's way); one checkbox chip `also` = `<id>` "Også Telefon 2" per other enrolled phone (`enrolled_at`
   set), none with one phone; "Legg til". Every chip a `.segment` face with a 44 px hit area. (Gate 162 F2: the form's
   group is `#notes-add`, the form posts to `#notes-add`, and a refusal's line, `data-flash="notes-add"`, stands right
   above "Legg til", the form marked `data-refused`.)

Empty (no notes at all): the head and the form only - nothing to say otherwise (the words rule).

### 7.3 The routes (`handlers::parent_notes`)

- `POST /devices/{id}/notes`: `Bytes` + `form_urlencoded` (repeated `days`, `also`). Clean the text (D3); the date
  from `when` (`today` or `tomorrow`) and the phone's today (D5); `weekly` needs 1-7 days; any other `when` is a 400. Targets: this phone plus each `also` that is an enrolled phone other than this one (an id that isn't is left
  out: the list may have changed since the page was drawn). The caps per target (D4); one transaction; then a nudge per
  target. -> 303 `/devices/{id}?open=notes#notes-sheet` (gate 162 F2: `#notes-add`, the form's own group, refusals
  too). 404 for an unknown phone, 500 on a DB error.
- `POST /devices/{id}/notes/{note}/remove`: deletes the note if it is this phone's (else 404), nudges. -> 303
  `/devices/{id}?open=notes#notes-sheet`.
- Both in `settings_log::NOT_SAVES` (D23).
- Both land on the sheet with it open (`TestApp::assert_lands`; `pages_restore_scroll_after_auto_save` covers the
  template): the swap brings the sheet as the server draws it, the place kept on the saved form (design 103), and a new
  note shows in its list without a reload or a jump. The sheet stays open after a save (the parent may add another),
  unlike the Skjermtid sheet, whose save closes it.

### 7.4 Refusals

The Regler sheet's way: `?done=<code>&open=notes#notes-sheet`, the reason as one orange line in the open sheet. The
typed text is not kept (nothing of it goes into the address): `required` and `maxlength` catch the common cases in the
browser, and the caps are rare. Codes: `notes_empty` "Skriv en lapp" (only characters the cleaning drops),
`notes_days` "Velg minst én dag", `notes_day_full` "{phone} har 5 lapper den dagen", `notes_full` "{phone} har 30
lapper".

Gate 162 F2 (2026-12-18): with JS the place-keeping swap held the view at the form while the line sat at the sheet's
top, off-screen, and the form came back empty. Now the line is the form's own, above "Legg til", and the landing is the
form's group (`#notes-add`), so JS off lands on it too; with JS, `static/swap.js` keeps what the parent entered in a
saved form the server marks `data-refused` (text, `when`, days, "Også"), so nothing of it goes into the address.

### 7.5 `quick-sheets.js` (`?v=5`)

Nothing new to do but count the fourth tile: it already opens any `a.qa[data-sheet]`'s sheet and closes on
`data-qa-close`. `jstest/quick-sheets.test.js` gains the notes tile opening its sheet and Lukk closing it. The chips are
CSS (§7.2). `auto-reload.js` already holds while a `.qa-sheet` is shown.

## 8. The day on each side (D5, D6, D13, D22)

- The phone: its own zone, its own clock (read in the store only). A trip abroad shows the note on the local date
  there; a zone change recomputes at once.
- The server: `device_api::phone_zone` per phone for "today" (the sheet, the line and its tint, the chips, the caps,
  the ticks' `stale` check, the policy's today - 1); UTC dates for the retention pass (D13's margin).
- DST: the window's 06:00 and midnight are local wall times; `nextNotesBoundary` uses the zone's rules (`DayModelTest`'s
  DST days as vectors in the contract's `window`).

## 9. Android 14-17

- **No API above 34** is used: `CheckBox`, `Paint.STRIKE_THRU_TEXT_FLAG`, `AtomicFile`, `Handler.postAtTime` for the
  boundary, `setAccessibilityDataSensitive` (34) as every glance row; no `SDK_INT` gate. No alarm, no notification, no
  new permission: nothing of 14-17's alarm, notification or background rules applies.
- **The glance** is the existing page on Android's lock (design 132): the row is one more row of the same view and
  path on every version; the tap goes through Android's pad as the reminder row's does (checked on 14 and 16 in
  design 132's gate). Android 15's edge-to-edge and 14's consumed insets are the page's and Dagen's existing handling.
- **Time and zone changes** [docs]: `ACTION_TIME_CHANGED`, `ACTION_DATE_CHANGED` and `ACTION_TIMEZONE_CHANGED` reach a
  registered receiver alike on 14-17; E2b sets them on the emulator's real clock.
- **TalkBack** [docs]: a `CheckBox` speaks its checked state on 14-17 alike; E6 checks it on 14 and 16.
- **17 is not run**: the claims for 17 are from the docs only; nothing new in 17 is used. Emulator rows on 14 (the
  lowest) and 16 (the Jelly Star's).

## 10. Words (nb / en)

Checked against "Words in the UI": the tile and headings a word or two; no sub-line under a choice; the explanation
only behind the sheet's (i) (the owner's approved text); state lines say the state ("1 av 2 huket av"); nothing
speaks up when all is well (no "Ingen lapper" anywhere); orange only for Kalender off (D19), which stops the notes
reaching the kid, and for a refused add; the kid's surfaces in the fewest words ("Alt klart" is the approved
mockup's). `{phone}` is the phone's name.

| Where | nb | en | Key |
|---|---|---|---|
| Tile, sheet title | Husk! | Remember! | `device.summary.qa.notes` |
| Tile line, some left (tint from 06:00) | 1 av 2 huket av | 1 of 2 ticked off | `device.parent_notes.line_some` |
| Tile line, all done | Alt huket av i dag | All ticked off today | `device.parent_notes.line_done` |
| Sheet (i) | Lappen vises på låseskjermen og øverst i Kalender den dagen, fra kl. 06 til midnatt. Barnet huker av når det er gjort. | The note shows on the lock screen and at the top of Calendar that day, from 06:00 to midnight. The child ticks it off when it's done. | `device.parent_notes.info` |
| Kalender off (orange, a link) | Kalender er av på telefonen | Calendar is off on the phone | `device.parent_notes.calendar_off` |
| Groups | I dag / Senere | Today / Later | `device.parent_notes.today`, `.later` |
| Ticked | Huket av 07:42 | Ticked off 07:42 | `device.parent_notes.ticked_at` |
| Not ticked | Ikke huket av | Not ticked off | `device.parent_notes.not_ticked` |
| Weekly | Hver tirsdag / Hver tirsdag og torsdag / Hver dag | Every Tuesday / Every Tuesday and Thursday / Every day | `device.parent_notes.every` ("Hver {days}" / "Every {days}"), `.and` ("og" / "and"), `.every_day` |
| Weekday names in "Hver ..." (new: no existing key is the full lowercase name) | mandag, tirsdag, onsdag, torsdag, fredag, lørdag, søndag | Monday, Tuesday, Wednesday, Thursday, Friday, Saturday, Sunday | `device.parent_notes.weekday.1` .. `.7` |
| Later dates | I morgen | Tomorrow | `device.parent_notes.tomorrow` |
| Remove (aria) | Fjern «Gymtøy» | Remove "Gymtøy" | `device.parent_notes.remove` |
| Field | Ny lapp (placeholder), Lapp (label) | New note, Note | `device.parent_notes.placeholder`, `.label` |
| Chips | I dag / I morgen / Hver uke | Today / Tomorrow / Every week | `device.parent_notes.when.*` |
| Weekday chips | M T O T F L S | M T W T F S S | `device.parent_notes.day_letter.*` (aria: `settings.time_rules.weekday.*`) |
| Another phone | Også {phone} | Also {phone} | `device.parent_notes.also` |
| Button | Legg til | Add | `device.parent_notes.add` |
| Refusals (orange) | Skriv en lapp / Velg minst én dag / {phone} har 5 lapper den dagen / {phone} har 30 lapper | Write a note / Pick at least one day / {phone} has 5 notes that day / {phone} has 30 notes | `device.parent_notes.refused.*` |
| Glance row title | Husk! | Remember! | `glance_note_title` |
| Glance row spoken | Husk: Gymtøy, Ta med nøkkel | Remember: Gymtøy, Ta med nøkkel | `glance_note_spoken` |
| Glance click label | Lås opp og åpne Kalender (under a rule closing Kalender: Lås opp) | Unlock and open Calendar (Unlock) | `glance_reminder_action`, `lock_media_unlock` (exist) |
| Card heading | Husk! | Remember! | `parent_notes_title` |
| All ticked | Alt klart | All done | `parent_notes_all_done` |

## 11. Files

**Server** (M): `migrations/0195_parent_notes.sql`; `src/parent_notes.rs` (new, pure where it can be: cleaning via
`calendar::clean`, due-on, the caps, the policy part, the tick checks, the sheet's view), `src/handlers/parent_notes.rs`
(new: the two PWA routes, the device route), `src/device_routes.rs`, `src/main.rs` (the admin routes),
`src/settings_log.rs` (`NOT_SAVES`), `src/handlers/device_api.rs` (`policy_notes` in `build_policy`),
`src/handlers/quick_actions.rs` (the tile, `open`), `src/handlers/devices.rs` (the sheet's data, the `done` codes, the
line), `src/retention.rs`, `templates/device_detail.html`, `static/style.css` (`?v` bumped), `static/quick-sheets.js`
(`?v=5`, if it changes at all) and its jstest, `src/i18n/{en,nb}.json`.

**Launcher** (M): `notes/ParentNotes.kt` (new, pure), `notes/ParentNotesStore.kt` (new), `Application.kt` (the load
in `ensureUnlockedInit`), `server/Enrollment.kt` (`ParentNotesStore.clear`), `server/dto/PolicyResponse.kt`
(`parentNotes`), `server/dto/ParentNoteTicks.kt` (new), `server/MdmApi.kt` (the route), `server/MdmSyncWorker.kt`
(`policyChanged()` at :243, the send after the report), `badges/GlanceRows.kt` (`GlanceNoteRow`), `lock/LockGlance.kt`
(`glanceRowTarget`, `glanceRowHeld`), `lock/GlancePanel.kt` (§4.3's places), `calendar/CalendarStore.kt` (`tileShown()`
through `dayTileShown`), `ui/day/DayListAdapter.kt` (`dayItems`, the card's holder) and `ui/day/DayActivity.kt` (the
card's flag), `res/layout/item_day_notes.xml`, `res/drawable/bg_glance_note_ring.xml`, `ic_parent_note.xml`,
`res/values*/strings.xml`.

**Contracts**: `core/parent_notes.json` (new, README row).

**Docs**: `docs/notes/server/device-api.md` (the route, the policy key), `data-model.md` (0195),
`retention-and-crashes.md`, `pwa.md` (Quick Actions' fourth tile and the sheet); `docs/notes/launcher/lock-and-glance.md`
(the row), `dagen-and-calendar.md` (the card, the tile's rule).

## 12. Tests

**Server:**
- `parent_notes::tests`: cleaning (bidi, control, whitespace, 41 code points cut to 40), due-on (one-off, weekly, the
  weekday bits), the caps (5 a day across one-offs and weekly, 30 in all, a weekly add against each chosen day), the
  policy's filter (yesterday kept, the day before not), "Hver tirsdag og torsdag" in both languages, the contract's
  `due`, `refusals` and `limits`.
- `tests::parent_notes`: an add stores one row per target and nudges each (`command_notify` receives the ids); `also`
  with a phone that isn't enrolled leaves it out; a full target refuses the whole add, nothing stored, the line names
  it; a remove of another phone's note is a 404; **both routes land on `#notes-sheet` with the sheet open**
  (`assert_lands`); **neither writes a `security_events` row** (D23); the sheet's lists ("Huket av 07:42" in the
  phone's zone, `min(at_ms, received)`, "Ikke huket av", the repeat line, a weekly note's × only in "Senere"); the
  tile's three lines, untinted before 06:00; the orange line only with `calendar_on_home` off; the policy carries
  `parent_notes` (`policy_json_keys_snapshot`); the tick route: stored, the answer per tick in order, a resend changes
  nothing, an older `at_ms` loses, **a newer change refreshes `received_at`**, an untick, `gone` after a remove,
  `not_due`, `stale`, 20 ticks taken and 21 a 400, 4 KiB taken and one byte over a 413; retention keeps
  `date('now', '-3 days')` and weekly notes; `nb_pages_have_no_english` and the i18n tests as they stand.
- `jstest/quick-sheets.test.js`: the fourth tile opens and closes its sheet.

**Launcher:**
- `ParentNotesTest`: `parentNotesPolicy` (D8, every dropped case, the good notes kept); `notesDue` with weekly days and
  the 8 cap; the window at 05:59, 06:00, 23:59, 00:00 and on both DST days; `noteRowText` (unticked only, `null` when
  all); `nextNotesBoundary`; the queue (tick-untick-tick sends one; **`at_ms` stays increasing with the clock stepped
  back**; an answer marks sent, `gone` drops, a 5xx keeps, **a 400/413 drops the batch**, the prune);
  **`dayTileShown`** (no calendar + a note = tile; **Kalender off + a note = no tile**; an unreadable provider + a note
  = tile; no note, as before); **`dayItems`** (card + an empty day = card, EMPTY; **card + a day not read = the card
  alone**; card + rows + legend; no card = today's items exactly).
- `ParentNotesContractTest` (the contract's vectors); `PolicyResponseCompatTest` (D8's cases through the cache);
  `LockGlanceTest` (the note row second, after the reminder row, first without one; counted toward `GLANCE_MAX_ROWS`
  and the compact tile; shown under any lock and under the budget alone (D16), its target still `Day`;
  **`glanceRowHeld`** true for both held rows and false for the others; **a source check that `bindNote` uses
  `openAction` and never `describe`/`rowActions`**, so the row has no "Fjern" action); `TrustedClockScanTest` as it
  stands (no new read in its directories); a source check that `Enrollment.kt` clears `ParentNotesStore` (no existing
  test pins that list; `ReEnrolTest` holds the re-enrol button's rule only, so the check goes there as a new case).

## 13. Emulator rows (Android 14 and 16; the owner's OK first, timeboxed, the gate recipe; jelly36 for screenshots)

A debug-build broadcast sets the store's clock for the 06:00 edge only (`ParentNotesStore.now()`, debug builds only).
Midnight and zone changes use the emulator's real clock, so Dagen's and the panel's time listeners fire: `adb shell cmd
alarm set-time <ms>` and `cmd alarm set-timezone <zone>` [assumed: allowed to the shell under
`DISALLOW_CONFIG_DATE_TIME`, which binds the user's settings], else `adb root` + `date` and `setprop
persist.sys.timezone`; automatic time and zone may set them back, so the row turns them off on the debug phone first
and back on after.

- **E1 - in seconds.** Screen on at the glance, the parent adds "I dag: Gymtøy" in the PWA: the row is there within
  10 s (SSE nudge, policy 200); the screen doesn't light for it when off; Kalender shows the card.
- **E2 - 06:00.** The debug clock at 05:59 with the page up: no row, the PWA's line untinted; past 06:00: the row comes
  without a screen-off.
- **E2b - midnight and zones** (the real clock). 23:59 -> 00:00 with the glance up and with Dagen open on today: the
  row and the card go, Dagen's page stays on its date. A zone change east across midnight (`Europe/Oslo` at 23:30 ->
  `Asia/Tokyo`): the next day's notes, from 06:00 there. A trip: the phone in `America/New_York` on a date the
  parent's view is a day ahead - the phone shows its own date's notes; the PWA's "I dag" follows the phone's reported
  zone after its next report.
- **E3 - ticking.** Two notes; in Kalender tick one: struck through, the glance's row shows the other's text only, the
  PWA "1 av 2 huket av" and "Huket av HH:MM" (the tap's time); tick the other: "Alt klart", the row gone, the tile "Alt
  huket av i dag"; untick: back everywhere.
- **E4 - offline.** Network off (the cgroup block), tick, then force-stop the app; network back: the tick reaches the
  server at the next sync with the tap's time, once.
- **E5 - rules and order.** A rule that allows Kalender: the row shows, its tap through Android's pad opens Kalender on
  today; with a Kalender reminder due, the reminder row first and the note row second. A rule that doesn't (bedtime
  past 06:00), and the used-up budget: the row shows with its text, its tap through Android's pad only unlocks (the
  time-rule screen, Kalender not opened), TalkBack's label "Lås opp" (D16). A sideways swipe on the row does nothing.
- **E6 - TalkBack.** The row read "Husk: Gymtøy, Ta med nøkkel" with "Lås opp og åpne Kalender" and no "Fjern" among
  its actions; the card's heading as a heading, each box with its state, a double tap toggles.
- **E7 - the PWA at 360 px** (Chromium and WebKit, the real-engine harness): 2 x 2 with four tiles, Husk! alone at half
  width with three; the sheet's chips (Hver uke shows the weekday chips) without JS, a
  keyboard focus visible on a chip; "Legg til" and × keep the place with the sheet open; a refusal shows its orange
  line in the open sheet; the Security Log has no line for either.
- **E8 - two phones.** "Også" the second emulator: both show the note; a tick on one leaves the other unticked; a ×
  on one phone's page leaves the other's note.
- **E9 - Kalender off, no calendars.** Turn Kalender off on Home: no row, no card, no tile; the sheet's orange line; on
  again: all back. A phone with no calendar and Kalender on: the Kalender tile is on Home while it has a note, and
  Dagen opens on the card over an empty day.
- **E10 - looks and sizes** on jelly36: the card in **Lys** and in Mørk (the tokens, the ring and the boxes in
  `kid_page_accent`, a ticked row dimmed); font scale 1.3 and 2.0 for the row (one line, the cut at the end), the card
  with 5 notes, and the compact music tile with the reminder row and the note row.

## 14. Questions for the owner (answered 2026-12-17)

The owner, 2026-12-17: Q1 "ja" (the other way: D16), Q2 "nei" (no "Annen dag": D20 dropped). The questions as asked:

- **Q1 - The note row under a rule that doesn't allow Kalender.** Built as the house rule has it (D16): under bedtime
  or Skole without Kalender, and under the used-up budget, the row waits until the rule ends - so a note for a morning
  whose bedtime runs to 07:00 shows only from 07:00. The other way: show the row (text only) under any rule, its tap
  then only the unlock, with Kalender still closed by the rule. Default if unanswered: as built (the house rule).
  **The coordinator recommends the other way**: it is the parent's note, most useful in the morning, and showing its
  text opens nothing the rule closes.
- **Q2 - "Annen dag".** The approved sheet lists a dated note under "Senere" but has only I dag / I morgen / Hver uke as
  chips; D20 adds a fourth chip "Annen dag" with the phone's date picker, up to 60 days ahead. Default: add it; without
  it a note can be written only for today, tomorrow or weekly. **The coordinator recommends: yes, add it.**

Decided by the coordinator on QA's owner list (2026-12-16): Dagen's reminder row first, the note row second (D14); the
grid two columns, as the approved mockup (D24); the music tile counts the note row like any row, no special case
(D14).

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
- **Keeping a refused note's text in the address** (rev 1) - the parent's words in the URL and history for a rare case
  (§7.4).
- **A per-tick try count** (rev 1) - a refused body is refused whole; the batch is dropped (D10).
- **The note row first** (rev 1) - the reminder has a deadline (D14).
- **Editing a note; skipping one day of a weekly note; a history of past notes** - not asked; remove and add (D2,
  D12); later if the owner wants them.
- **A "delivered" mark in the PWA** (the phone has the note) - not asked; the nudge brings it in seconds when the phone
  is online.
- **A tile that shows only while notes exist** - the Kalender tile stays while the phone has any note (D19).

## 17. As built (2026-12-17, branch `parent-notes`)

Where the build left the note's words, and why:
- **D25's `kid_page_card`** is no token: the card is Dagen's own card (`bg_day_event`, `kid_page_tile`), the rest as
  D25 says (`kid_page_ink`, `kid_page_dim`, `kid_page_accent`).
- **D19's unreadable provider**: `DayPagerAdapter` already shows an unreadable day as the empty day's tile
  (`DayView.EMPTY`); the card goes above it, unchanged otherwise. Before the read the card is alone (`dayItems`).
- **The glyph** (`ic_parent_note`, the PWA tile's SVG): a note with a tick drawn for Vibb (GPL-3.0), not a Material
  Symbol - `scripts/material-symbols.sh` pins each symbol by hash and needs the network; the shape is the mockup's.
- **D22 in Kalender**: `DayActivity`'s minute tick (at each minute's start) redraws the card, so 06:00 and midnight need
  no callback of their own there; the glance has its own (`armNotesBoundary`).
- **D16's TalkBack label**: "Lås opp og åpne Kalender" where the tap would open Kalender, `lock_media_unlock` ("Lås
  opp") where the rule keeps it closed.
- **§13's debug clock**: `ParentNotesDebugReceiver` (src/debug, DUMP-guarded; `--es at 2026-12-17T05:59`, `--es at
  now`) moves `ParentNotesStore.now()` only; a release build's `NotesDebugClock` is 0.
- **The refusal line** names the phone by id in the address (`done=notes_full&phone=<id>`), never the typed text.
- **§7.2's `data-flash`** is `notes-add` (since gate 162 F2; `notes-sheet` before), the landing group's id, as every
  summary form's flash (`tests::summary`).
- **The glance row's ring** (gate 162 F1): one 36 dp vector (`bg_glance_note_ring`: a 2 dp ring just inside the
  disc's edge, r 16.5, and `ic_parent_note`'s paths at 24 dp, strokes only, tinted `kid_accent`); the first build's
  `layer-list` of a fill-less oval drew a filled 20 dp disc once tinted.
- **A refused add's button** (code QA L1 of the gate fixes): the line above "Legg til" pushes it down, at the screen's
  foot under the tab bar; `static/swap.js` then brings that button just into view (`scrollIntoView`, `nearest`), never
  one above the screen - the form's place otherwise kept.

## 16. Design QA of rev 1 (2026-12-16, on 8531ff021: 0 H, 7 M, 10 L, all taken in rev 2)

Each finding was checked against the code at 18cdb6203 before it was taken.

| # | Finding | Taken |
|---|---|---|
| M1 | "No new branch" was wrong: `GlancePanel` names the reminder row at :743, :917, :1005, :1141, :1145, :1385, and its `openAction` keeps it out of `rowActions`' "Fjern" (:983-998) | D14, §4.3: pure `glanceRowHeld` at :743/:1005, `is GlanceNoteRow -> false` at :917, `bindNote` with `openAction` (no "Fjern"), `day_title` at :1141, :1145 unchanged; §12: `LockGlanceTest` cases |
| M2 | `tileShown()`'s rule unspoken; an unreadable provider | D19: `dayTileShown` spelled out, Kalender off = no tile, an unreadable provider still opens Dagen for the card; §12 tests |
| M3 | The adapter can't wait on the read for the card | §4.4: `dayItems(card, view)` = `[CARD?] + (nothing | EMPTY | rows + LEGEND?)`; §12: card + empty day, card + day not read |
| M4 | Kalender has a light look; `ui/day` takes page tokens only | D25, §4.4: `kid_page_card` / `kid_page_ink` / `kid_page_dim` / `kid_page_accent`; E10 in Lys on jelly36 |
| M5 | `settings_log` would log each add as `settings_saved` | D23, §7.3: both routes in `NOT_SAVES`; §12: no `security_events` row |
| M6 | The refused text in the URL | §7.4: dropped; an orange line in the open sheet, the text not kept |
| M7 | The debug clock can't fire Dagen's time listeners | §13: the debug clock for 06:00 only; E2b on the real clock: midnight, a zone change, a trip |
| L1 | Monotonic `at_ms`; the clock lock's wording | D9: `max(now, prev + 1)`; D11: lifted under an override without managed calls or rules (`EnforcementPlan.kt:85-92`) |
| L2 | `received_at` on update | §5's upsert and §6's comment; §12 test |
| L3 | Retention's zone | D13: UTC, `date('now', '-3 days')` |
| L4 | 400/413 handling, `tries` | D10: a 400/413 drops the batch with a logged count, no tries; a 5xx or none keeps |
| L5 | The weekday names | §10: `device.parent_notes.weekday.1..7` (nb lowercase, en capitalised), `.every`, `.and` |
| L6 | Direct boot | D21: loaded in `Application.ensureUnlockedInit`, nothing written before |
| L7 | The boundary's clock read | D22: in the store (`notes/`), outside `TrustedClockScanTest`'s directories; `lock/` and `ui/day` add none |
| L8 | `policyChanged()`; the clean-up list | D8: at `MdmSyncWorker.kt:243`; D21: `Enrollment.kt`'s list (the list lives there, not in `ReEnrolTest`; §12 adds a source check) |
| L9 | The tint before 06:00; "Alt klart"; focus on the chips | D6, §7.1: tint from 06:00; "Alt klart" kept (the approved mockup); §7.2: the `:focus-visible ~` rules |
| L10 | English identifiers | "Names" at the top: `parent_notes` everywhere in code, wire, contract and tables; the note's file `162-parent-notes.md`; "Husk!" UI copy only |
| Owner list | Row order, grid, music tile | Decided by the coordinator: §14's last paragraph, D14, D24 |

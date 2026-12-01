# 153 - The kid asks for more time for a used-up app group

Status: design, **revision 2**, 2026-12-01 (branch `design-153`), read against `main` 028f128ed. Not built.
Revision 2 takes the design QA of revision 1 (dcead55c6; 0 High, 4 Medium, 8 Low, nits); §13 maps each finding.
PLAN's queue item 7b (the owner, 2026-11-30: "legg det med at barnet kan be om mer tid på listen"). It is design 139's
Q3 (a), left for later in v1 (Q3 (b): extra time for a group from the parent only). Both directories and the contract
`contracts/core/time_request.json` change in one commit. **No migration.**

The flow is design 100 §14's, end to end:
1. the kid taps "Be om mer tid";
2. the phone posts `POST /api/devices/time-request`, now with the group;
3. the server stores an `extra_time_request` event and pushes;
4. the parent's answer card on the summary names the group: "+15 min / +30 min / +1 t / Nei";
5. a yes writes design 139's existing `group` lift (D9, §5.1). No new grant mechanism;
6. the phone learns the answer from its policy.

## 0. The owner's choices (visible costs first)

**Q1 - One open request in all, or one per target? (a visible cost)**
- (a) **One open request per target**: screen time, and each group, each have their own open request. A group request
  never blocks or cancels a screen-time request, and the other way round. The parent may see two cards at once ("Emma
  ber om mer skjermtid", "Emma ber om mer tid til Spill").
- (b) One open request for the whole phone (today's slot, shared). Cheaper, but one target blocks the other. Two cases
  are common:
  - The kid asks for Spill and waits. Then screen time runs out, and the time-rule screen can't ask, or the screen-time
    ask silently cancels the Spill request.
  - The kid asks for screen time from the shade while time is left. Then Spill runs out, and the group's sheet says
    "venter på svar" about a request that isn't the group's.

Recommended: **(a)**. It is also the smaller change to what works today. The screen-time path (the shade, the Mer tid
disc, the time-rule screen, `record_v1`, the policy's `answer`) stays exactly as it is. Group requests live beside it:
- their own records on the phone;
- their own `group_answers` in the policy;
- their own cards.

The cost: more than one card on the summary at once. With Q2 (a), at most three requests a day are taken in all, so
at most three cards are ever open at once (one for screen time, the rest for groups).

**Q2 - How many requests a day? (a visible cost)**
- (a) **Three a day in all**, screen time and groups together. This is today's cap (`TIME_REQUESTS_A_DAY` /
  `EXTRA_TIME_REQUESTS_A_DAY` = 3), unchanged on both sides. A kid who asked twice for Spill has one left for screen
  time. After the third, the group's sheet and the time-rule screen both say "Du har spurt tre ganger i dag."
- (b) Three for screen time and three for the groups together: up to six pushes a day to the parent.
- (c) Three per target: with two groups, up to nine.

Recommended: **(a)**. No count changes anywhere, and the parent gets no more pushes than today.

**Q3 - May the kid ask for a group while the phone is locked (a rule, bedtime, or screen time used up)?**
- (a) **No.** The group's sheet is the only place to ask for a group. It is reachable only from Home and the app
  list, and those are behind the time-rule screen while the phone is locked. The time-rule screen keeps its one ask,
  for screen time (design 100 D4: the used-up budget's screen only). A group request that is already open stays open
  and can still be answered, but **a yes given while the phone is locked may open nothing**. A group lift is added to
  the day the phone first sees it (design 139 D9, `applyGroupLifts`), and the group stays closed under the lock
  (design 139 D8). The minutes count only if the phone opens again the same day: after a school rule or a rule turned
  on now, yes; under bedtime or used-up screen time, which usually last until midnight, they are lost. So the group
  card says so behind a quiet (i) while the phone's fresh report says it is locked (§5.5), as the screen-time card's
  `pauses` (i) does today.
- (b) The time-rule screen also offers each used-up group. This adds more buttons to the kid's most crowded screen, and
  more minutes don't open a locked phone.

Recommended: **(a)**. Either way, a group request never lifts a time rule or the screen-time limit: its yes is
always a `group` lift (D4).

**Q4 - "Ikke i dag" (a group with a limit of 0 today)**
- (a) **No ask.** Design 139 D3 makes a 0 day closed all day, and `groupStates` decides `limit == 0 -> NOT_TODAY`
  before it looks at the extra minutes. So a yes could not open the group. The sheet stays "Ikke i dag" with no
  button, as do "Kan ikke telle nå" (D6: closed until the access is on, whatever the minutes) and a group lifted by
  the pause.
- (b) A yes opens a 0 day too (`NOT_TODAY` only while `extra == 0`). This changes D3's "no games on school days" into
  "no games unless a parent says yes". That is a new promise on a choice the parent made.

Recommended: **(a)**. The parent who wants a 0 day opened edits the day's limit, or uses Quick actions' Skjermtid
sheet "Hva: Spill". (A lift on a 0 day is delivered and counted, but it opens nothing. That is today's behaviour and
is unchanged.)

The design below builds (a) for all four.

## 1. Short answer

- **Where the kid asks:** on the sheet a dimmed app's tap opens (design 139 §4.3, `AppGroupTiles.showSheet`). The
  sheet has:
  - the group's name;
  - "Brukt opp i dag";
  - **design 100's ask block**: the "Be om mer tid" pill, the note ("Spurt kl. 14:02 · venter på svar", "Mamma ga deg
    15 min", "Pappa svarte nei kl. 14:10"), "Spør igjen", or the cap's line.

  The phone adds **no new strings**. Nowhere else changes: the shade, the Mer tid disc and the time-rule screen keep
  asking for screen time only (§3 D2).
- **The request carries the group**: `{"id", "asked_at_ms", "group_id": 3}`. Without `group_id` it is a screen-time
  request, exactly as today.
- **The server** stores it as today's `extra_time_request` event, with `group_id` and the group's name in its params.
  - Open request, supersede and "a lift answers it" become per target.
  - The cap stays shared.
  - An unknown group answers `{"accepted": false, "reason": "gone"}`.
- **The card**: one per open request. A group's card is `section#ask-g{gid}`, "Emma ber om mer tid til Spill", with
  the clock and the same four buttons. "+15 min" writes a `group` lift for that group, through design 139's lift row,
  in the answer's transaction.
- **The policy** keeps `time_policy.answer` for screen time only, and gains `time_policy.group_answers`: the newest
  answered request of the phone's day, per group.
- **No migration**: the target lives in the event's params, and the answer row is `time_request_answers` as it is.
- **Size**: server S+, launcher S+, one emulator gate (§9). About M- in all.

## 2. Today (`main` 028f128ed)

**The phone**
- `timerules/TimeRequests.kt`:
  - one `TimeRequestRecord` (`record_v1`, device-protected prefs) and the day's count (`count_v1`, three a day);
  - `requestState(record, count, day, policy)` matches `policy.answer.requestId` against the record;
  - `askStep(enrolled, budgetToday, windowOpen, state)`;
  - `upload()` posts the PENDING record with the sync, and `timeRequestAnswer` maps any unknown `reason` to `DROPPED`.
- `timerules/TimeAsk.kt`: `askNow` is the one request path, used by the receiver, the Mer tid disc and `LockActivity`.
- `timerules/TimeLeftNotice.kt`: `askNote(state, policy, nowMs, surface, dayStartMs)`. Its `givenLift` already
  filters `TARGET_BUDGET`, so a group lift never says "Mamma ga deg 15 min" on the time-rule screen.
- `server/AnchorNotice.kt`: `refresh` tells its listeners when `time to state` changes. `LockActivity` listens.
- `timerules/AppGroupTiles.kt` + `layout/sheet_app_group.xml`: the dimmed tile's sheet shows the name, one line
  (`app_group_used_up` / `_not_today` / `_cant_count`) and Lukk, with "no ask in v1".
- `timerules/AppGroupPolicy.kt`: `GroupState(id, name, apps, limitMinutes, usedMs, extraMinutes, status, lifted)`. A
  `TARGET_GROUP` lift is added once per id to `ledger.groupExtraMinutes`.

**The server**
- `handlers::device_api::time_request` is the intake: the cap counts every `extra_time_request` of the phone's day,
  `stale`, `Push::Now` while news, and `time_answers::supersede`, which closes **every** other open request of the day.
- `time_answers.rs`:
  - `open_request` is the newest request of the day, of **any** kind, with no answer row;
  - `standing`, `need`, `fits(need, target, rule_id)` (`"group"` never fits, code QA L7), `write_answer`,
    `answer_with_lift` and `supersede`;
  - `policy_answer` is the newest yes/no of the day.
- `handlers::time_answer::answer` is the card's post. It writes a `budget` lift (or a `rule` lift under D9) through
  `lifts::insert_lift`.
- `handlers::lifts::record_group_lift` is Quick actions' group lift. It answers no request today.
- `handlers::devices::ask_card` and `device_detail.html`'s `section#ask`: one card.
- `handlers::app_groups::delete_group` deletes the row only.

## 3. Decisions

- **D1 - One open request per target** (Q1 (a)). A target is screen time (`group_id` absent; it covers design 100's
  rule pause under D9 as today) or one group (`group_id`). Each target has at most one open request. Opening and
  closing follow design 100 §14.1 as they are: open until a parent's answer arrives, the phone's day ends, or the
  server answers `stale`/`capped`/`gone`/404. A new request supersedes only an open request **of its own target**.
- **D2 - Where the kid asks.** For a group: only on its sheet (Q3 (a)), and only while the group is `USED_UP` and
  closed (not lifted), the phone is unlocked by every time rule and the budget (`!snap.lock.locked`), outside the
  pause and the override, and enrolled. Nothing is added to the shade or to the time-rule screen:
  - The shade's note and the Mer tid disc speak of screen time. A second request in the shade would need a group
    chooser, which is words the kid's phone doesn't need.
  - The time-rule screen is Q3.
  - The 5-minute title (design 139 Q4) stays a warning, not a button.
- **D3 - One cap: three a day** (Q2 (a)). The phone's `count_v1` counts every request the server took, of any target.
  The server's cap counts every `extra_time_request` of the phone's day, as today. Nothing changes in either count.
  Only now a group request is one of them.
- **D4 - A group yes is a group lift, nothing else.**
  - The card's minute buttons on a group request write `time_lifts` with `target='group'`, `group_id` and
    `group_name`. This is `record_group_lift`'s row, delivered `BUDGET_LIFT_DELIVERY_HOURS` and added once to the day
    the phone first sees it (design 139 D9). A yes while the phone is locked therefore counts only if the phone opens
    again that day (Q3); the card's (i) says so (§5.5).
  - It is never `budget` and never `rule`, whatever the phone's report says. `need()` isn't consulted for a group
    request. The target is the one the SQL matched (`Standing::Open` carries it, §5.2), never a re-parse of the params,
    so a request whose params don't decode can't fall through to a screen-time lift.
  - Design 139 D8 stands: a rule or bedtime still locks and the group's apps stay closed under it.
  - A screen-time answer never touches a group.
- **D5 - Every fitting lift answers its target's request** (design 100 §14.4's rule, per target). In the lift's
  transaction:
  - Quick actions' group lift for group G answers G's open request `yes`.
  - A `budget` or `rule` lift answers only the screen-time request, by today's `fits`.
  - A group lift never answers the screen-time request; `fits` stays as it is.
- **D6 - A deleted group closes its request.** `delete_group` writes `superseded` for the group's open request in
  the delete's own transaction (one `BEGIN IMMEDIATE`). The card goes, and a stale card's post finds it gone
  (§5.4). On the phone, the group leaves the policy, so the tile undims, and the record is dropped at the next
  sync (§4.1).
  **A save that makes today's limit 0 or none closes it too** (QA L8): `save_group`'s write and `close_group_request`
  in one transaction, when the saved `days` give the phone's today (its `phone_zone`) `0` or `null`. A 0 day can't be
  opened by a yes (Q4) and a day with no limit needs none, so the card would only offer buttons that do nothing. A
  raised limit leaves the request open: the parent may still answer, and a yes still adds.
- **D7 - No migration.** The target lives in the event's params (`group_id`, `group`). The answer row
  (`time_request_answers`) and the lift row (`time_lifts.group_id`/`group_name`, migration 0186's rebuild) already
  hold the rest. The queries read `json_extract(e.params, '$.group_id')`. A day holds at most three request rows per
  phone (the cap), so no index is needed.
- **D8 - No compatibility code** (root CLAUDE.md: only emulators run Vibb). The server ships first. A launcher
  without this change never sends `group_id` and ignores `group_answers`. The server keeps `answer` for screen time
  only, so an older launcher on this server still works. The other way round is not safe: an older server ignores
  `group_id` and stores a group ask as a screen-time request, whose yes would be screen time. So **the launcher RC
  requires the 153 server** (design 140: `assets/vibb/min_server` through `scripts/min-server.sh`, the server's Cargo
  version bumped in the same build so the app tag names it; §11).

## 4. The phone

### 4.1 Records (`timerules/TimeRequests.kt`)

- `TimeRequestRecord` gains `groupId: Long? = null`.
- The screen-time record stays at `record_v1`, untouched.
- The group records go in a new key, `group_records_v1`: a JSON list with at most one record per `groupId`. By D3
  there are at most three a day. It is read and written under the same lock and `commit()` as today.
- `requestState(record, count, day, policy, answer: TimeAnswer? = policy?.answer, pendingElsewhere: Int = 0)`. The
  answer source becomes a parameter: a group's state passes `policy?.groupAnswers?.firstOrNull { it.groupId == g }`.
  `answerState(answer, policy, canAskAgain)` finds the yes's minutes from `answer.minutes`, else from the lift by id,
  as today.
- **The cap counts what is on its way** (QA L2). `canAskAgain = accepted + pendingElsewhere < TIME_REQUESTS_A_DAY`,
  where `pendingElsewhere` is today's PENDING records of the **other** targets (not yet taken by the server, so not in
  `accepted`). Without it, two groups' asks made offline plus a screen-time ask could make four, and the fourth would
  come back `capped` only after the kid saw a button. The screen-time call passes the PENDING group records; a group's
  call passes the screen-time record and the other groups' PENDING records. This is the one change to the screen-time
  path's inputs; with no group records it is 0 and every screen-time row is as today.
- `TimeRequests.groupState(context, groupId, day, policy): RequestState`, and `groupStates(...)`, a map for the
  listener key (§4.3).
- `AskSource` (QA M1): `Screen`, or `Group(id)`. It names the answer (`policy.answer`, or the group's
  `group_answers` entry) and the lifts a note may read (`TARGET_BUDGET`, or `TARGET_GROUP` with that `groupId`). Every
  reader of the answer or the gift takes it: `requestState` (above), `askNote`, `givenLift`, `liftBy` and
  `noteChangeMs` (§4.2).
- `TimeRequests.askGroup(context, groupId, enrolled, windowOpen, snap): Boolean`. It checks `groupAskStep` (§4.2),
  then writes a PENDING record for the group, replacing that group's old (answered, or another day's) record. Like
  `ask`, it is `@Synchronized`.
- **The upload** (QA M2). Today's `upload()` returns at once when there is no PENDING screen-time record
  (`record(context) ?: return`, the `PENDING` check, and the `NONE`/`DROP`/`COUNT`/`RETRY` returns), so a group record
  would never be sent. It becomes a loop over one function:
  - `uploadOne(context, api, record, source, store)` holds today's body for one record: the step, the POST, the
    verdict, and `recordAfterUpload` written back through `store` (the screen-time key, or the group list's entry for
    `record.groupId`). It returns; it never ends the loop.
  - `upload()` reads the policy once, prunes (below), then calls `uploadOne` for the screen-time record (if PENDING)
    and for each PENDING group record, one POST each. No early return skips a record: a `RETRY` on one leaves the rest
    to go.
  - `uploadStep(record, count, day, policy, source)` is **not** reused unchanged: it calls `requestState` with the
    source's answer (today it reads `policy.answer`), and gives `DROP` for a group record whose `groupId` isn't in
    `policy.groups` (deleted, D6), with nothing sent.
  - **The prune** runs only with a non-null policy (QA L7: `timePolicyOf(currentPolicyDecision().policy)` can be
    `null`, and "not in `policy.groups`" must never be read off a missing policy). It drops group records of another
    day and records whose group is gone, whatever their phase. A pruned record is never shown.
- `TimeRequestBody(id, askedAtMs, groupId: Long? = null)`. `ServerJson` doesn't encode defaults, so a screen-time body
  is byte-identical to today's.
- A `capped` verdict on any request sets the shared count to three (D3). The screen-time record and the group records
  read the same count.
- `changed()` (the notice refresh and the boundary alarm) runs once after the loop when any record changed.

### 4.2 When the sheet offers the ask (pure, `timerules/GroupAsk.kt`, `GroupAskTest`)

```kotlin
/** The group sheet's ask block (design 153 §4.2): design 100's LockAsk, or null - no block. */
fun groupAsk(group: GroupState, phoneLocked: Boolean, windowOpen: Boolean, enrolled: Boolean,
             state: RequestState, note: AskNote): LockAsk? =
    if (group.status != GroupStatus.USED_UP || group.lifted || phoneLocked || windowOpen || !enrolled) null
    else lockAsk(ruleInForce = false, budgetToday = true, windowOpen = false, enrolled = true, state = state, note = note)

fun groupAskStep(group: GroupState, phoneLocked: Boolean, windowOpen: Boolean, enrolled: Boolean,
                 state: RequestState): AskStep =
    if (group.status == GroupStatus.USED_UP && !group.lifted && !phoneLocked && !windowOpen && enrolled &&
        (state == RequestState.Idle || (state is RequestState.Answered && state.canAskAgain))) AskStep.ASK
    else AskStep.IGNORE
```

- `phoneLocked` is `snap.lock.locked` (a rule, bedtime, or the used-up budget). The sheet can't be reached
  then, so this is a guard for a stale sheet, not a path (Q3 (a)).
- `note` is `askNote(state, policy, nowMs, NoteSurface.SCREEN, dayStartMs, AskSource.Group(g))` (QA M1). Today
  `askNote`'s `Capped` branch reads `policy?.answer` and its `Idle` branch calls `givenLift(policy)`, and
  `noteChangeMs` does the same; without the source, the group's sheet could say "Mamma ga deg 15 min" for screen time
  given, or show the screen-time answer under the cap. With it:
  - `Capped` reads the source's answer, so a cap reached by screen-time asks gives the group's sheet no note unless
    the group has its own answer;
  - `Idle` calls `givenLift(policy, source)`: `TARGET_BUDGET` for `Screen` (today's filter), `TARGET_GROUP` with
    `groupId == g` for a group. So a group lift given from Quick actions with no request also says "Mamma ga deg 15
    min" the next time the group is used up (design 100 D10, per target);
  - `liftBy(lift, policy, source)` reads the snapshot name from the source's answer;
  - `noteChangeMs(state, policy, nowMs, source)` likewise. The shade's and the time-rule screen's calls pass
    `AskSource.Screen` and are unchanged in effect. The sheet has no time-limited note (`NoteSurface.SCREEN`), so the
    group path never calls `noteChangeMs`; it takes the source so no reader of an answer is left reading
    `policy.answer` by default.
- `TimeAsk.askGroupNow(context, groupId)` is the group's one request path, beside `askNow`. It takes a fresh snapshot,
  calls `TimeRequests.askGroup`, does `AnchorNotice.refresh`, and on a new request `SyncRunner.request(app,
  "time_request")`. No `TimeRuleAlarm.schedule`: the boundary alarm's note instants are the shade's (screen time), and
  the sheet re-renders at its own 15-second mark (§4.3). It runs on any thread and never throws.

### 4.3 The sheet (`AppGroupTiles.showSheet`, `layout/sheet_app_group.xml`)

The sheet gets one block between its line and Lukk: `app_group_ask`, a vertical `LinearLayout`, gone by default. It
renders `groupAsk(...)`:

| `LockAsk` | What shows |
|---|---|
| `Button` | The accent pill "Be om mer tid" (`anchor_ask_more_time`): `bg_lock_ask_fill`, 52 dp, `kid_ground` text, `nunito_extrabold` 17 sp, 12 dp under the line |
| `Note`, `NONE` (Sending, Waiting) | The note as a line, 16 sp, `kid_core_dim`: "Spurt kl. 14:02 · venter på svar" (`ask_note_waiting` / `_sending` / `_offline`). No button |
| `Note`, `ASK_AGAIN` | The note as a line, 16 sp, `kid_core` ("Pappa svarte nei kl. 14:10", "Mamma ga deg 15 min"), then a 52 dp pill "Spør igjen" (`lock_ask_again`), with a 1.5 dp `kid_accent` ring on no fill (a new `bg_sheet_ask_outline`; the lock's outline is filled with the lock's dark `kid_lock_pill_dim`, which doesn't suit the sheet's ground in Lys) |
| `Note`, `CAPPED` | The note line when there is one, then "Du har spurt tre ganger i dag." (`lock_ask_capped`), `kid_core_dim`. No button |
| `null` | The block is gone ("Ikke i dag", "Kan ikke telle nå", a lifted group: the sheet as today) |

- **One binder for both screens.** `LockActivity.renderAsk`'s text and live-region logic moves to a small
  `ui/AskBlock.kt`, `bind(views, ask, look)`. It keeps code QA L2 (only a changed text is set) and L3 (the pill is
  always focusable). `LockActivity` and the sheet both call it, each with its own look: the lock's dim pill, and the
  sheet's line. The time-rule screen's look is unchanged.
- **The tap** calls `TimeAsk.askGroupNow(context, group.id)`. The block re-renders at once, from the record: "Spurt
  kl. 14:02 · sender …".
- **It follows the request and the group** (QA M4). Two listeners, both added when the sheet shows and removed on
  dismiss; each only calls the sheet's `render()`, which re-reads the snapshot, the group's `GroupState` and its
  request state itself and never trusts a value passed in:
  - **the group's own state**: `TimeRulesRuntime.addLockListener`. It is handed every re-check's snapshot, which
    carries `groups`, and `recheck` runs at every accepted policy, the pause's start and end, boundaries, screen-on
    and the group timer. So a raised limit, a pause, a lift or a new day re-renders the sheet, never leaving "Brukt opp
    i dag" and a dead pill over an open group;
  - **the request**: `AnchorNotice.addListener`. Its change key widens from `time to state` to `Triple(time, state,
    groupStates)`, so a group record's write (the tap, the upload's verdict, which run outside `recheck`) tells the
    listeners too.

  While a Pending note shows, one `Handler` callback at the 15-second mark re-renders it ("sendes når telefonen er på
  nett"); it is removed on dismiss.
- **A yes while the sheet is open.** The policy brings the answer and the lift together. The group opens, the tile
  undims, and the sheet's line becomes the note ("Mamma ga deg 15 min") with no block. If the group opens with no
  answer of its own (the parent raised the limit, a pause started), the sheet closes itself. Either way the kid never
  sees "Brukt opp i dag" over an open group.
- **TalkBack** works as on the time-rule screen. The pill reads "Be om mer tid, knapp" / "Spør igjen, knapp". The
  note lines are polite live regions. The block is two stops at most.
- **Swipe down closes it**, as every kid sheet. Nothing about the sheet's open or close changes.

### 4.4 Nothing else on the phone

- The shade, the Mer tid disc, `LockActivity`'s `lockAsk` and `askStep` read `record_v1` and `answer` as today, through
  `AskSource.Screen`. Their only new input is `pendingElsewhere` (§4.1).
- The screen-time `Capped` comes from the shared count, which is right by D3.
- `timeRequestAnswer` and `afterTimeRequestAnswer` are reused unchanged per record; `uploadStep` takes the source and
  the gone-group `DROP` (§4.1).
- `reason: "gone"` already falls under `DROPPED`.
- The status report is unchanged: `time_state.groups[].closed` already tells the parent the group is used up.
- `STATUS_CAPABILITIES` is unchanged (C1 emptied it; D8).

## 5. The server

### 5.1 The intake (`handlers::device_api::time_request`)

- `TimeRequestBody` gains `#[serde(default)] group_id: Option<i64>`. Without it, every step is today's.
- With it:
  - The group is read **inside** the intake's `BEGIN IMMEDIATE`: `SELECT name FROM app_groups WHERE id = ? AND
    device_id = ?`. If there is no row (another phone's group, a deleted one, a negative id), the answer is `200
    {"accepted": false, "reason": "gone"}`, with nothing stored and one log line. The phone drops it.
  - `stale` and the cap work as today. The cap's `COUNT(*)` counts every request of the day, of any target (D3).
  - The event `parent_events::extra_time_request_group(device_id, phone, id, asked, group_id, group_name, push)`:
    - the same kind (`extra_time_request`) and `dedup_key` (the phone's id);
    - `ExtraTimeParams` gains `#[serde(default, skip_serializing_if = "Option::is_none")] group_id: Option<i64>` and
      `group: Option<String>` (the name at the ask, a snapshot like `phone`);
    - `state` is `"group"`, with no `left_minutes` and no `rule`; the server doesn't read the report for it;
    - `target` is `/devices/{id}#ask-g{gid}`;
    - the push is `Push::Now` while news (`EXTRA_TIME_NEWS_MINUTES`), as today.
  - The supersede is per target (D1). See §5.2.
  - Its title fits both names: `titled` (`parent_events.rs`) fills only `{name}` and fits it under `TITLE_MAX`. A new
    `titled_group(lang, key, name, group)` clips the group to `app_groups`' name limit (40) first, then fits the
    phone's name into what is left, so the whole stays under `TITLE_MAX`.
- `TIME_REQUEST_BODY_LIMIT` (1024) holds the extra key.

### 5.2 `time_answers.rs`, per target

A small `Target` enum: `Screen` (`json_extract(e.params, '$.group_id') IS NULL`) and `Group(i64)`
(`json_extract(e.params, '$.group_id') = ?`). It is one SQL fragment and one bind, shared by:

- `open_request(conn, device_id, day_start, target)`: the newest request of the day **of that target** with no
  answer row. Today's call sites pass `Target::Screen`: the screen-time card, `answer_with_lift` and `standing`'s
  final check. Without this a group request asked after a screen-time one would read as "the open request", and the
  screen-time card would vanish.
- `open_group_requests(conn, device_id, day_start) -> Vec<(i64, String, OpenRequest)>`: one per group, each the newest
  of its group with no answer row, **joined to `app_groups`** (QA L6) on the group id and the device. A request whose
  group is gone is never a card, and the card's name is the group's current one (QA L5, §5.5).
- `supersede(conn, device_id, request_id, day_start, target)` closes only that target's other open requests.
- `standing(conn, device_id, request_id, day_start)`: its first query also selects `json_extract(params,
  '$.group_id')`, and the final check asks `open_request` of that target. `Standing::Open` carries the `Target` the SQL
  matched (QA L3), and the answer branches on it (§5.3), never on `serde_json::from_str(params).ok()` (today's
  `OpenRequest.params` is `None` for params that don't decode, which would read as screen time). A `superseded`
  request is `AskedAgain` only while a newer request of **its own target** is open; otherwise it is `Gone`
  ("Forespørselen er ikke åpen lenger."): a deleted group (D6), or a save that set today to 0 or none.
- `answer_group_with_lift(conn, device_id, day_start, group_id, lift, admin)`: G's open request answered `yes` with
  the lift (D5). It is called inside `record_group_lift`'s transaction.
- `policy_answer` gains the `Target::Screen` filter, so `answer` stays screen time only (D8). The new
  `policy_group_answers(db, device_id, day_start) -> Vec<PolicyGroupAnswer>` gives, per group, the newest yes/no of
  the day, with today's columns plus `group_id` and the same "ended early" `CASE` (harmless for a group lift).
- `fits` is unchanged. A group lift still never answers the screen-time request (the existing unit test stands), and
  D5's group match lives in `answer_group_with_lift`.
- `close_group_request(conn, device_id, group_id)` (D6, QA L6): `INSERT OR IGNORE … 'superseded'` for every request of
  group G with no answer row. No `day_start`: an unanswered request of an older day is closed already by the day rule,
  and answering it `superseded` changes nothing anyone reads.

### 5.3 The answer (`handlers::time_answer::answer`)

In the same transaction, after `Standing::Open(open)`:
- `Standing::Open(open, Target::Group(gid))` (the SQL's target, QA L3):
  - minutes: `lifts::insert_group_lift(&mut tx, id, gid, minutes, &admin.username) -> Option<(i64, String)>`, the lift's
    id (`INSERT … RETURNING id`, as `insert_lift` does; today's `record_group_lift` insert has none, QA L1) and the
    group's name. `write_answer` needs the id for `Given::Yes { lift_id, minutes }`. `record_group_lift`'s read and
    insert move into it, and Quick actions calls it too. `None` (the group is gone) rolls back to
    `Outcome::Stale(Standing::Gone)`.
  - "Nei": `Given::No`, as today.
  - Then `write_answer`, as today: the answer row and the params' `answer`/`by`/`minutes`.
- Otherwise: today's code, untouched.

After the commit:
- a yes: the group lift's security line and the `extra` flash. `lift_line` (`lifts.rs`) gets a `group` branch
  (`security.detail.lift.group` with the group's name: the words `record_group_lift` writes inline today, which then
  calls `lift_line` too). Today its `_` arm would log a group yes as screen time added;
- "Nei": `time_request_no` and `answer_no_seen`;
- `command_notify` in both cases.

The redirect is to `#quick` as today (`assert_lands`). No save jumps to the top.

### 5.4 Quick actions and the group editor

- `record_group_lift` writes the lift through `insert_group_lift`, then calls `answer_group_with_lift` in the same
  transaction (D5). The flash stays `extra`. G's card is gone after the reload, and the kid's sheet says "Mamma ga deg
  15 min".
- `delete_group`: one `BEGIN IMMEDIATE` with `close_group_request` then the `DELETE` (D6). The return and the flash are
  as today (`#groups`, `group_deleted`).
- `save_group` (QA L8, D6): `write_group`'s `UPDATE` and, when the saved `days` give the phone's today `0` or `null`,
  `close_group_request`, in one `BEGIN IMMEDIATE`. The return and the flash are as today (`?saved=1#group`).

### 5.5 The cards (`handlers::devices::ask_card` -> `ask_cards`, `device_detail.html`)

- `ask: Option<AskCard>` becomes `asks: Vec<AskCard>`, in this order:
  - the screen-time card first (if any), as today: `section#ask` with its `pauses`/`adds` (i);
  - then one card per open group request, oldest ask first.
- `AskCard` gains `anchor` (`ask` or `ask-g{gid}`), `group: Option<String>` and `locked: bool`.
- A group card:
  - `section id="ask-g{gid}" class="ask-card"`;
  - the title "{phone} ber om mer tid til {group}", with the group's **current** name from `open_group_requests`'
    join (QA L5: a rename after the ask shows the new name). The params' saved name is the fallback where no group row
    is read: Activity, the inbox and the push word an event from its params alone;
  - the sub-line: the event's own words, which for `state` `group` is the clock alone ("14:02"), since the sheet only
    asks while used up and "Brukt opp" would say it twice;
  - **a quiet (i) only while the phone is locked** (QA M3): `locked` is true when the phone's fresh report
    (`time_answers::fresh_report`) reads as a rule or used-up screen time (`TimeAsk::of` gives `Rule(_)` or `UsedUp`;
    its `lock_reason` is `SCHOOL`, `BEDTIME`, `RULE` or `SCREEN_TIME`). The (i) is the screen-time card's own
    `<details class="info">` with one line, `data-ask-locked`: "Telefonen er låst nå. Minuttene gjelder bare i dag."
    It is a note at a choice, not a warning: no orange, and nothing when the phone is open or the report isn't fresh;
  - the same form and four buttons, `action="/devices/{id}/time-request/answer#ask-g{gid}"`, so the post stays in
    place (`scroll-restore.js`).
- The look is design 100's card, unchanged. **No CSS change**: two `.ask-card` siblings are spaced by their own
  margins (`margin: 22px 0 20px`, `style.css`; the vertical margins collapse to 22 px).
- `ExtraTimeParams`' readers (Activity, the inbox, the push) word a group request with the new title keys (§7). The
  answer suffix ("· Mamma ga 15 min", "· Pappa svarte nei") is today's.

### 5.6 The policy (`device_api` time policy, `time_rules::TimePolicy`)

```json
"time_policy": {
  "request_answers": true,
  "answer": { "...": "screen time only, as today" },
  "group_answers": [
    {"group_id": 3, "request_id": "fedcba9876543210fedcba9876543210", "answer": "yes", "by": "Mamma",
     "at_ms": 1793034600000, "lift_id": 9, "minutes": 15}
  ],
  "lifts": [{"id": 9, "target": "group", "rule_id": null, "group_id": 3, "minutes": 15,
             "expires_at_ms": 1793077800000, "by": "Mamma", "at_ms": 1793034600000}]
}
```

- `group_answers` is always sent (`[]` when none). The launcher reads an absent one as `[]`.
- `PolicyGroupAnswer` is `PolicyAnswer` plus `group_id`.
- `policy_json_keys_snapshot` and the launcher's `PolicyResponseCompatTest` pin `time_policy.group_answers[].{group_id,
  request_id, answer, by, at_ms, lift_id, minutes}`.
- An answer changes the policy body, so the ETag/304 path (`policy_etag`) needs nothing new.

## 6. The contract (`contracts/core/time_request.json`, one commit with both sides)

New rows:
- `request_group`: `{"id": "fedcba…", "asked_at_ms": …, "group_id": 3}`;
- `answers` gains `{"accepted": false, "reason": "gone"}`, and `the_contract_answers` adds
  `TimeRequestAnswer::GONE` to the handler's encodings it compares byte for byte;
- `policy_group_yes`, `policy_group_no`: `time_policy` with `group_answers` and the group lift. They are written by
  hand and compared with what the server serves from seeded rows by `the_contract_policies` (`assert_served`), as the
  existing `policy_*` rows are. (Design 100 §14.5 named a `TIME_REQUEST_CONTRACT_WRITE` switch; it was never built,
  and this design doesn't add one.)
- `group_states`: rows `{group, phone_locked, record, count, policy, day, now_ms} -> {state, note, ask}`, run by the
  launcher's new `GroupAskTest` through `groupState`, `askNote` and `groupAsk`. They cover:
  - Idle used up -> Button;
  - Pending, Waiting;
  - a yes -> "Given" + ASK_AGAIN once used up again;
  - a no;
  - the shared cap (two screen-time requests + one group -> CAPPED);
  - a cap reached by screen-time asks, with a screen-time answer and a screen-time gift in the policy -> the group's
    note is `none` (QA M1);
  - two PENDING group records of today and one accepted screen-time request -> the screen time's `can_ask` is false
    (`pendingElsewhere`, QA L2);
  - not today / can't count / lifted / phone locked -> none;
  - a group gone -> none;
  - a screen-time answer that never closes a group record, and the other way round.

The existing rows are unchanged: a screen-time body has no `group_id`, and `answer` is screen time only. The
`contracts/README.md` row for `core/time_request.json` gains "153" in its design column. Its readers are the same
(`tests::time_request`, `TimeRequestsTest`, plus `GroupAskTest`).

## 7. Words (nb / en; CLAUDE.md "Words in the UI")

| Where | nb | en | Key |
|---|---|---|---|
| Kid's sheet, button | Be om mer tid | Ask for more time | `anchor_ask_more_time` (exists) |
| Kid's sheet, notes | Spurt kl. 14:02 · venter på svar / · sender … / · sendes når telefonen er på nett | Asked at 14:02 · waiting for an answer / · sending… / · sends when the phone is online | `ask_note_*` (exist) |
| Kid's sheet, answers | Mamma ga deg 15 min · Pappa svarte nei kl. 14:10 · Du fikk 15 min mer · Svaret ble nei kl. 14:10 | Mamma gave you 15 min · Pappa said no at 14:10 · You got 15 min more · The answer was no at 14:10 | `ask_note_given*`, `ask_note_no*` (exist) |
| Kid's sheet, again / cap | Spør igjen · Du har spurt tre ganger i dag. | Ask again · You've asked three times today. | `lock_ask_again`, `lock_ask_capped` (exist) |
| PWA card title | {name} ber om mer tid til {group} | {name} asks for more time for {group} | `device.summary.ask.group_title` (new) |
| PWA card label (aria) | Forespørsel om mer tid til {group} | Request for more time for {group} | `device.summary.ask.group_label` (new) |
| PWA card sub-line | 14:02 | 14:02 | the event's clock (exists) |
| PWA card (i), phone locked | Telefonen er låst nå. Minuttene gjelder bare i dag. | The phone is locked now. The minutes are for today only. | `device.summary.ask.group_locked` (new) |
| PWA buttons | +15 min · +30 min · +1 t · Nei | +15 min · +30 min · +1 h · No | `device.summary.ask.*` (exist) |
| Inbox / Activity title | {name} ber om mer tid til {group} | {name} asks for more time for {group} | `events.extra_time_request.group.inbox.title` (new) |
| Push title | {name}: ber om mer tid til {group} | {name}: asks for more time for {group} | `events.extra_time_request.group.push.title` (new) |
| Answer suffix | · Mamma ga 15 min · Pappa svarte nei | · Mamma gave 15 min · Pappa said no | exist |
| Flashes | Lagt til · Du svarte nei. {name} ser det på telefonen. · Forespørselen er ikke åpen lenger. | (as today) | exist |

Checked against the rule:
- The kid's phone gets **no new words**. The sheet's ask is the time-rule screen's own block, so the kid learns
  one way to ask. "Be om mer tid" needs no group name on a sheet whose heading is the group's name.
- The card's title says the group once and its sub-line is the clock alone ("Brukt opp" would repeat what the ask
  means). Its (i) shows only when what the buttons do differs from what they suggest: the phone is locked, so the
  minutes may go unused (QA M3). It sits behind the (i) with no label, as the screen-time card's `pauses` line does.
- No state line, footer or orange line is added. A request is not a warning.
- Five new server keys, in `en.json` and `nb.json` alike. The `i18n::tests` (keys and parameters equal) and
  `nb_pages_have_no_english` (with a group request seeded in `seeded_family`) cover them.

## 8. Tests (lean)

**Server** (`src/tests/time_request.rs`, unless named otherwise):
1. The intake with `group_id` stores the event with `group_id`/`group` and `state` `group`, and the push target
   `#ask-g{gid}`. Another phone's group, a deleted one or `-1` gives `gone`, with nothing stored.
2. The cap is shared: two screen-time requests + one group request, then a fourth of either is `capped`.
3. The supersede is per target. A group request leaves the screen-time request open, and the other way round. A
   second request of the same group supersedes the first.
4. Cards: the screen-time card `#ask` and a group card `#ask-g{gid}` show together, in that order. The group card has
   the group's title and the clock alone, and no (i). A screen-time card is never hidden by a later group request.
5. A group answer "+15 min" writes one `group` lift (group id and name) and the answer row with that lift's id in one
   transaction, then the flash `extra` (`assert_lands` on `#quick`), the security line worded as a group lift, and
   `command_notify`. "Nei" writes `no`, `time_request_no` and the flash. **D4's "never"** (QA L3): with a fresh report
   saying bedtime, and again with one saying `SCREEN_TIME`, the group answer's only lift is `target='group'`.
5b. Answering the **lower** card: with the screen-time card `#ask` above a group card, the group card's post lands on
   `#quick` (`assert_lands`, as `time_answer.rs` redirects), and the screen-time card is still there after the
   reload, with its request open.
5c. The locked (i) (QA M3): a fresh report with `BEDTIME`, and one with `SCREEN_TIME`, gives the group card its
   `data-ask-locked` line; an open phone's report, or a stale one, gives none.
6. Two parents answer a group card at once: one lift, and the other gets "already answered".
7. Quick actions' group lift for G answers G's open request, but not H's and not the screen-time one. A budget lift
   doesn't answer a group request.
8. `delete_group` supersedes the group's open request (`app_groups` tests). A stale card's post then gives
   `request_gone` with nothing written. A save that sets today to `0`, and one to no limit, closes it the same way; a
   save that raises today's limit leaves it open. A renamed group's card shows the new name.
9. The policy: `answer` ignores group requests, and `group_answers` holds the newest per group of the phone's day,
   with yesterday's left out. Plus the contract rows (§6) and `policy_json_keys_snapshot`.
10. Activity, the inbox and the push word a group request ("… ber om mer tid til Spill · Mamma ga 15 min") in nb and
    en (`parent_events` unit tests).
11. `pages_restore_scroll_after_auto_save` and `check_forms` pass with two cards (the existing scans, plus a seeded
    group request).

**Launcher** (JVM):
- `GroupAskTest` runs the contract's `group_states` rows and `groupAskStep`'s gates.
- `TimeRequestsTest`:
  - decodes `request_group`, `policy_group_*` and `group_answers`;
  - checks `uploadStep` `DROP` for a gone group, the prune of another day's or a gone group's records, and no prune
    with a `null` policy (QA L7);
  - checks that a `capped` on a group request caps the screen-time ask;
  - **the upload loop** (QA M2): no screen-time record and one PENDING group record -> one POST with its `group_id`;
    a screen-time record that answers `RETRY` -> the PENDING group record is still sent. It runs over a fake `MdmApi`
    (`sendTimeRequest`), as a JVM test.
- `PolicyResponseCompatTest` gets the new keys.
- The `AskBlock` binder is pure enough for one Robolectric-free test of its text choice per `LockAsk`.

## 9. Emulator rows (a new §6 section in `docs/testing/emulator.md` at build time)

Android 16 is `jelly36`, for the eye (screenshots at 36 px bar). Android 14 is the 14 image. The 17 images don't run
here, so 17 is unchecked, as for design 139.

The gate runs on the owner's explicit OK for that round, and in the evening only after 23:00 CET. The gate agent
shuts the emulators at once after its last row.

Setup: a group "Spill" (one test app), limit 1 min today, a screen-time limit high enough, usage access on, the
phone enrolled to the dev server, the PWA by script.

| Row | Steps | Expect | 16 | 14 |
|---|---|---|---|---|
| G1 | Use up Spill, tap its dimmed tile | The sheet: "Spill", "Brukt opp i dag", "Be om mer tid" | x | x |
| G2 | Tap "Be om mer tid" | "Spurt kl. … · sender …", then "· venter på svar" live in the open sheet. The PWA summary shows the card `#ask-g…` "… ber om mer tid til Spill", "hh:mm", and a push opens it | x | x |
| G3 | Parent "+15 min" | Within one sync: the tile undims, the open sheet's line is "{name} ga deg 15 min" with no button, and the app opens and counts. When used up again, the sheet shows the note + "Spør igjen" | x | x |
| G4 | Ask again, parent "Nei" | "{name} svarte nei kl. …" + "Spør igjen"; the PWA flash "Du svarte nei. …" | x | |
| G5 | Group request waiting; then screen time runs out | The time-rule screen shows "Be om mer tid" (not the group's note). Asking gives two cards. Answering screen time leaves the Spill card | x | x |
| G6 | Third request of the day (any mix), then the sheet | "Du har spurt tre ganger i dag.", no button; the time-rule screen is capped too | x | |
| G7 | A same-day rule locks while a Spill request is open (Quick actions › Regler, a rule turned on now for 10 min, design 93); the parent gives +15 on its card | The card's (i) says "Telefonen er låst nå. …"; the phone stays on the time-rule screen with no Spill row; when the rule ends, Spill opens with 15 min. (Not bedtime: its minutes would be lost at midnight, Q3.) | x | x |
| G8 | Data and Wi-Fi off, ask | After 15 s "· sendes når telefonen er på nett"; back online it is sent, the card shows, and there is no push if over 30 min old | x | |
| G9 | Quick actions › Skjermtid › Hva: Spill › +15 with a Spill request open | The card is gone; the sheet says "{name} ga deg 15 min" | x | |
| G10 | Delete Spill with a request open | The card is gone; the tile is a plain app again; the next sync drops the record (logcat `TimeRequests`) | x | |
| G11 | Spill set to 0 today ("Ikke i dag"); usage access off ("Kan ikke telle nå") | The sheet has no ask block | x | x |
| G12 | TalkBack on the sheet | "Be om mer tid, knapp"; the note read out after the tap without moving focus | x | |
| G13 | Lys and Mørk on the kid's phone | The pill and the "Spør igjen" ring read on both sheet grounds (screenshots) | x | |
| G14 | Sheet open on "Brukt opp i dag"; the parent raises today's limit in the group editor | The open sheet closes itself (no answer of its own) and the tile undims; the card stays (the request is open) | x | |
| G15 | Sheet open; the parent sets today to 0 | The sheet re-renders to "Ikke i dag" with no block; the card is gone | x | |

## 10. Android 14-17

No new API. The sheet is a `Dialog` already in use (`KidSheetDialog`). The request path, prefs and alarms are
design 100's. The group's suspend and the dim state are design 139's. No platform behaviour differs between 14 and
17 for what changes here; the gate still runs on 14 and 16 (§9). Nothing was probed for this design: it reads
behaviour already gated in design 100 (§11) and design 139 (§6cd-§6cg).

## 11. Steps and size

1. **Server + contract + launcher DTOs in one commit** (the API rule):
   - the intake;
   - `time_answers` per target;
   - the answer branch;
   - `insert_group_lift` (with the lift id), `lift_line`'s group branch, Quick actions' answer;
   - `delete_group`'s and `save_group`'s close;
   - the cards;
   - `group_answers`;
   - the five strings;
   - the server tests;
   - `time_request.json`'s rows;
   - the launcher's `TimeRequestBody.groupId`, `TimePolicy.groupAnswers`, `PolicyGroupAnswer`/`TimeAnswer.groupId`
     and `PolicyResponseCompatTest`.

   Server S+.
2. **The launcher**:
   - the group records and upload;
   - `GroupAsk.kt`;
   - `askGroupNow`;
   - `AskBlock` extracted;
   - the sheet's block and listener;
   - the `AnchorNotice` key;
   - `GroupAskTest`.

   Launcher S+.
3. Code QA, fixes, then the gate (§9). The server is released first, and **the launcher RC names it**: the server's
   Cargo version is bumped in step 1, so `scripts/min-server.sh` writes it into `assets/vibb/min_server` for the
   launcher build, and the server tag goes on the same commit as, or after, the launcher tag (design 140; D8). Docs:
   - `docs/notes/server/notifications.md` "Requests for more time" and `device-api.md` (the body's `group_id`, `gone`);
   - `docs/notes/launcher/time-rules.md`;
   - the contracts README row.

## 12. Not chosen

- **Asking from the shade or the Mer tid disc for a group:** it needs a chooser and more words on the kid's phone
  (D2).
- **The group's state at the ask on the card ("Brukt opp", minutes used):** the sheet asks only when used up, so it
  would say what the card's existence already says. The parent's Device › Time Rules row has today's minutes.
- **A per-request answer list in place of `answer`** (`answers[]` for every target): cleaner on paper, but it
  rewrites design 100's tested screen-time path and its contract rows. D8 keeps `answer` and adds `group_answers`
  beside it.
- **A migration with a `target`/`group_id` column on the answers:** the params already carry the target, a day has at
  most three rows, and no query needs an index.

## 13. Revision 2 (the design QA of dcead55c6)

Each finding was checked against `main` 028f128ed before it was taken. All are taken.

| QA | What changed |
|---|---|
| M1 | Confirmed: `askNote`'s `Capped` branch reads `policy?.answer` and its `Idle` branch calls `givenLift(policy)`; `noteChangeMs` does the same. §4.1/§4.2: `AskSource` (`Screen` or `Group(id)`) names the answer and the lift filter for `requestState`, `askNote`, `givenLift`, `liftBy` and `noteChangeMs`. §6 has the contract row (a cap reached by screen-time asks gives the group's note `none`). |
| M2 | Confirmed: `upload()` returns at once without a PENDING screen-time record, and on each step. §4.1: `uploadOne` per record and a loop with no early return; `uploadStep` takes the source and the gone-group `DROP` (§4.4 no longer says it is reused unchanged). §8: the upload test (no screen-time record + one PENDING group record -> sent; a `RETRY` doesn't stop the loop). |
| M3 | Confirmed: `applyGroupLifts` adds a lift to the ledger's day when first seen. Q3's sentence is corrected (the minutes count only if the phone opens again the same day), D4 says so, §5.5 gives the group card a quiet (i) while the fresh report says locked (`TimeAsk::of` -> `Rule`/`UsedUp`), §7 has its words, §8 test 5c, and G7 uses a rule turned on now instead of bedtime. |
| M4 | Confirmed: `AnchorNotice`'s key holds request states only. §4.3: the sheet also listens to `TimeRulesRuntime.addLockListener`, whose snapshot carries `groups` and which fires at every `recheck` (every accepted policy, the pause, boundaries). Rows G14, G15. |
| L1 | Confirmed: `record_group_lift`'s insert has no `RETURNING`. §5.3: `insert_group_lift` returns `(lift id, name)`. |
| L2 | §4.1: `canAskAgain` counts today's PENDING records of the other targets (`pendingElsewhere`); §6 row. |
| L3 | §5.2, §5.3, D4: `Standing::Open` carries the SQL's `Target`; the answer branches on it. §8 test 5 asserts the only lift is `group` under a bedtime and a `SCREEN_TIME` report. |
| L4 | D8 and §11: the launcher RC requires the 153 server through `min_server` (design 140). |
| L5 | §5.5: the card's title uses the group's current name; the params' name is for Activity, the inbox and the push. |
| L6 | §5.2: `open_group_requests` joins `app_groups`; `close_group_request` takes no `day_start`. |
| L7 | §4.1: the prune runs only with a non-null policy; §8 test. |
| L8 | Picked: the save closes the request (D6, §5.4) when today becomes 0 or no limit; the (i) stays for the lock only. `standing` gives `Gone` for a `superseded` request with no newer open one of its target, so the stale card's flash is "Forespørselen er ikke åpen lenger.", not "har spurt på nytt". |
| Nits | 0186, not 0185. No CSS change (the cards' margins collapse to 22 px). No `TIME_REQUEST_CONTRACT_WRITE` (never built): the rows are compared by `the_contract_policies`, and `TimeRequestAnswer::GONE` joins `the_contract_answers`. `titled_group` fits both names under `TITLE_MAX`. `lift_line` gets a `group` branch. §9 no longer names today's emulator window. `askGroupNow` doesn't call `TimeRuleAlarm.schedule`. Q1 says at most three cards are open at once. |

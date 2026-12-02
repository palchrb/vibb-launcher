# Design 156: Login mode on request

Status: design note, revision 1, 2026-12-02, branch `design-156-login-mode`. Docs only: no code, no build, no emulator.
It replaces design 155 (shelved by the owner 2026-12-02: "jeg liker ikke 155 egentlig"; logins are needed "nesten
aldri"). It builds on design 119 (the link gate, the login window), 119b (the Custom Tabs stub, revisions 3-4) and
153 (the kid's ask: records, `AskSource`, the ask block, the cards, the shared cap). The owner's idea (2026-12-02,
approved for design): the kid asks "Be om innlogging", the parent says yes for a time, and the phone opens a login
window for that time - Chrome out under today's login lockdown, Vibb One keeping the browser role and the gate.

Marks: **[code]** this repo at 313d8f6f4; **[meas]** a measurement in the repo (design 119's gate, 119b's E0 in
`docs/testing/emulator.md` §6ct, the owner's Jelly logs in PLAN and design 155 §1); **[docs]** developer.android.com;
**[aosp]** AOSP from memory, not re-read; **[assumed]** not checked. Each [assumed] that matters has a row in §11.

## 0. In plain words

- **What the kid does.** When an app (Vipps, say) says it finds no browser, the kid opens Innstillinger and taps
  "Be om innlogging" on the "Nettleser" card. A link Vibb stops offers the same button on its note.
- **What the parent does.** A card on the phone's page: "Emma ber om innlogging" with "10 min · 30 min · Nei". The
  parent can also open it without being asked, on the phone's Innlogging page.
- **What the phone does.** For those minutes Chrome is out, but it still loads only the login sites the parent listed
  (as today's login window). Every other link still gets Vibb's calm note. When the time is up, Chrome is hidden again
  and its tabs end.
- **When the kid sees the button.** Only when a yes could change something: the login role is on and Chrome is hidden.
  With Chrome ticked as an app, in a pause, with the role off, or while a window is open: no button.
- **What it is not.** No marked apps, no watch of which app is in front, no new setup step (155's machinery is
  gone). One timed record beside today's link window, opened only by the parent's yes in the policy.
- **What we must test first, today, with no build (§10 step 1).** Whether Vipps + BankID log in with Chrome visible
  under the lockdown, from a cold and from a warm Vipps. A link window on the current RC gives that state.
- **Size.** Launcher S+, server S+ (M- in all), one migration, three contract files, emulator rows on 14 and 16.

## 1. What we know

- **Today [code].** Chrome (the login role's) is hidden outside a login window. A window opens only for a link to a
  listed login site, through Vibb's own tab (the gate as its anchor), for at most 5 minutes, and ends early on the tab
  left, ✕, the screen lock. During a window the stub is off (119b rev 3), so an app's own next tab finds Chrome and is
  its own client.
- **Vipps [meas].** Works with Chrome ticked and in a pause (Chrome visible, the stub off, Vibb One still the
  browser-role holder). Under the role with Chrome hidden it says "no browser" before sending any link; the stub
  doesn't change that on the Jelly (J1, Android 16). Untested: Chrome visible **with** the lockdown on (§10 step 1).
- **E0 [meas].** With the app as its tab's client, Chrome hands an https App Link back to the app even after a
  script redirect. That is the state a login mode gives every app (the stub off, Chrome found by the app itself).
- **Warm caches [meas, 155 §9 F2: open].** A Vipps process started while Chrome was hidden may keep "no browser" for
  its life. The kid's usual path (Vipps fails, then the kid asks) makes this the common case, not the edge (D11).
- **Unhide at boot [meas, 119 gate finding 1].** An unclean reboot within ~10 s of an unhide crashed `system_server`
  (a boot loop on 14's first image, one crash on 16).
- **An unhide is a package add [code].** `onPackageAdded` reloads the app list, runs `WindowRelock.onPackageInstalled`
  and `AppEnforcer.enforceOnNewPackage` (`chromeAppeared`, which keeps Chrome out while a window counts open) and may ask
  for a sync. Today's link window already pays this.
- **The stub's switch changes Vibb One's package hash [meas, 119b E6].** The gate still qualifies, so
  `ROLE_BROWSER` stays Vibb One's while Chrome is visible.

## 2. Decisions

- **D1 - The mode is a second record in `LoginWindow`** (155 QA M1's rule, reused). `KEY_RECORD` stays the link
  window's; `KEY_MODE` is the mode's: `{grant, openedElapsed, openedMs, endsElapsed, boot, process}`. "Open"
  (`openLocked`, so `isOpen`, `underLock`, `chromeStep`, `chromeAppeared`, `stubAfterWindow`, the plan's
  `loginWindowOpen`) is either record. **Each end hides Chrome only when the other record isn't open**; the stub comes
  back only then. The link record keeps its anchor, graces, screen watch and 5 minutes, unchanged.
- **D2 - Only the policy opens it.** The policy's `login_browser.mode` carries the parent's grant `{grant, minutes,
  until_ms}`. The phone opens a grant whose id isn't its spent id, while it is allowed (D6). Nothing on the phone - no
  tap, no PIN, no intent - opens a mode. The spent id is written (`commit()`) **before** the unhide, so a crash or a
  reboot never opens the same grant twice.
- **D3 - Its time is one instant on the elapsed clock.** At the opening: `endsElapsed = now + min(minutes, until_ms -
  TrustedClock.nowMs())`, and never more than `LOGIN_MODE_MAX_MS` (60 min, a belt over the server's 10/30). With no
  trusted time the minutes alone. A late delivery gets what is left; a grant past `until_ms` opens nothing.
- **D4 - Its ends** (§5's table): the time (`timeout`), the parent's Avslutt or a newer policy without it
  (`revoked`), the apply's rules (`rule`), a tightening (`tightened`), another boot or process (`stale`). **Not** the
  screen lock and **not** a kid's "Ferdig" (Q3): behind a secure keyguard nothing reaches Chrome, a BankID login that
  waits for an SMS or another app survives a screen timeout, and inside the lockdown the minutes left add nothing
  beyond the listed sites. Fewer ends, fewer paths.
- **D5 - The ask is design 153's machinery, a third source.** `AskSource.Login` beside `Screen` and `Group(id)`; one
  record `login_record_v1`; the same route `POST /api/devices/time-request`, the same upload loop, the same ask block
  (`ui/AskBlock.kt`), the same notes, the same shared count and cap (Q4). On the server its own event kind
  `login_request` (so no screen-time or group query can ever read it as theirs), `Target::Login` in `time_answers.rs`,
  a card `section#ask-login` among `ask_cards`, and `time_policy.login_answer`.
- **D6 - Offered only when a yes could open Chrome** (pure `loginAskOffered`): the role `On` and ready
  (`BrowserConfig.roleReady`), the gate on, Vibb One holding `ROLE_BROWSER`, no pause or override, no time-rule lock,
  not Play's update window, no window or mode open, enrolled. Chrome ticked (the role is `null` then), the role off,
  `failed` or `absent`, a pause: no card, no button. The same conditions, read under the lock, gate the opening
  (`windowStillAllowed` plus `roleHeld`).
- **D7 - Two ways in for the kid** (§3): Kid Settings' "Nettleser" card, and a button on the gate's note.
- **D8 - Two ways in for the parent** (§4): the ask card, and "Åpne nå" on Device › Innlogging. Both write one grant;
  one live grant a phone (a new one ends the old; the phone extends its record to the new grant's time).
- **D9 - A grant waits while the phone can't use it.** Under a time rule, in a pause, before the role is ready: the
  phone doesn't open it; if that ends before `until_ms`, it opens then. A mode open when a lock or a pause starts ends
  `rule`, and its grant is spent.
- **D10 - No usage access, no marked apps, no front watch, no new setup step.** The mode doesn't care which app uses it.
- **D11 - The warm cache is decided by §10 step 1**, before the build: if a warm Vipps logs in once Chrome is out,
  nothing more; if only a cold one does, the open card says one more line (§3) and the parent's step-1 notes say why.
  Vibb One can't restart another app cleanly (§9).
- **D12 - No compatibility code.** The server ships first; the launcher RC names it in `assets/vibb/min_server`
  (design 140). An older server would store a login ask as a screen-time ask.

## 3. The kid

**Kid Settings' "Nettleser" card** (`ui/kidsettings/`, its own card at the end, outside the quick-control mask). Pure
`loginCard(offered, modeEndsMs, state, note) -> LoginCard?`:

| State | The card |
|---|---|
| Not offered and nothing open, asked or answered today | no card |
| Offered, Idle | "Nettleser", the accent pill "Be om innlogging" |
| Pending (sending, waiting, offline) | the note line: "Spurt kl. 14:02 · venter på svar" (153's `ask_note_*`) |
| Mode open | "Åpen til 14:12" (and D11's line only if step 1 needs it) |
| Answered yes, the mode over | "Mamma ga deg 10 min", then "Spør igjen" while offered |
| Answered no | "Pappa svarte nei kl. 14:10", then "Spør igjen" |
| Capped | the note when there is one, then "Du har spurt tre ganger i dag." |

- The tap is `TimeAsk.askLoginNow(context, host = null)`: a fresh snapshot, `loginAskStep` (153's `askStep` shape
  with D6's `offered`), a PENDING record, the listeners told, a sync. The card re-renders from the record and from
  `LoginWindow`'s mode listener (opened, ended), as 153's sheet follows its two listeners.
- Kid Settings checks the time rule on resume, as today; under a lock the card is never reached.

**The gate's note** (`LinkGateActivity.note()`): while `loginAskOffered` and the login source's step is ASK, the note
gets a second button "Be om innlogging" beside OK. Its tap asks with the link's host (`refusedHostOf`: a host,
never a path), the message becomes the note line ("Spurt kl. 14:02 · sender …"), the button goes, OK closes. Never on
Meldinger's note (`fromMessages`: a chat link isn't a login). The pending state and the answer live on the card.

**Words** (nb / en; CLAUDE.md "Words in the UI"; the phone gets four new strings, three of them two words):

| Where | nb | en | Key |
|---|---|---|---|
| Card heading | Nettleser | Browser | `kid_login_title` (new) |
| Pill, the note's button | Be om innlogging | Ask to log in | `kid_login_ask` (new) |
| Open | Åpen til 14:12 | Open until 14:12 | `kid_login_open` (new) |
| Only if step 1 shows a warm cache | Lukk appen og åpne den igjen. | Close the app and open it again. | `kid_login_reopen` (new, maybe) |
| Notes, again, cap | as 153 | as 153 | `ask_note_*`, `lock_ask_again`, `lock_ask_capped` (exist) |

Checked: the heading names what the app said is missing; the pill is the owner's own words; the open state is the
state; no sub-line explains anything; nothing tells the kid a parent can open it.

**What shows when Chrome is already available: nothing.** No card, no note button.

## 4. The parent

**The ask card** (`ask_cards`, after the screen-time card and the group cards):
- `section id="ask-login" class="ask-card"`, the title "{phone} ber om innlogging", the sub-line the clock, with the
  host when the ask came from a note ("14:02 · vipps.no"), and "· ikke på listen" when no listed site takes that host
  (the matching "Stoppet nylig" already uses, `handlers::logins`): a quiet value, since a yes loads nothing there.
- Buttons "10 min · 30 min · Nei", posting to the existing `/devices/{id}/time-request/answer#ask-login`.
- A quiet (i) only while the phone's fresh report says it is locked (153's `locked`): "Telefonen er låst nå." (D9).
- Shown only while the login role is on (`logins::browser_policy` would be `Some`); otherwise no card, and a stale
  card's post gets "Forespørselen er ikke åpen lenger." (153's `Gone`).
- Push, inbox and Activity: the new kind's words; its Notify Me switch "Ber om innlogging", on by default.

**"Åpne nå" on Device › Innlogging** (`#logins-apps`, a row `#logins-mode` under the phone's state, only while that
state is Klar):

| Grant | The row |
|---|---|
| none live | "Åpne nå" with "10 min" and "30 min" |
| live, the phone's report shows it open | "Åpen til 14:12" and "Avslutt" |
| live, not yet open | "Venter på telefonen" (exists) and "Avslutt" |
| live, the report shows it ended | as none |

Every save is a `303` to `#logins-mode` (no jump). "Åpne nå" also answers an open login ask `yes` (153 D5's rule:
the grant answers the ask). Not on Quick actions (Q7): the button lives where the thing lives.

**Durations**: 10 and 30 minutes (Q2), checked by the server; anything else is a 400.
**Asks a day**: three in all, shared with time asks (Q4). **During a time rule**: allowed; the phone opens it when the
lock ends, within its time (D9, Q8).

**Words** (`en.json`/`nb.json`, `i18n::tests`, `nb_pages_have_no_english` with a login ask seeded):

| Where | nb | en |
|---|---|---|
| Card title | {name} ber om innlogging | {name} asks to log in |
| Card label (aria) | Forespørsel om innlogging | Request to log in |
| Sub-line, unlisted | 14:02 · example.com · ikke på listen | 14:02 · example.com · not listed |
| Buttons | 10 min · 30 min · Nei | 10 min · 30 min · No |
| (i), locked | Telefonen er låst nå. | The phone is locked now. |
| Row label, buttons | Åpne nå · 10 min · 30 min | Open now · 10 min · 30 min |
| Row state, end | Åpen til 14:12 · Avslutt | Open until 14:12 · End |
| Inbox, Activity / push | {name} ber om innlogging / {name}: ber om innlogging | {name} asks to log in / {name}: asks to log in |
| Notify Me switch | Ber om innlogging | Asks to log in |
| Flash | Åpnet. | Opened. |
| Security log | Innlogging åpnet i {minutes} min · Innlogging avsluttet | Login opened for {minutes} min · Login ended |

## 5. The phone: the mode's life

**Open** (`LoginWindow.syncMode(context, grant, allowed)`, in `AppEnforcer.applyHeld` right after `duringApply`, so
the plan's `loginWindowOpen` reads it; pure `loginModeStep`, `login_rules.json`'s new `mode` rows). Under the lock:
- no mode record, a grant with `grant != spent`, `endsElapsed` in the future, `allowed` re-read under the lock: write
  the spent id, write the record, unhide Chrome, the stub off (`switchStub(false)`), the timer and an inexact
  elapsed alarm (`LoginWindowReceiver`, its own request code) at `endsElapsed`. A refused unhide removes the record
  (the grant stays spent: the parent sees "Venter på telefonen" until the time runs out, and can open again);
- a mode record and a grant with another id: the new grant's time from now, its id spent (an extension, no unhide);
- a mode record and no grant in an accepted policy: `revoked`.

**Ends:**

| End | When | `end` |
|---|---|---|
| The time | `endsElapsed` reached (the handler timer; the alarm wakes a dead process) | `timeout` |
| The parent | Avslutt, or an accepted policy without this grant (a newer grant extends instead) | `revoked` |
| The apply | `loginWindowRuleEnds` as today: a time rule, the role off or not ready, the gate off, Play's update window, a pause's or the override's start or end | `rule` |
| A tightening | `BrowserConfig`'s (a listed site removed) | `tightened` |
| Another boot or main process | at the process start and every apply | `stale` |

Closing is 119's: delete the record, hide Chrome unless the link record is open (hiding ends Chrome's tabs), the stub
back by `stubAfterWindow` unless the link record is open, `last_window` written, a sync asked.

**With the rest:**
- **Link windows.** A login link during the mode opens a link window as today (Vibb's tab, the anchor). Its end
  leaves Chrome out while the mode is open; the mode's end leaves it out while the link window is. A plain link gets
  Vibb's note, without the ask button (Chrome is out).
- **The stub** is off for the whole mode, phone-wide (`customTabsStubOn(..., windowOpen)` with either record).
- **Pause and override.** Their start ends the mode (`rule`): every app is out then and the lockdown is lifted. The
  pause's end has nothing of the mode's to restore.
- **Play's update window.** Ends it (`rule`); the screen is off then.
- **Reboot mid-mode.** At the start the record is `stale`: Chrome hidden, the grant spent, not reopened. The kid asks
  again. The spent id written before the unhide means even 119's boot crash can't loop on it.
- **Server unreachable.** Once open, the mode ends on its own clock. The kid's ask waits as 153's ("sendes når
  telefonen er på nett"). The parent's Avslutt lands at the next sync; the time bounds it anyway.
- **Home and the drawer.** Chrome is never listed (`loginRoleListable`), as today.
- **The report.** `login_browser.mode: {grant, opened_ms, ends_ms}` while open, else `null`; `last_window` gains
  `kind` (`link` | `mode`) and, for a mode, `grant`. No host.

## 6. The server

- **Migration** (the next free number at build time, 0191 today): `login_grants (id INTEGER PRIMARY KEY
  AUTOINCREMENT, device_id … ON DELETE CASCADE, minutes CHECK (minutes IN (10, 30)), given_at, until_at, request_id
  TEXT NULL, given_by … ON DELETE SET NULL, by_name, ended_at NULL)`, an index on `(device_id, id)`;
  `notification_prefs.push_login_request INTEGER NOT NULL DEFAULT 1`. Its retention joins the lifts' (the build reads `docs/notes/server/retention-and-crashes.md`).
- **`logins.rs`**: `live_grant(db, device)` (the newest with `ended_at IS NULL` and `until_at > now`), `give(tx,
  device, minutes, request_id, admin)` (ends a live grant, inserts, returns the id), `end_grant`. `browser_policy`
  adds `mode` from `live_grant`. `clean_browser` keeps `mode` (an id, two plausible instants) and `last_window.kind`/
  `grant`.
- **The intake** (`device_api::time_request`): `TimeRequestBody` gains `#[serde(default)] login: bool` and `host:
  Option<String>` (the report's host rule, else dropped). With `login`: `gone` while `browser_policy` is `None`; the
  cap's `COUNT(*)` counts `kind IN ('extra_time_request', 'login_request')` (Q4); the event
  `parent_events::login_request(device, phone, id, asked, host, push)` with target `/devices/{id}#ask-login`;
  `supersede` with `Target::Login`. `group_id` and `login` together: 400.
- **`time_answers.rs`**: `Target::Login` (its kind `login_request`; Screen and Group keep `extra_time_request`), so
  `open_request`, `standing`, `supersede` take the kind from the target. `policy_login_answer` as `policy_answer`,
  the minutes joined from `login_grants.request_id`. `Given::Grant { grant_id, minutes }` writes `yes` with no lift.
- **The answer** (`time_answer::answer`): `Standing::Open(open, Target::Login)`: minutes 10 or 30 -> `logins::give`
  then `write_answer`, in one transaction; "Nei" as today. After the commit: the security line, `command_notify`.
  `#ask-login`.
- **Device › Innlogging** (`handlers::logins::save`): `section=mode`, `action=open&minutes=10|30` (`give`, then the
  open login ask answered `yes` in the same transaction) or `action=end` (`end_grant`); `command_notify`; `303
  #logins-mode`. The view reads `live_grant` and the report's `mode`/`last_window` for §4's row.

**The policy** (`policy_json_keys_snapshot`, `PolicyResponseCompatTest`):

```json
"login_browser": {"package": "com.android.chrome", "hosts": ["vipps.no"],
                  "mode": {"grant": 12, "minutes": 10, "until_ms": 1796212320000}},
"time_policy": {"...": "as today", "login_answer": {"request_id": "…", "answer": "yes", "by": "Mamma",
                "at_ms": 1796211720000, "minutes": 10}}
```

`mode` is `null` with no live grant; `login_answer` is `null` with no answered login ask today. An answer or a grant
changes the body, so the ETag/304 path needs nothing.

**Contracts** (one commit with both sides; README rows gain "156"):
- `core/time_request.json`: `request_login`, `request_login_host`, the `gone` answer for a login ask with the role
  off, `policy_login_yes`/`policy_login_no` (served from seeded rows), `login_states` rows run by the launcher's
  `LoginAskTest` (offered or not per D6's inputs; Idle, Pending, open, yes over, no, the shared cap with screen-time
  asks, a screen-time answer never read as the login's and the other way round).
- `core/login_windows.json`: policy rows with `mode` (and `null`), report rows with `mode` and `last_window.kind`/
  `grant`, `clean` rows.
- The launcher's own `login_rules.json`: `mode` rows (open, spent, extend, revoked, each end, the elapsed instant from
  `until_ms` and the minutes, no trusted time), two-record rows (a link end inside a mode leaves Chrome out and the
  stub off, and the reverse), `stub` and `plans` rows with a mode open.

## 7. Security

- **The kid can't open it.** Only a grant in an accepted policy opens a mode, and only a signed-in parent writes one
  (the card's form and the Innlogging page's, both behind the session, TOTP/passkey and the app lock). The kid's ask
  writes a request, nothing more.
- **Replay.** The spent id (written before the unhide), `until_ms` against the trusted clock, the elapsed ceiling
  (the minutes, at most 60). A cached policy after a reboot carries a spent id. One live grant a phone; a new one ends
  the old.
- **Never wider than the lockdown.** The mode unhides only the role's Chrome, only while the role's bundle is written
  and read back (`roleReady`), Vibb One holds `ROLE_BROWSER` and no pause lifts the lockdown; a pause ends it. The
  sites are the parent's list and the fixed captcha paths. No bundle, filter, allowlist or role changes.
- **What it does open, for its minutes** (Q1's cost): Chrome found by any app that names it or scans for a Custom Tabs
  provider (the stub is off phone-wide), so an unlisted site there shows Chrome's blocked page rather than Vibb's
  note; full Chrome through a tab's "Open in Chrome browser" (listed sites only). Today's link window has the same
  reach for up to 5 minutes.
- **The host the phone sends** is cut by the report's host rule, stored as a parameter, rendered escaped.

## 8. Android 14-17

- `setApplicationHidden`, `setComponentEnabledSetting` and `ROLE_BROWSER` as in 119 and 119b, measured on 14 and 16;
  the mode adds no API. The role ignores the hidden state [meas 119 M1]; the stub's switch is 119b rev 3's [meas E6].
- **Finding 1** (High on 14's first image, Low on 16): one unhide per mode, which is "almost never". Accepted; the
  spent id stops a loop.
- **Package visibility (11+)**: an app needs `<queries>` to see Chrome; Vipps has it [meas].
- **Background starts** (tightened in 14, 15 and 17 [docs]): Vibb starts nothing for the app; the mode only changes
  what the app's own lookups find.
- **`killBackgroundProcesses`** kills only the caller's own processes from 14 on [docs, from memory]; a DO has no
  force-stop. So the warm cache is the kid's to clear (D11).
- **Android 17**: no image here; the rows run on 17 when one is at hand. Nothing 17-only.

## 9. Risks and residue

- **A warm "no browser"** (D11). If step 1 shows it, the kid's line says to close and reopen the app. Whether
  Recents can close it depends on the kiosk's Overview feature on that phone; Back to Home doesn't end a process.
  Restarting the app for the kid (a hide and unhide of it, which ends its processes) is **not** proposed: Vibb doesn't
  know which app, and a hidden package loses its alarms, jobs and notifications as a removed one does [aosp, assumed].
- **Chrome's blocked page and its hosts aren't reported** (the gate never sees them): a BankID helper host outside the
  list is found on Chrome's page or in a pause, as today.
- **The note's button invites asks for links that aren't logins** (a video link). The card shows the host and "ikke på
  listen"; the cap is shared (Q5).
- **The lockdown vs BankID**: untested until step 1.

## 10. Size and steps

- **Launcher, S+**: `KEY_MODE` and `syncMode` in `LoginWindow` (open, extend, ends, two-record hides, its timer),
  `loginModeStep`/`loginAskOffered`/`loginCard` (pure), `AskSource.Login` through 153's readers and the upload loop,
  Kid Settings' card, the note's button, the policy and report fields. ~350-450 lines plus tests [estimate].
- **Server, S+**: the migration, `logins.rs`'s grants, the intake's `login`, `Target::Login`, the card, the
  Innlogging row, the event kind and its switch, words. ~400 lines plus tests [estimate].
- **Steps:**
  1. **Today, the owner, no build.** List `vipps.no` and `bankid.no` (Device › Innlogging). In an allowed app other
     than Meldinger (Element X, a message to yourself), tap `https://vipps.no`: a link window opens with Vibb's tab
     (Chrome out, the stub off - the mode's state). Go Home; open Vipps; start BankID within the minute (with usage
     access, 144's front read keeps the window while Vipps's own tab is in front, up to the 5 minutes). Twice: **cold**
     (`adb shell am force-stop no.dnb.vipps` first) and **warm** (Vipps opened just before and showing "no browser").
     Logcat `LinkGate|LoginWindow|vipps|bankid|ActivityTaskManager: START`. Read: cold logs in - the design holds;
     warm fails - D11's line; cold fails at a blocked host - add it and retry; cold says "no browser" with Chrome out
     - Vipps checks something else, and the design stops here.
  2. The build, server and launcher in one branch (min_server).
  3. Code QA. 4. Emulator rows (with the owner's OK). 5. J1 on the Jelly.

## 11. Tests and rows

**JVM / server (lean):** §6's contract rows; `LoginBrowserTest` over the `mode` and two-record rows; `LoginAskTest`;
the server's intake (login, host cut, `gone` with the role off, the shared cap, supersede per target), the answer (a
grant, the answer row, `#ask-login`), the Innlogging page (open answers the ask, end, a second open ends the first, the
row's four states, `assert_lands`), the policy (`mode` live and not, `login_answer`), `policy_json_keys_snapshot`,
`PolicyResponseCompatTest`, `i18n::tests`, `nb_pages_have_no_english`.

**Emulator** (`compat34` and `jelly36`; 17 when an image is at hand; a new §6 section in `docs/testing/emulator.md`).
The role on, a test page listed; a probe app with `<queries>` for the Custom Tabs action, an https App Link forced
verified (as E0), and its own checks logged (`queryIntentServices` for the action, `getPackageInfo(chrome)`,
`resolveActivity` with `setPackage(chrome)`); the PWA by script.

| # | What | Expected |
|---|---|---|
| M1 | Kid Settings: the card; tap "Be om innlogging"; the PWA card; "10 min" | the card Pending, then "Åpen til …"; Chrome unhidden, `query-services` Chrome only (the stub off); `dumpsys role` Vibb One's |
| M2 | The probe's checks in the mode: cold, and warm (its process started while Chrome was hidden) | cold finds Chrome; warm: record (D11) |
| M3 | The probe's own tab to the listed page, a `setTimeout` redirect to its App Link | Chrome's tab, the probe as client; hands off |
| M4 | The probe's tab to `example.com`; a plain `VIEW` to `example.com` from the probe | Chrome's blocked page; Vibb's note with no ask button |
| M5 | Wait out the 10 minutes | `timeout`: Chrome hidden, its tasks gone, the stub on, `last_window` `kind: mode`; the card "Mamma ga deg 10 min" |
| M6 | "Åpne nå" 10 min, then Avslutt | open within a sync; `revoked` within a sync; the row back to "Åpne nå" |
| M7 | In the mode a listed link from the probe (a link window), ✕, wait out the close grace | the link window ends `closed`; Chrome stays out, the stub off; the mode ends by its own rule |
| M8 | In the mode: a rule turned on now; a pause start; a listed site removed; the main process killed | `rule`, `rule`, `tightened`, `stale`; not reopened after the restart (spent) |
| M9 | `adb reboot` (clean) 60 s into a mode | Chrome hidden at the start, not reopened; the PWA row back to "Åpne nå" once the report shows the end |
| M10 | Screen off with a PIN, unlock after a minute | the mode kept; Chrome's tab still there |
| M11 | An unlisted link in Element X: the note's button; the PWA card | "14:02 · example.com · ikke på listen"; with Chrome ticked, in a pause, or in a mode: no button, no card |
| M12 | "Åpne nå" under a rule turned on now; lift the rule within the time; again, past the time | opens at the lift; past `until_ms` nothing opens |
| M13 | Two screen-time asks, then a login ask; then a fourth of either | the login ask taken; then "Du har spurt tre ganger i dag." on both |
| M14 | `dumpsys role` through M1-M13 | `ROLE_BROWSER` Vibb One's |
| J1 | The owner's Jelly (Android 16): Vipps + BankID in a mode, cold and warm; logcat as step 1 | `START … pkg=com.android.chrome` from Vipps; the callback to Vipps; Chrome hidden at the end |

## 12. Owner questions

1. **Approve the login mode** (§2)? Cost: for the minutes it is open, an app that names Chrome or scans for a tab
   provider gets Chrome, and an unlisted site there shows Chrome's "blocked" page instead of Vibb's note; only the
   listed sites load. Recommendation: yes - it is a parent-timed version of today's link window.
2. **Durations: "10 min" and "30 min"** on the card and "Åpne nå"? Recommendation: yes (a BankID registration can
   take more than 10).
3. **Ends: the time, the parent's Avslutt, the rules; not the screen lock, not a kid's "Ferdig"; a reboot ends it for
   good.** Recommendation: yes (D4).
4. **Asks a day: three in all, shared with time asks?** Or three of its own. Recommendation: shared - no count
   changes, and "Åpne nå" is always there for the parent.
5. **The gate's note offers "Be om innlogging" on every stopped link** (not Meldinger's), with the host on the
   card? Recommendation: yes - it is the moment the kid needs it; the host and "ikke på listen" let the parent say no
   at a glance.
6. **Kid Settings' card named "Nettleser"** (the word the apps use), pill "Be om innlogging"? Or "Innlogging".
   No heads-up on the kid's phone when the parent says yes (calm; the card says "Åpen til …"). Recommendation: yes.
7. **"Åpne nå" only on Device › Innlogging**, not Quick actions? Recommendation: yes (where the thing lives).
8. **A grant waits while the phone is locked or paused**, opening when that ends within its time? Recommendation: yes.
9. **The warm cache**: decided by step 1 - if a warm Vipps fails, the kid's line "Lukk appen og åpne den igjen."; no
   restart of apps by Vibb. Agree?
10. **Run step 1 today** on the current RC (§10)? Recommendation: yes - it decides 9 and whether the design holds at
    all, before any code.
11. **One build** (the ask and "Åpne nå" together)? Recommendation: yes - the ask is 153's machinery, S.
12. **Emulator rows M1-M14** on 14 and 16 need your OK for a round, after the build.

## 13. Not chosen

- **Design 155's "Chrome follows the login app"**: shelved by the owner; this design keeps its two-record rule only.
- **Chrome always out under the lockdown** (PLAN's option kept in mind): every app's Chrome-by-name links show
  Chrome's blocked page every day. Kept in mind if logins get frequent.
- **The kid's own PIN-free opening, or a parent PIN on the phone**: the parent's yes is the gate; the pause already
  is the PIN path.
- **The mode as a longer link window** (one record): a link window's tab grace and anchor would end the mode, and a
  second link would keep the mode's ceiling. Two records, as 155 QA M1 found.
- **The login ask in the `extra_time_request` kind** (153's way for groups): every screen-time query would have to
  learn to skip it; its own kind keeps them untouched.
- **A heads-up to the kid at the yes**: Vibb's look is calm; the card and the parent's word are enough.

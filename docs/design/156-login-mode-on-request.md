# Design 156: Login mode on request

Status: design note, revision 3, 2026-12-04, approved by the owner and built on branch `build-156` (revision 1:
57ac1bb89, revision 2 on main at 66c98c9f2). Revision 2 took the design QA of rev 1 (0H 3M 5L 3 nits, all taken, and
three cuts; §12). Revision 3 takes the owner's answers of 2026-12-04 (§13): 10 minutes only, the login asks' own three
a day, no step 1 before the build, passkeys during the mode (D13), and a switch per phone that turns the kid's login
asks off (D14).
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
  "Be om innlogging" on the "Innlogging" card. That is the only place to ask.
- **What the parent does.** A card on the phone's page: "Telefon 1 ber om innlogging" with "10 min · Nei". The
  parent can also open it without being asked, on the phone's Innlogging page, and end it there. A switch there,
  "Forespørsler", turns the kid's asks off for that phone ("Åpne nå" still works).
- **What the phone does.** For those minutes Chrome is out, but it still loads only the login sites the parent listed
  (as today's login window). Every other link still gets Vibb's calm note. When the time is up, Chrome is hidden again
  and its tabs end.
- **When the kid sees the card.** Only when a yes could change something: the login role is on with at least one site
  listed, Chrome is hidden, and the parent hasn't turned asks off. With Chrome ticked as an app, in a pause, with the
  role off, with no sites or with asks off: no card.
- **Passkeys.** For the mode's minutes Play services may start in the kiosk, so Android's passkey sheet shows and a
  provider like Bitwarden answers; at the mode's end it is out again. The Play Store stays out.
- **What it is not.** No marked apps, no watch of which app is in front, no new setup step (155's machinery is
  gone). One timed record beside today's link window, opened only by the parent's yes in the policy.
- **No test before the build** (the owner, rev 3): whether Vipps + BankID log in with Chrome visible under the
  lockdown, cold and warm, is J1's on the Jelly after the build (§10).
- **Size.** Launcher S+, server S+ (M- in all), one migration, three contract files, emulator rows on 14 and 16.

## 1. What we know

- **Today [code].** Chrome (the login role's) is hidden outside a login window. A window opens only for a link to a
  listed login site, through Vibb's own tab (the gate as its anchor), for at most 5 minutes, and ends early on the tab
  left, ✕, the screen lock. During a window the stub is off (119b rev 3), so an app's own next tab finds Chrome and is
  its own client.
- **Vipps [meas].** Works with Chrome ticked and in a pause (Chrome visible, the stub off, Vibb One still the
  browser-role holder). Under the role with Chrome hidden it says "no browser" before sending any link, so Vibb's gate
  never sees it; the stub doesn't change that on the Jelly (J1, Android 16). Untested: Chrome visible **with** the
  lockdown on (J1, after the build).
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
- **Recents in the kiosk [code].** `DEFAULT_LOCK_TASK_FEATURES` (`handlers/devices.rs`) always carries
  `LOCK_FEATURE_OVERVIEW`; only the PIN lock's LOCKED state takes it away (`featuresWhileLocked`).
- **Passkeys in the kiosk [meas, `docs/testing/2026-11-20-passkeys-kiosk.md`].** With the kiosk's app block on, a
  passkey request starts Android's Credential Manager sheet in the caller's task, and an activity of a package off the
  lock-task list is swapped for `BlockedAppActivity`. On a phone with Google's config overlay (the `jelly36` Play image)
  the sheet is Play services' `CredentialChooserActivity`; on 14 and on the Jelly Star (no overlay) it is AOSP's
  `com.android.credentialmanager`, pinned since jelly-round-2 (`HelperKind.CREDENTIAL_SELECTOR`). Play services is never
  on the list today: `computeEnforcementPlan` takes `PLAY_CORE` out of the allowed apps and the helpers
  (`server/EnforcementPlan.kt:349` and `:353`). Measured (row 3b): with Play services pinned the sheet and Bitwarden
  come up and the page gets its passkey; pinned, any of its exported screens can start too (Google services, Family
  Link's setup, Google's Help WebView). The sheet's "another device" (a phone's passkey by QR) is Play services' on
  every phone.
- **153's records [code].** `TimeRequestRecord.source` is derived from `groupId` alone (`TimeRequests.kt:39`), and
  `TimeRequests.upload` returns at once unless screen time's record is PENDING or group records exist (`:476`). A third
  source needs both widened (D5).

## 2. Decisions

- **D1 - The mode is a second record in `LoginWindow`** (155 QA M1's rule, reused). `KEY_RECORD` stays the link
  window's; `KEY_MODE` is the mode's: `{grant, openedElapsed, openedMs, endsElapsed, boot, process}`. "Open"
  (`openLocked`, so `isOpen`, `underLock`, `chromeStep`, `chromeAppeared`, `stubAfterWindow`, the plan's
  `loginWindowOpen`) is either record. **Each end hides Chrome only when the other record isn't open**; the stub comes
  back only then. Each record has its own parts (§5): the link record keeps its anchors, graces, screen watch, tick,
  alarm and `last_window`, unchanged; the mode has its own tick, alarm and spent record.
- **D2 - Only the policy opens it.** The policy's `login_browser.mode` carries the parent's grant `{grant, minutes,
  until_ms}`. The phone opens a grant whose id isn't its spent id, while it is allowed (D9). Nothing on the phone - no
  tap, no PIN, no intent - opens a mode. The spent id is written (`commit()`) **before** the unhide, so a crash or a
  reboot never opens the same grant twice.
- **D3 - Its time is one instant on the elapsed clock.** At the opening: `endsElapsed = now + min(minutes, until_ms -
  TrustedClock.nowMs())`, and never more than `LOGIN_MODE_MAX_MS` (60 min, a belt over the server's 10). With no
  trusted time the minutes alone. A late delivery gets what is left; a grant past `until_ms` opens nothing.
- **D4 - Its ends** (§5's table): the time (`timeout`), the parent's Avslutt or a newer policy without it
  (`revoked`), the apply's rules (`rule`), a tightening (`tightened`), another boot or process (`stale`). **Not** the
  screen lock and **not** a kid's "Ferdig": behind a secure keyguard nothing reaches Chrome, a BankID login that waits
  for an SMS or another app survives a screen timeout, and inside the lockdown the minutes left add nothing beyond the
  listed sites. Fewer ends, fewer paths.
- **D5 - The ask is design 153's machinery, a third source.** `AskSource.Login` beside `Screen` and `Group(id)`, read
  through 153's readers (`requestState`'s answer, `askNote`, `givenLift` - none for a login -, `liftBy`,
  `noteChangeMs`). The record:
  - `TimeRequestRecord` gains `login: Boolean = false`, never encoded when false (so `record_v1` and the group records
    stay byte for byte); `source` reads it first: `if (login) AskSource.Login else groupId?.let(::Group) ?: Screen`;
  - kept under its own key `login_record_v1` (one record), read and written under 153's lock and `commit()`;
    `records()`, `recordOf` and `writeOf` gain the `Login` branch, so `stateOf`, `pendingElsewhere` and
    `uploadRequests`' write-back see it as the login's, never as screen time's;
  - `upload`'s early return widens to "no PENDING record of any source" (the login record included), so a login-only
    ask is sent; `uploadStep` DROPs a login record while `login_browser` is `null` or has no sites;
  - `TimeRequestBody` gains `login: Boolean = false`, not encoded when false;
  - `TimeRequestsTest` rows: a login record reads as `Login` in `stateOf` and `pendingElsewhere`; a login-only PENDING
    record is uploaded; the write-back lands in `login_record_v1`; a screen-time body is byte-identical to today's.
  On the server its own event kind `login_request` (so no screen-time or group query can ever read it as theirs),
  `Target::Login` in `time_answers.rs`, a card `section#ask-login` among `ask_cards`, and `time_policy.login_answer`.
  **Its own three a day** (the owner, Q2, rev 3): the server's cap counts `kind = 'login_request'` alone, and screen
  time's and the groups' cap keeps counting `extra_time_request` alone, as today. On the phone the login record has its
  own count (`login_count_v1`), and `pendingElsewhere` counts only the records of the same cap: a login ask never counts
  toward screen time's three, nor the reverse.
- **D6 - Offered only when a yes could open Chrome** (pure `loginAskOffered`): the role `On` and ready
  (`BrowserConfig.roleReady`) **with at least one site** (`loginHostsOf` not empty), the parent's asks on
  (`login_browser.asks`, D14), the gate on, Vibb One holding `ROLE_BROWSER`, no pause or override, no time-rule lock,
  not Play's update window, no window or mode open, enrolled. Chrome ticked (the role is `null` then), the role off,
  `failed` or `absent`, no sites, asks off, a pause: no card.
- **D7 - One way in for the kid**: Kid Settings' "Innlogging" card (§3). The gate's note gets nothing: a link it stops
  is never a listed site (a listed one opens a window), and an app like Vipps gives up before sending a link, so the
  note is never where a login is needed.
- **D8 - Two ways in for the parent** (§4): the ask card, and "Åpne nå" on Device › Innlogging. Both write one grant
  of 10 minutes (the owner, rev 3: "10 min burde holde for login"; no 30); one live grant a phone (a new one ends the old; the phone extends its record to the new grant's time).
- **D9 - `allowed` is the apply's level conditions, and a grant waits while they don't hold.** `allowed =
  !scheduleLocked && browser.ready && gateOn && !playState.updateWindow && !overrideActive && roleHeld` (the
  override flag covers the pause too), read on each apply - not `!ruleEnds`, which is an edge and would miss a grant
  waiting out a pause. So under a time rule, in a pause, before the role is ready, the phone doesn't open it; the first
  apply after that ends (the pause's end is one) opens it, if `until_ms` hasn't passed. A mode open when a lock or a
  pause starts ends `rule`, and its grant is spent.
- **D10 - No usage access, no marked apps, no front watch, no new setup step.** The mode doesn't care which app uses it.
- **D11 - The warm cache, decided without a measurement** (the owner, rev 3: no step 1): the build carries no
  `kid_login_reopen` line; the open card says only "Åpen til 14:12". Recents is on in the kiosk [code §1], so swiping
  the app away stays the kid's own way to restart it. J1 on the Jelly decides later whether a warm Vipps needs the
  line (§9). Vibb One can't restart another app cleanly (§9).
- **D12 - No compatibility code.** The server ships first; the launcher RC names it in `assets/vibb/min_server`
  (design 140). An older server would store a login ask as a screen-time ask.
- **D13 - Passkeys during the mode** (the owner, rev 3: "Passkeys: yes"). While the mode record is open (never for a
  link window alone), with the kiosk's app block on and no time-rule lock, the kiosk's lock-task list carries Play
  services (`com.google.android.gms`): `computeEnforcementPlan` gains `loginModeOpen`, and the kiosk list adds
  `PLAY_SERVICES` then (`server/EnforcementPlan.kt:354`, beside the install mode's and Aurora's pins). The lines that
  take `PLAY_CORE` out of the allowed apps and the helpers (`:349`, `:353`) are unchanged, so the pin is the mode's
  alone. Without the block bit nothing is added: the sheet then starts in the caller's task, which lock task allows
  (row 3c). The Play Store (`com.android.vending`) stays suspended and off the list; GSF too. **Back at every end**: an
  end inside the apply is read by the same apply's plan (the mode is synced before it); every other end (the time, the
  alarm, the screen-on step, a refused unhide) runs `AppEnforcer.applyCurrent` on the mode's worker once the record is
  gone and the window's lock released, so the list drops Play services at once, offline too. After a crash the DPM keeps
  its list until the process start's apply, which ends the mode `stale`. AOSP's sheet (`com.android.credentialmanager`,
  the Jelly's) stays pinned as today, mode or not (`HelperKind.CREDENTIAL_SELECTOR`).
- **D14 - The parent can turn the kid's login asks off** (the owner, rev 3: "det må være mulig å slå av login requests
  i pwa"). Device › Innlogging's "Forespørsler" switch, on by default. The policy carries it as `login_browser.asks`
  (a boolean; the server's column `device_policy.login_asks`, §6). Off: the phone offers no card (D6) and drops a
  PENDING login record unsent (`uploadStep`), the server's intake answers `gone` for a login ask, the PWA shows no ask
  card and a stale card's post gets 153's `Gone`. "Åpne nå" works with asks off: it is the parent's, not the kid's. A
  choice the parent made: no warning and no orange line anywhere (CLAUDE.md "Words in the UI").

## 3. The kid

**Kid Settings' "Innlogging" card** (`ui/kidsettings/`, its own card at the end, outside the quick-control mask). Pure
`loginCard(offered, modeEndsMs, state, note) -> LoginCard?`:

| State | The card |
|---|---|
| Not offered and nothing open, asked or answered today | no card |
| Offered, Idle | "Innlogging", the accent pill "Be om innlogging" |
| Pending (sending, waiting, offline) | the note line: "Spurt kl. 14:02 · venter på svar" (153's `ask_note_*`) |
| Mode open | "Åpen til 14:12" (no further line, D11) |
| Answered yes, the mode over | "Mamma ga deg 10 min", then "Spør igjen" while offered; after Avslutt the answer has no minutes, so the note is 153's for a yes without them (153 code QA L8) |
| Answered no | "Pappa svarte nei kl. 14:10", then "Spør igjen" |
| Capped | the note when there is one, then "Du har spurt tre ganger i dag." (the login asks' own three, D5) |

- The tap is `TimeAsk.askLoginNow(context)`: a fresh snapshot, `loginAskStep` (153's `askStep` shape with D6's
  `offered`), a PENDING record, the listeners told, a sync. The card re-renders from the record and from
  `LoginWindow`'s mode listener (opened, ended), as 153's sheet follows its two listeners.
- Kid Settings checks the time rule on resume, as today; under a lock the card is never reached.

**Words** (nb / en; CLAUDE.md "Words in the UI"; the phone gets three new strings):

| Where | nb | en | Key |
|---|---|---|---|
| Card heading | Innlogging | Log in | `kid_login_title` (new) |
| Pill | Be om innlogging | Ask to log in | `kid_login_ask` (new) |
| Open | Åpen til 14:12 | Open until 14:12 | `kid_login_open` (new) |
| Notes, again, cap | as 153 | as 153 | `ask_note_*`, `lock_ask_again`, `lock_ask_capped` (exist) |

Checked: the heading names what the kid asks for - a login, never a browser (the owner, rev 3: the word
"Nettleser"/"browser" is never shown to the kid in this feature); the pill is the owner's own words; the open state is
the state; no sub-line explains anything; nothing tells the kid a parent can open it. The card's look is held loosely
(the owner is reviewing mockups): its view code is one small binder (`ui/kidsettings/LoginCardView.kt`) over the pure
`loginCard`, so the layout can change without touching the logic.

**What shows when Chrome is already available: nothing.** No card.

## 4. The parent

Nothing in this section shows while the login role is off, Chrome is ticked, or the site list is empty (L4).

**The ask card** (`ask_cards`, after the screen-time card and the group cards):
- `section id="ask-login" class="ask-card"`, the title "{phone} ber om innlogging", the sub-line the clock ("14:02").
- Buttons "10 min · Nei", posting to the existing `/devices/{id}/time-request/answer#ask-login`. The anchor is
  the form action's only: the answer's `303` lands on `#quick` with the flash, as 153's (`time_answer.rs:181`), never
  at the top.
- No (i). Shown only while the role is on with sites and asks on (`logins::browser_policy` `Some` with hosts and
  `asks`); otherwise no card, and a stale card's post gets "Forespørselen er ikke åpen lenger." (153's `Gone`).
- Push, inbox and Activity: the new kind's words; its Notify Me switch "Ber om innlogging", on by default.

**"Åpne nå" on Device › Innlogging** (`#logins-apps`, a row `#logins-mode` under the phone's state, only while that
state is Klar). Two states, from the server's grant and the phone's spent record:

| | The row |
|---|---|
| no live grant, or the live grant's id is the phone's reported `mode_spent.grant` with `ended: true` | "Åpne nå" (one button: 10 minutes) |
| a live grant otherwise | "Åpen til 14:12" and "Avslutt" |

Every save is a `303` to `#logins-mode` (no jump). "Åpne nå" also answers an open login ask `yes` (153 D5's rule).
Not on Quick actions: the button lives where the thing lives.

**"Forespørsler" on Device › Innlogging** (D14; `#logins-asks`, a switch row under the mode's row, shown with it
while the role is on with sites, whatever the phone's state): on by default; auto-saves, `303` to `#logins-asks`. No
sub-line and no (i): the label says it, the switch is the state. Off is the parent's choice, so nothing turns orange.

**Durations**: 10 minutes only (the owner, rev 3), checked by the server: `minutes` other than 10 is a 400 (the
migration's `CHECK (minutes = 10)` is the belt). **Asks a day**: three login asks, their own (the owner, rev 3; D5).
**During a time rule or a pause**: allowed; the phone opens it when that ends, within its time (D9).

**Words** (`en.json`/`nb.json`, `i18n::tests`, `nb_pages_have_no_english` with a login ask seeded):

| Where | nb | en |
|---|---|---|
| Card title | {name} ber om innlogging | {name} asks to log in |
| Card label (aria) | Forespørsel om innlogging | Request to log in |
| Buttons | 10 min · Nei | 10 min · No |
| Row button | Åpne nå | Open now |
| Row state, end | Åpen til 14:12 · Avslutt | Open until 14:12 · End |
| Asks switch | Forespørsler | Requests |
| Inbox, Activity / push | {name} ber om innlogging / {name}: ber om innlogging | {name} asks to log in / {name}: asks to log in |
| Notify Me switch | Ber om innlogging | Asks to log in |
| Flash | Åpnet. | Opened. |
| Security log | Innlogging åpnet i {minutes} min · Innlogging avsluttet | Login opened for {minutes} min · Login ended |

## 5. The phone: the mode's life

**The parts, per record** (L1). The mode has its own handler tick (`modeTick`), its own alarm (action
`LOGIN_MODE_CHECK`, request code 9902, which `LoginWindowReceiver` routes to `onModeAlarm`, stepping the mode only), and
its own spent record `KEY_MODE_SPENT` `{grant, ended}`, written at the opening (`ended: false`) and at the end
(`ended: true`) - never the link record's `last_window`. The screen watch, the anchors, the tab and close graces and
`last_window` stay the link record's. The mode's alarm is `setAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP, …)` (inexact,
no exact-alarm permission), since a mode outlives the screen off and Doze would hold a plain `set`; the screen-on also
steps the mode (the existing screen-on path, `PlayRuntime`'s), so a mode past its end never shows Chrome after a wake.

**Open** (`LoginWindow.syncMode(context, grant, allowed)`, in `AppEnforcer.applyHeld` right after `duringApply`, so
the plan's `loginWindowOpen` reads it; `allowed` is D9's; pure `loginModeStep`, `login_rules.json`'s new `mode` rows).
Under the lock:
- no mode record, a grant with `grant != spent`, `endsElapsed` in the future, `allowed`: write the spent record, write
  the mode record, unhide Chrome, the tick and the alarm at `endsElapsed`. The stub is left to the same apply's
  `afterLoop` (it reads `underLock`, which now counts the mode: one hash change, not two). A refused unhide removes the
  record and marks the spent record `ended` (the parent's row shows "Åpne nå" again after the report);
- a mode record and a grant with another id: the new grant's time from now, its id spent (an extension, no unhide);
- a mode record and no grant in an accepted policy: `revoked`.

**Ends:**

| End | When | `end` |
|---|---|---|
| The time | `endsElapsed` reached (the mode's tick; its alarm wakes a dead or dozing process; the screen-on step) | `timeout` |
| The parent | Avslutt, or an accepted policy without this grant (a newer grant extends instead) | `revoked` |
| The apply | `loginWindowRuleEnds` as today: a time rule, the role off or not ready, the gate off, Play's update window, a pause's or the override's start or end | `rule` |
| A tightening | `BrowserConfig`'s (a listed site removed) | `tightened` |
| Another boot or main process | at the process start and every apply | `stale` |

Closing is 119's shape: delete the mode record, hide Chrome unless the link record is open (hiding ends Chrome's tabs),
the stub back by `stubAfterWindow` unless the link record is open (an end from the apply leaves it to `afterLoop`),
the spent record `ended: true`, a sync asked. An end outside the apply also runs `AppEnforcer.applyCurrent` on the
mode's worker (D13: Play services off the kiosk list at once). The end word goes to the log, not the report.

**With the rest:**
- **Link windows.** A login link during the mode opens a link window as today (Vibb's tab, the anchor). Its end
  leaves Chrome out while the mode is open; the mode's end leaves it out while the link window is. A plain link gets
  Vibb's note, as today.
- **The stub** is off for the whole mode, phone-wide (`customTabsStubOn(..., windowOpen)` with either record).
- **Play services in the kiosk** (D13): pinned for the mode's minutes with the app block on, never for a link window
  alone; the apply's plan reads `LoginWindow.modeOpen`, the mode record only.
- **Pause and override.** Their start ends the mode (`rule`): every app is out then and the lockdown is lifted. A grant
  that arrives in a pause waits for its end (D9).
- **Play's update window.** Ends it (`rule`); the screen is off then.
- **Reboot mid-mode.** At the start the record is `stale`: Chrome hidden, the spent record `ended`, the grant not
  reopened. The kid asks again. The spent id written before the unhide means even 119's boot crash can't loop on it.
- **Server unreachable.** Once open, the mode ends on its own clock. The kid's ask waits as 153's ("sendes når
  telefonen er på nett"). The parent's Avslutt lands at the next sync; the time bounds it anyway.
- **Home and the drawer.** Chrome is never listed (`loginRoleListable`), as today.
- **The report.** `login_browser.mode_spent: {grant, ended}` (the spent record), else `null`. `last_window` is
  unchanged (the link window's alone).

## 6. The server

- **Migration** (the next free number at build time, 0191 today): `login_grants (id INTEGER PRIMARY KEY
  AUTOINCREMENT, device_id … ON DELETE CASCADE, minutes CHECK (minutes = 10), given_at, until_at, request_id
  TEXT NULL, given_by … ON DELETE SET NULL, by_name, ended_at NULL)`, an index on `(device_id, id)`;
  `notification_prefs.push_login_request INTEGER NOT NULL DEFAULT 1`; `device_policy.login_asks INTEGER NOT NULL
  DEFAULT 1` (D14). Its retention joins the lifts' (the build reads `docs/notes/server/retention-and-crashes.md`).
- **`logins.rs`**: `live_grant(db, device)` (the newest with `ended_at IS NULL` and `until_at > now`), `give(tx,
  device, minutes, request_id, admin)` (ends a live grant, inserts, returns the id), `end_grant`. `browser_policy`
  adds `mode` from `live_grant` and `asks` from `login_asks`. `clean_browser` keeps `mode_spent` (an id and a boolean)
  and nothing else new.
- **The intake** (`device_api::time_request`): `TimeRequestBody` gains `#[serde(default)] login: bool`. With `login`:
  `gone` while `browser_policy` is `None`, has no hosts or has `asks` off (D14); the cap's `COUNT(*)` counts
  `kind = 'login_request'` alone, and screen time's and the groups' count stays `extra_time_request` alone (the
  owner's Q2, rev 3: their own three); the event `parent_events::login_request(device, phone, id, asked, push)` with target
  `/devices/{id}#ask-login`; `supersede` with `Target::Login`. `group_id` and `login` together: 400.
- **`time_answers.rs`**: `Target::Login`, whose kind is `login_request` (Screen and Group keep `extra_time_request`);
  `open_request` and `supersede` take the kind from the target. **`standing` looks the request up in both kinds and
  derives the target from the row's kind** (then `group_id` for the other two), never from a guess. **`write_answer`'s
  params `UPDATE` binds the target's kind**, so a login answer's `answer`/`by`/`minutes` reach its own event.
  `policy_login_answer` as `policy_answer`, the minutes joined from `login_grants.request_id` and dropped once that
  grant's `ended_at` came from Avslutt (as 153's "ended early" `CASE`, code QA L8). `Given::Grant { grant_id, minutes }`
  writes `yes` with no lift.
- **The answer** (`time_answer::answer`): `Standing::Open(open, Target::Login)`: minutes 10 -> `logins::give`
  then `write_answer`, in one transaction; a `false` from `write_answer` (another parent answered) rolls the whole
  answer back, the grant included, as today. "Nei" as today. After the commit: the security line, `command_notify`.
  The `303` is 153's `#quick` with the flash.
- **Device › Innlogging** (`handlers::logins::save`): `section=mode`, `action=open` (10 minutes) or `action=end`;
  `command_notify`; `303 #logins-mode`. `section=asks`, `on=on` or absent: `login_asks`, `command_notify`, `303
  #logins-asks`. An open is `give`, then the open login ask (if any) answered `yes` in the same
  transaction - **a `false` from that `write_answer` does not roll the grant back**: the parent's own tap stands, the
  ask was only answered by someone else first. The view reads `live_grant` and the report's `mode_spent` for §4's row.

**The policy** (`policy_json_keys_snapshot`, `PolicyResponseCompatTest`):

```json
"login_browser": {"package": "com.android.chrome", "hosts": ["vipps.no"], "asks": true,
                  "mode": {"grant": 12, "minutes": 10, "until_ms": 1796212320000}},
"time_policy": {"...": "as today", "login_answer": {"request_id": "…", "answer": "yes", "by": "Mamma",
                "at_ms": 1796211720000, "minutes": 10}}
```

`mode` is `null` with no live grant; `login_answer` is `null` with no answered login ask today. An answer or a grant
changes the body, so the ETag/304 path needs nothing.

**Contracts** (one commit with both sides; README rows gain "156"):
- `core/time_request.json`: `request_login`, the `gone` answer for a login ask with the role off, no sites or asks
  off, `policy_login_yes`/`policy_login_no`/`policy_login_ended` (served from seeded rows), `login_states` rows run by
  the launcher's `LoginAskTest` (offered or not per D6's inputs, no sites and asks off included; Idle, Pending, open, yes
  over, yes after Avslutt, no, the login asks' own cap beside screen time's, a screen-time answer never read as the
  login's and the other way round).
- `core/login_windows.json`: policy rows with `mode` (and `null`) and `asks`, report and `clean` rows with
  `mode_spent`.
- The launcher's own `login_rules.json`: `mode` rows (open, spent, extend, revoked, each end, the elapsed instant from
  `until_ms` and the minutes, no trusted time, D9's `allowed` with a grant waiting out a pause), two-record rows (a
  link end inside a mode leaves Chrome out and the stub off, and the reverse), `stub` and `plans` rows with a mode open
  (Play services in the kiosk list only with the mode, the block bit and no lock; never with a link window alone; the
  Play Store never).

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
- **Play services in the kiosk, for the mode's minutes only** (D13, the owner's passkeys). While pinned, any of its
  exported screens can start, from any allowed app, from a login page's link or from a Play services app link
  (`maps.app.goo.gl`, design 110) - not only the passkey sheet [meas, passkeys-kiosk "The safety walk"]: Google
  services (its lists: sign in to a Google account, Usage & diagnostics, Autofill & passwords, Passkeys and devices,
  Backup, Kids & family, Parental controls, Find Hub ...), Family Link's setup, and Google's Help centre in a WebView
  (search and articles; a browser of Google's help pages, not the web). Not reachable: the Play Store (suspended, off
  the list), Settings (hidden on 14-16, refused by the block on 17, where it can't be hidden), any app that isn't
  allowed (a provider like Bitwarden works only when the parent ticked it). Bounded by the 10 minutes, the parent's yes
  and every end (D13 "back at every end"); the hardening's user restrictions (`DISALLOW_MODIFY_ACCOUNTS` and the rest,
  as the parent set them [code `Hardening.kt`]) still hold, and the mode doesn't touch them.

## 8. Android 14-17

- `setApplicationHidden`, `setComponentEnabledSetting` and `ROLE_BROWSER` as in 119 and 119b, measured on 14 and 16;
  the mode adds no API. The role ignores the hidden state [meas 119 M1]; the stub's switch is 119b rev 3's [meas E6].
- **`setAndAllowWhileIdle`** (API 23) on all four; inexact, so the screen-on step backs it (§5).
- **Finding 1** (High on 14's first image, Low on 16): one unhide per mode, which is "almost never". Accepted; the
  spent id stops a loop.
- **Package visibility (11+)**: an app needs `<queries>` to see Chrome; Vipps has it [meas].
- **Background starts** (tightened in 14, 15 and 17 [docs]): Vibb starts nothing for the app; the mode only changes
  what the app's own lookups find.
- **`killBackgroundProcesses`** kills only the caller's own processes from 14 on [docs, from memory]; a DO has no
  force-stop. So the warm cache is the kid's to clear (D11).
- **Lock-task packages for a system app** (D13): `setLockTaskPackages` takes any package name, a system app
  included, the same from 14 to 17 (API 21, no gate) [docs]; the list survives the launcher's process and a reboot
  (the DPM keeps it), hence the apply at every end and at the process start (D13). The app block
  (`LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK`, API 30) swaps a start of an unlisted package's activity, in the
  caller's task too, for `BlockedAppActivity` [meas 16, passkeys-kiosk row 2]; a listed one starts. 14 has no OEM sheet
  config (its sheet is AOSP's, pinned already); Play services' pin adds there only its own "another device" screens.
  17: Settings can't be hidden, and the block refuses it since it isn't listed [meas passkeys-kiosk, by reasoning on
  17]. An activity declaring `lockTaskMode="never"` would stay blocked [aosp, assumed]; row 3b showed the sheet isn't.
- **Android 17**: no image here; the rows run on 17 when one is at hand. Nothing 17-only.

## 9. Risks and residue

- **A warm "no browser"** (D11). Built without the kid's line (the owner, rev 3: no step 1). If J1 shows a warm Vipps
  failing, the follow-up is the card's line "Lukk appen og åpne den igjen." (`kid_login_reopen`): Recents is on in the
  kiosk, and swiping a task away normally ends its process [aosp: not when the app runs a foreground service].
  If J1 shows Vipps's process surviving the swipe, the line can't work, and the path is a follow-up design: Vibb
  One restarts the one app the kid picks on the open card (a hide and unhide of that app, which ends its processes,
  but also its alarms, jobs and notifications, as a removed package's [aosp, assumed]). Not proposed now.
- **Chrome's blocked page and its hosts aren't reported** (the gate never sees them): a BankID helper host outside the
  list is found on Chrome's page or in a pause, as today.
- **The lockdown vs BankID**: untested until J1.
- **Play services' screens for 10 minutes** (D13, §7): accepted by the owner for passkeys.

## 10. Size and steps

- **Launcher, S+**: `KEY_MODE`, `KEY_MODE_SPENT`, `syncMode`, the mode's tick and alarm in `LoginWindow` (open,
  extend, ends, two-record hides), `loginModeStep`/`loginAskOffered`/`loginCard` (pure), `AskSource.Login` through
  153's readers, the record's `login` flag and the upload's widened return, Kid Settings' card, the policy and report
  fields. ~350-450 lines plus tests [estimate].
- **Server, S+**: the migration, `logins.rs`'s grants, the intake's `login`, `Target::Login` and the two-kind
  `standing`, the card, the Innlogging row, the event kind and its switch, words. ~400 lines plus tests [estimate].
- **Steps** (rev 3: step 1 dropped by the owner; its reading moves into J1, kept here for J1's run):
  1. ~~**Today, the owner, no build.**~~ (J1 runs this after the build.) List `vipps.no` and `bankid.no` (Device › Innlogging). In an allowed app other
     than Meldinger (Element X, a message to yourself), tap `https://vipps.no`: a link window opens with Vibb's tab
     (Chrome out, the stub off - the mode's state). Go Home; open Vipps; start BankID within the minute (with usage
     access, 144's front read keeps the window while Vipps's own tab is in front, up to the 5 minutes). Twice: **cold**
     (`adb shell am force-stop no.dnb.vipps` first) and **warm** (Vipps opened just before and showing "no browser").
     Logcat `LinkGate|LoginWindow|vipps|bankid|ActivityTaskManager: START`. Also, once: open Recents on the Jelly in
     the kiosk (the swipe-up-and-hold), swipe Vipps away, and `adb shell pidof no.dnb.vipps` (expected: nothing).
     Read: cold logs in - the design holds; warm fails - D11's line, if the swipe ended the process (else §9's
     follow-up); cold fails at a blocked host - add it and retry; cold says "no browser" with Chrome out - Vipps checks
     something else, and the design stops here.
  2. The build, server and launcher in one branch (min_server).
  3. Code QA. 4. Emulator rows (the owner's OK asked at build time). 5. J1 on the Jelly.

## 11. Tests and rows

**JVM / server (lean):** §6's contract rows; D5's `TimeRequestsTest` rows; `LoginBrowserTest` over the `mode` and
two-record rows; the `plans` rows of D13 (`LoginBrowserTest`); `LoginAskTest`; the server's intake (login, `gone`
with the role off, no sites or asks off, the login asks' own cap beside screen time's, supersede per target),
`standing` finding a login request by its kind, the answer (a grant, the answer row, the params on the login event,
`#quick`, 30 minutes a 400), the Innlogging page (open answers the ask, an open whose ask another parent answered keeps
its grant, end, a second open ends the first, the row's two states with `mode_spent`, no row with no sites, the asks
switch, `assert_lands`), the policy (`mode` live and not, `asks`, `login_answer` with and without minutes after
Avslutt), `policy_json_keys_snapshot`, `PolicyResponseCompatTest`, `i18n::tests`, `nb_pages_have_no_english`.

**Emulator** (`compat34` and `jelly36`; 17 when an image is at hand; a new §6 section in `docs/testing/emulator.md`).
The role on, a test page listed, a probe app with an https App Link forced verified (as E0); the PWA by script. Each
row also checks `dumpsys role` (`ROLE_BROWSER` Vibb One's) where it says so.

| # | What | Expected |
|---|---|---|
| M1 | Kid Settings: the card; tap "Be om innlogging"; the PWA card; "10 min" | the card Pending, then "Åpen til …"; Chrome unhidden, `query-services` Chrome only (the stub off); the role Vibb One's |
| M4 | The probe's tab to `example.com`; a plain `VIEW` to `example.com` from the probe | Chrome's blocked page; Vibb's note |
| M5 | Wait out the 10 minutes | `timeout`: Chrome hidden, its tasks gone, the stub on; the card "Mamma ga deg 10 min"; `mode_spent` `ended: true` |
| M6 | "Åpne nå", then Avslutt | open within a sync; `revoked` within a sync; the row back to "Åpne nå"; the card's note without minutes |
| M7 | In the mode a listed link from the probe (a link window), ✕, wait out the close grace | the link window ends `closed`; Chrome stays out, the stub off; the mode ends by its own rule |
| M8 | In the mode: a rule turned on now; a pause start; a listed site removed; the main process killed | `rule`, `rule`, `tightened`, `stale`; not reopened after the restart (spent); the role Vibb One's throughout |
| M9 | `adb reboot` (clean) 60 s into a mode | Chrome hidden at the start, not reopened; the PWA row back to "Åpne nå" once the report shows `ended` |
| M10 | Screen off with a PIN, unlock after a minute | the mode kept; Chrome's tab still there |
| M11 | Chrome ticked; a pause; the site list emptied; a mode open | no card on the phone; no row and no ask card in the PWA (the first three); no card's pill (the last) |
| M12 | "Åpne nå" under a rule turned on now; lift the rule within the time; again, past the time. "Åpne nå" in a pause; end the pause within the time | opens at the lift; past `until_ms` nothing opens; opens at the pause's end |
| M13 | Three screen-time asks, then three login asks; then a fourth of each | every login ask taken (a login-only PENDING record uploaded; screen time's three don't count); then "Du har spurt tre ganger i dag." on both |
| M15 | A 10-minute mode, the screen off, `adb shell dumpsys deviceidle force-idle`, wait past the end, then wake | the mode ended by its alarm or at once at the screen-on: Chrome hidden before the kid can reach it; `com.google.android.gms` gone from `dumpsys activity lock-tasks`' packages |
| M16 | `jelly36` (Google's overlay), the app block on, Bitwarden ticked and preferred (passkeys-kiosk's rig): a passkey on the listed test page, in a link window, then in a mode | the link window: `BlockedAppActivity`, as today; the mode: Play services' sheet, Bitwarden, the page gets the passkey; `dumpsys activity lock-tasks` lists `com.google.android.gms` only during the mode, never `com.android.vending`; after the end `am start -n com.google.android.gms/.app.settings.GoogleSettingsLink` from the probe is blocked again |
| M17 | Device › Innlogging: "Forespørsler" off; then a kid's PENDING login ask from before; "Åpne nå" | no card on the phone; the PENDING record dropped unsent (or `gone`), no ask card; "Åpne nå" opens the mode |
| J1 | The owner's Jelly (Android 16): Vipps + BankID in a mode, cold and warm, and the Recents swipe (§10's old step 1); a Bitwarden passkey on a listed site; logcat as step 1 | `START … pkg=com.android.chrome` from Vipps; the callback to Vipps; a warm Vipps decides D11's line; the passkey comes; Chrome hidden and Play services off the list at the end |

(Rev 1's M2, M3 and M14 are dropped: M2 and M3 are step 1's and E0's questions; M14's role check is in M1 and M8.)

## 12. Design QA of rev 1 (2026-12-02, on 57ac1bb89: 0H 3M 5L 3 nits, all taken; three cuts)

- **M1 - a login record read as screen time, and never sent:** `TimeRequestRecord.source` came from `groupId` alone,
  and `upload` returned early without a screen-time or group record. Now the record's `login` flag (not encoded when
  false) is read first, `login_record_v1` is in `records`/`recordOf`/`writeOf`, the early return widens; test rows (D5).
- **M2 + cut 1 - the gate note's button:** dropped, and with it the host in the ask, "ikke på listen" and
  `request_login_host`. A stopped link is never a listed site, and Vipps never reaches the note (D7).
- **M3 + cut 2 - the Innlogging row:** two states from the server's grant; the phone reports its spent grant and
  whether it ended (`mode_spent`), and the row shows "Åpne nå" once it has. `last_window.kind`/`grant` dropped (§4, §5).
- **L1 - one name per record's part:** the mode's own tick, alarm (`LOGIN_MODE_CHECK`, code 9902, `onModeAlarm`) and
  spent record; `setAndAllowWhileIdle` plus a screen-on step (§5).
- **L2 - `allowed`:** the apply's level conditions, not `!ruleEnds`, so a grant waiting out a pause opens at its end;
  an opening within the apply leaves the stub to `afterLoop` (D9, §5).
- **L3 - the server's kinds:** `standing` searches both kinds and takes the target from the kind; `write_answer`'s
  params `UPDATE` binds the target's kind; "Åpne nå" keeps its grant when `write_answer` says another parent answered
  first, the card's path still rolls back (§6).
- **L4 - an empty site list:** no kid card, no ask card, no row (D6, §4).
- **L5 - a dozing phone:** row M15; M2, M3, M14 dropped (§11).
- **Nits:** `#ask-login` is the form's anchor only, the `303` lands on `#quick` as 153's; after Avslutt the login
  answer has no minutes; step 1 checks Recents and the swipe on the Jelly (Overview is on in the kiosk [code]), with
  §9's follow-up if the swipe doesn't end the process.
- **Cut 3:** the card's (i) "Telefonen er låst nå." dropped.
- **The owner questions** go down to three (§13); the emulator OK is asked at build time.

## 13. Owner questions (answered 2026-12-04; rev 3)

**The answers:**
1. **Approved, with 10 minutes only** ("10 min burde holde for login"): the card is "10 min · Nei", "Åpne nå" opens
   10 minutes, the server takes 10 alone (CHECK and 400); `LOGIN_MODE_MAX_MS` stays as the belt (D3, D8, §4, §6).
2. **The login asks have their own three a day** (D5, §6).
3. **No step 1 before the build**: D11 is decided without it (no `kid_login_reopen`); J1 decides later (§9, §10).
4. **Passkeys: yes**, for the mode's minutes: Play services in the kiosk's lock-task list while the mode record is
   open with the app block on, back at every end; the Play Store stays out (D13, §7, §8, M16).
5. **New: a PWA switch per phone that turns login asks off** ("Forespørsler", D14, §4, §6, M17).
6. **The kid's card is "Innlogging" / "Log in"** (a correction after rev 3's first commit): the kid asks for a login,
   not a browser; "Nettleser" is never shown to the kid. The card's final layout may still change (mockups in review).

**Rev 2's questions, as asked:**

1. **Approve the login mode as specified?** 10 or 30 minutes; it ends on the time, the parent's Avslutt and the rules
   (not the screen lock, not a kid's "Ferdig"; a reboot ends it for good); a grant waits while the phone is locked or
   paused; the kid's card is named "Nettleser" with "Be om innlogging". The cost: for the minutes it is open, an app
   that names Chrome gets Chrome's own "blocked" page for unlisted sites instead of Vibb's note; only the listed sites
   load. Recommendation: yes.
2. **Three asks a day shared with screen time, or three of its own?** Recommendation: shared - no count changes, and
   "Åpne nå" is always there for the parent.
3. **Run step 1 on the Jelly today** (§10: Vipps + BankID through a link window, cold and warm, and the Recents
   swipe)? Recommendation: yes - it decides whether the design holds and whether the kid's card needs its extra line,
   before any code.

## 14. Not chosen

- **Design 155's "Chrome follows the login app"**: shelved by the owner; this design keeps its two-record rule only.
- **Chrome always out under the lockdown** (PLAN's option kept in mind): every app's Chrome-by-name links show
  Chrome's blocked page every day. Kept in mind if logins get frequent.
- **The kid's own PIN-free opening, or a parent PIN on the phone**: the parent's yes is the gate; the pause already
  is the PIN path.
- **The mode as a longer link window** (one record): a link window's tab grace and anchor would end the mode, and a
  second link would keep the mode's ceiling. Two records, as 155 QA M1 found.
- **The login ask in the `extra_time_request` kind** (153's way for groups): every screen-time query would have to
  learn to skip it; its own kind keeps them untouched.
- **An ask on the gate's note** (rev 1): never where a login is needed (D7).
- **A heads-up to the kid at the yes**: Vibb's look is calm; the card and the parent's word are enough.
- **"Åpne nå" on Quick actions**: the button lives where the thing lives.

## 15. Build notes (branch `build-156`, 2026-12-04)

Server and launcher in one commit with their contracts. Where the build differs from §3-§6, and why:

- **The owner's mockups (2026-12-04)** set the look: the kid's card is "Innlogging" above one thing at a time (the
  accent pill; the dim note pill; "Åpen til 14:13" with an accent dot; the answer's line with the ringed "Spør igjen";
  the cap's line alone, also for an answered ask once the three are used), in `ui/kidsettings/LoginCardView.kt`. The
  PWA's ask card has a key icon and a two-column "10 min · Nei". Device › Innlogging's controls are their own group
  under the sites, "Når barnet trenger det" (`#logins-child`): "Forespørsler" as a segmented "På"/"Av" (`asks=on|off`,
  `#logins-asks`) and "Åpne nå" with a "10 min" button, or "Åpen til 14:13" with a red "Avslutt" (`#logins-mode`).
- **Avslutt and the answer's minutes**: `login_answer` loses its minutes once a parent's Avslutt came after the grant
  that answered it (a second "Åpne nå" in between cuts the first grant's `until_at`, so "that grant's `ended_at`" alone
  would have missed it).
- **The mode's opening instant** (`openedMs`, for the kid's "Åpen til") is the trusted clock's, never the wall clock
  (`TrustedClockScanTest`).
- **The ask's own record and count** (`login_record_v1`, `login_count_v1`); the upload's `TimeRequestStore.count` now
  takes the source.
- **Not built**: `kid_login_reopen` (D11, J1 decides). The "Åpne nå" row needs the phone's report of the role `on`
  (§4's Klar); with an older report the group shows the asks switch alone.
- **Code QA of the build** (0H 0M 5L 4 nits, all taken): the policy-free mode end decided under the window's lock (L1); the
  alarm's end applies inside the receiver's `goAsync` (L2); asks or the role turned off close an open login ask on the
  server, and the kid's card hides an ask on its way or waiting while asks aren't open (L3); a login ask's "Nei" has its
  own security line `login_request_no` (L4); the card reloads after a load that raced it, a grant id at or below the
  spent one never opens, and "Åpne nå"'s saves land on an anchor the answer renders (nits).

**The gate's two leftovers** (§6de, approved 2026-12-05, branch `login-leftovers`):
- (a) Chrome stayed out ~4 s after the PIN unlock following a reboot mid-mode: the records are in CE storage. Now a
  device-protected marker (the owner `boot:pid:start`) is written before each unhide for a login and cleared once neither
  record is left; the main process's start (before the PIN, via `LOCKED_BOOT_COMPLETED`) hides Chrome for a marker of
  another process or boot, or an unreadable one, unless a pause is readable (`chromeHiddenAtStart`; early in a start it
  may not be: hidden). The owner is fixed once per process; an end whose hide failed keeps the marker. Covers the link
  window too. No new API (DE storage and `setApplicationHidden` on 14-17 alike); the BFU hide is owed on the emulator
  (14 and 16).
- (b) The login yes had screen time's words ("Du fikk 10 min mer", and named "Mamma ga deg 10 min"). The card's note now
  takes `kid_login_given` / `kid_login_given_unnamed`: "Mamma sa ja til innlogging i 10 min" / "Du fikk innlogging i
  10 min", en "Mum said yes to login for 10 min" / "You got login for 10 min" - true while the grant waits and after the
  mode ended, the two times the card shows the note (code QA L4).

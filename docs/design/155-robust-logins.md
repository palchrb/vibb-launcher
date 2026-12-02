# Design 155: Logins that work without a free browser

Status: design note, revision 2, 2026-12-02, branch `design-155-logins` (revision 1: 563a4a3cc). Docs only: no code,
no build, no emulator. Revision 2 takes the design QA of rev 1 (1H 4M 6L 2 nits, all taken; §11).
It builds on design 119 (the link gate and the login window) and 119b (the Custom Tabs stub, revisions 3-4).
It answers the owner's ask of 2026-12-02 (translated): "Assess options for a better login solution that works more
robustly without giving the kids a free browser. They should experience that a browser isn't available when they click
links - ideally with a nice error message, not a standard system one (nice to have)."

Marks: **[code]** this repo at 83a7b3cea; **[meas]** a measurement already in the repo (design 102 §M, design 119's
gate `docs/testing/2026-11-19-119-emulator-gate.md`, 119b's E0 in `docs/testing/emulator.md` §6ct, the owner's Jelly
logs in PLAN); **[docs]** developer.android.com / Chrome Enterprise docs; **[aosp]** read from AOSP or androidx from
memory, not re-read for this note; **[assumed]** not checked; **[estimate]** a judgement. Each [assumed] that matters
has a row in §9.

## 0. Short answer

- **What fails today.** Vipps (and any app like it) checks for a browser that can show a Custom Tab before it opens
  BankID. Outside a login window Chrome is hidden, so the check finds only Vibb One's stub. Vipps refuses the stub
  without sending a link (J1, 2026-12-01). Whatever the owner's logcat shows, no trick inside Vibb One can pass a check
  that wants Chrome by name or by signature.
- **Test it today, before any build (§8 step 1).** A login window on the current RC already gives the state §5 builds:
  tap a listed `vipps.no` link in an allowed app, go Home, open Vipps and start BankID within the window. If Vipps
  logs in, §5 holds; if not, the logcat says why.
- **The recommendation: "Chrome follows the login app" (§5).** The parent marks the few apps that need it (Vipps, a
  BankID app, a school app). While a marked app is in front, Chrome is unhidden with today's lockdown: it loads only
  the parent's login sites. The stub is off then, so the app finds Chrome itself, is the tab's own client, and gets its
  callback back (E0's control: Chrome's App Link hand-off works for its own caller). A minute after the kid leaves the
  app (Home counts at once, as the start of that minute), Chrome is hidden again. A screen lock doesn't end it, so a
  BankID login survives a screen timeout (Q5).
- **What Vibb needs to see the front.** Usage access ("Data om appbruk"), which a marked app now makes a required setup
  step. Without it a window opens only from Home's tap and ends at Home or after 5 minutes.
- **If a warm Vipps keeps an old "no browser" answer** (§9 F2, J2), Chrome must be visible before Vipps ever looks:
  §3.4's variant R-B (Chrome suspended, not hidden, outside the marked app) then becomes the main design.
- **Everything else stays.** The gate keeps the browser role, takes every plain link, shows Vibb's note, and opens
  windows for login links from unmarked apps. The stub stays on outside marked apps. The pause stays the last resort.
- **The cost (Q1).** While a marked app is in front and the minute after, a link to an unlisted site that an app sends
  to Chrome by name - the marked app, or another app the kid reaches then - shows Chrome's own "blocked" page, not
  Vibb's note. Only the listed sites ever load.
- **The kid's message (§4).** Vibb's note already covers every plain link, every app that takes the stub and every
  AppAuth app. Apps that name Chrome while it is hidden (their own "no browser" text, or Android's crash dialog) and
  Chrome's blocked page can't be made Vibb's without a worse cost. One cheap gain: Android's "open the browser app"
  intent (`CATEGORY_APP_BROWSER`) to the note.
- **Size.** Launcher M, server S-M (a per-app mark, the PWA row, the setup step's rule, contract rows). Emulator rows
  on 14 and 16.

## 1. What we know

- **Today's design [code].** Chrome is hidden (`setApplicationHidden`) outside a login window (design 119 §4.2). Vibb
  One holds `ROLE_BROWSER` through `LinkGateActivity` (`VIEW`/`BROWSABLE`, http(s), no host). A login link from any app
  opens a window: Chrome unhidden, Vibb's own Custom Tabs session, `URLAllowlist` the parent's sites plus the captcha
  paths, `URLBlocklist *`, at most 5 minutes. The stub (`CustomTabsStub`, `:cts`) answers Custom Tabs lookups while the
  gate is locked, the role is on and no window is open (`customTabsStubOn`, `LinkGate.kt:196`). `LoginWindow` keeps
  one record (`KEY_RECORD`), one 5-minute alarm and the anchors; its end hides Chrome.
- **Vipps with Chrome ticked [meas, Jelly 2026-11-30].** `BankIdBrowserActivity` sends `VIEW
  https://app-eid-auth.vipps.no/...` with `pkg=com.android.chrome`; the callback is Chrome starting `VIEW BROWSABLE
  https://api.vipps.no/...`, an App Link to `BankIdCallbackActivity`. Vipps's `<queries>` hold the
  `CustomTabsService` action, Play services and Maps.
- **Vipps in a pause [meas, PLAN 2026-11-27 and 119b §1].** It works. A pause unhides Chrome and turns the stub off; the
  gate and the browser role stay Vibb One's. So Vipps accepts **Vibb One as the default browser with Chrome visible
  beside it**. That is the state §5 recreates (with the lockdown on, which the pause lifts: §8 step 1 and J2 check it).
- **Vipps under the login role [meas, 2026-11-30 and J1 2026-12-01].** `StartupActivityImpl` ran three times with no
  browser start; with the stub on, "no browser" and no `LinkGateActivity` start. When Vipps makes its check (each
  BankID try, or once per process and cached) is **not known** (§9 F2, J2).
- **E0 [meas, 2026-11-30].** With Vibb One as the tab's client, Chrome hands an https App Link to the app on a tap or a
  302, not on a script redirect without a recent gesture. With the app as the client (the control) every case handed
  off on Chrome 133.
- **Lock task [meas, design 102 M11-M14].** With the app-block bit, a Custom Tab of an unpinned Chrome shows Android's
  "App is not available"; pinned, it runs in the caller's task. Full Chrome under the lockdown shows "<host> is blocked ·
  Your organization doesn't allow you to view this site", search does nothing, incognito is greyed.
- **Unhide at boot [meas, 119 gate finding 1].** An unclean reboot within ~10 s of a Device Owner unhide crashes
  `system_server` at boot (a boot loop on 14's first release image, one crash on 16). Every unhide opens that gap.
- **Usage access [code].** The `usage_access` setup step applies only with an app group or the lock's front reads
  (`StepWhen.GROUPS_OR_FRONT_READS`, `SetupSteps.kt:322`; `contracts/core/setup_steps.json`). It is not on every phone.

## 2. Today's logcat: two outcomes, one recommendation

The owner's logcat (due 2026-12-02) decides whether the stub can ever serve Vipps, not what to build for it.

**How to tell them apart.** The stub runs in its own process, so a bind shows:
- before the try: `adb shell am kill me.vibb.launcher` (kills only background processes, so `:cts` if unbound; Home stays)
  and `adb shell pidof me.vibb.launcher:cts` (expected: nothing);
- the try in Vipps, then `pidof` again, and in the log `Start proc ... me.vibb.launcher:cts ... service
  {me.vibb.launcher/com.kidslauncher.mdm.logins.CustomTabsStub}` [aosp: the line's exact wording varies by release].
- A cheaper check without the phone: `adb shell pm path no.dnb.vipps`, pull `base.apk`, then
  `unzip -p base.apk 'classes*.dex' | strings | grep -E 'com\.android\.chrome|org\.mozilla|sec\.android\.app\.sbrowser|BrowserAllowList|VersionedBrowserMatcher|CustomTabsHelper'`.
  Browser package names or AppAuth's matchers next to each other mean an allow-list.

| Outcome | Seen as | Meaning | What follows |
|---|---|---|---|
| **A** - the lookup rejects Vibb One | no `:cts` start; browser package names in the dex | a package list, or AppAuth's `BrowserAllowList` (package **and** signature hash) | no stub change can pass it (§3.3). §5 is the only path besides the pause |
| **B** - Vipps binds the stub, then gives up | `:cts` started for the stub; no `START` to the gate | it wanted more than the stub gives: `mayLaunchUrl` true, a callback, `CATEGORY_APP_BROWSER`, a bind within a time limit | §3.3's small fixes might get Vipps to the gate - and then into 119b §3's risk (a window with Vibb One as the client, BankID's script redirect). §5 still gives Vipps the clean path |

Either way §5 is the recommendation: in A it is the only fix, in B it avoids E0's failure mode that the window path
can't. In B §3.3's fixes are an optional extra for unmarked apps (Q7).

## 3. The options

### 3.1 Chrome follows the login app (the owner's option 1) - **recommended, §5**

- **Mechanism.** The parent marks apps. While a marked app is in front, Chrome is unhidden under the lockdown and the
  stub is off; 60 s after the app leaves the front Chrome is hidden again.
- **Why it works for Vipps.** It recreates the pause's state (§1: Vibb One default, Chrome visible, the stub off), which
  Vipps accepts, plus the lockdown. Vipps picks Chrome itself (A or B alike), is the tab's client, and Chrome hands
  `api.vipps.no` back on BankID's script redirect (E0's control). No link window, no anchor.
- **The entry points.**
  - **Home's tap** (`actions/AppAction.invoke`, which already calls a GPL hook for app groups): Chrome out before
    `startMainActivity` (D6). No race **if** the app looks for a browser after it starts, not from a process that
    last looked while Chrome was hidden (M3, below).
  - **A notification, Recents, another app's link to it, a widget:** no callback reaches Vibb. Home's `onStop` reads
    the front at once, and the watch reads it every ~2 s while Home is stopped (D4). An app that checks for a browser
    in its first ~2 s after such a start finds none once; its retry works.
  - **The stub as a trigger** (a marked app's `newSession` tells the main process): left out. It reaches only outcome B
    apps, and it breaks the stub's "constants only" rule (`LoginManifestTest`).
- **The open point (QA M3): when Vipps checks.** If a warm Vipps process cached "no browser" while Chrome was hidden
  (the 11-30 log's `StartupActivityImpl` x3 with no browser start fits either reading), Home's unhide comes too late
  for it until Vipps's process is restarted. §9 F2 measures a probe's checks from a cold and a warm process; J2 runs
  Vipps cold and warm. **If the warm case fails, R-B (§3.4) becomes the main design**: Chrome suspended - visible to
  every lookup, not startable - outside the marked app, and unsuspended on the same triggers.
- **What the kid sees.** The login in Chrome's tab over the app, as with Chrome ticked. Links to unlisted sites that go
  to Chrome show Chrome's blocked page (§4, Q1).
- **Risks** (§7): Chrome out as long as the marked app is in front plus a minute; more unhides (finding 1); Chrome's
  cold start after each hide (~2.3 s to bind on 16, 119 gate finding 2).
- **Verdict:** the robust fix. Size M (§8).

### 3.2 Chrome always unhidden, locked by managed config, Vibb keeps the role (option 2)

- **Mechanism.** No hiding. `URLBlocklist *`, `URLAllowlist` the login sites, always. The gate keeps the role, so plain
  links still reach Vibb's note.
- **What changes for the kid.** Every app that names Chrome (`setPackage`, a Chrome-first list, a scan that ranks Chrome
  above the default, AppAuth's allow-list, "Open with" choosers) opens **Chrome**: its tab, its toolbar, and for any
  unlisted site "<host> is blocked · Your organization doesn't allow you to view this site" [meas M14]. Chrome's block
  page can't be avoided or reworded: Chrome has no policy for its text on Android [assumed, from Chrome's policy list],
  and the gate never sees a start that names Chrome.
- **Also:** full Chrome reachable through any tab's "Open in Chrome browser"; its old tabs stay (hiding no longer ends
  them); the role repair's fallback would pick Chrome (design 119 L2) unless it hides Chrome first; Chrome's background
  work runs all day (through the DNS filter).
- **Verdict:** breaks "bortsett fra det får du aldri se chrome" for every app, every day. Rejected. §3.1 is this option
  limited to the marked app's time in front.

### 3.3 Improve the stub (option 3)

- **A package or signature check (outcome A):** nothing in Vibb One passes it. Vibb One's package name and signing key
  are not Chrome's. Rejected for Vipps in A.
- **A provider that is real but thin (outcome B):** cheap changes, each a constant in the stub or one manifest entry:
  - `mayLaunchUrl` → `true` with nothing done (a "success" some apps wait for) [assumed: no known login SDK needs it];
  - an activity-alias with `MAIN` + `CATEGORY_APP_BROWSER` to the gate, which shows the note (N1, §4);
  - nothing in androidx's lookup depends on more [aosp: `getPackageName` checks only the service's resolution].
  These may get Vipps to the gate, but then into a window with Vibb One as the client: 119b §3's script-redirect
  failure, softened by rev 3-4's retry with the stub off. §3.1 is cleaner for Vipps either way.
- **A real session forwarded to Chrome:** needs Chrome unhidden to bind it, which outside a window it isn't. With
  Chrome out (§3.1) the app finds Chrome itself. Forwarding would also let any app drive Chrome's session (119b D2).
  Rejected.
- **Verdict:** keep the stub as built (it serves AppAuth-style and "any provider" apps). In B, the two constants above
  are an optional S extra (Q7).

### 3.4 Suspend Chrome instead of hiding it (option 4)

- **Resolution [aosp, assumed for services].** A suspended package is still installed and visible: its activities
  resolve, so it stays a browser candidate, and its `CustomTabsService` should still resolve for `queryIntentServices`
  (suspension filters starts, not queries). Binding a suspended app's service: no suspension check in `ActiveServices`
  [assumed]; a probe settles it (§9 F9).
- **A tap.** An activity start into a Device-Owner-suspended package is caught by `ActivityStartInterceptor` and
  replaced by Android's admin dialog ("blocked by your admin" kind of text) [aosp, from memory]. The dialog can carry
  the DO's `setShortSupportMessage` text [assumed], but that text is phone-wide: every admin-blocked screen shows it.
- **Just in time.** Vibb sees no start that the interceptor catches, so it can't unsuspend "on the tap". It can
  unsuspend on the same triggers as §3.1.
- **What it would buy (variant R-B = §3.1 with "suspended" instead of "hidden" outside the marked app):** an app's
  browser check passes before Vibb's front read and from a warm process that cached its answer, so an app that checks
  once per process works. Play updates Chrome without the nightly unhide (design 119 code QA M1).
- **What it costs.** Every Chrome-by-name start outside a marked app turns into Android's admin dialog (today: the app's
  own "no browser" text). Choosers list Chrome. The role repair's fallback would pick a visible Chrome (119 L2), so the
  repair must hide Chrome first. Design 119 rejected suspension (§3, D) before Vibb One held the browser role; with
  the gate as the default, plain links no longer reach a suspended Chrome, but every start by name still shows the
  dialog.
- **Verdict:** the fallback. It becomes the main design if §9 F2 or J2 shows a warm app keeping "no browser" (M3), or
  a marked app that checks once at a cold start from a notification and never again.

### 3.5 A second, minimal managed browser for logins only (option 5)

- **A WebView browser** (Vibb's own, or upstream's `kids-mdm-browser`, assessed 2026-11-30): Google and other IdPs refuse
  embedded WebViews (`disallowed_useragent`, design 102 §4.2), and Vipps's check wouldn't pick it in outcome A.
  Rejected.
- **A GeckoView-based login browser of our own** (MPL-2.0, GPL-compatible): a real Custom Tabs provider with our
  allowlist, our App Link hand-off (no gesture rule: we decide) and Vibb's own message on a blocked page - the "nice
  message" everywhere. But: size L-XL, ~60-80 MB per ABI [estimate], Mozilla's monthly security releases to track, a
  new release pipeline, and still useless for an app that wants Chrome by name (outcome A). Not now; worth a design only
  if many apps accept any provider and Chrome's role must go.
- **Firefox, or a second Chrome channel (Beta):** Firefox for Android takes no `URLAllowlist`-style managed config
  [assumed]; a Chrome Beta is still "Chrome by name" to apps' lists and doubles the managed-config work. Rejected.

### 3.6 Other ideas

- **Auth Tab (Chrome 137+):** only for apps that adopt it; through Vibb's gate an https redirect fails Digital Asset
  Links (119 code QA L6). With §3.1 an app using it talks to Chrome directly and it just works. No lever of ours.
- **Credential Manager / Google sign-in:** Play services' sheet, no browser; already works where Play services is
  allowed. Not BankID, ID-porten or Feide.
- **Per-app App Link handling** (`pm set-app-links`): shell only, no DO API; and E0's issue is the tab's client, not
  verification. Rejected.
- **Cross-profile APIs** (`setCrossProfile...`): no work profile here. Rejected.
- **Moving the browser role to Chrome while a marked app is in front:** role moves need the hash trick (119 M1), take
  seconds, and that app's plain links would then open Chrome. Rejected.
- **Unpinning Chrome from lock task instead of hiding it:** a Custom Tab of an unpinned Chrome shows "App is not
  available" [meas M11]. Works only with the kiosk and the app-block bit on, and shows a system screen. Rejected.
- **An accessibility service for an instant front signal:** a big hammer on a kid's phone for a 2 s gain. Rejected.

### 3.7 Summary

| | Vipps (A) | Vipps (B) | Chrome seen outside a login | Kid's message for other links | Size | Verdict |
|---|---|---|---|---|---|---|
| 3.1 follows the app | works (if F2/J2 warm pass) | works, app as client | in and a minute after marked apps (blocked page) | Vibb's note | M | **recommended** |
| 3.2 always unhidden | works | works | every app that names Chrome | Chrome's blocked page often | S | rejected |
| 3.3 stub fixes | no | maybe, via a window (E0 risk) | no | Vibb's note | S | optional extra in B |
| 3.4 suspend (R-B) | works | works | admin dialog for Chrome-by-name | system dialog for those | M+ | fallback; main if warm fails |
| 3.5 own Gecko browser | no | maybe | no | Vibb's everywhere | L-XL | not now |
| pause (today) | works | works | in the pause | - | 0 | stays the last resort |

## 4. The kid's experience on links

**Who speaks, by path** [code, meas]:

| Path | Example | The kid sees | Whose |
|---|---|---|---|
| Plain `VIEW`, no package | Element X timeline links, most "open in browser" | the gate: "Denne lenken kan ikke åpnes her." / OK | **Vibb** |
| androidx `getPackageName(ctx, null)`, AppAuth (default first), "any provider" scans, while the stub is on | Element X's login, school apps on AppAuth | the gate: the note, or a window for a listed site | **Vibb** |
| A map link, a link an allowed app declares | `omaps.app` | Organic Maps / that app | - |
| A Play link | `play.google.com/store` | `PlayLinkBlockedActivity` | **Vibb** |
| Chrome by name while hidden (`setPackage`, a Chrome-only list, a signature allow-list) | Vipps (outcome A) | the app's own "no browser" text, or Android's "<app> keeps stopping" if it doesn't catch `ActivityNotFoundException` | the app's / **Android's** |
| An app's own WebView fallback (the role off) | Stripe 3-D Secure [assumed] | the page in the app (DNS filter only) | the app's |
| Two Vibb handlers for one link | a package-set Play or map link (119b E1) | Android's chooser | **Android's** (E1 gates it) |
| A non-web scheme with no handler | `mailto:` with no mail app | the app's toast or Android's "No apps can perform this action" | app's / **Android's** |
| A start that names Chrome, or a Custom Tab scan that finds it, **while any window is open** (a link window, a marked app in front, or the minute after it): from the marked app, a notification's `PendingIntent` tapped then, an overlay or companion app, any app's Custom Tab (the stub is off phone-wide) | Vipps's help link; another app's tab in the tail minute | Chrome's "<host> is blocked · Your organization doesn't allow you to view this site" for an unlisted site | **Chrome's** |
| An app started under lock task but not pinned | - | "App is not available" (`BlockedAppActivity`) | **Android's** |

**Making Vibb's message the one shown (nice to have):**
- **Already widest it can be for plain and "any provider" links.** The gate holds the role, so every unnamed web link
  lands there, and the stub pulls in the provider-scanning apps (119b Q2, accepted).
- **N1 (S, recommended):** `CATEGORY_APP_BROWSER`. An app's "open your browser" button
  (`Intent.makeMainSelectorActivity(MAIN, APP_BROWSER)`) finds nothing today (design 119 §4.1). An activity-alias of the
  gate with `MAIN` + `APP_BROWSER` (no `LAUNCHER`, so not on any list; Vibb is the launcher anyway) shows the note.
  While Chrome is out its own `APP_BROWSER` activity also matches, so Android could offer a chooser of Vibb One and
  Chrome (QA L5). So the alias follows the stub's rule: on with the gate, the role on and **no window open**, in the
  same `setComponentEnabledSettings` call; during a window the selector reaches Chrome (inside the lockdown, like the
  table's last-but-one row). N1's row checks both states.
- **Chrome by name while hidden: not reachable.** The start fails inside the calling app (`ActivityNotFoundException`);
  no system hook gives Vibb a turn. The only way to put a screen there is a visible Chrome that refuses the start
  (R-B's admin dialog), which is Android's dialog with a phone-wide text: worse than the app's own line. Not proposed.
- **Chrome's blocked page: not reachable** [assumed: no Android policy for its text]. Kept small by §5's scope: while
  a marked app is in front and the minute after, only for links that aren't logins.
- **The note itself** stays as it is: Vibb's words, the kid's dialog look, one line and OK (Words in the UI). No new
  kid-facing copy in this design.

## 5. The design: Chrome follows the login app

**D1 - the parent's mark.** On the PWA's "Innlogging i apper" section, under the sites: a list of apps. Shown only
while the login role is on (Chrome as the login browser). A choice, never a warning. The picker lists only the phone's
allowed apps that have a launcher entry, minus D2's refused packages.

| Where | nb | en |
|---|---|---|
| Row label | Chrome i disse appene | Chrome in these apps |
| Add | Legg til | Add |
| (i) | Mens appen er åpen, kan den bruke Chrome til sidene over. For apper som sier at de ikke finner en nettleser. | While the app is open, it can use Chrome for the sites above. For apps that say they find no browser. |

**D2 - the policy.** `login_browser.apps: [package]`. Server and launcher each refuse (QA L1): a package not on the
phone's allowlist; Vibb One and the music app (release and debug ids: `me.vibb.launcher`, `me.vibb.launcher.debug`,
`me.vibb.music`, `me.vibb.music.debug`); Chrome's four packages (`CHROME_PACKAGES`); Play services and the Play Store.
Server and launcher in one commit with `contracts/core/login_windows.json`'s rows, the `policy_json_keys_snapshot` and
`PolicyResponseCompatTest`. A server migration for the per-device list (a column or a small table; the build picks). No
phone-side migration (no backwards compatibility yet).

**D3 - the app window: a second record (QA M1).** `LoginWindow` keeps two records under its one lock: today's link
record (`KEY_RECORD`) and an app record (`KEY_APP_RECORD`: the package, `opened_ms`, the boot count, the process token,
`left_since`). Rules:
- **"Open"** (`openLocked`, so `loginChromeHidden`, `chromeStep`, `chromeAppeared`, `customTabsStubOn` and the plan) is
  either record. **Each end hides Chrome only when the other record isn't open**; `stubAfterWindow` puts the stub back
  only then. So a link window that ends inside an app window leaves Chrome out, and vice versa.
- **The link record alone** owns the 5-minute alarm (`LoginWindowReceiver`), the anchors, the tab and close graces and
  the screen watch, as today. The app record has no anchor and no alarm of its own; its timing is the front watch's
  (D4), and without usage access a 5-minute handler timer and the same alarm kind, keyed to the app record.
- **Opens** (under the lock, re-checking 119's conditions: managed, the role ready, `ROLE_BROWSER` Vibb One's, no time
  rule or closed app group over the app, no Play update window, Android unlocked):
  - Home's tap on a marked app (D6);
  - the watch's read finding a marked app in front - the folded front (`fold.n.pkg`), not a `RESUMED` event, so a
    read after the event (a process restart, Home's `onStop`, the unlock) still opens it.
- **"With the app"**, which keeps it: a marked app in front; Chrome's Custom Tab activity right after a marked app
  (class name under `customtabs` or Auth Tab [assumed; §9 F5]); Vibb One's own screens other than Home (the gate's note,
  Meldinger for a code).
- **Ends:**

| End | When | `end` |
|---|---|---|
| Left | the front not "with the app" for 60 s (`LOGIN_TAB_GRACE_MS`): an unmarked app or full Chrome by the watch's read; **Home's `onStart` starts the 60 s at once** (an event, not a read) | `left` |
| No front read | without usage access: Home's `onStart` (no grace: nothing tells Vibb the app is back), or 5 minutes from the opening | `left` / `timeout` |
| The apply | a time rule over the app; its app group closed (the group suspends its apps - Android's "app paused" - and Home's tap shows the group's sheet first, `AppGroupTiles.intercept`, so no window opens; QA L4); the role off or not ready; the app unmarked or no longer allowed; a pause's or the override's start or end; Play's update window | `rule` |
| A tightening | `BrowserConfig`'s (a site removed) | `tightened` |
| Stale | a record of another boot or main process | `stale` |

  **No `locked` end (QA M2).** Behind a secure keyguard nothing reaches Chrome, so hiding buys nothing and would kill a
  BankID login at a screen timeout. The app window stays through the screen off; at the unlock the watch reads the
  front and applies the 60 s rule. A time rule, the apply and `stale` still end it in the dark. (The link window keeps
  its `locked`, as built.) Q5.
- **Closing** is 119's: delete the record, hide Chrome unless the link record is open (which ends Chrome's tabs), the
  stub back by `stubAfterWindow` unless the link record is open.
- **Report:** `last_window` gains `kind` and, for `app`, the package (no host, as today).

**D4 - the front watch (QA H1, L6).**
- **Usage access becomes required** once a marked app is allowed: `StepWhen.GROUPS_OR_FRONT_READS` gains "or a marked
  app" (`inputs.loginApps`), with a `setup_steps.json` contract row; the step's `features` gain `login_browser`.
- **Reads:** at Home's `onStop` (at once), every ~2 s while Home is stopped, the screen on and Android unlocked, and at
  the unlock. `FrontReads.read`, the usage events design 144 reads, held for the fold only - **whatever the lock's
  `lock_front_reads` switch says**, as 119b's grace read does. Only while a marked app is allowed and the role is on.
- **Process start (L6):** `LoginWindow.atProcessStart` ends an old record `stale`; then, with the screen on and Home
  not resumed, the watch starts and its first read reopens a window if a marked app is still in front.
- **Without usage access:** no watch; D3's "No front read" row.

**D5 - unchanged.** The gate, the role, the repair, the stub outside windows, 119b rev 3-4 (the stub off in a link
window, the close grace), the pause, the override, Meldinger (never a window), Play's nightly unhide, Chrome's data
clear, the privacy keys. Chrome is never on Home or in the drawer.

**D6 - Home's tap (QA L2).** `AppAction.invoke` runs on the main thread; the window's lock can be held by a worker
across `setComponentEnabledSettings` (`afterLoop`), and the opening does a `commit()` and a `dpm` call. So the hook
posts the opening to the window's worker and waits for it at most 500 ms, then starts the app either way (a window that
opens late is still in time for any check after the app's start; one that doesn't open leaves the watch to catch up).
No main-thread `dpm` call, no unbounded wait.

## 6. Android 14-17

- **`setApplicationHidden`** (all four): as today; more unhides widen finding 1's exposure (§7). The role ignores the
  hidden state (`computePackageStateHash`), so the app window never moves `ROLE_BROWSER` [meas 119 M1 on 14 and 16].
- **The stub's switch** at each app window's opening and end changes Vibb One's package hash while Chrome is visible
  (QA nit). The holder still qualifies (the gate), as in 119b rev 3's link window; F7 checks the role on 14 and 16.
- **Usage events** (D4): design 144's reads, measured on 14 and 16; 15 and 17 by source [assumed same]. The Custom Tab's
  class name in `ACTIVITY_RESUMED` is Chrome's [assumed; F5 on Chrome 113 (14) and 133 (16)].
- **Package visibility (11+):** an app needs `<queries>` for the action or a browser intent to see Chrome; Vipps has it.
- **Background activity starts** (10+, tightened in 14, 15 and 17 [docs]): the front app and its exemptions (a tapped
  notification's `PendingIntent`, an app with an overlay or a companion role) can start Chrome while it is out. Vibb
  starts nothing on the app's behalf, so Android 15's safer intents and 16's intent redirection don't apply.
- **Lock task:** Chrome stays pinned while the role is ready (102 M12), as today.
- **Android 17:** no image here; the rows run on 17 when one is at hand. Nothing in §5 is a 17-only API.

## 7. Risks and residue

- **Finding 1, more often** (High on 14's first image, Low on 16): one unhide per visit to a marked app. Mitigation for
  the build to try (F8): after each unhide, a `setComponentEnabledSetting(..., SYNCHRONOUS)` flip of the existing no-op
  `RoleNudge` alias forces Package Manager's write. It changes the role hash (as the repair does); F8 checks the role
  stays Vibb One's. If that fails, accept: the gap is ~10 s and needs an unclean reboot.
- **Each unhide is a package add** (QA nit): `Application`'s `onPackageAdded` reloads the app list, runs
  `WindowRelock.onPackageInstalled` and `AppEnforcer.enforceOnNewPackage` (Chrome: `chromeAppeared`), and asks for a
  sync if that reports a block. F1 records whether a sync follows each opening; if it does, the build skips it for an
  unhide the window made.
- **A warm app with a cached "no browser"** (QA M3): §3.1's open point; R-B is the answer if F2/J2 show it.
- **Chrome reachable while any window is open** (QA L3): by the marked app; by a notification's `PendingIntent`, an
  overlay or companion app, or split screen beside it; by the kid through the tab's "Open in Chrome browser" (full
  Chrome, the listed sites; it doesn't count as the app, so hidden 60 s later). In the minute after the app, the stub
  is off **phone-wide**: an unmarked app's Custom Tab scan finds Chrome and shows Chrome's blocked page for an unlisted
  site instead of Vibb's note. Only the listed sites load in every case.
- **A notification's start of a marked app**: an app that checks for a browser within ~2 s and never again fails
  once (F2). Fallback R-B (§3.4).
- **Without usage access** the app window can't follow the app: Home's tap opens it, Home or 5 minutes end it. D4 makes
  the step required, so this is a phone still in setup.
- **Chrome's blocked hosts aren't reported**: Chrome refuses them, the gate never sees them, so "Stoppet nylig" doesn't
  show a BankID helper host that isn't listed. The parent finds it with a pause or on Chrome's page (as today).
- **The lockdown vs BankID**: the pause test lifted the lockdown too. If BankID navigates or frames a host outside
  `vipps.no`/`bankid.no`, it is blocked (§8 step 1, J2).

## 8. Size and steps

- **Launcher, M:** the app record in `LoginWindow` (D3: two keys, `openLocked` widened, ends hiding only when the
  other is closed, pure rows), the front watch (D4, reusing `FrontReads`), the hook in `AppAction.invoke` (D6), the
  setup step's rule, `windowOpen` widened, the report field, N1's alias (S). ~500-700 lines plus tests [estimate].
- **Server, S-M:** the list (migration), `login_browser.apps` in the policy with D2's refusals, the PWA row and its
  picker (a save never jumps to the top), the `usage_access` step's rule, nb + en.
- **Contract:** `contracts/core/login_windows.json`'s policy rows gain `apps`; `contracts/core/setup_steps.json` gains
  the step's "marked app" row.
- **Steps:**
  1. **Today, on the current RC, no build (QA M4):** the owner's logcat (§2), and Vipps through a link window, which
     already gives §5's state (Chrome out, the stub off, Vipps as its own tab's client). `vipps.no` and `bankid.no`
     listed; Vipps's process cold (`am force-stop no.dnb.vipps` first) and then warm. Tap a `https://vipps.no` link in
     an allowed app that isn't Meldinger (Element X: a message to yourself) - a window opens with Chrome's tab; go Home
     (the tab grace's minute starts); open Vipps and start BankID within that minute. While Vipps's own tab is in front,
     144's front read keeps the window past the grace (119b rev 3's code QA M), up to the 5 minutes. Logcat as J2.
     Vipps logs in: §5 holds, and the lockdown is fine for BankID. "No browser" cold: the check isn't Chrome's
     visibility (look at the log). "No browser" only warm: M3, R-B.
  2. The build, server and launcher in one branch.
  3. Code QA.
  4. Emulator rows (with the owner's OK).
  5. J2 on the Jelly.

## 9. Tests and rows

**JVM (lean):** `login_rules.json`'s `window` rows gain `kind: app` (opens on the folded front, kept "with the app",
Chrome's tab, full Chrome not, Home's `onStart` starts the 60 s, 60 s, each end, no `locked`, without usage access
Home ends it and 5 minutes); two records: a link window ending inside an app window leaves Chrome out and the stub off,
and the reverse; the `stub` and `plans` rows with an app window open; the server and the launcher refuse D2's packages;
the setup step applies with a marked app; `policy_json_keys_snapshot`, `PolicyResponseCompatTest`; source rows: the
hook posts to the worker with a bounded wait before the start, and the watch's read ignores `lock_front_reads`.

**Emulator** (`compat34`, `jelly36`; 17 when an image is at hand). The role on, a test page listed, a probe app marked,
with `<queries>` for the action, an https App Link forced verified (as E0), and its own checks: `queryIntentServices`
for the action, `getPackageInfo("com.android.chrome")`, `resolveActivity` with `setPackage(chrome)`, each logged:

| # | What | Expected |
|---|---|---|
| F1 | Launch the probe from Home; `cmd package query-services -a android.support.customtabs.action.CustomTabsService` at once; logcat for a `package_added` sync | Chrome only; Chrome unhidden before the probe's first frame; record whether a sync follows (nit) |
| F2 | The probe's checks from Home's tap: (a) cold (`am force-stop` first); (b) warm, its process last checked while Chrome was hidden, the check cached in memory. From a notification and from Recents: time from its `RESUMED` to Chrome out; its checks at 0.5 s and 3 s | (a) Chrome found; (b) record - a cached "none" is M3, and makes R-B the main design; notification/Recents: out within ~2 s, the 3 s check finds Chrome |
| F3 | The probe's own tab (Chrome-only check) to the listed page, which `setTimeout`-redirects to the App Link with no gesture | Chrome's tab in the probe's task, the probe as client; hands off |
| F4 | The probe's tab to `example.com` | Chrome's blocked page (record the nb text on 14 and 16) |
| F5 | Usage events while the tab is up; then "Open in Chrome browser"; then Home | the tab's class kept as "with the app"; full Chrome not: hidden 60 s later; Home: hidden 60 s after `onStart` |
| F6 | During the app window: a time rule over the probe; its app group closed; a pause start and end; a site removed; a process kill (then the probe still in front) | `rule`, `rule`, `rule`, `tightened`, `stale` then a new window from the restart's read; Chrome hidden after each end, the stub back |
| F7 | `dumpsys role` throughout F1-F6 and F10-F12 | `ROLE_BROWSER` Vibb One's |
| F8 | An unclean reboot (`adb reboot`) 4 s after F1's unhide, with and without the `SYNCHRONOUS` flip | record: crash or not on 14 and 16; the role after the flip |
| F9 | (only if R-B is taken) Chrome suspended: `query-services`, the probe's checks, the probe binds Chrome, `launchUrl` | record each |
| F10 | A link window ending inside an app window: in the probe, tap a listed link (a link window); ✕, wait out the close grace | the link window ends `closed`; Chrome stays out, the stub stays off, `query-services` Chrome only; the app window ends only by its own rule |
| F11 | Usage access revoked: Home's tap; Home; again, then wait 5 minutes in the probe | a window from the tap; ends at Home's `onStart`; `timeout` at 5 minutes; no window from a notification start |
| F12 | Screen timeout mid-login: the probe's tab up, the screen off by timeout, unlock after 1 minute | the window kept, Chrome's tab still there; after the unlock the 60 s rule from the front read |
| F13 | An unmarked app's Custom Tab scan to `example.com` in the minute after leaving the probe | Chrome's blocked page (L3's residue, recorded); after the minute, the stub and the gate's note |
| N1 | `makeMainSelectorActivity(MAIN, APP_BROWSER)` from the probe with no window, then inside a window | the gate's note; inside a window Chrome (no chooser - record) |
| J2 | Jelly, the owner (after the build): Vipps marked, `vipps.no` and `bankid.no` listed; BankID registration started from Home, Vipps cold (`am force-stop no.dnb.vipps`) and warm (it showed "no browser" earlier in the same process); logcat `LinkGate\|LoginWindow\|vipps\|bankid\|ActivityTaskManager: START` | `START ... app-eid-auth.vipps.no ... pkg=com.android.chrome` from Vipps; `api.vipps.no` to `BankIdCallbackActivity`; Chrome hidden 60 s after leaving Vipps; `last_window` `kind: app`, `end: left`. Warm failing: M3, R-B |

## 10. Owner questions

1. **Approve "Chrome follows the login app" (§5)?** Cost: while a marked app is in front and the minute after, a link
   to an unlisted site that an app sends to Chrome by name shows Chrome's own "blocked" page instead of Vibb's note;
   only the listed sites load. Recommendation: yes - it is the only path besides the pause if Vipps wants Chrome by
   name, and the cleanest if it doesn't.
2. **The mark's place:** the list "Chrome i disse appene" under the login sites (D1), or a switch on each app's row under
   Apper? Recommendation: under the login sites - it only means something with them.
3. **Leaving the app:** Chrome hidden 60 s after the kid leaves (the same minute as the tab's grace), or at once? A
   BankID app the login switches to should then be marked too. Recommendation: 60 s.
4. **No cap while Vibb can see which app is in front** (usage access, now required once an app is marked); without it,
   5 minutes like a link window? Recommendation: yes.
5. **Keep Chrome out through a screen lock** while the marked app is in front, so a BankID login survives a screen
   timeout? Recommendation: yes - behind the keyguard nothing reaches Chrome.
6. **Test Vipps today through a link window (§8 step 1) before the build?** Recommendation: yes - it settles the
   lockdown and the cold/warm question with no code.
7. **Outcome B only:** also take §3.3's two constants (`mayLaunchUrl` true, the `APP_BROWSER` alias) for unmarked
   apps? Recommendation: the alias yes (it is N1 anyway), `mayLaunchUrl` only if the logcat points at it.
8. **The kid's message:** keep today's note and add N1; don't trade apps' own "no browser" lines for Android's admin
   dialog (R-B, unless M3 forces it). Agree?
9. **Emulator rows F1-F13 and N1** need your OK for an emulator round (14 and 16), after the build.

## 11. Design QA of rev 1 (2026-12-02, on 563a4a3cc: 1H 4M 6L 2 nits, all taken)

- **H1 - usage access isn't on every phone** (`StepWhen.GROUPS_OR_FRONT_READS`): without it Chrome stayed out until
  the lock. Now a marked app makes the step required (contract row), Home's `onStart` starts the 60 s itself, Home's
  `onStop` reads at once, and without access a window opens only from Home's tap and ends at Home or 5 minutes (D3,
  D4). The watch reads whatever `lock_front_reads` says.
- **M1 - one record, one hide:** a link window ending inside an app window would hide Chrome. Now two records; each
  end hides only when the other is closed; the alarm and anchors are the link record's; the watch opens on the folded
  front, not an event (D3; JVM rows, F10).
- **M2 - `locked` killed a BankID login at a screen timeout.** The app window now survives the screen off; the unlock
  reads the front (D3, F12, Q5).
- **M3 - a warm app's cached "no browser":** F2 and J2 run cold and warm with the probe's own checks; a failing warm
  case makes R-B the main design (§3.1, §3.4).
- **M4 - J2 can run today through a link window:** §8 step 1, Q6.
- **L1:** D2's refused packages, in both builds; the picker lists launchable allowed apps only.
- **L2:** Home's hook on the main thread could wait on the window's lock: now posted to the worker with a 500 ms bound
  (D6).
- **L3:** the reach while Chrome is out was understated (notification `PendingIntent`s, overlay and companion apps,
  the stub off phone-wide in the tail minute): §4's table, §7, Q1, F13.
- **L4:** a closed app group over the marked app ends the window `rule` (D3's table).
- **L5:** N1's alias with Chrome out could give a chooser: the alias is off while any window is open (§4, N1's row).
- **L6:** a launcher restart with a marked app in front: the watch starts at the process start (D4, F6).
- **Nits:** each unhide's package-add work and a possible sync (§7, F1); the stub's switch changes the role hash while
  Chrome is visible (§6, F7).

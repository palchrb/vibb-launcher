# Design 155: Logins that work without a free browser

Status: design note, revision 1, 2026-12-02, branch `design-155-logins`. Docs only: no code, no build, no emulator.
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
- **The recommendation: "Chrome follows the login app" (§5).** The parent marks the few apps that need it (Vipps, a
  BankID app, a school app). While a marked app is in front, Chrome is unhidden with today's lockdown: it loads only
  the parent's login sites. The stub is off then, so the app finds Chrome itself, is the tab's own client, and gets its
  callback back (E0's control: Chrome's App Link hand-off works for its own caller). When the kid leaves the app for a
  minute, Chrome is hidden again. Home's launch unhides Chrome before the app starts, so there is no race from Home; a
  start from a notification or Recents is caught by a front read within about 2 s.
- **Everything else stays.** The gate keeps the browser role, takes every plain link, shows Vibb's note, and opens
  windows for login links from unmarked apps. The stub stays on outside marked apps. The pause stays the last resort.
- **The cost (Q1).** Inside a marked app, a link to a site that isn't listed shows Chrome's own "blocked" page, not
  Vibb's note. Chrome is out, but bounded: only the marked app reaches it, only the listed sites load, gone a minute
  after the kid leaves.
- **The kid's message (§4).** Vibb's note already covers every plain link, every app that takes the stub and every
  AppAuth app. What it can't cover: apps that name Chrome while it is hidden (their own "no browser" text, or Android's
  crash dialog), and Chrome's blocked page in marked apps. Neither can be made Vibb's without a cost worse than the
  message. One cheap gain: Android's "open the browser app" intent (`CATEGORY_APP_BROWSER`) to the note.
- **Size.** Launcher M, server S-M (a per-app mark, the PWA row, one contract change). Emulator rows on 14 and 16.

## 1. What we know

- **Today's design [code].** Chrome is hidden (`setApplicationHidden`) outside a login window (design 119 §4.2). Vibb
  One holds `ROLE_BROWSER` through `LinkGateActivity` (`VIEW`/`BROWSABLE`, http(s), no host). A login link from any app
  opens a window: Chrome unhidden, Vibb's own Custom Tabs session, `URLAllowlist` the parent's sites plus the captcha
  paths, `URLBlocklist *`, at most 5 minutes. The stub (`CustomTabsStub`, `:cts`) answers Custom Tabs lookups while the
  gate is locked, the role is on and no window is open (`customTabsStubOn`, `LinkGate.kt:196`).
- **Vipps with Chrome ticked [meas, Jelly 2026-11-30].** `BankIdBrowserActivity` sends `VIEW
  https://app-eid-auth.vipps.no/...` with `pkg=com.android.chrome`; the callback is Chrome starting `VIEW BROWSABLE
  https://api.vipps.no/...`, an App Link to `BankIdCallbackActivity`. Vipps's `<queries>` hold the
  `CustomTabsService` action, Play services and Maps.
- **Vipps in a pause [meas, PLAN 2026-11-27 and 119b §1].** It works. A pause unhides Chrome and turns the stub off; the
  gate and the browser role stay Vibb One's. So Vipps accepts **Vibb One as the default browser with Chrome visible
  beside it**. That is the state §5 recreates (with the lockdown on, which the pause lifts: §9 J2 checks it).
- **Vipps with the stub [meas, Jelly 2026-12-01, J1].** The stub was on, Chrome hidden, and Vipps said "no browser"
  with no `LinkGateActivity` start.
- **E0 [meas, 2026-11-30].** With Vibb One as the tab's client, Chrome hands an https App Link to the app on a tap or a
  302, not on a script redirect without a recent gesture. With the app as the client (the control) every case handed
  off on Chrome 133.
- **Lock task [meas, design 102 M11-M14].** With the app-block bit, a Custom Tab of an unpinned Chrome shows Android's
  "App is not available"; pinned, it runs in the caller's task. Full Chrome under the lockdown shows "<host> is blocked ·
  Your organization doesn't allow you to view this site", search does nothing, incognito is greyed.
- **Unhide at boot [meas, 119 gate finding 1].** An unclean reboot within ~10 s of a Device Owner unhide crashes
  `system_server` at boot (a boot loop on 14's first release image, one crash on 16). Every unhide opens that gap.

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
can't. In B §3.3's fixes are an optional extra for unmarked apps (Q5).

## 3. The options

### 3.1 Chrome follows the login app (the owner's option 1) - **recommended, §5**

- **Mechanism.** The parent marks apps. While a marked app is in front, Chrome is unhidden under the lockdown and the
  stub is off; after the app leaves the front for 60 s Chrome is hidden again.
- **Why it works for Vipps.** It recreates the pause's state (§1: Vibb One default, Chrome visible, the stub off), which
  Vipps accepts, plus the lockdown. Vipps picks Chrome itself (A or B alike), is the tab's client, and Chrome hands
  `api.vipps.no` back on BankID's script redirect (E0's control). No window, no anchor, no 5 minutes.
- **The entry points.**
  - **Home's tap** (`actions/AppAction.invoke`, which already calls a GPL hook for app groups): unhide before
    `startMainActivity`. One `dpm` call [estimate: under 50 ms], under the window's own lock (design 119 M3), off the
    enforcer's lock. No race.
  - **A notification, Recents, another app's link to it, a widget:** no callback reaches Vibb. A front read (design
    144's `FrontReads`, usage events) every ~2 s while Home is stopped and the screen is on, only while a marked app is
    allowed. An app that checks for a browser in its first ~2 s after such a start finds none once; its retry works.
    Vipps checks at the BankID step, after several taps [meas: J1's log, `StartupActivityImpl` with no browser start;
    the "no browser" came at BankID]. An app that checks only once at a cold start would need §3.4's variant (R-B).
  - **The stub as a trigger** (a marked app's `newSession` tells the main process): left out. It reaches only outcome B
    apps, and it breaks the stub's "constants only" rule (`LoginManifestTest`).
- **What the kid sees.** The login in Chrome's tab over the app, as with Chrome ticked. Links in the app to sites that
  aren't listed show Chrome's blocked page (§4, Q1).
- **Risks.**
  - Chrome is out longer than a login: as long as the marked app is in front. Reachable only by the front app (Android
    10+ blocks background activity starts [docs]) and by the kid through the tab's "Open in Chrome browser" (full
    Chrome, the listed sites only; it doesn't count as the app, so it is hidden 60 s later).
  - More unhides: one per visit to a marked app instead of one per login. Each opens finding 1's ~10 s gap. A kid
    opens Vipps a few times a week [estimate]. 119's suggested mitigation (a `SYNCHRONOUS` component flip right after
    the unhide) stays open; §7.
  - Chrome cold-starts after each hide (~2.3 s to bind on 16, 119 gate finding 2). Only the tab's first load is slower.
  - Split screen or a picture-in-picture app beside a marked app could also reach Chrome by name, inside the lockdown.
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
  - an activity-alias with `MAIN` + `CATEGORY_APP_BROWSER` to the gate, which shows the note (also §4);
  - nothing in androidx's lookup depends on more [aosp: `getPackageName` checks only the service's resolution].
  These may get Vipps to the gate, but then into a window with Vibb One as the client: 119b §3's script-redirect
  failure, softened by rev 3-4's retry with the stub off. §3.1 is cleaner for Vipps either way.
- **A real session forwarded to Chrome:** needs Chrome unhidden to bind it, which outside a window it isn't. With
  Chrome out (§3.1) the app finds Chrome itself. Forwarding would also let any app drive Chrome's session (119b D2).
  Rejected.
- **Verdict:** keep the stub as built (it serves AppAuth-style and "any provider" apps). In B, the two constants above
  are an optional S extra (Q5).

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
  browser check passes even before Vibb's front read, so an app that checks once at a cold start from a notification
  works. Play updates Chrome without the nightly unhide (design 119 code QA M1).
- **What it costs.** Every Chrome-by-name start outside a marked app turns into Android's admin dialog (today: the app's
  own "no browser" text). Choosers list Chrome. The role repair's fallback would pick a visible Chrome (119 L2), so the
  repair must hide Chrome first. Design 119 rejected suspension (§3, D) before Vibb One held the browser role; with
  the gate as the default, plain links no longer reach a suspended Chrome, but every start by name still shows the
  dialog.
- **Verdict:** not now. R-B is the fallback if §9 F2 finds a marked app that checks once at a cold start via a
  notification and never again.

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
| 3.1 follows the app | works | works, app as client | only inside marked apps (blocked page) | Vibb's note | M | **recommended** |
| 3.2 always unhidden | works | works | every app that names Chrome | Chrome's blocked page often | S | rejected |
| 3.3 stub fixes | no | maybe, via a window (E0 risk) | no | Vibb's note | S | optional extra in B |
| 3.4 suspend (R-B) | works | works | admin dialog for Chrome-by-name | system dialog for those | M+ | fallback only |
| 3.5 own Gecko browser | no | maybe | no | Vibb's everywhere | L-XL | not now |
| pause (today) | works | works | in the pause | - | 0 | stays the last resort |

## 4. The kid's experience on links

**Who speaks today, by path** [code, meas]:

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
| Chrome started by name during a window, or inside a marked app (§5) | Vipps's help link | Chrome's "<host> is blocked · Your organization doesn't allow you to view this site" | **Chrome's** |
| An app started under lock task but not pinned | - | "App is not available" (`BlockedAppActivity`) | **Android's** |

**Making Vibb's message the one shown (nice to have):**
- **Already widest it can be for plain and "any provider" links.** The gate holds the role, so every unnamed web link
  lands there, and the stub pulls in the provider-scanning apps (119b Q2, accepted).
- **N1 (S, recommended):** `CATEGORY_APP_BROWSER`. An app's "open your browser" button
  (`Intent.makeMainSelectorActivity(MAIN, APP_BROWSER)`) finds nothing today (design 119 §4.1). An activity-alias of the
  gate with `MAIN` + `APP_BROWSER` (no `LAUNCHER`, so not on any list; Vibb is the launcher anyway) shows the note. The
  alias goes on and off with the gate in the same `setComponentEnabledSettings` call. It also helps outcome B (§3.3).
- **Chrome by name while hidden: not reachable.** The start fails inside the calling app (`ActivityNotFoundException`);
  no system hook gives Vibb a turn. The only way to put a screen there is a visible Chrome that refuses the start
  (R-B's admin dialog), which is Android's dialog with a phone-wide text: worse than the app's own line. Not proposed.
- **Chrome's blocked page: not reachable** [assumed: no Android policy for its text]. Kept small by §5's scope: only
  inside marked apps, only for links that aren't logins.
- **The note itself** stays as it is: Vibb's words, the kid's dialog look, one line and OK (Words in the UI). No new
  kid-facing copy in this design.

## 5. The design: Chrome follows the login app

**D1 - the parent's mark.** On the PWA's "Innlogging i apper" section, under the sites: a list of apps from the
phone's allowed apps. Shown only while the login role is on (Chrome as the login browser). A choice, never a warning.

| Where | nb | en |
|---|---|---|
| Row label | Chrome i disse appene | Chrome in these apps |
| Add | Legg til | Add |
| (i) | Mens appen er åpen, kan den bruke Chrome til sidene over. For apper som sier at de ikke finner en nettleser. | While the app is open, it can use Chrome for the sites above. For apps that say they find no browser. |

**D2 - the policy.** `login_browser.apps: [package]`, only packages on the phone's allowlist (the server drops others;
the launcher checks again). Server and launcher in one commit with `contracts/core/login_windows.json`'s rows, the
`policy_json_keys_snapshot` and `PolicyResponseCompatTest`. A server migration for the per-device list (a column or a
small table; the build picks). No phone-side migration (no backwards compatibility yet).

**D3 - the app window.** A second kind of window record next to design 119's, under the same lock (`LoginWindow`'s):
`kind: app`, the package, `opened_ms`, the boot count. Chrome is out while **any** window is open
(`loginChromeHidden`'s `windowOpen` = a link window or an app window); the stub is off while any window is open
(`customTabsStubOn`'s `windowOpen`). So the plan, `chromeStep`, `chromeAppeared` and `afterLoop` need no new term, only
the wider "open".
- **Opens** (each under the lock, re-checking 119's conditions: managed, the role ready, `ROLE_BROWSER` Vibb One's, no
  time rule over the app, no Play update window, the screen on and Android unlocked):
  - Home's launch of a marked app (`AppAction.invoke`'s GPL hook, before `startMainActivity`);
  - the front read finding a marked app resumed (D4).
- **Stays** while the front is "with the app": a marked app; Chrome's Custom Tab activity right after a marked app
  (class name under `customtabs` or Auth Tab [assumed; §9 F5]); Vibb One's own screens other than Home (the gate's note,
  Meldinger for a code).
- **Ends:**

| End | When | `end` |
|---|---|---|
| Left | the front not "with the app" for 60 s (`LOGIN_TAB_GRACE_MS`): Home, an unmarked app, **full Chrome** | `left` |
| Locked | the screen off with a secure lock | `locked` |
| The apply | a time rule over the app, the role off or not ready, the app unmarked or no longer allowed, a pause's or the override's start or end, Play's update window | `rule` |
| A tightening | `BrowserConfig`'s (a site removed) | `tightened` |
| Stale | a record of another boot or main process | `stale` |

  No 5-minute cap (Q4): the app's own login can take longer (BankID's app switch, a code by SMS), and Chrome is reachable
  only through the app. Closing is 119's: delete the record, hide Chrome (which ends its tabs), the stub back by
  `stubAfterWindow`.
- **A link window during an app window** (a plain login link from the marked app, or an unmarked app in split screen):
  opens as today. Chrome stays out until the last window ends.
- **Report:** `last_window` gains `kind` and, for `app`, the package (no host, as today).

**D4 - the front watch.** On while a marked app is allowed, the screen is on, Android is unlocked and Home is stopped
(Home's `onStop` starts it, `onStart` stops it). Every 2 s a `FrontReads` read of the last few seconds (the usage events
design 144 reads; usage access is required on every phone since 144). It opens an app window on a marked app's resume
and steps an open one (the 60 s rule). No usage access: no watch (Home's launch still opens one; the window then ends
by its other ends, at worst by the lock).

**D5 - unchanged.** The gate, the role, the repair, the stub outside windows, 119b rev 3-4 (the stub off in a link
window, the close grace), the pause, the override, Meldinger (never a window), Play's nightly unhide, Chrome's data
clear, the privacy keys. Chrome is never on Home or in the drawer.

## 6. Android 14-17

- **`setApplicationHidden`** (all four): as today; more unhides widen finding 1's exposure (§7). The role ignores the
  hidden state (`computePackageStateHash`), so the app window never moves `ROLE_BROWSER` [meas 119 M1 on 14 and 16].
- **Usage events** (D4): design 144's reads, measured on 14 and 16; 15 and 17 by source [assumed same]. The Custom Tab's
  class name in `ACTIVITY_RESUMED` is Chrome's [assumed; F5 on Chrome 113 (14) and 133 (16)].
- **Package visibility (11+):** an app needs `<queries>` for the action or a browser intent to see Chrome; Vipps has it.
- **Background activity starts** (10+, tightened in 14, 15 and 17 [docs]): only the front app (and the kid) can start
  Chrome while it is out. Vibb starts nothing on the app's behalf, so Android 15's safer intents and 16's intent
  redirection rules don't apply to the app window.
- **Lock task:** Chrome stays pinned while the role is ready (102 M12), as today.
- **Android 17:** no image here; the rows run on 17 when one is at hand. Nothing in §5 is a 17-only API.

## 7. Risks and residue

- **Finding 1, more often** (High on 14's first image, Low on 16): one unhide per visit to a marked app. Mitigation for
  the build to try (F8): after each unhide, a `setComponentEnabledSetting(..., SYNCHRONOUS)` flip of the existing no-op
  `RoleNudge` alias forces Package Manager's write. It changes the role hash (as the repair does); F8 checks the role
  stays Vibb One's. If that fails, accept: the gap is ~10 s and needs an unclean reboot.
- **Chrome by name from the marked app** goes to Chrome: logins work, other links show Chrome's blocked page (Q1).
- **"Open in Chrome browser"** from the tab: full Chrome with the listed sites; hidden 60 s after it took the front.
- **A notification's start of a marked app**: an app that checks for a browser within ~2 s and never again fails
  once (F2). Fallback R-B (§3.4).
- **Chrome's blocked hosts aren't reported**: Chrome refuses them, the gate never sees them, so "Stoppet nylig" doesn't
  show a BankID helper host that isn't listed. The parent finds it with a pause or on Chrome's page (as today).
- **The lockdown vs BankID**: the pause test lifted the lockdown too. If BankID navigates or frames a host outside
  `vipps.no`/`bankid.no`, it is blocked (J2).

## 8. Size and steps

- **Launcher, M:** the app-window kind in `LoginWindow` (record, step, ends; pure rows), the front watch (D4, reusing
  `FrontReads`), the hook in `AppAction.invoke`, `windowOpen` widened, the report field, N1's alias (S). ~400-600 lines
  plus tests [estimate].
- **Server, S-M:** the list (migration), `login_browser.apps` in the policy, the PWA row and its picker (a save never
  jumps to the top), nb + en.
- **Contract:** `contracts/core/login_windows.json`'s policy rows gain `apps`.
- **Steps:** (1) the owner's logcat (§2) - informs Q5 only; (2) the build, server and launcher in one branch; (3) code
  QA; (4) emulator rows (with the owner's OK); (5) J2 on the Jelly.

## 9. Tests and rows

**JVM (lean):** `login_rules.json`'s `window` rows gain `kind: app` (opens, kept "with the app", Chrome's tab, full
Chrome not, 60 s, each end, no cap); the `stub` and `plans` rows with an app window open; the server drops unallowed
packages; `policy_json_keys_snapshot`, `PolicyResponseCompatTest`; a source row that `AppAction`'s hook runs before the
start.

**Emulator** (`compat34`, `jelly36`; 17 when an image is at hand). The role on, a test page listed, a probe app marked,
with `<queries>` for the action, an https App Link forced verified (as E0), and a check that names Chrome:

| # | What | Expected |
|---|---|---|
| F1 | Launch the probe from Home; `cmd package query-services -a android.support.customtabs.action.CustomTabsService` at once | Chrome only; Chrome unhidden before the probe's first frame |
| F2 | Start the probe from a notification and from Recents; time from its `RESUMED` to Chrome out; its check at 0.5 s and at 3 s | out within ~2 s; the 0.5 s check finds none (record), the 3 s one Chrome |
| F3 | The probe's own tab (Chrome-only check) to the listed page, which `setTimeout`-redirects to the App Link with no gesture | Chrome's tab in the probe's task, the probe as client; hands off |
| F4 | The probe's tab to `example.com` | Chrome's blocked page (record the nb text on 14 and 16) |
| F5 | Usage events while the tab is up; then "Open in Chrome browser"; then Home | the tab's class kept as "with the app"; full Chrome not: hidden 60 s later; Home: hidden 60 s later |
| F6 | During the app window: the screen lock; a time rule over the probe; a pause start and end; a site removed; a process kill | `locked`, `rule`, `rule`, `tightened`, `stale`; Chrome hidden after each, the stub back |
| F7 | `dumpsys role` throughout F1-F6 | `ROLE_BROWSER` Vibb One's |
| F8 | An unclean reboot (`adb reboot`) 4 s after F1's unhide, with and without the `SYNCHRONOUS` flip | record: crash or not on 14 and 16; the role after the flip |
| F9 | (only if R-B is ever taken) Chrome suspended: `query-services`, the probe binds Chrome, `launchUrl` | record each |
| N1 | `makeMainSelectorActivity(MAIN, APP_BROWSER)` from the probe | the gate's note |
| J2 | Jelly, the owner: Vipps marked, BankID registration started from Home, `vipps.no` and `bankid.no` listed; logcat `LinkGate\|LoginWindow\|vipps\|bankid\|ActivityTaskManager: START` | `START ... app-eid-auth.vipps.no ... pkg=com.android.chrome` from Vipps; `api.vipps.no` to `BankIdCallbackActivity`; Chrome hidden 60 s after leaving Vipps; `last_window` `kind: app`, `end: left` |

## 10. Owner questions

1. **Approve "Chrome follows the login app" (§5)?** Cost: inside a marked app, a link to a site that isn't listed shows
   Chrome's own "blocked" page instead of Vibb's note, and Chrome is out while the app is in front (only the listed
   sites, only through that app). Recommendation: yes - it is the only path besides the pause if Vipps wants Chrome by
   name, and the cleanest if it doesn't.
2. **The mark's place:** the list "Chrome i disse appene" under the login sites (D1), or a switch on each app's row under
   Apper? Recommendation: under the login sites - it only means something with them.
3. **Leaving the app:** Chrome hidden 60 s after the kid leaves (the same minute as the tab's grace), or at once? A
   BankID app the login switches to should then be marked too. Recommendation: 60 s.
4. **No 5-minute cap** for the app window (the cap stays for link windows)? Recommendation: no cap - the bound is the
   app being in front.
5. **Outcome B only:** also take §3.3's two constants (`mayLaunchUrl` true, the `APP_BROWSER` alias) for unmarked
   apps? Recommendation: the alias yes (it is N1 anyway), `mayLaunchUrl` only if the logcat points at it.
6. **The kid's message:** keep today's note and add N1; don't trade apps' own "no browser" lines for Android's admin
   dialog (R-B). Agree?
7. **Emulator rows F1-F8 and N1** need your OK for an emulator round (14 and 16), after the build.

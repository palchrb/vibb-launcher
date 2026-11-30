# Design 119b: Custom Tabs through the link gate

Status: design note, revision 2, 2026-11-30, branch `design-119b` (revision 1: bdf550109). Docs only. Launcher only,
size S: one service, one switch in the apply, no policy key, no contract, no server or PWA change. It amends design 119
§4.1 ("no `CustomTabsService`") and takes design 143's stub idea (§3.4, W27) for the login role alone. Revision 2
takes the design QA (1H 1M 4L 3 nits, §8). **The main risk is §3, not the stub**: E0 runs first.

Built 2026-11-30 on branch `custom-tabs-119b` after E0 (`docs/testing/emulator.md` §6ct) and the owner's answers (§9);
code QA 0H 0M 3L 3 nits, all taken (L1: the stub's own process `:cts`; L2: the source scan an allow-list; L3: E1
gates the release). E1-E5 and J1 owed; **E1 before any release with the stub**.

Revision 3 (2026-11-30, approved by the owner, built on branch `stub-off-in-window`): the stub is off while a login
window is open (§10). Code QA 0H 1M 2L 3 nits, all taken (§10's last part). E6 owed.

Revision 4 (2026-11-30, the owner's yes to Q3, built on branch `close-grace`): the window stays open for 2 minutes after
✕ or Back on Vibb One's tab (§11). Code QA 0H 0M 3L 5 nits, all taken (§11's last part). E6 h owed.

## 1. The finding (the owner's Jelly Star, Android 16, 2026-11-30)

- **Chrome ticked as a full app:** Vipps (`no.dnb.vipps`) registers with BankID in a Custom Tab. `BankIdBrowserActivity`
  sends `VIEW https://app-eid-auth.vipps.no/...` with `pkg=com.android.chrome`; the login ends with Chrome starting
  `VIEW BROWSABLE https://api.vipps.no/...`, an App Link to `BankIdCallbackActivity`. All of it is under `vipps.no`,
  which the parent lists as a login site (with `bankid.no`).
- **The login role (Chrome hidden outside a window):** `StartupActivityImpl` runs three times and no browser start is
  ever made. Vipps gives up before any link reaches the gate.
- **Why:** Vipps queries `VIEW`, `GET_CONTENT`, `IMAGE_CAPTURE` and `android.support.customtabs.action.
  CustomTabsService` (package queries: only Play services and Maps), so it looks for **any Custom Tabs provider**. A
  hidden Chrome resolves no service and the gate declares none (design 119 M2 measured `getPackageName` = null), so
  no provider exists. In a pause Chrome's provider is back, which is why Vipps works there.

## 2. The design

**D1 - a stub provider, androidx's class.** `logins/CustomTabsStub` extends `androidx.browser.customtabs.
CustomTabsService`. androidx.browser 1.9.0 is already on the classpath for the login window: no new dependency, no
checksum change. A hand-made `Service` is rejected: callers speak `ICustomTabsService`'s AIDL, and a bare binder
answers garbage. Manifest: `exported="true"`, `enabled="false"`, no permission, its own process `:cts` (built after
code QA L1: `Application.onCreate` returns at once there, so nothing of Vibb's start-up runs next to the callers'
sessions), one filter with the action alone and **no category**:
- no `TRUSTED_WEB_ACTIVITY_CATEGORY`, so no TWA verifies against Vibb;
- no `CATEGORY_AUTH_TAB`: `isAuthTabSupported(Vibb)` is false, so a caller that checks falls back to a Custom Tab
  (avoiding the https failure of design 119's code QA L6, §4.5). A caller that launches `AuthTabIntent` unchecked
  sees no change: the gate copies Auth Tab's keys as today (`LinkGateActivity.copyAuthTab`);
- none of the feature categories.

**D2 - what it answers.** Each answer is a constant; nothing reaches Chrome or the network:

| Call | Answer | Why |
|---|---|---|
| `warmup` | `true`, nothing done | callers ignore it or want a success |
| `newSession` | `true` (accepted, ignored) | a caller that needs a session gets one; `CustomTabsIntent.Builder(session)` then sets `setPackage(Vibb)`, so the tab reaches the gate. A refusal (143's draft) makes `newSession` null: AppAuth copes, a caller with `session!!` or "no session = no browser" doesn't |
| `mayLaunchUrl` | `false` | no prefetch: a lookup must not load a page |
| `extraCommand`, `updateVisuals`, `requestPostMessageChannel`, `validateRelationship`, `receiveFile` | `null` / `false` | nothing to offer |
| `postMessage` | `RESULT_FAILURE_DISALLOWED` | no channel |
| `prefetch`, engagement signals, `registerAuthTabSession` | androidx's defaults (no-op, `false`) | not overridden |

androidx keeps one death recipient per session, dropped when the caller dies; an app opening sessions without end grows
only the `:cts` process, never the device owner's (code QA L1). The stub never binds Chrome's service, never starts
anything, and holds no `Intent` or `PendingIntent`. Proxying to Chrome's provider is rejected: it would let any app
drive Chrome's session (prefetch, postMessage) outside a window. The exported binder unparcels a caller's bundles in
`:cts`. A bad parcel comes back to the caller as an exception; the stub reads none of them (androidx reads the session
id), so this is no new risk next to the exported gate.

**D3 - on while the gate is on, the login role is on, and no pause or override.** The switch is
`stubOn = gateLock && loginRoleOf(...) is LoginRole.On`:
- `gateLock` is the apply's existing `gateOn && !overrideActive` (`AppEnforcer.kt:559`);
- the role is read as in `LoginBrowser.kt:161`.

The gate alone is on even with the role off (`linkGateOn` = managed and no free browser, `LinkGate.kt:186`). So a phone
that never set up logins keeps today's behaviour, and no link of its apps changes path.

`LinkGateRuntime.afterLoop` gains a `stubOn` parameter (its call at `AppEnforcer.kt:779`). It sets the gate and the
stub together, in one `PackageManager.setComponentEnabledSettings` call (API 33: no SDK gate) when both change. So the
role service sees one hash change, and the stub is never on with the gate off - else a caller would send a tab to a
Vibb with no matching activity and crash.
- **Off in a pause or the override:** Chrome is unhidden then and offers its own provider, so callers find Chrome as
  today. The pause - design 119 ASK 2's fallback for any app the stub can't serve - stays the path proven with Vipps.
  If the stub stayed on, the gate's step 2 would turn a Custom Tab into a plain `VIEW` in Chrome's own task: an
  untested change to the escape hatch.
- **Off with a free browser** (Chrome or Firefox ticked): the gate is off, and that browser's provider serves.
- **A missed apply fails safe:** a stub left on in a pause only routes through the gate (to Chrome, step 2); one left
  off is today's behaviour until the next apply.

**D4 - the link's path: the gate as built, no change.** A Custom Tab intent with Vibb's package (session or not)
resolves to `LinkGateActivity`: `VIEW`, `https` data, `DEFAULT` added by the start, no category outside the filter
(androidx adds none).

Two other Vibb activities take some https links. `PlayLinkBlockedActivity` (always enabled) takes
`play.google.com/store`, and `MapLinkActivity` takes the map hosts while map links are on. A package-set intent for
such a link might show a chooser of two "Vibb One" rows, unless the persistent preferred activities pick one (E1).
If E1 shows a chooser, the build drops the overlap from the gate's resolution. **E1 gates the release** (code QA L3):
no launcher release carries the stub before E1 has shown no chooser, or the overlap is fixed.

The gate runs §4.3 unchanged:
- **A login site:** a window opens. Chrome is unhidden, Vibb binds its **own** session, and Chrome's **Custom Tab**
  opens in the caller's task with the gate as its anchor (§4.4), so the window's ends keep working. A plain `VIEW`
  would lose the session and `TAB_HIDDEN`, and it would need `NEW_TASK`.
- **Anything else:** the note, and the host goes into "Stoppet nylig".
- **Extras:** the gate's intent is fresh, so the caller's `EXTRA_SESSION` binder, toolbar, buttons and partial-tab
  extras are dropped. Copied are the safe headers, the colour scheme and Auth Tab's keys, each read in a `try`.

**What a caller loses (accepted).** Its session never reaches Chrome, so `onNavigationEvent`, postMessage, engagement
signals, `validateRelationship`, partial or side-sheet tabs and custom toolbar items are gone. A caller that waits on
`onNavigationEvent`, `onMessageChannelReady` or `onRelationshipValidationResult` waits forever. No known login SDK
blocks on them: AppAuth bounds its bind wait at 1 s, and most apps learn of the tab's end from their `onResume` or the
redirect.

**Never a free browser.** The stub adds no activity and starts nothing. Every link still meets the gate's rules, so
nothing opens that a plain `VIEW` couldn't open today. Chrome stays hidden outside a window, and a hidden package has
no provider and can't be started.

## 3. The main risk: an https App Link callback from a tab Vibb owns

**This applies to every app whose login callback is an https App Link through a login window**, with or without the
stub (design 119's window already has it). The stub only lets Vipps reach this point.

- **The mechanism [assumed, from Chrome's source]:** Chrome lets a tab hand a navigation to an app without a fresh
  user gesture when the target app is the tab's client (`CustomTabNavigationDelegate.isForTrustedCallingApp`,
  `ExternalNavigationHandler.navigationChainBlocksExternalNavigation`'s `FOR_TRUSTED_CALLER`).
  - In the owner's working run the client was Vipps and the target `api.vipps.no` was Vipps, so the bypass held.
  - Through a window the client is Vibb (its own session, and the launching package).
- **What may then fail [assumed]:** a redirect the page makes without a fresh gesture, for example BankID finishing
  with a JS redirect after a poll. So may an expired navigation chain, or a chain Chrome started that didn't come
  from an intent. Chrome may keep `api.vipps.no` in the tab (the site is listed, so it loads) or show an "open in
  app" prompt.
  - With no prompt: the window ends `left` or `timeout`, and Vipps never gets its callback.
  - With a prompt: the kid's tap is the gesture, and the hand-off goes through.
- **No design change avoids it.** Chrome takes the client from the session's binder uid or the launching package, and
  Vibb can't present itself as the caller. The caller's binder in `EXTRA_SESSION` belongs to Vibb's stub, not
  Chrome. Forwarding the caller's own intent is still Vibb's start. So the design accepts a prompt (a tap, then the
  window's grace) and keeps the pause as the fallback where Chrome neither hands off nor prompts.
- **E0 measures it first**, before anything is built: a forced-verified App Link, reached with and without a gesture.
  A failing (b) with no prompt means no app that calls back by https App Link without a gesture can log in through a
  window. That lowers Q1's odds further, and the build waits for the owner.
- **E0's result (2026-11-30, `docs/testing/emulator.md` §6ct; Chrome 133 on Android 16, Chrome 113 on 14):** with Vibb
  as the tab's client, a tap on the App Link and a tap followed by a server 302 hand off; a `setTimeout` redirect
  with no gesture stays in the tab, **with no prompt** (a no-gesture redirect hands off only within about 10 s of a
  tap-started page). With the app as the client (the control) every case handed off on Chrome 133 - the bypass this
  section assumed. So a login that ends with a script redirect long after the kid's last tap (BankID's poll) leaves
  the callback in the tab, and the window ends `left` or `timeout`. The owner took this (§9, Q1).

## 4. Interplay

- **androidx `getPackageName(ctx, null)`** tries only the default `VIEW http://` handler, the gate, which holds the
  role: it returns Vibb instead of null. A list with the default not ignored tries Vibb first, and the classic
  "CustomTabsHelper" scan finds Vibb as the only provider, so Vipps most likely lands on Vibb. A Chrome-only list
  with `ignoreDefault`, or a package or signature check after the lookup, fails (J1 tells).
- **AppAuth:** Vibb now counts as a browser with Custom Tabs (`useCustomTab` true), so AppAuth binds the stub and
  opens a session, and `setPackage(Vibb)` reaches the gate. The end is the same as today.
- **Element X (MAS):** the path changes - it now binds the stub - but the tab still reaches the gate (E3).
- **MSAL:** its own signature list, without Vibb, so its WebView stays; unchanged.
- **An explicit `setPackage(chrome)`:** `ActivityNotFoundException` while Chrome is hidden, as today (design 119
  §4.8). Accepted: such an app logs in during a pause (ASK 2).
- **"Custom Tab, else our WebView" apps** on a phone with the login role on: they find a provider now, so their links
  meet the gate (the note unless listed) instead of their own WebView (Q2).
- **TWA apps:** with no TWA category, `TwaProviderPicker` picks the Custom Tab mode with Vibb. The gate's note unless
  the site is listed is the same end as today's plain `VIEW`. A WebView fallback stays a WebView.
- **During a window:** Chrome's provider is visible too, so a caller ranking providers by name could pick Chrome
  directly. This is design 119 §4.8's residue (`URLBlocklist *`, at most the window).
- **Chrome ticked:** the gate and the stub are off, and Chrome's provider serves, as in the owner's working run.
- **Design 143 (shelved)** needs no stub of its own. With web apps listed Chrome isn't a free browser, so this stub
  is on whenever the role is (outside a pause). When 143 is revived:
  - its "sessions refused" gives way to D2's "accepted, ignored";
  - its W27 becomes E1-E3 and J1, plus its MSAL row;
  - its §3.4 bullet points here, with its own term if web apps without the role need the stub.
- **Vibb's own code:** the window binds Chrome by package and never asks `getPackageName`. The music app has no Custom
  Tabs (`SourceScanTest`).

## 5. Android 14-17 (by source; the rows on 14 and 16, 17 when an image is at hand)

- **Package visibility (11+):** a caller needs `<queries>` for the action (Vipps has it); one without sees no
  provider, as today.
- **Hidden packages:** a hidden package resolves no service, so outside a window and a pause Vibb is the only provider.
- **A bound service** starts no activity, so no background-start rule applies.
- **Intent matching (14, targetSdk 34+):** the package-only intent matches the gate's filter (D4).
- **Android 16 intent redirection:** the gate's fresh intent never forwards the caller's binder.
- **The role hash:** a stub flip at a pause's edges changes it, but the holder still qualifies and keeps the role
  (E4).

## 6. Tests (lean, JVM)

- **`LoginManifestTest` (new, `UpManifestTest`'s pattern):** the stub is disabled and exported, with no permission and
  (built after code QA L1) the process `:cts`, and has one filter: the action, no category; `Application.onCreate`
  returns in that process before anything of Vibb's.
- **A source scan of `CustomTabsStub.kt`** (code only; built after code QA L2 as an allow-list): the imports, the class
  header and the nine abstract calls as one-line constant overrides, nothing else - no block body, `init`, property,
  `onCreate` or `onBind`. It also joins `KidScreensEscapeTest`'s guarded list.
- **A pure `customTabsStubOn(gateLock, role)`** with rows (built: `login_rules.json`'s `stub`, next to `order`,
  whose rows are the role repair's):
  - on with `LoginRole.On`;
  - off with the role off, failed or another package;
  - off in a pause.

  Plus a source-order row: `afterLoop` sets the gate and the stub in one call.
- **E0 (an emulator row, §7)** is no JVM test: its result is in §3.

## 7. Rows

Emulator (`compat34`, `jelly36`), role on, a site listed; a probe with `<queries>` for the action, an AppAuth sample.
**E0 runs first; a failing E0 goes to the owner before the build.**

| # | What | Expected |
|---|---|---|
| E0 | Probe app with an https App Link forced verified (`pm set-app-links --package <probe> 2 all`); a listed test page (a local server, listed as a site) redirecting to it (a) on a tap, (b) by `setTimeout` with no gesture; opened through a window by the probe's Custom Tab to Vibb. Control: the same with Chrome ticked and the probe as the client | (a) hands off to the probe, `done`/`left`; (b) **unknown**: a hand-off, a prompt, or the page in the tab (§3); the control hands off both. **Run 2026-11-30 (§6ct, an approximation without Vibb):** (a) and a 302 hand off; (b) stays in the tab, no prompt; the control hands off both on Chrome 133 |
| E1 (**release gate**, code QA L3) | probe: `getPackageName(ctx, null)`, the helper scan, bind, `newSession`, `warmup`, `mayLaunchUrl`; `launchUrl` to the listed host, `example.com`, `play.google.com/store/...` and a map link | Vibb, Vibb, bound, a session, `true`, `false`; a window (tab in the probe's task, ✕ ends `closed`); the note; the Play blocker and the map handler with no chooser |
| E2 | AppAuth sample, the listed IdP | the stub bound, the tab through the gate, back in the app, `end: done` |
| E3 | probe: `setPackage(chrome)`, `isAuthTabSupported(Vibb)`; Element X's MAS login | `ActivityNotFoundException`, Chrome hidden; `false`; the stub bound, a window as in design 119 M4 |
| E4 | `cmd package query-services -a android.support.customtabs.action.CustomTabsService` before, in and after a pause; with the role off; `dumpsys role` | Vibb; Chrome; Vibb; none; the browser role Vibb's throughout |
| E5 | Chrome ticked, then unticked | Chrome only; then Vibb only, the role Vibb's |
| J1 | Jelly, release RC: Vipps's BankID registration under the role, `vipps.no` and `bankid.no` listed; first `pm get-app-links no.dnb.vipps`; logcat `LinkGate\|LoginWindow\|vipps\|bankid\|ActivityTaskManager: START` | `api.vipps.no` verified; `VIEW app-eid-auth.vipps.no ... pkg=me.vibb.launcher`, a window, Chrome's tab, `api.vipps.no` to `BankIdCallbackActivity` (perhaps after a prompt), Chrome hidden; `last_window.end` `done` or `left` |

If J1 shows no start, Vipps wants Chrome by name. If Chrome keeps `api.vipps.no` in the tab with no prompt, §3's risk
holds. Either way the pause is the fallback (Q1).

## 8. Design QA (2026-11-30, on bdf550109: 1H 1M 4L 3 nits, all taken)

- **H:** the App Link hand-off depends on Chrome's trusted-caller bypass, which a Vibb-owned tab doesn't get: §3, E0
  first, J1 records `pm get-app-links`, Q1's odds.
- **M:** the stub needs the login role on, not only the gate: D3, `afterLoop`'s parameter, the `order` rows, Q2
  limited.
- **L1:** Vibb's other https handlers and a possible chooser: D4, E1.
- **L2:** an unchecked `AuthTabIntent` is unchanged: D1.
- **L3:** callbacks that never come: D2's line.
- **L4:** Element X now binds the stub: §4, E3.
- **Nits:** intent matching is Android 14 (targetSdk 34); "code QA L6"; the exported binder's unparcelling (D2).

## 9. Owner questions

- **Q1 - if Vipps still fails in J1** (it wants Chrome by name or signature, or §3's hand-off doesn't happen),
  BankID registration in Vipps needs a pause, as ASK 2 settled. The odds are **moderate**, mostly because of §3.
  Recommendation: build the stub anyway (S, and it serves AppAuth-style apps whatever J1 shows), accept the pause for
  Vipps if J1 fails, and build nothing more for it.
- **Q2 - a tightening to accept:** on a phone with the login role on, apps that today fall back to their own WebView
  when no Custom Tabs provider exists will find Vibb's and meet the gate - the note, or a window for a listed site.
  Examples [assumed]: Stripe's 3-D Secure fallback WebView, Spotify's login without the Spotify app, in-app help
  pages. Phones without the role see no change (D3). Recommendation: accept. It is design 119's rule, and "Stoppet
  nylig" shows what to add.

**The owner's answers (2026-11-30):**
- **Q1: yes, build the stub.** Vipps's one-time BankID registration is done in a pause if it fails through the window:
  E0 (§3) showed that a script redirect without a recent gesture doesn't hand the App Link back when Vibb is the
  tab's client.
- **Q2: accepted.** On phones with the login role on, apps that fell back to their own WebView now meet the gate.

## 10. Revision 3: the stub off while a login window is open

**Why (the owner, 2026-11-30).** Through a window the tab's client is Vibb One, and Chrome hands an https App Link
back to the app after a script redirect only for its trusted caller (§3, E0). With the stub off during the window,
Chrome is the only Custom Tabs provider. An app's own next tab then goes straight to Chrome with the **app** as its
client, and a no-gesture redirect hands off as in the owner's full-Chrome run. The first try still goes stub -> gate ->
window. Chrome still loads only the parent's login sites (`URLAllowlist`), and only while the window is open.

**The rule.** `stubOn = gateLock && role is LoginRole.On && !windowOpen` (pure `customTabsStubOn(gateLock, role,
windowOpen)`, the `stub` rows with a `window` column). `windowOpen` is `LoginWindow.isOpen`: the record (`WindowRecord`)
read under the window's lock and stepped with `CHECK` (`openLocked`), the same reading the plan's `loginWindowOpen` and
the role's Chrome hide step (`chromeStep`, M3) use.

**When it switches.** Neither the opening nor the end runs an apply. The opening unhides Chrome under the window's
lock, and `enforceOnNewPackage` only re-checks Chrome there (`chromeAppeared`). The end asks for a sync
(`SyncRunner.request(..., "login_window")`), which runs an apply only after the network. So each switches the stub
itself, under the window's lock:
- **The opening** (`LoginWindow.open`): after Chrome is out, still under the lock, the stub off
  (`LinkGateRuntime.switchStub`, `DONT_KILL_APP`). A refused unhide leaves the stub as it was. The gate starts Chrome's
  tab only after `open` returns, so the kid sees the tab, and the app can retry, only once the stub is off: **no race**.
  A lookup reads the package settings, which change in the call itself. Only the `PACKAGE_CHANGED` broadcast is
  batched with `DONT_KILL_APP` [assumed: about 1 s on 14-17, PackageManagerService's broadcast delay].
- **The end, outside the apply** (`closed`, `done`, `result`, `left`, `timeout`, `locked`, `stale` at a process start,
  the gate's own `rule`): last in the end's step (after the record, the hide and the bookkeeping; in a `try`), the stub
  goes back to the rule. Under the lock (code QA L1): unless a new window opened meanwhile (that one keeps it off), the
  rule is read there - the gate's component state, no pause or override, the cached policy's role (prefs reads, no
  other lock) - and the stub set.
- **The end in the apply** (`duringApply`'s `rule` or `stale`, `BrowserConfig`'s `rule` or `tightened` through
  `eventNow`): left alone. `afterLoop` switches the stub later in the same pass: one hash change, not two.
- **The apply** (`afterLoop`): now reads the window under its lock (`LoginWindow.underLock`) and makes the gate and
  stub switch in the same block. Without this, an apply during a window (a sync, a time-rule recheck) would turn the
  stub back on, and a window opening between the plan's read and the switch would race it. The lock order is the
  existing one: the apply already takes the window's lock for `chromeStep`.
- **Fail safe:** a stub left off after a missed switch (a crash mid-window) is design 119's state until the next
  apply or the process start's `stale`. One left on routes through the gate, as before revision 3.

**An app whose session is bound to the stub when it goes off.** The first try's app usually holds a session on the
stub when the window opens. Disabling a service component makes the system bring it down. Its clients get
`onServiceDisconnected`, then `onBindingDied` [assumed, from AOSP: `PACKAGE_CHANGED` with `DONT_KILL_APP` runs
`cleanupDisabledPackageComponentsLocked`]. The `:cts` process stays. What the app does next:
- Its tab is already with the gate, which has no tie to the stub, so the window goes on.
- A later call on the old session (`mayLaunchUrl`, `warmup`) fails quietly: androidx catches the `RemoteException` and
  answers `false`.
- A launch built on the old session still carries `setPackage(Vibb One)` and reaches the gate, so the retry goes
  through the window again with Vibb One as the client. That is no worse than before revision 3 [assumed: AppAuth keeps
  its chosen browser, Vibb One, for the life of its `AuthorizationService`].
- An app that looks the provider up again on the disconnect or the retry finds Chrome. That is the path this revision
  is for.
- [Assumed, rare:] an app that treats a dead binding as a failed login and gives up. E6 records what Vipps does.

**What the change does not reach (found in the design, for the owner):**
- **androidx's plain lookup.** `CustomTabsClient.getPackageName(ctx, null)` tries only the default `VIEW http://`
  handler, the gate (verified in androidx.browser 1.9.0's bytecode: no scan without a list). During a window it
  returns `null`, because Vibb One has no provider then. Only an app that scans the providers (`queryIntentServices`,
  the classic `CustomTabsHelper`) or passes Chrome in its list reaches Chrome. An app with the plain lookup falls back
  as it did before 119b: a plain `VIEW` to the gate (the window again), its own WebView, or nothing. Vipps queries
  the action in its `<queries>`, which fits a scan, but that is not known (E6).
- **✕ ends the window at once.** The tab's ✕ or Back resumes the anchor, and the window ends `closed`: Chrome is
  hidden and the stub is back. So a retry the kid starts after closing the tab meets the stub and a new window with
  Vibb One as the client again. The change helps only a tab the app opens **while the window is still open**: a
  second tab from the app's own flow, or a retry while the gate's tab is only hidden (its grace, kept while Chrome is
  in front: code QA M below).
  Whether BankID in Vipps ever gives such a retry is open. If it doesn't, the pause stays Vipps's path (§9, Q1).
  **Q3 for the owner:** keep the window open for a short grace after ✕ (an end like `left`, Chrome out for that long
  with only the listed sites)? **Answered yes (2026-11-30): revision 4, §11.**
- **Every app during a window.** Any app that looks for a provider during a window finds Chrome, not just the window's
  caller. Its tab skips the gate's rules: a site that isn't listed shows Chrome's blocked page, not the gate's note, and
  isn't kept in "Stoppet nylig". This widens §4.8's residue (an app starting Chrome by name) from apps that rank
  providers by name to every app with a scan. It is still bounded by `URLAllowlist` and the window's 5 minutes.

**The role hash.** Each window's opening and end changes Vibb One's package hash (the stub flipped) next to Chrome's
unhide or hide. The holder still qualifies (the gate's activity is on), so the browser role stays Vibb One's.
During the window the phone is in the same state as in a pause (gate on, stub off, Chrome visible), which E4
measures. The repair (`roleRepairDue`) is unchanged.

**Android 14-17** (by source; no emulator run yet). `setComponentEnabledSetting(s)` is API 33, so no SDK gate is needed.
Disabling a bound service, the bring-down of its connections and the package-visibility rules for the scan are the
same on 14, 15, 16 and 17 [assumed]. E6 runs on `compat34` and `jelly36`.

**Tests.**
- The `stub` rows gain `window`: a window open with the role on, in a pause, and with the role off; all off.
- `LoginBrowserTest`'s source rows:
  - `afterLoop` sets the gate and the stub in one call, inside `LoginWindow.underLock` with
    `customTabsStubOn(gateLock, role, windowOpen)`;
  - `open` turns the stub off under the lock, after the unhide;
  - the gate's `openWindow` calls `open` before `startTab`;
  - an end outside the apply calls `stubAfterWindow` last (the rule read and the switch under the lock, unless a
    window is open; in a `try`);
  - the apply's ends pass `fromApply`;
  - `switchStub` never turns the stub on with the gate off (`on && enabled(context)`).
- The grace (code QA M): `graceFrontOf` (Chrome resumed and not stopped, Chrome stopped, Vibb One, another app, none,
  pending screen events, no usage access), `loginGraceAfterFront` for each front and event, `leftAsksFront` for every
  event, and the 5 minutes' `timeout` before the grace.

**E6 (emulator, owed; `compat34`, `jelly36`):** the role on, a test page listed, and a probe that has `<queries>` for
the action and an https App Link forced verified (as in E0).

| Step | What | Expected |
|---|---|---|
| a | Before any window: `cmd package query-services -a android.support.customtabs.action.CustomTabsService`; the probe's `getPackageName(ctx, null)` and its helper scan | Vibb One; Vibb One; Vibb One |
| b | The probe binds the stub, opens a session, and `launchUrl`s the listed page | a window; within 1 s, `query-services` shows Chrome only; the probe's connection gets `onServiceDisconnected` / `onBindingDied` (record which, and when) |
| c | During the window: the probe's `getPackageName(ctx, null)`; its helper scan; a launch on the old session | `null`; Chrome; the gate (a window, Vibb One as the client) |
| d | During the window: the probe binds Chrome (from the scan), opens a tab with its own session to the page, and the page `setTimeout`-redirects to the App Link with no gesture | Chrome's tab in the probe's task with the probe as its client; the redirect hands off to the probe (E0's control) |
| d2 | (Code QA M) As d, the probe's tab left open over the gate's for 2 minutes; then the same with Vibb One's usage access revoked; then Home for 70 s | the window kept (logcat "the window kept"); without usage access `left` after 60 s, the probe's tab gone; at Home `left` after 60 s |
| e | Close the probe's tab, then ✕ on the gate's tab (rev 4: the window ends `closed` 2 minutes later) | Chrome out and `query-services` Chrome only for the 2 minutes; then Chrome hidden and `query-services` Vibb One again within 1 s |
| f | `dumpsys role` at a, b, d and e | the browser role Vibb One's throughout |
| g | (Code QA L2, regression) E2's AppAuth sample through a window, the listed IdP | it still ends in the app (`end: done`) although the stub goes off about 1 s after the window opens (its `onServiceDisconnected` / `onBindingDied` logged) |
| J1 addition | On the Jelly with the next RC: Vipps's BankID registration; logcat `CustomTabsClient\|LoginWindow\|LinkGate` | whether Vipps rebinds after the disconnect and retries within the window (c and d), or only after ✕ (Q3); and (code QA L2) that the first try through the window isn't cut off by the stub going off |

**Code QA (2026-11-30, on e324960c6: 0H 1M 2L 3 nits, all taken).**
- **M - the app's own tab covers Vibb One's, whose grace then ends the window.** With the app's tab in front, Chrome
  sends `TAB_HIDDEN` for Vibb One's tab. After `LOGIN_TAB_GRACE_MS` (60 s) the window would end `left` and hide
  Chrome, killing the app's tab mid-login, and BankID likely takes longer. Now a `left` found on a check or the tab's
  own hidden/shown (`leftAsksFront`) first asks design 144's front read (`FrontReads.read`, the usage events, held for
  the fold only, as `UsbHome` does - not behind the lock's `lock_front_reads` switch, which is the glance's). The rule
  is pure `graceFrontOf` and `loginGraceAfterFront`:
  - Chrome resumed and not stopped in front: the window kept, with a new grace from now (none when Vibb One's tab
    itself came back);
  - pending screen events (unsettled): read again in `LOGIN_GRACE_REREAD_MS` (5 s);
  - anything else - Home, another app, nothing known - or no usage access: `left`, the 60 s rule as before.

  The window still ends at its cap (`LOGIN_WINDOW_MAX_MS`, 5 minutes, checked before the grace), and at once on ✕, the
  result, the screen lock, a time rule, a pause or the apply's rule: those events never wait for the read. While a read
  is out no timer runs (the answer steps the window again; the 5 minutes' alarm is the backstop). A read that can't
  start counts as no usage access. No grace after ✕ (Q3 was still the owner's; revision 4, §11, added it).
- **L1:** `stubAfterWindow` read its inputs before the lock, so a pause starting in between could leave the stub on in
  the pause. Now read under the lock.
- **L2:** E6 g and the J1 addition: a login that worked through a window still works with the stub going off about 1 s
  after the opening.
- **Nits:** a source row pins `switchStub`'s `on && enabled(context)`; `stubAfterWindow` runs last in the end's step and
  catches everything (`LoginWindowReceiver`'s bare thread has no catch). The redundant write from DEFAULT to DISABLED
  is left as it is.

## 11. Revision 4: a grace after ✕ (Q3)

**The owner's answer (2026-11-30): yes.** After the kid closes Vibb One's tab with ✕ or Back, the window stays open for
2 minutes (`LOGIN_CLOSE_GRACE_MS`) instead of ending `closed` at once. Why: during the window the stub is off and Chrome
is the only Custom Tabs provider (§10), so a retry in the app (Vipps) within the grace goes straight to Chrome with the
**app** as the tab's client, and Chrome's App Link hand-off back to the app works (§3, E0's control). Without the grace
the retry meets the stub, a new window and Vibb One as the client again. Costs the owner took: Chrome out 2 minutes
longer (reachable through Recents; still only the `URLAllowlist` login sites; the 5 minutes' cap holds), and apps'
tabs in those 2 minutes go to Chrome directly (no gate note, no "Stoppet nylig": §10's "every app during a window").

**The rule** (pure, in `loginWindowStep`; the close grace's start `closedSince` in memory next to the tab grace's):
- ✕ or Back (the anchor resumed, `ANCHOR_RESUMED`, also an anchor recreated after its tab closed, code QA L7) starts the
  close grace; the anchor finishes as before. A running tab grace gives way to it, also one that has just run out and
  waits for its check or read (code QA L1). Vibb One's tab is gone, so its late `TAB_HIDDEN`/`TAB_SHOWN` change nothing.
- **Not for a caller that asked for a result** (`startActivityForResult`, an Auth Tab): ✕ hands Chrome's
  `RESULT_CANCELED` to the gate before it resumes, so the window ends `result` at once, as before - the login's flow
  is back with the app. Such an app's retry meets the stub and a new window.
- **2 minutes later** the window ends `closed` - after the front read (design 144's, as the tab grace's: rev 3's code
  QA M, `graceAsksFront`): Chrome in front (the app's own retry tab) keeps the window under the tab grace's rule, a new
  60 s grace from now, read again at its end; unsettled reads again in 5 s; anything else or no usage access ends it
  `closed`. Without this read the grace's end would hide Chrome under a BankID login the retry started.
- **Earlier ends, as before:** the 5 minutes from the first opening (`timeout`, checked first), the screen locked
  (`locked`), the apply's `rule` (a time rule, a pause or the override, the role off) and `tightened`, a record of
  another boot or process (`stale`), and a later window's `done` or `result`. Such an event names the end even when a
  grace has run out unread (code QA L2: `locked`, not `closed` or `left`).
- **Home or another app in front:** not watched during the close grace - the app the kid returns to is in front then
  by design, and the 2 minutes bound it (Home costs at most those 2 minutes, not 60 s). The tab grace (60 s) still
  runs before ✕.
- **A new tab** from the app within the grace: straight to Chrome (the stub is off) - the window just stays, which is
  the point. A new tab through the gate (an app with androidx's plain lookup, a plain `VIEW`) opens as a second link:
  the first opening's 5 minutes, both graces reset under the window's lock, a new anchor.
- **The screen watch** moved from the anchor to the window (`LoginWindow.syncScreenWatch`, on its worker): on while a
  window is open, the close grace included, off at its end. Synced at every step that keeps the window, so a failed
  registration is tried again at the next one (code QA nit).
- **Open while a run-out grace waits for its read** (`loginWindowCountsOpen`): the plan's Chrome, `chromeStep` and the
  stub's switch read the window as open until the read answers, so an apply in between doesn't hide Chrome under a tab
  the read keeps. The read is bounded by the 5 minutes. This also closes the same gap for rev 3's tab grace.

**Fail closed across process death.** `closedSince` is in memory like the tab grace: a dead main process's record is
`stale` at the next process start and at every apply, and the 5 minutes' inexact alarm (`LoginWindowReceiver`) wakes a
process that stays dead. So a main process that dies in the close grace leaves Chrome out (with only the listed sites)
until Vibb One starts again - at once as Home in practice - or at worst until that alarm, which Android may delay as an
inexact one (code QA L3: left as it is; the same bound as rev 3's tab grace). The live process's handler timer runs to the nearest end (`windowDeadline`: the cap, the tab
grace or the close grace). The stub and Chrome follow the window as in §10: an end outside the apply switches the stub
back at once.

**Android 14-17:** no new API; `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)` for `ACTION_SCREEN_OFF` as
the anchor had it. By source, the same on 14, 15, 16 and 17.

**Tests:** `login_rules.json`'s `window` rows gain `closed_since`/`closed_after` (✕ starts the grace and replaces a
running tab grace; a check keeps it; just under and at 2 minutes; late tab events; the lock, a rule, a tightening, a
later `done` and `result`; the cap first; `stale`); `LoginBrowserTest` covers the front read at the close grace's end
(Chrome kept under the tab grace, unsure re-read, other and no access `closed`), `windowDeadline` with the close grace,
`loginWindowCountsOpen`, and source rows (the opening resets both graces under the lock; the screen watch is the
window's, none in the anchor).

**E6 gains a row** (`compat34`, `jelly36`):

| Step | What | Expected |
|---|---|---|
| h | A window from the probe's first try (stub -> gate); ✕ on Vibb One's tab; within 2 minutes the probe looks up a provider again (its helper scan) and opens a tab to the listed page, which `setTimeout`-redirects to the App Link with no gesture; then the same with no retry, and with Home pressed after ✕ | the window kept after ✕ (no `closed` in logcat); the scan finds Chrome; Chrome's tab in the probe's task with the probe as its client; the redirect hands off to the probe; at 2 minutes with the probe's tab in front "the closed grace ran out with chrome in front: the window kept". No retry, or Home: `closed` 2 minutes after ✕, Chrome hidden, `query-services` Vibb One again |
| J1 addition (rev 4) | Vipps's BankID registration: ✕ on the first tab if Vipps doesn't hand off, then retry in Vipps within 2 minutes | the retry's `START` with `pkg=com.android.chrome` from Vipps (not Vibb One), BankID back in Vipps |

**Code QA (2026-11-30, on 337ab1d70: 0H 0M 3L 5 nits, all taken).**
- **L1:** ✕ just after the tab grace ran out (its read out, or before the tick) ended `left` at once. Now ✕ wins over a
  run-out tab grace and starts the close grace (a `window` row).
- **L2:** a run-out grace caught `SCREEN_LOCKED`, `RULE` and `TIGHTENED` and reported `closed`/`left`. Now an ending
  event names the end (`done`, `result`, `locked`, `rule`, `tightened`), checked before the graces (rows).
- **L3:** a process death in the close grace is bounded by `stale` at the restart and the inexact 5 minutes' alarm;
  left as it is, said above.
- **Nits:** `loginGraceAfterFront`'s "no new grace for Vibb's tab shown again" only for `left` (a test for `closed`);
  the stale comments (the anchor's restore, `loginGraceAfterFront`, `duringApply`); the screen watch synced at every
  step, so a failed registration is retried; a refused unhide under an already open window (a second link) ends that
  window through the end path (`rule`: its `last_window`, Chrome hidden, the anchors, the stub) instead of a bare
  removal of its record - a first window's refused unhide still just removes its record; the for-result caller's
  `result` at once (above).

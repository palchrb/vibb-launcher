# Design 119b: Custom Tabs through the link gate

Status: design note, revision 2, 2026-11-30, branch `design-119b` (revision 1: bdf550109). Docs only. Launcher only,
size S: one service, one switch in the apply, no policy key, no contract, no server or PWA change. It amends design 119
§4.1 ("no `CustomTabsService`") and takes design 143's stub idea (§3.4, W27) for the login role alone. Revision 2
takes the design QA (1H 1M 4L 3 nits, §8). **The main risk is §3, not the stub**: E0 runs first.

Built 2026-11-30 on branch `custom-tabs-119b` after E0 (`docs/testing/emulator.md` §6ct) and the owner's answers (§9);
code QA 0H 0M 3L 3 nits, all taken (L1: the stub's own process `:cts`; L2: the source scan an allow-list; L3: E1
gates the release). E1-E5 and J1 owed; **E1 before any release with the stub**.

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

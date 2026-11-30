# Design 119b: Custom Tabs through the link gate

Status: design note, revision 1, 2026-11-30, branch `design-119b`. Docs only. Launcher only, size S: one service, one
line in the apply, no policy key, no contract, no server or PWA change. It amends design 119 §4.1 ("no
`CustomTabsService`") and takes design 143's stub idea (§3.4, W27) for the login role alone.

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
answers garbage. Manifest: `exported="true"`, `enabled="false"`, no permission, the main process, one filter with the
action alone and **no category**:
- no `TRUSTED_WEB_ACTIVITY_CATEGORY`, so no TWA verifies against Vibb;
- no `CATEGORY_AUTH_TAB`: `isAuthTabSupported(Vibb)` stays false, so Auth Tab callers fall back to a Custom Tab
  (avoiding design 119 L6's https failure);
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

androidx keeps one death recipient per session, dropped when the caller dies. The stub never binds Chrome's service,
never starts anything, and holds no `Intent` or `PendingIntent`. Proxying to Chrome's provider is rejected: it would
let any app drive Chrome's session (prefetch, postMessage) outside a window.

**D3 - on exactly while the gate is on and no pause or override**: the apply's existing `gateLock`
(`AppEnforcer.kt:559`). It is set in `LinkGateRuntime.afterLoop` with the gate's switch, in one
`PackageManager.setComponentEnabledSettings` call (API 33: no SDK gate) when both change. So the role service sees one
hash change, and the stub is never on with the gate off. If it were, a caller would send a tab to a Vibb with no
matching activity and crash.
- **Off in a pause or the override:** Chrome is unhidden then and offers its own provider, so callers find Chrome as
  today. The pause - design 119 ASK 2's fallback for any app the stub can't serve - stays the path proven with Vipps.
  If the stub stayed on, the gate's step 2 would turn a Custom Tab into a plain `VIEW` in Chrome's own task: an
  untested change to the escape hatch.
- **Off with a free browser** (Chrome or Firefox ticked): the gate is off, and that browser's provider serves.
- **A missed apply fails safe:** a stub left on in a pause only routes through the gate (to Chrome, step 2); one left
  off is today's behaviour until the next apply.

**D4 - the link's path: the gate as built, no change.** A Custom Tab intent with Vibb's package (session or not)
resolves to `LinkGateActivity`: `VIEW`, `https` data, `DEFAULT` added by the start, no category outside the filter
(androidx adds none). Vibb has no other activity for a non-map host. The gate runs §4.3 unchanged:
- **A login site:** a window opens. Chrome is unhidden, Vibb binds its **own** session, and Chrome's **Custom Tab**
  opens in the caller's task with the gate as its anchor (§4.4), so the window's ends keep working. A plain `VIEW`
  would lose the session and `TAB_HIDDEN`, and it would need `NEW_TASK`.
- **Anything else:** the note, and the host goes into "Stoppet nylig".
- **Extras:** the gate's intent is fresh, so the caller's `EXTRA_SESSION` binder, toolbar, buttons and partial-tab
  extras are dropped. Copied are the safe headers, the colour scheme and Auth Tab's keys, each read in a `try`.

**What a caller loses (accepted).** Its session never reaches Chrome, so `onNavigationEvent`, postMessage, engagement
signals, `validateRelationship`, partial or side-sheet tabs and custom toolbar items are gone. An app waiting for its
own `TAB_HIDDEN` hears nothing; most apps learn of the tab's end from their `onResume` or the redirect. Vipps's
callback is an https App Link that Chrome fires, so it needs no session.

**Never a free browser.** The stub adds no activity and starts nothing. Every link still meets the gate's rules, so
nothing opens that a plain `VIEW` couldn't open today. Chrome stays hidden outside a window, and a hidden package has
no provider and can't be started.

## 3. Interplay

- **androidx `getPackageName(ctx, null)`** tries only the default `VIEW http://` handler, the gate, which holds the
  role: it returns Vibb instead of null. A list with the default not ignored tries Vibb first, and the classic
  "CustomTabsHelper" scan finds Vibb as the only provider, so Vipps most likely lands on Vibb. A Chrome-only list
  with `ignoreDefault`, or a package or signature check after the lookup, fails (J1 tells).
- **AppAuth:** Vibb now counts as a browser with Custom Tabs (`useCustomTab` true), so AppAuth binds the stub and
  opens a session, and `setPackage(Vibb)` reaches the gate. The end is the same as today.
- **Element X (MAS):** session-less, no package; unchanged.
- **MSAL:** its own signature list, without Vibb, so its WebView stays; unchanged.
- **An explicit `setPackage(chrome)`:** `ActivityNotFoundException` while Chrome is hidden, as today (design 119
  §4.8). Accepted: such an app logs in during a pause (ASK 2).
- **"Custom Tab, else our WebView" apps:** they find a provider now, so their links meet the gate (the note unless
  listed) instead of their own WebView (Q2).
- **TWA apps:** with no TWA category, `TwaProviderPicker` picks the Custom Tab mode with Vibb. The gate's note unless
  the site is listed is the same end as today's plain `VIEW`. A WebView fallback stays a WebView.
- **During a window:** Chrome's provider is visible too, so a caller ranking providers by name could pick Chrome
  directly. This is design 119 §4.8's residue (`URLBlocklist *`, at most the window).
- **Chrome ticked:** the gate and the stub are off, and Chrome's provider serves, as in the owner's working run.
- **Design 143 (shelved)** needs no stub of its own. With web apps listed Chrome isn't a free browser, so this stub
  is on outside a pause. When 143 is revived:
  - its "sessions refused" gives way to D2's "accepted, ignored";
  - its W27 becomes E1-E3 and J1, plus its MSAL row;
  - its §3.4 bullet points here.
- **Vibb's own code:** the window binds Chrome by package and never asks `getPackageName`. The music app has no Custom
  Tabs (`SourceScanTest`).

## 4. Android 14-17 (by source; the rows on 14 and 16, 17 when an image is at hand)

- **Package visibility (11+):** a caller needs `<queries>` for the action (Vipps has it); one without sees no
  provider, as today.
- **Hidden packages:** a hidden package resolves no service, so outside a window and a pause Vibb is the only provider.
- **A bound service** starts no activity, so no background-start rule applies.
- **Android 15 safer intents:** the package-only intent matches the gate's filter (D4).
- **Android 16 intent redirection:** the gate's fresh intent never forwards the caller's binder.
- **The role hash:** a stub flip at a pause's edges changes it, but the holder still qualifies and keeps the role
  (E4).

## 5. Tests (lean, JVM)

- **`LoginManifestTest` (new, `UpManifestTest`'s pattern):** the stub is disabled and exported, with no permission and
  no process, and has one filter: the action, no category.
- **A source scan of `CustomTabsStub.kt`** (code only): no `startActivity`, `bindService`, `Intent(`, `PendingIntent`,
  `CHROME_PACKAGE` or network. It also joins `KidScreensEscapeTest`'s guarded list.
- **`LoginBrowserTest`'s source-order row:** `afterLoop` sets the gate and the stub in one call, the stub on
  `gateLock`.

## 6. Rows

Emulator (`compat34`, `jelly36`), role on, a site listed; a probe with `<queries>` for the action, an AppAuth sample:

| # | What | Expected |
|---|---|---|
| E1 | probe: `getPackageName(ctx, null)`, the helper scan, bind, `newSession`, `warmup`, `mayLaunchUrl`; `launchUrl` to the listed host, then `example.com` | Vibb, Vibb, bound, a session, `true`, `false`; a window (tab in the probe's task, ✕ ends `closed`); the note |
| E2 | AppAuth sample, the listed IdP | the stub bound, the tab through the gate, back in the app, `end: done` |
| E3 | probe: `setPackage(chrome)`, `isAuthTabSupported(Vibb)`; Element X's MAS login | `ActivityNotFoundException`, Chrome hidden; `false`; a window as in design 119 M4 |
| E4 | `cmd package query-services -a android.support.customtabs.action.CustomTabsService` before, in and after a pause; `dumpsys role` | Vibb; Chrome; Vibb; the browser role Vibb's throughout |
| E5 | Chrome ticked, then unticked | Chrome only; then Vibb only, the role Vibb's |
| J1 | Jelly, release RC: Vipps's BankID registration under the role, `vipps.no` and `bankid.no` listed; logcat `LinkGate\|LoginWindow\|vipps\|bankid\|ActivityTaskManager: START` | `VIEW app-eid-auth.vipps.no ... pkg=me.vibb.launcher`, a window, Chrome's tab, `api.vipps.no` to `BankIdCallbackActivity`, Chrome hidden; `last_window.end` `done` or `left` |

If J1 shows no start, Vipps wants Chrome by name (Q1). If Chrome keeps `api.vipps.no` in the tab, it won't fire the
App Link for a tab whose client is Vibb. Either way the pause is the fallback.

## 7. Owner questions

- **Q1 - Vipps still refuses Vibb in J1** (Chrome by name or signature only): BankID registration in Vipps then needs
  a pause, as ASK 2 settled. Recommendation: accept; build nothing more for it.
- **Q2 - apps that fell back to their own WebView** now meet the gate: the note, or a window for a listed site.
  Recommendation: accept. It is design 119's rule, and "Stoppet nylig" shows what to add.

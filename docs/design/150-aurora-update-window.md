# 150 - Aurora Store as the nightly updater

Status: design rev 2, 2026-11-30 (design QA taken, §9; the owner's answers of 2026-11-30 in). Launcher + server (one
setup step, one group exclusion) + contract; no migration, no policy key. Stands on emulator.md §6ct (step 0, Aurora
4.8.4, a plain DO probe on Android 14 and 16, not Vibb) and Aurora 4.8.4's source (tag `4.8.4` on GitLab
`AuroraOSS/AuroraStore`, read 2026-11-30); 15 and 17 from that source only.

## 1. The need, and the facts it stands on

The owner (2026-11-30): keep Play apps such as Vipps updated with no Google account on the kid's phone. Vipps came in
through Aurora Store (F-Droid `com.aurora.store`, anonymous login), so Aurora is its installer and update owner. Aurora
must never be visible or usable by the kid; it updates in a nightly window like Play's. Facts:
- Aurora installs silently only with both `DISALLOW_INSTALL_UNKNOWN_SOURCES` and `_GLOBALLY` lifted, its "install
  unknown apps" app-op allowed, its battery exemption (`UpdateWorker`: else notify only), Aurora as update owner and
  the target-SDK rule (`AppInstaller.canInstallSilently`: 14 >= 31, 15 >= 33, 16 >= 34, **17: `else -> false`**).
  `canInstallSilently` doesn't look at the restrictions: restricted, Aurora still downloads and commits, and the
  session waits for a tap (`status=-1`, §6ct A2).
- `UpdateWorker`: WorkManager periodic, 3 h (flex 30 min), unmetered + battery not low + idle. §6ct saw it run while
  Aurora was suspended (forced and once unforced, 01:16 device time) and kept allowed in forced deep idle (A4); a real
  night is G5's to show.
- **A stuck session lives as long as Aurora's process** (source): `SessionInstaller.enqueuedSessions` is in memory; a
  later `install()` of the same package finds it ("already queued") and commits that pending session again, and an
  enqueue of the same version from a row left `INSTALLING` re-downloads into that path. §6ct's in-window successes all
  followed a process restart (`am kill`, a forced job); what Android does with the second commit is unknown. G4 is
  the gate (§6).
- No supported way starts Aurora's worker from outside: `cmd jobscheduler run` is shell-only; Aurora's exported
  receiver is only `DeviceOwnerReceiver` (`BIND_DEVICE_ADMIN`); an activity start would show it.
- The app-op, the battery exemption and hibernation have no DPM call; Settings' switch reads "Disabled by admin" while
  Vibb's restrictions are on. Vibb's install check trusts only Play and Vibb (`WindowRelock.kt:436,611`), so each
  Aurora update of an app with no catalog pin would be blocked `outside_play` today.
- Aurora's F-Droid build never updates itself (`isSelfUpdateSupported` is false for an F-Droid-signed copy, and its
  own update is never silent): the catalog and its holds stay its only update path.

## 2. Decisions

**2.1 What the parent sets: nothing new.** Aurora is added to the catalog from F-Droid and turned on for the phone on
Device › Apps (its Tillatt: Vibb installs it, the server pins its key). Vibb treats it as **the update store** when
`com.aurora.store` is installed, signed with the catalog's pin for it (`catalogPins`, M10), allowlisted and not hidden.
No switch, no policy key; turning it off uninstalls it.

**2.2 How Vibb treats Aurora, by name, whatever its key** (`AURORA_STORE` beside `PLAY_STORE` in `play/PlayPolicy.kt`):
- Never on Home or in the drawer - in a pause neither (the owner, 2026-11-30: option B) - in `playPackageLaunchable`
  (not `AppFilter.kt`, an MIT file). In lock task's packages only during its by-hand window (§2.7).
- Suspended except in its night window (§2.3) and its by-hand window, allowlisted or not, in a pause too. A time
  lock, app group or limit doesn't touch it; the server adds it to `NEVER_GROUPED` (`app_groups.rs:43`).
- Never hidden by this rule (hidden, its jobs stop); one not allowlisted is hidden as any app.
- `enforceOnNewPackage`: Aurora (re)installed or updated -> the full plan decides, as for `PLAY_STORE`.

**2.3 The night window: one window for Play and Aurora, 01:00-05:00** (the owner, Q1). `DEFAULT_UPDATE_WINDOW` becomes
`UpdateWindow(60, 300)`: same `TrustedClock`, same rule (inside it and the screen off; screen-on ends it, screen-off
inside it resumes it), `nextEdge` also when Aurora is installed. Aurora's part opens when, all at once: the window,
a managed phone (allowlist, no override or pause), the update store verified, **Aurora the only non-system app whose
install app-op is allowed** (§2.5), and **Android 16 or lower** (`SDK_INT <= 36`, §2.8). Then Aurora is unsuspended
and both restrictions lifted (`PlayState.updateStore` in `key()`). Wi-Fi only by Aurora's own `NOT_METERED`.

**2.4 Fail closed: close first, open last.**
- `apply()` computes Aurora's part at its top and, when closed, suspends Aurora and sets both restrictions **as its
  first DPM writes**, before anything that may throw and before `lastEnforcedPlayState` (`AppEnforcer.kt:791`); the
  lift is the last write (where `applySideloadRestriction` is, :888). A throw in between leaves it closed.
- **Every screen-on** (`suspendStoreAtScreenOn`, before its `enforced.updateWindow` and `installModeActive` returns):
  on a managed phone with no override, pause or Aurora by-hand window, suspend Aurora and set both restrictions -
  unconditionally, three Binder calls.
- No stored "open" flag: any unreadable input (signer, pin, app-op, allowlist) or exception reads closed. Vibb dying
  mid-window: the next apply (start, the 05:00 edge alarm) or screen-on closes it.

**2.5 The lift's reach.** While lifted, any app with the install app-op could install. That op can only have been
allowed in a pause (the switch is "Disabled by admin" otherwise): an F-Droid client, Droid-ify or Obtainium granted
once would then update its apps silently at night, and the install check would hide them next morning. So before
opening, Vibb reads the op (`unsafeCheckOpRawNoThrow`, as `AppAccessReader`) for every non-system package that
declares `REQUEST_INSTALL_PACKAGES`; another holder keeps it closed, and the setup line says so (§2.6). Left contained
as today: a new package is hidden until allowlisted; `blockAfterInstall` blocks installs from outside the trusted set;
Android refuses a replacement under another key, and an update of an app whose update owner is another installer
needs the user (14+, apps with an owner set); the screen is off.

**2.6 Installs by Aurora, and knowing it works.**
- `trustedInstallers` = Play, Vibb, and Aurora **while verified** (both call sites): it installs from Google's servers
  under the apps' Play keys. A new app it installs (only by hand, §2.7) is hidden until allowlisted, as Play's.
  Shared-library packages it stages are checked as today (a versioned name is skipped, `onPackageInstalled`).
- **One setup step, `aurora`** (design 114, read by the phone). Server: `When::UpdateStore` = the latest installed-apps
  report lists `com.aurora.store` and the policy's allowlist has it (as `map_app_installed`). Phone, whenever Aurora is
  installed: ready = verified, its install op allowed, `isIgnoringBatteryOptimizations`, "Pause app activity if
  unused" off (`android:auto_revoke_permissions_if_unused` = `MODE_IGNORED`; hibernation after months would stop its
  jobs), and no other holder (§2.5). Its page: `APPLICATION_DETAILS_SETTINGS`, `package:com.aurora.store` only (all
  three switches are there). The login can't be read. No other new report: the app page shows each app's version.

**2.7 Aurora by hand: a Settings row behind the parent PIN** (the owner, 2026-11-30, option B). Install mode's
mechanism with a second store, not a new one: `canStartInstallMode` and its window (15 min by wall clock, elapsed
realtime and boot count, CE prefs) take a store, Play or Aurora; one at a time.
- **Row**: "Installer fra Aurora" / "Install from Aurora", under Play's, offered while the update store is verified.
  Same gate as Play's: Settings gate + the PIN again, refused unless managed, with a PIN, no time lock (its toasts).
- **What it does**: unsuspends Aurora, pins it in lock task, lifts both restrictions (a by-hand update or a first
  install needs them, as in a pause), opens it. Notification "Aurora er åpen til %1$s" / "Aurora is open until %1$s"
  with "Avslutt nå"; ends at expiry, "End now", reboot or a time lock beginning; then closed as §2.4 and Home to front.
- Uses: the anonymous login and the first install of Vipps (§3), and **Android 17's updates** (Aurora › Updates, a tap
  per app at Android's prompt). Not in the relock engine (install mode isn't: no Settings surface).

**2.8 Android 14-17.** 14, 15, 16: as above (the Jelly is on 16); any app on Play meets the target-SDK rule. **17**
(the owner, Q2, and QA): no night lift at all - `SDK_INT <= 36` in §2.3, one line to drop once an API 37 probe shows
Aurora installing silently there; updates by hand through §2.7. `setPackagesSuspended`, the user restrictions, the
app-op read and `isIgnoringBatteryOptimizations` are public on 34+, no gate. A download outside the window runs as a
foreground service and may show as "Aurora Store" in Quick Settings' active apps (13+) while the screen is on.

| Key | nb | en |
|---|---|---|
| `setup.step.aurora` | Aurora | Aurora |
| `setup.warn.aurora` | Aurora mangler tilgang | Aurora lacks access |
| `setup.how.aurora` (i) | I en pause: Aurora Store › Installer ukjente apper: På, Batteri: Ubegrenset, Sett appaktivitet på pause: Av. Ingen annen app kan ha Installer ukjente apper. | In a pause: Aurora Store › Install unknown apps: On, Battery: Unrestricted, Pause app activity if unused: Off. No other app may have Install unknown apps. |
| phone `setup_how_aurora` | Installer ukjente apper: På. Batteri: Ubegrenset. Pause hvis ubrukt: Av. | Install unknown apps: On. Battery: Unrestricted. Pause if unused: Off. |
| `settings_aurora_install_mode` | Installer fra Aurora | Install from Aurora |
| `notification_aurora_mode_title` | Aurora er åpen til %1$s | Aurora is open until %1$s |

## 3. Runbook (the build writes it to `docs/setup/aurora-store.md`)

1. PWA: Apps › add from F-Droid, `com.aurora.store`; Device › Apps › Aurora Store: Tillatt on. Vibb installs it.
2. On the phone, in a pause (or the setup hold): Oppsett › Aurora › Åpne: Install unknown apps On, App battery usage
   Unrestricted, Pause app activity if unused Off. Remove "Install unknown apps" from any other app there.
3. Vibb's Settings › Installer fra Aurora (PIN): Anonymous login; install the app (Vipps); confirm Android's prompt.
   Leave Aurora's update settings at their defaults (auto-update on, 3 h).
4. PWA: tick the new app. Updates then come at night, on Wi-Fi (Android 17: step 3's row, Updates, by hand).

## 4. Build

Launcher: `PlayPolicy.kt` (`AURORA_STORE`, the window, `updateStoreVerified`, `auroraOpen`, the store in install
mode, `playPackageLaunchable`), `PlayRuntime.kt` (state, `nextEdge`, screen-on, the second store), `AppEnforcer`
(close first / open last, suspension, `enforceOnNewPackage`, lock-task packages), the Settings row,
`WindowRelock.kt` (trusted set), the setup step, its reading and page. Server: the `aurora` step (`setup_status.rs`,
words), `NEVER_GROUPED`. `contracts/core/setup_steps.json`. Notes: push-and-play.md "Play" (window and install mode),
setup-status.md, `docs/setup/aurora-store.md`.

## 5. Tests

- `PlayPolicyTest`: 01:00-05:00 edges (the spring-forward night is 3 h, the autumn one 5 h); Aurora open only with
  every §2.3 input, closed when any one is missing or unreadable, closed on SDK 37; never launchable (a pause too);
  `key()` with `updateStore`; install mode with each store (one at a time, the same refusals).
- An apply that throws after `lastEnforcedPlayState` is recorded leaves Aurora suspended and the restrictions on (a
  fake DPM records the write order). Screen-on closes with `enforced.updateWindow` false and in Play's install mode.
- The other-holder read: Aurora alone opens; another non-system holder closes; a system app is skipped.
- `blockAfterInstall`: an update with installer Aurora passes when verified, blocks when not.
- Server: the step's rule and words, `NEVER_GROUPED`, the contract both sides.

## 6. Emulator rows (owner's OK first; jelly36 = 16, compat34 = 14; 17 when an API 37 image exists)

- **G1 setup** (14, 16): Vibb provisioned, Aurora from the catalog, §3; Fossify Calculator v9 by hand. After: it is
  hidden until ticked, no relock block; Aurora not listed (a pause too), suspended; the step ready, and not ready with
  each switch undone or a second app given the op. `dumpsys package com.aurora.store`: its exported activities, share
  targets and widgets, each checked unreachable while suspended.
- **G2 the window** (14, 16): v10 pending, screen off, clock to 00:55; at 01:00 restrictions off, Aurora unsuspended;
  v10 silently, no block; screen on -> closed within a second; 05:00 closes it screen-off; a second holder keeps it shut.
- **G3 fail closed**: `am kill` Vibb inside the window, screen on -> closed at its restart.
- **G4 the gate - a stuck session in a living process**: v10 found and committed at 00:40 with the restrictions on
  (`status=-1`), Aurora's process **left alive** (no `am kill`, no forced job), the clock past 01:00: does the
  in-window run install? If not, design 150 stops before build and goes back to the owner (the candidate: Vibb's DNS
  filter refusing Aurora's lookups outside the window by uid - new machinery, its own design).
  **Result (2026-11-30, emulator.md §6cu; 16 three times, 14 once, a plain DO probe): FAIL.** Window opened with
  Aurora's pid unchanged: Android doesn't retry the pending session, and no in-window run comes - after each
  `UpdateWorker` run its JobScheduler job was gone (WorkManager still counts it scheduled; back only at a start it reads
  as a force stop: `am kill`, `am force-stop`), so v10 stayed out. A second commit of the same session (Aurora's
  `already queued`, here by a tap in Aurora) installs silently once the restrictions are lifted (`status=0`, 3/3). So
  design 150 goes back to the owner, as above.
- **G5 a real night on the Jelly** (owner's hands): an Aurora-owned app with an update waiting; next morning the
  version in the PWA, `dumpsys jobscheduler` history. Again after a week (the anonymous login holds).
- **G6 by hand** (16): Settings › Installer fra Aurora: PIN, Aurora opens pinned, an update by hand goes in; "End now",
  expiry and a time lock end it, closed after.

## 7. Owner questions

None open: Q1 (one 01:00-05:00 window), Q2 (Android 17 by hand) and Q3 (option B, the Settings row) answered
2026-11-30. G4 can still send it back (§6).

## 8. Not done, and why

No "Oppdatert <dato>" line (the version shows); Aurora's notifications not denied (suspension hides them, and every
screen-on closes it); no change to Play's install mode beyond taking a store.

## 9. Design QA (rev 1 -> rev 2)

0 High, 4 Medium, 7 Low, 3 nits, all taken. M1: close first / open last and an unconditional screen-on close (§2.4).
M2: the other-holder read (§2.5). M3: the source read - the stuck session lives with the process; §1 softened, G4 the
gate. M4: option B decided by the owner (§2.7). L1 hibernation in the step; L2 allowlisted and not hidden; L3 the
step's page and server rule; L4 `NEVER_GROUPED`, `playPackageLaunchable`; L5 no notification deny; L6 G1's exported
components, the active-apps footer; L7 no self-update, shared libraries, the 3 h spring night. Q2's refinement: no
lift on 17. Nits: the warn line, the runbook's switches, §2.5's ownership sentence.

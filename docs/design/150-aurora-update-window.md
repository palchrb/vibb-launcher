# 150 - Aurora Store as the update store, by hand

Status: design rev 3, 2026-11-30 - **cut to option A by the owner after G4 failed** (emulator.md §6cu): updates by hand
only, through a PIN-gated Settings row. No night window for Aurora, no restriction lift at night, Play's window
unchanged (02:00-04:00). Rev 2's night window, its 01:00-05:00 widening, the other-holder read (QA M2), the battery
and hibernation requirements and G2/G5 are gone; §9 keeps the history. Launcher + server (one setup step, one PIN
entry, one group exclusion) + contract; no migration, no policy key. Stands on emulator.md §6ct and §6cu (Aurora
4.8.4, a plain DO probe on Android 14 and 16, not Vibb) and Aurora 4.8.4's source (tag `4.8.4` on GitLab
`AuroraOSS/AuroraStore`, read 2026-11-30); 15 and 17 from that source and the AOSP sources only.

## 1. The need, and the facts it stands on

The owner (2026-11-30): keep Play apps such as Vipps updated with no Google account on the kid's phone. Vipps came in
through Aurora Store (F-Droid `com.aurora.store`, anonymous login), so Aurora is its installer and update owner. Aurora
must never be visible or usable by the kid. Facts:
- Aurora installs only with both `DISALLOW_INSTALL_UNKNOWN_SOURCES` and `_GLOBALLY` lifted and its "install unknown
  apps" app-op allowed; without a tap only with its battery exemption, Aurora as update owner and the target-SDK rule
  (`AppInstaller.canInstallSilently`: 14 >= 31, 15 >= 33, 16 >= 34, **17: `else -> false`** - Android's prompt per app).
- **No unattended path (G4, §6cu, 14 and 16):** Aurora's `UpdateWorker` runs whatever the restrictions, commits a
  session that then waits for a tap; lifting the restrictions later installs nothing - Android doesn't retry the
  pending session, and after each run the `UpdateWorker` job is gone from JobScheduler (WorkManager still counts it
  scheduled) until a start it reads as a force stop. Only a second commit of the same session (a tap in Aurora, its
  `already queued` path) installs, silently, once the restrictions are lifted. Hence option A.
- The app-op has no DPM call; Settings' switch reads "Disabled by admin" while Vibb's restrictions are on, so it is set
  in a pause (or the setup hold).
- Vibb's install check trusted only Play and Vibb (`WindowRelock.kt:436,611`), so each Aurora update of an app with no
  catalog pin was blocked `outside_play`.
- Aurora's F-Droid build never updates itself (`isSelfUpdateSupported` is false for an F-Droid-signed copy): the
  catalog stays its only update path.

## 2. Decisions

**2.1 The update store: nothing new to set.** Aurora is added to the catalog from F-Droid and turned on for the phone on
Device › Apps (Tillatt: Vibb installs it, the server pins its key). Vibb treats it as **the update store** when
`com.aurora.store` is installed, signed with the catalog's pin for it (`catalogPins`, M10) and allowlisted, not
relock-blocked (so not hidden). No switch, no policy key; turning it off uninstalls it.

**2.2 How Vibb treats Aurora, by name, whatever its key** (`AURORA_STORE` beside `PLAY_STORE` in `play/PlayPolicy.kt`):
- **Never on Home or in the drawer**, a pause included (the owner's B): `playPackageLaunchable` (not `AppFilter.kt`, an
  MIT file).
- **Suspended whenever the phone has an allowlist, except in its by-hand window (§2.3) - in a pause and the setup hold
  too.** Decided: the pause exists so a broken phone works fully; Aurora is a whole app store, gives a broken phone
  nothing, and unsuspended in a pause any allowed app could open it with an explicit intent. It is the owner's
  explicit exception to the standing rule on restrictions (launcher/CLAUDE.md), like the call rules. The parent opens
  it through §2.3 only, which is refused in a pause; Android's App info page for it (§2.6) works suspended.
- Not hidden by this rule; one not allowlisted is hidden as any app. Never pinned in lock task outside §2.3.
- **Never in an app group** (the server's `NEVER_GROUPED`, the launcher's `neverGrouped`); a time lock suspends it as
  every app, and a lock that begins ends §2.3's window.
- `enforceOnNewPackage`: Aurora (re)installed or updated -> the full plan decides, as for `PLAY_STORE` (a fresh install
  in a pause is suspended at once).

**2.3 Aurora by hand: a Settings row behind the parent PIN** (the owner, option B, then A). Install mode's mechanism with
a second store, not a new one: one window in CE prefs `play_state` (15 min by wall clock, elapsed realtime and boot
count) with its store, Play or Aurora; **one at a time** - the other's row says "Play er åpen – avslutt den først".
- **Row**: "Installer fra Aurora" / "Install from Aurora", under Play's, shown while the update store is verified. Same
  gate as Play's: Settings gate + the PIN again (shared lockout), refused unless managed (an allowlist, no pause), with
  a PIN, no time lock. Its own PIN entry `aurora_mode`, so the security log says Aurora, not Play.
- **What it does**: unsuspends Aurora, pins it **and the system package installer** in lock task (a first install, and
  every update on 17, goes through Android's confirmation, which lock task would refuse otherwise), lifts both
  restrictions, opens Aurora. Notification "Aurora er åpen til %1$s" / "Aurora is open until %1$s" with "Avslutt nå",
  on install mode's channel.
- **Ends** at expiry, "Avslutt nå", reboot, a time lock beginning, a pause beginning, or Aurora no longer verified;
  then closed (§2.4) and Home to front (not for a lock or a pause: their own screen comes).
- Uses: the anonymous login, the first install of Vipps, and every update (Aurora › Updates; on 14-16 silent, on 17 a
  tap per app at Android's prompt). Not in the relock engine (install mode isn't: no Settings surface); the install
  check covers it (§2.5).

**2.4 Fail closed: close first, open last** (design QA M1's lesson - the close never waits for a later apply to
succeed).
- **The close** (`AuroraStore.close`) reads, then writes only what is open: Aurora and the package installer off lock
  task's list, Aurora suspended (with an allowlist), both restrictions on (outside a pause - the pause lifts them).
- `apply()` reads the window at its top and, when it isn't open (a pause counts as closed), closes **as its first DPM
  writes**, before anything that may throw. The lift comes near the pass's end (`applySideloadRestriction`), and only
  while the window still reads open then (an "Avslutt nå" during the pass wins).
- A window cut short inside `apply()` (a lock, a pause, unverified) closes at once, there, before the rest of the pass.
- "Avslutt nå" closes synchronously before its background apply.
- **Every screen-on** (beside `suspendStoreAtScreenOn`) and **the first unlock after a boot**
  (`Application.initUnlocked`, the first moment the window's CE prefs can be read - a screen-on before the unlock
  can't read them): outside Aurora's window the close runs (in a pause without the restrictions). Nothing to write in
  the usual case. Catches an expiry whose alarm or apply didn't run (Vibb killed), and a reboot inside the window (the
  stored window reads closed by the boot count), before the first apply.
- No other stored "open" flag: an unreadable signer, pin or allowlist reads unverified, and the window then closes.

**2.5 The lift's reach, and why no other-holder check.** For up to 15 minutes the two restrictions are off device-wide:
any app with the install app-op could install. That is fine for a by-hand window: the parent is holding the phone;
with kiosk on only Aurora and the package installer are pinned; the op can only have been given to another app in a
pause; whatever another installer puts in is blocked by the install check (`blockAfterInstall`: not from Play, Vibb or
the verified update store -> `outside_play`, hidden whatever the allowlist says, shown to the parent), an app with a
catalog pin must keep its key, and Android refuses a replacement under another key. A pause lifts the same two for
2 hours already.

**2.6 Installs by Aurora, and knowing it works.**
- `trustedInstallers` = Play, Vibb, and Aurora **while verified** (both call sites): it installs from Google's servers
  under the apps' Play keys. A new app it installs is hidden until allowlisted, as Play's.
- **One setup step, `aurora`**, required, counted, read by the phone: Aurora's "install unknown apps" app-op is
  `MODE_ALLOWED` (`unsafeCheckOpRawNoThrow`, as `AppAccessReader`; a throw is unreadable). It applies when
  (`update_store`) the installed apps list `com.aurora.store` and the allowlist has it - the server from the latest
  report, the phone from the same set. Its page: `APPLICATION_DETAILS_SETTINGS`, `package:com.aurora.store`.
  Its warning line sits on Device › Apps at `#allowed`, where Aurora is ticked.
- **Dropped from rev 2:** the battery exemption (Aurora's background job no longer matters: without it Aurora only
  notifies, and a suspended app's notifications are hidden) and "Pause app activity if unused" (hibernation revokes
  runtime permissions and stops background work; the install op is an app-op, not a runtime permission, and opening
  Aurora by hand wakes it).

**2.7 Android 14-17.** One path on all four: by hand. 14-16 install silently once Aurora is in front and the
restrictions are lifted (§6ct, §6cu on 14 and 16); 17 asks per app (`canInstallSilently` is false there) - the pinned
package installer shows that prompt. `setPackagesSuspended`, the user restrictions, `unsafeCheckOpRawNoThrow` and
lock-task packages are public on 34+, no version gate. The package installer is resolved from
`PackageInstaller.ACTION_CONFIRM_INSTALL`, system apps only (14-17 all declare it).

| Key | nb | en |
|---|---|---|
| `setup.step.aurora` | Aurora | Aurora |
| `setup.warn.aurora` | Aurora mangler tilgang | Aurora lacks access |
| `setup.how.aurora` (i) | I en pause: Aurora Store › Installer ukjente apper: På. | In a pause: Aurora Store › Install unknown apps: On. |
| phone `setup_how_aurora` | Installer ukjente apper: På. | Install unknown apps: On. |
| `settings_aurora_install_mode` | Installer fra Aurora | Install from Aurora |
| `settings_aurora_install_mode_summary` | Åpner Aurora i 15 minutter. | Opens Aurora for 15 minutes. |
| `notification_aurora_mode_title` | Aurora er åpen til %1$s | Aurora is open until %1$s |
| `toast_install_mode_other_open` | %1$s er åpen – avslutt den først. | %1$s is open - end it first. |
| `toast_aurora_mode_not_needed` | Avslutt pausen først. | End the pause first. |
| security log | installering fra Aurora startet | Aurora install mode started |

## 3. Runbook (`docs/setup/aurora-store.md`)

1. PWA: Apps › add from F-Droid, `com.aurora.store`; Device › Apps › Aurora Store: Tillatt on. Vibb installs it.
2. On the phone, in a pause (or the setup hold): Oppsett › Aurora › Åpne: Install unknown apps On.
3. Vibb's Settings › Installer fra Aurora (PIN): Anonymous login; install the app (Vipps); confirm Android's prompt.
4. PWA: tick the new app. Updates: step 3's row now and then, Aurora › Updates.

## 4. Build

Launcher: `PlayPolicy.kt` (`AURORA_STORE`, `InstallStore`, `updateStoreVerified`, install mode with a store,
`playPackageLaunchable`), `PlayRuntime.kt` (the store in the window, the screen-on close), `play/AuroraStore.kt`
(verified, the close, the op read), `EnforcementPlan` (suspension, pins), `AppEnforcer` (close first / open last,
`enforceOnNewPackage`), `ParentPin` (`AURORA_MODE`), the Settings row, `WindowRelock.kt` (trusted set), the setup step,
its reading and page. Server: the `aurora` step (`setup_status.rs`, words), `Entry::AuroraMode` (`parent_pin.rs`,
words), `NEVER_GROUPED`. `contracts/core/setup_steps.json`. Notes: push-and-play.md "Play", setup.md,
setup-status.md, `docs/setup/aurora-store.md`.

## 5. Tests

- `PlayPolicyTest`: `updateStoreVerified` (each input missing or unreadable reads false); never launchable (a window
  too); `key()` with the Aurora window; install mode with each store (one at a time, the same refusals).
- `EnforcementPlanTest`: Aurora suspended with an allowlist, a pause included; unsuspended and pinned with the package
  installer only in its window; never pinned otherwise though allowlisted.
- `blockAfterInstall`: an update with installer Aurora passes when trusted, blocks when not.
- Server: the step's rule and words, `Entry::AuroraMode`'s wire and log line, `NEVER_GROUPED`, the contract both sides.

## 6. Emulator rows (owner's OK first; jelly36 = 16, compat34 = 14; 17 when an API 37 image exists)

- **G1 setup** (14, 16): Vibb provisioned with kiosk on, Aurora from the catalog, §3 steps 1-2 (App info's "Install
  unknown apps" reachable for the suspended Aurora in a pause). After: Aurora not listed (a pause too), suspended; the
  step ready, and not ready with the switch undone. `dumpsys package com.aurora.store`: its exported activities, share
  targets and widgets, each unreachable while suspended.
- **G2 by hand** (14, 16): Settings › Installer fra Aurora, PIN: Aurora opens pinned; the anonymous login; Fossify
  Calculator v9 installed (Android's prompt shown in lock task), then v10 by hand (no prompt on 14/16); no relock block.
  "Avslutt nå", expiry and a time lock each end it: Aurora suspended, both restrictions on, Home in front.
- **G3 fail closed**: `am kill` Vibb inside the window, the clock past its end, screen on -> closed before any apply.
- **G4 (rev 2's gate) - result 2026-11-30, emulator.md §6cu: FAIL** - the reason for this rev (§1).

## 7. Owner questions

None open: Q1-Q3 of rev 2 are moot or kept (B: never listed, the Settings row); A chosen 2026-11-30 after G4.

## 8. Not done, and why

No night window for Aurora (G4); Play's window and install mode unchanged beyond taking a store; no "Oppdatert <dato>"
line (the app page shows each app's version); Aurora's notifications not denied (suspension hides them); the window is
not in the status report's `install_mode` (Play's) - the PIN event logs its start and planned end; install mode's
notification channel keeps its name. An app Aurora installed that is also in the F-Droid catalog: the server's one
source per package (`toggle_app`'s `from_play`) and the launcher's `catalogUpdateBlockedByPlay` look only at Play, so its
catalog row can be ticked and Vibb's catalog update of the Aurora-owned copy then fails at Android (another key; on 14+
Aurora as update owner) and is reported as an install failure - left so (a Play app rarely ships the same package on
F-Droid).

## 9. History

Rev 1 -> rev 2 (design QA 0 High, 4 Medium, 7 Low, 3 nits, all taken): M1 close first / open last and an unconditional
screen-on close (kept, §2.4); M2 the other-holder read (dropped in rev 3: no unattended lift, §2.5); M3 the stuck
session - G4 the gate, which failed; M4 option B (kept). Rev 2 -> rev 3: the owner's A after G4 (2026-11-30); the
night window, Play's 01:00-05:00 widening, the battery and hibernation requirements, the other-holder read and G2/G5
dropped; the package installer pinned in the window; Aurora suspended in a pause decided (§2.2).

## 10. Code QA (2026-11-30, 0 High, 1 Medium, 5 Low, 4 nits, all fixed)

M1: a reboot inside the window left the lift, Aurora unsuspended and its pins until the first apply (the screen-on
close can't read CE prefs before the unlock) - the close runs at `initUnlocked` and also drops Aurora and the package
installer from lock task's list (§2.4). L1: a pause closes at `apply()`'s top and at screen-on (Aurora suspended, the
restrictions left to the pause). L2: the lift re-reads the window. L3: the package installer is the one system package
declaring the confirmation, never `android`'s resolver (`onlyInstaller`); none -> nothing extra pinned. L4: Aurora
unverified mid-window brings Home to the front after the pass. L5: `AuroraStoreScanTest` pins the close's place, the
lift's re-read, the unlock and screen-on closes and both trusted-installer sites. Nits: `ClockFormatTest` pins both
titles; the Settings row verifies off the main thread; both rows keep their sub-line; the F-Droid overlap noted in §8.

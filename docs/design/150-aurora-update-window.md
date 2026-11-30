# 150 - Aurora Store as the nightly updater

Status: design rev 1, 2026-11-30. Launcher + server (one setup step) + contract; no migration, no policy key. Stands on
emulator.md §6ct (step 0, Aurora 4.8.4, a plain DO probe on Android 14 and 16, not Vibb); 15 and 17 read from Aurora's
source only.

## 1. The need, and the facts it stands on

The owner (2026-11-30): keep Play apps such as Vipps updated with no Google account on the kid's phone. Vipps came in
through Aurora Store (F-Droid `com.aurora.store`, anonymous login), so Aurora is its installer and update owner. Aurora
must never be visible or usable by the kid, and should update in a nightly window like Play's. From §6ct:
- Aurora installs silently only with both `DISALLOW_INSTALL_UNKNOWN_SOURCES` and `_GLOBALLY` lifted, its own "install
  unknown apps" app-op allowed, its battery exemption, and the target-SDK rule (14: >= 31, 15: >= 33, 16: >= 34;
  **17: never in 4.8.4**). Restricted, an update stays a pending prompt (`status=-1`), abandoned at Aurora's next start.
- `UpdateWorker` is a WorkManager periodic job, 3 h (flex 30 min), unmetered + battery not low + idle. It runs while
  Aurora is suspended (check, download, then the install waits); in deep Doze too, battery-exempt. An overdue run
  starts as soon as Aurora's process does (its hourly `CacheWorker` starts it).
- The app-op and the battery exemption have no DPM call; the Settings switch reads "Disabled by admin" while Vibb's
  restrictions are on. Vibb's install check trusts only Play and Vibb (`WindowRelockPlan.kt:222-238`,
  `WindowRelock.kt:436,611`), so each Aurora update of an app with no catalog pin would be blocked `outside_play` today.

## 2. Decisions

**2.1 What the parent sets: nothing new.** Aurora is added to the catalog from F-Droid (`com.aurora.store`) and ticked
for the phone, as any catalog app: Vibb installs it, the server pins its key. Vibb treats it as **the update store**
when `com.aurora.store` is installed **and** signed with the catalog's pin for that package (`catalogPins`, M10). No
switch, no policy key: the tick is the parent's choice, untick uninstalls it. On the server Aurora stays an ordinary
catalog row (its "Tillatt" means it may run); the only server addition is §2.6's setup step.

**2.2 How Vibb treats Aurora** (one constant `AURORA_STORE` beside `PLAY_STORE` in `play/PlayPolicy.kt`):
- **By name, whatever its key:** never on Home, in the drawer or in lock task's packages, allowlisted or not - except
  in the drawer while a pause or override is open (as the Play Store, design 28: the parent's setup and manual use).
  Suspended outside its window and the pause, also when allowlisted; a time lock, app group or limit doesn't touch it
  (its suspension follows only this rule). Never hidden by this rule (hidden, its jobs stop); an unallowlisted
  Aurora is hidden as any app.
- `enforceOnNewPackage`: Aurora (re)installed or updated -> the full plan decides, as for `PLAY_STORE`.
- Its `POST_NOTIFICATIONS` denied with `setPermissionGrantState` (the update went through denied, §6ct): nothing of
  Aurora's reaches the shade at screen-on, even before the re-suspend.

**2.3 The window: one shared window, 01:00-05:00.** `DEFAULT_UPDATE_WINDOW` becomes `UpdateWindow(60, 300)` for Play
and Aurora alike: same `TrustedClock`, same rule (`updateWindowActive`: inside it and the screen off; screen-on ends
it, screen-off inside it resumes it), same boundary alarm (`nextEdge` also when the update store is installed). In the
window, on a managed phone (allowlist, no override), with the update store verified:
- Aurora is unsuspended and `applySideloadRestriction` lifts both restrictions: `blockSideloading = !overrideActive &&
  !auroraWindow`, `auroraWindow = play.updateWindow && updateStoreVerified`. `PlayState` gains `updateStore` (in `key()`).
- **Screen-on** closes it synchronously in the receiver (`suspendStoreAtScreenOn` grows: suspend Aurora, set both
  restrictions) before the full apply - the kid's Android PIN stands between anyway.
- **A time lock / bedtime** doesn't close it (the screen is off), as for Play. **A pause** lifts everything already.
- **Fail closed**: the lift is recomputed on every apply from the live state; an unreadable signer, a missing pin, an
  exception -> restrictions on, Aurora suspended. Vibb dying mid-window leaves the DPM state as it was; the next apply
  (process start, the 05:00 edge alarm, screen-on's restart of HOME) closes it. No stored "window open" flag.
- **Wi-Fi only**: Aurora's own `NOT_METERED` constraint; Vibb adds nothing (a hotspot marked metered gets no update).

**2.4 A check inside the window.** No supported way starts Aurora's worker from outside: `cmd jobscheduler run` is
shell-only, WorkManager's receivers are not exported (or need `DUMP`), and an activity start would show Aurora on
screen; `MY_PACKAGE_UNSUSPENDED` starts it only if Aurora listens (not relied on). So the window's length does it: a run just before 02:00 (02:00-04:00)
spends the period and the next falls after 04:00 - a lost night, and a bank app can refuse an old version. With 4 h >= 3 h + the
30 min flex, the next run after any run outside the window falls inside it (the hourly `CacheWorker` re-registers it
and an overdue run starts at once, §6ct). Longer for Play costs nothing visible (screen off). Vibb's own self-update
keeps 02:00-05:00.

**2.5 The lift's global effect.** For up to 4 h at night, screen off, any app holding the "install unknown apps"
app-op could install. That op can only have been allowed in a pause (the switch is "Disabled by admin" otherwise),
so it is the parent's own grant. Contained without new code: a new package is hidden and suspended until allowlisted;
`blockAfterInstall` blocks any install from an installer outside the trusted set; Android refuses a replacement under
another key, and from 14 an update by a non-owner needs the user (update ownership); the screen is off.

**2.6 Installs by Aurora, and knowing it works.**
- `trustedInstallers` = Play, Vibb, and Aurora **while verified** (both call sites). Aurora installs from Google's
  servers under the apps' own Play keys, as trustworthy as Play's installs; a new app it installs (only by hand, in a
  pause - auto-update touches only installed apps it owns) is hidden until allowlisted, as Play's install mode.
- **One setup step, `aurora`** (design 114; read by the phone, `StepWhen.UPDATE_STORE`: only while the update store
  is verified): ready = Aurora's `android:request_install_packages` op allowed (`unsafeCheckOpRawNoThrow`, as
  `AppAccessReader`) and `isIgnoringBatteryOptimizations(com.aurora.store)`. Its pages are Aurora's own
  (`MANAGE_UNKNOWN_APP_SOURCES`, then `APPLICATION_DETAILS_SETTINGS`, `package:com.aurora.store`). Not done, it is
  the step's one orange line - updates would otherwise stop with no sign. The login can't be read (§3 covers it).
- **No new report**: the report already carries each app's installer and version, and the app page shows the version.

Copy (setup step; checked against "Words in the UI"):

| Key | nb | en |
|---|---|---|
| `setup.step.aurora` | Aurora | Aurora |
| `setup.warn.aurora` | Aurora oppdaterer ikke | Aurora isn't updating |
| `setup.how.aurora` (i) | I en pause: Aurora Store › Installer ukjente apper: På, og Batteri: Ubegrenset. | In a pause: Aurora Store › Install unknown apps: On, and Battery: Unrestricted. |
| phone `setup_how_aurora` | Installer ukjente apper: På. Batteri: Ubegrenset. | Install unknown apps: On. Battery: Unrestricted. |

**2.7 Android 14-17.** 14, 15, 16: as above (the Jelly is on 16); the target-SDK rule is met by any app on Play
(Play requires a recent target). **17**: Aurora 4.8.4 only notifies, so no update happens in the window. Vibb keeps
the same rule there (no SDK branch: the night stays harmless - screen off, notifications denied - and an Aurora
release that adds 17 works with no Vibb change); updates on 17 go by hand in a pause (Aurora in the drawer, Update,
a tap per app). No PWA line for it. `setPackagesSuspended`, the user restrictions, `setPermissionGrantState`, the
app-op read and `isIgnoringBatteryOptimizations` are public on 34+ with no version gate.

## 3. Runbook (the build writes it to `docs/setup/aurora-store.md`)

1. PWA: Apps › add from F-Droid, `com.aurora.store`; tick it for the phone. Vibb installs it.
2. On the phone, in a pause (or the setup hold): open Aurora from the drawer; its onboarding: Anonymous login.
3. Android Settings › Apps › Aurora Store: Install unknown apps: On; App battery usage: Unrestricted (the setup
   step's "Åpne" opens both pages).
4. In Aurora, install the app (Vipps); confirm Android's install prompt. Leave Aurora's update settings at their
   defaults (auto-update on, 3 h).
5. End the pause; tick the new app in the PWA. Updates then come at night, on Wi-Fi.

## 4. Build

Launcher: `PlayPolicy.kt` (`AURORA_STORE`, the window, `updateStoreVerified(signers, pin)`, `auroraSuspended`,
`sideloadBlocked`, `PlayState.updateStore`), `PlayRuntime.kt` (`state`, `nextEdge`, screen-on), `AppEnforcer`
(suspension, `applySideloadRestriction`, the notification deny, `enforceOnNewPackage`), `AppFilter`/lock-task
packages, `WindowRelock.kt` (trusted set), setup step + reading. Server: the `aurora` step (`setup_status.rs`, words).
`contracts/core/setup_steps.json`. Notes: push-and-play.md "Play", data-model none, setup-status.md.

## 5. Tests

- `PlayPolicyTest`: 01:00-05:00 edges; Aurora suspended outside the window / unsuspended in it only when verified and
  managed / in a pause; `sideloadBlocked` for each case (override, window+verified, window+unverified, screen on);
  `key()` changes with `updateStore`.
- `updateStoreVerified`: pin missing, other key, matching key. A listing test: Aurora allowlisted is never on Home or
  in the drawer, in the drawer during a pause.
- `RelockBlockTest`/`blockAfterInstall`: an update with installer Aurora passes when verified, blocks when not.
- Server: the step's rule and words (`setup_status` tests, i18n), the contract file both sides.

## 6. Emulator rows (owner's OK first; jelly36 = 16, compat34 = 14; 17 when an API 37 image exists)

- **G1 setup** (14, 16): Vibb provisioned, Aurora from the catalog, §3 in the setup hold; Fossify Calculator v9 by
  Aurora. After the pause: Calculator hidden until ticked, no relock block; Aurora not listed, suspended, notifications
  denied; the step reads ready, and not ready with the battery exemption removed.
- **G2 the window** (14, 16): v10 pending, screen off, clock to 00:55; at 01:00 restrictions off and Aurora
  unsuspended (`dumpsys device_policy`, `dumpsys package`), v10 installs silently, no block; screen on -> both back
  within a second; 05:00 closes it with the screen off.
- **G3 fail closed**: `am kill` Vibb inside the window, screen on -> restrictions back at its restart.
- **G4 a run before the window**: Aurora's run at 00:50 (clock moved), then the window: the next run lands inside.
- **G5 a real night on the Jelly** (owner's hands): an Aurora-owned app with an update waiting; next morning the
  version in the PWA; `dumpsys jobscheduler` history. Repeated after a week (the anonymous login still works).

## 7. Owner questions

1. **One window 01:00-05:00 for Play and Aurora** (recommended: the only way the 3 h period always lands a run in it)
   - or keep 02:00-04:00 and accept a missed night now and then.
2. **Android 17: same rule, updates by hand in a pause** until Aurora supports it (recommended) - or no lift on 17.

## 8. Not done, and why

No "install mode" for Aurora (a pause covers the rare manual use); no "Oppdatert <dato>" line (the version shows);
no report of other apps holding the install app-op (§2.5 contains them); no change to Play's install mode.

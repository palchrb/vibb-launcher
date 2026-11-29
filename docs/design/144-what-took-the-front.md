# 144 - What took the glance's front: every cover, every signal, and the one rule

Status: design rev 10, 2026-11-29 (PLAN 1p), branch `glance-rev5`; built 2026-11-29 (the build corrected §7.5's
wording after §6.6: 16's emergency dialer and Google's SOS don't survive a screen-off stop - no logic change; the
pairing is by order, §7.2). Rev 10 takes the focused QA of rev 9's
closed rule (1f455d7a3: 1H 2M 4L, all taken; §13.1); rev 9 took rev 8's QA and restated the fold as one closed rule
(§7.2); rev 8 took rev 7's
(77757734d), rev 7 took rev 6's (0fa3cb6a2), rev 6 took rev 5's (f7430c149: 4H 6M 5L - every kind of read
gets a fence) and the owner's choices of 2026-11-29. Rev 5
was built around the owner's simpler goal of 2026-11-29 (below); rev 4 (merged as 8458d4644) is kept as evidence - its
measurements (§6), the inventory (§3), the signals (§4) and the AOSP path (§12) stand as written, its design and
questions moved to §13.2. Rev 4 had the design QA's 3H 5M 6L of rev 3 all taken (§13.4); rev 3 was the whole review,
rev 2 the usage-events classifier.

The owner (2026-11-29, translated): Android's PIN does all the security; the glance is only a face. Its one job:
whenever Android's own bare lock screen would be what is visible, the glance is shown instead. Anything else in front
- SOS, the emergency dialer, alerts, calls, alarms, an allowed app's own screen over the lock (a clock's timer, an
alarm) - is left alone until it leaves; then, if the bare keyguard is in front, the glance comes back ("Det er vel ikke
mange ikke-legitime ting som vises her"). The camera block over the lock stays. Usage access becomes required on every
phone. One exception: right after a power-button wake an SOS gesture may still be under way, so the short wait there
stays. And the worry rev 5 must answer head-on: "can Android's bare lock screen come to the front without us seeing it
in code - e.g. when a call ends?" (§5).

Marks: **[aosp14]** / **[aosp16]** read in `android.googlesource.com` (`android14-release`, `android16-qpr1-release`;
`frameworks/base` unless named); **[docs]** developer.android.com; **[sdk]** `platforms/android-37.0/data/api-versions.xml`;
**[gate]** `docs/testing/emulator.md` §6cl; **[meas]** this design's measurements (`docs/testing/emulator.md` §6cm,
§6cp); **[code]** this repo at b0b1bf49a (rev 4's citations: 64eb5bcc8); **[assumed]** not checked;
**[estimate]** a judgement, not measured. The Jelly Star runs Android 16; 15 and 17 have no image here.

## 0. Short answer

- **The one rule (§7.1):** while our lock is LOCKED, Android is locked and the screen is on - *is the bare keyguard in
  front, settled?* Then the glance. Anything else: leave it, and look again when it leaves. Before it, as today:
  Android open (leave or wait, the relock backstop), our own screens (the pad's ask, our call screen) and a live call
  (a guard for the whole call). One exception: a bare keyguard read within 3 s of a screen-on that no power change
  explains waits for that window's end and reads again (rev 4's Q6).
- **"Bare keyguard", precisely:** nothing in front. With the keyguard showing and not occluded WM holds a sleep token
  and every activity is paused and stopped [aosp14 `KeyguardController.java:538-545`; aosp16 `:579-586`]. So when the
  newest resumed activity (not ours) was stopped while the screen was lit, the bare keyguard is in front; while it
  isn't, it shows over the lock and is left alone (a PAUSED is not leaving). `BlockedAppActivity`,
  which can never show over the lock, counts as nothing - a loss to it alone settles on its RESUMED and one more read
  (~0.2-0.3 s of Android's lock at a Jelly plug-in, as today). **Doubt never starts the glance**: an unsettled or late
  read means no start - with one exception, the screen-off's lock-up from an unlocked phone, which stays synchronous and
  first and decides from a front kept in memory (§7.5); a cover found only after it makes the glance step aside.
- **One closed rule for the front (rev 9, §7.2):** *what is in front is the newest activity that was resumed
  (`BlockedAppActivity` aside), unless it was stopped while the screen was lit.* The dark is the stream's screen events
  paired with our own broadcasts (a dream's unpaired ones don't count); a cover from before a wake that doesn't resume
  within 3 s of it has ended. A re-front from the poll waits a quiet time (400 ms; 2 s after an SOS or dialer screen),
  so a cover hopping between its own screens isn't read as gone. Each read differs only in how far it must reach. The
  lock-up at a screen-off stays synchronous and first: with Android open it reads a front our own screens' pauses keep
  in memory, and steps aside while still dark only for what none of our callbacks sees.
- **Can Android's lock come up without us seeing it? Yes - and each way is now covered** (§5): a cover that leaves
  while the glance is stopped and the next task can't show over the lock (no callback to any app) - **the poll**, about
  every 200 ms while the glance is out of front with the screen on and Android locked (the owner, 2026-11-29); our own
  start dropped silently - **the confirm**; a cover leaving in the dark - **the wake's fenced read**; a window over the
  glance taking and giving back focus - **the glance's own focus signal**, an instant trigger. What stays (§8): a
  SystemUI restart (its keyguard window over a resumed glance; the focus signal may show it, row E2), our own process
  dying, a translucent or stuck `showWhenLocked` screen of an allowed app (left alone by the owner's rule), and short,
  bounded glimpses.
- **No push signal exists for "a cover left" or "the keyguard un-occluded"** outside system apps (§5.2); the system
  dialer's call end does have one (`TelephonyCallback.CallStateListener`, already used in `calls/PlacedCallWatch.kt:114-135`).
- **Without usage access** (until the setup step is done): today's code, unchanged. Usage access becomes required on
  every phone - read from the phone's `setup` report on every phone, with the shared contract, server and launcher in
  one commit (§7.10).
- **The 34 rules** (§7.9): 1 DROP, 2 ONLY-WITHOUT-ACCESS, 10 SIMPLIFY, 21 KEEP; the ten start paths of the glance (five
  of them new to 144) share one input, "may the glance start now?" (§7.5).
- **Release (§7.14):** its own launcher RC with nothing else in it. **Q11** proposes a per-phone off switch from the
  server (recommended: yes) - a rollback RC would reach the phone only in the night's self-update window.
- **Owner questions left** (§11): **Q10** the loop bound with a per-screen-on ceiling (recommended), **Q11** the off
  switch (recommended); **Q12** only if row E19 shows Google's SOS is lost when covered in the dark (then recommended:
  a slow read while unlocked in an app). Q9 is answered (200 ms).

## 1. The goal, and the two ways to fail (rev 5 and 6)

The glance is Android's face (design 132): a `showWhenLocked` activity over Android's locked keyguard. Two ways to fail:
- **A - Android's lock shows**: SystemUI's bare keyguard is what is visible. Never a way past the PIN.
- **B - the glance covers something that shows over the lock**: a call, SOS, the emergency dialer, an alert, an alarm,
  an allowed app's own `showWhenLocked` screen. On Google's SOS (the 16 image's `safetyhub`) a covered SOS is lost
  [gate]; Vibb can't start it again [meas].

The owner's rule makes the line simple: the glance only ever replaces the bare keyguard. So every re-front needs a
settled read that shows nothing resumed; when unsure, wait and look again - an A that lasts as long as the doubt,
never a B. Rev 4 ranked screens ("must win" or not); rev 5 and 6 need no ranking while Android is locked: what is resumed
over the locked keyguard is, by Android's own rule, something that may show there.

§2-§4, §6, §9 and §12 are rev 4's text and keep its section and question references (rev 4's §5, §7, §8, §10, §11 are
in §13.2).

## 2. Today (the code)

`androidLossStep` (`launcher/app/src/main/java/com/kidslauncher/mdm/lock/RefrontPolicy.kt:272-280`) runs, with
Android locked: screen off -> nothing; Android open -> leave or wait; the named exemptions (`exemptYield`, `:241-253`);
ours (`androidLossOurs`, `:180-184`); the cap; else a re-front (`FLAG_ACTIVITY_NO_USER_ACTION`). The check runs 200 ms
after the glance's stop (`PinLockRuntime.kt:1685`) or pause (`PAUSE_REFRONT_MS`; 700 ms in the SOS window).

| Exemption, in order | Its signal | Ends |
|---|---|---|
| `call` - our call | `OngoingCalls.hasLiveCall` (our `KidInCallService`) | the call ends; `CallsEnded` shows the glance (`PinLockState.kt:208-212`, dispatched `PinLockRuntime.kt:876`) |
| `system_call` - a call the system dialer shows | Telecom `isInManagedCall` (or the audio mode without READ_PHONE_STATE; `PinLockRuntime.kt:1933-1945`) | the call ends; then the rule's Stop (no fresh loss) |
| `emergency` - the glance's own Nødsamtale | `emergencyFlowStarted` (`PinLockActivity.kt:456,467`; `PinLockRuntime.kt:1823`), 2 min | 2 min, or the call it placed ended |
| `alarm` | a ringing clock notification (`AlarmNoticeReader`, the listener) or 3 min after the next alarm the clock set (`RefrontPolicy.kt:300-331`, `:523-528`) - only the system clock and Fossify (`clockPackages`) | the notification goes, or the glance resumes |
| `voip` | a call-shaped notification of an allowed app (`VoipCalls.phase`, the listener) | the phase ends |
| `sos` | timing: a pause/stop within 3 s of a screen-on that isn't a power change's wake (`sosGestureLikely :649`, `sosMarkAtPause :629`, `powerWakeTag :751`) | 15 s, or the glance in front |

Ours: the PIN pad's ask (and its Emergency dialer, 2 min after a cancel: `PinLockRuntime.kt:197-210`), our own start
< 2 s, another of our screens resumed. The cap: 2 re-fronts per screen-on, plus a budget of 3 per power change
(`FaceRefronts`, `:101-151`). A check no fresh loss scheduled (a yield's recheck) never re-fronts (qa-59b-code B-3).

## 3. The inventory: everything that can come in front of the glance (Android 14-17, Device Owner, kiosk, Android's PIN)

"Is" = what it is to Android: an **activity** (usage events see it; a re-front can cover it) or a **window** (SystemUI's
or a dialog: no usage event, the glance stays resumed under it or only loses focus, a re-front can't cover it and
doesn't need to). "Must" = the owner's goal. "Today" = the rule in §2. Rows marked [meas] were produced on the
emulator (§6); the rest are read from code and AOSP.

**Calls**

| # | Cover | Is | Must | Today |
|---|---|---|---|---|
| C1 | An incoming telephony call, calls managed (our dialer role): our `InCallActivity` | our activity, `showWhenLocked` | the call screen wins | `call` (and ours: `startOwn`); the glance back by `CallsEnded`. Right - measured on 16: Telecom read in-call 2 ms after the glance's pause, our screen resumed at +6 ms, `call` yield; after the hang-up the glance resumed [meas] |
| C2 | The same with the system dialer's screen (calls unmanaged, or Android 16 handing an emergency call to the preloaded dialer - `KidInCallService.kt:17-24`) | the dialer's in-call activity (16: `com.google.android.dialer/...InCallActivity`) | the same | `system_call` from Telecom. After the call: no `CallsEnded` (ours only); measured on 16 (the glance's Nødsamtale to 112, handed to the preloaded dialer): the dialer's screen stayed while the call lived, the lock-up was skipped (`call=true`), and at its End call WM resumed the glance [meas] |
| C3 | An outgoing or emergency call: the glance's Nødsamtale, the SOS app's call, the pad's Emergency dialer | Telecom's and the dialer's activities | the call wins | `emergency` (2 min, or to the call's end), then `system_call`. Right |
| C4 | A VoIP ring: an allowed app's full-screen intent (FSI) over the keyguard; its call screen | that app's activity | the ring and call win | `voip` from the listener's call-shaped notification (59b step 1). The clock's FSI (the same platform path) reached the listener 208-217 ms **before** its activity resumed, 3 of 3 [meas]; so `voip` is set before the pause's 200 ms check |

**Emergency**

| # | Cover | Is | Must | Today |
|---|---|---|---|---|
| C5 | Emergency SOS (five presses): AOSP `com.android.emergency` (14; also on the 16 image), Google `safetyhub` (16 image), an OEM's (Unihertz: J1) | the SOS app's activity in a task of its own, pinned (`HelperKind.EMERGENCY_SOS`) | SOS wins until it leaves | the timing yield. Right from a lit glance and from the dark; **wrong (B) from the dark with a cable change near press 1** [gate]: the plug-in tags press 1's screen-on and the glance re-fronts 0.2 s after the SOS start |
| C6 | SOS right after another cover (a blocked start at a plug-in; an alarm) | as C5 | as C5 | tagged: the first cover's re-front, then the SOS start is a fresh loss on a tagged screen-on - **re-fronted (B)**. **New [meas], 4 of 4 on 14 and 16:** a press-SOS from the dark with a plug-in at press 1 and a blocked start - the stamp comes late, so the glance first yields `sos`, the SOS starts 0.6-0.7 s later, then the plug change's look (`powerLook`, 1 s after the stamp) clears the mark as "set before a late stamp" and **re-fronts over the running SOS (B)**. The look overturns a yield that was right (`powerRecheck`, `RefrontPolicy.kt:776-778`; `PinLockRuntime.kt:1588-1596`); it is not the `POWER_WAKE_BEFORE_MS` question Q5 answered. On the Jelly every plug-in in the dark brings the blocked start this needs (Unihertz's charging dialog). Untagged: the `sos` yield (right) |
| C7 | The emergency dialer: the PIN pad's Emergency button | 14: `com.android.phone/.EmergencyDialer`; 16 image: `safetyhub`'s `EmergencyDialerActivity` -> `DialPadActivity` (the handler of `DIAL_EMERGENCY`) [meas] | wins until it leaves | ours for the ask's 2 min (`androidCancelledAskAt`); no fresh loss after. Right. Back: WM resumes the glance, 2 of 2 [meas] |
| C8 | A public emergency alert (cell broadcast, "Nødvarsel") | `CellBroadcastAlertDialog`, started by `CellBroadcastAlertService` with `startActivity`; `FLAG_SHOW_WHEN_LOCKED` + `FLAG_DISMISS_KEYGUARD`, the screen turned on for an emergency alert [CellBroadcastReceiver `android14-release`]. A pinned helper (`HelperKind.CELL_BROADCAST`). A notification only in some configurations, category `SYSTEM`, no FSI | **the alert wins** | not exempt. From the dark the glance is already stopped and nothing re-fronts (right). **Over a lit glance: the pause's check re-fronts over the alert (B)** - its sound plays on, its text is behind the glance until the PIN. Not producible on the emulator (no cell broadcast in its modem) |

**Alarms**

| # | Cover | Is | Must | Today |
|---|---|---|---|---|
| C9 | The system clock's alarm or timer (Google/AOSP clock; Fossify with its signer) | the clock's ringing activity, by FSI | wins until stopped or snoozed | `alarm` from the listener's ringing notification (or 3 min after the alarm time). Right |
| C10 | Another allowed app's alarm (a third-party alarm app) | its own FSI activity | wins | not exempt (qa-10-code #4 limits `alarm` to the clock apps). **Over a lit glance: re-fronted (B)**; from the dark: the `sos` yield, then left |

**Lock task, the platform**

| # | Cover | Is | Must | Today |
|---|---|---|---|---|
| C11 | `BlockedAppActivity`: lock task refused a start (Unihertz's charging dialog at a plug-in - (4i); any refused start) | `android`/`com.android.internal.app.BlockedAppActivity`, a floating dialog, not `showWhenLocked`, so the keyguard un-occludes | the glance back at once | a power change's wake: re-front (right, the glance back after ~0.2 s [gate]); **untagged within 3 s of a screen-on: the `sos` yield, then Android's lock until the screen goes off (A)**; later: re-front |
| C12 | A bare keyguard: the glance stopped with no activity over it (our task moved or finished, a SystemUI restart's re-show) | SystemUI's keyguard, a window | the glance back | as C11 by timing |
| C13 | Android's PIN pad (our ask) | SystemUI's bouncer, a window | the pad (it is the unlock) | ours. Right |
| C14 | The shade over the keyguard | SystemUI window | nothing opens | `setStatusBarDisabled` while LOCKED: a swipe from the top opened nothing, the glance kept the front, 14 and 16 [meas] |
| C15 | The camera double press | SystemUI starts the secure camera | no camera | `KEYGUARD_DISABLE_SECURE_CAMERA` refuses it: the screen off and on, no camera, the glance back, 14 and 16 [meas] |
| C16 | The power menu (long press); the assistant where long press starts it | SystemUI window; the assistant's session window | the menu; the glance under it | a window: no loss. Not produced: an injected long press (`input keyevent --longpress`/`--duration`) isn't one to the power key's handler [meas] |
| C17 | A crash or ANR dialog of another app | system_server windows | - | a window: no loss - seen: AOSP SOS's crash (this image's bug) put "Application Error" over the glance on 14 for ~47 s, the glance stayed the focused app, no usage event [meas]. Our own process dying: the glance is gone, Android's lock until the next screen-off's lock-up (A; the crash guard bounds repeats) |
| C18 | A permission prompt | PermissionController's floating activity | - | nothing starts one over the locked glance: background activity starts are refused, ours never ask while LOCKED |
| C19 | A system update or reboot prompt | notifications; Settings' screens (lock task refuses them: C11) | - | as C11 |
| C20 | Another allowed app's FSI that is neither a call nor an alarm | its activity | the glance (a locked phone isn't for apps) | lit: re-front (right); woken: the `sos` yield, the app stays over the keyguard for that screen-on |
| C21 | SystemUI's other windows: low battery, the charging animation, the volume panel, a heads-up; Unihertz's `ChargingDialog` if it is a window (J2) | windows | the glance under them | no loss; nothing to do |

**Ours**

| # | Cover | Is | Must | Today |
|---|---|---|---|---|
| C22 | Our call screen, `VoipWakeActivity`, the pad's ask, the boot cover; the time-rule screen (not `showWhenLocked`: it waits for the unlock, 59d step A) | ours | ours | `androidLossOurs`. Right |
| C27 | **Our own lock-up over a screen that must win** (rev 4, the QA's H1): a power press or the screen timeout while Google's SOS hold screen, the pad's emergency dialer, an emergency alert or another app's alarm (Q7) is in front; the `ScreenOn` backstop at the wake; a rule boundary's time-rule screen with Android open | our `PinLockActivity` start. `ScreenOff` sets `showLock = !systemCall` (`PinLockState.kt:183`); `lockUpStarts` starts the lock whenever `lockOnTop` is false (`LockUpPlan.kt:32-36`, `PinLockRuntime.kt:538-549`), and any interactive pause cleared it (`LockUpPlan.kt:83`); the backstop starts it at a screen-on that finds it not resumed (`PinLockState.kt:187-192`) | the must-win screen stays | **the glance on top at the next wake (B)**: Google's SOS hold hidden (it closes ~20 s later - a lost SOS), the dialer and the alert covered, another app's alarm ringing behind the glance with the shade disabled (C14). Not affected: a Telecom call (`systemCall` skips it), our call (`callLive`, and the call screen's own return), the clock's alarm (its ringing screen is re-sent, `AlarmNotices.screenKey`). The time-rule screen waits for the unlock while Android is locked (`LockActivity.start` -> `afterAndroidUnlock`, `ui/LockActivity.kt:673-677`); only with Android open does a rule boundary (`TimeRulesRuntime.kt:443-445`) start it over an emergency dialer the kid opened from Home |

**Moments with no cover**

| # | Moment | Android's lock shows | Today |
|---|---|---|---|
| C23 | The screen-off fade from an unlocked app (59d §6b) | ~0.3-0.4 s, SystemUI's face during the fade | no app hears the press first. Accepted (59d §6b) |
| C24 | Every re-front | from the cover's start to the glance's resume: 205-302 ms (16), 206-266 ms (14) [meas] | the check waits 200 ms for the loss to settle |
| C25 | The cap reached (2 per screen-on, 3 per power change, 4 changes) | until the screen goes off | by design: a cover that keeps coming back wins over a loop |
| C26 | A cover that leaves into the keyguard instead of the glance | until the screen goes off | the yield's rechecks never re-front (B-3). **Seen on 14, 2 of 2:** an SOS after a blocked start - when the SOS ended, the blocked start's task was next and Android's lock stayed [meas §6.5]. Not seen without a task like that between: SOS closing itself (16, 6 of 6), AOSP's SOS ending (14), the emergency dialer's Back, the timer's Stop, a system-dialer call's End call - WM resumed the glance each time [meas] |

## 4. The signals

| Signal | What it tells | Precision | Latency | Needs | 14-17 |
|---|---|---|---|---|---|
| **Usage events** (`UsageStatsManager.queryEvents`) | every activity's RESUMED/PAUSED/STOPPED, package and class, in Android's order; screen and keyguard-shown events | exact for activities; blind to windows (SystemUI's keyguard, bouncer, shade, dialogs, overlays) | a cover's RESUMED was in an app-side read **6-97 ms after the glance's pause in 40 of 41 tries** (14 and 16; the 41st +216 ms, right after a boot, a resolver hop first), its stamp 2-81 ms after the pause; read minus stamp at most 56 ms while polling every 20 ms [meas]. The query itself: median 1 ms, at most 206 ms (the first reads after a boot). Up to 17 s seen under a mass unsuspend (139) | "App usage data" (`GET_USAGE_STATS`), granted by the parent on the phone (design 139); a device owner can't grant it to itself | API 29 [sdk]; same path on 14 and 16 (§12) |
| `KEYGUARD_SHOWN`/`HIDDEN` events | the keyguard shown or gone - not whether it is occluded | no use for "what is in front" | as above | as above | same |
| **Telecom** `isInManagedCall` / `isInCall` | a managed call: ringing, dialing, active, held - emergency calls included; never a self-managed VoIP call | exact for calls | Telecom holds the call before its UI starts (read; an incoming call couldn't be produced here, §6) | READ_PHONE_STATE (held) | same |
| **Our `InCallService`** (the dialer role while calls are managed) | each call, its state, emergency or not | exact | at once | the dialer role | 16 may hand an emergency call to the preloaded dialer (E7's H1); Telecom still sees it |
| **The notification listener** (`BadgeListenerService`, granted at provisioning) | each post: package, category, full-screen intent, CallStyle; AOSP's SOS posts one only once covered; the cell broadcast posts one only in some configurations, with no FSI | exact for notifications, not for screens: an FSI posted doesn't prove its screen is in front | the clock's ringing FSI post reached the listener 208-217 ms before its screen resumed (3 of 3) [meas] | the listener | same |
| `AlarmManager.getNextAlarmClock` | the next alarm and its creator | a time window, a guess | - | none | same |
| `KeyguardManager` | locked, secure - not occluded | coarse | at once | none | same |
| The screen broadcasts, `PowerManager.isInteractive` | screen on/off: the timing guess | coarse | the broadcast up to ~0.5 s late in the background (`RefrontPolicy.kt:688-694`) | none | same |
| The power broadcasts | a plug change: (4i)'s tag | coarse | ~0.5 s late once the glance lost the front | none | same |
| The glance's own `onPause`/`onStop`/`onTopResumedActivityChanged`/`onWindowFocusChanged` | that the front was lost, and whether to an activity (pause/stop) or a window (focus only) | exact for "lost", nothing about "to what" | at once | none | API 29 for top-resumed |
| Ruled out (rev 2 §3): `getRunningTasks`/`getAppTasks` (own tasks only), lock task state (the cause, not the front), an `AccessibilityService` (the owner; restricted settings), the hidden `emergency_gesture_*` Secure keys (unreadable from S), the emergency gesture's broadcast (none for apps), security logs (batched), `isInEmergencyCall` (not public), `SMS_CB_RECEIVED` (signature permission), the usage observers (`registerAppUsageObserver`, `registerUsageSessionObserver`: a device owner passes `hasObserverPermission`, but they are `@SystemApi` and count usage in minutes, not a front in ms) | | | | | |

**Only usage events name the screen.** Everything else tells "a call", "an alarm notification", "a plug change" or
"the screen came on" - signals about the world, from which the front is inferred. That inference is exact for calls
(Telecom) and good for the clock's alarms (the listener); for SOS, the emergency dialer, an emergency alert, a blocked
start and a bare keyguard there is nothing but timing without usage events.

**The additions of rev 5 to 7 to the signals** (the push signals checked for §5.2):

| Signal | What it tells | Needs | Usable? |
|---|---|---|---|
| `KeyguardManager.addKeyguardLockedStateListener` (API 33) | the keyguard locked state changing - "showing", which per its docs includes "occluded by an activity" [docs `KeyguardManager#isKeyguardLocked`] | `SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE`, `protectionLevel="signature\|role"` [aosp14 `core/res/AndroidManifest.xml:4983-4984`] | no: a permission a device owner can't hold, and it can't tell occluded from bare |
| `KeyguardManager.addDeviceLockedStateListener` (36.1) | the device locked state | the same permission [docs] | no, as above |
| `ActivityManager.addOnUidImportanceListener` | a uid's importance changing | `@SystemApi`, `PACKAGE_USAGE_STATS` [aosp14 `core/java/android/app/ActivityManager.java:4250-4256`] | no: not public SDK; and a uid's importance is not what is in front of the keyguard |
| `UsageStatsManager.registerAppUsageObserver` / `registerUsageSessionObserver` | usage time per package | `@SystemApi` (rev 2 §3) | no |
| The glance's `onResume`, `onTopResumedActivityChanged`, `onWindowFocusChanged`, `onTrimMemory(UI_HIDDEN)` | our own front only; focus also when a *window* (the pad, the power menu, the assistant, a dialog) takes it and gives it back | none | push for the glance's own loss and return - rev 6 uses the focus and top-resumed edges as an instant trigger (§7.3; what each says on 14 and 16 [assumed], row E15); nothing while the glance is stopped |
| `ACTION_SCREEN_ON`/`OFF`, `USER_PRESENT`, the power broadcasts | the screen, Android's unlock, a plug change | none | push, coarse (kept) |
| Telecom / our `InCallService`, the listener | a call, a ring, an alarm notification | held | push about the world, not the front (kept as guards, §7.4) |
| `TelephonyCallback.CallStateListener` (API 31) | the phone's call state: ringing, off-hook, idle - the system dialer's calls too | READ_PHONE_STATE (held) | push: a call's end (the design QA's M1); already registered for emergency calls in `calls/PlacedCallWatch.kt:114-135` |
| Usage events' `SCREEN_INTERACTIVE` / `SCREEN_NON_INTERACTIVE` (API 28) | the screen's state changes, in the event stream | usage access | pull, the reads' fence at a wake and at the dark (§7.2); their order against activity events [assumed], row E10 |

## 5. Can Android's bare lock screen come to the front without us seeing it? (the owner's worry)

The question, in the owner's words: "can Android's bare lock screen come to the front without us seeing it in code -
e.g. when a call ends?" The answer is yes - there are moments no callback tells any app about - and each has a cover
in rev 8. Below, every way the bare keyguard can become what is visible on 14-17 with Android's PIN, the kiosk and
Device Owner; for each the signal we get, what rev 8 does, and where there is no callback.

### 5.1 Every way, one by one

"Push" = a callback reaches our code at once. "None" = no callback reaches any non-system app. Worst case = with usage
access on, rev 8 as designed. The fences are §7.2's.

| # | How the bare keyguard comes up | Signal | Rev 9 does | Worst case (A) | Evidence |
|---|---|---|---|---|---|
| K1 | **Something not `showWhenLocked` starts over the glance**: `BlockedAppActivity` at a refused start (Unihertz's charging dialog), an allowed app's ordinary activity, one of ours. The keyguard un-occludes, the sleep token pauses and stops it | push: the glance's `onPause`/`onStop`; the events: the cover's RESUMED, PAUSED, STOPPED | a read at the loss, fenced by the glance's PAUSED; `BlockedAppActivity` alone settles on its RESUMED plus one more read (no quiet time, no wait for the glance's STOPPED); any other cover reads `COVER` at its RESUMED and counts as gone only at its STOPPED (then the poll's quiet time) | `BlockedAppActivity`: ~0.2-0.3 s [meas: read +8-56 ms, re-front +201-233 ms]; another app's ordinary activity: its sleep stop (~0.5-0.7 s [estimate]) + the quiet time + a poll: ~1-1.3 s; ~3.25 s in the exception's window (§7.7) | [meas] 14, 16; [aosp14] `KeyguardController.java:538-545`, [aosp16] `:579-586` |
| K2 | **A `showWhenLocked` cover goes over the glance** (a call screen, SOS, the emergency dialer, an alarm, an alert, an allowed app's own screen, a dream) | push: pause/stop; the events name it | left alone; the poll starts (K4) | none while it is in front | [meas] §6.1 |
| K3 | **A cover leaves while the glance is stopped, and WM resumes the glance** (its task is next): the usual case | push: the glance's `onResume` | nothing to do | none | [meas] 14 and 16: SOS closing, the dialer's Back, the timer's Stop, a call's End call (§6.2, §6.5) |
| K4 | **A cover leaves while the glance is stopped, and the next task can't show over the keyguard** (a blocked start's task between - C26) | **none**: the glance stays stopped and hears nothing | **the poll** (§7.6): a read every ~200 ms; it re-fronts only when the cover's STOPPED is read, nothing is resumed, and a second read 400 ms later shows no new activity event (the quiet time: a cover hopping to its next screen is not gone) | its STOPPED (~0.1-0.5 s [assumed]) + the quiet 0.4 s + up to 0.2 s + the re-front ~0.2-0.3 s: ~0.9-1.4 s [estimate] | [meas] 14, 2 of 2 (§6.5); today: A until the screen goes off |
| K5 | **A call ends** (the owner's example). Our call: `KidInCallService` (`CallsEnded`, `PinLockRuntime.kt:871-876`). The system dialer's call: `TelephonyCallback.CallStateListener` goes IDLE (READ_PHONE_STATE, held; as `calls/PlacedCallWatch.kt:114-135`) - but on the plain `TelephonyManager` (`PlacedCallWatch.kt:134`) it reports the default subscription only, so a second SIM's call or an emergency call without a SIM may never send IDLE; so during the guard `isInManagedCall` is read again every 2 s, as today's rechecks do (the design QA's M5). A VoIP call: the listener's notification goes (`VoipEnded`) | **push** for ours and VoIP; the system dialer's on the default SIM, else the 2 s re-check | the call is a guard for the whole call, as today (`call`/`system_call`, `RefrontPolicy.kt:242-243`); its end triggers a fenced read: the glance back (WM, K3) or the rule (K4); `CallsEnded`/`VoipEnded` start the glance only through §7.5's input | none (K3) or as K4 | [meas] C1 and C2 on 16; after a call into a task that can't show [assumed]: rows E7, J5 |
| K6 | **A cover leaves while the screen is off** (16's SOS closes ~20 s after its start; a call ends in the dark) | none while dark; push at the wake (`ACTION_SCREEN_ON`) | the wake's read is fenced by `SCREEN_INTERACTIVE` paired with our screen-on: it settles on the first RESUMED after it (the cover that survived, or the glance); none within `WAKE_SETTLE_MS` (1 s, E10) -> nothing - but when the front before the dark was a cover, the wait goes on to 3 s after the wake, tagged wakes too; still no RESUMED then -> nothing, and the fold drops every cover from before the wake (a cover that finished in the dark leaves no STOPPED of its own). The sleep's own pauses and stops never end a cover | ~1 s at such a wake [meas: E10, a surviving cover's RESUMED 1-42 ms after `SCREEN_INTERACTIVE`, §6.6]; up to ~3 s after a cover, or with a press's wake (the exception) | [code] `PinLockState.kt:186-192`; row E10 |
| K7 | **Our own start of the glance refused or dropped**. Background starts: a device owner is exempt (`"Device Owner"`, [aosp14] `BackgroundActivityStartController.java:340-346`, [aosp16] `:1125-1127`), so is the home app ([aosp14] `:220-223`, [aosp16] `:1104`); lock task: our package is always on the list. A start can still throw (caught: `show` returns `false`, `PinLockRuntime.kt:1533-1557`) or come to nothing | a throw: push; a silent drop: none | **the confirm** (§7.6): the glance must resume within 1 s, else a fenced read - nothing in front -> one more start, inside the loop bound | ~1.3 s per lost start, at most the loop bound's three | [aosp] 14, 16; 15 and 17 [assumed]; a silent drop not produced (unit tests) |
| K8 | **A start of ours was skipped over a cover, and the cover goes** (the lock-up at a screen-off over SOS, a remote lock over the dialer) - the glance never lost the front, so no loss anchors a read | none from the glance (it isn't there) | the poll runs from the skip with a **second anchor** - the LOCKED edge or the last `SCREEN_INTERACTIVE` (§7.2) - so its reads settle without a glance loss | as K4 | the design QA's H3; rows E13, E14 |
| K9 | **Our process dies** | none until the process starts again | `ProcessStart` with the screen on: the first read (§7.2) - settled and nothing or ours in front -> the glance; a cover -> left alone, the poll; unsettled -> no glance (LOCKED: the poll; Android open: the relock). No instance of the glance is alive in a new process, so the old glance counts as lost whatever events its death left (§7.2) - no fence of its own needed; the sticky services bring the process back (`CommandListenerService.kt:197`); the crash guard bounds repeats | until the restart [assumed: about a second; longer if Android backs the restart off] | [code]; row E11 |
| K10 | **SystemUI restarts** (its crash): the new SystemUI isn't told the keyguard is occluded and draws its keyguard *window* over the still-resumed glance | no activity changes, no usage event; **the glance's window may lose focus** [assumed] | the focus loss triggers a read (§7.3); with no activity change and no ask, rev 6 can't tell it from the power menu or a dialog, so it only logs it (`focus lost, no cover`) - E2 decides whether a later step may act on it | until the occlusion changes: the glance's next loss and resume, or the next screen-off and wake [aosp read] | `docs/notes/launcher/lock-and-glance.md`, "A SystemUI restart under the glance"; seen in the 16 image's SystemUI crash loop (2026-11-17); row E2 |
| K11 | **A user switch** | - | n/a: one user; adding users is a hardening switch (`server/Hardening.kt:16`, `DISALLOW_ADD_USER`); the switcher is out of reach under lock task with the shade disabled | - | [code] |
| K12 | **Boot**: before the first unlock Android asks for its PIN on its own screen; the glance isn't `directBootAware` (`AndroidManifest.xml:214`), usage data isn't readable then (§12 item 5) | - | as today: the boot cover (`AndroidManifest.xml:231-233`); after the first unlock our lock is UNLOCKED | by Android's design | [code] |
| K13 | **A window over the glance**: our ask's PIN pad (the bouncer), the power menu, the assistant if a window, a crash dialog; the shade is disabled while LOCKED | **push: the glance's `onWindowFocusChanged`** (false, then true) [assumed per window until E15]; system windows don't take top-resumed, so `onTopResumedActivityChanged` doesn't see them | focus lost: a read, and the log names it; focus back: the rule runs at once (a pad cancelled with Back, the power menu closed, the assistant gone - whatever is in front then decides); the ask stays ours (§7.9 row 14) | none: the bare keyguard isn't what shows, or it is the pad the kid asked for | [meas] the shade, a crash dialog (14, 16; focus not logged then); rows E3, E6, E15 |
| K14 | **A dream while charging**: it occludes the keyguard (`mOccluded = mShowingDream \|\| occludedByActivity`, [aosp14] `KeyguardController.java:676-678`) - a cover | push if it starts over the glance [assumed]; while dreaming the screen counts as on [assumed] | left alone; its end is K3 or K4 | as K4 | [aosp14]; row E4 |
| K15 | **Android locks again with the screen on** | - | no path outside K10: a relock is `lockNow`, which turns the screen off (`PinLockRuntime.kt:538-549`) | - | [code]; [assumed] for OEM paths |
| K16 | **The screen-off fade** (C23), **every re-front's gap** (C24) | - | the platform's | ~0.3-0.4 s; ~0.2-0.3 s [meas] | rev 4 §3 |
| K17 | **The loop bound or its ceiling reached** (§7.8) | - | by design | until the screen goes off | - |
| K18 | **Events late** (the first reads after a boot, a mass unsuspend) | the read stays unsettled | leave and look again (never a blind re-front) | as long as the lag: 40 of 41 covers read within 97 ms, one +216 ms after a boot; 17 s seen under a mass unsuspend (139) | [meas] |

So: where a callback exists (K1, K2, K3, K5, K13) the rule runs at once. Where none exists, rev 8 adds the looks that
bound the gap - **the poll** (K4, K8, K14), **the confirm** (K7) and **the wake's fenced read** (K6). With no signal
that rev 8 acts on: K10 (a SystemUI restart) and K9 (our own death), both rare and bounded by the next screen cycle or
the restart.

### 5.2 Is there a push signal instead of a poll?

Not for "another task left" or "the keyguard is no longer occluded", for an app that isn't part of the system image
(§4's added table): Android tells an app about its *own* activities (lifecycle, top-resumed, window focus), the screen,
the unlock, calls (Telecom, `TelephonyCallback`) and notifications. The keyguard listeners need
`SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE` (`signature|role`, [aosp14 `core/res/AndroidManifest.xml:4983-4984`]) and report
the locked state, which stays "showing" while occluded [docs `KeyguardManager#isKeyguardLocked`]. The usage and uid
observers are `@SystemApi` ([aosp14 `ActivityManager.java:4254-4256`]; rev 2 §3). An accessibility service would see
windows; the owner leaves it out for now (§7.13). So the pull - usage events, only while it can matter - stays; the
glance's own focus is the one push added (§7.3).

## 6. The measurements

Run 2026-11-28 22:40-23:06 UTC on `jelly36` (16) and `compat34` (14), one at a time, with a measurement-only debug
build (the probe, `1b8d55e23`, reverted in `fe4bed5ca`; the gate record is `docs/testing/emulator.md` §6cm). At each
pause, stop and resume of the glance, and at each screen-on, the probe polled `queryEvents` every 20 ms for 1 s, then
every 50 ms to 3 s, and logged each new event with its stamp and when it was first read, plus Telecom, keyguard and
power state at each change and every notification post (package, category, FSI flag). Times are ms after the glance's
pause that the cover caused. Usage access on (`appops set ... GET_USAGE_STATS allow`), the face and the kiosk on, the
Child PIN 2580.

### 6.1 What the events name, and how fast

| Cover | Tries (16 + 14) | Event: package / class | Stamp after the pause | First read after the pause | Today's decision |
|---|---|---|---|---|---|
| SOS from a lit glance | 4 + 3 | 16 `com.google.android.apps.safetyhub/...emergencysos.ui.EmergencySosActivity`; 14 `com.android.emergency/...action.EmergencyActionActivity` (the alias's target) | 15-47 / 11-81 | 20-86 / 30-97 | `sos` yield at +0.70-0.83 s. Right |
| SOS from the dark | 2 + 2 | as above | 6-32 / 47-56 | 25-54 / 67-73 | `sos` yield at +0.70-0.94 s. Right |
| SOS from the dark, plug-in at press 1 (the hole) | 2 + 2 | as above | 17-38 / 65-71 | 38-55 / 78-84 | **re-front at +202-207 ms (B)**, 4 of 4; with the classifier the SOS was in the read 120-170 ms before it |
| SOS 0.6-0.7 s after a blocked start, no plug change | 2 + 2 | `BlockedAppActivity`, then the SOS | blocked +2-6, SOS +600-730 | blocked +8-34 | `sos` yield (timing), the SOS left alone. Right |
| The same with a plug-in at press 1 | 2 + 2 | as above | as above | as above | `sos` yield, then **the plug change's look re-fronted over the running SOS ~1.0 s after the stamp (B)**, 4 of 4 - new |
| `BlockedAppActivity` over a lit glance | 3 + 3 | `android/com.android.internal.app.BlockedAppActivity`; its own PAUSED and STOPPED follow (it sleeps behind the keyguard) | 3-203 | 23-216 | re-front at +201-233; the glance resumed at +206-302 |
| The same on a plug change's wake | 2 + 2 | as above | 4-6 | 29-56 | re-front at +203-224. Right |
| The same 1 s after an untagged wake | 1 + 1 | as above | 2 | 6-16 | **`sos` yield, Android's lock at +4 s (A)** (`mKeyguardOccluded=false`) |
| The pad's Emergency button | 1 + 1 | 16 `safetyhub/...emergencydialer.ui.EmergencyDialerActivity` -> `DialPadActivity`; 14 `com.android.phone/.EmergencyDialer` | 27 / 8 | 48 / 25 | ours (the ask's cancel). Back -> the glance |
| A clock timer ringing (FSI), lit and from the dark | 2 + 1 | `com.google.android.deskclock/com.android.deskclock.timer.ExpiredTimersActivity` | 6 | 11-25 | `alarm` yield; the listener had the FSI post 208-217 ms before the screen resumed. Stop -> the glance |
| An outgoing call (`am start -a CALL`) | 1 + 0 | `com.android.server.telecom/...UserCallActivity` | 53 | 66 | refused by the call rules; the glance back at +75 |

- **Storage lag** (first read minus stamp, polling every 20 ms): at most 56 ms in the 41 tries; the stamp itself came
  2-81 ms after our pause (a cold SOS app the slowest, 14's AOSP SOS 47-81 ms).
- **Settled by today's 200 ms check:** 40 of 41. The exception (16, the first rows after boot): the blocked start went
  through the resolver first, its `BlockedAppActivity` RESUMED was stamped at +203 and read at +216.
- **Load:** the first two minutes after a boot (queries up to ~0.2 s, the disk read) and memory pressure (swap in use)
  gave reads within 50-97 ms. The kiosk refused the apps opened as further load, so a busy-CPU case wasn't produced;
  139's 17 s at a mass unsuspend stays the known worst case.
- **The query's cost:** median 1 ms, p99 6-19 ms, at most 184/206 ms (the first reads after a boot).

### 6.2 What happens when a cover leaves

- 16's SOS (`safetyhub`) closes itself ~20 s after the start; WM resumed the glance each time (6 of 6). 14's AOSP SOS
  crashed at its call on this image (`Unknown authority com.android.settings.emergency`, as §6cl); the glance resumed.
- The emergency dialer's Back, the timer's Stop: the glance resumed (14 and 16).
- So no cover of §6.1 left into Android's lock - but rev 4's rows did (§6.5, C26: an SOS after a blocked start, on
  14 2 of 2): the one re-front after a yield (§7.2) is a measured fix, not only a safety net.

### 6.3 Other rows

- The shade (a swipe from the top): nothing opened, no loss. The camera double press (gesture switched on for the row):
  the screen off and on, no camera. A plug change alone: no loss. The power menu: not produced (an injected long press
  isn't one).
- **A covered SOS can't be brought back by Vibb:** the launcher's own start of `ACTION_LAUNCH_EMERGENCY` was refused -
  16 `EmergencySosActivity` is not exported, 14 needs `MANAGE_SENSOR_PRIVACY` [meas]. So the decision before the
  re-front is the only protection.
- An incoming call: the emulator's number was refused by Vibb's own call screening (not in the phone book; no server
  to add one). C1-C2 rest on Telecom and our `InCallService` as before.
- A crash dialog over the glance (14, the AOSP SOS's crash): a window, ~47 s, the glance stayed the focused app, no
  usage event - as C17 says.

### 6.5 Rev 4's rows (2026-11-28/29, the design QA's M4, M5 and L6; `docs/testing/emulator.md` §6cp)

A second probe build (`50ee2b259`, reverted in `d9c90845f`) added a step-aside action (the glance's
`moveTaskToBack`) and two `showWhenLocked` probe covers in tasks of their own (a dialog theme, and full screen).

| Row | Result |
|---|---|
| **M4 - step aside after covering Google's SOS** (16; the SOS hole, then the glance's `moveTaskToBack` 0.1-1.5 s later) | `moveTaskToBack` returned true under the kiosk's lock task, but the SOS never resumed: it was paused under the re-front, stopped 0.3-0.8 s later and its task was gone; Android's lock showed (`mKeyguardOccluded=false`) - 2 of 2 tries where the step-aside came after the re-front (70-80 ms after the glance's resume, the SOS paused, not yet stopped); a third try at 1.5 s found the task already gone. **A covered Google SOS can't be uncovered**; a step-aside only trades it for Android's lock |
| **L6 - a floating `showWhenLocked` screen over the lit glance** (the probe's dialog-themed cover, 16) | the glance paused and **never stopped** in 4 s (2 of 2), `mKeyguardOccluded=true`, the glance visible under it; closed, the glance resumed. A full-screen `showWhenLocked` cover stopped it at +0.55-0.6 s (2 of 2); `BlockedAppActivity` at +0.29-0.38 s (§6.1). As the face (Recents refused on a locked keyguard), a pause with no stop is a floating screen over the keyguard - Q8's third place |
| **M5 - the gesture's pace** (16) | the gesture needs presses less than ~0.3 s apart on this image: `input` calls with 0.40 s and 0.30 s sleeps (~0.43 and ~0.35 s apart) never triggered it (`1 consecutive power button taps` each time), 0.25 s (~0.3 s apart) did. At that slowest working pace the SOS came 1.0-1.1 s after a blocked start at press 1 (3 of 3), the blocked start read +12-25 ms |
| **M5 - an incoming call** (16) | after an emergency call (the glance's Nødsamtale to 112; the emulator's modem only, handed to the preloaded dialer as E7's H1 found), Vibb's screening let the number through as a possible callback (`Telecom marks an emergency callback`): Telecom read in-call 2 ms after the glance's pause, our `InCallActivity` resumed at +6 ms, `call` yield; after the hang-up the glance resumed (`CallsEnded`). An incoming call during the emergency call was dropped by Telecom |
| **C2 - the system dialer's emergency call** (16) | `com.google.android.dialer/...InCallActivity` resumed +20 ms, `system_call` yield; the lock-up at the screen timeout was skipped (`call=true`); at End call WM resumed the glance |
| **M5 - the alert** | no test-alert path on the 16 image: the alert dialog refuses a start from the shell (permission denial), its package exports only a secret-code receiver; the emulator's modem sends no cell broadcast. The dialog's package is the receiver set's (`com.google.android.cellbroadcastreceiver`, both) [meas]; how an alert's events look stays [assumed] |
| 14 rows | the gesture's pace the same (~0.3 s apart triggers it, ~0.35 s doesn't); SOS 0.95-1.1 s after a blocked start at the slowest pace (2 of 2); the floating cover paused the glance with no stop, the full one stopped it at +0.57 s; the alert's dialog in the receiver set's package (`com.google.android.cellbroadcastreceiver`) |
| **C26 - a cover leaves into Android's lock** (14) | **seen, 2 of 2**: a blocked start, then the SOS ~0.7-1 s later; when the SOS ended (this image's crash at its call, ~7 s), WM did not resume the glance - the blocked start's task was next, it can't show over the keyguard, and Android's lock stayed (`mKeyguardOccluded=false` at +8 and +10 s) until the screen went off. Without a blocked start before it the glance came back (§6.2). On 16 not run to the SOS's end; the same task order is assumed |

### 6.6 Rev 10's rows (2026-11-29; docs/testing/emulator.md §6cq)

A third probe build (`1886ed597`, reverted in `c5ef28f40`) logged the screen events next to our own
`ACTION_SCREEN_ON`/`OFF`, and added a cover that hops to a second activity in a cold process of its own (pause-first,
start-then-finish, finish-then-start, a new instance of its own class), a `resumeWhilePausing` cover, and a hold that
skips the lock-up and the re-front so a cover stays in front through a dark. Android 16 (`jelly36`) and 14 (`compat34`).
Times are stamps of the usage events unless "read".

| Row | Result | Verdict |
|---|---|---|
| **E10 - the screen events** (9 darks on 16, 6 on 14) | `SCREEN_NON_INTERACTIVE` is stamped first; the sleep's PAUSED 0.50-0.54 s and STOPPED 0.53-0.63 s after it (14 and 16); our `ACTION_SCREEN_OFF` comes 0.51-0.57 s after it, so the pairing gap is ~0.5 s. At a wake `SCREEN_INTERACTIVE` is stamped first, the wake's RESUMED 1-42 ms after it, our `ACTION_SCREEN_ON` 7-82 ms after it. Once (16, the gesture's quick presses) our screen-off came 5 ms *after* the next `SCREEN_INTERACTIVE` stamp (the dark lasted 273 ms) - the pairing must allow an off broadcast that lands after the next on event | **holds** (≤ 2 s; the order as §7.2 needs) |
| **E10 - a cover through a dark** (the probe cover held in front; a power press, woken by a press or a plug-in plus `WAKEUP`, after ~5 s and ~25 s; the clock's ringing timer) | survives: its RESUMED 1-9 ms after `SCREEN_INTERACTIVE` on 16 (4 of 4, read 3-40 ms), 4-42 ms on 14 (3 of 3, read up to 102 ms); the timer the same (6 ms, 16). `WAKE_SETTLE_MS` ~1 s has a wide margin | **holds** (< 3 s) |
| **E10 - Google's SOS hold screen through a dark** (16) | it doesn't survive: the SOS ends itself when it stops at the screen-off (`DESTROYING` at its stop) - 2 of 2 with the lock-up held off, nothing over it; at the wake WM resumed the glance (K6). A power press within ~3 s of the gesture didn't turn the screen off (the next one did) | outcome |
| **E10 - the SOS gesture from a dark phone** (3 on 16, 2 on 14) | the first press wakes the screen (`SCREEN_INTERACTIVE`, then the glance's RESUMED); the SOS RESUMED 1.10-1.15 s after the paired `SCREEN_INTERACTIVE`, never inside the dark | **holds**: the rule's safe either way; it's the "after `wakeAt`" way |
| **E16 - hops** (the probe cover over the glance; 2 tries a mode on 16, 1 on 14) | to a cold process: A PAUSED, B RESUMED 93-120 ms later (16; 72-83 ms on 14), A STOPPED 0.28-0.82 s after B's RESUMED - pausing first, a trampoline (start then finish) and a finish before the start alike; a new instance of its own class: A' RESUMED 1-2 ms after A's PAUSED, A STOPPED 12-33 ms after. 16's emergency dialer: `EmergencyDialerActivity` RESUMED, PAUSED 10 ms later, `DialPadActivity` RESUMED 2 ms after, the first STOPPED 0.76 s after; Back the same way round. A floating cover closing: the cover under it RESUMED 1-6 ms after its PAUSED, its STOPPED 15-285 ms later; a cover closing back to the glance: the glance RESUMED 0-6 ms after, the cover STOPPED ~0.55 s later. **No STOPPED ever came before the next RESUMED**, so the quiet times were never needed in a measured hop. 16's SOS opened no call screen (it closes itself); 14's dialer hop not produced (the tap hit the glance) | **holds** |
| **E16 - a start's bounce** | a `showWhenLocked` screen started over the lit glance often stores RESUMED, PAUSED, RESUMED within 1-4 ms (the probe covers, the floating cover, 14's dream) | holds: a PAUSED never ends anything, the next RESUMED resets `pausedSince` |
| **E4 - a dream** (deskclock's screensaver on AC at the 60 s timeout, `screensaver_activate_on_sleep 1`; 1 on each) | starts under the kiosk with the glance in front: `SCREEN_NON_INTERACTIVE` at the dream's start with **no** `ACTION_SCREEN_OFF`; `deskclock/android.service.dreams.DreamActivity` RESUMED 65-70 ms later; today's code re-fronted twice and both starts were dropped (the dream stayed on top). A tap: the dream PAUSED, the glance RESUMED 2 ms later, `SCREEN_INTERACTIVE` with **no** `ACTION_SCREEN_ON`, the dream STOPPED ~40 ms later | **holds** (unpaired both ways; a cover) |
| **E20 - resume-while-pausing** (3 on 16, 2 on 14) | the glance's PAUSED is stored 0-3 ms **before** the cover's RESUMED, then the cover's PAUSED and RESUMED within 2 ms; the glance STOPPED 0.56-0.66 s later. Closed: the glance RESUMED 1-2 ms after its PAUSED | **holds** (`COVER(X)`); the "RESUMED before the glance's PAUSED" order wasn't produced |
| **E21 - a blocked start over a cover** (the probe cover: 2 on 16, 1 on 14; 16's SOS 2, 14's SOS 1) | the cover PAUSED, `BlockedAppActivity` RESUMED 0-80 ms later, then its own PAUSED; the cover's lit STOPPED 0.3-0.55 s after the blocked RESUMED; the keyguard bare (`mKeyguardOccluded=false`) with the re-front held off. The probe cover stays a stopped activity under the blocked task; Google's SOS was destroyed ~6.4 s after its stop (2 of 2; in the first the destroy came with a dream's start), 14's AOSP SOS at its stop | **holds** (the rule's `NOTHING` after the quiet time); the SOS is lost under a blocked start whatever we do |
| **E19 - covered in the dark, then the step aside** (the lock-up started the glance over it, `moveTaskToBack` 1 s later in the dark, a wake 3 s after) | the probe cover: back, RESUMED 2-3 ms after `SCREEN_INTERACTIVE` (2 of 2 on 16, 1 on 14). **16's emergency dialer: gone** - it ended itself when it stopped at the screen-off, covered (1) and with nothing over it (1); at the wake Home and the glance. **Google's SOS: gone**, covered (1, and rev 4's 2) and not covered (E10's 2). 14's AOSP SOS: gone (`noHistory`). The power menu: **not producible** - `GLOBAL_ACTIONS` was already in the lock-task features (113), but neither `input keyevent --duration` (§6.3) nor the console's `event send EV_KEY:KEY_POWER` gave a long press | probe holds; **the dialer doesn't** (below) |

**What this changes (flagged, not redesigned):**
1. **§7.5's step aside can't keep 16's emergency dialer or Google's SOS.** Both end themselves when they stop at a
   screen-off - with the glance over them or not - so "at the wake the cover is in front again (a dialer ...)" doesn't
   hold for Google's dialer, and E14's and E18's passes ("at the wake the dialer / the hold screen, not the glance") can't
   be reached on this image. The rule still answers right (they leave no RESUMED at the wake: the glance), but the
   kept front's skip and the step aside save nothing for these two screens; they still matter for a cover that survives
   a dark (the probe cover, a clock's timer). On the Jelly (Unihertz's dialer and SOS) it is open.
2. **Q12's trigger**: Google's SOS is lost when covered in the dark - but it is lost the same way when not covered, so
   (b)'s slow read can't keep it. Q12 as written doesn't help; the owner should hear it as "a power press ends Google's
   SOS hold screen on 16 whatever Vibb does".
3. **The pairing**: in a quick toggle our `ACTION_SCREEN_OFF` can arrive after the next `SCREEN_INTERACTIVE` stamp (once,
   273 ms dark); the build should pair by order (the n-th off event with the n-th off broadcast), not by "the newest".
4. **E20**: the order the case table names wasn't produced; the answer is the same.

### 6.4 Still for the Jelly (rev 2's J rows, unchanged; release build, no probe)

| Row | Command | Read |
|---|---|---|
| J1 | `adb shell cmd package query-activities --components -a com.android.systemui.action.LAUNCH_EMERGENCY`; the same for `android.intent.action.DIAL_EMERGENCY`; `adb shell settings get secure emergency_gesture_enabled` | Unihertz's SOS and dialer packages |
| J2 | plug in and unplug with the glance in front, then `adb shell dumpsys usagestats -c android com.agui.settings me.vibb.launcher \| grep -E "ACTIVITY_(RESUMED\|PAUSED\|STOPPED)" \| tail -30` and `adb shell dumpsys window \| grep -E "mCurrentFocus\|ChargingDialog"` | is `ChargingDialog` an activity (then it joins `notSos`) or a window |
| J3 | the owner's "yes" (Q4): only with a cancel or a hold before any call, the owner holding the phone. The gesture, cancel at once, then `adb shell dumpsys usagestats -c <J1's package>` | its class; countdown or hold |

### 6.7 The build's gate (§6cr)

The merged build (`69261051a`) on 16 and 14 with the server (the images' cached policy lacks `lock_front_reads`, read
as Off). **Pass**: the basics (SOS, a timer, a plug-in and unplug: the re-front 0.07-0.17 s after the blocked start
against today's 0.25 s), E6, E9 (+3.3-3.4 s), E13, E14, E17, E12 (access off and the switch Off: today's lines), QA H1,
M1 (the dialer 0.33-0.64 s after a re-front left alone), M3 (no unpaired screen event). **Not producible**: E18 (the
power menu), QA H2 (the SMS is held by Vibb's SMS engine, the call screened out), E1 on 14. **Found:**
- **B-1** (QA M4, 16 2 of 2): a new process with Android open dispatches `ProcessStart` before the cached switch is
  read (`PinLockRuntime.kt:469` vs `:474`/`:497`), so the glance starts over the emergency dialer as today. Small fix.
- **A-1**: a skipped LOCKED lock-up leaves Android's lock 3.6-3.9 s at the next wake (the wake bound or the SOS window);
  the skip is mostly "unsettled" because the poll stops at the off event and the lock-up comes ~0.5 s later, past
  `LOCK_UP_READ_FRESH_MS`. Small-medium fix (a read in the dark after the quiet time, then the start).
- **A-2**: after the step aside the app under the glance resumes in the dark and counts as a cover for the whole next
  screen-on (13.3-13.5 s, both images; `FrontRead.kt:252-255`). Small fix (end it at the wake bound when it was also
  paused and stopped in that dark).

**The re-run with the fixes (§7.16, `1474445ca`; §6cs)**: B-1 holds (4 of 4: the switch read before `ProcessStart`, the
dialer left alone); A-2 holds (E14b: Android's lock 3.65-3.67 s at the wake, the wake bound, not 13 s); A-1 holds
where the cover had stopped while lit (E1 on 16, M2's clock on 14 and 16, plug changes: the glance started in the dark,
none at the next wake). Left as designed: a cover still up at the screen-off (the dialer, 16's SOS hold screen, the
timer, a clock whose lit stop hadn't come) keeps the wake bound's ~3.1 s; every dark read over one said "left". Seen
once on 14: the AOSP SOS's crash leaves no STOPPED, so Android's lock stayed ~3.5 s until the keyguard's timeout (C26).

## 7. The design (rev 6-9)

### 7.1 One rule

With usage access on, while our lock is LOCKED and the screen is on, whenever the glance isn't in front:

1. **Android open** - leave (`USER_PRESENT` seen) or wait once, then the relock backstop. Unchanged
   (`RefrontPolicy.kt:226-238`, `:272-275`): it guards the PIN, not the face.
2. **Ours** - the pad's ask and its settle, one of our own starts in flight, one of our screens resumed: nothing
   (`androidLossOurs`, `RefrontPolicy.kt:180-184`).
3. **A guard** (§7.4) - a live call, the glance's own emergency flow, a ringing alarm, a VoIP ring or call: leave it, as
   today; the guard's end is a push and runs the rule.
4. **Is the bare keyguard in front, settled?** (§7.2) **Yes -> the glance** (inside the loop bound, §7.8). **No** - a
   cover, or the read hasn't settled -> **leave it, and look again when it leaves** (the glance's resume ends it; else
   the poll, §7.6).

**The exception** (§7.7): a "yes" within 3 s of a screen-on that no power change explains waits for the window's end
and reads again. **Without usage access**: today's code, unchanged (§7.12).

No package list decides anything while Android is locked: what is resumed over the locked keyguard may show there by
Android's own rule, and the owner leaves all of it alone. One platform class is named to save time,
`BlockedAppActivity` (it can never show over the lock). Package names stay for logs and for the starts with Android
open (§7.5).

### 7.2 Reading the front: one closed rule (rev 9)

Rev 5-8 patched the fold rule by rule, and each patch opened a new edge (a phantom Home cover, a cover that never ends,
resume-while-pausing). Rev 9 replaces it with one small definition: **what is in front is the newest activity that was
resumed, unless it was stopped while the screen was lit.** Rev 8's per-activity "any RESUMED without STOPPED" set, the
pre-fence special case and the per-kind fences go; the same cases come out of the one rule (table below).

**The state** (pure `lock/FrontRead.kt`): `N` - the newest RESUMED in the fold whose activity isn't
`android/com.android.internal.app.BlockedAppActivity`, with its stamp and an `ended` flag, and `pausedSince` - a PAUSED of `N`'s class newer than `N`'s RESUMED; `dark` - open or closed,
`darkAt` - the last paired `SCREEN_NON_INTERACTIVE`; `wakeAt` - the last paired `SCREEN_INTERACTIVE`; `blockedSince` - a
`BlockedAppActivity` RESUMED read after our loss.

**What an event does to the fold** (in Android's order; stamps are wall time):

| Event | Effect |
|---|---|
| RESUMED of `BlockedAppActivity` | `blockedSince` = true; `N` unchanged (it can never show over the lock: transparent to the rule) |
| RESUMED of any other activity `a` | `N` = `a`, `ended` = false, `pausedSince` = false (a hop's next screen, a cover over a cover, a floating cover, resume-while-pausing, the glance itself - all just "newer") |
| PAUSED of `N`'s class | `pausedSince` = true; it never ends anything (a PAUSED is never leaving) |
| PAUSED of anything else | nothing |
| STOPPED of `N`'s class, `dark` closed, `pausedSince` | `ended` = true. Matched by class, so the PAUSED is what ties the STOPPED to *this* instance: WM reports an activity's PAUSED before its STOPPED (§12 item 1, 14 and 16); a hop within one class (A starting a new A) leaves the old A's PAUSED *before* the new RESUMED, so the old one's later STOPPED finds `pausedSince` false and ends nothing (rev 10's M2) |
| STOPPED of anything while `dark` is open, or of another activity | nothing (the sleep's stops never end a cover; an older activity's stop doesn't matter) |
| `SCREEN_NON_INTERACTIVE` paired with our `ACTION_SCREEN_OFF` (within 2 s; paired by order - the first unused broadcast of its kind from 250 ms before it on, never "the newest": §6.6's finding 3) | `dark` = open, `darkAt` = its stamp |
| `SCREEN_NON_INTERACTIVE` not yet paired and younger than 2 s (our broadcast comes ~0.5 s after it) | the fold stops there: events after it wait, the read is `UNSETTLED` until the pairing is decided (rev 10's L1) |
| `SCREEN_INTERACTIVE` paired with our `ACTION_SCREEN_ON` | `dark` = closed, `wakeAt` = its stamp |
| either screen event unpaired (a dream's start or end, the phone still interactive) | nothing |
| the wake bound: 3 s after `wakeAt` (by our clock) with no RESUMED after `wakeAt` other than `BlockedAppActivity`'s | **`N` resumed before `darkAt`** (from before the dark) -> `ended` = true (a cover that finished in the dark leaves no STOPPED of its own - `ACTIVITY_DESTROYED` isn't in the SDK [sdk 37]); **`N` resumed inside the dark** (after `darkAt`, before `wakeAt`: a cover that turned the screen on - SOS by the gesture from a dark phone, an OEM's SOS) -> nothing: it ends only by a lit STOPPED (worst case an A; rev 10's H1); **no `N`** (an empty fold) -> `N` = none-ended, the front `NOTHING` (rev 10's M1) |
| a stamp later than now + 1 s, a wall-clock change, or the next read's window can't reach the last read's newest stamp (the fold not read for more than 60 s - the glance in front, Android open, a long dark - so events may be missing) | the fold resets; the next read is a first read (§"Which read") |

**The front**, read from the state:

| `N` | `Front` |
|---|---|
| ours (`PinLockActivity`, `VoipWakeActivity`, `calls.InCallActivity`; and `HomeActivity`, `LockActivity`, which never show over the keyguard), alive in this process and resumed by our own lifecycle | `OURS` |
| ours, but not resumed now (the glance lost the front, Home under the keyguard) or no instance alive (a new process) | `NOTHING` once **settled** (below), else `UNSETTLED` |
| not ours, not `ended` | `COVER(N)` |
| not ours, `ended` | `NOTHING` - in the poll, and for the LOCKED lock-up, only after the quiet time: no new activity event for 400 ms, **2 s when the ended `N` is in the emergency set** (§7.6's wording; rev 10's L2); inside the quiet time it counts as `COVER(N)` |
| none in the fold | `UNSETTLED` - except after a paired wake with no RESUMED within 3 s (the wake bound): `NOTHING` |
| usage access off, or the off switch (§7.14) | `NO_ACCESS` - today's code |

**Settled** (when a read may say `NOTHING` with `N` ours): after the glance's loss, the read holds the glance's STOPPED,
or a `BlockedAppActivity` RESUMED after the glance's PAUSED plus one more read with nothing new (so a cover whose
RESUMED is still in the storage lag isn't missed: by §12's single-handler order, an activity resumed before the glance
stopped is stored before the glance's STOPPED). A new process (no instance alive) is settled by its first read plus
one more read with nothing new (the storage lag; rev 10's L4).

**Which read, up to when** - every read is the same fold; the reads differ only in how far they must reach:

| Read | Must reach | Uses |
|---|---|---|
| a loss (the glance paused/stopped) | the glance's PAUSED (then settled as above) | §7.1 |
| the poll | now | §7.6 |
| a wake (the backstop, a notice or plug wake, the confirm at a wake) | `wakeAt`, then the first RESUMED after it or the wake bound | §7.5 |
| the LOCKED lock-up | nothing new: the state in memory, if a read settled after the glance's last loss; else `UNSETTLED`. An `N` ended within the quiet time is still a cover here (a power press in a dialer's trampoline gap must not start the glance in the dark over its next screen; rev 10's L3) | §7.5 |
| the Android-open lock-up's follow-up read | the paired `SCREEN_NON_INTERACTIVE`, and the front is the state **at that event** (events after it - the sleep's, the glance's own start - not folded in); not reached, or unpaired -> `UNSETTLED` (rev 9's L2: never our own screen-off stamp, ~0.5 s late) | §7.5 |
| the kept front with Android open (after Home or our screen pauses) | now, every 200 ms until settled, **10 s at most** (rev 9's L1), then unknown | §7.5 |
| `RemoteLock`, a rule boundary, `ProcessStart` with Android open | now, back to the last paired `SCREEN_INTERACTIVE` however old (an hour at most) | §7.5 |
| a first read with Android locked (a new process - every overnight launcher update - or after a reset) | now, back to the last paired `SCREEN_INTERACTIVE` (an hour at most), so the old glance's and any cover's events are in it; then the wake bound applies to it as to any wake (rev 10's M1) | §7.5, K9 |

The window: while the fold is kept, each read asks from `max(last newest stamp - 1 s, now - 60 s)` to now + 1 s; a read
that must reach further back (a first read, Android open) asks from its point. Reads run on the read executor, never on
main (rev 4 §7.3); a re-front asks one more read and goes only if it still says `NOTHING`.

**Every case, checked against the rule:**

| Case | Events | Answer |
|---|---|---|
| K1 a blocked start over the glance (a Jelly plug-in) | `BlockedAppActivity` RESUMED, PAUSED, STOPPED | `N` = the glance, not resumed; settled on the blocked start's RESUMED + one read -> `NOTHING` (~0.2-0.3 s, as today) |
| K1 an ordinary app over the glance | X RESUMED, then its sleep STOPPED (lit: the keyguard is bare, the screen on) | `COVER(X)`, then `ended` -> `NOTHING` after the quiet time (~1-1.3 s) |
| K2 a `showWhenLocked` cover; a floating one over the lit glance (C8) | X RESUMED | `COVER(X)` |
| resume-while-pausing (rev 8's M2) | X RESUMED before the glance's PAUSED [meas: E20 - not that order: on 14 and 16 the glance's PAUSED was stored 0-3 ms before X's RESUMED, then X PAUSED and RESUMED again within 2 ms, §6.6] | X is newer than the glance's RESUMED -> `COVER(X)` |
| a hop A -> B (16's emergency dialer, SOS to its call screen) | A PAUSED, B RESUMED, A STOPPED | `COVER(A)` then `COVER(B)`; A's STOPPED is not `N`'s |
| a hop within one class (A starts a new A) | A PAUSED, A' RESUMED, A STOPPED | `N` = A' with `pausedSince` false; the old A's STOPPED ends nothing -> `COVER(A')` (rev 10's M2) |
| SOS by the gesture from a dark phone (rev 10's H1) | the SOS RESUMED, possibly before the paired `SCREEN_INTERACTIVE` [meas: E10 - after it on 14 and 16: the gesture's first press wakes the screen, the SOS RESUMED 1.10-1.15 s after the paired `SCREEN_INTERACTIVE` (5 of 5), so it reads as a RESUMED after `wakeAt`, §6.6] | `N` resumed inside the dark: the wake bound doesn't end it -> `COVER(SOS)` until a lit STOPPED, also past §7.7's window |
| a trampoline that finishes first | A STOPPED, then B RESUMED (later) | `NOTHING` for the gap - held by the quiet time (2 s for the emergency set) [meas: E16 - not seen: in every hop, the trampolines and a finish-first included, the next RESUMED came before the old STOPPED, §6.6] |
| K3 a cover leaves and WM resumes the glance | the glance RESUMED, then X STOPPED (WM's normal order: the revealed activity resumes before the leaving one stops [meas: E16: the glance RESUMED 0-6 ms after X's PAUSED, X STOPPED 0.5-0.6 s later, §6.6]) | `OURS` |
| a cover finishing into another cover (a floating dialog over SOS closes) | Y RESUMED over X; Y leaves: X RESUMED, then Y STOPPED - or Y STOPPED first, X RESUMED within the quiet time [meas: E16: X RESUMED 1-6 ms after Y's PAUSED, Y STOPPED 15-600 ms later; the second order not seen, §6.6] | `COVER(X)`; in the second order `NOTHING` only for the gap, held by the quiet time |
| K4 a cover leaves into a task that can't show (C26) | X STOPPED (lit) | `NOTHING` after the quiet time -> the glance |
| K6 a cover finishes in the dark | its STOPPED in the dark ignored; at the wake no RESUMED of it | the glance's RESUMED (if its task is next) -> `OURS`; else the wake bound at 3 s -> `NOTHING` |
| K6 a cover survives the dark | its sleep STOPPED ignored; WM resumes it after `wakeAt` | `COVER(X)` (its RESUMED within 3 s [meas: E10: 1-42 ms after `SCREEN_INTERACTIVE`, §6.6]) |
| rev 9's M1: a cover finished in the dark, then another cover or a blocked start at the wake | an alarm's FSI RESUMED / `BlockedAppActivity` RESUMED | the alarm is newer -> `COVER(alarm)`, the old cover gone; a blocked start is transparent -> the wake bound at 3 s -> `NOTHING` |
| rev 9's H1: the lock-up from Home or an app, then a lit loss | Home's PAUSED/STOPPED in the dark; the glance RESUMED at the wake; `BlockedAppActivity` | `N` = the glance (newer than Home) -> the blocked start's loss reads `NOTHING` - no phantom cover |
| a blocked start over a running cover (a plug-in during SOS) | X resumed earlier; `BlockedAppActivity` RESUMED; X's lit STOPPED | the bare keyguard is what shows (the blocked start sleeps on top): `NOTHING` once X's STOPPED is read -> the glance, per the owner's rule; whether X survives under it is Android's [meas: E21 - the probe cover stays as a stopped activity under the blocked task; Google's SOS is destroyed ~6.4 s after its lit stop, 14's AOSP SOS at its stop; Android's lock shows meanwhile, §6.6] |
| K7 our start dropped | no glance RESUMED | `N` as before the start: ended or ours-not-resumed -> retry |
| K8 a skipped start, then the cover goes | X STOPPED (lit) | as K4 |
| K9 a new process (an overnight update, a crash) | no instance of the glance alive; the first read reaches back to the last paired wake | `N` = the old glance or a cover from its events; the old glance -> `NOTHING` after the first read + one more; an empty fold -> the wake bound's `NOTHING` (rev 10's M1) |
| K14 a dream | its screen events unpaired; the dream's activity RESUMED, later STOPPED | `COVER(dream)`, then as K4 |
| K18 events late | the read doesn't reach its point | `UNSETTLED` |
| the Android-open lock-up (rev 8's H2) | up to the paired `SCREEN_NON_INTERACTIVE`: the app or dialer RESUMED | `COVER(app)` -> the emergency set decides |

**What the rule rests on that only the emulator can settle** (marked [assumed] above):
1. the paired screen events bracket the sleep's PAUSED/STOPPED and come before the wake's RESUMED (the QA read them as
   posted at the start of the wakefulness change on 14 and 16; the order against activity events is a different
   path) - **E10** [meas, §6.6: holds on 14 and 16];
2. a surviving cover's RESUMED after a wake is stored within 3 s (measured lags 6-97 ms, one +216 ms), and a cover
   that turns the screen on (SOS by the gesture from the dark) is stored either inside the dark or after the wake - the
   rule is safe both ways, E10 tells which - **E10** [meas, §6.6: 1-42 ms; the gesture's SOS after the wake];
3. a cover finishing into another cover (a hop, a floating cover closing, the glance revealed) has the next RESUMED
   before its STOPPED, or within the quiet time - **E16** (the SOS apps' and the dialer's own hops; calls, alarms and VoIP
   are behind guards); a PAUSED before an activity's STOPPED is read in AOSP (§12 item 1), not measured per app
   [meas, §6.6: the next RESUMED first in every hop on 14 and 16];
4. a dream's screen events don't pair with our broadcasts - **E4** [meas, §6.6: holds on 14 and 16];
5. resume-while-pausing and the floating cover stamp as the rule says - **E20**, rev 4 §6.5 (L6, measured) [meas, §6.6];
6. a cover under a blocked start, and one covered in the dark, survive or not (the outcome, not the rule) - **E21**,
   **E19** [meas, §6.6: the probe cover survives both; 16's emergency dialer and Google's SOS end themselves at any
   screen-off stop, covered or not].
The rest is measured (the blocked start's own pause and stop, the single-handler order of §12, the storage lag) or our
own lifecycle.

### 7.3 When the rule runs

- the glance's pause or stop (push): a read at once, then every 200 ms while unsettled; the check as soon as a read
  settles, 200 ms after the loss at the latest (`PAUSE_REFRONT_MS`) - an unsettled read then leaves it;
- **the glance's window focus** (push; the owner, 2026-11-29): `onWindowFocusChanged(false)` while resumed - a window
  took the focus (the pad, the power menu, the assistant, a crash dialog; after a SystemUI restart its keyguard
  [assumed]) - a read and a log line naming whether an activity changed; `onWindowFocusChanged(true)` - the rule runs
  at once (whatever is in front now decides). Only window focus sees system windows: they don't take top-resumed, and
  `onTopResumedActivityChanged(true)` comes only once the glance is resumed (a no-op as a trigger, dropped);
  `onTopResumedActivityChanged(false)` may come before the pause when another *activity* takes the top [assumed] - the
  read starts there. What each tells on 14 and 16 is [assumed] until row E15;
- the poll, while the glance is out of front with the screen on (§7.6);
- a guard's end (push): Telecom's or our call ended (`TelephonyCallback` IDLE, `CallsEnded`), the alarm's or VoIP's
  notification went, the emergency flow's call ended or its 2 min passed;
- a power change's late stamp: the screen-on is now tagged, the exception's wait ends (§7.9 row 10);
- the screen-off (the lock-up's read, §7.5), the screen-on, and after each of our own starts (§7.6).

### 7.4 The guards

Kept as today's yields, for their whole length (the design QA's M2 - rev 5's 2 s guards weakened them, and the
STOPPED rule already covers the hops they would have raced): our call and Telecom's (`call`/`system_call`, for the
whole call), the glance's own emergency flow (2 min, or its call's end), the clock's ringing alarm (while its
ringing notification is posted, at most `ALARM_NOTICE_MAX_MS`), a VoIP ring or call (its phase). Two changes:
- **their ends run the rule** (§7.3) - the system dialer's call end now by `TelephonyCallback` (rev 6's M1), and,
  since that reports the default SIM only, by `isInManagedCall` read again every 2 s during the guard (rev 7's M5;
  today's 2 s recheck, kept for calls);
- **the flow's, the alarm's and VoIP's yields end early** when a settled, quiet read shows their screens STOPPED and
  nothing in front - a stuck ringing notification no longer keeps Android's lock up for 15 min, and a VoIP app whose
  call screen can't show over the lock gets the glance (with the reopen once, §7.11). A call's yield never ends early:
  Telecom's trampoline and in-call screens hop across processes.

### 7.5 Our own starts: one input, one rule for doubt

Every start of the glance asks one pure function, `glanceStartAllowed(front, guards, androidLocked)`. **One rule for
doubt** (the design QA's M4): `UNSETTLED` or a read too late -> **no start**, everywhere. With Android locked the poll
goes on and the rule brings the glance once a read settles; with Android open the phone still locks (`lockNow` where
the start was meant to lock it - `RemoteLock`, `ProcessStart`'s relock; Android's PIN secures it) and the wake's read
decides. The cost is an A, never a B. The time-rule screen itself is not the glance and keeps today's start (its own
Nødsamtale; a rule must not hang on a lag) - only its *glance* start (`TimeRuleShown`) takes the input.

- **Android locked**: allowed when the front is `NOTHING` or `OURS` and no guard is open. A `COVER` -> no start; the
  poll runs from the skip with its second fence (§7.2, K8).
- **Android open** (the LOCKED edge from UNLOCKED: the screen-off's lock-up while the kid was in an app, a parent's
  remote lock, `ProcessStart`; a rule boundary's start of the time-rule screen): a read back to the last
  `SCREEN_INTERACTIVE` (the design QA's H2: a cover up for more than a minute is still found). Allowed unless a guard is
  open or the front is in the **emergency set**: every system handler of `ACTION_LAUNCH_EMERGENCY` - a new resolver,
  `emergencySosHandlers`, since `emergencySosPackage` returns one (`server/AppEnforcer.kt:177-190`) and the 16 image
  has two - every system handler of `DIAL_EMERGENCY` and `com.android.phone.EmergencyDialer.DIAL`
  (`calls/EmergencyDialer.kt:26`), the cell broadcast receivers (`AppEnforcer.kt:880-888`), or an app with a ringing
  alarm's full-screen intent posted now (`ringingAlarmShape`, `RefrontPolicy.kt:352`).
- **The screen-off's lock-up keeps its order** (the design QA's M6): it stays synchronous and first on main, before
  anything else of the screen-off (`PinLockRuntime.kt:555-566`, bug 25b-B; design 32: nothing before the lock's
  `onCreate`). It never waits for a read:
  - *our lock LOCKED* (a cover over the keyguard at the screen-off): it decides from the fold already in memory - the
    poll has kept it fresh within 200 ms while the glance was out of front - a field read on main, no binder call; a
    fold with no settled read since the glance's last loss is `UNSETTLED` -> no start (rev 8's L1);
  - *Android open*: a **front kept in memory from our own callbacks** (rev 8's M1): when Home (`HomeActivity`) or one
    of our other screens pauses or stops with Android open (`HomeActivity.onPause` `ui/HomeActivity.kt:579`,
    `onStop` `:699`), the executor reads every 200 ms until a RESUMED newer than Home's is read - 10 s at most, then the
    front is unknown (today's lock-up and the step aside) - and keeps the front (`PinLockRuntime.keptFront`: package,
    class, ended); Home's resume (`:513`) clears it. Most screens the kid opens over the
    phone start from Home - the emergency dialer, and Google's SOS screen from the power menu's Emergency button, which
    the power menu offers under lock task when the server turns on `GLOBAL_ACTIONS` (`LockTaskHelpers.kt:192-201`). The
    lock-up skips the start when that front is in the emergency set and not stopped - a field read on main, so the order
    holds. For Google's SOS on 16 the skip saves nothing at this screen-off: it closes itself at any screen-off stop,
    covered or not (rev 4 §6.5, and E10/E19 in §6.6) - the skip still keeps the glance off any screen of the set that
    does survive a dark (an OEM's, an alert).
  - *What none of our callbacks sees* (an alert or the power menu's SOS over another app, a screen opened from such an
    app): the glance starts as today, and the read above follows on the executor, fenced at the screen-off. If it finds
    an emergency-set cover, **the glance steps aside while still dark** (`moveTaskToBack`, which works under the kiosk's
    lock task - rev 4 §6.5's M4 row) and `lockOnTop` becomes false (rev 8's L4); at the wake a cover that survives being
    stopped is in front again (the probe cover is back 2-3 ms after the wake [E19, §6.6]). 16's emergency dialer and
    Google's SOS hold screen don't survive it: each ends itself when it stops at a screen-off, covered or not [E10, E19,
    §6.6], so for them the step aside saves nothing - the rule still answers right (they leave no RESUMED at the wake:
    the glance, or the wake bound's nothing); an alert is not measured, the Jelly's (Unihertz's) dialer and SOS are
    open. If the screen came back on first (a quick double
    press), the glance steps aside at once on the read's verdict - a frame or two of the glance over it. An unsettled
    read there leaves the glance (today's lock-up). When the cover later closes into Home behind the keyguard, that is
    K4 (R16). Rows E14, E17, E18, E19.
  - Rejected: waiting on main (~30 ms) at the screen-off for a read started then - it would put a binder read before the
    lock's `onCreate`, which design 32 and bug 25b-B keep first.
- **The screen off** (a notice wake, a remote lock or a `CallsEnded` in the dark): the front before the dark from the
  fold (§7.2); the wake's read decides afresh.
- **Without access, or with the off switch**: each start's own gate, as today.

The ten start paths (five of them new to 144):

| Start | Where | Today's own gate | Rev 9 |
|---|---|---|---|
| the screen-off lock-up | `PinLockRuntime.kt:538-569`, `LockUpPlan.kt:32-36` | a call, `lockOnTop` | + the input: the fold in memory (LOCKED); the kept front, then the follow-up read and the step aside (Android open) |
| the `ScreenOn` backstop | `PinLockState.kt:186-192` | resumed, `faceOnTop`, a call, VoIP | + the input from the wake's fenced read (K6) |
| `CallsEnded` (new to 144) | `PinLockState.kt:208-212`, dispatched `PinLockRuntime.kt:876` | LOCKED | + the input |
| `VoipEnded` (new) | `PinLockState.kt:232-239` | `otherScreen` (calls, the emergency flow, an alarm) | + the input |
| `RemoteLock` (new) | `PinLockState.kt:214-219` | a call, VoIP | + the input; unsettled -> `lockNow` without the glance |
| the notice wake (new) | `PinLockRuntime.kt:1398-1428`, `NoticeWakePlan.kt:56` | `NoticeBusy` | + the input: never over a cover up before the dark |
| `VoipRinging`'s card and wake | `PinLockState.kt:223-229` | `otherScreen`, the platform ring | + the input |
| the time rule (new): `TimeRuleShown`; a rule boundary's time-rule screen | `PinLockState.kt:241`, `TimeRulesRuntime.kt:440-444`, `ui/LockActivity.kt:673-677` | Android locked: waits for the unlock | `TimeRuleShown` + the input; the boundary's screen waits while the front is in the emergency set (today's start otherwise) |
| `ProcessStart`, `showIfLocked`, Home's locked resume | `PinLockState.kt:162-172`, `PinLockRuntime.kt:1491-1494`, `ui/HomeActivity.kt:541` | a call, VoIP | + the input; unsettled -> no glance (LOCKED: the poll; Android open: the relock) |
| the re-front | `PinLockRuntime.kt:1790-1797` | the rule | the rule (§7.1) |

### 7.6 The safety net: the poll and the confirm

**The poll** (K4, K8, K14): while the screen is on (`isInteractive`), our lock LOCKED, Android locked, the access on and
the glance not resumed, **one read about every 200 ms** (the owner, 2026-11-29; it replaces rev 5's 0.5 s / 2 s and
today's 2 s recheck, `EXEMPT_RECHECK_MS`). Not during a call's yield (its end is a push and starts a read). It stops when
the glance resumes, the screen goes off or Android opens. Each poll is the rule: it re-fronts only on `NOTHING`, which in
the poll needs the cover's STOPPED **and** the quiet time - two reads 400 ms apart, so at least the next-but-one poll
after the last activity event - never over a cover, nor in a hop's gap: the hopping cover is PAUSED, not STOPPED, until
its next screen resumed, and a stop that comes before the next screen's RESUMED (a trampoline that finishes first) is
held by the quiet time - 0.4 s, and 2 s when the last cover to stop was in the emergency set, whose own hops (SOS to
its call screen, the dialer's two activities) are what the guards don't cover; a trampoline that finishes before a cold
next process is up can take longer than either [meas: E16 - not seen; a cold process's hop was 72-120 ms from the PAUSED to the next RESUMED, the old STOPPED always after it; 16's emergency dialer 2 ms; 16's SOS opened no call screen here, 14's crashes at its call; §6.6].

Cost: each read is one `queryEvents` of a few seconds (median 1 ms, p99 6-19 ms [meas]) and a post - no wake lock, no
alarm; the screen is on, so the CPU is awake anyway. At 5 reads a second that is ~0.5 % of one core while yielded
[estimate from the measured query]. The poll can't see faster than the storage lag (6-97 ms from a cover's start to
its event [meas]); 200 ms is about two lags. A yield lasts as long as its cover: seconds for SOS (~20 s on 16), up to
15 min for a ringing alarm (~4,500 reads, ~5 s of CPU), a VoIP call's length, hours only for a dream on a charger
[meas: E4 - a dream starts under the kiosk on 14 and 16 and is a cover the poll sees; hours on a charger stays an estimate] - ~18,000 reads (~18 s of CPU) an hour. (Rev 5's "~120 more reads" for its 0.5 s minute was ~90;
moot at 200 ms.) A read with Android open (§7.5) reaches back to the last screen-on - one per start, on the executor.

**The confirm** (K7): after each of our starts with the screen on, the glance must resume within `CONFIRM_MS` = 1 s
(measured resumes 205-302 ms after a re-front's start [meas]). If it didn't: a fenced read - `NOTHING` -> one more start
(counted in the loop bound, §7.8); a cover -> leave it; unsettled -> read again. A start that threw goes the same way at
once.

### 7.7 The exception: the SOS gesture's window after a power-button wake

Kept from rev 4 (Q6), the only timing rule with the access on: a `NOTHING` read within the window (3 s from the raw
`lastScreenOnElapsed`) of a screen-on that isn't a power change's wake (`screenOnPowerWake`, `RefrontPolicy.kt:728-752`)
waits for the window's end + 250 ms, then asks a fresh settled read: still `NOTHING` -> the glance; anything in front
-> leave it. The gesture needs presses under ~0.3 s apart, and at that slowest pace the SOS came 1.0-1.1 s after a
blocked start at press 1 (3 of 3 on 16; 0.95-1.1 s, 2 of 2 on 14) [meas]; a re-front in that second covers an SOS that
starts in the storage lag (R10). Cost: Android's lock up to ~3.25 s (~3.75 s from the real wake). A tagged screen-on has
no wait; a late stamp ends the wait (§7.3).

### 7.8 The loop bound, with a ceiling

A re-front (or a confirm's retry) after which the glance stays resumed less than `STABLE_MS` = 2 s counts; after
`LOOP_BOUND` = 3 counted in a row no more re-fronts until the glance resumes by itself and stays 2 s. **And a ceiling**
(the design QA's M4): at most `SCREEN_ON_CEILING` = 6 re-fronts per screen-on in all (a new count at each screen-off and
`USER_PRESENT`), so a cover that comes back every few seconds gets six flashes of Android's lock, not one at each return;
after it, Android's lock until the screen goes off. A dream on a charger is one screen-on for hours: the ceiling also
starts again once the glance has held the front for 5 min, so a cover that came back six times early doesn't leave
Android's lock for the rest of a long screen-on. Rev 4's cap and budgets (`FaceRefronts`, `RefrontPolicy.kt:75-151`)
stay for the no-access path. Q10.

### 7.9 The 34 rules (the inventory, verified against the code at b0b1bf49a)

Verdicts for a phone with usage access on; without it every row runs as today (§7.12). DROP = removed;
ONLY-WITHOUT-ACCESS = not used with the access; SIMPLIFY = its own logic changes; KEEP = its logic unchanged - a start
that only gains §7.5's input is KEEP (the design QA's L: one rule for rows 16-25). RP = `lock/RefrontPolicy.kt`, RT =
`lock/PinLockRuntime.kt`, ST = `lock/PinLockState.kt`.

| # | Rule (file:line) | Verdict | Why (one line) |
|---|---|---|---|
| 1 | `androidLossStep` (RP:272-280) | SIMPLIFY | Android open/wait, ours, the guards as today, then "nothing in front, settled?" (§7.1); the fresh-loss and cap rows go (rows 11, 12) |
| 2 | `relockBackstop`, `AndroidWait`, `faceStep`, the sleep check (RP:237-238; `AndroidLockPlan.kt:82-90`; RT:794-803) | KEEP | guards the PIN, not the face |
| 3 | `exemptYield` `call` / `system_call` (RP:242-243) | KEEP | a guard for the whole call (the QA's M2, H2); its end now runs the rule (`TelephonyCallback`, `CallsEnded`) |
| 4 | the emergency flow, 2 min (RP:244; RT:1068-1071, :1823-1828) | SIMPLIFY | the yield as today; ends early on a quiet read with its screens STOPPED and nothing in front |
| 5 | the alarm yield: the listener's ring (RP:456-458), the 3-min `AlarmManager` window (RP:310-327) | SIMPLIFY | the ring's yield as today, ending early as row 4; the 3-min window not used with the access |
| 6 | the `voip` yield (RP:248) | SIMPLIFY | the yield as today, ending early as row 4 while IN_CALL; `voipPlatformRing` and its grace (`VoipCallPlan.kt:255-258`, RT:966-990), the ring card stay; the call screen's reopen once (§7.11) |
| 7 | SOS by timing: `sosGestureLikely`, `sosMarkAtPause`, `noteProbableSos`, `SOS_PAUSE_GRACE_MS`, `SOS_FLOW_MS`, `sosMarkKept`/`LogDue`, `sosFlowNow` (RP:607-666; RT:1720-1729) | ONLY-WITHOUT-ACCESS | the events name SOS; the exception (§7.7) is its only remnant |
| 8 | `narrowForSos` / `LockTaskChrome.sosYield` (RT:1731-1740, called at RT:1778) | DROP | dead as the face: called with `sos && inputs.android == null`, and with `android == null` the check is `Stop` (RP:228) |
| 9 | the power tag: `powerWokeScreen`, `powerWakeTag`, `POWER_WAKE_*` (RP:695-752) | KEEP | the exception tells a plug change's wake from a press by it |
| 10 | `powerLook` / `powerRecheck`, `POWER_RECHECK_MS`, `POWER_LOSS_*` (RP:704-779; RT:1588-1603) | SIMPLIFY | "a stamp arrived -> run the rule now" (ends the exception's wait); no mark to clear |
| 11 | `FaceRefronts`: cap 2, budget 3, 4 budgets (RP:75-163) | SIMPLIFY | the loop bound with its ceiling (§7.8) |
| 12 | `androidFreshLoss` / B-3: rechecks never re-front (RP:277; RT:1689-1693) | ONLY-WITHOUT-ACCESS | the poll's fenced, quiet re-front is the fix for C26 |
| 13 | `EXEMPT_RECHECK_MS` 2 s (RP:190) | SIMPLIFY | the 200 ms poll (§7.6) |
| 14 | `androidLossOurs` (RP:180-184): the open ask 2 min, its 1 s settle, our own start 2 s, `ownOthersResumed` | SIMPLIFY | all kept as lag guards (the pad is a window); the cancelled ask's 2 min (RT:197-210) ends at a read that shows the pad's emergency dialer STOPPED |
| 15 | `PAUSE_REFRONT_MS` 200 ms; 700 ms in the window (RP:290, :617-620) | SIMPLIFY | the check when a read settles, 200 ms at the latest; the 700 ms not used with the access |
| 16 | the screen-off lock-up (`LockUpPlan.kt:32-36`; RT:538-569) | KEEP | + the input: the fold while LOCKED; with Android open the kept front, then the follow-up read and the step aside (§7.5) |
| 17 | `lockOnTop` / `newIntentPauseKept` (`LockUpPlan.kt:66-90`) | KEEP | only skips needless restarts |
| 18 | the `ScreenOn` backstop (ST:186-192) | KEEP | + the input from the wake's fenced read |
| 19 | `CallsEnded`'s start (ST:208-212; RT:876) | KEEP | + the input |
| 20 | `VoipEnded`'s start (ST:232-239) | KEEP | + the input |
| 21 | `RemoteLock`'s start (ST:214-219) | KEEP | + the input (its own read with Android open) |
| 22 | the notice wake (RT:1398-1428; `NoticeWakePlan.kt:56`) | KEEP | + the input; `NoticeBusy` (RT:1369-1379) has no SOS or alert |
| 23 | `VoipRinging`'s card and wake (ST:223-229) | KEEP | + the input; `otherScreen` (RT:1014) lacks SOS and alerts |
| 24 | `TimeRuleShown`; the time-rule start (ST:241; `ui/LockActivity.kt:673-677`; `TimeRulesRuntime.kt:440-444`) | KEEP | + the input; with Android locked it already waits for the unlock (`KeyguardCover.kt:130-140`) |
| 25 | `ProcessStart`, `showLockLater`, `showIfLocked`, Home's locked resume (ST:151, :162-172; RT:1491-1494; `ui/HomeActivity.kt:541`) | KEEP | fail closed; + the input once a read settles |
| 26 | `KeyguardCover.afterAndroidUnlock` (`KeyguardCover.kt:130-140`) | KEEP | our screens that aren't `showWhenLocked` wait for the unlock (K1) |
| 27 | `lockTaskEntry` START_HOME / STOP_OWN (`LockTaskRoot.kt:56`) | KEEP | the lock task's root |
| 28 | the alarm's re-sends (RP:419-521; RT:1103-1127) | KEEP | while UNLOCKED the lock-up still covers a ringing clock |
| 29 | `CameraLock` / `KEYGUARD_DISABLE_SECURE_CAMERA` | KEEP | the owner, 2026-11-29 |
| 30 | the status bar, its heal, `systemHomeHealDue`, `gestureAsk*` (`StatusBarHealPlan.kt:80-146`) | KEEP | windows and Home |
| 31 | `askRecoveryDue`, `padDropRetryDue`, `askAgain` (`AndroidLockPlan.kt:127-157`) | KEEP | a dropped pad or ask |
| 32 | `BootCover`, `BootHome`, the pad gate | KEEP | no events before the first unlock |
| 33 | `KidInCallService.retryIfHidden` 300 ms (`calls/KidInCallService.kt:193`, `:246-256`) | KEEP | our own call screen's start check |
| 34 | the `exemptYields` report (RT:1781-1786) | SIMPLIFY | counted by class (cover, guard, ours, the exception, the poll's re-fronts) |

**Counts: DROP 1, ONLY-WITHOUT-ACCESS 2, SIMPLIFY 10, KEEP 21** (34). Rev 5's 16 SIMPLIFY fall to 10: rows 3 (the call
guards back to today's), 16 and 18-22 (a start that only gains the input is KEEP).

### 7.10 Usage access required on every phone (the owner's Q1 (b)) - server, launcher and contract in one commit

The step must be *read* on every phone, not only required (the design QA's H1 of rev 6): today the server reads
`usage_access` only from the report's `time_state.usage_access` (`setup_status.rs:887-890`), the launcher sends that
only with app groups (`timerules/TimeRulesRuntime.kt:225`, `if (tp.groups.isEmpty()) null`; no time policy at all
returns at `:213`), and an absent reading is never missing (`setup_status.rs:661-662`) - so a wider When alone would
show nothing on exactly the phones without groups, while the phone's own `readings()` (`setup/SetupReadings.kt:160`)
counts it. So, in one commit:
- **the launcher** adds `usage_access` to the `setup` report's `ownReadings` (`SetupReadings.kt:112-125`;
  `UsageAccess.granted`, `null` when unreadable);
- **the server reads it** (rev 8's H1 - rev 7 named the wrong loop: `part.readings`, `setup_status.rs:891-893`, walks
  the integrations' `SetupPart`, `integrations/mod.rs:68`, not the phone's report): the report's `setup` is read only
  through `REPORT_READINGS` (`setup_status.rs:697-706`), which drives `readings_of` (`:838`) and `clean_value` (`:713-719`)
  - `clean` drops every key not listed before `setup_json` is stored. So `"usage_access"` joins `REPORT_READINGS`; the
  `time_state` put (`:887-890`) stays after it and overrides only when present (a phone with groups). The contract
  test `clean(report) == report` (`setup_status.rs:1559-1562`) holds with the new example key.
  `time_state.usage_access` stays as it is (groups only), so `contracts/core/app_groups.json` is unchanged;
- **the contract** `contracts/core/setup_steps.json`: the `usage_access` row (`:14`) `"when": "groups_or_front_reads"`
  and `"features": ["app_groups", "lock_front"]`, and a features row `{"key": "lock_front", "page": "lock", "anchor":
  "lock-front-reads"}` next to `glance` (`:41`); the `report` example (`:52`) gains `"usage_access": true`; case `:102`
  becomes "design 144: App usage data off, no group with a limit, the reads on: missing" with `missing:
  ["usage_access"]`, `count` 0 -> 1, `setup_row` false -> true (inputs gain `"front_reads": true`); a new case "the reads
  off and no group: doesn't apply" (`missing: []`); a new case "the reads on, no Android lock: doesn't apply"; every
  other case gains `"front_reads": true`. The reading's path (the access off in the `setup` report with no
  `time_state`) can't be a contract case - cases take readings directly - so it is a server unit test of
  `readings_of` from a stored `setup_json` with no `time_state` (rev 9's L3);
- **when it applies** (rev 8's M4 - with the off switch Off and no groups, an orange line for something the parent
  turned off would break "a choice is never a warning"): a new `When::GroupsOrFrontReads` /
  `StepWhen.GROUPS_OR_FRONT_READS` (`"groups_or_front_reads"`) - `app_groups || (front_reads && android_lock)`: app
  groups with a limit, or the reads on with Android's lock in use (no Child PIN means no glance, so no line for it; rev
  9's L4) (`launcher_ui.lock_front_reads`, §7.14; with Q11 (a), no switch, `front_reads` counts as true). A new
  input `front_reads` (the policy's key) beside `app_groups` on both sides. The feature `lock_front` is in use only
  while the reads are on, so its warn line "Data om appbruk er av" shows on the Lock Screen page at the switch
  (rendered by `device_pages.rs:1723-1728`, `page_warnings(.., "lock")`). The existing `glance` feature (anchor
  `notifications`) isn't reused: it carries `notification_access`'s line, and its in-use rule can't follow the switch;
- **the server**: `setup_status.rs:255-266` `When::AppGroups` -> `When::GroupsOrFrontReads`, the feature next to
  `setup_status.rs:545-549`, its in-use rule next to `:1385-1393`;
- **the launcher**: `setup/SetupSteps.kt:100` `StepWhen.APP_GROUPS` -> `StepWhen.GROUPS_OR_FRONT_READS`, the features as
  the contract; `SetupInputs.appGroups` (`SetupSteps.kt:247`, filled at `SetupReadings.kt:177`) stays - the new When reads
  it - and `frontReads` joins it;
- **dropped**: `When::AppGroups` (`setup_status.rs:657`, `:1433`) and `StepWhen.APP_GROUPS` (`SetupSteps.kt:18`, `:283`),
  replaced by the new When;
- tests: `SetupStepsTest`, the server's setup test (the case from the `setup` report, `REPORT_READINGS`' clean), the
  feature on the Lock page while the reads are on and gone while off.

The step's row is the undone step's one orange line on the phone's page; the (i) holds `why` and `how`
(`server/templates/device_setup.html:95`). Copy (only `why` changes; it exists: `server/src/i18n/nb.json:4966`,
`en.json:4966`, used at `setup_status.rs:1124`):

| Key | nb | en |
|---|---|---|
| `setup.step.usage_access` (the line, unchanged) | Data om appbruk | App usage data |
| `setup.why.usage_access` (the (i), changed from "Appgruppenes apper er stengt til den er på." / "The groups' apps are closed until it is on.") | Låseskjermen og appgruppene trenger den. | The lock screen and the app groups need it. |
| `setup.how.usage_access` (the (i), unchanged) | Slå på Vibb One. Grå bryter: trykk på den, OK, så Appinfo › ⋮ › Tillat begrensede innstillinger. | Turn on Vibb One. Greyed switch: tap it, OK, then App info › ⋮ › Allow restricted settings. |
| `setup.warn.usage_access` (the warn line, unchanged; now on the Lock Screen page too, while the reads are on) | Data om appbruk er av | App usage data is off |

Nothing on the kid's phone.

### 7.11 What changes in code (for the build)

- New pure `lock/FrontRead.kt` (the fold, the fences, the quiet time) and `lock/GlanceStart.kt`
  (`glanceStartAllowed`, the emergency set); `server/AppEnforcer.kt` gains `emergencySosHandlers` (every system
  handler, `emergencySosPackage` unchanged for lock task). `RefrontInputs` gains `front` (default `NO_ACCESS`, so every
  test of today holds); with `front != NO_ACCESS`, `androidLossStep` takes §7.1 and skips rows 7, 11's budgets, 12 and
  15's 700 ms.
- `PinLockRuntime`: the read executor (one in flight, coalesced) started at the glance's pause/stop, its focus changes,
  a guard's end, after the screen-off's lock-up (the follow-up read with Android open, and the step aside while dark) and
  at the screen-on, and by the poll (200 ms); the lock-up's own decision from the fold in memory, on main, no binder;
  `isInManagedCall` every 2 s during a call's guard; the confirm after every `show`; the loop bound and ceiling with the access on; each start site of §7.5's
  table asks `glanceStartAllowed`; a `TelephonyCallback.CallStateListener` (as `PlacedCallWatch.kt:114-135`) whose IDLE
  ends the `system_call` guard; `narrowForSos` and `LockTaskChrome.sosYield` deleted (row 8).
- `PinLockActivity`: `onWindowFocusChanged` and `onTopResumedActivityChanged(false)` hand their edges to the runtime.
- `setup/SetupReadings.kt`: `usage_access` in `ownReadings`; `SetupSteps.kt` per §7.10.
- `ui/HomeActivity.kt`: `onPause` (`:579`) and `onStop` (`:699`) start the kept-front reads with Android open, `onResume`
  (`:513`) clears them; `PinLockRuntime.keptFront` (main-thread field) is what the lock-up reads.
- Rev 9's test rows: `FrontReadTest` - the closed rule's table row by row: the lock-up from Home, the wake, then a
  blocked start -> `NOTHING` (rev 9's H1); a cover finished in the dark, then an alarm's RESUMED or a blocked start at
  the wake (M1); resume-while-pausing (rev 8's M2); a hop and a trampoline against the quiet time; the wake bound; an
  unpaired screen event; a new process; the Android-open read cut at `SCREEN_NON_INTERACTIVE`. `GlanceStartTest` - the
  lock-up with a kept front in the emergency set (skip), a kept front unknown after 10 s (start, then the step aside),
  Android open with the follow-up read unsettled.
- VoIP (risk 8): `showVoipCall`'s reopen (`PinLockRuntime.kt:515-525`) at most once per call per screen-on while
  Android is locked; if the next settled read says `NOTHING`, no more reopens while LOCKED - the glance stays, the call
  goes on, its screen comes after the unlock.
- The comment at `RefrontPolicy.kt:589-592` ("usage events need a permission a device owner can't grant itself") is
  corrected.
- Q11 (b), if chosen: the off switch (§7.14).
- Logs: `AndroidLock: front: <class>` (the package for covers and the emergency set), `front: unsettled (<n> reads)`,
  `focus: lost/back (<cover or none>)`, `poll: <n> reads, <s> s`, `confirm: no resume, again`, `loop bound` /
  `ceiling reached`. Events are held for one check, never stored or sent (139 D11).
- Tests: `FrontReadTest` from §6's recorded event lists (14 and 16): each class; each fence; 16's PAUSED at STOPPING;
  the hop (`EmergencyDialerActivity` -> `DialPadActivity` from §6.1) never `NOTHING`; the quiet time; the sleep's stops
  between the screen events never ending a cover; a wake with no RESUMED after it until the bound; a floating cover;
  the 60 s window across a long cover; the first read with no fence. `GlanceStartTest`: each start of §7.5 with a
  cover, nothing, ours, unsettled, Android open with each part of the emergency set, the follow-up read late (the step aside), a cover up for more than 60 s; the lock-up first on main.
  `RefrontPolicyTest`, `PowerGlanceTest`: every row of today with `NO_ACCESS` unchanged; the exception's wait and its
  end by a late stamp; the loop bound and the ceiling; the confirm's retry; the guards' early end; the VoIP reopen once.
  `SetupStepsTest` and the server's setup test for §7.10.

### 7.12 Without usage access

Before the step is done (or if it is turned off), every rule runs as at b0b1bf49a - no new heuristic (the owner,
2026-11-29): rev 4's Q8 and rev 4's Q7 without the access fall away. A phone without the access keeps today's holes
(rev 4 §5's "Today" column, §13.2) until the parent does the step its orange line asks for. The off switch (Q11) runs
this same path with the access on.

### 7.13 Later, only if the glimpses bother on the Jelly: an accessibility service (the owner, 2026-11-29: not now)

A narrow service - window-state events only (`typeWindowStateChanged`, `canRetrieveWindowContent="false"`) - would push
"a window or activity came or went", the keyguard included, and could end the poll and K10's blind spot. Its costs:
Android shows its "full control of your device" warning for any accessibility service; the grant is an on-phone step a
device owner can't do for itself (another orange line); on a Vibb installed outside Play, restricted settings grey the
switch until "Allow restricted settings" [assumed for our QR install, as for usage access]; on 15+ Play Protect may
block it in some regions for apps from outside Play [assumed]. Its own design and the owner's yes first.

### 7.14 Release, and an off switch

The change ships as **its own launcher RC with nothing else in it** (the owner, 2026-11-29), tested alone. Android
won't install a lower versionCode, so a rollback is the next RC with it reverted - and that RC lands on the phone only in
the self-update's night window behind the update fence (`docs/notes/launcher/kiosk-escapes-and-updates.md`). Since the
no-access path is today's code, a **per-phone off switch** can run it with the access on, at the next policy sync
(seconds, by the SSE nudge) - Q11:
- policy: `launcher_ui.lock_front_reads` (bool, always sent) from a `device_policy` column with a migration. **Two
  defaults**: the column `DEFAULT 1` (on for every phone, new and old); the launcher's DTO reads a missing key as
  `false` (today's path - the safe one for a launcher talking to an older server; the server ships first anyway). The
  API change in one commit with `policy_json_keys_snapshot` (`server/src/tests/device_api.rs:315`) and
  `PolicyResponseCompatTest` (as `lock_weather`, `PolicyResponseCompatTest.kt:624-631`);
- **removing it later**: since a missing key means off, dropping the key from the server would turn the reads off on
  every phone. So removal is two steps: first a launcher RC that ignores the key (reads on), then the server drops it -
  each an API change of its own;
- the PWA: one switch on the phone's Lock Screen page (`server/src/handlers/lock_glance.rs`) - nb "Appbruk på
  låseskjermen" (På / Av), en "Usage data on the lock screen" (On / Off); its (i): nb "Av: låseskjermen virker som før.",
  en "Off: the lock screen works as before." Off is a choice, not a warning. A change writes a security line, as
  `lock_weather_changed` does (`server/src/handlers/weather_page.rs:130-146`: `lock_front_reads_changed`, detail on/off),
  and the save returns its own fragment, as `saved(.., "weather-lock")` (`weather_page.rs:148`) - no jump (the save
  stays where it is);
- the launcher: `front = NO_ACCESS` while the key is `false`;
- the setup step follows it (§7.10): with the reads Off and no app groups the step doesn't apply - no orange line for
  the parent's own choice.

### 7.15 The build's code QA (2026-11-29, `docs/review/2026-11-29-144-code-qa.md`): what it sharpened

- **Pairing** (M3): an on event waits for our `ACTION_SCREEN_ON` as an off event waits for its broadcast (up to 2 s);
  a dark paired only by assumption (an off from before our receiver) closes at an unpaired on (L5).
- **A loss** (M1) is reached only by a glance PAUSED newer than the glance's own newest RESUMED; the loss and the wake
  are fields each read takes as it starts.
- **A wake read** (L1) reaches the paired `SCREEN_INTERACTIVE`, then the first RESUMED after it or the wake bound.
- **The LOCKED lock-up** (M2) reads the fold in memory only if the last read is at most 0.4 s old (else unsettled: no
  start); a fold stopped at this screen-off's own off event is read as it stands, at that event.
- **A refused start with Android open** (H1, M4) locks Android instead - `RemoteLock` and `ProcessStart` - only when
  the read is unsettled, never over a screen of the emergency set.
- **A dark start right after this screen-off's lock-up** put the glance on top (H2: the notice wake, VoIP's card and
  wake, `CallsEnded`/`VoipEnded`) takes no read - the dark's events name the app the kid left; the notice wake's hourly
  budget is charged only by a wake that went.
- **The guards** (L2) the start sites' own gates may lack (a ringing alarm, the emergency flow) are the input's; a read
  short only of its one quiet read is taken again after 50 ms (L3); without usage access a read is `NO_ACCESS` (L6).

### 7.16 The gate's fixes (§6cr: B-1, A-1, A-2)

- **B-1**: `ProcessStart` reads the cached policy's switch and usage access on main right before its dispatch (a sync's
  switch is never overwritten), so a restarted process with Android open never takes today's path over the emergency
  dialer while the switch is cached On.
- **A-1**: the LOCKED lock-up reads a fold stopped at this screen-off's own off event as it stands whatever the read's
  age (the events are stored in order; the off event is in). When it still skips (in doubt, or a cover), it reads again
  in the dark every 200 ms, up to 5 s after our screen-off: `NOTHING` - the paired off, a cover's lit stop and its quiet
  time - starts the glance in the dark as today's lock-up would; a cover not stopped while lit (16's SOS hold screen,
  the dialer, 14's countdown, which survives the dark) is left to the wake's read.
- **A-2**: the wake bound also ends an `N` that resumed inside the dark and was PAUSED and STOPPED in that same dark (WM
  resuming the task under the glance's step aside): a screen that turned the screen on isn't put to sleep in its own
  dark (rev 10's H1 stays: resumed, or only paused, until the wake it is a cover), and in the dark the bound never
  reaches it (its RESUMED is after the last wake).
- **The fixes' QA** (M1): while dark the wake bound is the last wake's, so rev 10's H1 test runs against the dark that
  wake ended (`atDark.darkAt`), not the one open now - a cover that turned the screen on in the last dark and is up at
  this screen-off stays a cover in the dark, and A-1's read never starts the glance over it. (L1) a source-order test
  pins B-1's read before `ProcessStart`'s dispatch.

## 8. What remains (rev 8, usage access on)

| # | What | Kind, how long | How often | Why it stays |
|---|---|---|---|---|
| R1 | The screen-off fade from an unlocked app (K16) | A, ~0.3-0.4 s | every screen-off from an app | no app hears the press first (59d §6b) |
| R2 | Every re-front after a start that can't show (K1) | A: ~0.2-0.3 s for `BlockedAppActivity` (its RESUMED and one more read) [meas]; ~1-1.3 s for another app's ordinary activity (its sleep stop, the quiet time, a poll) [estimate] | each blocked start - on the Jelly each plug change in the dark | the keyguard un-occludes the moment such a screen comes up |
| R3 | The exception (§7.7) | A, up to ~3.25 s (3.75 s from the real wake) | rare: a blocked start or a cover leaving in the first 3 s after a press, no plug change | the SOS gesture may still be under way |
| R4 | A cover leaves into the keyguard (K4), or a start of ours was skipped and the cover goes (K8) | A, ~0.9-1.4 s (its stop, the quiet time, the poll, the re-front) [estimate] | rare: a task that can't show between (C26: seen on 14) | no callback exists (§5.2) |
| R5 | A cover that left in the dark (K6) | A, up to `WAKE_SETTLE_MS` ~1 s at that wake [meas: E10, the wake's RESUMED 1-42 ms]; up to ~3 s after a cover from before the dark, or with a press's wake (the exception) | 16's SOS closes ~20 s after its start; a call ending with the screen off | a wake's read waits for a RESUMED after `SCREEN_INTERACTIVE` |
| R6 | Events late (K18) | A, as long as the lag | not seen idle; 17 s under a mass unsuspend (139) | unsure leaves it |
| R7 | Our start dropped (K7) | A, ~1.3 s per lost start, three at most | not seen | the confirm finds it |
| R8 | The loop bound or the ceiling (K17) | A, until the screen goes off | a cover back faster than every 2 s three times, or six re-fronts in one screen-on | a bound against a loop |
| R9 | Our process dying (K9) | A, until the restart [assumed ~1 s], and until its first read settles | rare; the crash guard | nothing of ours runs; doubt starts nothing |
| R10 | **A B that stays**: an SOS whose start falls inside the storage lag before a re-front, on a tagged screen-on or after the window (rev 4's R7) | **B**, lost on Google's SOS; Vibb can't undo it (rev 4 §6.5) | rare: the gesture's last press less than one lag (~0.1 s idle) before a blocked start's re-front on a plug-change wake | the read can't hold an event not yet stored |
| R11 | **SystemUI restarting (K10)** | A, until the glance's next loss and resume or the next screen cycle [aosp read] | rare: seen in the 16 image's SystemUI crash loop | its keyguard is a window over a still-resumed glance; the focus loss may show it (E2), rev 6 only logs it |
| R12 | **A translucent or stuck `showWhenLocked` screen of an allowed app** over the keyguard | as long as it stays: unbounded - the glance under a translucent one, Android's lock under a stuck one with nothing drawn | an app's bug | the owner's rule leaves allowed apps' own screens alone (2026-11-29); the parent can block the app |
| R13 | A call screen gone mid-call (Telecom's, or ours if it can't come back) | A for the rest of the call, as today | rare | a call is a guard for the whole call (§7.4) |
| R14 | A window over the glance (K13; Unihertz's `ChargingDialog` if a window, J2) | neither: the glance under it | the pad, the power menu, plug-ins on the Jelly | windows aren't activities; focus only tells that one came |
| R15 | 15 and 17 not measured | - | - | no image here; the AOSP paths read the same on 14 and 16 |
| R16 | A cover found only after the lock-up with Android open (the step aside), or a start with Android open whose read can't settle | **A - or B for Google's SOS opened from the power menu over another app** (no pause of Home, so the kept front is stale; covered in the dark it closes itself, and a step aside can't bring it back - E19, §6.6: it closes itself at any screen-off, covered or not; the power menu itself not producible here; Q12): the phone locks without the glance; at the wake Android's lock until the wake's read; a double press shows a frame or two of the glance over the cover before it steps aside; after a step aside `lockOnTop` is false, and when the cover later closes into Home behind the keyguard that is K4 - ~2.5 s of Android's lock with the 2 s quiet time [estimate] | rare: an alert or the power menu's SOS over another app; a lag at a screen-off; a new process | doubt never starts the glance; no callback of ours sees those covers |
| R17 | A surviving cover whose RESUMED after a wake is stored more than 3 s late | **B**: the glance over it (Google's SOS hold screen lost) | not seen: wake-time reads 6-97 ms; only a lag like 139's mass unsuspend (17 s) | a cover that doesn't come back must end somewhere (§7.2, rev 8's M3); E10 measures the wake's lag |

**Without the access, or with the off switch**: today's holes, unchanged (§7.12).

### 8.1 The inventory's open risks, answered

| Risk | Answer |
|---|---|
| (1) the glance when our ask's pad shows; Back from the pad's emergency dialer | the ask and its settle stay ours (row 14); the focus edges trigger reads (§7.3); Back: WM resumed the glance (2 of 2, rev 4 §6.1), else the dialer's STOPPED ends the cancelled ask and the rule runs. Rows E6, E15 |
| (2) SystemUI restart | K10 / R11; row E2 (does the glance lose focus?) |
| (3) the assistant | an activity -> a cover, left alone; a window -> focus only (K13). Rows E3, E15 |
| (4) a dream while charging | a cover; its end is K3/K4; row E4 |
| (5) an allowed app's own screen over the lock | left alone (the owner) - R12 for a stuck one |
| (6) a start that isn't `showWhenLocked` behind the keyguard always pauses and stops itself? | yes by AOSP (the sleep token); measured for `BlockedAppActivity`; row E5 for an ordinary app |
| (7) the starts not in rev 4 | §7.5: one input, ten paths; with Android open each asks its own read (H3) |
| (8) the VoIP call screen bounce | §7.11: the reopen once; the loop bound behind it. Row E8 |
| (9) a press-SOS from the dark tagged by a plug change (C5) | the read names the SOS (38-84 ms after the pause [meas]): a cover, left alone. R10 is what stays |
| (10) Android 15 and 17 | R15; per claim in §9 |
| (11) the first reads after a boot | unsettled leaves it (R6); a new process's first read has no fence until one comes (§7.2) |

### 8.2 Rows to settle the rest

Emulator, Android 14 (`compat34`) and 16 (`jelly36`) only (17 isn't runnable here), the build's debug APK, usage access
on unless the row says otherwise, the battery above 20 % (`adb emu power capacity 80`), one emulator at a time. A
`showWhenLocked` probe cover (as rev 4's, `50ee2b259`) that can hop to a second activity in a cold process of its own is
part of the gate build, removed after:

| Row | What | Pass |
|---|---|---|
| E1 | C26 again: a blocked start, then the SOS ~0.7-1 s later, to the SOS's end (14; on 16 too) | the glance back after the SOS's STOPPED and the quiet time; `front: nothing` |
| E2 | SystemUI restart with the glance in front: `adb shell kill -9 <SystemUI's pid>`; `dumpsys window \| grep -E "mKeyguardOccluded\|mCurrentFocus"` every second, the glance's lifecycle and focus lines; then a screen cycle | how long SystemUI's keyguard shows; whether the screen cycle ends it; whether the glance logs `focus: lost (none)` |
| E3 | the assistant: `adb shell input keyevent 219`, `am start -a android.intent.action.VOICE_COMMAND` | no start, or a cover left alone, or a window with focus edges only - never a loop |
| E4 | a dream: `settings put secure screensaver_enabled 1`, `screensaver_activate_on_sleep 1`, AC power, the screen timeout | does it start under the kiosk; its events; the poll's rate; a tap ends it into the glance |
| E5 | an allowed app's ordinary activity over the glance (`am start -n` of the clock's main screen) | RESUMED, PAUSED, STOPPED; the glance back at its STOPPED |
| E6 | the pad: swipe up, wait, the pad's Emergency button, Back | the glance's lifecycle and focus at the ask; never re-fronted over the pad |
| E7 | a call's end: rev 4 §6.5's emergency-callback trick (an incoming call after the Nødsamtale), hang up; the system dialer's emergency call's End call | the `TelephonyCallback` IDLE line, a read; the glance back by WM or the rule; nothing over a call screen |
| E8 | the VoIP reopen with a probe whose call screen isn't `showWhenLocked` | one reopen, then the glance stays |
| E9 | the exception: an untagged blocked start 1 s after a press; a press-SOS at the slowest pace with a blocked start at press 1 | A ≤ ~3.25 s then the glance; the SOS left alone |
| E10 | **the wake's fence** (H1): the probe cover, the timer's ringing screen and Google's SOS hold screen (16) in front at a screen-off - by a power press, and by a plug-in's wake - then a wake ~5 s and ~25 s later; and **the SOS gesture from a dark phone** (14 and 16): the SOS's RESUMED against the paired `SCREEN_INTERACTIVE` (rev 10's H1) | the lock-up skipped; the order of `SCREEN_NON_INTERACTIVE`/`SCREEN_INTERACTIVE` against the sleep's and the wake's activity events; the time from the wake to the cover's RESUMED (sets `WAKE_SETTLE_MS`); never the glance over a cover that survived; the glance when it didn't |
| E11 | our process killed with the glance in front (`kill -9` of the pid), 14 and 16 | how long until the glance is back; which events the dead glance leaves (PAUSED? STOPPED? on 16 too) - the fence holds on both |
| E12 | usage access off (`appops set ... GET_USAGE_STATS ignore`), and the off switch with the access on: §6cl's rows 1o-a..f | today's results, unchanged |
| E13 | **A cover up at a screen-off while LOCKED**: the SOS gesture from unlocked (press 1 locks), then a power press while the SOS (14's countdown, 16's hold screen) is up | the lock-up decided from the fold, skipped; the poll from the second fence brings the glance when it ends |
| E14 | **Android open + the emergency dialer or the probe cover** (H2, H3): unlocked, the dialer from Home, a power press - after 10 s and after 2 min with the cover up; a rule boundary and a remote lock while it is up | the follow-up read finds it (the old `SCREEN_INTERACTIVE` fence), the glance steps aside while dark; at the wake the dialer, not the glance; no time-rule screen over it; the glance after it closes |
| E15 | **the focus edges**: the pad, the assistant, a crash dialog, the power menu where it can be opened (`input keyevent --longpress 26` wasn't one, rev 4 §3 C16) | what `onWindowFocusChanged` and `onTopResumedActivityChanged` say for each on 14 and 16, in the log |
| E16 | **a cover finishing into another cover** (H2, rev 10): the probe cover over the stopped glance hopping to its second activity in a cold process while the poll runs - pausing first, finishing first (a trampoline), and a new instance of its own class; a floating probe over a cover, closed; a cover closed back to the glance; 16's `EmergencyDialerActivity` -> `DialPadActivity`; Google's and AOSP's SOS to their call screens; the timer's Stop to the clock's main screen | the order of PAUSED, the next RESUMED and STOPPED; the gaps against the 0.4 s and 2 s quiet times; the poll never re-fronts in a gap |
| E17 | **the lock-up's order** (rev 7's M6): a quick double press from an unlocked app, and from the dialer opened from Home | the lock-up still first on main (`Lock-up at screen-off` before any other screen-off line); with the dialer, the glance steps aside on the read's verdict, lit or dark |
| E18 | **the power menu's Emergency** (rev 8's M1; `GLOBAL_ACTIONS` on): unlocked on Home, a long press where it can be produced (on the Jelly by hand), Emergency, then a power press during 16's 20 s hold | Home's pause -> the kept front names the SOS; the lock-up skipped; at the wake the hold screen, not the glance |
| E19 | **a cover covered in the dark** (rev 8's M1): the emergency dialer, the probe cover and **Google's SOS hold screen opened from the power menu over an allowed app** (16), the glance started over each while dark, then `moveTaskToBack` | does each survive and come back at the wake - Google's SOS decides Q12 |
| E21 | **a blocked start over a running cover** (rev 9's closed rule): a plug-in while the probe cover, and 16's SOS hold screen, are in front | the blocked start's RESUMED, the cover's lit STOPPED, the glance after it; does the cover survive under the blocked start |
| E20 | **resume-while-pausing** (rev 8's M2): the probe cover with `resumeWhilePausing` over the glance | its RESUMED before the glance's PAUSED; read as a cover, never re-fronted |

On the Jelly (Android 16, release build, the owner's OK for each): **J1-J3** (rev 4 §6.4, kept); **J4** a plug-in and an
unplug in the dark - the glance back in ~0.2-0.3 s as today (`BlockedAppActivity`'s RESUMED and one more read), no SOS
line; **J5** a call from Telefon 2, answered and hung up with the phone
locked - with calls managed (our call screen) and **unmanaged** (the system dialer, the `TelephonyCallback` path), and a call
on a second SIM if the phone has one (the 2 s re-check) - the glance back (the owner's example), `dumpsys usagestats`
around it; **J6** the usage-access switch after a self-update
(the restricted-settings path, `139-app-groups.md:746-749`); **J7** a long call held to the ear - the poll quiet during
the call's guard, a read at its end; **J8** the off switch flipped from the PWA mid-test - today's path within a sync.

## 9. Android 14-17

| | 14 | 15 | 16 | 17 |
|---|---|---|---|---|
| `queryEvents(long,long)`, RESUMED/PAUSED/STOPPED, `getClassName` | API 21/29 [sdk] | same | same | same [sdk 37] |
| The reporting path (§12) | read [aosp14]; hop 2 on `BackgroundThread` | not read [assumed: between 14 and 16] | read [aosp16]; hop 2 on a dedicated thread or `BackgroundThread` by flag; PAUSED also at STOPPING | not read [assumed] |
| Measured (§6) | `compat34` | none | `jelly36` | none (not run here) |
| The usage switch | not restricted | may be greyed by restricted settings for a Vibb that updated itself; the Jelly check is owed (`139-app-groups.md:746-749`; on-phone path 139 §5.3) | same | same [assumed] |
| Unverified on 15 and 17 [assumed] | - | the reporting path and PAUSED at STOPPING (§12), `BlockedAppActivity`'s class name, `safetyhub` as the SOS and dialer, the restricted-settings guard, `CellBroadcastAlertDialog`'s flags | 16's handler-thread flag (§12 item 3) is the build's | as 15 |
| A covered AOSP SOS still calls | source + gate | [assumed] | AOSP source same; Google's `safetyhub`: lost [gate] | [assumed] |
| `canUseFullScreenIntent` (Q7's bound) | API 34 | same | same | same |
| `CellBroadcastAlertDialog` `FLAG_SHOW_WHEN_LOCKED` | read (`android14-release`) | [assumed] | [assumed]; the module updates through mainline | [assumed] |

Every API used is public at or under minSdk 34; no version gate. The 35+ `UsageEventsQuery` is not needed.

Rev 5's to 7's claims, per version:

| | 14 | 15 | 16 | 17 |
|---|---|---|---|---|
| The keyguard's sleep token while un-occluded (bare keyguard = nothing resumed) | read [aosp14 `KeyguardController.java:538-545`] + [meas] | [assumed] | read [aosp16 `:579-586`] + [meas] | [assumed] |
| Background-start exemptions: device owner, home app | read [aosp14 `BackgroundActivityStartController.java:340-346`, `:220-223`] | [assumed] | read [aosp16 `:1125-1127`, `:1104`] | [assumed]; the docs list no change for direct starts [docs] |
| A dream occludes the keyguard | read [aosp14 `KeyguardController.java:676-678`] | [assumed] | [assumed] | [assumed] |
| `SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE` is `signature\|role` | read [aosp14 manifest `:4983-4984`] | [assumed] | [assumed] (the listener's docs unchanged [docs]) | [assumed] |
| A SystemUI restart leaves its keyguard over a resumed glance | AOSP `main` read (2026-11-17, `lock-and-glance.md`) | [assumed] | seen on the emulator's crash loop | [assumed] |
| `SCREEN_INTERACTIVE`/`SCREEN_NON_INTERACTIVE` usage events: written for every reader, at the start of the wakefulness change (`ActivityManagerService.onWakefulnessChanged`), a dream's too | API 28 [sdk]; read [aosp14 `:7051-7066`]; order against activity events [assumed] (E10) | [assumed] | read [aosp16 `:7469-7484`]; order [assumed] (E10) | [sdk 37]; order [assumed] |
| `TelephonyCallback.CallStateListener` | API 31 [sdk]; used today (`PlacedCallWatch.kt`) | same | same | same [sdk 37] |
| The glance's focus and top-resumed edges for windows | [assumed] (E15) | [assumed] | [assumed] (E15) | [assumed] |

Every API rev 7 uses is public at minSdk 34 (`queryEvents`, `getClassName`, `isInteractive`, `isKeyguardLocked`,
`TelephonyCallback`, `onWindowFocusChanged`, `onTopResumedActivityChanged`); no version gate.

## 10. Cost

- **Launcher**: `lock/FrontRead.kt` (~200 lines, pure: the fold, four fences, the quiet time) + `FrontReadTest` (~280,
  from §6's event lists); `lock/GlanceStart.kt` (~60) + `GlanceStartTest` (~140); `emergencySosHandlers` (~15); in
  `RefrontPolicy` the with-access branch, the guards' early end and the loop bound with its ceiling (~90); in
  `PinLockRuntime` the read executor, the 200 ms poll, the lock-up's follow-up read and the step aside, the wake's
  fence, the confirm, the focus edges, the `TelephonyCallback` and the 2 s call re-check (~220) and the start sites (~50); the VoIP reopen once (~20); `narrowForSos`
  and `LockTaskChrome.sosYield` deleted (~-40); test rows in `RefrontPolicyTest`, `PowerGlanceTest`, `LockUpPlanTest`
  (~180). The no-access path stays as today's code behind `front == NO_ACCESS`.
- **The step (§7.10)**: `usage_access` in the launcher's `setup` report and in the server's `REPORT_READINGS`, the
  contract row, features row, report example and cases (the new `front_reads` input in each), `When::GroupsOrFrontReads`
  and `StepWhen.GROUPS_OR_FRONT_READS` replacing both `AppGroups` variants, the `lock_front` feature, the changed `why` (nb, en), `SetupStepsTest` and the server's setup test - one commit
  across server, launcher and contract (~70 lines).
- **Q11's off switch, if chosen**: a migration and the `device_policy` column (`DEFAULT 1`), the model and the policy
  field, the PWA switch with its nb/en copy, its security line and its own fragment, `policy_json_keys_snapshot`, the
  launcher's DTO field (missing -> off) and `PolicyResponseCompatTest`, the gate's row - one API commit across server and
  launcher (~140 lines); the server ships first, as always; its removal later takes two more (§7.14).
- **With Android open**: a read every 200 ms after Home or another screen of ours pauses, until it settles (usually
  one or two reads) - not a poll.
- **On the phone**: the poll at ~200 ms only while the glance is out of front with the screen on and Android locked,
  not during a call - ~0.5 % of one core then, no wake lock (§7.6); the lock-up's timing unchanged (its follow-up read
  runs after it, on the executor).
- **The parent**: one more required step on every phone (an orange line until done; on 15+ possibly the
  restricted-settings detour).
- **Release**: its own launcher RC (§7.14); one gate on 14 and 16 (§8.2's E rows, §6's rows as pass/fail with the
  access on and off), then the Jelly rows (J1-J8).

## 11. Owner questions

Answered:
- **Q1** usage access required on every phone - (b), the owner 2026-11-29 (§7.10).
- **Q2** yes, **Q4** yes, **Q5** yes (2026-11-28, kept): Q2's one re-front after a yield is now the poll's rule; Q4's J3
  only with a cancel or hold before any call, the owner holding the phone; Q5 no tightening without the access.
- **Q3** an unsettled read leaves it - the owner's rule (§7.2).
- **Q6** the wait in the SOS window after a power-button wake - kept as the one exception (2026-11-29; §7.7).
- **Q7** another app's ringing alarm - with the access the owner's rule (left alone; the lock-up with Android open skips
  it, §7.5); without the access it falls away.
- **Q8** falls away (without the access, today's behaviour).
- **Q9** the poll's pace - about every 200 ms (the owner, 2026-11-29; §7.6).
- No accessibility service now (the owner, 2026-11-29; §7.13 for later); the glance's own focus signal is used (§7.3).

Open - each a real choice, with the recommendation and its concrete cost:
- **Q10 - one loop bound with a per-screen-on ceiling, instead of the per-plug budgets** (§7.8): three quick re-fronts
  in a row (the glance held under 2 s), then Android's lock until the glance holds by itself; and at most six re-fronts
  in one screen-on.
  - Cost: a cover (or a flapping cable) back faster than every 2 s shows Android's lock after the third time until the
    screen goes off; one back every few seconds shows six flashes of Android's lock, then Android's lock until the
    screen goes off. Rev 4's budgets allowed up to 3 per plug change and 4 changes plus 2 (up to 14) - the owner's three
    plug-ins in 10 s (rc.6) fit both. A dream on a charger is one long screen-on: the ceiling starts again after the
    glance has held 5 min (§7.8), else six early returns would leave Android's lock for hours. Gain: one rule with the
    access, the confirm's retries in it.
  - Recommended: **yes** (ceiling 6).
- **Q11 - a per-phone off switch from the server** (§7.14): the Lock Screen page's "Appbruk på låseskjermen" (På/Av),
  which runs today's path with the access on.
  - **(a) No switch**: a rollback is the next launcher RC with the change reverted - it reaches the phone only in the
    night's self-update window, so a bad day stays bad until the next morning; or the parent turns usage access off on
    the phone (which also closes the app groups' apps, design 139, and shows the step's orange line).
  - **(b) The switch**: off reaches the phone at the next sync (seconds); per phone, so Telefon 1 can test while
    Telefon 2 keeps today's. Cost: one API change across server and launcher with its pinned shape (~140 lines, a
    migration), one more line on the Lock Screen page, and - since a missing key means off - a removal in two steps
    later (a launcher RC that ignores the key, then the server drops it), or keeping it as the face's choice.
  - Recommended: **(b)**, on by default (the column); removed in its two steps after the owner's yes on the Jelly.
- **Q12 (conditional - ask only if E19 shows Google's SOS is lost when covered in the dark)**: Google's SOS opened from
  the power menu over an allowed app is seen by no callback of ours, so the screen-off's lock-up covers it (R16).
  - **(a)** accept it: a power press during the 20 s hold, while unlocked in an app, with the power menu's SOS.
  - **(b)** a slow read while unlocked with the screen on and an app (not Home) in front - every 1 s, so the lock-up's
    kept front is never more than ~1 s old. Cost: ~0.1 % of one core whenever the kid uses an app, a read of usage data
    while unlocked (it is read today only for the app groups), and a hole of up to ~1 s.
  - Recommendation then: **(b)** if E19 shows the loss, since it is a lost SOS; nothing to ask if E19 shows it survives.
  - **E19's result (2026-11-29, §6.6)**: on 16 Google's SOS hold screen ends itself when it stops at a screen-off,
    covered or not (5 of 5), and the power menu couldn't be opened on the emulator. So it is lost, but (b) can't keep
    it: the screen-off alone ends it. Not redesigned here; for the owner.

## 12. The AOSP path of a usage event (rev 2's §2.1, kept)

1. WM sets an activity's state. `ActivityRecord.setState` reports RESUMED, PAUSED and STOPPED at the server-side state
   change [aosp14 `services/core/java/com/android/server/wm/ActivityRecord.java:5788-5822`; aosp16 `:5661-5698`]. On
   16 a RESUMED-to-STOPPING step also reports a PAUSED (`:5679-5685`). RESUMED is set when WM resumes the activity,
   which is before that app's own `onResume` runs. The glance's PAUSED is reported after our `onPause` returns.
2. `ActivityTaskManagerService.updateActivityUsageStats` posts this to ATMS's handler `mH` [aosp14
   `ActivityTaskManagerService.java:4985-5001`; aosp16 `:5402-5417`].
3. On that handler, `UsageStatsService.LocalService.reportEvent` builds the event with the stamp
   `SystemClock.elapsedRealtime()`, the package, the class and the task root [aosp14
   `services/usage/java/com/android/server/usage/UsageStatsService.java:2936-2947`; aosp16 `:3238`].
   `reportEventOrAddToQueue` then posts `MSG_REPORT_EVENT` to the event handler [aosp14 `:965-968`; aosp16
   `:1074-1076`]. That handler runs on `BackgroundThread` on 14 (`:300`). On 16 it runs on a dedicated
   `UsageStatsHandlerThread` when the `useDedicatedHandlerThread` flag is on, else `BackgroundThread` [aosp16 `:157-159`,
   `:367`, `:511-515`]. Which one a given build uses is the build's flag [assumed]; the latencies in §6 are alike on both images.
4. There `UserUsageStatsService.reportEvent` adds the event to the in-memory daily stats. `queryEvents` reads them
   (`mCurrentStats`) under `UsageStatsService.mLock` [aosp14 `UsageStatsService.java:1406`;
   `UserUsageStatsService.java:460-480`, `:538-560`]. It reads from disk only for the part of the window before the
   in-memory day began (`UserUsageStatsService.java:484-489`), which is rare for a read of the last seconds but takes
   hundreds of ms. The disk flush every 20 min (`UsageStatsService.java:152-155`) matters only across a reboot.
5. **`UsageStatsManager.queryEvents` never returns `null`.** A `null` from the service (no access, or storage still
   locked: [aosp14 `UsageStatsService.java:1406-1412`; aosp16 `:1581`]) or a `RemoteException` becomes an empty
   `UsageEvents` [aosp14 `core/java/android/app/usage/UsageStatsManager.java:570-581`; aosp16 `:592-603`]. So an
   empty read never means "nothing in front". The access is read before and after the query on the IO thread, as
   `AppGroupUsage.kt:110-117` does. With the access on, an empty read is `UNSETTLED`. The case before the first unlock
   doesn't arise: `PinLockActivity` isn't `directBootAware` (`launcher/app/src/main/AndroidManifest.xml:214`).

**Order is kept.** Both hops are single handlers, so events are stored in the order they were reported. A read that
holds an event therefore holds every event reported before it. That is the fence §7.3 uses. It vouches only for what
was reported before the newest event in the read. An activity change after that (an SOS starting just after a
`BlockedAppActivity`) is invisible until it is stored.

**Latency** is the time those two hops take. The stamp is taken after hop 1, so hop 1's wait is not visible in it. On
14 design 139 saw up to 17 s at a "Pause all restrictions" start (139 §18, row 18), when hundreds of packages are
unsuspended. At a screen-on with a plug-in: §6 (6-97 ms after the glance's pause).

### 12.1 A covered SOS (rev 2's §5)

- **AOSP `com.android.emergency`, 14 and 16:** yes. If its screen is stopped before it is cancelled or done,
  `EmergencyActionFragment.onStop` starts `EmergencyActionForegroundService` with the time left ("continuing countdown
  in background"). That service puts up its notification and sets an exact alarm for the call broadcast [aosp14
  `EmergencyActionFragment.java:126-149`, `:186-194`; `EmergencyActionForegroundService.java:96-101`, `:194-199`].
  The 16 branch's fragment is the same (it differs by one import). The activity is `noHistory`, so a covered SOS
  screen is finished and only the service goes on counting. Gate: covered on 14, `Starting to call emergency number`
  came 7.5 s after the start [gate].
- **Google's `safetyhub` (the 16 image):** there is no countdown, only "Touch & hold for 3 seconds". Left alone it
  closes after 20 s with no call. Covered, the screen is hidden at once and its task is gone about 20 s later, so no
  call [gate]. On Google-SOS phones a covered SOS is a lost SOS. This is the case that needs certainty.
- **Unihertz (the Jelly Star, 16):** open. Row J3, with the owner's OK (Q4).
- **G4 - the gate agent's row:** a covered SOS's countdown and call, on 14 and 16. Done in §6cl with today's build
  (results above). With step 1's build and the access on, the same sequence must show `front: SOS (...)`, a `sos`
  yield with no re-front, and the SOS screen still reachable (on 16 the hold works and places the call; `system_call`
  follows).

## 13. Revisions

### 13.1 Revision 10 (the focused QA of rev 9's closed rule, 1f455d7a3: 1H 2M 4L, all taken)

| Finding | Where taken |
|---|---|
| H1 the wake bound could end an SOS that woke the screen (stored in the dark) at the moment §7.7's window ends | §7.2: the bound ends only an `N` resumed before the paired `SCREEN_NON_INTERACTIVE`; one resumed inside the dark ends only by a lit STOPPED; a case row; E10 adds the gesture from the dark |
| M1 an empty fold never settled (a new process with Android locked: every overnight update) | §7.2: a first read with Android locked reaches back to the last paired wake; a paired wake with no RESUMED within 3 s gives `NOTHING` even with no `N`; K9 |
| M2 a hop within one class ended the new screen | §7.2: a STOPPED ends `N` only after a PAUSED of its class newer than `N`'s RESUMED; a case row |
| L1 a screen event paired late | §7.2: an unpaired `SCREEN_NON_INTERACTIVE` younger than 2 s stops the fold |
| L2 the 2 s quiet-time trigger | §7.2: the ended `N` in the emergency set, as §7.6 |
| L3 the LOCKED lock-up and the quiet time | §7.2: an `N` ended within the quiet time is a cover there |
| L4 the 60 s gap, Home and the time-rule screen as ours, a new process's lag | §7.2 |
| E16 widened, K3's order | §7.2's case rows and assumed list; §8.2 E16 |

### 13.1a Revision 9 (the design QA of rev 8, b71c83ebb: 1H 2M 5L, all taken; the fold as one closed rule)

| Finding | Where taken |
|---|---|
| (the round's ask) the fold's rule patched five times | §7.2 replaced by one closed definition - the newest RESUMED (`BlockedAppActivity` aside) unless stopped while lit - with its event table, its front table, every K case and E row checked against it, and the [assumed] orderings it rests on (E10, E16, E4, E20; outcomes E19, E21) |
| H1 a phantom cover after every lock-up from Home or an app | the closed rule: the glance's RESUMED at the wake is newer than Home's; `FrontReadTest` case |
| M1 a cover finished in the dark, then a plug-in or another cover at the wake | the closed rule: a newer RESUMED replaces it, a blocked start is transparent and the wake bound ends it at 3 s |
| M2 R16 can be B (Google's SOS from the power menu over an app) | R16; E19 with Google's SOS; Q12, conditional on E19 |
| L1 the kept-front chain unbounded | §7.2, §7.5: 10 s, then unknown |
| L2 the Android-open read fell back to our late screen-off stamp | §7.2: the paired stream event only, else unsettled |
| L3 a reading path can't be a contract case | §7.10: a server unit test of `readings_of` |
| L4 the step with the reads on and no Android lock | §7.10: `app_groups \|\| (front_reads && android_lock)`, a case |
| L5 the kept front missing from rows and code; stale "Rev 6/7" headers | §7.5 row 1, §7.9 row 16, §7.11 (`HomeActivity` hooks, `keptFront`, test rows), §5.1's and §7.5's headers |

### 13.1b Revision 8 (the design QA of rev 7, 77757734d: 2H 4M 6L, all taken)

| Finding | Where taken |
|---|---|
| H1 the server would never read the new reading (`part.readings` is the integrations') | §7.10: `"usage_access"` in `REPORT_READINGS` (`setup_status.rs:697-706`), `time_state` overriding only when present, the contract's clean test; §10 |
| H2 the read after the lock-up sees the sleep's stops and finds nothing | §7.2: the Android-open read is fenced at the start's moment (the paired `SCREEN_NON_INTERACTIVE` or our screen-off), events after it ignored |
| M1 Google's SOS can be in front with Android open (the power menu's Emergency under `GLOBAL_ACTIONS`) | §7.5: a front kept in memory from Home's and our screens' pauses; the lock-up skips on it (a field read on main); the step aside only for what no callback sees; the ~30 ms wait rejected; E18, E19 |
| M2 resume-while-pausing read as nothing | §7.2: any RESUMED in the fold with no STOPPED is a cover; E20; `FrontReadTest` |
| M3 a cover that dies without its own STOPPED stays a cover for good | §7.2, K6: no RESUMED within 3 s of the wake -> nothing, the covers from before the wake dropped; why a surviving cover's RESUMED is in time; R17 |
| M4 the step's orange line for the parent's own Off | §7.10: `When::GroupsOrFrontReads`, the feature in use only while the reads are on, contract cases; §7.14 |
| L1 a LOCKED lock-up from a stale fold | §7.2, §7.5: unsettled -> no start |
| L2 the warn line renders in `device_pages.rs`; reuse `glance`? | §7.10: a feature `lock_front` (anchor `lock-front-reads`), why not `glance` |
| L3 windows end at now + slack | §7.2 "The window" |
| L4 `lockOnTop` after a step aside; the later close into Home | §7.5, R16 |
| L5 §0's "everywhere" | §0 names the Android-open lock-up as the exception |
| L6 "rev 6" left in §5 and §8; R16's place | §5, §7, §8 headings; R16 after R15 |

### 13.1c Revision 7 (the design QA of rev 6, 0fa3cb6a2: 2H 6M and the L list, all taken)

Rev 6's own text is in its commit (0fa3cb6a2). Rev 6's QA confirmed the screen events are written for every
`queryEvents` reader on 14 and 16, at the start of the wakefulness change; their order against activity events stays
[assumed] (E10).

| Finding | Where taken |
|---|---|
| H1 the step never shows on a phone without app groups (the server reads `usage_access` only from `time_state`, which the launcher sends only with groups) | §7.10: `usage_access` in the `setup` report's `ownReadings`; the contract's report example and a case from the `setup` report; `app_groups.json` unchanged |
| H2 a read with Android open loses a cover older than 60 s | §7.2: that read reaches back to the last `SCREEN_INTERACTIVE`, however old; the front is the newest RESUMED with no STOPPED; none or late -> `UNSETTLED` -> no start (§7.5); E14 with the cover up 2 min |
| M1 the wake bound turns a lag into "nothing" | §7.2: a cover from before the dark waits to 3 s after the wake, then a fresh read, tagged wakes too; K6, R5 |
| M2 a dream breaks the screen-event fences | §7.2: "dark" is our own broadcasts / `isInteractive()`; a screen event fences only paired with our broadcast; E4 records a dream's events |
| M3 the loss read was slower than K1 said | §7.2: `BlockedAppActivity` alone settles on its RESUMED and one more read, no quiet time, no wait for the glance's STOPPED; a floating cover is `COVER` on its RESUMED; K1, R2, J4 (~0.2-0.3 s, as today) |
| M4 unsettled outcomes contradicted; a killed glance may leave no PAUSED | §7.5: one rule - doubt never starts the glance (LOCKED: the poll; Android open: the relock, the wake's read); the glance's STOPPED fences on every version; K9, R9, E11 |
| M5 a call's end can be missed (`TelephonyCallback` on the default SIM only) | §7.4, K5: `isInManagedCall` every 2 s during the guard; J5 with a second SIM |
| M6 the dark read broke the lock-up's order | §7.5: the lock-up stays synchronous and first; LOCKED decides from the fold in memory; Android open starts as today and steps aside while dark on the follow-up read's verdict (lit after a double press: at once); E17 |
| L the off switch's (i), security line, fragment, defaults, removal | §7.14: "Av: låseskjermen virker som før."; `lock_front_reads_changed`; its own fragment; `DEFAULT 1` and missing -> off; removal in two steps; §10, Q11 |
| L case `:102`'s count, row and name; `SetupInputs.appGroups`; a feature for the Lock page | §7.10 |
| L the cold-hop claim | §7.2, §7.6: a trampoline may stop first; the guards hold for calls, alarms and VoIP; a 2 s quiet time after an emergency-set cover; E16 |
| L §9's table render, "rev 5's and 6's" | §9, §4 |
| L usage stamps are wall time | §7.2 "Time" |
| L `onTopResumedActivityChanged(true)` is a no-op; system windows don't take top-resumed | §7.3, K13, §7.11 |
| L Q10: a dream's screen-on lasts hours | §7.8: the ceiling starts again after 5 min held; Q10 |

### 13.1d Revision 6 (the design QA of rev 5, f7430c149: 4H 6M 5L, all taken; and the owner's choices of 2026-11-29)

Rev 5's own text is in its commit (f7430c149); rev 6 replaces §0, §5, §7, §8, §10 and §11.

| Finding or choice | Where taken |
|---|---|
| H1 a wake's read has no fence: the sleep's pauses and stops read as "nothing", so the backstop or a plug change's wake re-fronts over SOS, an alarm, an alert | §7.2: `SCREEN_NON_INTERACTIVE` fixes the front before the dark; the sleep's events never end a cover; after a wake a read settles only on a RESUMED after `SCREEN_INTERACTIVE`, else nothing after `WAKE_SETTLE_MS`; K6; R5; E10 |
| H2 a poll's read has no fence: a cover hopping to its next screen reads as gone | §7.2: in front from RESUMED to STOPPED (a PAUSED isn't leaving), the quiet time (two reads 400 ms apart) before a poll's re-front; §7.4: calls a guard for the whole call; §7.6: how the 200 ms poll, the STOPPED rule and the quiet time combine; E16 |
| H3 starts that follow no glance loss read a front that doesn't exist (B: the lock-up over SOS or the dialer with Android open; A: no anchor after a skipped start) | §7.2: the second fence (our LOCKED edge, the last `SCREEN_INTERACTIVE`); §7.5: a read of their own with Android open, the dark read at the screen-off (≤ 100 ms); K8; R4; E13, E14 |
| H4 the step's contract is read by the launcher too | §7.10: `SetupSteps.kt:100` in the same commit; `why` changed, not new; both `AppGroups` variants dropped, the input kept; only case `:102` flips; §10 |
| M1 the system dialer's call end has a push | `TelephonyCallback.CallStateListener` (as `PlacedCallWatch.kt:114-135`): §4, K5, §5.2, §7.3, §7.11 |
| M2 the 2 s guards weakened calls and alarms | §7.4: today's yields for their whole length; the flow's, alarm's and VoIP's end early only on a quiet read with their screens STOPPED; calls never early; row 3 back to KEEP |
| M3 the incremental window grows; the rollover's disk read; the first read | §7.2 "The window": capped at 60 s, the fold in memory, the first read's window and its missing fence |
| M4 the loop bound reset gives unlimited re-fronts | §7.8: a ceiling of 6 per screen-on; Q10's cost |
| M5 the emergency set needs every SOS handler | §7.5: `emergencySosHandlers` (the 16 image has two); §7.11 |
| M6 the rows don't settle H1-H3 | §8.2: E10 (a plug change's wake and the probe in front at the screen-off), E13, E14 (Android open + SOS or the dialer + a power press), E16 (the hop), J5 with calls unmanaged |
| L the verdicts, the start count, citations, K1's time, a translucent or stuck cover, the read count, R9's wording | §7.9 (a start that only gains the input is KEEP: 10 SIMPLIFY, 21 KEEP); §0 "ten start paths"; §2's `PinLockRuntime.kt:876`, row 8's `RT:1778`; K1, R2 (~0.5-0.7 s for an ordinary app); R12; §7.6; R11 |
| The owner: no accessibility service now | §7.13 (later, with its costs) |
| The owner: the glance's own focus signal | §7.3, K13, K10; E15 |
| The owner: the poll about every 200 ms (Q9) | §7.6 with its cost; §11 |
| The owner: its own RC, a rollback, an off switch | §7.14; Q11 |

### 13.2 Rev 4's design and questions, as written (superseded by rev 5 and 6)

Moved here unchanged; the section, row and question numbers inside are rev 4's.

#### Rev 4 0. Short answer

- **What usage data sees, precisely:** every activity that comes in front, by package and class, in Android's order
  - the SOS app, the emergency dialer, `BlockedAppActivity`, a clock's ringing screen, Telecom's and our call screens.
  Measured on 14 and 16: the cover was in an app-side read 6-97 ms after the glance's pause in 40 of 41 tries (one
  +216 ms right after a boot), and by today's 200 ms check in 40 of 41. It sees no windows: SystemUI's keyguard,
  bouncer and shade, dialogs, crash dialogs (§4, §6).
- **Does it only help for SOS? No.** With it the glance becomes right for: SOS in every order (the known hole and a
  new form found here: the plug change's look re-fronts over a running SOS, 4 of 4, C6), our own lock-up over SOS, the
  pad's emergency dialer or an alert at a power press (C27, found by the QA), **a public emergency alert over a lit
  glance** (C8), Android's lock after a blocked start early in a screen-on (C11), and Android's lock left after an SOS
  that followed a blocked start (C26, seen 2 of 2 on 14). It also shortens each blocked start's glimpse of Android's
  lock (§7.5). §5 has the table per cover.
- **What it can't fix:** windows, the ~0.3 s screen-off fade, our own crash, the cap - and one **B** that stays: an SOS
  that starts less than one storage lag (~0.1 s idle, longer under load) before a re-front of a blocked start (R7).
  That one can't be undone: Vibb can't start Google's SOS again, and stepping aside after the re-front left Android's
  lock, not the SOS (it finishes itself once covered, §6.5). It needs the kid's last press and a plug change's blocked
  start within ~0.1 s.
- **Calls and the clock's alarms** are already exact without it (Telecom, our call screen, the listener), measured.
- **Without the access** the B holes stay on every phone: C5/C6 (a lost SOS on Google's SOS; on the Jelly every
  plug-in in the dark brings the blocked start), C27, C8. No other signal names the screen (§4). The only no-access
  lever trades them for Android's lock (A): Q8.
- **The owner's choices** (§11): **Q1** usage access optional (a) or required with an orange line until on (b) -
  recommended (b); **Q8** without the access, the must-win screen over Android's lock (b) or today's (a) - recommended
  (b), whose A cost lasts only until the access is on under Q1 (b); **Q7** another app's ringing alarm (recommended
  yes); **Q3/Q6** the safe waits (recommended; measured ~0.1-0.2 s, and ≤3.25-3.75 s in a rare case).

#### Rev 4 1. The goal, and the two ways to fail

The glance is Android's face (design 132): a `showWhenLocked` activity over Android's locked keyguard. When it leaves
the front while Android is locked, Vibb decides whether to bring it back (a re-front) or to stay out of the way (a
yield). It can fail two ways:
- **A - Android's lock shows.** SystemUI's own lock screen is visible instead of the glance. Never a way past the PIN
  (the keyguard stays locked under every outcome here), but the owner's goal is "never".
- **B - the glance hides a screen the kid needs.** A call, Emergency SOS, the emergency dialer, a public emergency
  alert, an alarm. On Google's SOS (the Android 16 image's `safetyhub`) a covered SOS is lost: no countdown, the hold
  can't be reached, the screen closes itself [gate].

B is worse than A. So the rule stays: **re-front only on "certainly not a screen that must win"; when unsure, yield**.
Every improvement below either makes more cases certain or shortens an A.

#### Rev 4 5. With and without usage access: the decision per cover

**Right** = the glance yields to a screen that must win and comes back over anything else. **A** = Android's lock
shows, for how long. **B** = the glance covers a screen that must win. **Unsure** = it depends on a race, sized.
"Today" is the code at 64eb5bcc8; "rev 3, no access" is §7 on a phone without usage access; "rev 3, access" with it.

| # | Cover | Today | Rev 3, no access | Rev 3, access |
|---|---|---|---|---|
| C1-C3 | A call (ours, the system dialer's, an emergency call) | Right | Right | Right |
| C4 | A VoIP ring (FSI) | Right (the listener is ~210 ms ahead of the FSI's screen) | the same | Right: the app's own activity is named; `voip` as today |
| C5 | SOS from a lit glance or from the dark | Right (timing) | Right | Right, by package - no timing |
| C5 | SOS from the dark with a cable change near press 1 | **B** (on 16 a lost SOS) | **B** (Q5: no tightening) | Right: the SOS was in the read 38-84 ms after the pause, 120-170 ms before today's re-front (4 of 4) |
| C6 | SOS right after a blocked start, tagged - or with a late stamp: today first yields, then the plug change's look re-fronts ~1 s after the stamp, over the running SOS (4 of 4) | **B** | **B** | Right, but an SOS that starts in the ms between a settled read and the re-front is covered (R8) |
| C6 | the same, untagged | Right | Right | Right |
| C27 | Our lock-up at a screen-off (or the wake's backstop) while SOS, the pad's emergency dialer, an alert or another app's alarm is in front | **B** | **B** for SOS, the pad's dialer and the alert; the glance's own Nødsamtale flow and the `sos` yield skip it (§7.7, Q8); Q7's alarm comes back by its re-sends | Right (§7.7) |
| C7 | The pad's emergency dialer | Right (2 min, then no fresh loss) | Right | Right, no time bound |
| C8 | An emergency alert over a lit glance | **B** | **B** (no usage signal); with Q8 (b) Right: a pause with no stop is a floating `showWhenLocked` screen (§6.5, L6), never re-fronted | Right (`EMERGENCY`): the alert's dialog is in the receiver set's package (16 image: `com.google.android.cellbroadcastreceiver` for both) [meas]; an alert itself not produced [assumed] |
| C9 | The clock's alarm or timer | Right | Right | Right |
| C10 | Another app's alarm over a lit glance | **B** | Right with Q7 (its ringing FSI) | Right with Q7 |
| C11 | `BlockedAppActivity` on a power change's wake | Right; A for ~0.2-0.3 s | the same | Right; A shorter with §7.5 |
| C11, C12 | `BlockedAppActivity` or a bare keyguard within 3 s of an untagged screen-on | **A until the screen goes off** | the same | A for at most ~3.25 s (Q6) |
| C11, C12 | the same later in the screen-on | Right (re-front) | Right | Right |
| C13 | The PIN pad | Right | Right | Right |
| C14-C16, C21 | The shade, the camera press, the power menu, SystemUI's windows | Right: no loss (the power menu not produced) | the same | the same (windows: events see nothing, nothing to do) |
| C17 | Our own process crashing | A until the screen cycles | the same | the same |
| C20 | Another app's FSI (not a call or alarm) | Right lit; woken: the app stays for that screen-on | the same | the same (`OTHER` is not trusted more than today) |
| C23 | The screen-off fade | A ~0.3-0.4 s | the same | the same |
| C25 | The cap | A until the screen goes off | the same | the same |
| C26 | A cover leaves into the keyguard (an SOS after a blocked start, §6.5) | **A until the screen goes off** (14: 2 of 2) | the same | Right: one re-front on a settled `KEYGUARD` (§7.2) |

**So usage access does not only help for SOS.** It is the only full fix for: the SOS holes (C5, C6 - on every phone
without the access, and on the Jelly every plug-in in the dark brings the blocked start C6 needs), our lock-up over
SOS, the pad's dialer or an alert (C27), an emergency alert over a lit glance (C8), Android's lock after a blocked
start or a bare keyguard early in a screen-on (C11, C12), and a cover that leaves into Android's lock (C26). What it
can't fix: windows (they aren't activities, and a re-front can't cover them anyway), our own crash, the screen-off
fade, the cap. Without the access, rev 4 adds Q7 (another app's alarm) and, if the owner picks Q8 (b), trades the
B of C6's new form, C27's SOS and C8 for more of Android's lock (A).

#### Rev 4 7. The design (rev 4)

##### 7.1 Three layers, one rule

1. **The world signals, always** (no new permission): Telecom and our `InCallService` (calls), the emergency flow, the
   listener (the clock's alarm, VoIP, and with Q7 any allowed app's ringing alarm), our own screens. Today's
   exemptions, unchanged and first.
2. **The front, with usage access**: the pure classifier `frontOf` (§7.2) names what took the front. It decides SOS,
   the emergency screens, a blocked start, a bare keyguard and our own screens with certainty.
3. **Timing, without usage access or while the events haven't settled**: today's SOS window and (4i) tag, unchanged
   (Q5: no tightening).

The rule over all three: **events add yields anywhere; they remove a timing yield only where today's rules already
remove it, or after the SOS window on a fresh read that shows no SOS or unknown screen** (rev 2's H1, kept). So nothing
is weaker on SOS or calls than today, with or without the access.

##### 7.2 The classes and their actions (with usage access)

Pure `lock/FrontClass.kt`: `frontOf(events, ownScreens, sosPackages, emergencyPackages, notSos) -> Front`.
- `sosPackages`: every system handler of `ACTION_LAUNCH_EMERGENCY`, the cached `sosPackage` among them
  (`server/AppEnforcer.kt:177-190`; the 16 image has two).
- `emergencyPackages` (rev 3: was `dialerPackages`): every system handler of `com.android.phone.EmergencyDialer.DIAL`
  and `android.intent.action.DIAL_EMERGENCY` (`calls/EmergencyDialer.kt:26`), and the cell broadcast receivers
  already resolved for lock task (`HelperKind.CELL_BROADCAST`, `AppEnforcer.kt:883-887`).
- `notSos`: `BlockedAppActivity`, plus any power screen J2 proves to be an activity (`com.agui.settings`).
  `SOS` is decided before `notSos`, so a package in both (an OEM that handles SOS in its settings app) is SOS. The
  resolver is new: `sosPackages` lists **every** system handler, where `emergencySosPackage` today keeps one.
- `ownScreens`: our `showWhenLocked` screens only (`PinLockActivity`, `VoipWakeActivity`, `calls.InCallActivity`).

As the face with Android locked and the screen on, after the Open/Wait rows; the calls, the emergency flow, the alarm
and VoIP keep their place first. The SOS window = 3 s from the raw `lastScreenOnElapsed`; tagged = the screen-on's
`screenOnPowerWake`.

| `Front` | SOS window, tagged | SOS window, untagged | Outside the window |
|---|---|---|---|
| `SOS` - a RESUMED of `sosPackages` after the loss, with no STOPPED of it since (it wins over any newer floating cover) | yield `"sos"` until it leaves | the same | the same |
| `EMERGENCY` - in `emergencyPackages` | yield `"emergency"` until it leaves | the same | the same |
| `BLOCKED` - in `notSos` | re-front (the power budget or the cap, as today) | keep today's `"sos"` yield until the window ends + 250 ms, then a fresh settled read with no `sosPackages` or unknown event since the loss -> re-front; otherwise its row (Q6) | re-front (the cap) |
| `KEYGUARD` - the cover's PAUSED/STOPPED and no RESUMED after it (measured: `BlockedAppActivity` pauses and stops itself 12-430 ms after its RESUMED, since it can't show over the keyguard - `BLOCKED` then `KEYGUARD`, the same action) | as `BLOCKED` | as `BLOCKED` | as `BLOCKED` |
| `OURS` | nothing | nothing | nothing |
| `OTHER` - any other package | yield `"sos"` (an OEM SOS outside `sosPackages`, a trampoline) | today's (`"sos"`, 15 s) | today's (re-front, the cap) |
| `UNSETTLED` (§7.3) | yield `"sos"`, recheck every 250 ms; once settled, its row; at 15 s it ends as today (Q3) | the same | today's |
| `NO_ACCESS` | today's | today's | today's |

**Until it leaves, and after** (rev 2's H2, generalised in rev 3 to every yield):
- "Leaves" is the cover's STOPPED (or no event of it in a read whose window no longer reaches its RESUMED). A PAUSED is
  not leaving: `BlockedAppActivity`, permission prompts and the emergency alert float, so the screen under them stays.
- No 15 s cap while `SOS` or `EMERGENCY` is in front; the screen-off ends the yield.
- **After any yield ends** - the SOS or emergency screen left, a call ended (Telecom shows none for 2 s), the alarm
  stopped, the VoIP phase ended - the glance re-fronts once (from the screen-on's cap) when the front is a settled
  `KEYGUARD`. `BLOCKED`, `OTHER` or `UNSETTLED` keep today's stop. Measured need (§6.5, C26): when an SOS that
  followed a blocked start ends, the blocked start's task is next and Android's lock stays - its events read as
  `KEYGUARD` (the blocked start's STOPPED, no RESUMED after), so this re-front brings the glance back.

##### 7.3 Reading, anchoring, settling (rev 2's §4.2, kept)

- **Anchor:** the loss by event order: the last PAUSED of `PinLockActivity` with no RESUMED of it after (on 16 also the
  PAUSED reported at STOPPING); on 14 our STOPPED when no PAUSED is read. Wall time only bounds the query (`now - 30 s`
  to `now + 1 s`); events are used in Android's order, never re-sorted.
- **Settled:** the read holds the anchor and, after it, the cover's RESUMED, or the cover's PAUSED/STOPPED (`KEYGUARD`).
  A stop's check also needs the glance's STOPPED, so by the order every activity change up to our stop is in the read.
  A cover resumed while we were still pausing (its RESUMED before our PAUSED) never settles: `UNSETTLED`, safe. An
  empty read with the access on is `UNSETTLED` (`queryEvents` never returns `null`, §12).
- **The read:** never on main (`queryEvents` takes `mLock` and may read from disk). Started on its own IO thread at the
  glance's pause or stop, with the access read before and after it; one in flight, the 250 ms rechecks coalesce into
  it; the check at today's times uses the newest result, `UNSETTLED` when there is none, and a late result posts its
  own check. `UNSETTLED` rechecks keep `androidLossPending`. Measured: the query costs about 1 ms (at most ~0.2 s,
  the first reads after a boot), and the cover was in a read by the 200 ms check in 40 of 41 tries; the one late (16,
  post-boot, a resolver hop first) was read 16 ms after the check. **A check that would re-front asks the read executor
  for one more read** and re-fronts only when that read, posted back to main, is still a settled `BLOCKED`/`KEYGUARD`
  - never a `queryEvents` on main (it takes ~1 ms, but up to ~0.2 s after a boot and seconds under a mass unsuspend).
  That removes the age of an earlier read, not the storage lag: an SOS whose start WM began less than one lag before
  the read is not in it. Measured, a cover's event was readable 20-97 ms after its start (one +216 ms after a boot), so
  the unseen window before each re-front is about 0.1 s idle and as long as the lag under load (R7).
- **Logs:** `AndroidLock: front: <class>`, the package only for `SOS`, `EMERGENCY` and `BLOCKED`; `front: unsettled
  (<n> reads)`; `front: SOS covered` when a later read finds an SOS RESUMED after a re-front. Events are held for one
  check, never stored or sent (139 D11).

##### 7.4 Without usage access

Today's rules (Q5), and Q8's choice (§11): with (b) the look keeps a mark set before a late stamp, the lock-up waits
while the `sos` yield runs, and as the face only a stop re-fronts (a pause alone is a floating `showWhenLocked` screen,
§6.5). One more addition, Q7: a notification with `CATEGORY_ALARM` and a full-screen intent, posted
by an allowed app that isn't a clock (`ringingAlarmShape` already reads the shape, `RefrontPolicy.kt:352`), opens the
`alarm` yield as a clock's does, with the same bounds (`ALARM_NOTICE_MAX_MS`, spent at the glance's resume). With the
access, `OTHER` must also be that notification's package. Since our lock-up at a screen-off covers
it otherwise (C27), such an app also gets the clock's re-sends of its ringing screen (`AlarmNotices.screenKey`: at most
5 per screen-on, inside the 15 min bound, only while its ringing notification is posted). What it costs: an allowed app
that may use a full-screen intent can keep its own `showWhenLocked` ringing screen over the locked keyguard for up to
15 min per ring, brought back up to 5 times per screen-on - never past the PIN. `USE_FULL_SCREEN_INTENT` is a normal
permission with an app-op: on 14+ Play revokes it at install from apps that aren't call or alarm apps; an app installed
outside Play keeps it (Vibb blocks those unless the parent allows them, `outside_play`).

##### 7.5 A shorter re-front (optional, with the access)

Today every re-front waits 200 ms after the pause or stop (C24) - Android's lock shows for ~0.2-0.3 s at each
blocked start [meas]. With the access, a settled read is there 6-69 ms after the pause for `BlockedAppActivity`
(one +216 ms right after a boot) [meas]. Where the table says re-front (`BLOCKED`/`KEYGUARD` tagged or outside the window), the check may run as soon
as a read settles instead of at 200 ms, with today's 200 ms as the latest. That would cut the glimpse to roughly
50-100 ms (not measured: an estimate from the read times plus the measured ~10 ms from the re-front to the resume).
It changes nothing in the SOS window's untagged rows. Optional: it shortens an A, doesn't fix one; on the Jelly it
happens at every plug change in the dark. Recommended with the build (no owner question: no new risk - the same
re-front, sooner, on the same certainty).

##### 7.6 What changes in code (for the build)

- `RefrontInputs` gains `front: Front` (default `NO_ACCESS`: today's tests hold unchanged), `sosWindow` (raw) and
  `tagged`; `exemptYield` and `androidLossStep` read them as §7.2; a post-window step does Q6's delayed re-front; a
  post-yield step does the one re-front into `KEYGUARD`. With the access on, `powerRecheck`'s `clearSosMark` follows
  the classifier. `sosMarkKept`/`sosMarkLogDue` take `"sos"` from both sources.
- `PinLockRuntime`: the read executor started at `onLockPaused`/`onLockStopped`, the coalesced 250 ms recheck, the
  yield until the screen leaves, the one re-front after a yield. The comment at `RefrontPolicy.kt:589-592` ("usage
  events need a permission a device owner can't grant itself") is corrected.
- Q7: `AlarmNoticeReader`'s ringing set takes an allowed app's ringing-alarm post into the yield and the re-sends.
- §7.7: `lockUpStarts(.., mustWin)` and the `ScreenOn` backstop's input; the runtime's last settled front; the
  time-rule start deferred behind a read; Q8 (b) if chosen (`powerRecheck` never clears a mark; `mustWin` from the
  `sos` yield). Rows in `LockUpPlanTest`, `PowerGlanceTest`.
- Tests: `FrontClassTest` from the event lists recorded in §6 (14 and 16): each class; the anchor on both; 16's PAUSED
  at STOPPING; resume-while-pausing never settles; an empty read; an SOS after `BLOCKED`; a floating dialog over the
  SOS. `RefrontPolicyTest`/`PowerGlanceTest` rows: the covered SOS with the access yields, without it re-fronts as
  today; an untagged `BLOCKED` re-fronts only after the window; `OTHER` in a tagged window yields; 1o-f with the access
  gives no SOS line; the one re-front after each kind of yield; `EMERGENCY` for the alert.

##### 7.7 Our own starts of the glance over a must-win screen (C27, rev 4)

- **With the access.** The runtime keeps the last settled front: its class, package, and whether its STOPPED came
  since (the yield's 250 ms rechecks keep it fresh while `SOS` or `EMERGENCY` is in front). At a screen-off,
  `lockUpStarts` gets `mustWin` - that front is `SOS`, `EMERGENCY` or a Q7 alarm's package and hasn't stopped - and
  starts nothing. Android's keyguard locks as always; at the wake the `showWhenLocked` screen is in front again. The
  `ScreenOn` backstop takes the same input from a fresh read on the executor: if the screen left while dark (16's SOS
  closes ~20 s after its start), the read shows its STOPPED and the backstop starts the glance, so Android's lock
  doesn't stay. A rule boundary's time-rule start with Android open asks the executor for a read first and waits while
  the front is `SOS` or `EMERGENCY`, until its STOPPED.
- **Without the access.** The lock-up skips the glance's own `emergency` flow (the Nødsamtale was tapped less than
  2 min ago and its call hasn't ended: a dialer we opened), and with Q8 (b) the `sos` yield (at most 15 s). The pad's
  emergency dialer (its cancel can't tell Emergency from Back), an emergency alert, and Google's SOS after the 15 s
  yield (its hold screen lives ~20 s) stay **B** (R10). Q7's alarm comes back by its re-sends, as the clock's.
- Pure: `lockUpStarts(showLock, lockOnTop, callLive, interactive, mustWin)`, the backstop's `showLock` likewise.
- Not measured [assumed]: whether Google's SOS screen survives a screen-off on its own. Covered, it finished itself
  within ~0.5 s (§6.5); if a sleep's stop does the same, a power press during the hold loses it whatever Vibb does,
  and §7.7 only keeps Vibb from adding to it. A gate row for the build: the hold screen, a power press, a wake.

#### Rev 4 8. What remains: Android's lock can still show, or a screen can still be covered

Sized for a phone with rev 4 and the access on, then what is left without it. "How often" is a judgement from the
inventory and the owner's Jelly logs, not a measurement.

| # | What | Kind, how long | How often | Why it stays |
|---|---|---|---|---|
| R1 | The screen-off fade from an unlocked app (C23) | A, ~0.3-0.4 s | every screen-off from an app | no app hears the press first (59d §6b) |
| R2 | Every re-front (C11, C12) | A, ~0.2-0.3 s today [meas]; ~0.05-0.1 s with §7.5 [estimate] | each blocked start - on the Jelly each plug-in or unplug with the screen dark | the keyguard un-occludes the moment a non-`showWhenLocked` screen comes up; the glance needs a start and a frame |
| R3 | An untagged blocked start or bare keyguard early in a screen-on (C11, C12; Q6) | A, up to ~3.25 s | rare: a press 2-3 s before a plug-in, or a start no plug change explains | an SOS gesture may still be running |
| R4 | Events late (load) in the SOS window (Q3) | A, as long as the lag; inside 15 s | not seen: 40 of 41 covers read within 97 ms of the pause, one at +216 ms right after a boot [meas]; a mass unsuspend (139: up to 17 s) | unsure must yield |
| R5 | The cap reached (C25) | A, until the screen goes off | a cover that keeps coming back (3+ blocked starts on one screen-on beyond the power budgets) | a bound against a loop |
| R6 | Our process crashing (C17) | A, until the next screen-off | rare; the crash guard | nothing of ours runs |
| R7 | An SOS whose start falls inside the storage lag before a re-front of `BLOCKED`/`KEYGUARD` in a tagged window or after the window (C6) | **B**, the SOS covered - lost on Google's SOS and Vibb can't undo it: stepping aside after the re-front left Android's lock, not the SOS (§6.5, 2 of 2) | rare: the gesture's last press less than one lag (~0.1 s idle, measured 20-97 ms; seconds under a mass unsuspend) before a blocked start's re-front on a plug-change-woken screen | the read can't hold an event not yet stored (the fresh read before the start removes only the read's age, §7.3); Vibb can't start the SOS again (16: not exported; 14: `MANAGE_SENSOR_PRIVACY`) [meas]; Google's SOS finishes itself once covered (its task gone within ~0.5 s), so a step-aside finds nothing to resume (§6.5) |
| R10 | Our lock-up at a screen-off over SOS, the pad's emergency dialer or an alert, without the access (C27) | **B** | a power press or the screen timeout while one is up | nothing names the screen; Q8 (b) narrows it to the pad's dialer, the alert and an SOS past the 15 s yield |
| R11 | A rule boundary's time-rule screen over an emergency dialer the kid opened from Home with Android open, without the access (C27) | **B** until the kid leaves it (the time-rule screen has its own Nødsamtale) | rare: a rule boundary in those seconds | the dialer opened from Home leaves no flow of ours to read |
| R8 | A window over the glance (C21; Unihertz's `ChargingDialog` if a window, J2) | neither A nor B: the glance stays under it | at plug-ins on the Jelly | windows aren't activities; nothing to re-front |
| R9 | Android 15 and 17 not measured | - | - | no image set up here; the AOSP path is the same on 14 and 16 |

Without the access, also: the SOS holes (C5 with a cable change, C6 tagged and C6's new form: **B**, Q8), R10, an
emergency alert over a lit glance (C8: **B**; Q8 (b) fixes it), and C11/C12 early in a screen-on and C26 (**A until the screen goes off**).

#### Rev 4 10. Cost

- Launcher: `lock/FrontClass.kt` (~170 lines, pure, with `EMERGENCY`) + `FrontClassTest` (~220). Glue in
  `PinLockRuntime` (~130: the read, the coalesced recheck, the yield until it leaves, the one re-front after a yield)
  and `RefrontPolicy` (~80), with test rows (~150). Q7: ~30 lines in `AlarmNoticeReader`/`AlarmNotices` and ~40 of
  tests (with the re-sends). §7.7: ~40 lines (`lockUpStarts`' `mustWin`, the backstop, the deferred time-rule start)
  and ~60 of tests. Q8 (b): ~30 lines in `powerRecheck`/the pause check and ~60 of tests. No contract, no policy
  JSON.
- Server, for Q1: (a) the `step!` macro gives a step one fixed kind (`server/src/setup_status.rs:255-266`), so either
  two entries or a conditional kind, an nb/en (i) line and a test (~40); (b) the step required for every phone, its
  orange line and (i), and a test (~40).
- After the build: one gate on 14 and 16 (§6's rows as pass/fail rows, with the access on and off), then the Jelly
  rows J1-J3 (§6.4).

#### Rev 4 11. Owner questions

Answered (2026-11-28, kept): **Q2** yes (one re-front after a certain SOS closes into Android's lock - rev 3 widens it
to every yield, §7.2, same conditions); **Q4** yes (J3 on the Jelly only with a cancel or hold before any call, the
owner holding the phone); **Q5** yes (without the access no tightening of `POWER_WAKE_BEFORE_MS`).

Open - each a real choice, with the recommendation and its concrete cost:
- **Q1 - usage access: optional or required on every phone?** The access is what makes SOS, the emergency dialer, an
  emergency alert, a blocked start and a bare keyguard certain (§5).
  - **(a) Optional** (rev 3's proposal): a setup step with no warning; off is the parent's choice. Phones without it
    keep these **B** holes: a lost SOS on Google's SOS when a cable change meets the gesture (C5, and C6's new form -
    on the Jelly every plug-in in the dark brings the blocked start it needs), our lock-up over SOS, the pad's
    emergency dialer or an alert at a power press or timeout (C27), an emergency alert covered over a lit glance (C8);
    and the **A** of C11/C12 (Android's lock until the screen goes off).
  - **(b) Required**: the step is undone until the access is on - one short orange line on the phone's page, how to
    turn it on behind its (i), as for any undone step. On Android 15+ the switch may be greyed by restricted settings
    for a Vibb that updated itself (the Jelly check is owed, `139-app-groups.md:746-749`); 139 §5.3 has the on-phone
    path. This follows the rule that a needed grant is a requirement, not a weaker fallback with a loophole.
  - Recommended: **(b)**. Cost: one more step at every phone's setup and an orange line until it is done; on 15+
    possibly the restricted-settings detour; the server step (~40 lines).
  - The (i) line either way: nb "Med denne på kjenner låseskjermen igjen Nød-SOS og nødvarsler.", en "With it on, the
    lock screen recognises Emergency SOS and emergency alerts."
- **Q3 - in the SOS window, a read that hasn't settled yields** (rechecks every 250 ms). Recommended: yes. Cost:
  Android's lock for as long as the events are late, inside today's 15 s yield; measured, 40 of 41 covers were in a
  read within ~0.1 s (one +216 ms after a boot), so in practice ~0.1-0.2 s, longer only under a mass unsuspend.
- **Q6 - an untagged `BlockedAppActivity` or bare keyguard in the SOS window waits for the window's end** before the
  re-front. Recommended: as designed. Cost: Android's lock for up to ~3.25 s in that case, counted from the screen-on
  broadcast as received - it can come ~0.5 s late, so up to ~3.75 s from the real wake (today: until the screen goes
  off). The alternative - re-front at once - would cover an SOS whose gesture is still running: measured, the gesture needs presses under ~0.3 s apart on the 16
  image (0.30 s sleeps between `input` calls, ~0.35 s apart, never triggered it; ~0.3 s did), and at that slowest
  working pace the SOS came 1.0-1.1 s after a blocked start at press 1 (3 of 3), long after the read that would
  re-front.
- **Q7 - another allowed app's ringing alarm** (its `CATEGORY_ALARM` FSI) opens the `alarm` yield and gets the clock's
  re-sends (§7.4). Recommended: yes. Cost: such an app's own ringing screen can stay over the locked keyguard for up
  to 15 min per ring and is brought back up to 5 times per screen-on - never past the PIN. Without it, a third-party
  alarm over a lit glance is covered (C10) and our lock-up covers it at every screen-off (C27).
- **Q8 (new) - without the access, when a screen that must win may be in front, does it win over Android's lock?**
  Three places, one trade:
  1. the plug change's look clears a probable-SOS mark set before a late stamp (`powerRecheck`,
     `RefrontPolicy.kt:776-778`; `PinLockRuntime.kt:1588-1596`) - right when the loss was the charging dialog's, a
     covered SOS when it was the SOS (C6's new form, 4 of 4 on 14 and 16);
  2. our lock-up at a screen-off while the `sos` yield runs (C27);
  3. a pause of the glance re-fronts after 200 ms even when no stop follows (`PAUSE_REFRONT_MS`) - over a floating
     `showWhenLocked` screen such as the emergency alert (C8). Measured (§6.5): a floating `showWhenLocked` cover
     leaves the glance paused and never stopped (4 s, 2 of 2, the keyguard occluded); a full-screen one stops it at
     +0.55-0.6 s; `BlockedAppActivity` at +0.29-0.38 s. So "paused, no stop" names a floating screen over the
     keyguard - without the access.
  - **(a) As today**: the look clears the mark, the lock-up runs, a pause re-fronts. Cost: on every phone without the
    access, C6's new form and C27 stay **B** (a lost SOS on Google's SOS), and an alert over a lit glance is covered.
  - **(b) The must-win screen wins**: the look never clears a mark (a late stamp still tags the screen-on for later
    losses); no lock-up while the `sos` yield runs; and as the face a pause alone never re-fronts - only a stop does,
    checked at once instead of 200 ms later. Cost: **A** - Android's lock until the screen goes off at every plug
    change whose blocked start pauses the glance before the late stamp arrives (the 1o-f case: 2 of 6 in §6cl's
    nearest row; on the Jelly every dark plug-in has a blocked start, so perhaps a third of them [estimate]); one more
    screen-on of Android's lock when a guessed SOS was none; ~0.1-0.2 s more of Android's lock at each blocked start
    (its stop comes ~0.3 s after the pause, today's re-front 0.2 s); and a floating `showWhenLocked` screen of an
    allowed app stays over the glance until it closes (the glance visible under it - neither A nor B).
  - Recommended: **(b) together with Q1 (b)** - B is worse than A, and with the access required the cost lasts only
    until a phone's access is on (with the access the classifier decides all three, §7.2, §7.7). With Q1 (a), (b) is
    the safe choice and its A stays on every phone without the access; (a) only if the owner finds that A at plug-ins
    worse than the rare lost SOS.

### 13.3 Revision 5 (the owner's simpler goal, 2026-11-29)

| What changed | Where |
|---|---|
| The goal: the glance only replaces the bare keyguard; everything else is left alone until it leaves; one exception (the SOS window after a power-button wake) | §1, §7.1, §7.7 |
| Rev 4's screen ranking (`FrontClass` with `SOS`, `EMERGENCY`, `BLOCKED`, `OTHER`) replaced by "nothing resumed?" (`FrontRead`), grounded in the keyguard's sleep token | §0, §7.2 |
| The owner's worry - can the bare keyguard come up unseen - answered per way (K1-K17), with the three looks where no callback exists (the poll, the confirm, the wake's read) and the push signals checked | §5 |
| Usage access required (Q1 (b)); without it today's code unchanged; Q7 (without access) and Q8 fall away | §7.10, §7.12, §11 |
| The 34 rules of the 2026-11-29 inventory mapped (1 DROP, 2 ONLY-WITHOUT-ACCESS, 16 SIMPLIFY, 15 KEEP); `narrowForSos` found dead as the face | §7.9 |
| All of our own starts behind one input, the five rev 4 left out included | §7.5 |
| The world signals as guards until a settled read, not yields until they end | §7.4 |
| One loop bound (Q10), the poll's pace (Q9) | §7.8, §7.6, §11 |
| The inventory's open risks; emulator rows E1-E12 and Jelly rows J4-J7 | §8.1, §8.2 |
| The (i) line shortened: "Låseskjermen og appgruppene trenger den." / "The lock screen and the app groups need it." | §7.10 |
| Kept as evidence: rev 4's §0, §1, §5, §7, §8, §10, §11 as written | §13.2 |

### 13.4 Revision 4 (the design QA of rev 3, b6676ea2a: 3H 5M 6L, all taken)

| Finding | Where taken |
|---|---|
| H1 our screen-off lock-up (and the `ScreenOn` backstop, a rule boundary's time-rule start) starts the glance over a must-win screen | §3 C27; §5 C27 row; §7.7 (with the access: `mustWin` from the last settled front; without: the `emergency` flow, and the `sos` yield under Q8 (b)); R10, R11; Q7 gets the re-sends |
| H2 R7 was sized too small; which thread reads before the start | §7.3: the fresh read runs on the read executor, never main; it removes the read's age, not the storage lag; R7 restated (~0.1 s idle, the lag under load, a lost SOS on Google's SOS); M4's probe shows it can't be undone |
| H3 Q1 and C6's new form decided quietly; the late-stamp form is not Q5 | §11 Q1 as a real choice (a) optional with its B holes listed, (b) required with an orange line and the 15+ path; Q8 new (the look's clear, the lock-up during the `sos` yield, and L6's pause rule); §3 C6 no longer folds into Q5 |
| M1 "41 of 41" | §0, §4, §8 R4, Q3: 40 of 41 within 97 ms, one +216 ms after a boot; §7.5 6-69 ms |
| M2 the (i) line | Q1: nb "Med denne på kjenner låseskjermen igjen Nød-SOS og nødvarsler.", en "With it on, the lock screen recognises Emergency SOS and emergency alerts." |
| M3 restricted settings stated as fact | §9 and Q1: may be greyed on 15+, the Jelly check owed, 139 §5.3's path |
| M4 a covered SOS's step-aside | probed on 16 (§6.5): `moveTaskToBack` works under the kiosk, but the SOS doesn't resume - it finishes itself once covered; R7 stays a lost SOS |
| M5 thin measurements | the gesture's pace (needs presses < ~0.3 s apart on 14 and 16; the SOS 0.95-1.1 s after a blocked start at the slowest pace); an incoming call (in an emergency callback window, 16); the system dialer's call end (16); no test-alert path on either image, the alert's package checked; C8 "Right" marked [assumed] for the alert's own events |
| L1 FSI permission wording | §7.4 |
| L2 the usage observers | §4 ruled-out row |
| L3 every SOS handler; SOS before `notSos` | §7.2 |
| L4 Q6 counts from the received screen-on | Q6: up to ~3.75 s from the real wake |
| L5 what is unverified on 15 and 17 | §9 row |
| L6 "paused, never stopped" | probed (§6.5): a floating `showWhenLocked` cover never stops the glance, a full one does at ~0.55 s - Q8's third place, a no-access fix for C8 |

New in rev 4's rows: C26 seen on 14 (2 of 2) - the one re-front after a yield is a measured fix (§7.2).

### 13.5 Revision 3 (the whole review, 2026-11-28/29)

- §3 the inventory of every cover (26 rows), §4 every signal with measured latency, §5 the decision per cover with and
  without the access, §6 the emulator measurements (14 and 16), §8 the residuals sized - new.
- `EMERGENCY` replaces `EMERGENCY_DIALER`: the dialer's handlers of both actions (on the 16 image the emergency dialer
  is `safetyhub`'s) and the cell broadcast receivers (C8, the emergency alert over a lit glance).
- The one re-front after a yield (Q2's narrowed form) widened from SOS to every yield; kept as a safety net, since no
  measured cover left into Android's lock.
- §7.5 the re-front at the settled read; Q7 another app's ringing alarm (without the access too).
- New finding: the plug change's look (`powerLook`) re-fronts over a running SOS when the stamp is late (C6, 4 of 4).
  Rev 2's §4.3 already has `powerRecheck`'s `clearSosMark` follow the classifier with the access; without it this is
  part of Q5's hole.
- Rev 2's step 0 (the probe rows P1-P10) is done by §6 except P6 (a mass unsuspend) and P7/P8 (the hidden Secure keys,
  the covered countdown's notification - not needed by the design); the J rows stay (§6.4).

### 13.6 Revision 2 (the design QA of rev 1, ad2a6d94f): 2H 4M 7L, all taken (section numbers are rev 2's: its §4 is §7 here, its §2.1 §12)
| Finding | Where taken |
|---|---|
| H1 the fence vouches only for events before the glance's stop; an SOS after `BLOCKED`/`KEYGUARD` is invisible for the hop delay | §4.1: untagged `BLOCKED`/`KEYGUARD` keep the yield until the window ends + 250 ms and re-front on a fresh read with no SOS event; the guarantee restated; Q6 |
| H2 a PAUSED isn't leaving (floating dialogs over the SOS) | §4.1 "Yielding until the SOS leaves": STOPPED only; the one re-front needs a settled `KEYGUARD` and no call for 2 s; §2.2 `Theme.Dialog.Confirmation` |
| M1 `queryEvents` never returns `null` | §2.1 item 5; empty with the access on = `UNSETTLED`; P9 dropped (`PinLockActivity` not `directBootAware`) |
| M2 `queryEvents` holds `mLock`, may read disk | §4.2 "The read": started at the callback, one in flight, coalesced, never a blocking get; a late result posts its own check |
| M3 the anchor by event order; the raw SOS window; `androidLossPending` kept | §4.2 "Anchor"; §4.1 "The SOS window"; §4.2 "The read" |
| M4 `OTHER` in a tagged window yields; J2's power screens join `notSos` | §4.1 table, `notSos` |
| L 16's dedicated handler thread | §2.1 item 3, §7, P6 on both |
| L the emergency dialer from `EmergencyDialer.DIAL`'s handlers | §4.1 `dialerPackages`, P5, J1 |
| L `OURS` = our `showWhenLocked` screens only | §4.1 `ownScreens` |
| L resume-while-pausing never settles | §4.2 "Settled", §4.3 test row |
| L Q1's `step!` gives one fixed kind | §8 |
| L Android 17 [assumed] | §7 |
| L step-0 rows | P1/P2 first-seen against our callbacks and `GestureLauncherService`; P2b, P2c, P6 on both, P10; J3 adds `dumpsys activity activities` |

One correction to the QA's citation: `BlockedAppActivity`'s manifest entry is at `core/res/AndroidManifest.xml:9423-9427`
on `android16-qpr1-release` (the QA's ~7872 is another branch); the theme is the same.

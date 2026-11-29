# 144 - What took the glance's front: every cover, every signal, and the one rule

Status: design rev 5, 2026-11-29 (PLAN 1p), branch `glance-rev5`. Docs only. Rev 5 is built around the owner's
simpler goal of 2026-11-29 (below); rev 4 (merged as 8458d4644) is kept as evidence - its measurements (§6), the
inventory (§3), the signals (§4) and the AOSP path (§12) stand as written, its design and questions moved to §13.2.
Rev 4 had the design QA's 3H 5M 6L of rev 3 all taken (§13.3); rev 3 was the whole review, rev 2 the usage-events
classifier.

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
  Android open (leave or wait, the relock backstop) and our own screens (the pad's ask, our call screen). One
  exception: a bare keyguard read within 3 s of a screen-on that no power change explains waits for that window's end
  and reads again (rev 4's Q6; the SOS gesture can still be under way, measured 1.0-1.1 s after a blocked start).
- **"Bare keyguard", precisely:** nothing resumed. When SystemUI's keyguard is showing and not occluded, WM holds a
  sleep token and every activity on the display is paused and stopped [aosp14 `KeyguardController.java:538-545`;
  aosp16 `:579-586`] - measured: `BlockedAppActivity` pauses and stops itself 12-430 ms after its RESUMED [meas]. So a
  settled usage-events read with the glance's loss and no activity resumed after it *is* the bare keyguard; one with a
  resumed activity that isn't ours is something that shows over the lock, and is left alone.
- **Can Android's lock come to the front without us seeing it? Yes, in three ways, and rev 5 covers each** (§5): a cover
  that leaves while the glance is stopped and the next task can't show over the lock (seen on 14, C26) - no callback
  to any app, so a **poll** of usage events runs while the glance is yielded with the screen on; our own start dropped
  silently - a **confirm** that the glance resumed, with a retry; a cover that leaves in the dark - the wake's
  **backstop** reads first. What stays (§8): a SystemUI restart draws its keyguard *window* over a still-resumed glance
  (no activity changes, so no signal at all: A until the screen goes off and on [aosp read, seen in an emulator crash
  loop]), our own process dying (A until it restarts), and the bounded A's of every re-front. Never B from the poll: it
  re-fronts only on a settled "nothing resumed".
- **No push signal exists for this outside system apps** (§5.2): the keyguard-locked listener needs a `signature|role`
  permission and reports locked/unlocked, not occluded [aosp14 `core/res/AndroidManifest.xml:4983-4984`]; the usage and
  uid-importance observers are `@SystemApi`. The poll costs one ~1 ms query every 0.5-2 s, only while yielded with the
  screen on (§7.6).
- **Without usage access** (until the setup step is done): today's code, unchanged - no new heuristics; rev 4's Q7
  (without access) and Q8 fall away. With it required (Q1 (b), the owner), that path lasts only until the step is done.
- **The 34 rules** (§7.9): 1 DROP, 2 ONLY-WITHOUT-ACCESS, 16 SIMPLIFY, 15 KEEP; all of our own starts of the glance -
  rev 4's two and five more (`CallsEnded`, `VoipEnded`, `RemoteLock`, the notice wake, the time rule) - share one
  input, "may the glance start now?" (§7.5).
- **Owner questions left** (§11): **Q9** the poll's pace after a cover leaves (recommended 0.5 s for a yield's first
  minute, then 2 s), **Q10** one loop bound instead of the per-plug budgets (recommended).

## 1. The goal, and the two ways to fail (rev 5)

The glance is Android's face (design 132): a `showWhenLocked` activity over Android's locked keyguard. Two ways to fail:
- **A - Android's lock shows**: SystemUI's bare keyguard is what is visible. Never a way past the PIN.
- **B - the glance covers something that shows over the lock**: a call, SOS, the emergency dialer, an alert, an alarm,
  an allowed app's own `showWhenLocked` screen. On Google's SOS (the 16 image's `safetyhub`) a covered SOS is lost
  [gate]; Vibb can't start it again [meas].

The owner's rule makes the line simple: the glance only ever replaces the bare keyguard. So every re-front needs a
settled read that shows nothing resumed; when unsure, wait and look again - an A that lasts as long as the doubt,
never a B. Rev 4 ranked screens ("must win" or not); rev 5 needs no ranking while Android is locked: what is resumed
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
| `call` - our call | `OngoingCalls.hasLiveCall` (our `KidInCallService`) | the call ends; `CallsEnded` shows the glance (`PinLockState.kt:208-212`, dispatched `PinLockRuntime.kt:879`) |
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

**Rev 5's additions to the signals** (the push signals checked for §5.2):

| Signal | What it tells | Needs | Usable? |
|---|---|---|---|
| `KeyguardManager.addKeyguardLockedStateListener` (API 33) | the keyguard locked state changing - "showing", which per its docs includes "occluded by an activity" [docs `KeyguardManager#isKeyguardLocked`] | `SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE`, `protectionLevel="signature\|role"` [aosp14 `core/res/AndroidManifest.xml:4983-4984`] | no: a permission a device owner can't hold, and it can't tell occluded from bare |
| `KeyguardManager.addDeviceLockedStateListener` (36.1) | the device locked state | the same permission [docs] | no, as above |
| `ActivityManager.addOnUidImportanceListener` | a uid's importance changing | `@SystemApi`, `PACKAGE_USAGE_STATS` [aosp14 `core/java/android/app/ActivityManager.java:4250-4256`] | no: not public SDK; and a uid's importance is not what is in front of the keyguard |
| `UsageStatsManager.registerAppUsageObserver` / `registerUsageSessionObserver` | usage time per package | `@SystemApi` (rev 2 §3) | no |
| The glance's `onResume`, `onTopResumedActivityChanged`, `onWindowFocusChanged`, `onTrimMemory(UI_HIDDEN)` | our own front only | none | push for the glance's own loss and return; nothing while the glance is stopped |
| `ACTION_SCREEN_ON`/`OFF`, `USER_PRESENT`, the power broadcasts | the screen, Android's unlock, a plug change | none | push, coarse (kept) |
| Telecom / our `InCallService`, the listener | a call, a ring, an alarm notification | held | push about the world, not the front (kept as guards, §7.4) |

## 5. Can Android's bare lock screen come to the front without us seeing it? (rev 5, the owner's worry)

The question, in the owner's words: "can Android's bare lock screen come to the front without us seeing it in code -
e.g. when a call ends?" The answer is yes - there are moments no callback tells any app about - and each has a cover
in rev 5. Below, every way the bare keyguard can become what is visible on 14-17 with Android's PIN, the kiosk and
Device Owner; for each the signal we get, what rev 5 does, and where there is no callback.

### 5.1 Every way, one by one

"Push" = a callback reaches our code at once. "None" = no callback reaches any non-system app. Worst case = with usage
access on, rev 5 as designed.

| # | How the bare keyguard comes up | Signal | Rev 5 does | Worst case (A) | Evidence |
|---|---|---|---|---|---|
| K1 | **Something not `showWhenLocked` starts over the glance**: `BlockedAppActivity` at a refused start (Unihertz's charging dialog), an allowed app's ordinary activity, one of ours. The keyguard un-occludes, WM's sleep token pauses and stops it | push: the glance's `onPause`/`onStop`; then the events: the cover's RESUMED, PAUSED, STOPPED | reads at the pause, re-fronts once a read settles on "nothing resumed" (200 ms at the latest, as today) | ~0.2-0.3 s per start [meas]; ~3.25 s in the exception's window (§7.7) | [meas] 14, 16; [aosp14] `KeyguardController.java:538-545`, [aosp16] `:579-586` |
| K2 | **A `showWhenLocked` cover goes over the glance** (a call screen, SOS, the emergency dialer, an alarm, an alert, an allowed app's own screen, a dream) - not the bare keyguard | push: pause/stop; the events name it | left alone; the poll starts (K3) | none while it is in front | [meas] §6.1 |
| K3 | **A cover leaves while the glance is stopped, and WM resumes the glance** (its task is next): the usual case | push: the glance's `onResume` | nothing to do | none | [meas] 14 and 16: SOS closing, the dialer's Back, the timer's Stop, a call's End call (§6.2, §6.5) |
| K4 | **A cover leaves while the glance is stopped, and the next task can't show over the keyguard** (a blocked start's task between - C26) | **none**: the glance stays stopped and hears nothing; Telecom, the listener and the broadcasts say nothing about it | **the poll** (§7.6): usage events every 0.5-2 s while yielded with the screen on; it sees the cover's PAUSED/STOPPED with no RESUMED after it and re-fronts | one poll interval + the re-front: ~0.8 s in a yield's first minute, ~2.3 s later (Q9) [estimate] | [meas] 14, 2 of 2 (§6.5); today: A until the screen goes off |
| K5 | **A call ends** (the owner's example). Our call: `KidInCallService` tells us (`CallsEnded`, `PinLockRuntime.kt:871-876`); our `InCallActivity` finishes and WM resumes the glance (K3) - or K4 if a task that can't show is next. The system dialer's call: no callback of the end to us (`BootHome.callMayHaveEnded`'s comment, `PinLockRuntime.kt:774`); WM resumed the glance at End call [meas, 16]. A VoIP call: the listener's notification goes (`VoipEnded`) | ours and VoIP: push; the system dialer's: none, only K3's resume | the call is a guard only until a read settles (§7.4); after it, as K3/K4; `CallsEnded`/`VoipEnded` start the glance only through §7.5's input | as K3 (none) or K4 | [meas] C1 and C2 on 16; K4 after a call [assumed]: rows E7 |
| K6 | **A cover leaves while the screen is off** (16's SOS closes ~20 s after its start; a call ends in the dark) | none while dark; push at the wake (`ACTION_SCREEN_ON`) | the `ScreenOn` backstop reads first: nothing resumed -> the glance (§7.5); the screen-off's lock-up had skipped only for a cover that may show (§7.5) | the wake's first ~0.3 s [estimate] (the glance's start and first frame) | [code] `PinLockState.kt:186-192`; [assumed] row E10 |
| K7 | **Our own start of the glance refused or dropped**. Background starts: a device owner is exempt (`"Device Owner"`, [aosp14] `BackgroundActivityStartController.java:340-346`, [aosp16] `:1125-1127`), and so is the home app ([aosp14] `:220-223`, [aosp16] `:1104`). Lock task: our package is always on the list. A start can still throw (caught: `show` returns `false`, `PinLockRuntime.kt:1533-1557`) or return without an activity coming up | a throw: push (in our code); a silent drop: none | **the confirm** (§7.6): after each start the glance must resume within 1 s; if not, a read - nothing resumed -> one more start, inside the loop bound | ~1.3 s per lost start, at most the loop bound's three; then until the screen goes off | [aosp] for the exemptions (14, 16); 15 and 17 [assumed]; a silent drop not produced (unit tests) |
| K8 | **Our process dies** (a crash, the system kills it) | none until the process starts again | `ProcessStart` shows the glance with the screen on (`PinLockState.kt:162-172`); the sticky services bring the process back (`CommandListenerService.kt:197`); the crash guard bounds repeats | until the restart [assumed: about a second; longer if Android backs the restart off] | [code]; row E11 |
| K9 | **SystemUI restarts** (its crash): the new SystemUI isn't told the keyguard is occluded and draws its keyguard *window* over the still-resumed glance | **none**: no activity changes, so no lifecycle call and no usage event; at most the glance's window loses focus [assumed] | nothing it can tell apart from the pad, a dialog or the power menu (a window, §3 C16-C21) | until the occlusion changes: the glance's next loss and resume, or the next screen-off and wake [aosp read] | `docs/notes/launcher/lock-and-glance.md`, "A SystemUI restart under the glance" (AOSP `KeyguardServiceDelegate`, `KeyguardController`); seen in the 16 image's SystemUI crash loop (2026-11-17); row E2 |
| K10 | **A user switch** | - | n/a: a Vibb phone has one user; adding users is a hardening switch (`server/Hardening.kt:16`, `DISALLOW_ADD_USER`), and the switcher is out of reach under lock task with the shade disabled | - | [code] |
| K11 | **Boot**: before the first unlock Android asks for its PIN on its own screen; the glance isn't `directBootAware` (`AndroidManifest.xml:214`) and usage data isn't readable then (§12 item 5) | - | as today: the boot cover (`BootCoverActivity`, `directBootAware`, `AndroidManifest.xml:231-233`); after the first unlock our lock is UNLOCKED | by Android's design: its PIN after a restart | [code] |
| K12 | **A window over the keyguard**: our ask's PIN pad (the bouncer), the power menu, the assistant if a window, the volume panel, a heads-up, a crash dialog; the shade is disabled while LOCKED | focus only (windows aren't activities; no usage event) | nothing: the bare keyguard isn't what shows, or it is the PIN pad the kid asked for (ours, kept: §7.9 row 14); a dropped pad is today's `askRecoveryDue`/`padDropRetryDue` (`AndroidLockPlan.kt:127-157`) | - | [meas] the shade, a crash dialog (14, 16); the pad and the assistant [assumed]: rows E3, E6 |
| K13 | **A dream while charging**: a dream occludes the keyguard (`mOccluded = mShowingDream \|\| occludedByActivity`, [aosp14] `KeyguardController.java:676-678`) - a cover, not the bare keyguard | push (the glance's pause/stop) if it starts over the glance [assumed]; while dreaming the screen counts as on [assumed] | left alone; when it ends, K3 or K4 (the poll runs at its slow pace) | as K4 | [aosp14]; whether lock task and the phone's setting allow a dream at all [assumed]: row E4 |
| K14 | **Android locks again with the screen on** | - | no such path outside K9: a relock is `lockNow`, which turns the screen off, and the screen-off's lock-up runs (`PinLockRuntime.kt:538-549`) | - | [code]; [assumed] for OEM paths |
| K15 | **The screen-off fade** from an unlocked app (C23), **every re-front's own gap** (C24) | - | the platform's; no app hears the press first | ~0.3-0.4 s; ~0.2-0.3 s [meas] | rev 4 §3 |
| K16 | **The loop bound reached** (§7.8) | - | by design: a cover that keeps coming back faster than every 2 s wins after three re-fronts | until the screen goes off | - |
| K17 | **Events late** (the first reads after a boot, a mass unsuspend) | the read stays unsettled | leave and look again (never a blind re-front) | as long as the lag: 40 of 41 covers read within 97 ms, one +216 ms after a boot; 17 s seen under a mass unsuspend (139) | [meas] |

So: where a callback exists (K1, K2, K3, K5 ours) the rule runs at once. Where none exists, rev 5 adds the three
looks that make the gap bounded - **the poll** (K4, K13), **the confirm** (K7) and **the wake's read** (K6). What stays
with no signal at all is K9 (a SystemUI restart) and K8 (our own death), both rare and both bounded by the next screen
cycle or the restart.

### 5.2 Is there a push signal instead of a poll?

No, not for an app that isn't part of the system image (§4's rev 5 table): Android tells an app about its *own*
activities (lifecycle, top-resumed, focus), the screen, the unlock, calls and notifications - never that another task
left, nor that the keyguard became un-occluded. The keyguard listeners need `SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE`
(`signature|role`, [aosp14 `core/res/AndroidManifest.xml:4983-4984`]) and report the locked state, which stays "showing"
while occluded [docs `KeyguardManager#isKeyguardLocked`]. The usage and uid observers are `@SystemApi`
([aosp14 `ActivityManager.java:4254-4256`]; rev 2 §3). An accessibility service would see windows, but is ruled out
(the owner; restricted settings). So a cheap pull - usage events, only while it can matter - is the only way; §7.6
gives its triggers and cost.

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

### 6.4 Still for the Jelly (rev 2's J rows, unchanged; release build, no probe)

| Row | Command | Read |
|---|---|---|
| J1 | `adb shell cmd package query-activities --components -a com.android.systemui.action.LAUNCH_EMERGENCY`; the same for `android.intent.action.DIAL_EMERGENCY`; `adb shell settings get secure emergency_gesture_enabled` | Unihertz's SOS and dialer packages |
| J2 | plug in and unplug with the glance in front, then `adb shell dumpsys usagestats -c android com.agui.settings me.vibb.launcher \| grep -E "ACTIVITY_(RESUMED\|PAUSED\|STOPPED)" \| tail -30` and `adb shell dumpsys window \| grep -E "mCurrentFocus\|ChargingDialog"` | is `ChargingDialog` an activity (then it joins `notSos`) or a window |
| J3 | the owner's "yes" (Q4): only with a cancel or a hold before any call, the owner holding the phone. The gesture, cancel at once, then `adb shell dumpsys usagestats -c <J1's package>` | its class; countdown or hold |

## 7. The design (rev 5)

### 7.1 One rule

With usage access on, while our lock is LOCKED and the screen is on, after the glance lost the front:

1. **Android open** - leave (`USER_PRESENT` seen) or wait once, then the relock backstop. Unchanged
   (`RefrontPolicy.kt:226-238`, `:272-275`): it guards the PIN, not the face.
2. **Ours** - the pad's ask and its settle, one of our own starts in flight, one of our screens resumed: nothing
   (`androidLossOurs`, `RefrontPolicy.kt:180-184`).
3. **Is the bare keyguard in front, settled?** (§7.2) **Yes -> the glance** (inside the loop bound, §7.8). **No** - a
   cover is resumed, a guard is open (§7.4), or the read hasn't settled -> **leave it, and look again when it leaves**
   (the glance's resume ends it; else the poll, §7.6).

**The exception** (§7.7): a "yes" within 3 s of a screen-on that no power change explains waits for the window's end
and reads again before the glance comes back.

**Without usage access**: today's code, unchanged (§7.12).

No package list decides anything here: what is resumed over Android's locked keyguard is, by Android's own rule
(`showWhenLocked`, a call, an alarm, the emergency screens), something that may show there, and the owner leaves all of
it alone. One platform class is named to save time: `BlockedAppActivity` can never show over the lock (§7.2). Package
names stay only for logs and for the places Android is open (§7.5).

### 7.2 Reading the front

Pure `lock/FrontRead.kt`: `frontOf(events, anchor, ownClasses) -> Front`, folded over usage events (RESUMED, PAUSED,
STOPPED) in Android's order. Rev 4's anchor and settle rules are kept as they are (§13.2, rev 4 §7.3: the glance's last
PAUSED with no RESUMED of it after - on 16 also the PAUSED at STOPPING, on 14 our STOPPED when no PAUSED is read; a read
is settled when it holds the anchor and every activity change up to our STOPPED; an empty read with the access on is
unsettled).

| `Front` | When | Rule |
|---|---|---|
| `BARE_KEYGUARD` | settled, and every activity RESUMED after the anchor has its PAUSED or STOPPED after it (or none resumed) - or the only one resumed is `android/com.android.internal.app.BlockedAppActivity`, which isn't `showWhenLocked` and pauses itself 12-430 ms after its RESUMED [meas]; naming it saves that much of Android's lock (the inventory's note) | the glance (§7.1 step 3) |
| `COVER(pkg, cls)` | settled, and an activity that isn't ours is RESUMED with no PAUSED/STOPPED after it - a floating one over the glance included (the glance only paused: rev 4 §6.5, L6) | leave it |
| `OURS` | one of our `showWhenLocked` screens is resumed (`PinLockActivity`, `VoipWakeActivity`, `calls.InCallActivity`) | nothing |
| `UNSETTLED` | the read doesn't hold the anchor's follow-up | leave it, read again in 250 ms |
| `NO_ACCESS` | usage access off (read before and after the query, as `AppGroupUsage.kt:110-117`) | today's code |

The runtime keeps the front between reads: each read asks from the last read's newest stamp less 1 s (deduplicated
by stamp, class and type), so a cover resumed an hour ago (a dream, a long call) is still known without a long query.
Reads run on the read executor, never on main (rev 4 §7.3: `queryEvents` takes `mLock` and may read from disk). A
check that would re-front asks for one more read and re-fronts only if it still says `BARE_KEYGUARD` (rev 4's fresh
read before a re-front, kept).

### 7.3 When the rule runs

- the glance's pause or stop: a read at once, then every 250 ms while unsettled; the check as soon as a read settles,
  200 ms after the loss at the latest (`PAUSE_REFRONT_MS`; rev 4's §7.5, now part of the rule) - an unsettled read at
  that time leaves it;
- a cover resumed less than 1 s ago: read again every 250 ms (an activity that can't show over the lock pauses
  itself within ~0.4 s of its RESUMED [meas]), then the poll's pace;
- the poll, while yielded with the screen on (§7.6);
- a guard's end (§7.4): a call ended, the alarm's or VoIP's notification went, the emergency flow's screen read;
- a power change's late stamp: the screen-on is now tagged, so the exception's wait ends and the rule runs at once
  (§7.9 row 10);
- the screen-on, and after each of our own starts (§7.5, §7.6).

### 7.4 The world signals as guards

Telecom, our `InCallService`, the listener (a clock's or an app's ringing alarm, a VoIP ring) and the glance's own
Nødsamtale know of a screen before its activity resumes: the listener had the clock's ringing post 208-217 ms before
its screen resumed, Telecom read in-call 2 ms after the glance's pause [meas]. So each holds the glance back from its
edge until a read *after the edge* has settled - at most 2 s (`GUARD_MS`); the Nødsamtale tap until a read shows the
dialer's or Telecom's activity resumed, at most today's 2 min. After that only the front decides: a ringing alarm's
notification stuck after its screen closed no longer keeps Android's lock up for 15 min, and a call whose screen is
gone gets the glance (our call screen is put back on top at the glance's resume, as today:
`PinLockState.kt:194-198`).

### 7.5 Our own starts: one input

Every start of the glance asks one pure function, `glanceStartAllowed(front, guards, androidLocked, lockedBefore)`:

- **Android locked** (our lock LOCKED before this start): allowed when the front is `BARE_KEYGUARD` or `OURS` and no
  guard is open. A `COVER` -> no start: the rule brings the glance once it leaves. `UNSETTLED` -> wait for a settled
  read (§7.3); still unsettled at the start's deadline -> no start (the next trigger looks again).
- **Android open** (the LOCKED edge from UNLOCKED: the screen-off's lock-up while the kid was in an app, a parent's
  remote lock, a rule's time-rule screen): allowed, as today, unless a guard is open (calls, as today's
  `systemCall`/`callLive`) or the front is in the **emergency set** - the system handlers of
  `ACTION_LAUNCH_EMERGENCY`, `DIAL_EMERGENCY` and `com.android.phone.EmergencyDialer.DIAL` (`server/AppEnforcer.kt:177-190`,
  `calls/EmergencyDialer.kt:26`), the cell broadcast receivers (`HelperKind.CELL_BROADCAST`, `AppEnforcer.kt:880-888`)
  - or an app with a ringing alarm's full-screen intent posted now (`ringingAlarmShape`, `RefrontPolicy.kt:352`). With
  Android open any app is resumed, so this is the one place a name is needed: those screens show over the lock once
  Android locks, and the owner leaves them alone. The clock's ringing screen keeps its re-sends as well (§7.9 row 28).
- **The screen off**: everything sleeps in the dark, so a read then says "nothing resumed" whatever was in front; the
  front used is the last one read before the screen-off (a notice wake or a remote lock in the dark never starts the
  glance over a cover that was up when the screen went off). The wake's read decides afresh (K6).
- **Without access**: each start's own inputs, as today.

The starts it governs - rev 4's two and the five rev 4 left out:

| Start | Where | Today's own gate | Rev 5 |
|---|---|---|---|
| the screen-off lock-up | `PinLockRuntime.kt:538-569`, `LockUpPlan.kt:32-36` | a call, `lockOnTop` | + the input; a skip keeps `lockOnTop` false, so the wake's backstop looks again |
| the `ScreenOn` backstop | `PinLockState.kt:186-192` | resumed, `faceOnTop`, a call, VoIP | + the input from a fresh read at the wake (K6) |
| `CallsEnded` (new to 144) | `PinLockState.kt:208-212`, dispatched `PinLockRuntime.kt:876` | LOCKED | + the input: at a call's end its screen is ours or gone; an SOS app's call that ends back on its own screen keeps it [assumed] |
| `VoipEnded` (new) | `PinLockState.kt:232-239` | `otherScreen` (calls, the emergency flow, an alarm) | + the input (`otherScreen` has no SOS, no alert) |
| `RemoteLock` (new) | `PinLockState.kt:214-219` | a call, VoIP | + the input: never over a cover; the glance comes when it leaves |
| the notice wake (new) | `PinLockRuntime.kt:1398-1428`, `NoticeWakePlan.kt:56` | `NoticeBusy` (calls, VoIP, the emergency flow, an alarm) | + the input: a wake for a notice never starts the glance over SOS or an alert |
| `VoipRinging`'s card and wake | `PinLockState.kt:223-229` | `otherScreen`, the platform ring | + the input |
| the time rule (new): `TimeRuleShown`, a rule boundary's time-rule screen | `PinLockState.kt:241`, `TimeRulesRuntime.kt:440-444`, `ui/LockActivity.kt:673-677` | Android locked: waits for the unlock (`KeyguardCover.afterAndroidUnlock`) | + the input; with Android open the boundary's start waits while the front is in the emergency set |
| `ProcessStart`, `showIfLocked`, Home's locked resume | `PinLockState.kt:162-172`, `PinLockRuntime.kt:1491-1494`, `ui/HomeActivity.kt:541` | a call, VoIP | + the input when a read is possible (a new process after a crash during an SOS) |
| the re-front itself | `PinLockRuntime.kt:1789-1797` | the rule | the rule (§7.1) |

### 7.6 The safety net: the poll and the confirm

**The poll** (K4, K13): while the screen is on (`isInteractive`), our lock LOCKED, Android locked, the access on and the
glance not resumed, one read every **0.5 s for the first 60 s** of the yield, then every **2 s** (Q9; today's yield
already rechecks every 2 s, `EXEMPT_RECHECK_MS`, `RefrontPolicy.kt:190`), plus 250 ms while unsettled. It stops when
the glance resumes, the screen goes off or Android opens. Each poll is the rule (§7.1) - so it re-fronts only on a
settled `BARE_KEYGUARD`, never over a cover; while a cover is resumed it does nothing but read.

Cost: one `queryEvents` of the last seconds (median 1 ms, p99 6-19 ms [meas]) and a handler post - no wake lock, no
alarm; with the screen on the CPU is awake anyway. At 0.5 s that is ~0.2 % of one core for the first minute, at 2 s
~0.05 % [estimate from the measured query]. A yield lasts as long as its cover: seconds for SOS (~20 s on 16), minutes
for a call or an alarm (at most 15 min of a ring), hours only for a dream on a charger [assumed: whether dreams run
under the kiosk, row E4] - about 1,800 reads (~2 s of CPU) an hour. During a call the proximity sensor darkens the
screen but the phone stays interactive [assumed], so the poll goes on at 2 s; a call keeps the CPU awake anyway.

**The confirm** (K7): after each of our starts of the glance with the screen on, the glance must resume within
`CONFIRM_MS` = 1 s (measured resumes 205-302 ms after a re-front's start [meas]). If it didn't: a read - `BARE_KEYGUARD`
-> one more start (counted in the loop bound, §7.8); a cover -> leave it (it came in after our start); unsettled ->
read again. A start that threw (`show` returns `false`) goes the same way at once.

**The wake's read** (K6): the `ScreenOn` backstop asks the input from a fresh read (§7.5), so a cover that left in the
dark leaves no Android lock behind.

### 7.7 The exception: the SOS gesture's window after a power-button wake

Kept from rev 4 (Q6), now the only timing rule with the access on: a `BARE_KEYGUARD` read within the window (3 s from
the raw `lastScreenOnElapsed`) of a screen-on that isn't a power change's wake (`screenOnPowerWake`, the (4i) tag,
`RefrontPolicy.kt:728-752`) waits for the window's end + 250 ms, then asks a fresh settled read: still `BARE_KEYGUARD` -> the
glance; an SOS (or anything else) resumed -> leave it. Why: the gesture can still be
under way - it needs presses under ~0.3 s apart, and at that slowest pace the SOS came 1.0-1.1 s after a blocked start
at press 1 (3 of 3 on 16, 2 of 2 on 14 at 0.95-1.1 s) [meas]; a re-front in that second covers an SOS that starts in the
storage lag (R7) - lost on Google's SOS. Cost: Android's lock for up to ~3.25 s in that case (up to ~3.75 s from the
real wake, the broadcast can be ~0.5 s late) - rare: a blocked start or a cover leaving in the first 3 s after a press
with no plug change. A tagged screen-on (a plug change's wake) has no wait; a late stamp that tags the screen-on ends the
wait at once (§7.3).

### 7.8 One loop bound

Rev 4's cap (2 per screen-on) and per-plug budgets (3 per power change, 4 changes: `FaceRefronts`,
`RefrontPolicy.kt:75-151`) become one bound: a re-front (or a confirm's retry) after which the glance stays resumed for
less than `STABLE_MS` = 2 s counts; after `LOOP_BOUND` = 3 counted in a row, no more re-fronts until the screen goes
off - or until the glance resumes by itself and stays 2 s. A cover that keeps coming back faster than every 2 s wins
after three tries (A until the screen goes off, never a loop); the owner's three plug-ins on one screen-on (rc.6 log)
each find the glance held for seconds in between, so each is re-fronted. Q10.

### 7.9 The 34 rules (the inventory, verified against the code at b0b1bf49a)

Verdicts are for a phone with usage access on; without it every row runs as today (§7.12). DROP = removed;
ONLY-WITHOUT-ACCESS = not used with the access; SIMPLIFY = kept in a simpler form; KEEP = as today. RP =
`lock/RefrontPolicy.kt`, RT = `lock/PinLockRuntime.kt`, ST = `lock/PinLockState.kt`.

| # | Rule (file:line) | Verdict | Why (one line) |
|---|---|---|---|
| 1 | `androidLossStep` (RP:272-280) | SIMPLIFY | screen off and Android open/wait first as today, then ours, then "bare keyguard, settled?" (§7.1) - the fresh-loss and cap rows go (rows 11, 12) |
| 2 | `relockBackstop`, `AndroidWait`, `faceStep`, the sleep check (RP:237-238; `AndroidLockPlan.kt:82-90`; RT:794-803) | KEEP | guards the PIN (Android open with no `USER_PRESENT`), not the face |
| 3 | `exemptYield` `call` / `system_call` (RP:242-243) | SIMPLIFY | a guard until a read after the call's edge settles (§7.4): Telecom knows before the call screen resumes |
| 4 | the emergency flow, 2 min (RP:244; RT:1068-1071, :1823-1828) | SIMPLIFY | a guard from the Nødsamtale tap until a read shows the dialer's or Telecom's screen (at most 2 min) |
| 5 | the alarm yield: the listener's ring (RP:456-458) and the 3-min `AlarmManager` window (RP:310-327) | SIMPLIFY | the ring is a guard (~210 ms ahead of the screen); the 3-min window is not used with the access |
| 6 | the `voip` yield (RP:248) | SIMPLIFY | a guard; `voipPlatformRing` and its grace (`VoipCallPlan.kt:255-258`, RT:966-990), the ring card stay; the call screen's reopen once per call (§7.11) |
| 7 | SOS by timing: `sosGestureLikely`, `sosMarkAtPause`, `noteProbableSos`, `SOS_PAUSE_GRACE_MS`, `SOS_FLOW_MS`, `sosMarkKept`/`LogDue`, `sosFlowNow` (RP:607-666; RT:1720-1729) | ONLY-WITHOUT-ACCESS | the events name SOS; the exception (§7.7) is its only remnant |
| 8 | `narrowForSos` / `LockTaskChrome.sosYield` (RT:1731-1740, called at RT:1773) | DROP | dead as the face: called with `sos && inputs.android == null`, and with `android == null` the check is `Stop` (RP:228), so it never narrows |
| 9 | the power tag: `powerWokeScreen`, `powerWakeTag`, `POWER_WAKE_*` (RP:695-752) | KEEP | the exception needs to tell a plug change's wake from a press |
| 10 | `powerLook` / `powerRecheck`, `POWER_RECHECK_MS`, `POWER_LOSS_*` (RP:704-779; RT:1588-1603) | SIMPLIFY | "a stamp arrived -> run the rule now" (ends the exception's wait); no mark to clear, so C6's new form (rev 4 §3) can't happen |
| 11 | `FaceRefronts`: cap 2, budget 3, 4 budgets (RP:75-163) | SIMPLIFY | one loop bound (§7.8) |
| 12 | `androidFreshLoss` / B-3: rechecks never re-front (RP:277; RT:1689-1693) | ONLY-WITHOUT-ACCESS | with the access the poll's re-front on a settled bare keyguard is the fix for C26 |
| 13 | `EXEMPT_RECHECK_MS` 2 s (RP:190) | SIMPLIFY | becomes the poll (§7.6): it reads the front instead of only the world signals |
| 14 | `androidLossOurs` (RP:180-184): the open ask 2 min, its answer's 1 s settle, our own start 2 s, `ownOthersResumed` | SIMPLIFY | the ask and settle stay (the pad is a window: it may read as a bare keyguard); our own start and screens stay as lag guards; the cancelled ask's 2 min (RT:197-210) ends at a read that shows the pad's emergency dialer stopped |
| 15 | `PAUSE_REFRONT_MS` 200 ms; `pauseRefrontDelayMs` 700 ms in the window (RP:290, :617-620) | SIMPLIFY | the check runs when a read settles, 200 ms at the latest; the 700 ms is not used with the access |
| 16 | the screen-off lock-up, `lockUpStarts` (`LockUpPlan.kt:32-36`; RT:538-569) | KEEP | + the input (§7.5): Android's lock at every wake otherwise; while UNLOCKED it must still cover the kid's app |
| 17 | `lockOnTop` / `newIntentPauseKept` (`LockUpPlan.kt:66-90`) | KEEP | only skips needless restarts |
| 18 | the `ScreenOn` backstop (ST:186-192) | SIMPLIFY | starts only through the input from a fresh read (a cover that survived the dark stays; one that left gets the glance) |
| 19 | `CallsEnded`'s start (ST:208-212; RT:876) | SIMPLIFY | through the input |
| 20 | `VoipEnded`'s start (ST:232-239) | SIMPLIFY | through the input |
| 21 | `RemoteLock`'s start (ST:214-219) | SIMPLIFY | through the input |
| 22 | the notice wake, `show(wake = NOTICE)` (RT:1398-1428; `NoticeWakePlan.kt:56`) | SIMPLIFY | through the input; `NoticeBusy` (RT:1369-1379) has no SOS or alert |
| 23 | `VoipRinging`'s card and wake (ST:223-229) | KEEP | + the input; its `otherScreen` (RT:1014) lacks SOS and alerts |
| 24 | `TimeRuleShown`; the time-rule start (ST:241; `ui/LockActivity.kt:673-677`; `TimeRulesRuntime.kt:440-444`) | KEEP | + the input; with Android locked it already waits for the unlock (`KeyguardCover.kt:130-140`) |
| 25 | `ProcessStart`, `showLockLater`/`LOCK_FALLBACK_MS`, `showIfLocked`, Home's locked resume (ST:151, :162-172; RT:1491-1494; `ui/HomeActivity.kt:541`) | KEEP | fail closed after a crash, boot or update; + the input when a read is possible |
| 26 | `KeyguardCover.afterAndroidUnlock` (`KeyguardCover.kt:130-140`) | KEEP | our screens that aren't `showWhenLocked` wait for the unlock (they would un-occlude the keyguard - K1) |
| 27 | `lockTaskEntry` START_HOME / STOP_OWN (`LockTaskRoot.kt:56`) | KEEP | the lock task's root; not a front rule |
| 28 | the alarm's re-sends: `alarmScreenStep`, `screenKey`, 5 per screen-on (RP:419-521; RT:1103-1127) | KEEP | while UNLOCKED the lock-up still covers a ringing clock; the re-send brings it back |
| 29 | `CameraLock` / `KEYGUARD_DISABLE_SECURE_CAMERA` | KEEP | the owner, 2026-11-29: the camera block over the lock stays |
| 30 | `setStatusBarDisabled`, the status-bar heal, `systemHomeHealDue`, `gestureAsk*` (`StatusBarHealPlan.kt:80-146`) | KEEP | windows and Home, not the front |
| 31 | `askRecoveryDue`, `padDropRetryDue`, `askAgain` (`AndroidLockPlan.kt:127-157`) | KEEP | a dropped pad or ask (windows: no events) |
| 32 | `BootCover`, `BootHome`, the pad gate | KEEP | before the first unlock no events exist (§12 item 5) |
| 33 | `KidInCallService.retryIfHidden` 300 ms (`calls/KidInCallService.kt:193`, `:246-256`) | KEEP | our own call screen's start check |
| 34 | the `exemptYields` report (RT:1781-1786) | SIMPLIFY | counted by class (cover, guard, ours, the exception) |

**Counts: DROP 1, ONLY-WITHOUT-ACCESS 2, SIMPLIFY 16, KEEP 15** (34). Parts of rows 5 and 15 (the 3-min alarm window,
the 700 ms grace) are also unused with the access. The inventory's draft said ~9 fallback-only and 2 drops: with every
start through one input (§7.5), rows 18-22 are simplified rather than kept, and the timing pieces collapse into rows 7
and 12; the second draft drop (the package lists for the decision) is not a row: the lists stay for logs, the
emergency set (§7.5) and the clock's re-sends.

### 7.10 Usage access required on every phone (server; the owner's Q1 (b))

- `server/src/setup_status.rs:255-266`: the `usage_access` step's `When::AppGroups` becomes `When::Always`; still
  `Required`, `Count`, `Action`, its feature `app_groups` (the warning at the app groups' choice stays). Its row is
  the undone step's one orange line on the phone's page; the (i) holds `why` and `how`
  (`server/templates/device_setup.html:95`).
- `contracts/core/setup_steps.json:14`: `"when": "always"`, and its cases (`:100-102`: "App usage data off and no group
  with a limit: doesn't apply" becomes missing) - in the same commit as the server (root `CLAUDE.md`, contracts).
- The phone already reports it (`time_state.usage_access`, `setup_status.rs:887-890`); no launcher change for the step.
- Copy, checked against "Words in the UI" (the name is unchanged; only `why` changes):

| Key | nb | en |
|---|---|---|
| `setup.step.usage_access` (the line) | Data om appbruk | App usage data |
| `setup.why.usage_access` (the (i), new) | Låseskjermen og appgruppene trenger den. | The lock screen and the app groups need it. |
| `setup.how.usage_access` (the (i), unchanged) | Slå på Vibb One. Grå bryter: trykk på den, OK, så Appinfo › ⋮ › Tillat begrensede innstillinger. | Turn on Vibb One. Greyed switch: tap it, OK, then App info › ⋮ › Allow restricted settings. |

  Rev 4's proposed (i) line ("Med denne på kjenner låseskjermen igjen Nød-SOS og nødvarsler.") is dropped: it
  explained more than the parent needs. Nothing on the kid's phone.

### 7.11 What changes in code (for the build)

- New pure `lock/FrontRead.kt` (`frontOf`, the incremental fold) and `lock/GlanceStart.kt` (`glanceStartAllowed`, the
  emergency set's match); `RefrontInputs` gains `front` (default `NO_ACCESS`, so every test of today holds) and
  `guardOpen`; with `front != NO_ACCESS`, `androidLossStep` takes §7.1's step 3 and skips rows 7, 11's budgets, 12 and
  15's 700 ms.
- `PinLockRuntime`: the read executor (one in flight, coalesced) started at the glance's pause/stop, at a guard's end, at
  the screen-on and by the poll; the poll's two paces; the confirm after every `show`; the loop bound replacing
  `faceRefronts` with the access on; each start site of §7.5's table asks `glanceStartAllowed`; `narrowForSos` and
  `LockTaskChrome.sosYield` deleted (row 8).
- VoIP (risk 8): `showVoipCall`'s reopen (`PinLockRuntime.kt:515-525`) at most once per call per screen-on while
  Android is locked; if the read after it says `BARE_KEYGUARD` (the app's call screen can't show over the lock), no
  more reopens while LOCKED - the glance stays, the call goes on, its screen comes after the unlock. Without this the
  rule and the reopen would take turns until the loop bound.
- The comment at `RefrontPolicy.kt:589-592` ("usage events need a permission a device owner can't grant itself") is
  corrected.
- Logs: `AndroidLock: front: <class>` (the package for covers and the emergency set), `front: unsettled (<n> reads)`,
  `poll: <n> reads, <s> s`, `confirm: no resume, again`, `loop bound reached`. Events are held for one check, never
  stored or sent (139 D11).
- Tests: `FrontReadTest` from §6's recorded event lists (14 and 16): each class, the anchor on both, 16's PAUSED at
  STOPPING, a floating cover, an incremental read across a long cover, an empty read; `GlanceStartTest`: each start of
  §7.5 with a cover, the bare keyguard, ours, unsettled, Android open with the emergency set; `RefrontPolicyTest` and
  `PowerGlanceTest` rows: every row of today with `NO_ACCESS` unchanged; the exception's wait and its end by a late
  stamp; the poll's re-front only on `BARE_KEYGUARD`; the loop bound; the confirm's retry; the VoIP reopen once.

### 7.12 Without usage access

Before the step is done (or if it is turned off), every rule runs as at b0b1bf49a: the timing yield, the (4i) tag and
look, the cap and budgets, the 2 s rechecks that never re-front, each start's own gate. No new heuristic (the owner,
2026-11-29): rev 4's Q8 (the must-win screen over Android's lock) and rev 4's Q7 without the access fall away. So a phone
without the access keeps today's holes - rev 4 §5's "Today" column (§13.2): SOS covered with a cable change near press
1 and after a blocked start with a late stamp (B), our lock-up over SOS, the dialer or an alert (B), an alert over a
lit glance (B), Android's lock until the screen goes off after an untagged blocked start or a cover leaving into the
keyguard (A) - until the parent does the step its orange line asks for.

## 8. What remains (rev 5, usage access on)

| # | What | Kind, how long | How often | Why it stays |
|---|---|---|---|---|
| R1 | The screen-off fade from an unlocked app (K15) | A, ~0.3-0.4 s | every screen-off from an app | no app hears the press first (59d §6b) |
| R2 | Every re-front (K1) | A, ~0.2-0.3 s [meas]; shorter when the read settles before 200 ms (~0.05-0.1 s [estimate]) | each blocked start - on the Jelly each plug change in the dark | the keyguard un-occludes the moment a screen that can't show over it comes up |
| R3 | The exception (§7.7) | A, up to ~3.25 s (3.75 s from the real wake) | rare: a blocked start or a cover leaving in the first 3 s after a press, no plug change | the SOS gesture may still be under way |
| R4 | A cover leaves into the keyguard (K4) | A, one poll interval + the re-front: ~0.8 s in a yield's first minute, ~2.3 s after (Q9) [estimate] | rare: a task that can't show between (C26: seen after an SOS that followed a blocked start, 14) | no callback exists (§5.2) |
| R5 | Events late (K17) | A, as long as the lag | not seen idle (40 of 41 within 97 ms, one +216 ms after a boot); 17 s under a mass unsuspend (139) | unsure leaves it |
| R6 | Our start dropped (K7) | A, ~1.3 s per lost start, three at most | not seen (a device owner and the home app are exempt from background-start limits) | a silent drop has no signal; the confirm finds it |
| R7 | The loop bound (K16) | A, until the screen goes off | a cover back faster than every 2 s, three times | a bound against a loop |
| R8 | Our process dying (K8) | A, until the process restarts [assumed ~1 s] | rare; the crash guard | nothing of ours runs |
| R9 | **SystemUI restarting (K9)** | A, until the glance's next loss and resume or the next screen cycle [aosp read] | rare: SystemUI's crash (seen as a crash loop on the 16 image below 20 % battery, a Google bug) | its keyguard is a window over a still-resumed glance: no activity changes, no signal |
| R10 | **The one B left**: an SOS whose start falls inside the storage lag before a re-front, on a tagged screen-on or after the window (rev 4's R7) | **B**, the SOS covered - lost on Google's SOS, Vibb can't undo it (rev 4 §6.5) | rare: the gesture's last press less than one lag (~0.1 s idle, measured 20-97 ms) before a blocked start's re-front on a plug-change wake | the read can't hold an event not yet stored; the fresh read before a re-front removes only the read's age |
| R11 | A cover leaving in the dark (K6) | A, the wake's first ~0.3 s [estimate] | 16's SOS closes ~20 s after its start; a call ending with the screen off | the glance needs a start and a frame after the wake's read |
| R12 | 15 and 17 not measured | - | - | no image here; the AOSP paths (usage events, the sleep token, the background-start exemptions) read the same on 14 and 16 |

**Without the access**: today's holes, unchanged (§7.12).

### 8.1 The inventory's open risks, answered

| Risk | Answer |
|---|---|
| (1) the glance when our ask's pad shows; Back from the pad's emergency dialer | the ask and its settle stay ours (row 14): a pad that reads as a bare keyguard is never covered. Back from the dialer: WM resumed the glance (2 of 2, rev 4 §6.1); if it doesn't, the dialer's STOPPED ends the cancelled ask and the rule runs. Whether the pad pauses the glance [assumed]: row E6 |
| (2) SystemUI restart | K9 / R9: no signal; A until the next occlusion change or screen cycle. Row E2 measures it |
| (3) the assistant | under lock task it may not start at all [assumed]; an activity -> a cover, left alone (the owner's rule); a window -> no loss (K12). Row E3 |
| (4) a dream while charging | a cover (it occludes the keyguard, [aosp14] `KeyguardController.java:676-678`), left alone; its end is K3/K4. Whether it runs under the kiosk, and the poll's hours on a charger: row E4 |
| (5) an allowed app's own screen over the lock | left alone (the owner, 2026-11-29) - the rule needs no list |
| (6) a start that isn't `showWhenLocked` behind the keyguard always pauses and stops itself? | yes by AOSP: the keyguard's sleep token while un-occluded ([aosp14] `:538-545`, [aosp16] `:579-586`); measured for `BlockedAppActivity` (12-430 ms). Row E5 for an ordinary app |
| (7) rows 19-23 (the five starts not in rev 4) | §7.5: one input for all |
| (8) the VoIP call screen bounce | §7.11: the reopen once per call per screen-on; the loop bound behind it. Row E8 |
| (9) a press-SOS from the dark tagged by a plug change (C5) | the read names the SOS (38-84 ms after the pause, 120-170 ms before today's re-front, 4 of 4 [meas]): a cover, left alone. R10 is what stays |
| (10) Android 15 and 17 unmeasured | R12; marked per claim in §9 |
| (11) the first reads after a boot | up to ~0.2 s per query, one cover read at +216 ms [meas]: unsettled leaves it (R5); before the first unlock there are no events and no glance (K11) |

### 8.2 Rows to settle the rest

Emulator, Android 14 (`compat34`) and 16 (`jelly36`) only (17 isn't runnable here), with the build's debug APK, usage
access on unless the row says otherwise, the battery above 20 % (`adb emu power capacity 80`), one emulator at a time:

| Row | What | Pass |
|---|---|---|
| E1 | C26 again: a blocked start, then the SOS ~0.7-1 s later, to the SOS's end (14; on 16 too) | the glance back within one poll + the re-front; `front: bare keyguard` in the log |
| E2 | SystemUI restart with the glance in front: `adb shell kill -9 $(adb shell pidof com.android.systemui)`; read `dumpsys window \| grep -E "mKeyguardOccluded\|mCurrentFocus"` every second, the glance's lifecycle in the log; then a screen-off and wake | how long SystemUI's keyguard shows; whether the screen cycle ends it; whether the glance loses focus (a possible signal for later) |
| E3 | the assistant: `adb shell input keyevent 219` and `am start -a android.intent.action.VOICE_COMMAND` with the glance in front | it doesn't start, or a cover left alone, or a window with no loss - never a loop |
| E4 | a dream: `settings put secure screensaver_enabled 1`, `screensaver_activate_on_sleep 1`, on AC power, the screen timeout | does it start under the kiosk; its events; the poll at 2 s; a tap ends it into the glance |
| E5 | an allowed app's ordinary activity started over the glance (`am start -n` of the clock's main screen) | its RESUMED, PAUSED, STOPPED; the glance back at the settled read |
| E6 | the pad: swipe up, wait, the pad's Emergency button, Back | the glance's lifecycle at the ask (paused or not); never re-fronted over the pad |
| E7 | a call's end: the emergency-callback trick of rev 4 §6.5 (an incoming call after the Nødsamtale), hang up; the system dialer's emergency call's End call | the glance back by WM or by the rule within one poll; no start over the call screen |
| E8 | the VoIP reopen with a test app whose call screen isn't `showWhenLocked` | one reopen, then the glance stays; no loop |
| E9 | the exception: an untagged blocked start 1 s after a press; a press-SOS at the slowest pace with a blocked start at press 1 | A ≤ ~3.25 s then the glance; the SOS left alone |
| E10 | Google's SOS hold screen (16), a power press, a wake ~5 s later and ~25 s later | the lock-up skipped; at the first wake the SOS (if it survived the dark) or the glance; at the second the glance (the backstop's read) |
| E11 | our process killed with the glance in front (`am kill` is refused for the foreground; `kill -9` of the pid) | how long until the glance is back |
| E12 | usage access off (`appops set ... GET_USAGE_STATS ignore`): §6cl's rows 1o-a..f | today's results, unchanged |

On the Jelly (Android 16, release build, the owner's OK for each): **J1-J3** (rev 4 §6.4, kept); **J4** a plug-in and an
unplug in the dark with the access on - the glance back fast, no SOS line; **J5** a call from Telefon 2, answered and
hung up with the phone locked - the glance back (the owner's example), `dumpsys usagestats` around it; **J6** the
usage-access switch on 16 after a self-update (the restricted-settings path, `139-app-groups.md:746-749`); **J7** a
long call held to the ear - the poll's log lines (is the phone still interactive with the proximity sensor dark).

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

Rev 5's claims, per version:

| | 14 | 15 | 16 | 17 |
|---|---|---|---|---|
| The keyguard's sleep token while un-occluded (bare keyguard = nothing resumed) | read [aosp14 `KeyguardController.java:538-545`] + [meas] | [assumed] | read [aosp16 `:579-586`] + [meas] | [assumed] |
| Background-start exemptions: device owner, home app | read [aosp14 `BackgroundActivityStartController.java:340-346`, `:220-223`] | [assumed] | read [aosp16 `:1125-1127`, `:1104`] | [assumed]; the docs list no change for direct starts [docs] |
| A dream occludes the keyguard | read [aosp14 `KeyguardController.java:676-678`] | [assumed] | [assumed] | [assumed] |
| `SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE` is `signature\|role` | read [aosp14 manifest `:4983-4984`] | [assumed] | [assumed] (the listener's docs unchanged [docs]) | [assumed] |
| A SystemUI restart leaves its keyguard over a resumed glance | AOSP `main` read (2026-11-17, `lock-and-glance.md`) | [assumed] | seen on the emulator's crash loop | [assumed] |

Every API rev 5 uses is public at minSdk 34 (`queryEvents`, `getClassName`, `isInteractive`, `isKeyguardLocked`); no
version gate.

## 10. Cost

- **Launcher**: `lock/FrontRead.kt` (~150 lines, pure) + `FrontReadTest` (~220, from §6's event lists);
  `lock/GlanceStart.kt` (~50) + `GlanceStartTest` (~120); in `RefrontPolicy` the with-access branch (~60) and the loop
  bound (~30); in `PinLockRuntime` the read executor, the poll's two paces, the confirm and the guard edges (~160) and
  the start sites of §7.5 (~40); the VoIP reopen once (~20); `narrowForSos` and `LockTaskChrome.sosYield` deleted
  (~-40); test rows in `RefrontPolicyTest`, `PowerGlanceTest`, `LockUpPlanTest` (~150). The no-access path stays as
  today's code behind `front == NO_ACCESS` - no shrink of today's rules until no phone can be without the access, which
  a required step doesn't guarantee (a parent can still turn it off). No contract or policy JSON on the launcher side.
- **Server**: the step's `When::Always`, the new `why` (nb, en), `contracts/core/setup_steps.json`'s row and cases in
  the same commit, the setup test (~20 lines).
- **On the phone**: the poll, only while yielded with the screen on - ~0.2 % of one core in a yield's first minute,
  ~0.05 % after, no wake lock (§7.6); the reads at a loss as rev 4 (about 1 ms each, at most ~0.2 s after a boot).
- **The parent**: one more required step on every phone (an orange line until done; on 15+ possibly the
  restricted-settings detour, `setup.how.usage_access`).
- **After the build**: one gate on 14 and 16 (§8.2's E rows, plus §6's rows as pass/fail with the access on and off),
  then the Jelly rows (J1-J7).

## 11. Owner questions

Answered:
- **Q1** usage access required on every phone - (b), the owner 2026-11-29 (§7.10).
- **Q2** yes, **Q4** yes, **Q5** yes (2026-11-28, kept): Q2's one re-front after a yield is now the poll's rule (§7.6);
  Q4's J3 only with a cancel or hold before any call, the owner holding the phone; Q5 no tightening without the access
  (§7.12).
- **Q3** an unsettled read leaves it - answered by the owner's rule ("leave it until it leaves"; §7.2).
- **Q6** the wait in the SOS window after a power-button wake - kept as the one exception (the owner 2026-11-29; §7.7).
- **Q7** another app's ringing alarm - with the access answered by the owner's rule (an allowed app's own screen over
  the lock is left alone; the lock-up at an UNLOCKED screen-off skips it, §7.5); without the access it falls away (no
  new heuristics).
- **Q8** without the access, the must-win screen over Android's lock - falls away (the owner 2026-11-29: without the
  access, today's behaviour).

Open - each a real choice, with the recommendation and its concrete cost:
- **Q9 - how soon the glance comes back after a cover leaves into Android's lock** (K4, no callback; the poll).
  - **(a)** every 2 s throughout (today's recheck pace): Android's lock for up to ~2.3 s after such a cover leaves.
    Cost: ~0.05 % of one core while yielded with the screen on.
  - **(b)** every 0.5 s for a yield's first minute, then 2 s: up to ~0.8 s in the first minute (most covers - SOS, the
    dialer, a timer - end within it), ~2.3 s after. Cost: ~0.2 % of one core in that minute, ~120 more reads per long
    yield; no wake lock, no measurable battery with the screen on [estimate].
  - Recommended: **(b)**.
- **Q10 - one loop bound instead of the per-plug budgets** (§7.8): three re-fronts in a row whose glance stays under
  2 s, then Android's lock until the screen goes off.
  - Cost: a cover (or a flapping cable) that comes back faster than every 2 s more than three times shows Android's lock
    until the screen goes off - rev 4's budgets allowed up to 3 per plug change and 4 changes; the owner's three
    plug-ins in 10 s (rc.6) are re-fronted each, since the glance holds seconds in between. Gain: with the access, one rule instead
    of `FaceRefronts`' budgets (kept for the no-access path), and the confirm's retries counted in the same bound.
  - Recommended: **yes**.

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

### 13.1 Revision 5 (the owner's simpler goal, 2026-11-29)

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

### 13.2 Rev 4's design and questions, as written (superseded by rev 5)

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

### 13.3 Revision 4 (the design QA of rev 3, b6676ea2a: 3H 5M 6L, all taken)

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

### 13.4 Revision 3 (the whole review, 2026-11-28/29)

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

### 13.5 Revision 2 (the design QA of rev 1, ad2a6d94f): 2H 4M 7L, all taken (section numbers are rev 2's: its §4 is §7 here, its §2.1 §12)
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

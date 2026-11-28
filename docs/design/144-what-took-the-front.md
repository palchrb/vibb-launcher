# 144 - What took the glance's front: every cover, every signal, and the classifier

Status: design rev 3, 2026-11-28/29 (PLAN 1p), branch `glance-review`. Docs only; the measurement probe that fed it is
reverted on the branch (§6). Rev 2 (b16ef8d12) had the usage-events classifier and its design QA (2H 4M 7L, §13). The
owner (2026-11-28, translated): "how precise is the data from App usage data, and how much does it improve the glance? Does it only
help for the SOS screen, and how good does it get? ... What I want is that we never see Android's lock screen and that
the glance behaves right - never over call screens or SOS or that kind of thing. Do a thorough review rather than ask
me to take a stand on big trade-offs." Rev 3 is that review: every way something comes in front of the glance on 14-17
(§3), every signal (§4), the decision with and without usage access (§5), measured on the emulator (§6), and the
whole solution with what remains (§7, §8).

Marks: **[aosp14]** / **[aosp16]** read in `android.googlesource.com` (`android14-release`, `android16-qpr1-release`;
`frameworks/base` unless named); **[sdk]** `platforms/android-37.0/data/api-versions.xml`; **[gate]**
`docs/testing/emulator.md` §6cl; **[meas]** this design's measurements (`docs/testing/emulator.md` §6cm); **[code]**
this repo at 64eb5bcc8; **[assumed]** not checked.

## 0. Short answer

- **What usage data sees, precisely:** every activity that comes in front, by package and class, in Android's order
  - the SOS app, the emergency dialer, `BlockedAppActivity`, a clock's ringing screen, Telecom's screens. Measured on
  14 and 16: the cover was in an app-side read **6-97 ms after the glance's pause** in 41 of 41 tries, and by today's
  200 ms check in 40. It sees no windows: SystemUI's keyguard, bouncer and shade, dialogs, crash dialogs (§4, §6).
- **Does it only help for SOS? No.** With it the glance becomes right for: SOS in every order (the known hole and a
  new one found here, §3 C6: the plug change's look re-fronted over a running SOS 4 of 4), the emergency dialer with no
  time bound, **a public emergency alert over a lit glance** (today covered - nothing else can see it), and Android's
  lock after a blocked start early in a screen-on (today until the screen goes off; with it at most ~3.25 s). It also
  shortens every re-front's glimpse of Android's lock (§7.5). §5 has the table per cover.
- **What it can't fix:** windows (they aren't activities, and a re-front can't cover them anyway), the ~0.3 s
  screen-off fade from an app, a crash of our own process, the cap, and a few ms after a settled read in which an SOS
  could still start (§8). Calls are already exact without it (Telecom); the clock's alarms too (the listener).
- **Without the access** everything stays as today (Q5), plus Q7 (another app's ringing alarm, from the listener).
- **No other signal names the screen** (§4): an `AccessibilityService` is ruled out, the rest are guesses from timing.
- **A covered SOS can't be brought back** (Vibb's own start of it is refused on 14 and 16, §6.3), so the decision
  before a re-front is the whole protection.
- **The real choices left are small** (§11): Q1 offer the access on every phone as an optional step (recommended),
  Q3/Q6 keep the safe waits (recommended; measured cost ~0.1 s and ≤3.25 s in rare cases), Q7 third-party alarms
  (recommended).

## 1. The goal, and the two ways to fail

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
| C1 | An incoming telephony call, calls managed (our dialer role): our `InCallActivity` | our activity, `showWhenLocked` | the call screen wins | `call` (and ours: `startOwn`); the glance back by `CallsEnded`. Right |
| C2 | The same with the system dialer's screen (calls unmanaged, or Android 16 handing an emergency call to the preloaded dialer - `KidInCallService.kt:17-24`) | the dialer's in-call activity | the same | `system_call` from Telecom, which holds the call before any UI starts. After the call: no `CallsEnded` (ours only); the dialer's screen goes and WM resumes the next task (no system-dialer call was produced here: §6) |
| C3 | An outgoing or emergency call: the glance's Nødsamtale, the SOS app's call, the pad's Emergency dialer | Telecom's and the dialer's activities | the call wins | `emergency` (2 min, or to the call's end), then `system_call`. Right |
| C4 | A VoIP ring: an allowed app's full-screen intent (FSI) over the keyguard; its call screen | that app's activity | the ring and call win | `voip` from the listener's call-shaped notification (59b step 1). The clock's FSI (the same platform path) reached the listener 208-217 ms **before** its activity resumed, 3 of 3 [meas]; so `voip` is set before the pause's 200 ms check |

**Emergency**

| # | Cover | Is | Must | Today |
|---|---|---|---|---|
| C5 | Emergency SOS (five presses): AOSP `com.android.emergency` (14; also on the 16 image), Google `safetyhub` (16 image), an OEM's (Unihertz: J1) | the SOS app's activity in a task of its own, pinned (`HelperKind.EMERGENCY_SOS`) | SOS wins until it leaves | the timing yield. Right from a lit glance and from the dark; **wrong (B) from the dark with a cable change near press 1** [gate]: the plug-in tags press 1's screen-on and the glance re-fronts 0.2 s after the SOS start |
| C6 | SOS right after another cover (a blocked start at a plug-in; an alarm) | as C5 | as C5 | tagged: the first cover's re-front, then the SOS start is a fresh loss on a tagged screen-on - **re-fronted (B)**. **New [meas], 4 of 4 on 14 and 16:** a press-SOS from the dark with a plug-in at press 1 and a blocked start - the stamp comes late, so the glance first yields `sos`, the SOS starts 0.6-0.7 s later, then the plug change's look (`powerLook`, 1 s after the stamp) clears the mark as "set before a late stamp" and **re-fronts over the running SOS (B)**. Untagged: the `sos` yield (right) |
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

**Moments with no cover**

| # | Moment | Android's lock shows | Today |
|---|---|---|---|
| C23 | The screen-off fade from an unlocked app (59d §6b) | ~0.3-0.4 s, SystemUI's face during the fade | no app hears the press first. Accepted (59d §6b) |
| C24 | Every re-front | from the cover's start to the glance's resume: 205-302 ms (16), 206-266 ms (14) [meas] | the check waits 200 ms for the loss to settle |
| C25 | The cap reached (2 per screen-on, 3 per power change, 4 changes) | until the screen goes off | by design: a cover that keeps coming back wins over a loop |
| C26 | A cover that leaves into the keyguard instead of the glance | until the screen goes off | the yield's rechecks never re-front (B-3). Not seen in any row: SOS closing itself (16, 6 of 6), AOSP's SOS ending (14), the emergency dialer's Back, the timer's Stop - WM resumed the glance each time [meas]. Only a system-dialer call's end is unmeasured |

## 4. The signals

| Signal | What it tells | Precision | Latency | Needs | 14-17 |
|---|---|---|---|---|---|
| **Usage events** (`UsageStatsManager.queryEvents`) | every activity's RESUMED/PAUSED/STOPPED, package and class, in Android's order; screen and keyguard-shown events | exact for activities; blind to windows (SystemUI's keyguard, bouncer, shade, dialogs, overlays) | a cover's RESUMED was in an app-side read **6-97 ms after the glance's pause** (41 tries, 14 and 16), its stamp 2-81 ms after the pause; read minus stamp at most 56 ms while polling every 20 ms [meas]. The query itself: median 1 ms, at most 206 ms (the first reads after a boot). Up to 17 s seen under a mass unsuspend (139) | "App usage data" (`GET_USAGE_STATS`), granted by the parent on the phone (design 139); a device owner can't grant it to itself | API 29 [sdk]; same path on 14 and 16 (§12) |
| `KEYGUARD_SHOWN`/`HIDDEN` events | the keyguard shown or gone - not whether it is occluded | no use for "what is in front" | as above | as above | same |
| **Telecom** `isInManagedCall` / `isInCall` | a managed call: ringing, dialing, active, held - emergency calls included; never a self-managed VoIP call | exact for calls | Telecom holds the call before its UI starts (read; an incoming call couldn't be produced here, §6) | READ_PHONE_STATE (held) | same |
| **Our `InCallService`** (the dialer role while calls are managed) | each call, its state, emergency or not | exact | at once | the dialer role | 16 may hand an emergency call to the preloaded dialer (E7's H1); Telecom still sees it |
| **The notification listener** (`BadgeListenerService`, granted at provisioning) | each post: package, category, full-screen intent, CallStyle; AOSP's SOS posts one only once covered; the cell broadcast posts one only in some configurations, with no FSI | exact for notifications, not for screens: an FSI posted doesn't prove its screen is in front | the clock's ringing FSI post reached the listener 208-217 ms before its screen resumed (3 of 3) [meas] | the listener | same |
| `AlarmManager.getNextAlarmClock` | the next alarm and its creator | a time window, a guess | - | none | same |
| `KeyguardManager` | locked, secure - not occluded | coarse | at once | none | same |
| The screen broadcasts, `PowerManager.isInteractive` | screen on/off: the timing guess | coarse | the broadcast up to ~0.5 s late in the background (`RefrontPolicy.kt:688-694`) | none | same |
| The power broadcasts | a plug change: (4i)'s tag | coarse | ~0.5 s late once the glance lost the front | none | same |
| The glance's own `onPause`/`onStop`/`onTopResumedActivityChanged`/`onWindowFocusChanged` | that the front was lost, and whether to an activity (pause/stop) or a window (focus only) | exact for "lost", nothing about "to what" | at once | none | API 29 for top-resumed |
| Ruled out (rev 2 §3): `getRunningTasks`/`getAppTasks` (own tasks only), lock task state (the cause, not the front), an `AccessibilityService` (the owner; restricted settings), the hidden `emergency_gesture_*` Secure keys (unreadable from S), the emergency gesture's broadcast (none for apps), security logs (batched), `isInEmergencyCall` (not public), `SMS_CB_RECEIVED` (signature permission) | | | | | |

**Only usage events name the screen.** Everything else tells "a call", "an alarm notification", "a plug change" or
"the screen came on" - signals about the world, from which the front is inferred. That inference is exact for calls
(Telecom) and good for the clock's alarms (the listener); for SOS, the emergency dialer, an emergency alert, a blocked
start and a bare keyguard there is nothing but timing without usage events.

## 5. With and without usage access: the decision per cover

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
| C7 | The pad's emergency dialer | Right (2 min, then no fresh loss) | Right | Right, no time bound |
| C8 | An emergency alert over a lit glance | **B** | **B** (no signal: §4) | Right (`EMERGENCY`) |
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
| C26 | A cover leaves into the keyguard | Right in every row measured (WM resumes the glance) | the same | Right: one re-front on a settled `KEYGUARD` (§7.2) |

**So usage access does not only help for SOS.** It is the only fix for: the SOS hole (C5, C6), an emergency alert over
a lit glance (C8), Android's lock after a blocked start or a bare keyguard early in a screen-on (C11, C12), and a cover
that leaves into Android's lock (C26). What it can't fix: windows (they aren't activities, and a re-front can't cover
them anyway), our own crash, the screen-off fade, the cap. Without the access, rev 3 adds only Q7 (another app's
alarm); the rest stays as today.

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
- So no measured cover leaves into Android's lock (C26). The one re-front after a yield (§7.2) is kept as a safety net.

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

### 6.4 Still for the Jelly (rev 2's J rows, unchanged; release build, no probe)

| Row | Command | Read |
|---|---|---|
| J1 | `adb shell cmd package query-activities --components -a com.android.systemui.action.LAUNCH_EMERGENCY`; the same for `android.intent.action.DIAL_EMERGENCY`; `adb shell settings get secure emergency_gesture_enabled` | Unihertz's SOS and dialer packages |
| J2 | plug in and unplug with the glance in front, then `adb shell dumpsys usagestats -c android com.agui.settings me.vibb.launcher \| grep -E "ACTIVITY_(RESUMED\|PAUSED\|STOPPED)" \| tail -30` and `adb shell dumpsys window \| grep -E "mCurrentFocus\|ChargingDialog"` | is `ChargingDialog` an activity (then it joins `notSos`) or a window |
| J3 | the owner's "yes" (Q4): only with a cancel or a hold before any call, the owner holding the phone. The gesture, cancel at once, then `adb shell dumpsys usagestats -c <J1's package>` | its class; countdown or hold |

## 7. The design (rev 3)

### 7.1 Three layers, one rule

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

### 7.2 The classes and their actions (with usage access)

Pure `lock/FrontClass.kt`: `frontOf(events, ownScreens, sosPackages, emergencyPackages, notSos) -> Front`.
- `sosPackages`: every system handler of `ACTION_LAUNCH_EMERGENCY`, the cached `sosPackage` among them
  (`server/AppEnforcer.kt:177-190`; the 16 image has two).
- `emergencyPackages` (rev 3: was `dialerPackages`): every system handler of `com.android.phone.EmergencyDialer.DIAL`
  and `android.intent.action.DIAL_EMERGENCY` (`calls/EmergencyDialer.kt:26`), and the cell broadcast receivers
  already resolved for lock task (`HelperKind.CELL_BROADCAST`, `AppEnforcer.kt:883-887`).
- `notSos`: `BlockedAppActivity`, plus any power screen J2 proves to be an activity (`com.agui.settings`).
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
  `KEYGUARD`. `BLOCKED`, `OTHER` or `UNSETTLED` keep today's stop. No row produced C26 (§6): this is a safety net
  for what wasn't measured (a system-dialer call's end, an OEM's SOS), not a measured fix.

### 7.3 Reading, anchoring, settling (rev 2's §4.2, kept)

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
  post-boot, a resolver hop first) was read 16 ms after the check. **A check that would re-front reads once more just
  before the start** (about 1 ms) and re-fronts only if that read is still a settled `BLOCKED`/`KEYGUARD`: the gap in
  which an SOS could start unseen (R7) is then the start itself, ~6-12 ms measured from the re-front line to the
  glance's resume, not the time since an earlier read.
- **Logs:** `AndroidLock: front: <class>`, the package only for `SOS`, `EMERGENCY` and `BLOCKED`; `front: unsettled
  (<n> reads)`; `front: SOS covered` when a later read finds an SOS RESUMED after a re-front. Events are held for one
  check, never stored or sent (139 D11).

### 7.4 Without usage access

Today's rules, unchanged (Q5). One addition, Q7: a notification with `CATEGORY_ALARM` and a full-screen intent, posted
by an allowed app that isn't a clock (`ringingAlarmShape` already reads the shape, `RefrontPolicy.kt:352`), opens the
`alarm` yield as a clock's does, with the same bounds (`ALARM_NOTICE_MAX_MS`, spent at the glance's resume). With the
access, `OTHER` must also be that notification's package. What it costs: an allowed app with an FSI permission (14+:
granted by default only to call and alarm apps, `NotificationManager.canUseFullScreenIntent`) can keep its own
`showWhenLocked` ringing screen over the locked keyguard for up to 15 min per ring - never past the PIN. Not taken: the
re-sends of the ringing screen (`AlarmNotices.screenKey`) stay the clocks' only.

### 7.5 A shorter re-front (optional, with the access)

Today every re-front waits 200 ms after the pause or stop (C24) - Android's lock shows for ~0.2-0.3 s at each
blocked start [meas]. With the access, a settled read is there 6-61 ms after the pause for `BlockedAppActivity`
[meas]. Where the table says re-front (`BLOCKED`/`KEYGUARD` tagged or outside the window), the check may run as soon
as a read settles instead of at 200 ms, with today's 200 ms as the latest. That would cut the glimpse to roughly
50-100 ms (not measured: an estimate from the read times plus the measured ~10 ms from the re-front to the resume).
It changes nothing in the SOS window's untagged rows. Optional: it shortens an A, doesn't fix one; on the Jelly it
happens at every plug change in the dark. Recommended with the build (no owner question: no new risk - the same
re-front, sooner, on the same certainty).

### 7.6 What changes in code (for the build)

- `RefrontInputs` gains `front: Front` (default `NO_ACCESS`: today's tests hold unchanged), `sosWindow` (raw) and
  `tagged`; `exemptYield` and `androidLossStep` read them as §7.2; a post-window step does Q6's delayed re-front; a
  post-yield step does the one re-front into `KEYGUARD`. With the access on, `powerRecheck`'s `clearSosMark` follows
  the classifier. `sosMarkKept`/`sosMarkLogDue` take `"sos"` from both sources.
- `PinLockRuntime`: the read executor started at `onLockPaused`/`onLockStopped`, the coalesced 250 ms recheck, the
  yield until the screen leaves, the one re-front after a yield. The comment at `RefrontPolicy.kt:589-592` ("usage
  events need a permission a device owner can't grant itself") is corrected.
- Q7: `AlarmNoticeReader`'s ringing set takes an allowed app's ringing-alarm post into the yield (not the re-sends).
- Tests: `FrontClassTest` from the event lists recorded in §6 (14 and 16): each class; the anchor on both; 16's PAUSED
  at STOPPING; resume-while-pausing never settles; an empty read; an SOS after `BLOCKED`; a floating dialog over the
  SOS. `RefrontPolicyTest`/`PowerGlanceTest` rows: the covered SOS with the access yields, without it re-fronts as
  today; an untagged `BLOCKED` re-fronts only after the window; `OTHER` in a tagged window yields; 1o-f with the access
  gives no SOS line; the one re-front after each kind of yield; `EMERGENCY` for the alert.

## 8. What remains: Android's lock can still show, or a screen can still be covered

Sized for a phone with rev 3 and the access on, then what is left without it. "How often" is a judgement from the
inventory and the owner's Jelly logs, not a measurement.

| # | What | Kind, how long | How often | Why it stays |
|---|---|---|---|---|
| R1 | The screen-off fade from an unlocked app (C23) | A, ~0.3-0.4 s | every screen-off from an app | no app hears the press first (59d §6b) |
| R2 | Every re-front (C11, C12) | A, ~0.2-0.3 s today [meas]; ~0.05-0.1 s with §7.5 [estimate] | each blocked start - on the Jelly each plug-in or unplug with the screen dark | the keyguard un-occludes the moment a non-`showWhenLocked` screen comes up; the glance needs a start and a frame |
| R3 | An untagged blocked start or bare keyguard early in a screen-on (C11, C12; Q6) | A, up to ~3.25 s | rare: a press 2-3 s before a plug-in, or a start no plug change explains | an SOS gesture may still be running |
| R4 | Events late (load) in the SOS window (Q3) | A, as long as the lag; inside 15 s | not seen: 41 of 41 covers read within 97 ms of the pause, post-boot included [meas]; a mass unsuspend (139: up to 17 s) | unsure must yield |
| R5 | The cap reached (C25) | A, until the screen goes off | a cover that keeps coming back (3+ blocked starts on one screen-on beyond the power budgets) | a bound against a loop |
| R6 | Our process crashing (C17) | A, until the next screen-off | rare; the crash guard | nothing of ours runs |
| R7 | An SOS that starts in the ms between a settled `BLOCKED` read and the re-front, in a tagged window (C6) | B, the SOS covered (lost on Google's SOS) | very rare: press 5 inside a window of ~10-20 ms between the read and the re-front, on a screen-on a plug change woke | the read can't see the future; logged `front: SOS covered` and the screen can't be brought back: Vibb's own start of it is refused (16: `EmergencySosActivity` not exported; 14: `MANAGE_SENSOR_PRIVACY`) [meas] |
| R8 | A window over the glance (C21; Unihertz's `ChargingDialog` if a window, J2) | neither A nor B: the glance stays under it | at plug-ins on the Jelly | windows aren't activities; nothing to re-front |
| R9 | Android 15 and 17 not measured | - | - | no image set up here; the AOSP path is the same on 14 and 16 |

Without the access, also: the SOS hole (C5 with a cable change, C6 tagged: **B**, Q5), an emergency alert over a lit
glance (C8: **B**), and C11/C12 early in a screen-on (**A until the screen goes off**).

## 9. Android 14-17

| | 14 | 15 | 16 | 17 |
|---|---|---|---|---|
| `queryEvents(long,long)`, RESUMED/PAUSED/STOPPED, `getClassName` | API 21/29 [sdk] | same | same | same [sdk 37] |
| The reporting path (§12) | read [aosp14]; hop 2 on `BackgroundThread` | not read [assumed: between 14 and 16] | read [aosp16]; hop 2 on a dedicated thread or `BackgroundThread` by flag; PAUSED also at STOPPING | not read [assumed] |
| Measured (§6) | `compat34` | none | `jelly36` | none (not run here) |
| The usage switch | not restricted | restricted settings: "Allow restricted settings" first (`setup.how.usage_access`) | same | same |
| A covered AOSP SOS still calls | source + gate | [assumed] | AOSP source same; Google's `safetyhub`: lost [gate] | [assumed] |
| `canUseFullScreenIntent` (Q7's bound) | API 34 | same | same | same |
| `CellBroadcastAlertDialog` `FLAG_SHOW_WHEN_LOCKED` | read (`android14-release`) | [assumed] | [assumed]; the module updates through mainline | [assumed] |

Every API used is public at or under minSdk 34; no version gate. The 35+ `UsageEventsQuery` is not needed.

## 10. Cost

- Launcher: `lock/FrontClass.kt` (~170 lines, pure, with `EMERGENCY`) + `FrontClassTest` (~220). Glue in
  `PinLockRuntime` (~130: the read, the coalesced recheck, the yield until it leaves, the one re-front after a yield)
  and `RefrontPolicy` (~80), with test rows (~150). Q7: ~30 lines in `AlarmNoticeReader`/`AlarmNotices` and ~40 of
  tests. No contract, no policy JSON.
- Server, for Q1 only: the `step!` macro gives a step one fixed kind (`server/src/setup_status.rs:255-266`), so either
  two entries or a conditional kind, an nb/en (i) line and a test (~40).
- After the build: one gate on 14 and 16 (§6's rows as pass/fail rows, with the access on and off), then the Jelly
  rows J1-J3 (§6.4).

## 11. Owner questions

Answered (2026-11-28, kept): **Q2** yes (one re-front after a certain SOS closes into Android's lock - rev 3 widens it
to every yield, §7.2, same conditions); **Q4** yes (J3 on the Jelly only with a cancel or hold before any call, the
owner holding the phone); **Q5** yes (without the access no tightening of `POWER_WAKE_BEFORE_MS`).

Open - each with the recommendation and its concrete cost:
- **Q1 - usage access for every phone, as an optional setup step.** The access is what makes SOS, the emergency
  dialer, an emergency alert, a blocked start and a bare keyguard certain (§5). Recommended: the `usage_access` step
  applies to every phone as **optional** (required with app groups, as now); off is the parent's choice - no orange
  line, no warning (CLAUDE.md "Words in the UI"). One line behind its (i): nb "Med denne på ser låseskjermen hva som
  kom foran den: Nød-SOS, nødvarsel og samtaler får alltid være foran.", en "With it on, the lock screen sees what came
  in front of it: Emergency SOS, emergency alerts and calls always stay in front." Cost: a server step (~40 lines) and
  one more switch for the parent at setup (Android 15+: "Allow restricted settings" first).
- **Q3 - in the SOS window, a read that hasn't settled yields** (rechecks every 250 ms). Recommended: yes.
  Cost: Android's lock for as long as the events are late, inside today's 15 s yield; measured: every cover was in a read within ~0.1 s, so in practice ~0.1 s at most outside a mass unsuspend.
- **Q6 - an untagged `BlockedAppActivity` or bare keyguard in the SOS window waits for the window's end** before the
  re-front. Recommended: as designed. Cost: Android's lock for up to ~3.25 s in that case (today: until the screen goes
  off). The alternative - re-front at once - would cover an SOS whose gesture is still running; measured, such a gesture's SOS came 0.6-0.7 s after the blocked start (8 of 8), long after the read that would re-front.
- **Q7 (new) - another allowed app's ringing alarm** (its `CATEGORY_ALARM` FSI) opens the `alarm` yield as the clock's
  does. Recommended: yes. Cost: such an app's own ringing screen can stay over the locked keyguard for up to 15 min
  per ring (never past the PIN; the re-sends stay the clocks' only). Without it, a third-party alarm over a lit glance
  is covered (C10).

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

### Revision 3 (the whole review, 2026-11-28/29)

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

### Revision 2 (the design QA of rev 1, ad2a6d94f): 2H 4M 7L, all taken (section numbers are rev 2's: its §4 is §7 here, its §2.1 §12)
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

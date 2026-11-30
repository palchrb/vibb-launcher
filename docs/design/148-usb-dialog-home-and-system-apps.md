# 148 - Home over the USB dialog's blocked start

Status: built 2026-11-30, branch `usb-home` (launcher only); unit tests only, the rows in §4 owed.

## A. "App is not available" after a USB plug-in while unlocked

**Finding** (the owner's Jelly, Android 16, 2026-11-29/30; PLAN inbox): a computer's or a charger's cable plugged in
while unlocked, Home in front and the kiosk on, makes Unihertz open Settings'
`com.android.settings/com.agui.settings.usbconnected.USBConnectedDialog`. Settings isn't a lock-task package, so
Android puts `com.android.internal.app.BlockedAppActivity` over Home until the kid dismisses it.
`DISALLOW_USB_FILE_TRANSFER` doesn't stop it; allowing Settings is out. While LOCKED design 144 brings the glance back
(unchanged); in a pause the kiosk is off and the dialog itself shows.

**The rule** (`lock/UsbHomePlan.kt`, glue `lock/UsbHome.kt`): Home is started over it (`HomeFront.bring`, typed HOME,
unanimated - Home is already behind the dialog) only when all hold:
- a usage-events read names `BlockedAppActivity` **right over Home**: Home is the newest RESUMED in 144's fold (the
  blocked start is transparent there), it PAUSED since, and the blocked start resumed after it. An app the kid opened,
  a call screen or one of our screens would be the newest instead, and is never covered;
- Home's pause lies **around a power change**: 1 s before to 1.5 s after the `ACTION_POWER_CONNECTED`/`DISCONNECTED`
  stamp - (4i)'s `powerLossAround`, made for this same blocked start on the Jelly (~0.9 s in the owner's log) and for
  the broadcast reaching us ~0.5 s late (`RefrontPolicy.kt`);
- our lock isn't LOCKED, the kiosk is on, no pause runs, the screen is on, Home isn't back in front.

Two triggers, either order: Home's pause and the power broadcast. Each runs reads (144's `FrontReads` executor) every
100 ms until start or done, at most 1 s after the later of the two (the blocked RESUMED is stamped 2-81 ms after the
pause and read within 56 ms, 144 §6.1). Only a read that ran after the trigger counts (a failed read hands back the old
fold). A newer trigger or Home's resume ends them. Any other Home pause costs two elapsed-time compares.

**Bounds**: at most 2 starts per plug-in episode - a power change within 1.5 s of the last keeps the budget (a dialog
that opens again is answered once more, then left, logged);
each start needs a new `BlockedAppActivity` RESUMED over Home, so no start of ours feeds another.

**Without usage access: nothing**, the dialog stays until dismissed (today). Nothing else names the screen: Home's pause
alone can't tell it from an app opened at the plug-in, and a guess would pull the kid out of it (144 §7.12: no new
heuristic without the access). **`lock_front_reads` doesn't gate A**: it is the lock screen's switch ("Off: the lock
screen works as before"), and A acts only on a named `BlockedAppActivity`. With the switch Off and no app groups no
usage-access line shows, so A may be idle on such a phone.

**Design 141's leftover** (141 §1-§2): the blocked task (`LAUNCHABLE_PRIV`, locked, `excludeFromRecents`) stays behind
Home - the state the kid's own Home press over it leaves (141 §1 step 1), no new kind. The kiosk's end clears it: Home's
root `stopLockTask` runs `clearLockedTask`, which clears every other locked task whatever its auth. It lies under Home's
task, so a cover leaving goes to Home, not to it (144's C26 was a blocked task right under a cover). A adds frequency
only; 141's residual (a process death plus a leftover with the screen off) is unchanged. How repeated plug-ins stack
the records is unmeasured (row A5).

## B. (moved out) Allowlisted system apps not installed for the user

Built and reviewed on `usb-home` (3629d8083, d0b6956d8), then left out of the RC by the owner (2026-11-30) after the
code QA's M1: the server's first-heartbeat allowlist (`SAFE_DEFAULT_APPS`, `CALL_AND_TEXT_APPS`) would make it install
AOSP duplicates (a second clock or camera) an OEM left uninstalled for user 0, which no parent chose. It comes back as
its own step: the phone reports which allowlisted apps are present but not installed, the PWA shows them, and Vibb
enables one only when the parent turns it on.

## Android 14-17

- A: `queryEvents` and its RESUMED/PAUSED as 144 (measured 14 and 16); `BlockedAppActivity`'s manifest entry the same
  on 14 and 16 (141 §7); the power broadcasts are protected, to a registered receiver, on all four. The start is our
  own typed HOME task from the device owner (exempt from the background-start rules); the glance's start over
  `BlockedAppActivity` from the same process was measured on 14 and 16. 17 owed (no API 37 image).

**Out of scope**: USB data off (`setUsbDataSignalingEnabled(false)` behind "Blokker USB-feilsøking", option B) - its
own round; A stays the fallback. A blocked start over an allowed app (not Home) is left: Home would close the kid's app.

## 4. Rows (emulator 14 and 16; the Jelly with a release RC)

| Row | Steps | Expect |
|---|---|---|
| A1 | Jelly, unlocked at Home: a charger, then a computer; `logcat -s UsbHome HomeFront` | `Home over it (1/2)`, the dialog gone in ~0.3 s; `dumpsys usagestats`: the blocked RESUMED inside the window (a computer's USB setup may be later) |
| A2 | The same in an allowed app / locked / in a pause / usage access off | no `UsbHome` line; dialog stays / 144's path / Unihertz's dialog / dialog stays |
| A5 | Three plug-ins at Home; `dumpsys activity activities \| grep -c BlockedAppActivity`, `dumpsys activity lock-task`; a pause | the leftovers counted; the pause -> `NONE` (141) |
| E-A | Emulator, Home in front: `dumpsys battery unplug; dumpsys battery set usb 1` and §6cm's blocked start; also the start 0.5 s before the plug change; a third start | Home over it both ways; the third left |

## 5. Code QA (2026-11-30, 3629d8083: 0H 1M 3L, 2 nits)

- **M1** (B enables an allowlisted duplicate, e.g. a second clock or camera an OEM left uninstalled for user 0): to the
  owner, who left B out of this RC (section B).
- **L1** (A): a failed read returned the old fold with access on; after a start a later pause could act on it. Now
  `usbHomeRead` counts only a read whose `lastReadAt` is at or after the trigger; `FrontReads` unchanged.
- **L3**: the `pausedSince` term tested (the blocked start stored before Home's PAUSED). Nits: the budget per plug-in
  episode (`usbHomeStartsAfterPower`); the window is checked before the preference reads and `isInteractive`.

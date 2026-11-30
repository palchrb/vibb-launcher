package com.kidslauncher.mdm.lock

/*
 * Design 148 (A): a USB plug-in (or unplug) while the phone is unlocked and the kiosk on makes some OEMs open a system
 * screen (Unihertz: Settings' `USBConnectedDialog`, "Use USB for"); the kiosk refuses it and Android's
 * `BlockedAppActivity` ("App is not available") stays over Home until the kid dismisses it. Home is started over it -
 * only when a read of the usage events names `BlockedAppActivity` right over Home, only when Home lost the front around
 * a power change ([powerLossAround], the window (4i) measured for the same blocked start), at most
 * [USB_HOME_STARTS_MAX] times per change, never while LOCKED (design 144 has that), never with the kiosk off or in a
 * pause, never without usage access (nothing names the screen then: today's path, as 144 §7.12). Pure (`UsbHomeTest`);
 * the glue is [UsbHome].
 */

/** Home's starts over a blocked start per power change, at most: a dialog that opens again is answered once more. */
const val USB_HOME_STARTS_MAX = 2

/** The reads run this long after the later of Home's pause and the power change: the blocked start's RESUMED is
 * stamped 2-81 ms after the pause and read within 56 ms (144 §6.1); a first read after a boot took up to ~0.2 s. */
const val USB_HOME_READ_MS = 1_000L

/** The pace of the reads within [USB_HOME_READ_MS]. */
const val USB_HOME_READ_PACE_MS = 100L

/** Our Home's class, as the usage events name it. */
const val HOME_CLASS = "com.kidslauncher.mdm.ui.HomeActivity"

/** What a read found over Home. */
enum class UsbHomeRead { BLOCKED, NOT_YET, NO_ACCESS }

/**
 * `BlockedAppActivity` is right over Home: Home is the newest RESUMED the fold keeps (the blocked start is transparent to
 * it, 144 §7.2), it PAUSED since, and the blocked start resumed after it. Anything else that resumed after Home - an app
 * the kid opened, a call screen, one of our own screens - is the fold's newest instead, and is never covered.
 */
fun blockedOverHome(fold: FrontFold, ourPkg: String, homeClass: String = HOME_CLASS): Boolean {
    val n = fold.n ?: return false
    val blockedAt = fold.blockedAt ?: return false
    return n.pkg == ourPkg && n.cls == homeClass && fold.pausedSince && blockedAt >= n.atMs
}

/** A read's answer: no usage access, the blocked start over Home, or not (yet). */
fun usbHomeRead(state: FrontReadState, ourPkg: String, homeClass: String = HOME_CLASS): UsbHomeRead = when {
    !state.access -> UsbHomeRead.NO_ACCESS
    blockedOverHome(state.fold, ourPkg, homeClass) -> UsbHomeRead.BLOCKED
    else -> UsbHomeRead.NOT_YET
}

/** What the glue does next. */
enum class UsbHomeStep { START, READ_AGAIN, DONE }

/**
 * The rule. [locked]: our lock is LOCKED (design 144's glance answers there). [kioskOn]: the kiosk is on and no pause
 * runs. [homePausedAt], [powerAt], [nowMs]: elapsed ms; [homeResumed]: Home is in front again. [startsSpent]: Home's
 * starts for this power change. [read]: what the last read found ([UsbHomeRead.NOT_YET] before the first).
 */
fun usbHomeStep(
    locked: Boolean,
    kioskOn: Boolean,
    interactive: Boolean,
    homeResumed: Boolean,
    homePausedAt: Long?,
    powerAt: Long?,
    startsSpent: Int,
    nowMs: Long,
    read: UsbHomeRead,
): UsbHomeStep = when {
    locked || !kioskOn || !interactive || homeResumed -> UsbHomeStep.DONE
    homePausedAt == null || powerAt == null || !powerLossAround(powerAt, homePausedAt) -> UsbHomeStep.DONE
    startsSpent >= USB_HOME_STARTS_MAX || read == UsbHomeRead.NO_ACCESS -> UsbHomeStep.DONE
    read == UsbHomeRead.BLOCKED -> UsbHomeStep.START
    nowMs - maxOf(homePausedAt, powerAt) < USB_HOME_READ_MS -> UsbHomeStep.READ_AGAIN
    else -> UsbHomeStep.DONE
}

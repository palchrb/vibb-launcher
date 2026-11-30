package com.kidslauncher.mdm.lock

import org.junit.Assert.assertEquals
import org.junit.Test

/** Design 148 (A): Home over `BlockedAppActivity` after a power change while unlocked - the read and the rule. */
class UsbHomeTest {
    private val us = "me.vibb.launcher"
    private val app = "org.example.app"
    private val appMain = "org.example.app.Main"

    private fun r(at: Long, pkg: String, cls: String) = FrontEvent(FrontEventKind.RESUMED, at, pkg, cls)
    private fun p(at: Long, pkg: String, cls: String) = FrontEvent(FrontEventKind.PAUSED, at, pkg, cls)
    private fun blocked(at: Long) = r(at, "android", BLOCKED_APP_ACTIVITY)

    private fun read(vararg events: FrontEvent, access: Boolean = true) =
        usbHomeRead(FrontReadState(fold = foldFront(FrontFold(), events.toList(), emptyList(), 0L, 100_000L), lastReadAt = 100_000L, access = access), us, sinceWallMs = 99_000L)

    @Test
    fun `the class the usage events name is our Home's`() {
        assertEquals(com.kidslauncher.mdm.ui.HomeActivity::class.java.name, HOME_CLASS)
    }

    @Test
    fun `the blocked start right over Home - in both orders of the pause and the resume`() {
        assertEquals(UsbHomeRead.BLOCKED, read(r(0, us, HOME_CLASS), p(1_000, us, HOME_CLASS), blocked(1_003)))
        assertEquals(UsbHomeRead.BLOCKED, read(r(0, us, HOME_CLASS), blocked(1_000), p(1_001, us, HOME_CLASS)))
    }

    @Test
    fun `not yet - Home's pause or the blocked start not stored`() {
        assertEquals(UsbHomeRead.NOT_YET, read(r(0, us, HOME_CLASS)))
        assertEquals(UsbHomeRead.NOT_YET, read(r(0, us, HOME_CLASS), p(1_000, us, HOME_CLASS)))
        // Code QA L3: the blocked start stored, Home's PAUSED not yet.
        assertEquals(UsbHomeRead.NOT_YET, read(r(0, us, HOME_CLASS), blocked(1_000)))
        assertEquals(UsbHomeRead.NOT_YET, read())
    }

    @Test
    fun `never over anything else - an app the kid opened, one of our screens, Home back in front`() {
        // The kid opened an app, then the blocked start came over it: the app stays.
        assertEquals(UsbHomeRead.NOT_YET, read(r(0, us, HOME_CLASS), p(1_000, us, HOME_CLASS), r(1_010, app, appMain), p(1_500, app, appMain), blocked(1_503)))
        // Our call screen over Home, then the blocked start.
        val call = "com.kidslauncher.mdm.calls.InCallActivity"
        assertEquals(UsbHomeRead.NOT_YET, read(r(0, us, HOME_CLASS), p(1_000, us, HOME_CLASS), r(1_005, us, call), p(1_500, us, call), blocked(1_503)))
        // An older blocked start, Home back since (dismissed, or our own start), Home paused again by a press.
        assertEquals(UsbHomeRead.NOT_YET, read(r(0, us, HOME_CLASS), p(1_000, us, HOME_CLASS), blocked(1_003), r(2_000, us, HOME_CLASS), p(3_000, us, HOME_CLASS)))
    }

    @Test
    fun `only a read that ran since the trigger counts - a failed read's old fold never starts Home`() {
        val fold = foldFront(FrontFold(), listOf(r(0, us, HOME_CLASS), p(1_000, us, HOME_CLASS), blocked(1_003)), emptyList(), 0L, 100_000L)
        val state = FrontReadState(fold = fold, lastReadAt = 100_000L)
        assertEquals(UsbHomeRead.BLOCKED, usbHomeRead(state, us, sinceWallMs = 100_000L))
        assertEquals(UsbHomeRead.NOT_YET, usbHomeRead(state, us, sinceWallMs = 100_001L))
        assertEquals(UsbHomeRead.NOT_YET, usbHomeRead(state.copy(lastReadAt = null), us, sinceWallMs = 0L))
    }

    @Test
    fun `one plug-in episode keeps its budget - a change within the window doesn't renew it`() {
        assertEquals(0, usbHomeStartsAfterPower(null, 0, 10_000L))
        assertEquals(2, usbHomeStartsAfterPower(10_000L, 2, 10_000L + POWER_LOSS_AFTER_MS))
        assertEquals(0, usbHomeStartsAfterPower(10_000L, 2, 10_000L + POWER_LOSS_AFTER_MS + 1))
    }

    @Test
    fun `no usage access - nothing named`() {
        assertEquals(UsbHomeRead.NO_ACCESS, read(r(0, us, HOME_CLASS), p(1_000, us, HOME_CLASS), blocked(1_003), access = false))
    }

    private fun step(
        read: UsbHomeRead = UsbHomeRead.BLOCKED,
        locked: Boolean = false,
        kioskOn: Boolean = true,
        interactive: Boolean = true,
        homeResumed: Boolean = false,
        homePausedAt: Long? = 10_000L,
        powerAt: Long? = 10_000L,
        startsSpent: Int = 0,
        nowMs: Long = 10_100L,
    ) = usbHomeStep(locked, kioskOn, interactive, homeResumed, homePausedAt, powerAt, startsSpent, nowMs, read)

    @Test
    fun `start only unlocked, kiosk on, screen on, Home not back`() {
        assertEquals(UsbHomeStep.START, step())
        assertEquals(UsbHomeStep.DONE, step(locked = true))
        assertEquals(UsbHomeStep.DONE, step(kioskOn = false))
        assertEquals(UsbHomeStep.DONE, step(interactive = false))
        assertEquals(UsbHomeStep.DONE, step(homeResumed = true))
        assertEquals(UsbHomeStep.DONE, step(read = UsbHomeRead.NO_ACCESS))
    }

    @Test
    fun `only around a power change - (4i)'s window, either order`() {
        assertEquals(UsbHomeStep.DONE, step(powerAt = null))
        assertEquals(UsbHomeStep.DONE, step(homePausedAt = null))
        // Home's pause up to POWER_LOSS_BEFORE_MS before the broadcast (it reaches us late), POWER_LOSS_AFTER_MS after.
        assertEquals(UsbHomeStep.START, step(homePausedAt = 10_000L - POWER_LOSS_BEFORE_MS, nowMs = 10_050L))
        assertEquals(UsbHomeStep.DONE, step(homePausedAt = 10_000L - POWER_LOSS_BEFORE_MS - 1, nowMs = 10_050L))
        assertEquals(UsbHomeStep.START, step(homePausedAt = 10_000L + POWER_LOSS_AFTER_MS, nowMs = 11_550L))
        assertEquals(UsbHomeStep.DONE, step(homePausedAt = 10_000L + POWER_LOSS_AFTER_MS + 1, nowMs = 11_550L))
    }

    @Test
    fun `reads again until the read time after the later trigger, then done`() {
        assertEquals(UsbHomeStep.READ_AGAIN, step(read = UsbHomeRead.NOT_YET, nowMs = 10_000L))
        // The broadcast 0.5 s after Home's pause: the reads run from it.
        assertEquals(UsbHomeStep.READ_AGAIN, step(read = UsbHomeRead.NOT_YET, homePausedAt = 9_500L, nowMs = 10_000L + USB_HOME_READ_MS - 1))
        assertEquals(UsbHomeStep.DONE, step(read = UsbHomeRead.NOT_YET, homePausedAt = 9_500L, nowMs = 10_000L + USB_HOME_READ_MS))
    }

    @Test
    fun `at most two starts per power change`() {
        assertEquals(UsbHomeStep.START, step(startsSpent = USB_HOME_STARTS_MAX - 1))
        assertEquals(UsbHomeStep.DONE, step(startsSpent = USB_HOME_STARTS_MAX))
    }
}

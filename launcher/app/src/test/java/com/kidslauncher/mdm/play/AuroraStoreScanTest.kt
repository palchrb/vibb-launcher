package com.kidslauncher.mdm.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Design 150 §2.4 (code QA M1, L2, L3, L5): Aurora's window closes without waiting for a later step - a source scan of
 * the places that keep it so, and the package installer's pick.
 */
class AuroraStoreScanTest {
    private val root = listOf(File("src/main/java/com/kidslauncher/mdm"), File("app/src/main/java/com/kidslauncher/mdm"))
        .first { it.exists() }

    private fun src(path: String) = File(root, path).readText()

    @Test
    fun `apply closes Aurora first, before anything that can throw, and lifts only while the window still reads open`() {
        val enforcer = src("server/AppEnforcer.kt")
        val pass = enforcer.substringAfter("private fun applyHeld(")
        val close = pass.indexOf("AuroraStore.close(")
        assertTrue(close > 0)
        assertTrue("the close comes before the system apps' installs", close < pass.indexOf("enableRequestedSystemApps("))
        assertTrue(close < pass.indexOf("enforceDefaultHome("))
        // A pause closes it at the top too (L1).
        assertTrue("val auroraWindow = PlayRuntime.auroraModeActive(context) && !overrideActive" in pass)
        // The lift reads the window again (L2).
        assertTrue(
            "blockSideloading = !overrideActive && !(playState.auroraMode && PlayRuntime.auroraModeActive(context))" in pass,
        )
    }

    @Test
    fun `the unlock, every screen-on and End now close it at once`() {
        val app = src("Application.kt").substringAfter("private fun initUnlocked(")
        assertTrue("AuroraStore.closeNow(this, ceReadable = true)" in app.substringBefore("\n    private fun "))
        // §6cw G3: the close reads the preferences (the offline override), so it starts after their init.
        val body = app.substringBefore("\n    private fun ")
        assertTrue(body.indexOf("LauncherPreferences.init(") in 0 until body.indexOf("AuroraStore.closeNow(this, ceReadable = true)"))
        assertTrue("AuroraStore.closeNow(app)" in src("lock/PinLockRuntime.kt"))
        val end = src("play/PlayRuntime.kt").substringAfter("fun endInstallMode(").substringBefore("scope.launch")
        assertTrue("AuroraStore.closeNow(app)" in end)
    }

    @Test
    fun `both of the relock's install checks trust Aurora only through its verification`() {
        val relock = src("server/WindowRelock.kt")
        assertEquals(2, Regex("""AuroraStore\.trustedInstallers\(app\)""").findAll(relock).count())
        assertFalse("setOf(PLAY_STORE, app.packageName)" in relock)
    }

    @Test
    fun `the package installer is the one system package, never android's resolver`() {
        assertEquals("com.google.android.packageinstaller", onlyInstaller(listOf("com.google.android.packageinstaller")))
        assertEquals("com.android.packageinstaller", onlyInstaller(listOf("android", "com.android.packageinstaller")))
        assertEquals(null, onlyInstaller(listOf("android")))
        assertEquals(null, onlyInstaller(emptyList()))
        assertEquals(null, onlyInstaller(listOf("com.android.packageinstaller", "com.example.installer")))
        assertEquals("com.android.packageinstaller", onlyInstaller(listOf("com.android.packageinstaller", "com.android.packageinstaller")))
    }
}

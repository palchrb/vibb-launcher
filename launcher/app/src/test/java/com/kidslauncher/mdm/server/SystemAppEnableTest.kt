package com.kidslauncher.mdm.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Design 148 (B): which allowlisted system apps are installed for the user. */
class SystemAppEnableTest {
    private val phone = mapOf(
        "com.example.calculator" to SystemAppState(system = true, installed = false),
        "com.example.camera" to SystemAppState(system = true, installed = true),
        "com.example.store" to SystemAppState(system = false, installed = false),
        "com.example.gallery" to SystemAppState(system = true, installed = false),
    )
    private val asked = mutableListOf<String>()
    private val state: (String) -> SystemAppState? = { asked += it; phone[it] }

    @Test
    fun `an allowlisted system app not installed for the user, once`() {
        val allowlist = listOf("com.example.calculator", "com.example.calculator", "com.example.camera", "com.example.store", "com.example.absent")
        assertEquals(listOf("com.example.calculator"), systemAppsToEnable(allowlist, parentChoice = true, keepOff = emptySet(), state))
    }

    @Test
    fun `only the parent's accepted policy - never a fallback, an unmanaged phone or an app off the list`() {
        val allowlist = listOf("com.example.calculator")
        assertEquals(emptyList<String>(), systemAppsToEnable(allowlist, parentChoice = false, keepOff = emptySet(), state))
        assertEquals(emptyList<String>(), systemAppsToEnable(null, parentChoice = true, keepOff = emptySet(), state))
        // The gallery is on the phone, not installed, but not allowlisted.
        assertEquals(emptyList<String>(), systemAppsToEnable(emptyList(), parentChoice = true, keepOff = emptySet(), state))
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `never what the pass hides or the server removes`() {
        val allowlist = listOf("com.example.calculator", "com.example.gallery")
        assertEquals(
            listOf("com.example.gallery"),
            systemAppsToEnable(allowlist, parentChoice = true, keepOff = setOf("com.example.calculator"), state),
        )
        assertEquals(listOf("com.example.gallery"), asked)
    }

    /** The apply's call: under its lock, before the package loop, with the plan's hides and the uninstall list kept off. */
    @Test
    fun `the apply enables before its package loop, keeping off the hides and the uninstalls`() {
        val text = listOf("src/main", "app/src/main").map { File("$it/java/com/kidslauncher/mdm/server/AppEnforcer.kt") }.first { it.exists() }.readText()
        val call = text.indexOf("enableAllowedSystemApps(context, dpm, admin, allowlist, parentChoice, plan.hide + policy?.packagesToUninstall.orEmpty())")
        val loop = text.indexOf("for (packageName in installedPackages + plan.extraPackages)")
        assertTrue("call $call, loop $loop", call in 0 until loop)
    }

    /** Code QA L2: the outcome is read back, and a package that stayed uninstalled isn't asked again in this process. */
    @Test
    fun `the enable is read back, and one that stayed out is kept off`() {
        val text = listOf("src/main", "app/src/main").map { File("$it/java/com/kidslauncher/mdm/server/SystemAppEnable.kt") }.first { it.exists() }.readText()
        val body = text.substringAfter("internal fun enableAllowedSystemApps(")
        assertTrue(body.contains("systemAppsToEnable(allowlist, parentChoice, keepOff + stayedOut)"))
        val enable = body.indexOf("dpm.enableSystemApp(admin, pkg)")
        val readBack = body.indexOf("if (systemAppState(pm, pkg)?.installed == true)")
        assertTrue("enable $enable, read back $readBack", enable in 0 until readBack)
        assertTrue(body.substringAfter("} else {").substringBefore("}").contains("stayedOut += pkg"))
    }
}

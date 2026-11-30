package com.kidslauncher.mdm.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Design 149 §5: which system apps the parent turned on are installed for the user, and when. */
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
    fun `a requested allowlisted system app not installed for the user, once`() {
        val requested = listOf("com.example.calculator", "com.example.calculator", "com.example.camera", "com.example.store", "com.example.absent")
        assertEquals(listOf("com.example.calculator"), systemAppsToEnable(requested, requested, parentChoice = true, state))
    }

    /** M1 of 148 B's code QA: the bootstrap allowlisted AOSP's copies by name; only the parent's tick installs one. */
    @Test
    fun `an allowlisted app the parent never turned on is never asked`() {
        val allowlist = listOf("com.example.calculator", "com.example.gallery")
        assertEquals(listOf("com.example.gallery"), systemAppsToEnable(listOf("com.example.gallery"), allowlist, parentChoice = true, state))
        assertEquals(listOf("com.example.gallery"), asked)
        assertEquals(emptyList<String>(), systemAppsToEnable(emptyList(), allowlist, parentChoice = true, state))
    }

    @Test
    fun `only the parent's choice on the effective allowlist - never a fallback, an unmanaged phone or a blocked app`() {
        val requested = listOf("com.example.calculator")
        assertEquals(emptyList<String>(), systemAppsToEnable(requested, requested, parentChoice = false, state))
        assertEquals(emptyList<String>(), systemAppsToEnable(requested, null, parentChoice = true, state))
        // The relock blocked it: off the effective allowlist, so the install waits until the block lifts.
        val allowlist = effectiveAllowlist(requested, relockBlocked = setOf("com.example.calculator"))
        assertEquals(emptyList<String>(), systemAppsToEnable(requested, allowlist, parentChoice = true, state))
        assertEquals(emptyList<String>(), asked)
    }

    /** No skip set: an app that stayed out is asked again at the next call. */
    @Test
    fun `a failure is tried again`() {
        val requested = listOf("com.example.calculator")
        repeat(2) { assertEquals(requested, systemAppsToEnable(requested, requested, parentChoice = true, state)) }
        assertEquals(requested + requested, asked)
    }

    private fun source(name: String): String =
        listOf("src/main", "app/src/main").map { File("$it/java/com/kidslauncher/mdm/server/$name") }.first { it.exists() }.readText()

    /** §5: only a sync's apply, right after the device-owner check and before the lock, controllablePackages and the
     * plan; with the policy's request, the effective allowlist and the parent's choice. */
    @Test
    fun `the sync's apply installs before the lock and the plan`() {
        val text = source("AppEnforcer.kt")
        val held = text.substringAfter("private fun applyHeld(")
        val call = held.indexOf(
            "if (fromSync) {\n            enableRequestedSystemApps(\n                context, dpm, admin, policy?.installSystemApps.orEmpty(),\n" +
                "                effectiveAllowlist(policy?.allowlist, WindowRelock.blockedPackages(context)), parentChoice,\n",
        )
        val owner = held.indexOf("if (!dpm.isDeviceOwnerApp(context.packageName)) {")
        val lock = held.indexOf("TimeRulesRuntime.currentLock(")
        val controllable = held.indexOf("controllablePackages(pm)")
        val plan = held.indexOf("computeEnforcementPlan(")
        assertTrue("owner $owner, call $call, lock $lock, controllable $controllable, plan $plan", owner in 0 until call && call < lock && call < controllable && call < plan)
        assertEquals("called once", 1, text.split("enableRequestedSystemApps(").size - 1)
    }

    /** §5: the outcome is read back, and what stayed out in this try replaces [lastEnableFailed], which the report reads. */
    @Test
    fun `the enable is read back and the try's failures replace the last set`() {
        val body = source("SystemAppEnable.kt").substringAfter("internal fun enableRequestedSystemApps(")
        val enable = body.indexOf("dpm.enableSystemApp(admin, pkg)")
        val readBack = body.indexOf("if (systemAppState(pm, pkg)?.installed == true)")
        // Code QA L2: only a try (the parent's choice) replaces it; a fallback sync keeps the last try's word.
        val replaced = body.indexOf("if (parentChoice) lastEnableFailed = failed")
        assertTrue("enable $enable, read back $readBack, replaced $replaced", enable in 0 until readBack && readBack < replaced)
        assertTrue(body.substringAfter("} else {").substringBefore("}").contains("failed += pkg"))
        val worker = source("MdmSyncWorker.kt").substringAfter("private fun collectInstalledApps(").substringBefore("\n}\n")
        assertTrue(worker.contains(".withInstallState(installed, failed = packageName in lastEnableFailed)"))
    }
}

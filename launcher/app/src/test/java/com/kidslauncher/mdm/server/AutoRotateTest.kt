package com.kidslauncher.mdm.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Design 157 §3.1: the kid's "Roter skjermen" row, and the one place that writes Android's rotation keys. */
class AutoRotateTest {
    @Test
    fun `the row - only 1 is on, missing or unreadable is off, writable only with the app-op`() {
        assertEquals(AutoRotateRow(on = true, writable = true), autoRotateRow(1, true))
        assertEquals(AutoRotateRow(on = false, writable = true), autoRotateRow(0, true))
        assertEquals(AutoRotateRow(on = false, writable = false), autoRotateRow(null, false))
        assertEquals(AutoRotateRow(on = true, writable = false), autoRotateRow(1, null))
    }

    private fun code(file: File) = file.readText().replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\\n]*"), "")

    @Test
    fun `only QuickControls' setAutoRotate writes the rotation keys, the user rotation first`() {
        val root = listOf("src/main/java", "app/src/main/java").map(::File).first { it.exists() }
        for (file in root.walk().filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) && it.name != "QuickControls.kt" }) {
            val text = code(file)
            for (key in listOf("ACCELEROMETER_ROTATION", "USER_ROTATION")) assertFalse("${file.name}: $key", text.contains(key))
        }
        val quick = code(root.resolve("com/kidslauncher/mdm/server/QuickControls.kt"))
        assertEquals(2, Regex("""putRotation\(context, """).findAll(quick).count())
        val set = quick.substringAfter("suspend fun setAutoRotate(").substringBefore("\n    }")
        assertTrue(set.contains("withContext(Dispatchers.IO)") && set.contains("rotateWrites.withLock"))
        assertTrue(set.indexOf("USER_ROTATION") in 0 until set.indexOf("ACCELEROMETER_ROTATION"))
    }
}

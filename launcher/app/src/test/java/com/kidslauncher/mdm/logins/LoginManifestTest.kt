package com.kidslauncher.mdm.logins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Design 119b D1-D2: the Custom Tabs stub - installed disabled, exported with no permission in its own process `:cts`
 * (code QA L1), one filter with the action alone (no TWA, Auth Tab or feature category) - and its code, nothing but
 * constant answers.
 */
class LoginManifestTest {
    private val ns = "http://schemas.android.com/apk/res/android"
    private val doc = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        .let { DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(it) }

    private fun Element.children(tag: String): List<Element> = getElementsByTagName(tag).let { n -> (0 until n.length).map { n.item(it) as Element } }

    private fun Element.attr(name: String) = getAttributeNS(ns, name)

    /** Code only: the doc comments may name what the code must never do. */
    private fun code(path: String) = listOf("src/main/java", "app/src/main/java").map { File(it, "com/kidslauncher/mdm/$path") }
        .first { it.exists() }.readText()
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("//[^\\n]*"), "")

    @Test
    fun `the stub is disabled, exported, unguarded, in its own process, and takes the action alone`() {
        val stub = doc.documentElement.children("service").single { it.attr("name") == ".logins.CustomTabsStub" }
        assertEquals("false", stub.attr("enabled"))
        assertEquals("true", stub.attr("exported"))
        assertEquals("", stub.attr("permission"))
        assertEquals(":cts", stub.attr("process"))
        assertTrue(isCustomTabsStubProcess("me.vibb.launcher" + stub.attr("process")))
        val filter = stub.children("intent-filter").single()
        assertEquals(listOf("android.support.customtabs.action.CustomTabsService"), filter.children("action").map { it.attr("name") })
        assertTrue(filter.children("category").isEmpty())
        assertTrue(filter.children("data").isEmpty())
    }

    /** Code QA L1: nothing of Vibb One's start-up runs in the stub's process - the return comes before `instance`. */
    @Test
    fun `Application onCreate returns at once in the stub's process`() {
        val onCreate = code("Application.kt").substringAfter("override fun onCreate()")
        val guard = onCreate.indexOf("if (com.kidslauncher.mdm.logins.isCustomTabsStubProcess(getProcessName())) return\n")
        assertTrue(guard > 0)
        for (later in listOf("instance = this", "CallPolicyStore.refresh", "setDefaultUncaughtExceptionHandler", "BootClock.init")) {
            assertTrue(later, onCreate.indexOf(later) > guard)
        }
        assertTrue(!isCustomTabsStubProcess("me.vibb.launcher") && !isCustomTabsStubProcess(null))
    }

    /** Code QA L2, an allow-list: the class is its header and one-line constant overrides of androidx's abstract calls -
     * no block body, no `init`, no property, no `onCreate`/`onBind`/`onStartCommand`, nothing else. */
    @Test
    fun `the stub is nothing but constant one-line overrides`() {
        val text = code("logins/CustomTabsStub.kt")
        val header = "class CustomTabsStub : CustomTabsService() {"
        assertEquals(
            listOf(
                "package com.kidslauncher.mdm.logins", "import android.net.Uri", "import android.os.Bundle",
                "import androidx.browser.customtabs.CustomTabsService", "import androidx.browser.customtabs.CustomTabsSessionToken",
            ),
            text.substringBefore(header).lines().map { it.trim() }.filter { it.isNotEmpty() },
        )
        val body = text.substringAfter(header).substringBeforeLast("}")
        assertEquals("", text.substringAfterLast("}").trim())
        val one = Regex("""(?m)^ {4}override fun (\w+)\([^)\n]*\): [\w?]+ = (true|false|null|RESULT_FAILURE_DISALLOWED)$""")
        assertEquals("", one.replace(body, "").trim())
        assertEquals(
            listOf(
                "warmup", "newSession", "mayLaunchUrl", "extraCommand", "updateVisuals", "requestPostMessageChannel",
                "postMessage", "validateRelationship", "receiveFile",
            ).sorted(),
            one.findAll(body).map { it.groupValues[1] }.toList().sorted(),
        )
    }
}

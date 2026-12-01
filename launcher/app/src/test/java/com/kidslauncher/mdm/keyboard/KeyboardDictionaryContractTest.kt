package com.kidslauncher.mdm.keyboard

import com.kidslauncher.mdm.server.ServerJson
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Design 154 §3.5: the phone's pinned dictionary is the contract's (`keyboard_dictionary.json`, the server's
 * `keyboard_dictionary::tests` read the same file), and the API path is its route. */
class KeyboardDictionaryContractTest {
    private val contract = ServerJson.parseToJsonElement(
        javaClass.classLoader!!.getResource("keyboard_dictionary.json")!!.readText(),
    ).jsonObject

    @Test
    fun `the nb dictionary is the contract's`() {
        val nb = contract.getValue("dictionaries").jsonArray.map { it.jsonObject }.single { it.getValue("lang").jsonPrimitive.content == "nb" }
        assertEquals(nb.getValue("sha256").jsonPrimitive.content, KEYBOARD_DICTIONARY_NB.sha256)
        assertEquals(nb.getValue("size").jsonPrimitive.long, KEYBOARD_DICTIONARY_NB.size)
        assertEquals("nb", KEYBOARD_DICTIONARY_NB.lang)
    }

    @Test
    fun `the API's path is the route`() {
        val route = contract.getValue("route").jsonPrimitive.content
        val main = listOf("src/main", "app/src/main").map(::File).first { it.isDirectory }
        val api = File(main, "java/com/kidslauncher/mdm/server/MdmApi.kt").readText()
        assertTrue(route, "@GET(\"${route.removePrefix("/").replace("{sha256}", "{sha256}")}\")" in api)
        // The FileProvider serves the keyboard folder, and nothing reads the file but the hand-off.
        val paths = File(main, "res/xml/share_paths.xml").readText()
        assertTrue("<cache-path name=\"keyboard\" path=\"keyboard/\" />" in paths)
    }
}

package com.beprajwal.entercom.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `payloads.json` on a real phone. Android's `java.util.regex` is ICU-backed
 * (the host JVM's is the JDK's), and preset labels and names are trimmed on
 * `\X` grapheme clusters: the device must cut exactly where Swift does.
 */
@RunWith(AndroidJUnit4::class)
class PayloadVectorsDeviceTest {
    private fun cases(kind: String): List<JsonObject> {
        val text = InstrumentationRegistry.getInstrumentation().context.assets.open("payloads.json").use {
            it.readBytes().toString(Charsets.UTF_8)
        }
        return JsonParser.parseString(text).asJsonObject.getAsJsonArray("cases").map { it.asJsonObject }
            .filter { it.get("kind").asString == kind }
            .also { check(it.isNotEmpty()) { "no $kind cases" } }
    }

    private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun textPresetLabelsTrimLikeSwift() {
        for (c in cases("textPreset.encode")) {
            val id = c.get("id").asString
            val preset = TextPreset(c.get("label").asString, c.get("urgent").asBoolean)
            val expect = c.getAsJsonObject("expect")
            assertEquals(id, expect.get("label").asString, preset.label)
            assertArrayEquals(id, hex(expect.get("payload").asString), preset.payload)
        }
    }

    @Test
    fun helloNamesTrimLikeSwift() {
        for (c in cases("hello.encode")) {
            val id = c.get("id").asString
            assertArrayEquals(id, hex(c.getAsJsonObject("expect").get("payload").asString), Hello.payload(c.get("name").asString))
        }
    }

    @Test
    fun graphemeClustersMatchTheHost() {
        // The four cluster kinds A1 found: a flag pair, a ZWJ family, a
        // combining accent and CR LF.
        assertEquals(
            listOf("🇳🇵", "👨‍👩‍👧", "é", "\r\n"),
            Text.characters("🇳🇵👨‍👩‍👧é\r\n"),
        )
    }
}

package com.beprajwal.entercom.loop

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

/**
 * The golden vectors the Swift tests export to `fixtures/` at the repository
 * root (android spec §3). Gradle passes the directory as `entercom.fixtures`.
 * Bytes are lower-case hex; 64-bit values are 16 hex digits.
 */
object Fixtures {
    private val dir: File by lazy {
        val path = System.getProperty("entercom.fixtures") ?: error("entercom.fixtures is not set (run through Gradle)")
        File(path).also { check(it.isDirectory) { "no fixtures at $it" } }
    }

    fun load(name: String): JsonObject =
        JsonParser.parseString(File(dir, "$name.json").readText(Charsets.UTF_8)).asJsonObject

    fun cases(name: String): List<JsonObject> = load(name).getAsJsonArray("cases").map { it.asJsonObject }

    fun cases(name: String, kind: String): List<JsonObject> =
        cases(name).filter { it.str("kind") == kind }.also { check(it.isNotEmpty()) { "no $kind cases in $name" } }

    fun hex(text: String): ByteArray {
        require(text.length % 2 == 0) { "odd hex length" }
        return ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

fun JsonObject.str(key: String): String = get(key).asString
fun JsonObject.int(key: String): Int = get(key).asInt
fun JsonObject.bool(key: String): Boolean = get(key).asBoolean
fun JsonObject.obj(key: String): JsonObject = getAsJsonObject(key)
fun JsonObject.bytes(key: String): ByteArray = Fixtures.hex(str(key))
fun JsonObject.u64(key: String): ULong = str(key).toULong(16)
fun JsonObject.isNull(key: String): Boolean = !has(key) || get(key).isJsonNull
fun JsonObject.strings(key: String): List<String> = getAsJsonArray(key).map(JsonElement::getAsString)
val JsonObject.id: String get() = str("id")

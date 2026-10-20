package com.beprajwal.entercom

import android.annotation.SuppressLint
import android.content.Context

private val callSignWords = listOf(
    "ALFA", "BRAVO", "CHARLIE", "DELTA", "ECHO", "FOXTROT", "GOLF", "HOTEL", "INDIA",
    "JULIETT", "KILO", "LIMA", "MIKE", "NOVEMBER", "OSCAR", "PAPA", "QUEBEC", "ROMEO",
    "SIERRA", "TANGO", "UNIFORM", "VICTOR", "WHISKEY", "XRAY", "YANKEE", "ZULU",
)

/** Same unsigned node-to-name mapping as Swift Settings.CallSign; this never creates another identity. */
fun generatedCallSign(raw: ULong): String {
    val word = callSignWords[(raw % 26uL).toInt()]
    val number = ((raw / 26uL) % 100uL).toString().padStart(2, '0')
    return "$word-$number"
}

/** Existing app preferences and A3 identity, shared by settings, service and application state. */
class CallSignStore(context: Context) {
    private val preferences = context.getSharedPreferences("entercom", Context.MODE_PRIVATE)
    private val identity = NodeIdStore(context)
    fun load(): String = preferences.getString("call-sign", null) ?: generatedCallSign(identity.load().raw)

    /** Return/blur use this same commit; a blank edit keeps the prior name and unchanged edits do no I/O. */
    @SuppressLint("UseKtx") // Persisted identity/copy must not report success after commit() returns false.
    fun save(name: String): String {
        val prior = load()
        val trimmed = trimmedCallSign(name)
        if (trimmed.isEmpty() || trimmed == prior) return prior
        check(preferences.edit().putString("call-sign", trimmed).commit()) { "Could not persist call sign" }
        return trimmed
    }
}

internal fun trimmedCallSign(name: String): String = name.trim(::swiftWhitespaceOrNewline)

/** Foundation .whitespacesAndNewlines includes NEL and zero-width space, unlike Kotlin trim(). */
private fun swiftWhitespaceOrNewline(char: Char): Boolean = when (char) {
    in '\u0009'..'\u000D', '\u0020', '\u0085', '\u00A0', '\u1680',
    in '\u2000'..'\u200B', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000' -> true
    else -> false
}

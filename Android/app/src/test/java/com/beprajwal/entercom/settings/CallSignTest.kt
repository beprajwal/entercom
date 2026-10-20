package com.beprajwal.entercom.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.beprajwal.entercom.CallSignStore
import com.beprajwal.entercom.NodeIdStore
import com.beprajwal.entercom.generatedCallSign
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CallSignTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val preferences = context.getSharedPreferences("entercom", Context.MODE_PRIVATE)
    @Before fun clear() { assertTrue(preferences.edit().clear().commit()) }

    @Test fun deterministicCallSignUsesUnsignedNodeAndEveryWord() {
        assertEquals("KILO-42", generatedCallSign(1102uL))
        assertEquals("ALFA-01", generatedCallSign(26uL))
        assertEquals("PAPA-00", generatedCallSign(ULong.MAX_VALUE))
        val words = listOf("ALFA", "BRAVO", "CHARLIE", "DELTA", "ECHO", "FOXTROT", "GOLF", "HOTEL", "INDIA", "JULIETT", "KILO", "LIMA", "MIKE", "NOVEMBER", "OSCAR", "PAPA", "QUEBEC", "ROMEO", "SIERRA", "TANGO", "UNIFORM", "VICTOR", "WHISKEY", "XRAY", "YANKEE", "ZULU")
        words.forEachIndexed { index, word -> assertEquals("$word-42", generatedCallSign(26uL * 42uL + index.toULong())) }
    }

    @Test fun generatedDefaultReusesStableNonzeroA3IdentityAcrossInstances() {
        val first = CallSignStore(context).load()
        val node = NodeIdStore(context).load()
        assertNotEquals(0uL, node.raw)
        assertEquals(generatedCallSign(node.raw), first)
        assertEquals(first, CallSignStore(context).load())
        assertEquals(setOf("node-id"), preferences.all.keys)
    }

    @Test fun maximumUnsignedIdentityRoundTripsThroughExistingStoreWithoutReplacement() {
        assertTrue(preferences.edit().putString("node-id", "ffffffffffffffff").commit())
        assertEquals(ULong.MAX_VALUE, NodeIdStore(context).load().raw)
        assertEquals("PAPA-00", CallSignStore(context).load())
        assertEquals("PAPA-00", CallSignStore(context).save(" \n\t"))
        assertEquals("ffffffffffffffff", preferences.getString("node-id", null))
    }

    @Test fun existingAarabNameSurvivesLoadBlankSaveAndRecreation() {
        assertTrue(preferences.edit().putString("call-sign", "AARAB").commit())
        val store = CallSignStore(context)
        assertEquals("AARAB", store.load())
        assertEquals("AARAB", store.save("\n \t\r"))
        assertEquals("AARAB", CallSignStore(context).load())
        assertFalse(preferences.contains("node-id"))
    }

    @Test fun saveTrimsSwiftWhitespaceWithoutChangingCaseInteriorOrAddingLengthLimit() {
        val store = CallSignStore(context)
        val longName = "mára  North " + "x".repeat(120)
        assertEquals(longName, store.save("\u200B\u0085\u00A0\n$longName\u3000\u2029"))
        assertEquals(longName, CallSignStore(context).load())
        assertEquals("\u001Ckept\u001F", store.save("\u001Ckept\u001F"))
    }

    @Test fun blankAndUnchangedEditsDoNotWriteAndCommitFailureKeepsPriorName() {
        assertTrue(preferences.edit().putString("call-sign", "AARAB").commit())
        var writes = 0
        val failing = object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                writes++
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit() = false
                }
            }
        }
        val wrapped = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) = failing
        }
        val store = CallSignStore(wrapped)
        assertEquals("AARAB", store.save(" \n "))
        assertEquals("AARAB", store.save(" AARAB "))
        assertEquals(0, writes)
        assertThrows(IllegalStateException::class.java) { store.save("Mara") }
        assertEquals(1, writes)
        assertEquals("AARAB", store.load())
    }
}

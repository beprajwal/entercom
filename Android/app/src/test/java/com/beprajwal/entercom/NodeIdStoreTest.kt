package com.beprajwal.entercom

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NodeIdStoreTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val preferences = context.getSharedPreferences("entercom", Context.MODE_PRIVATE)

    @Before
    fun clearIdentity() {
        assertTrue(preferences.edit().clear().commit())
    }

    @Test
    fun identityIsStableAcrossStoreInstances() {
        val first = NodeIdStore(context).load()
        assertEquals(first, NodeIdStore(context).load())
        assertNotEquals(0uL, first.raw)
    }

    @Test
    fun regenerationPersistsANewIdentity() {
        val store = NodeIdStore(context)
        val original = store.load()
        val replacement = store.regenerate()
        assertNotEquals(original, replacement)
        assertEquals(replacement, NodeIdStore(context).load())
    }

    @Test
    fun storedIdentityIsSixteenLowercaseHexDigits() {
        val node = NodeIdStore(context).load()
        val stored = preferences.getString("node-id", null)
        assertTrue(stored?.matches(Regex("[0-9a-f]{16}")) == true)
        assertEquals(node.toString(), stored)
    }

    @Test
    fun failedCommitDoesNotReportADurableIdentity() {
        val failingPreferences = object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }

                    override fun commit(): Boolean = false
                }
            }
        }
        val failingContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = failingPreferences
        }
        val store = NodeIdStore(failingContext)
        assertThrows(IllegalStateException::class.java) { store.load() }
        assertThrows(IllegalStateException::class.java) { store.regenerate() }
    }
}

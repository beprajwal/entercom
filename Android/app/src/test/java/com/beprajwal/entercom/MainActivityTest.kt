package com.beprajwal.entercom

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MainActivityTest {
    @Test fun coldAndSingleTopInvitesSurviveSavedState() {
        val cold = Intent(Intent.ACTION_VIEW, Uri.parse("entercom://join/cold"))
        val controller = Robolectric.buildActivity(MainActivity::class.java, cold).create()
        val firstState = Bundle()
        controller.saveInstanceState(firstState)
        assertEquals("entercom://join/cold", firstState.getString("invite"))
        controller.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse("entercom://join/warm")))
        val warmState = Bundle()
        controller.saveInstanceState(warmState)
        assertEquals("entercom://join/warm", warmState.getString("invite"))
        controller.destroy()
        val restored = Robolectric.buildActivity(MainActivity::class.java, cold).create(warmState)
        val restoredState = Bundle()
        restored.saveInstanceState(restoredState)
        assertEquals("entercom://join/warm", restoredState.getString("invite"))
        restored.destroy()
    }
}

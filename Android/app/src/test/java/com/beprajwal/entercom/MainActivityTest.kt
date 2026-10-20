package com.beprajwal.entercom

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.beprajwal.entercom.loop.LoopInvite
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
class MainActivityTest {
    @Before fun bindingsAreDeliveredByNavigationTests() {
        val app=RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app,OnAirService::class.java))
    }
    @Test fun coldAndSingleTopInvitesRemainOnlyInRetainedMemory() {
        val original=LoopInvite.url(goldenLoop())
        val controller=Robolectric.buildActivity(MainActivity::class.java,Intent(Intent.ACTION_VIEW,Uri.parse(original))).create()
        assertEquals(original,controller.get().model.state.value.input)
        val fresh="entercom://join/warm"
        controller.newIntent(Intent(Intent.ACTION_VIEW,Uri.parse(fresh)))
        assertEquals(fresh,controller.get().model.state.value.input)
        val saved=Bundle();controller.saveInstanceState(saved)
        assertNoInvite(saved)
        controller.destroy()
        // Process-style recreation gets no pending offer from the Bundle or old ACTION_VIEW intent.
        val restored=Robolectric.buildActivity(MainActivity::class.java,Intent(Intent.ACTION_VIEW,Uri.parse(original))).create(saved)
        assertEquals("",restored.get().model.state.value.input)
        restored.destroy()
    }
    @Test fun rotationKeepsSameApplicationBoundViewModelAndPendingInvite() {
        val text=LoopInvite.url(goldenLoop())
        val controller=Robolectric.buildActivity(MainActivity::class.java,Intent(Intent.ACTION_VIEW,Uri.parse(text))).create().start().resume()
        val model=controller.get().model
        controller.recreate()
        assertSame(model,controller.get().model)
        assertEquals(text,controller.get().model.state.value.input)
        val saved=Bundle();controller.saveInstanceState(saved);assertNoInvite(saved)
        controller.pause().stop().destroy()
    }
    @Test fun openingInviteNeverSpontaneouslyRequestsNearbyOrCameraPermission() {
        val app=RuntimeEnvironment.getApplication();shadowOf(app).denyPermissions(*Permissions.required.toTypedArray())
        val controller=Robolectric.buildActivity(MainActivity::class.java,
            Intent(Intent.ACTION_VIEW,Uri.parse(LoopInvite.url(goldenLoop())))).create().start().resume()
        assertNull(controller.get().model.state.value.permissionRequest)
        assertNull(shadowOf(controller.get()).lastRequestedPermission)
        assertFalse(controller.get().model.state.value.cameraEnabled)
        controller.pause().stop().destroy()
    }
    private fun assertNoInvite(bundle:Bundle) {
        for(key in bundle.keySet()) {
            val value=bundle.get(key)
            if(value is Bundle)assertNoInvite(value)
            if(value is String)assertFalse("Unexpected secret under $key",value.contains("entercom://join"))
        }
        assertFalse(bundle.containsKey("invite"));assertFalse(bundle.containsKey("pending-join-invite"))
    }
}

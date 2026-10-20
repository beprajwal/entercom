package com.beprajwal.entercom

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.beprajwal.entercom.loop.LoopInvite
import org.junit.Assert.*
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
class MainActivityTest {
    @Before fun deliverBindingsExplicitly() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, OnAirService::class.java))
    }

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

    @Test fun permissionResultBeforeBindingRestoresCapturedJoin() = recreatedJoin(permissionBeforeBinding = true)

    @Test fun bindingBeforePermissionResultRestoresCapturedJoin() = recreatedJoin(permissionBeforeBinding = false)

    private fun recreatedJoin(permissionBeforeBinding: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(*Permissions.required.toTypedArray())
        app.getSharedPreferences("entercom", Context.MODE_PRIVATE).edit().putString("call-sign", "CAPTURED").commit()
        val original = goldenLoop()
        val controller = Robolectric.buildActivity(MainActivity::class.java,
            Intent(Intent.ACTION_VIEW, Uri.parse(LoopInvite.url(original)))).create().start().resume()
        requestJoin(controller.get())
        val requestCode = shadowOf(controller.get()).lastRequestedPermission.requestCode
        val saved = Bundle()
        controller.saveInstanceState(saved).pause().stop().destroy()
        app.getSharedPreferences("entercom", Context.MODE_PRIVATE).edit().putString("call-sign", "LATER").commit()
        val restored = Robolectric.buildActivity(MainActivity::class.java).create(saved).start().resume()
        restored.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse("entercom://join/unrelated")))
        val serviceController = Robolectric.buildService(OnAirService::class.java).create()
        val service = serviceController.get()
        service.dependencies = OnAirDependencies(executorFactory = { InlineBleExecutor() }, radioFactory = { _, _ -> FakeBleRadio() },
            speechFactory = { object : PresetSpeech { override fun speak(text: String) {} ; override fun shutdown() {} } })
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setState(BluetoothAdapter.STATE_ON)
        if (!permissionBeforeBinding) connect(restored.get(), service)
        assertNull(service.session.value)
        shadowOf(app).grantPermissions(*Permissions.required.toTypedArray())
        restored.get().onRequestPermissionsResult(requestCode, Permissions.required.toTypedArray(), IntArray(Permissions.required.size) { PackageManager.PERMISSION_GRANTED })
        if (permissionBeforeBinding) {
            assertNull(service.session.value)
            connect(restored.get(), service)
        }
        assertEquals(original.loopId, service.session.value?.loop?.loopId)
        assertEquals("CAPTURED", service.session.value?.callSign)
        val joined = service.activeStack
        connect(restored.get(), service)
        assertSame(joined, service.activeStack)
        service.offAir()
        restored.pause().stop().destroy()
        serviceController.destroy()
    }

    @Test fun permissionDenialClearsCapturedJoinAndOpeningLinkNeverAutojoins() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(*Permissions.required.toTypedArray())
        val controller = Robolectric.buildActivity(MainActivity::class.java,
            Intent(Intent.ACTION_VIEW, Uri.parse(LoopInvite.url(goldenLoop())))).create().start().resume()
        val serviceController = Robolectric.buildService(OnAirService::class.java).create()
        connect(controller.get(), serviceController.get())
        assertNull(serviceController.get().session.value)
        requestJoin(controller.get())
        val requestCode = shadowOf(controller.get()).lastRequestedPermission.requestCode
        controller.get().onRequestPermissionsResult(requestCode, Permissions.required.toTypedArray(), IntArray(Permissions.required.size) { PackageManager.PERMISSION_DENIED })
        val saved = Bundle()
        controller.saveInstanceState(saved).pause().stop().destroy()
        shadowOf(app).grantPermissions(*Permissions.required.toTypedArray())
        val restored = Robolectric.buildActivity(MainActivity::class.java).create(saved).start().resume()
        connect(restored.get(), serviceController.get())
        assertNull(serviceController.get().session.value)
        restored.pause().stop().destroy()
        serviceController.destroy()
    }

    // No Compose testing dependency in :app: deliver the same request and binder callbacks directly.
    private fun requestJoin(activity: MainActivity) {
        MainActivity::class.java.getDeclaredMethod("requestJoin").apply { isAccessible = true }.invoke(activity)
    }

    private fun connect(activity: MainActivity, service: OnAirService) {
        val connection = MainActivity::class.java.getDeclaredField("connection").apply { isAccessible = true }.get(activity) as ServiceConnection
        connection.onServiceConnected(ComponentName(activity, OnAirService::class.java), service.onBind(null))
    }
}

package com.beprajwal.entercom.notification

import android.content.ComponentName
import android.content.pm.PackageManager
import android.service.quicksettings.TileService
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.beprajwal.entercom.OnAirService
import com.beprajwal.entercom.locked.*
import com.beprajwal.entercom.tiles.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackgroundSurfaceDeviceTest {
    @Test fun tileServicesAreGuardedAndActionsContainOnlyProcessMetadata() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        for(type in listOf(TalkTileService::class.java,UrgentTileService::class.java)) {
            val info=context.packageManager.getServiceInfo(ComponentName(context,type),PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
            assertTrue(info.exported);assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE",info.permission)
            assertTrue(info.metaData.getBoolean(TileService.META_DATA_ACTIVE_TILE));assertEquals(context.applicationInfo.processName,info.processName)
        }
        val request=ActionRequest(SessionRef(SessionKey("device-probe"),Long.MAX_VALUE),LockedAction.StopTalk,ActionSource.Notification)
        val intent=NotificationActions.intent(context,request)
        assertEquals(OnAirService::class.java.name,intent.component!!.className)
        assertNull(intent.extras);assertEquals(request,NotificationActions.parse(intent))
        assertTrue(NotificationActions.pending(context,request).isImmutable)
        assertTrue(NotificationActions.openActivity(context).isActivity)
    }
}

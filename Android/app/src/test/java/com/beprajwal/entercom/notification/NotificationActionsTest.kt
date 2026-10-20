package com.beprajwal.entercom.notification
import android.content.Intent
import com.beprajwal.entercom.OnAirService
import com.beprajwal.entercom.MainActivity
import com.beprajwal.entercom.locked.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
@RunWith(RobolectricTestRunner::class)
class NotificationActionsTest {
    private val context=RuntimeEnvironment.getApplication()
    private val ref=SessionRef(SessionKey("random /+é"),7)
    @Test fun actionsRoundTripByLabelUrgencySourceAndSessionWithoutSecrets() {
        for(action in listOf(LockedAction.ToggleTalk,LockedAction.StopTalk,LockedAction.Urgent,LockedAction.Preset(KeyRef("WAIT / + & é",true)))){
            val request=ActionRequest(ref,action,ActionSource.Notification)
            val intent=NotificationActions.intent(context,request)
            assertEquals(OnAirService::class.java.name,intent.component!!.className)
            assertEquals(request,NotificationActions.parse(intent));assertNull(intent.extras)
        }
    }
    @Test fun malformedActionsCannotBecomeColdStartsOrDefaultCommands() {
        val valid=NotificationActions.intent(context,ActionRequest(ref,LockedAction.StopTalk,ActionSource.Notification))
        assertNull(NotificationActions.parse(Intent()))
        assertNull(NotificationActions.parse(Intent(valid).setAction("arbitrary")))
        assertNull(NotificationActions.parse(Intent(valid).setData(android.net.Uri.parse("entercom-action://surface/stop"))))
    }
    @Test fun immutableForegroundActionsHaveUniqueIdentityAndDirectActivityFallback() {
        val a=NotificationActions.pending(context,ActionRequest(ref,LockedAction.ToggleTalk,ActionSource.Notification))
        val b=NotificationActions.pending(context,ActionRequest(ref,LockedAction.StopTalk,ActionSource.Notification))
        val c=NotificationActions.pending(context,ActionRequest(ref.copy(generation=8),LockedAction.StopTalk,ActionSource.Notification))
        assertNotEquals(a,b);assertNotEquals(b,c);assertTrue(a.isImmutable)
        assertTrue(shadowOf(a).isForegroundService)
        val open=NotificationActions.openActivity(context)
        assertTrue(open.isActivity);assertTrue(open.isImmutable)
        assertEquals(MainActivity::class.java.name,shadowOf(open).savedIntent.component!!.className)
        assertNull(shadowOf(open).savedIntent.extras)
    }
}

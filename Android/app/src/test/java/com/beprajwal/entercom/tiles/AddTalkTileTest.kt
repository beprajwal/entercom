package com.beprajwal.entercom.tiles
import android.app.StatusBarManager
import androidx.activity.ComponentActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
@RunWith(RobolectricTestRunner::class)
class AddTalkTileTest {
    @Test fun explicitResumedActivityAsksOnceAndReportsActualResultWithoutRetry() {
        val controller=Robolectric.buildActivity(ComponentActivity::class.java).setup();var calls=0
        var callback:((Int)->Unit)?=null
        val helper=AddTalkTile(controller.get(),TileAddRequester{activity,component,_,_,result->
            assertEquals(activity.packageName,component.packageName);assertEquals(TalkTileService::class.java.name,component.className)
            calls++;callback=result
        })
        try {
            val results=mutableListOf<AddTileResult>();helper.request(results::add);helper.request(results::add);assertEquals(1,calls)
            callback!!(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED);assertEquals(listOf(AddTileResult.Added),results)
            helper.request(results::add);callback!!(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED)
            helper.request(results::add);callback!!(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED)
            assertEquals(listOf(AddTileResult.Added,AddTileResult.AlreadyAdded,AddTileResult.Declined),results);assertEquals(3,calls)
            for(result in results)assertTrue(result.guidance.contains("URGENT KEY"))
        }finally{helper.close();controller.pause().stop().destroy()}
    }
    @Test fun backgroundFailureAndClosedCallbackNeverInventAddedOrRelaunch() {
        val controller=Robolectric.buildActivity(ComponentActivity::class.java).setup();var calls=0
        var callback:((Int)->Unit)?=null
        val helper=AddTalkTile(controller.get(),TileAddRequester{_,_,_,_,result->calls++;callback=result})
        try {
            val results=mutableListOf<AddTileResult>();controller.pause().stop();helper.request(results::add)
            assertEquals(listOf(AddTileResult.NeedsForeground),results);assertEquals(0,calls)
            controller.start().resume();helper.request(results::add);helper.close();callback!!(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED)
            assertEquals(1,results.size);assertEquals(1,calls)
        }finally{helper.close();controller.pause().stop().destroy()}
    }
    @Test fun unavailablePlatformReportsGuidanceWithoutCrashing() {
        val controller=Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val helper=AddTalkTile(controller.get(),TileAddRequester{_,_,_,_,_->throw SecurityException("denied")})
        try {var result:AddTileResult?=null;helper.request{result=it};assertEquals(AddTileResult.Unavailable,result)}
        finally{helper.close();controller.pause().stop().destroy()}
    }
}

package com.beprajwal.entercom.tiles

import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.beprajwal.entercom.R

enum class AddTileResult(val guidance:String){
    Added("TALK TILE ADDED · ADD URGENT KEY IN QUICK SETTINGS EDIT"),AlreadyAdded("TALK TILE ALREADY ADDED · ADD URGENT KEY IN QUICK SETTINGS EDIT"),
    Declined("TALK TILE NOT ADDED · ADD TALK OR URGENT KEY IN QUICK SETTINGS EDIT"),
    Unavailable("TILE ADD UNAVAILABLE · USE QUICK SETTINGS EDIT"),NeedsForeground("OPEN ENTERCOM TO ADD THE TALK TILE")
}
fun interface TileAddRequester {
    fun request(activity:Activity,component:ComponentName,label:String,icon:Icon,onResult:(Int)->Unit)
}
/** One explicit foreground request. System refusal/error is guidance, never automatic retry. */
class AddTalkTile(private val activity:Activity,private val requester:TileAddRequester=TileAddRequester{host,component,label,icon,result->
    host.getSystemService(StatusBarManager::class.java).requestAddTileService(component,label,icon,host.mainExecutor,result)
}):AutoCloseable {
    private var closed=false
    private var pending=false
    private var generation=0L
    fun request(onResult:(AddTileResult)->Unit){
        if(closed||pending)return
        if(activity.isFinishing||activity.isDestroyed||(activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED)!=true){
            onResult(AddTileResult.NeedsForeground);return
        }
        pending=true;val current=++generation
        try{
            requester.request(activity,ComponentName(activity,TalkTileService::class.java),activity.getString(R.string.talk_tile_label),
                Icon.createWithResource(activity,R.drawable.ic_talk_tile)){result->
                if(closed||!pending||current!=generation)return@request
                pending=false
                onResult(when(result){StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED->AddTileResult.Added
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED->AddTileResult.AlreadyAdded
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED->AddTileResult.Declined
                    else->AddTileResult.Unavailable})
            }
        }catch(_:SecurityException){pending=false;onResult(AddTileResult.Unavailable)}
        catch(_:IllegalStateException){pending=false;onResult(AddTileResult.Unavailable)}
    }
    override fun close(){closed=true;pending=false;generation++}
}

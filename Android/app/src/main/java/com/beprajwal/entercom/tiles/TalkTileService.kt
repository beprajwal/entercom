package com.beprajwal.entercom.tiles

import android.content.ComponentName
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.beprajwal.entercom.R
import com.beprajwal.entercom.locked.*
import com.beprajwal.entercom.notification.NotificationActions
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

/** Narrow platform ports keep host tests away from System UI/BLE while observing the real process state. */
internal data class TileEnvironment(val state:StateFlow<LockedSurfaceState>,val nowMillis:()->Long,
    val send:(ActionRequest)->Unit,val openApp:()->Unit,val render:(TileModel)->Unit,
    val dispatcher:CoroutineDispatcher=Dispatchers.Main.immediate,val nowElapsedMillis:()->Long?={null})

abstract class OnAirTileService:TileService() {
    internal var environment:TileEnvironment?=null
    private var work:CoroutineScope?=null
    private var observing:Job?=null
    protected abstract val urgent:Boolean
    private var destroyed=false
    private fun bindings():TileEnvironment=environment?:TileEnvironment(LockedSurfaceStore.process.state,System::currentTimeMillis,
        send={request->try{startForegroundService(NotificationActions.intent(this,request))}
            catch(_:IllegalStateException){openApp()}catch(_:SecurityException){openApp()}},
        openApp={openApp()},render={model->render(model)},nowElapsedMillis={android.os.SystemClock.elapsedRealtime()}).also{environment=it}
    private fun model(state:LockedSurfaceState,env:TileEnvironment)=if(urgent)TileModel.urgent(state,env.nowElapsedMillis()?:env.nowMillis()) else TileModel.talk(state,env.nowMillis(),env.nowElapsedMillis())
    override fun onStartListening(){
        super.onStartListening();if(destroyed)return
        observing?.cancel()
        val env=bindings();val scope=work?:CoroutineScope(SupervisorJob()+env.dispatcher).also{work=it}
        observing=scope.launch {
            env.state.collectLatest { state->
                env.render(model(state,env))
                // Pure display expiry/countdown while System UI is listening; no recorder/send timer.
                while(state.content.mode==LockedMode.Talking||state.pressed?.let{it.untilMillis>(env.nowElapsedMillis()?:env.nowMillis())}==true){
                    delay(1000);env.render(model(state,env))
                }
            }
        }
    }
    override fun onStopListening(){observing?.cancel();observing=null;super.onStopListening()}
    override fun onTileRemoved(){onStopListening();super.onTileRemoved()}
    override fun onClick(){
        super.onClick();if(destroyed)return
        val env=bindings();val current=env.state.value;val model=model(current,env)
        if(model.opensActivity){env.openApp();return}
        val session=current.session?:return
        val action=model.action?:return
        env.send(ActionRequest(session,action,ActionSource.Tile))
    }
    private fun render(model:TileModel){
        qsTile?.apply {
            label=model.label;subtitle=model.subtitle;contentDescription=model.description
            icon=Icon.createWithResource(this@OnAirTileService,if(urgent)R.drawable.ic_urgent_tile else R.drawable.ic_talk_tile)
            state=when(model.state){SurfaceTileState.Unavailable->Tile.STATE_UNAVAILABLE;SurfaceTileState.Inactive->Tile.STATE_INACTIVE;SurfaceTileState.Active->Tile.STATE_ACTIVE}
            updateTile()
        }
    }
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated") // API 33 has no PendingIntent overload.
    @Suppress("DEPRECATION") // Intent overload is the required API 33 compatibility path; 34+ requires PendingIntent.
    private fun openApp(){
        try{
            if(Build.VERSION.SDK_INT>=34)startActivityAndCollapse(NotificationActions.openActivity(this))
            else startActivityAndCollapse(NotificationActions.activityIntent(this))
        }catch(_:android.content.ActivityNotFoundException){}catch(_:SecurityException){}
    }
    override fun onDestroy(){destroyed=true;observing?.cancel();observing=null;work?.cancel();work=null;super.onDestroy()}
}
class TalkTileService:OnAirTileService(){override val urgent=false}

/** Service events request re-observation; this never binds or starts the on-air service. */
object TileRefresh {
    fun request(context:android.content.Context){
        for(type in listOf(TalkTileService::class.java,UrgentTileService::class.java))try{
            TileService.requestListeningState(context,ComponentName(context,type))
        }catch(_:SecurityException){}catch(_:IllegalArgumentException){}
    }
}

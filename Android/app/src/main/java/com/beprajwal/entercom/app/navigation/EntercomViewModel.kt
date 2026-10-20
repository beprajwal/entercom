package com.beprajwal.entercom.app.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.lifecycle.AndroidViewModel
import com.beprajwal.entercom.*
import com.beprajwal.entercom.app.loop.*
import com.beprajwal.entercom.core.RosterEntry
import com.beprajwal.entercom.loop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class AppEnvironment(
    val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    val bind: (ServiceConnection)->Boolean,
    val unbind: (ServiceConnection)->Unit,
    val missingPermissions: ()->List<String>,
    val bluetoothEnabled: ()->Boolean,
    val cameraGranted: ()->Boolean,
) {
    companion object {
        @SuppressLint("MissingPermission")
        fun application(app: Application)=AppEnvironment(bind={app.bindService(Intent(app,OnAirService::class.java),it,Context.BIND_AUTO_CREATE)},
            unbind=app::unbindService,missingPermissions={Permissions.missing(app)},
            bluetoothEnabled={try{app.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled==true}catch(_:SecurityException){false}},
            cameraGranted={app.checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED})
    }
}
enum class PermissionKind { BLUETOOTH, CAMERA }
data class PermissionRequest(val id: Long,val kind: PermissionKind)
data class AppState(
    val loop: LoopState=LoopState(), val pairing: PairingState=PairingState(),val talk: TalkState=TalkState(),
    val roster: List<RosterEntry> = emptyList(),val callSign: String="REALME",val input: String="",
    val name: String="",val draft: KeyDraft=KeyDraft.from(LoopTemplate.RIDE),val choice: TemplateId=TemplateId.RIDE,
    val cameraEnabled: Boolean=false,val cameraNeedsSettings: Boolean=false,val permissionRequest: PermissionRequest?=null,
    val error: String?=null,val connected: Boolean=false,
)

/** Application binding and memory-only drafts survive rotation; the service owns every radio and invite. */
class EntercomViewModel internal constructor(application: Application,private val environment: AppEnvironment):AndroidViewModel(application),AutoCloseable {
    constructor(application: Application):this(application,AppEnvironment.application(application))
    private val owner=SupervisorJob()
    private val work=CoroutineScope(owner+environment.main)
    private val mutable=MutableStateFlow(AppState(callSign=application.getSharedPreferences("entercom",Context.MODE_PRIVATE).getString("call-sign","REALME")?:"REALME"))
    val state: StateFlow<AppState> = mutable.asStateFlow()
    @SuppressLint("StaticFieldLeak") // Application-context binding intentionally retains its service until onCleared/close unbinds.
    private var service:OnAirService?=null
    private var collectors:Job?=null
    private var closed=false
    private var bound=false
    private var ticket=0L
    private var actionGeneration=0L
    private var pendingAction:(suspend(OnAirService)->Unit)?=null
    private var pendingInvite:String?=null
    private var inviteDelivery:Job?=null
    private var cameraWanted=false
    private var customDraft=KeyDraft()
    internal val connection=object:ServiceConnection {
        override fun onServiceConnected(name:ComponentName,binder:IBinder){
            if(closed)return
            val connected=(binder as? OnAirService.LocalBinder)?.service ?: return
            service=connected;mutable.value=mutable.value.copy(connected=true);collectors?.cancel()
            collectors=work.launch {
                launch{connected.coordinator().state.collect { next->
                    mutable.value=mutable.value.copy(loop=next)
                    if(next.load==LoopLoad.Ready){
                        val valid=next.route.validated(next.library)
                        if(valid!=next.route)connected.coordinator().navigate(valid)
                    }
                    if(next.route!=LoopRoute.Join){cameraWanted=false;mutable.value=mutable.value.copy(cameraEnabled=false)}
                }}
                launch{connected.pairing().state.collect{mutable.value=mutable.value.copy(pairing=it)}}
                launch{connected.talkState.collect{mutable.value=mutable.value.copy(talk=it)}}
                launch{connected.roster.collect{mutable.value=mutable.value.copy(roster=it)}}
            }
            connected.restoreLoops()
            deliverInvite();resumePending()
        }
        override fun onServiceDisconnected(name:ComponentName){collectors?.cancel();collectors=null;service=null;mutable.value=mutable.value.copy(connected=false)}
    }
    init {bound=environment.bind(connection)}
    private fun command(action:suspend()->Unit){work.launch{if(!closed)action()}}
    private fun invalidateAction(){
        actionGeneration++;pendingAction=null
        mutable.value=mutable.value.copy(permissionRequest=null)
    }
    private fun navigation(action:suspend()->Unit){
        invalidateAction();pendingInvite=null;inviteDelivery?.cancel();command(action)
    }
    private fun request(action:suspend(OnAirService)->Unit){
        invalidateAction();pendingAction=action;mutable.value=mutable.value.copy(error=null)
        if(environment.missingPermissions().isNotEmpty()){
            mutable.value=mutable.value.copy(permissionRequest=PermissionRequest(++ticket,PermissionKind.BLUETOOTH))
        }else resumePending()
    }
    private fun resumePending(){
        val action=pendingAction ?: return
        val connected=service ?: return
        if(environment.missingPermissions().isNotEmpty())return
        val generation=actionGeneration
        pendingAction=null
        command {
            connected.coordinator().state.first{it.load!=LoopLoad.Loading}
            if(closed||generation!=actionGeneration||service!==connected)return@command
            if(!environment.bluetoothEnabled()){mutable.value=mutable.value.copy(error="BLUETOOTH OFF");return@command}
            if(connected.coordinator().state.value.load!=LoopLoad.Ready)return@command
            action(connected)
        }
    }
    fun permissionLaunched(id:Long){if(mutable.value.permissionRequest?.id==id)mutable.value=mutable.value.copy(permissionRequest=null)}
    fun bluetoothPermissionResult(){
        if(pendingAction==null)return
        if(environment.missingPermissions().isNotEmpty()){
            invalidateAction();mutable.value=mutable.value.copy(error="PERMISSION DENIED")
        }else{mutable.value=mutable.value.copy(permissionRequest=null);resumePending()}
    }
    fun acceptInvite(text:String){
        invalidateAction();cameraWanted=false;pendingInvite=text;inviteDelivery?.cancel()
        mutable.value=mutable.value.copy(input=text,error=null,cameraEnabled=false)
        deliverInvite()
    }
    private fun deliverInvite(){
        val text=pendingInvite ?: return
        val connected=service ?: return
        inviteDelivery?.cancel()
        inviteDelivery=work.launch{
            connected.coordinator().state.first{it.load==LoopLoad.Ready}
            if(pendingInvite!=text||closed)return@launch
            pendingInvite=null
            val origin=origin(connected.coordinator().state.value.route,connected.coordinator().state.value.library)
            connected.pairing().openJoin(origin)
            connected.pairing().join(text)
        }
    }
    private fun origin(route:LoopRoute,library:LoopLibrary):LoopRoute=when(route){
        LoopRoute.NoLoop,LoopRoute.MyLoops,LoopRoute.Talk->route
        else->if(library.active!=null)LoopRoute.Talk else LoopRoute.NoLoop
    }
    fun openRoute(route:LoopRoute)=navigation{service?.coordinator()?.openRoute(route);mutable.value=mutable.value.copy(error=null)}
    fun openMyLoops()=openRoute(LoopRoute.MyLoops)
    fun talk()=navigation {
        val connected=service?:return@navigation
        if(connected.coordinator().state.value.route==LoopRoute.Invite)connected.pairing().closeCode(LoopRoute.Talk)
        else connected.coordinator().openRoute(LoopRoute.Talk)
    }
    fun openDetail()=navigation{service?.coordinator()?.state?.value?.library?.activeId?.let{service?.coordinator()?.openRoute(LoopRoute.LoopDetail(it))}}
    fun settings()=openRoute(LoopRoute.Settings)
    fun openStart()=navigation{
        val connected=service?:return@navigation;customDraft=KeyDraft();connected.coordinator().openStart()
        mutable.value=mutable.value.copy(name="",choice=TemplateId.RIDE,draft=KeyDraft.from(LoopTemplate.RIDE),error=null)
    }
    fun startLike(id:LoopId)=navigation{
        val connected=service?:return@navigation
        if(connected.coordinator().state.value.library.past.none{it.loopId==id}){connected.coordinator().navigate(LoopRoute.MyLoops);return@navigation}
        connected.coordinator().openStart(id)
        connected.coordinator().state.value.startDraft?.let{customDraft=if(it.template.id==TemplateId.CUSTOM)KeyDraft.from(it.template) else KeyDraft();mutable.value=mutable.value.copy(name=it.name,choice=it.template.id,draft=KeyDraft.from(it.template),error=null)}
    }
    fun changeName(name:String){mutable.value=mutable.value.copy(name=name)}
    fun changeInput(input:String){mutable.value=mutable.value.copy(input=input,error=null)}
    fun changeDraft(draft:KeyDraft){customDraft=draft;mutable.value=mutable.value.copy(draft=draft,choice=TemplateId.CUSTOM)}
    fun changeTemplate(choice:TemplateId){
        val draft=LoopTemplate.builtIns.firstOrNull{it.id==choice}?.let(KeyDraft::from)?:customDraft
        mutable.value=mutable.value.copy(choice=choice,draft=draft)
    }
    private fun isCurrentAction(generation:Long,connected:OnAirService)=!closed&&generation==actionGeneration&&service===connected
    fun startLoop(name:String,template:LoopTemplate)=request { connected->
        val generation=actionGeneration
        if(connected.coordinator().create(name,template)&&isCurrentAction(generation,connected))
            connected.pairing().openCode(LoopRoute.Talk,connected.roster.value,connected.peers.value)
    }
    fun switchLoop(id:LoopId)=request{connected->
        val generation=actionGeneration
        if(connected.coordinator().switchTo(id)&&isCurrentAction(generation,connected))connected.coordinator().resume()
    }
    fun openJoin()=navigation{
        val connected=service?:return@navigation
        connected.pairing().openJoin(origin(connected.coordinator().state.value.route,connected.coordinator().state.value.library))
        mutable.value=mutable.value.copy(input="",cameraEnabled=false,error=null)
    }
    fun join(typed:String){
        invalidateAction()
        command {
            val connected=service?:return@command
            if(PairingCode.parse(typed)!=null){
                connected.pairing().cancelJoin()
                request{it.pairing().join(typed)}
            }else connected.pairing().join(typed)
        }
    }

    fun scanned(text:String)=navigation{service?.pairing()?.scanned(text)}
    fun confirmJoin()=request{it.pairing().confirmJoin()}
    fun cancelJoin()=navigation{service?.pairing()?.cancelJoin();cameraWanted=false;mutable.value=mutable.value.copy(cameraEnabled=false)}
    fun openInvite()=navigation{
        val connected=service?:return@navigation
        val current=connected.coordinator().state.value
        connected.pairing().openCode(current.route,connected.roster.value,connected.peers.value)
        if(environment.missingPermissions().isNotEmpty())request{it.pairing().newCode()}
    }
    fun newCode()=request{it.pairing().newCode()}
    fun editKeys()=navigation{
        val connected=service?:return@navigation;val loop=connected.coordinator().state.value.library.active?.loop?:return@navigation
        customDraft=if(loop.template.id==TemplateId.CUSTOM)KeyDraft.from(loop.template) else KeyDraft()
        mutable.value=mutable.value.copy(draft=KeyDraft.from(loop.template),choice=loop.template.id,error=null)
        connected.coordinator().openRoute(LoopRoute.EditKeys)
    }
    fun saveKeys(template:LoopTemplate)=command{
        val connected=service?:return@command;val loop=connected.coordinator().state.value.library.active?.loop?:return@command
        if(connected.coordinator().editKeys(loop.name,template))connected.coordinator().back()
    }
    fun askEnd()=navigation{val c=service?.coordinator()?:return@navigation;if(c.state.value.library.active?.loop?.isStarter==true)c.openRoute(LoopRoute.EndConfirm)}
    fun endLoop()=request{it.coordinator().resume();it.coordinator().end()}
    fun askLeave()=navigation{val c=service?.coordinator()?:return@navigation;c.state.value.library.activeId?.let{c.openRoute(LoopRoute.LeaveConfirm(it))}}
    fun leaveLoop()=command{service?.coordinator()?.leave()}
    fun openPast(id:LoopId)=openRoute(LoopRoute.Past(id))
    fun askRemovePast(id:LoopId)=openRoute(LoopRoute.RemovePast(id))
    fun removePast(id:LoopId)=command{val c=service?.coordinator()?:return@command;if(c.removePast(id))c.navigate(LoopRoute.MyLoops)}
    fun back()=navigation{
        pendingAction=null;pendingInvite=null;inviteDelivery?.cancel();cameraWanted=false
        mutable.value=mutable.value.copy(cameraEnabled=false,permissionRequest=null,error=null)
        val connected=service?:return@navigation
        when(connected.coordinator().state.value.route){
            LoopRoute.Join->connected.pairing().closeJoin()
            LoopRoute.Invite->connected.pairing().closeCode()
            else->connected.coordinator().back()
        }
    }
    fun retry(){service?.restoreLoops()}
    fun resume(){service?.restoreLoops()}
    fun turnOnCamera(){
        if(mutable.value.loop.route!=LoopRoute.Join)return
        cameraWanted=true
        if(environment.cameraGranted())mutable.value=mutable.value.copy(cameraEnabled=true,cameraNeedsSettings=false)
        else mutable.value=mutable.value.copy(permissionRequest=PermissionRequest(++ticket,PermissionKind.CAMERA))
    }
    fun cameraPermissionResult(granted:Boolean,needsSettings:Boolean){
        val phase=mutable.value.pairing.joinPhase
        mutable.value=mutable.value.copy(permissionRequest=mutable.value.permissionRequest?.takeUnless{it.kind==PermissionKind.CAMERA},cameraNeedsSettings=needsSettings,
            cameraEnabled=granted&&cameraWanted&&mutable.value.loop.route==LoopRoute.Join&&(phase==JoinPhase.Idle||phase is JoinPhase.Failed))
    }
    fun cameraOff(){cameraWanted=false;mutable.value=mutable.value.copy(cameraEnabled=false)}
    fun broadcast(label:String,urgent:Boolean)=command{service?.broadcast(label,urgent)}
    override fun close(){
        if(closed)return
        closed=true;pendingAction=null;pendingInvite=null;collectors?.cancel();inviteDelivery?.cancel()
        if(bound){bound=false;environment.unbind(connection)}
        service=null;owner.cancel()
    }
    override fun onCleared(){close()}
}

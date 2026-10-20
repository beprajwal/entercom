package com.beprajwal.entercom.settings

import com.beprajwal.entercom.trimmedCallSign
import com.beprajwal.entercom.ui.Appearance
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface SettingsRuntime { fun apply(preferences:OperatorPreferences) }

/** Owner-scope settings actions. Screen removal is not a service/audio stop operation. */
class SettingsController(scope:CoroutineScope,private val store:SettingsStore,private val runtime:SettingsRuntime):AutoCloseable {
    private val job=SupervisorJob(scope.coroutineContext[Job])
    private val work=CoroutineScope(scope.coroutineContext+job)
    private val mutable=MutableStateFlow(SettingsState(store.preferences.value))
    val state:StateFlow<SettingsState> = mutable.asStateFlow()
    private val commands=Mutex()
    private var draftRevision=0L
    private var dirtyName=false
    private var closed=false
    init {
        work.launch{store.preferences.collect{next->
            if(!closed)mutable.value=mutable.value.copy(preferences=next,
                draftName=if(dirtyName)mutable.value.draftName else next.displayName)
        }}
    }
    fun open(origin:SettingsOrigin){if(closed)return;draftRevision++;dirtyName=false
        mutable.value=mutable.value.copy(origin=origin,draftName=store.preferences.value.displayName,error=null)
    }
    fun editName(name:String){if(closed)return;draftRevision++;dirtyName=true
        mutable.value=mutable.value.copy(draftName=name,error=null)
    }
    fun updateFacts(facts:SettingsFacts){if(!closed)mutable.value=mutable.value.copy(facts=facts)}
    fun commitName(){
        val submitted=mutable.value.draftName
        val revision=draftRevision
        change(revision){before->before.copy(displayName=trimmedCallSign(submitted).ifEmpty{before.displayName})}
    }
    fun setAppearance(value:Appearance)=change{it.copy(appearance=value)}
    fun setEarcons(value:Boolean)=change{it.copy(earcons=value)}
    fun setMicStandby(value:Boolean,afterCommit:((OperatorPreferences)->Unit)?=null)=change(afterCommit=afterCommit){it.copy(micStandby=value)}
    fun setWakeWord(value:Boolean,afterCommit:((OperatorPreferences)->Unit)?=null)=change(afterCommit=afterCommit){it.copy(wakeWord=value)}
    fun setEarbudVoice(value:Boolean)=change{it.copy(earbudVoice=value)}
    private fun change(nameRevision:Long?=null,afterCommit:((OperatorPreferences)->Unit)?=null,transform:(OperatorPreferences)->OperatorPreferences){
        if(closed)return
        work.launch{commands.withLock {
            if(closed)return@withLock
            val before=store.preferences.value
            mutable.value=mutable.value.copy(saving=true)
            if(closed||!isActive)return@withLock
            try{store.update(transform)}catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){if(!closed)mutable.value=mutable.value.copy(saving=false,error=error.message?:"COULDN'T SAVE SETTINGS");return@withLock}
            if(closed||!isActive)return@withLock
            val committed=store.preferences.value
            val normalize=nameRevision!=null&&nameRevision==draftRevision
            if(normalize)dirtyName=false
            mutable.value=mutable.value.copy(preferences=committed,saving=false,
                draftName=if(normalize)committed.displayName else mutable.value.draftName,
                error=if(committed!=before)null else mutable.value.error)
            if(!closed&&isActive&&committed!=before)try{runtime.apply(committed)}
            catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){if(!closed)mutable.value=mutable.value.copy(error="SETTINGS SAVED · ${error.message?:"COULDN'T APPLY SETTINGS"}")}
            if(!closed&&isActive)try{afterCommit?.invoke(committed)}
            catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){if(!closed)mutable.value=mutable.value.copy(error="SETTINGS SAVED · ${error.message?:"COULDN'T APPLY SETTINGS"}")}
        }}
    }
    override fun close(){if(closed)return;closed=true;job.cancel();mutable.value=mutable.value.copy(saving=false)}
}

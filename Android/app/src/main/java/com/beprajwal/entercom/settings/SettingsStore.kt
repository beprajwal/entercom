package com.beprajwal.entercom.settings

import android.annotation.SuppressLint
import android.content.Context
import com.beprajwal.entercom.CallSignStore
import com.beprajwal.entercom.ui.Appearance
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface SettingsStore {
    val preferences:StateFlow<OperatorPreferences>
    suspend fun update(change:(OperatorPreferences)->OperatorPreferences)
}
interface SettingsPersistence {
    fun read():OperatorPreferences
    fun write(preferences:OperatorPreferences):Boolean
}

/** One transaction at a time, including publication. Failure never becomes committed observable state. */
class PersistedSettingsStore(private val persistence:SettingsPersistence,private val ioDispatcher:CoroutineDispatcher):SettingsStore {
    private val mutable=MutableStateFlow(persistence.read())
    override val preferences:StateFlow<OperatorPreferences> = mutable.asStateFlow()
    private val writes=Mutex()
    override suspend fun update(change:(OperatorPreferences)->OperatorPreferences)=writes.withLock {
        val next=change(mutable.value)
        if(next==mutable.value)return@withLock
        // Once I/O begins, cancellation must not hide a successful commit from the shared state.
        withContext(NonCancellable) {
            withContext(ioDispatcher){check(persistence.write(next)){"COULDN'T SAVE SETTINGS"}}
            mutable.value=next
        }
    }
}

/** Extends the existing app preferences, never a second identity or settings namespace. */
class AndroidSettingsStore(context:Context,ioDispatcher:CoroutineDispatcher=Dispatchers.IO):SettingsStore by
    PersistedSettingsStore(AndroidSettingsPersistence(context.applicationContext),ioDispatcher)

private class AndroidSettingsPersistence(context:Context):SettingsPersistence {
    private val preferences=context.getSharedPreferences("entercom",Context.MODE_PRIVATE)
    private val callSign=CallSignStore(context)
    override fun read():OperatorPreferences {
        val values=preferences.all
        val appearance=Appearance.entries.firstOrNull{it.name.lowercase(Locale.ROOT)==values["appearance"]}?:Appearance.System
        return OperatorPreferences(callSign.load(),appearance,values["earcons"] as? Boolean?:true,
            values["micStandby"] as? Boolean?:false,values["wakeWord"] as? Boolean?:false,values["earbudVoice"] as? Boolean?:false)
    }
    @SuppressLint("UseKtx") // commit() must report durability failure rather than optimistic apply().
    override fun write(preferences:OperatorPreferences):Boolean {
        val before=read()
        val editor=this.preferences.edit()
        if(before.displayName!=preferences.displayName)editor.putString("call-sign",preferences.displayName)
        if(before.appearance!=preferences.appearance)editor.putString("appearance",preferences.appearance.name.lowercase(Locale.ROOT))
        if(before.earcons!=preferences.earcons)editor.putBoolean("earcons",preferences.earcons)
        if(before.micStandby!=preferences.micStandby)editor.putBoolean("micStandby",preferences.micStandby)
        if(before.wakeWord!=preferences.wakeWord)editor.putBoolean("wakeWord",preferences.wakeWord)
        if(before.earbudVoice!=preferences.earbudVoice)editor.putBoolean("earbudVoice",preferences.earbudVoice)
        return editor.commit()
    }
}

package com.beprajwal.entercom

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.loop.LoopDecodeException
import com.beprajwal.entercom.loop.LoopInvite
import com.beprajwal.entercom.ui.Appearance
import com.beprajwal.entercom.ui.FieldRadioTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity() {
    private var service by mutableStateOf<OnAirService?>(null)
    private var session by mutableStateOf<OnAirSession?>(null)
    private var talk by mutableStateOf(TalkState())
    private var callSign by mutableStateOf("REALME")
    private var invite by mutableStateOf("")
    private var nodeId by mutableStateOf("")
    private var error by mutableStateOf<String?>(null)
    private var bound = false
    private var sessionJob: Job? = null
    private var talkJob: Job? = null
    private var pendingLoop: Loop? = null

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val loop = pendingLoop
        pendingLoop = null
        if (Permissions.missing(this).isNotEmpty()) error = "PERMISSION DENIED"
        else if (loop != null) join(loop)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val connected = (binder as OnAirService.LocalBinder).service
            service = connected
            sessionJob?.cancel()
            talkJob?.cancel()
            sessionJob = lifecycleScope.launch { connected.session.collect { session = it } }
            talkJob = lifecycleScope.launch { connected.talkState.collect { talk = it } }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            disconnect()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        callSign = getSharedPreferences("entercom", Context.MODE_PRIVATE).getString("call-sign", "REALME") ?: "REALME"
        invite = savedInstanceState?.getString("invite") ?: ""
        nodeId = NodeIdStore(this).load().toString()
        // A saved instance already contains the user's edits to a cold-start VIEW invite.
        if (savedInstanceState == null) acceptIntent(intent)
        setContent {
            FieldRadioTheme(Appearance.System) {
                val active = session
                if (active == null) {
                    JoinScreen(
                        callSign = callSign,
                        onCallSign = {
                            callSign = it.uppercase(Locale.ROOT)
                            getSharedPreferences("entercom", Context.MODE_PRIVATE).edit { putString("call-sign", callSign) }
                        },
                        invite = invite,
                        onInvite = { invite = it; error = null },
                        nodeId = nodeId,
                        error = error,
                        onJoin = ::requestJoin,
                        onNewNode = { nodeId = NodeIdStore(this).regenerate().toString() },
                        ready = service != null,
                    )
                } else {
                    TalkScreen(active.loop, talk, onKey = { key ->
                        val connected = service
                        lifecycleScope.launch { connected?.broadcast(key.label, key.urgent) }
                    }, onOffAir = { service?.offAir() })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptIntent(intent)
    }

    private fun acceptIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            intent.dataString?.let { invite = it; error = null }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("invite", invite)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(Intent(this, OnAirService::class.java), connection, BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (bound) unbindService(connection)
        bound = false
        disconnect()
        super.onStop()
    }

    private fun disconnect() {
        sessionJob?.cancel()
        talkJob?.cancel()
        service = null
        session = null
    }

    private fun requestJoin() {
        val loop = try {
            LoopInvite.decodeText(invite)
        } catch (_: LoopDecodeException) {
            error = "NOT AN INVITE"
            return
        }
        error = null
        if (Permissions.missing(this).isEmpty()) join(loop)
        else {
            pendingLoop = loop
            permissionRequest.launch(Permissions.required.toTypedArray())
        }
    }

    @SuppressLint("MissingPermission") // join is reached only after all required runtime grants.
    private fun join(loop: Loop) {
        if (Permissions.missing(this).isNotEmpty()) {
            error = "PERMISSION DENIED"
            return
        }
        try {
            if (getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled != true) {
                error = "BLUETOOTH OFF"
                return
            }
            service?.goOnAir(loop, callSign)
        } catch (_: SecurityException) {
            error = "PERMISSION DENIED"
        } catch (_: IllegalStateException) {
            error = "BLUETOOTH OFF"
        }
    }
}

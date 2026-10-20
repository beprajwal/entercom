package com.beprajwal.entercom

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.net.toUri
import androidx.lifecycle.ViewModelProvider
import com.beprajwal.entercom.app.navigation.AppNavigation
import com.beprajwal.entercom.app.navigation.EntercomViewModel
import com.beprajwal.entercom.app.navigation.PermissionKind
import com.beprajwal.entercom.ui.Appearance
import com.beprajwal.entercom.ui.FieldRadioTheme

class MainActivity : ComponentActivity() {
    internal lateinit var model: EntercomViewModel
        private set
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        model.bluetoothPermissionResult()
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        model.cameraPermissionResult(granted, !granted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA))
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Entercom)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        model = ViewModelProvider(this)[EntercomViewModel::class.java]
        // Rotation uses the same model. Process recreation restores only durable loops, never an unconfirmed secret.
        if (savedInstanceState == null) acceptIntent(intent)
        setContent {
            val state by model.state.collectAsState()
            val request = state.permissionRequest
            LaunchedEffect(request?.id) {
                if (request != null) {
                    model.permissionLaunched(request.id)
                    when (request.kind) {
                        PermissionKind.BLUETOOTH -> bluetoothPermission.launch(Permissions.required.toTypedArray())
                        PermissionKind.CAMERA -> cameraPermission.launch(Manifest.permission.CAMERA)
                    }
                }
            }
            FieldRadioTheme(Appearance.System) {
                AppNavigation(model, state) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
                }
            }
        }
    }
    override fun onResume() { super.onResume(); model.resume() }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptIntent(intent)
    }
    private fun acceptIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) intent.dataString?.let(model::acceptInvite)
    }
}

package com.beprajwal.entercom.app.navigation

import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.beprajwal.entercom.app.loop.JoinPhase
import com.beprajwal.entercom.app.qr.QrScanner

/** Each visible join screen owns and closes its scanner; permission is requested by explicit Activity actions. */
@Composable
internal fun JoinCamera(enabled: Boolean, phase: JoinPhase, onDecoded: (String) -> Unit, onCameraOff: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val decoded by rememberUpdatedState(onDecoded)
    val cameraOff by rememberUpdatedState(onCameraOff)
    val view = remember(context) { PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    var scanner by remember { mutableStateOf<QrScanner?>(null) }
    DisposableEffect(view, owner) {
        val owned = QrScanner(context, owner, view, { decoded(it) }, { cameraOff() })
        scanner = owned
        onDispose { owned.close(); scanner = null }
    }
    SideEffect {
        scanner?.setPaused(phase != JoinPhase.Idle && phase !is JoinPhase.Failed)
        scanner?.setEnabled(enabled)
        scanner?.refreshPermission()
    }
    AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
}

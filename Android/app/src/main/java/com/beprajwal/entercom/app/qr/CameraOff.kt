package com.beprajwal.entercom.app.qr

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.ui.LCDReadout
import com.beprajwal.entercom.ui.LinkButton
import com.beprajwal.entercom.ui.PlateButton

fun cameraSettingsIntent(context: Context): Intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
    Uri.fromParts("package", context.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

/** L4 fallback. The screen supplies real manual-entry routes and the explicit permission action. */
@Composable
fun CameraOff(
    onTurnOnCamera: () -> Unit,
    onTypeCode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        LCDReadout("CAMERA OFF", "ALLOW IT IN SETTINGS, OR TYPE THE CODE")
        PlateButton("TURN ON CAMERA", onClick = onTurnOnCamera)
        PlateButton("OPEN SETTINGS", onClick = { context.startActivity(cameraSettingsIntent(context)) })
        LinkButton("TYPE THE CODE", onClick = onTypeCode)
    }
}

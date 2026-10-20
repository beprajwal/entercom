package com.beprajwal.entercom.permissions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.Strings
import com.beprajwal.entercom.ui.*

/** P1 is presentation only. The Activity owns the real launcher and the return origin. */
@Composable
fun PermissionScreen(
    notice: PermissionNotice,
    onAction: (RecoveryAction) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    loopName: String? = null,
) {
    BackHandler(onBack = onBack)
    val requesting = notice.action in setOf(RecoveryAction.REQUEST_BLUETOOTH, RecoveryAction.REQUEST_MIC,
        RecoveryAction.REQUEST_NOTIFICATIONS, RecoveryAction.REQUEST_CAMERA)
    val denied = !requesting && notice.kind in setOf(NoticeKind.BLUETOOTH_DENIED, NoticeKind.MIC_DENIED,
        NoticeKind.NOTIFICATIONS_DENIED, NoticeKind.CAMERA_DENIED)
    val title = when {
        denied -> Strings.PERMISSION_NEEDED
        notice.kind == NoticeKind.BLUETOOTH_OFF -> Strings.BLUETOOTH_OFF
        notice.kind == NoticeKind.BLUETOOTH_UNAVAILABLE -> Strings.BLUETOOTH_UNAVAILABLE
        notice.kind == NoticeKind.BLUETOOTH_DENIED -> Strings.NEARBY_DEVICES
        notice.kind == NoticeKind.MIC_DENIED -> Strings.MICROPHONE
        notice.kind == NoticeKind.NOTIFICATIONS_DENIED -> Strings.NOTIFICATIONS
        notice.kind == NoticeKind.CAMERA_DENIED -> Strings.CAMERA
        else -> Strings.KEEP_LOOP_ON_AIR
    }
    val body = when (notice.kind) {
        NoticeKind.BLUETOOTH_OFF -> Strings.BLUETOOTH_OFF_EXPLANATION
        NoticeKind.BLUETOOTH_DENIED -> if (requesting) Strings.BLUETOOTH_EXPLANATION else Strings.BLUETOOTH_NEEDED
        NoticeKind.MIC_DENIED -> if (requesting) Strings.MICROPHONE_EXPLANATION else Strings.MICROPHONE_NEEDED
        NoticeKind.NOTIFICATIONS_DENIED -> if (requesting) Strings.NOTIFICATIONS_EXPLANATION else Strings.NOTIFICATIONS_NEEDED
        NoticeKind.CAMERA_DENIED -> if (requesting) Strings.CAMERA_EXPLANATION else Strings.CAMERA_SETTINGS_GUIDANCE
        NoticeKind.BATTERY_OPTIMIZED -> Strings.BATTERY_EXPLANATION
        NoticeKind.BLUETOOTH_UNAVAILABLE -> Strings.BLUETOOTH_UNAVAILABLE_EXPLANATION
    }
    val lines = when (notice.kind) {
        NoticeKind.BLUETOOTH_OFF -> Strings.bluetoothOffLines(loopName)
        NoticeKind.BLUETOOTH_DENIED -> Strings.NEARBY_LINES
        NoticeKind.MIC_DENIED -> Strings.MICROPHONE_LINES
        NoticeKind.NOTIFICATIONS_DENIED -> Strings.NOTIFICATION_LINES
        NoticeKind.CAMERA_DENIED -> Strings.CAMERA_LINES
        NoticeKind.BATTERY_OPTIMIZED -> Strings.BATTERY_LINES
        NoticeKind.BLUETOOTH_UNAVAILABLE -> emptyList()
    }
    val actionLabel = when {
        requesting -> Strings.CONTINUE
        notice.action == RecoveryAction.ENABLE_BLUETOOTH -> Strings.TURN_ON_BLUETOOTH
        else -> Strings.OPEN_SETTINGS
    }
    ScreenScaffold(modifier, centered = true, actions = {
        if (!denied && notice.action != RecoveryAction.NONE) PlateButton(actionLabel,
            { onAction(notice.action) }, Modifier.fillMaxWidth().testTag("permission-action"), variant = PlateVariant.Primary)
        LinkButton(if (requesting && notice.kind == NoticeKind.CAMERA_DENIED) Strings.TYPE_THE_CODE else if (denied) "BACK" else Strings.NOT_NOW,
            onBack, Modifier.fillMaxWidth().testTag("permission-back"))
    }) {
        Explanation(title, body, if (denied) emptyList() else lines, if (denied) null else notice.kind)
        if (denied) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            PlateButton(actionLabel, { onAction(notice.action) }, Modifier.widthIn(max = 260.dp).fillMaxWidth().testTag("permission-action"), variant = PlateVariant.Primary)
        }
    }
}

@Composable
fun BatteryExplanationScreen(
    state: BatteryExplanationState,
    onRequest: () -> Unit,
    onContinue: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val ready = state.prompt == BatteryPrompt.EXPLANATION
    ScreenScaffold(modifier, centered = true, actions = {
        PlateButton(Strings.REQUEST_EXEMPTION, onRequest, Modifier.fillMaxWidth().testTag("battery-request"), variant = PlateVariant.Primary, enabled = ready)
        LinkButton(Strings.NOT_NOW, onContinue, Modifier.fillMaxWidth().testTag("battery-continue"), enabled = ready)
    }) {
        // The explainer's NOT NOW is its back action; Android owns its own dialog and Back key.
        // A semantic Back is also exposed without adding a second visual action to the board.
        Box(Modifier.fillMaxWidth().testTag("permission-back").semantics {
            customActions = listOf(androidx.compose.ui.semantics.CustomAccessibilityAction("Back") { onBack(); true })
        }) {
            Explanation(Strings.KEEP_LOOP_ON_AIR, Strings.BATTERY_EXPLANATION, Strings.BATTERY_LINES, NoticeKind.BATTERY_OPTIMIZED)
        }
        if (state.prompt == BatteryPrompt.REQUESTING) LCDReadout(listOf(LcdLine(Strings.WAITING_FOR_ANDROID)), maxLinesEach = Int.MAX_VALUE)
        state.error?.let { LCDReadout(listOf(LcdLine(it, urgent = true)), maxLinesEach = Int.MAX_VALUE) }
    }
}


@Composable
private fun Explanation(title: String, body: String, lines: List<String>, glyph: NoticeKind?) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (glyph != null) PermissionGlyph(glyph)
        RadioText(title, Modifier.fillMaxWidth().testTag("permission-title").semantics { heading() },
            style = FieldRadioType.operator(22, true, 4f), textAlign = TextAlign.Center)
        RadioText(body, Modifier.fillMaxWidth(), style = FieldRadioType.operator(16), textAlign = TextAlign.Center)
        if (lines.isNotEmpty()) LCDReadout(lines.map { LcdLine(it) }, maxLinesEach = Int.MAX_VALUE)
    }
}

/** Small line glyphs copied from the P1 board, on the existing chamfered 96dp panel. */
@Composable
private fun PermissionGlyph(kind: NoticeKind) {
    val colors = FieldRadio.colors
    Box(Modifier.size(96.dp).background(colors.panel, Chamfer(14.dp)), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(52.dp)) {
            val color = if (kind == NoticeKind.BLUETOOTH_OFF) colors.urgent else colors.primary
            scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
                fun path(vararg points: Float) {
                    drawPath(Path().apply { moveTo(points[0], points[1]); for(i in 2 until points.size step 2) lineTo(points[i],points[i+1]) }, color, style = Stroke(2f))
                }
                when (kind) {
                    NoticeKind.BATTERY_OPTIMIZED -> {
                        drawRect(color, Offset(6f,4f), Size(12f,18f), style=Stroke(2f)); drawRect(color,Offset(10f,1f),Size(4f,3f))
                        drawRect(color,Offset(9f,13f),Size(6f,6f))
                    }
                    NoticeKind.MIC_DENIED -> {
                        drawRoundRect(color,Offset(9f,2f),Size(6f,12f),cornerRadius=androidx.compose.ui.geometry.CornerRadius(3f),style=Stroke(2f))
                        path(5f,10f,5f,13f,8f,17f,16f,17f,19f,13f,19f,10f);path(12f,17f,12f,22f,8f,22f,16f,22f)
                    }
                    NoticeKind.NOTIFICATIONS_DENIED -> { path(4f,18f,6f,15f,6f,8f,9f,4f,15f,4f,18f,8f,18f,15f,20f,18f,4f,18f);path(10f,21f,14f,21f) }
                    NoticeKind.CAMERA_DENIED -> { path(3f,7f,8f,7f,10f,4f,15f,4f,17f,7f,21f,7f,21f,20f,3f,20f,3f,7f);drawCircle(color,4f,Offset(12f,13f),style=Stroke(2f)) }
                    else -> path(6.5f,7f,17f,16.5f,12f,21f,12f,3f,17f,7.5f,6.5f,17f)
                }
            }
        }
    }
}

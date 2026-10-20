package com.beprajwal.entercom.catalog

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import com.beprajwal.entercom.ui.Appearance
import com.beprajwal.entercom.ui.FieldRadio
import com.beprajwal.entercom.ui.FieldRadioType
import com.beprajwal.entercom.ui.GearGlyph
import com.beprajwal.entercom.ui.HeaderPlate
import com.beprajwal.entercom.ui.KeyLabel
import com.beprajwal.entercom.ui.KeyPlateGrid
import com.beprajwal.entercom.ui.KeyPreviewGrid
import com.beprajwal.entercom.ui.LCDField
import com.beprajwal.entercom.ui.LCDReadout
import com.beprajwal.entercom.ui.LcdLine
import com.beprajwal.entercom.ui.LinkButton
import com.beprajwal.entercom.ui.MemberPlate
import com.beprajwal.entercom.ui.MemberSignal
import com.beprajwal.entercom.ui.MemberStrip
import com.beprajwal.entercom.ui.OptionRow
import com.beprajwal.entercom.ui.PlateButton
import com.beprajwal.entercom.ui.PlateTag
import com.beprajwal.entercom.ui.PlateVariant
import com.beprajwal.entercom.ui.PttPlate
import com.beprajwal.entercom.ui.PttState
import com.beprajwal.entercom.ui.QRCanvas
import com.beprajwal.entercom.ui.QRModules
import com.beprajwal.entercom.ui.QRPlate
import com.beprajwal.entercom.ui.RadioText
import com.beprajwal.entercom.ui.Rocker
import com.beprajwal.entercom.ui.RockerRow
import com.beprajwal.entercom.ui.ScanTarget
import com.beprajwal.entercom.ui.ScreenHeader
import com.beprajwal.entercom.ui.ScreenScaffold
import com.beprajwal.entercom.ui.SectionLabel
import com.beprajwal.entercom.ui.SignalBars
import com.beprajwal.entercom.ui.Spacing
import com.beprajwal.entercom.ui.Tags
import com.beprajwal.entercom.ui.Viewfinder
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder

val RideKeys = listOf(
    KeyLabel("STOPPING"), KeyLabel("HAZARD", urgent = true), KeyLabel("REGROUP"),
    KeyLabel("PUNCTURE"), KeyLabel("LEFT"), KeyLabel("RIGHT"),
)

/** A pressed-and-held interaction source, to show a plate's pressed state at rest. */
@Composable
fun heldDown(): MutableInteractionSource {
    val source = remember { MutableInteractionSource() }
    LaunchedEffect(source) {
        // Wait a frame so the plate is collecting before the press arrives.
        withFrameNanos { }
        source.emit(PressInteraction.Press(Offset.Zero))
    }
    return source
}

/** A sample invite QR (a real code, so the board comparison has real density). */
fun sampleModules(): QRModules {
    val m = Encoder.encode("entercom://join?v=2&c=K7QM4XRDP2VE&n=SUNDAY%20RIDE", ErrorCorrectionLevel.M).matrix
    return QRModules(m.width) { x, y -> m.get(x, y).toInt() == 1 }
}

@Composable
private fun Caption(text: String) {
    RadioText(text, style = FieldRadioType.machine(11), color = FieldRadio.colors.inkMuted)
}

@Composable
fun IndexPage(appearance: Appearance, onAppearance: (Appearance) -> Unit, onRoute: (Route) -> Unit) {
    ScreenScaffold(
        header = { ScreenHeader("UI KIT", subtitle = "FIELD RADIO · ENTERCOM ANDROID") },
        actions = { PlateButton("T1 · TALK", onClick = { onRoute(Route(Page.Talk)) }, variant = PlateVariant.Primary) },
    ) {
        SectionLabel("APPEARANCE")
        OptionRow(Appearance.entries, appearance, onAppearance, label = { it.label })
        SectionLabel("COMPONENTS")
        for (p in Page.entries.drop(1).dropLast(1)) {
            PlateButton(p.title, onClick = { onRoute(Route(p)) })
        }
        LinkButton("T1 · ON AIR", onClick = { onRoute(Route(Page.Talk, "hold")) }, modifier = Modifier.align(Alignment.CenterHorizontally))
    }
}

@Composable
fun PlatesPage(back: () -> Unit) {
    ScreenScaffold(
        header = { ScreenHeader("PLATES", subtitle = "64 DP · 4 DP EDGE · 45 % DISABLED", onBack = back) },
    ) {
        for (v in listOf(PlateVariant.Primary, PlateVariant.Urgent, PlateVariant.Neutral, PlateVariant.Outline)) {
            SectionLabel(v.name.uppercase())
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.keyGap)) {
                PlateButton("REST", onClick = {}, variant = v, modifier = Modifier.weight(1f))
                PlateButton("PRESSED", onClick = {}, variant = v, interactionSource = heldDown(), modifier = Modifier.weight(1f))
                PlateButton("OFF", onClick = {}, variant = v, enabled = false, modifier = Modifier.weight(1f))
            }
        }
        SectionLabel("HOLD TO TALK")
        PttPlate(PttState.Idle(), onPress = {}, onRelease = {})
        PttPlate(PttState.OnAir(7.3f), onPress = {}, onRelease = {})
        PttPlate(PttState.Disabled(), onPress = {}, onRelease = {})
        SectionLabel("TAGS · LINK", tag = Tags.NEW)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PlateTag(Tags.BETA)
            PlateTag(Tags.NEW)
            PlateTag("STARTER")
            PlateTag("ON AIR", fill = FieldRadio.colors.urgent, ink = FieldRadio.colors.urgentInk)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LinkButton("SETTINGS", onClick = {})
            LinkButton("PRESSED", onClick = {}, interactionSource = heldDown())
        }
    }
}

@Composable
fun LcdPage(back: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("K7QM-4XRD") }
    ScreenScaffold(
        header = { ScreenHeader("LCD", subtitle = "MONO 14 READOUT · MONO 17 FIELD", onBack = back) },
    ) {
        SectionLabel("READOUT")
        LCDReadout("CAMERA OFF", "ALLOW IT IN SETTINGS, OR TYPE THE CODE")
        LCDReadout(
            listOf(
                LcdLine("12:06 YOU · REGROUP · ✓3/3"),
                LcdLine("12:09 YOU · HAZARD · ✓1/3", urgent = true),
            ),
        )
        SectionLabel("READOUT · SCAN LINES")
        LCDReadout(listOf(LcdLine("12:04 MARA · 2.1 S CLIP")), scanLines = true)
        SectionLabel("FIELD")
        Caption("EMPTY (PLACEHOLDER 45 %)")
        LCDField(name, { name = it.uppercase() }, placeholder = "LOOP NAME", label = "Loop name")
        Caption("TYPED · ERROR BEZEL")
        LCDField(code, { code = it.uppercase() }, placeholder = "XXXX-XXXX-XXXX", label = "Invite code", isError = true)
        LCDReadout(listOf(LcdLine("CHECK THE CODE · 12 CHARACTERS")))
        Caption("DISABLED")
        LCDField("KILO-42", {}, label = "Call sign", enabled = false)
        SectionLabel("TRAFFIC (FILLS, NEWEST AT THE BOTTOM)")
        LCDReadout(TalkLines, fill = true, modifier = Modifier.height(140.dp))
    }
}

@Composable
fun RowsPage(back: () -> Unit) {
    var earcons by rememberSaveable { mutableStateOf(true) }
    var standby by rememberSaveable { mutableStateOf(false) }
    var appearance by rememberSaveable { mutableStateOf(Appearance.System) }
    ScreenScaffold(
        header = { ScreenHeader("SETTINGS", onBack = back, backLabel = "TALK") },
        actions = { LinkButton("SOUND CREDITS", onClick = {}, modifier = Modifier.align(Alignment.End)) },
    ) {
        SectionLabel("HEADERS")
        ScreenHeader("SUNDAY RIDE", subtitle = "SCAN TO JOIN · OR TYPE THE CODE", onBack = {})
        ScreenHeader("A VERY LONG LOOP NAME THAT SHRINKS", subtitle = "RIDE", onBack = {})
        ScreenHeader("NO BACK PLATE")
        SectionLabel("APPEARANCE")
        OptionRow(Appearance.entries, appearance, { appearance = it }, label = { it.label })
        SectionLabel("VOICE & SOUND")
        RockerRow("Earcons", earcons, { earcons = it }, caption = "Short beeps for listen, sent, roger, error and members coming and going.")
        RockerRow(
            "MIC STANDBY", standby, { standby = it }, beta = true, tracking = 1f,
            caption = "Keeps the mic open while a loop is on air so TALK works from the notification.",
        )
        RockerRow("Disabled row", checked = false, onCheckedChange = {}, enabled = false)
        SectionLabel("ROCKERS", tag = Tags.BETA)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Rocker(true)
            Rocker(false)
        }
    }
}

@Composable
fun RosterPage(back: () -> Unit) {
    ScreenScaffold(header = { ScreenHeader("MEMBERS · KEYS", onBack = back) }) {
        SectionLabel("SIGNAL BARS 4 · 3 · 2 · 1 · 0")
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            for (s in 4 downTo 0) SignalBars(s)
            Box(Modifier.width(8.dp))
            for (s in listOf(4, 2, 1)) SignalBars(s, barWidth = 4.dp, barHeight = 20.dp)
        }
        SectionLabel("MEMBER PLATES")
        MemberStrip(TalkMembers)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MemberPlate(MemberSignal("KILO-42", 3))
            MemberPlate(MemberSignal("TANGO-07", 1, hops = 3))
        }
        MemberStrip(emptyList())
        SectionLabel("KEY GRID")
        KeyPlateGrid(RideKeys, onKey = {})
        Caption("CAN'T SEND: 45 %")
        KeyPlateGrid(RideKeys, onKey = {}, enabled = false)
        SectionLabel("KEY PREVIEW (FLAT)")
        KeyPreviewGrid(RideKeys)
    }
}

@Composable
fun QrPage(back: () -> Unit, state: String) {
    val modules = remember { sampleModules() }
    val used = state == "used"
    ScreenScaffold(
        scrolls = false,
        header = { ScreenHeader("SUNDAY RIDE", subtitle = "SCAN TO JOIN · OR TYPE THE CODE", onBack = back) },
        actions = {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.keyGap), verticalAlignment = Alignment.Top) {
                LCDReadout(listOf(LcdLine(if (used) "3 JOINED · MARA, JO, DAWA" else "2 JOINED · MARA, JO")), Modifier.weight(1f))
                PlateButton(if (used) "NEW CODE" else "COPY", onClick = {}, modifier = Modifier.width(if (used) 128.dp else 96.dp))
            }
            PlateButton("START TALKING", onClick = {}, variant = PlateVariant.Primary)
        },
    ) {
        QRPlate(
            modules,
            code = "K7QM-4XRD-P2VE",
            status = if (used) "CODE USED · NEW CODE FOR THE NEXT" else "CODE VALID 9:41 · ONE USE",
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

@Composable
fun CameraPage(back: () -> Unit, state: String) {
    val c = FieldRadio.colors
    val modules = remember { sampleModules() }
    var code by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize().background(c.surface)) {
        Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)).padding(horizontal = 24.dp, vertical = 16.dp)) {
            ScreenHeader("JOIN BY QR", onBack = back)
        }
        Viewfinder(Modifier.weight(1f), showTarget = state != "off") {
            if (state == "off") {
                Column(
                    Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                ) {
                    LCDReadout("CAMERA OFF", "ALLOW IT IN SETTINGS, OR TYPE THE CODE")
                    PlateButton("OPEN SETTINGS", onClick = {})
                }
            } else {
                Box(Modifier.align(Alignment.Center).rotate(-5f).background(c.paper).padding(14.dp)) {
                    QRCanvas(modules, Modifier.size(190.dp))
                }
            }
        }
        Column(
            Modifier
                .background(c.surface)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionLabel("OR TYPE THE CODE")
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.keyGap), verticalAlignment = Alignment.Top) {
                LCDField(code, { code = it.uppercase() }, placeholder = "XXXX-XXXX-XXXX", label = "Invite code", modifier = Modifier.weight(1f))
                PlateButton("JOIN", onClick = {}, variant = PlateVariant.Primary, enabled = code.isNotEmpty(), modifier = Modifier.width(96.dp))
            }
            RadioText(
                "Stay near the person who started the loop — the code pairs over the radio.",
                style = FieldRadioType.machine(12),
                color = c.inkMuted,
            )
        }
    }
}

@Composable
fun FormPage(back: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    ScreenScaffold(
        header = { ScreenHeader("START A LOOP", onBack = back) },
        actions = {
            PlateButton("START", onClick = {}, variant = PlateVariant.Primary, enabled = name.isNotBlank())
            PlateButton("CANCEL", onClick = back)
        },
    ) {
        SectionLabel("LOOP NAME")
        LCDField(name, { name = it.uppercase().take(24) }, placeholder = "SUNDAY RIDE", label = "Loop name")
        RadioText(
            "Tap the field: the action band rides up on the keyboard and the content scrolls.",
            style = FieldRadioType.machine(12),
            color = FieldRadio.colors.inkMuted,
        )
        SectionLabel("KEYS FOR THIS LOOP")
        KeyPreviewGrid(RideKeys)
        LCDReadout(TalkLines.take(4))
        PlateButton("LEAVE LOOP", onClick = {}, variant = PlateVariant.Outline)
        LinkButton("SETTINGS", onClick = {}, modifier = Modifier.align(Alignment.CenterHorizontally))
    }
}

val TalkMembers = listOf(MemberSignal("MARA", 4), MemberSignal("JO", 4, hops = 2), MemberSignal("DAWA", 2))

val TalkLines = listOf(
    LcdLine("11:58 MARA JOINED"),
    LcdLine("11:59 JO JOINED"),
    LcdLine("12:00 ON AIR · SUNDAY RIDE"),
    LcdLine("12:02 DAWA JOINED"),
    LcdLine("12:03 JO · STOPPING"),
    LcdLine("12:04 MARA · 2.1 S CLIP"),
    LcdLine("12:06 YOU · REGROUP · ✓3/3"),
    LcdLine("12:09 YOU · HAZARD · ✓1/3", urgent = true),
)

/**
 * T1 Talk (board T1-a, -b, -d, -e), composed only from the kit: the board's
 * 12 dp top / bottom and 16 dp side padding inside the insets, 14 dp gaps,
 * never scrolls.
 */
@Composable
fun TalkPage(state: String) {
    val c = FieldRadio.colors
    val (lines, members, ptt) = when (state) {
        "hold" -> Triple(
            listOf(
                LcdLine("12:03 JO · STOPPING"), LcdLine("12:04 MARA · 2.1 S CLIP"),
                LcdLine("12:06 YOU · REGROUP · ✓3/3"), LcdLine("12:09 YOU · HAZARD · ✓3/3", urgent = true),
            ),
            TalkMembers, PttState.OnAir(7.3f),
        )
        "receiving" -> Triple(
            listOf(
                LcdLine("12:04 MARA · 2.1 S CLIP"), LcdLine("12:06 JO · REGROUP"),
                LcdLine("12:07 MARA · 3.1 S CLIP · CAUGHT UP"), LcdLine("12:08 DAWA · HAZARD", urgent = true),
            ),
            TalkMembers, PttState.Idle(),
        )
        "empty" -> Triple(
            listOf(
                LcdLine("12:00 ON AIR · SUNDAY RIDE"), LcdLine("12:20 DAWA LOST"), LcdLine("12:21 MARA LOST · JO LOST"),
                LcdLine("12:22 YOU · STOPPING · NO MEMBERS"), LcdLine("12:23 YOU · 3.0 S CLIP · NOT DELIVERED", urgent = true),
            ),
            emptyList(), PttState.Disabled(),
        )
        else -> Triple(TalkLines, TalkMembers, PttState.Idle())
    }
    val canSend = ptt is PttState.Idle
    Column(
        Modifier
            .fillMaxSize()
            .background(c.surface)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(Spacing.stack),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            HeaderPlate(onClick = {}, contentDescription = "My loops, 3 saved") {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    RadioText("LOOPS", style = FieldRadioType.operator(12, bold = true, tracking = 1f), maxLines = 1)
                    RadioText("3", style = FieldRadioType.machine(13), maxLines = 1)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                RadioText("SUNDAY RIDE", style = FieldRadioType.title, color = c.ink, minScale = 0.6f)
                RadioText("RIDE", style = FieldRadioType.subtitle, color = c.inkMuted, maxLines = 1)
            }
            PlateButton(onClick = {}, modifier = Modifier.width(72.dp), contentDescription = "Settings") { GearGlyph() }
        }
        MemberStrip(members)
        LCDReadout(lines, fill = true, modifier = Modifier.weight(1f))
        KeyPlateGrid(RideKeys, onKey = {}, enabled = canSend)
        PttPlate(ptt, onPress = {}, onRelease = {})
    }
}

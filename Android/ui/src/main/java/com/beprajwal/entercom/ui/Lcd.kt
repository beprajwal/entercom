package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One line on the LCD glass; [urgent] lines are signal orange. */
@Immutable
data class LcdLine(val text: String, val urgent: Boolean = false, val spokenText: String? = null)

/** A [width] stroke drawn just inside the bounds (the 3 dp LCD bezel). */
fun Modifier.insetBorder(color: Color, width: Dp): Modifier = drawWithContent {
    drawContent()
    drawInsetRect(color, width.toPx())
}

private fun DrawScope.drawInsetRect(color: Color, w: Float) {
    drawRect(color, topLeft = Offset(w / 2, w / 2), size = Size(size.width - w, size.height - w), style = Stroke(w))
}

/**
 * Faint horizontal scan lines over glass or a camera feed: [line] dark every
 * [period] (iOS: 2 pt at 12 % black every 4 pt).
 */
fun Modifier.scanLines(
    color: Color = Color.Black.copy(alpha = 0.12f),
    line: Dp = 2.dp,
    period: Dp = 4.dp,
): Modifier = drawWithContent {
    drawContent()
    val h = line.toPx()
    val step = period.toPx().coerceAtLeast(h + 1f)
    var y = 0f
    while (y < size.height) {
        drawRect(color, topLeft = Offset(0f, y), size = Size(size.width, minOf(h, size.height - y)))
        y += step
    }
}

/** The LCD glass: lcdGlass ground with the 3 dp lcdBorder bezel inside. */
fun Modifier.lcdGlass(colors: FieldRadioColors, border: Color = colors.lcdBorder): Modifier =
    background(colors.lcdGlass).insetBorder(border, Spacing.lcdBorder)

/**
 * A short fixed readout on the LCD glass (iOS `LCDReadout`): Fragment Mono 14,
 * 4 dp between lines, 12 dp padding, 3 dp bezel. With [fill] it becomes the
 * Talk screen's traffic LCD: at least 96 dp, takes the height it is given and
 * stacks lines from the bottom (newest last), clipping the oldest.
 */
@Composable
fun LCDReadout(
    lines: List<LcdLine>,
    modifier: Modifier = Modifier,
    fill: Boolean = false,
    scanLines: Boolean = false,
    maxLinesEach: Int = if (fill) 1 else 2,
) {
    val c = FieldRadio.colors
    val glass = modifier
        .fillMaxWidth()
        .then(if (fill) Modifier.heightIn(min = 96.dp) else Modifier)
        .lcdGlass(c)
        .then(if (scanLines) Modifier.scanLines(Color.Black.copy(alpha = 0.22f), 1.dp, 3.dp) else Modifier)
        .clipToBounds()
        .padding(12.dp)
    val text: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (line in lines) {
                RadioText(
                    line.text,
                    modifier = if(line.urgent||line.spokenText!=null)Modifier.semantics {
                        contentDescription=if(line.urgent)"Urgent, ${line.spokenText?:line.text}" else line.spokenText!!
                    } else Modifier,
                    style = FieldRadioType.lcd,
                    color = if (line.urgent) c.lcdUrgent else c.lcdText,
                    maxLines = maxLinesEach,
                )
            }
        }
    }
    if (fill) {
        // Bottom-anchored and allowed to overflow upward: the oldest lines clip.
        Box(glass, contentAlignment = Alignment.BottomStart) {
            Box(Modifier.fillMaxWidth().wrapContentHeight(Alignment.Bottom, unbounded = true)) { text() }
        }
    } else {
        Box(glass) { text() }
    }
}

/** [LCDReadout] for plain lines. */
@Composable
fun LCDReadout(vararg lines: String, modifier: Modifier = Modifier) {
    LCDReadout(lines.map { LcdLine(it) }, modifier)
}

/**
 * Text entry on the LCD glass (iOS `LCDField`): 64 dp tall (glove target),
 * Fragment Mono 17 in LCD amber, placeholder at 45 %, caps keyboard, no
 * autocorrect. [isError] turns the bezel orange. Pass the [label] of the
 * SectionLabel above it ("LOOP NAME") so TalkBack names the field.
 */
@Composable
fun LCDField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    label: String? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Done,
    onDone: (() -> Unit)? = null,
) {
    val c = FieldRadio.colors
    val style = FieldRadioType.field.copy(color = c.lcdText)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(c.lcdText),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Characters,
            autoCorrectEnabled = false,
            keyboardType = keyboardType,
            imeAction = imeAction,
        ),
        keyboardActions = KeyboardActions(onDone = onDone?.let { { it() } }),
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (label != null) {
                    Modifier.semantics {
                        contentDescription = label
                        if (isError) this.error("$label is not valid")
                    }
                } else {
                    Modifier
                },
            ),
        decorationBox = { inner ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = Spacing.target)
                    .lcdGlass(c, if (isError) c.urgent else c.lcdBorder)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    RadioText(placeholder, style = style, color = c.lcdText.copy(alpha = DisabledAlpha), maxLines = 1)
                }
                inner()
            }
        },
    )
}

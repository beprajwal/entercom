package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Segments lit for a member heard this recently (0–4). */
const val SignalSegments = 4

/** The bar colour for [segments] lit: 4 fresh, 2–3 stale, 0–1 lost (iOS `SignalBars`). */
fun signalColor(segments: Int, colors: FieldRadioColors): Color = when {
    segments >= 4 -> colors.signalFresh
    segments >= 2 -> colors.signalStale
    else -> colors.signalLost
}

/** Four signal-age bars, bottom aligned; unlit bars in signalUnfilled. */
@Composable
fun SignalBars(
    segments: Int,
    modifier: Modifier = Modifier,
    barWidth: Dp = 3.dp,
    barHeight: Dp = 18.dp,
) {
    val c = FieldRadio.colors
    val lit = segments.coerceIn(0, SignalSegments)
    val fill = signalColor(lit, c)
    Row(
        modifier.clearAndSetSemantics { contentDescription = "Signal $lit of $SignalSegments" },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        repeat(SignalSegments) { i ->
            Box(Modifier.size(barWidth, barHeight).background(if (i < lit) fill else c.signalUnfilled))
        }
    }
}

/** A member on the roster: call sign or name, hops away (1 = direct), signal segments. */
@Immutable
data class MemberSignal(val name: String, val segments: Int, val hops: Int = 1)

/**
 * A member on the Talk roster (iOS `RosterPlate`): call sign in Chakra 15 +2,
 * a `·N` hop badge in Mono 11 when relayed, four 3 × 18 bars, on a panel
 * chamfer-6 plate at least 44 dp tall.
 */
@Composable
fun MemberPlate(member: MemberSignal, modifier: Modifier = Modifier) {
    val c = FieldRadio.colors
    Row(
        modifier
            .defaultMinSize(minHeight = Spacing.headerPlate)
            .background(c.panel, Chamfer(6.dp))
            .padding(horizontal = 10.dp)
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioText(member.name.uppercase(), style = FieldRadioType.callSign, color = c.ink, maxLines = 1)
        if (member.hops > 1) {
            RadioText(
                "·${member.hops}",
                style = FieldRadioType.machine(11),
                color = c.hopBadge,
                modifier = Modifier.semantics { contentDescription = "${member.hops} hops" },
            )
        }
        SignalBars(member.segments)
    }
}

/**
 * The roster strip (iOS `RosterStrip`): member plates 8 dp apart, or one
 * muted [emptyText] plate when nobody is in range.
 */
@Composable
fun MemberStrip(members: List<MemberSignal>, modifier: Modifier = Modifier, emptyText: String = "NO MEMBERS") {
    val c = FieldRadio.colors
    if (members.isEmpty()) {
        Box(
            modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = Spacing.headerPlate)
                .background(c.panel, Chamfer(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            RadioText(emptyText, style = FieldRadioType.operator(15, tracking = 3f), color = c.inkMuted, maxLines = 1)
        }
    } else {
        Row(
            modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Spacing.rosterGap),
        ) {
            for (m in members) MemberPlate(m)
        }
    }
}

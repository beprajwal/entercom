package com.beprajwal.entercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Bars and cutout along the sides: content never sits under a landscape notch. */
private val SideInsets: WindowInsets
    @Composable get() = WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal)

/** Status bar (and a top cutout): what the first band clears. */
private val TopInsets: WindowInsets
    @Composable get() = WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)

/** Gesture / nav bar or the keyboard, whichever is taller: the bottom band rides above it. */
private val BottomInsets: WindowInsets
    @Composable get() = WindowInsets.navigationBars.union(WindowInsets.ime).only(WindowInsetsSides.Bottom)

/**
 * The shared screen layout (iOS `ScreenScaffold`), edge to edge: the surface
 * runs under the system bars; the [header] sits below the status bar (16 / 8
 * padding), the [content] scrolls in the middle (16 padding, 14 gaps), and the
 * [actions] are pinned to the bottom on a surface band (12 top, 16 sides and
 * bottom) above the gesture bar, lifted by the keyboard.
 *
 * [centered] centres short content vertically. With [scrolls] false the
 * content fills the height instead (L3's paper plate), 8 / 16 padding and
 * 12 gaps. Content is capped at 640 dp wide and centred.
 */
@Composable
fun ScreenScaffold(
    modifier: Modifier = Modifier,
    header: (@Composable () -> Unit)? = null,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
    centered: Boolean = false,
    scrolls: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = FieldRadio.colors
    ProvideRadioTextStyle(FieldRadioType.operator(15).copy(color = c.ink)) {
        Column(
            modifier
                .fillMaxSize()
                .background(c.surface)
                .windowInsetsPadding(SideInsets)
                .windowInsetsPadding(TopInsets),
        ) {
            if (header != null) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.widthIn(max = Spacing.maxContentWidth).fillMaxWidth()) { header() }
                }
            }
            val bottom = BottomInsets
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    // Without an action band the content itself clears the gesture bar and keyboard.
                    .then(if (actions == null) Modifier.windowInsetsPadding(bottom) else Modifier),
                contentAlignment = Alignment.TopCenter,
            ) {
                if (scrolls) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val viewport = maxHeight
                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Column(
                                Modifier
                                    .widthIn(max = Spacing.maxContentWidth)
                                    .fillMaxWidth()
                                    .then(if (centered) Modifier.heightIn(min = viewport) else Modifier)
                                    .padding(Spacing.gutter),
                                verticalArrangement = if (centered) {
                                    Arrangement.spacedBy(Spacing.stack, Alignment.CenterVertically)
                                } else {
                                    Arrangement.spacedBy(Spacing.stack)
                                },
                                content = content,
                            )
                        }
                    }
                } else {
                    Column(
                        Modifier
                            .widthIn(max = Spacing.maxContentWidth)
                            .fillMaxSize()
                            .padding(horizontal = Spacing.gutter, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        content = content,
                    )
                }
            }
            if (actions != null) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(c.surface)
                        .windowInsetsPadding(bottom)
                        .consumeWindowInsets(bottom)
                        .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(
                        Modifier.widthIn(max = Spacing.maxContentWidth).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(Spacing.actions),
                        content = actions,
                    )
                }
            }
        }
    }
}

package com.beprajwal.entercom.catalog

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.beprajwal.entercom.ui.Appearance
import com.beprajwal.entercom.ui.FieldRadioTheme
import com.beprajwal.entercom.ui.colorsFor

/**
 * The kit catalog. Opens on the index; `adb shell am start` can jump straight
 * to a page and appearance for screenshots:
 *
 *     adb shell am start -n com.beprajwal.entercom.catalog/.CatalogActivity \
 *         --es page talk --es state hold --es appearance light
 */
class CatalogActivity : ComponentActivity() {
    private var route by mutableStateOf(Route())
    private var appearance by mutableStateOf(Appearance.System)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        read(intent)
        setContent {
            val colors = colorsFor(appearance)
            LaunchedEffect(colors.isDark) {
                // Status and gesture bar icons follow the chassis, not the phone.
                val bars = if (colors.isDark) {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                }
                enableEdgeToEdge(bars, bars)
            }
            FieldRadioTheme(appearance) {
                BackHandler(enabled = route.page != Page.Index) { route = Route() }
                Catalog(route, appearance, onAppearance = { appearance = it }, onRoute = { route = it })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        read(intent)
    }

    private fun read(intent: Intent) {
        intent.getStringExtra("appearance")?.let { a ->
            Appearance.entries.firstOrNull { it.name.equals(a, ignoreCase = true) }?.let { appearance = it }
        }
        intent.getStringExtra("page")?.let { p ->
            Page.entries.firstOrNull { it.name.equals(p, ignoreCase = true) }?.let {
                route = Route(it, intent.getStringExtra("state") ?: "")
            }
        }
    }
}

enum class Page(val title: String) {
    Index("UI KIT"),
    Plates("PLATES"),
    Lcd("LCD"),
    Rows("HEADERS · ROWS"),
    Roster("MEMBERS · KEYS"),
    Qr("QR PLATE"),
    Camera("CAMERA"),
    Form("FORM · IME"),
    Talk("T1 · TALK"),
}

data class Route(val page: Page = Page.Index, val state: String = "")

@Composable
fun Catalog(route: Route, appearance: Appearance, onAppearance: (Appearance) -> Unit, onRoute: (Route) -> Unit) {
    val back = { onRoute(Route()) }
    when (route.page) {
        Page.Index -> IndexPage(appearance, onAppearance, onRoute)
        Page.Plates -> PlatesPage(back)
        Page.Lcd -> LcdPage(back)
        Page.Rows -> RowsPage(back)
        Page.Roster -> RosterPage(back)
        Page.Qr -> QrPage(back, route.state)
        Page.Camera -> CameraPage(back, route.state)
        Page.Form -> FormPage(back)
        Page.Talk -> TalkPage(route.state)
    }
}

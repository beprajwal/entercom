package com.beprajwal.entercom.catalog

import android.content.Intent
import android.graphics.Color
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
import androidx.compose.runtime.saveable.rememberSaveable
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
    /** The latest launch intent's request, applied once by the composition. */
    private var request by mutableStateOf<Request?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // A restored activity keeps its saved page; only a fresh launch reads the intent.
        if (savedInstanceState == null) request = Request.from(intent)
        setContent {
            var page by rememberSaveable { mutableStateOf(Page.Index) }
            var state by rememberSaveable { mutableStateOf("") }
            var appearance by rememberSaveable { mutableStateOf(Appearance.System) }
            LaunchedEffect(request) {
                request?.let { r ->
                    r.appearance?.let { appearance = it }
                    r.page?.let { page = it; state = r.state }
                    request = null
                }
            }
            val colors = colorsFor(appearance)
            LaunchedEffect(colors.isDark) {
                // Status and gesture bar icons follow the chassis, not the phone.
                val bars = if (colors.isDark) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(bars, bars)
            }
            FieldRadioTheme(appearance) {
                BackHandler(enabled = page != Page.Index) { page = Page.Index; state = "" }
                Catalog(
                    Route(page, state),
                    appearance,
                    onAppearance = { appearance = it },
                    onRoute = { page = it.page; state = it.state },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        request = Request.from(intent)
    }
}

/** `--es page / state / appearance` from a launch intent. */
private data class Request(val page: Page?, val state: String, val appearance: Appearance?) {
    companion object {
        fun from(intent: Intent) = Request(
            page = intent.getStringExtra("page")?.let { p -> Page.entries.firstOrNull { it.name.equals(p, ignoreCase = true) } },
            state = intent.getStringExtra("state") ?: "",
            appearance = intent.getStringExtra("appearance")?.let { a -> Appearance.entries.firstOrNull { it.name.equals(a, ignoreCase = true) } },
        )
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

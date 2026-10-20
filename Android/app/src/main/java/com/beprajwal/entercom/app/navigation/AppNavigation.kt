package com.beprajwal.entercom.app.navigation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.beprajwal.entercom.TalkScreen
import com.beprajwal.entercom.app.loop.*
import com.beprajwal.entercom.app.screens.*
import com.beprajwal.entercom.loop.LoopInvite
import com.beprajwal.entercom.ui.*
import kotlinx.coroutines.delay

/** Coordinator state is authoritative; the navigation back stack contains public IDs only. */
@Composable
fun AppNavigation(model: EntercomViewModel, state: AppState, onAppSettings: () -> Unit) {
    val nav = rememberNavController()
    val target = LoopRoutes.encode(state.loop.route.validated(state.loop.library))
    LaunchedEffect(target) {
        if (nav.currentBackStackEntry?.destination?.route != target) nav.navigate(target) {
            popUpTo(nav.graph.id) { inclusive = true }
            launchSingleTop = true
        }
    }
    BackHandler(state.loop.route != LoopRoute.NoLoop && state.loop.route != LoopRoute.Talk) { model.back() }
    Column(Modifier.fillMaxSize()) {
        state.error?.let { LCDReadout(it, modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("app-error")) }
        NavHost(nav, startDestination = "no-loop", modifier = Modifier.weight(1f)) {
            for (pattern in LoopRoutes.patterns) composable(pattern) {
                RouteScreen(model, state, onAppSettings)
            }
        }
    }
}

@Composable
private fun RouteScreen(model: EntercomViewModel, state: AppState, onAppSettings: () -> Unit) {
    val context = LocalContext.current
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var monotonicSeconds by remember { mutableDoubleStateOf(SystemClock.elapsedRealtime() / 1000.0) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            nowMillis = System.currentTimeMillis()
            monotonicSeconds = SystemClock.elapsedRealtime() / 1000.0
            var ticks = 0
            while (true) {
                delay(1000)
                nowMillis = System.currentTimeMillis()
                if (++ticks % 5 == 0) monotonicSeconds = SystemClock.elapsedRealtime() / 1000.0
            }
        }
    }
    val library = state.loop.library
    val active = library.active?.loop
    when (val route = state.loop.route.validated(library)) {
        LoopRoute.NoLoop -> NoLoopScreen(state.callSign, state.loop.load, library.saved.size, library.past.isNotEmpty(),
            model::openStart, model::openJoin, model::openMyLoops, model::settings, model::retry)
        LoopRoute.Start -> StartLoopScreen(state.name, state.choice, state.draft, model::changeName, model::changeTemplate,
            model::changeDraft, model::startLoop, model::back, error = state.loop.error)
        LoopRoute.Invite -> if (active != null) InviteScreen(active, state.pairing, nowMillis, model::back,
            onCopy = { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Entercom invite", LoopInvite.url(active))) },
            model::newCode, model::talk, pairingUnavailable = state.pairing.radioError != null)
        LoopRoute.Join -> JoinLoopScreen(state.input, state.pairing.joinPhase, state.cameraEnabled, model::changeInput,
            model::join, model::cancelJoin, model::confirmJoin, model::cancelJoin, model::back, model::turnOnCamera, onAppSettings,
            cameraNeedsSettings = state.cameraNeedsSettings,
            cameraFeed = { JoinCamera(state.cameraEnabled, state.pairing.joinPhase, model::scanned, model::cameraOff) })
        LoopRoute.Talk -> if (active != null) {
            val talk = state.talk.copy(members = state.roster.map { entry ->
                MemberSignal(entry.name ?: state.talk.senderNames[entry.nodeId] ?: entry.nodeId.toString().take(4), entry.segments(monotonicSeconds), entry.hops)
            })
            TalkScreen(active, talk, onKey = { model.broadcast(it.label, it.urgent) }, onOffAir = {},
                onLoops = model::openMyLoops, onLoopDetail = model::openDetail, onSettings = model::settings,
                canSend = state.connected && state.loop.endingUntilMillis == null)
        }
        LoopRoute.MyLoops -> MyLoopsScreen(state.loop, state.roster.size, nowMillis, model::talk, model::switchLoop,
            model::openPast, model::openStart, model::openJoin, model::back)
        is LoopRoute.LoopDetail -> if (active != null) LoopDetailScreen(active, state.roster, monotonicSeconds,
            model::back, model::editKeys, model::openInvite, model::askLeave, model::askEnd, state.loop.error)
        LoopRoute.EditKeys -> if (active != null) KeyEditorScreen(active, state.draft, state.choice, model::changeDraft,
            model::changeTemplate, model::saveKeys, model::back, state.loop.error)
        LoopRoute.EndConfirm -> if (active != null) EndLoopConfirmScreen(active, model::endLoop, model::back, state.loop.error)
        is LoopRoute.Ended -> library.past.firstOrNull { it.loopId == route.loopId }?.let {
            LoopEndedScreen(it, state.loop.error, model::openMyLoops)
        }
        is LoopRoute.Past -> library.past.firstOrNull { it.loopId == route.loopId }?.let {
            PastLoopScreen(it, model::back, { model.startLike(it.loopId) }, { model.askRemovePast(it.loopId) }, state.loop.error)
        }
        is LoopRoute.LeaveConfirm -> if (active != null) LeaveLoopConfirmScreen(active.name, model::leaveLoop, model::back, state.loop.error)
        is LoopRoute.RemovePast -> library.past.firstOrNull { it.loopId == route.loopId }?.let {
            RemovePastConfirmScreen(it.name, { model.removePast(it.loopId) }, model::back,
                deletionPending = state.loop.error?.startsWith("KEY NOT DELETED") == true, error = state.loop.error)
        }
        LoopRoute.Settings -> SettingsEntry(state.callSign, onAppSettings, model::back)
    }
}

@Composable
private fun SettingsEntry(callSign: String, onAppSettings: () -> Unit, onBack: () -> Unit) {
    ScreenScaffold(header = { LoopHeader("SETTINGS", onBack) }, actions = {
        PlateButton("APP PERMISSIONS", onAppSettings, Modifier.testTag("app-permissions"))
        PlateButton("BACK", onBack)
    }) {
        SectionLabel("THIS RADIO")
        LCDReadout("CALL SIGN · $callSign", "ENTERCOM · NEARBY LOOP RADIO")
        RadioText("Manage Nearby devices, notifications and camera access in app settings.", style = FieldRadioType.operator(15))
    }
}

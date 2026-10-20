package com.beprajwal.entercom.app.qr

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.util.concurrent.Executors
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QrScannerTest {
    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private class Camera : QrCamera {
        val analyzers = mutableListOf<(QrImage) -> Unit>()
        var releases = 0
        override fun bind(executor: Executor, analyze: (QrImage) -> Unit, onFailure: () -> Unit) { analyzers += analyze }
        override fun unbind() { releases++ }
    }
    private class Image(private val value: LumaImage? = LumaImage(byteArrayOf(1), 1, 1)) : QrImage {
        var closes = 0
        override fun luminance() = value
        override fun close() { closes++ }
    }
    private val owner = Owner()
    private val camera = Camera()
    private val posts = ArrayDeque<Runnable>()
    private val offered = mutableListOf<String>()
    private val executor = Executors.newSingleThreadExecutor()
    private var cameraOff = 0
    private var permission = true
    private var decode: (LumaImage) -> String? = { "invite" }
    private val scanner = QrScanner(owner.lifecycle, camera, { permission }, Executor { posts += it }, executor,
        { decode(it) }, offered::add, { cameraOff++ })
    private fun start() { owner.registry.currentState = Lifecycle.State.STARTED; scanner.setEnabled(true) }
    private fun drain() { while (posts.isNotEmpty()) posts.removeFirst().run() }

    @Test fun onlyExplicitEnableGrantedPermissionAndStartedLifecycleBind() {
        owner.registry.currentState = Lifecycle.State.STARTED
        assertTrue(camera.analyzers.isEmpty())
        permission = false
        scanner.setEnabled(true)
        assertTrue(camera.analyzers.isEmpty())
        permission = true
        scanner.refreshPermission()
        assertEquals(1, camera.analyzers.size)
        owner.registry.currentState = Lifecycle.State.CREATED
        assertEquals(1, camera.releases)
        owner.registry.currentState = Lifecycle.State.STARTED
        assertEquals(2, camera.analyzers.size)
        scanner.close()
        scanner.close()
        assertEquals(2, camera.releases)
        assertTrue(executor.isShutdown)
    }

    @Test fun duplicateFramesOfferOnceUntilConfirmationOrWorkingIsCleared() {
        start()
        val first = Image(); val duplicate = Image()
        camera.analyzers.last()(first); camera.analyzers.last()(duplicate)
        drain()
        assertEquals(listOf("invite"), offered)
        assertEquals(1, first.closes); assertEquals(1, duplicate.closes)
        assertEquals(1, camera.releases) // confirmed offer pauses/clears owned analyzer
        scanner.setPaused(true) // working must stay paused
        assertEquals(1, camera.analyzers.size)
        scanner.setPaused(false)
        assertEquals(2, camera.analyzers.size)
        camera.analyzers.last()(Image()); drain()
        assertEquals(listOf("invite", "invite"), offered)
        scanner.close()
    }

    @Test fun decoderExceptionMissingImageAndInactiveFramesAlwaysClose() {
        start()
        val missing = Image(null); camera.analyzers.last()(missing); assertEquals(1, missing.closes)
        val failed = Image(); decode = { error("decoder bug") }
        assertThrows(IllegalStateException::class.java) { camera.analyzers.last()(failed) }
        assertEquals(1, failed.closes)
        scanner.setPaused(true)
        val inactive = Image(); camera.analyzers.last()(inactive)
        assertEquals(1, inactive.closes)
        assertTrue(offered.isEmpty())
        scanner.close()
    }

    @Test fun staleDecodedResultAndLateFramesCannotReachNewSessionOrStoppedScreen() {
        start()
        val oldAnalyze = camera.analyzers.last()
        oldAnalyze(Image())
        owner.registry.currentState = Lifecycle.State.CREATED
        owner.registry.currentState = Lifecycle.State.STARTED
        drain()
        assertTrue(offered.isEmpty())
        val late = Image(); oldAnalyze(late); assertEquals(1, late.closes)
        assertTrue(posts.isEmpty())
        camera.analyzers.last()(Image())
        scanner.close()
        drain()
        assertTrue(offered.isEmpty())
    }

    @Test fun pendingOfferRechecksPermissionAndReleasesCameraWithoutExplicitRefresh() {
        start(); camera.analyzers.last()(Image())
        permission = false
        drain()
        assertEquals(1, camera.releases)
        assertEquals(1, cameraOff)
        assertTrue(offered.isEmpty())
        scanner.close()
    }

    @Test fun noMatchClosesFrameAndAllowsTheFollowingFrame() {
        start()
        decode = { null }
        val empty = Image(); camera.analyzers.last()(empty)
        assertEquals(1, empty.closes)
        assertTrue(posts.isEmpty())
        decode = { "invite" }
        camera.analyzers.last()(Image()); drain()
        assertEquals(listOf("invite"), offered)
        scanner.close()
    }

    @Test fun permissionRevocationReleasesCameraAndSuppressesPendingOffer() {
        start(); camera.analyzers.last()(Image())
        permission = false
        scanner.refreshPermission()
        drain()
        assertEquals(1, camera.releases)
        assertTrue(offered.isEmpty())
        scanner.close()
    }
}

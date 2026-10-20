package com.beprajwal.entercom

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import com.beprajwal.entercom.ble.BleExecutor
import com.beprajwal.entercom.core.MessageType
import com.beprajwal.entercom.core.TextPreset
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class OnAirServiceTest {
    private class RecordingSpeech : PresetSpeech {
        val spoken = mutableListOf<String>()
        var closes = 0
        override fun speak(text: String) { spoken += text }
        override fun shutdown() { closes++ }
    }

    private class ClosingExecutor : BleExecutor by InlineBleExecutor(), AutoCloseable {
        var closes = 0
        override fun close() { closes++ }
    }

    @Test fun boundSessionBecomesStartedForegroundAndSurvivesUnbind() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = Robolectric.buildService(OnAirService::class.java).create().bind()
        val service = controller.get()
        try {
            val radio = FakeBleRadio()
            val executor = ClosingExecutor()
            service.dependencies = OnAirDependencies(speechFactory = { RecordingSpeech() },
                executorFactory = { executor }, radioFactory = { _, _ -> radio },
                dispatcher = dispatcher, mainDispatcher = dispatcher,
                monotonicSeconds = { testScheduler.currentTime / 1000.0 }, wallClockMillis = { NOW },
            )
            assertSame(service, (service.onBind(null) as OnAirService.LocalBinder).service)
            service.goOnAir(goldenLoop(), "REALME")
            runCurrent()
            val stack = service.activeStack!!
            assertTrue(stack.runJob!!.isActive)
            val shadow = shadowOf(service)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)
            val notification = shadow.lastForegroundNotification
            assertEquals("ON AIR · SUNDAY RIDE", notification.extras.getString(Notification.EXTRA_TITLE))
            assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertNotNull(notification.smallIcon)
            val channel = service.getSystemService(NotificationManager::class.java).getNotificationChannel(notification.channelId)
            assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
            val tap = shadowOf(notification.contentIntent).savedIntent
            assertEquals(MainActivity::class.java.name, tap.component!!.className)
            val started = shadow.nextStartedService
            assertEquals(OnAirService::class.java.name, started.component!!.className)
            assertEquals(Service.START_STICKY, service.onStartCommand(started, 0, 1))
            assertFalse(shadow.isStoppedBySelf)
            assertEquals("REALME", service.session.value!!.callSign)
            assertEquals(NodeIdStore(service).load(), service.session.value!!.nodeId)

            controller.unbind()
            runCurrent()
            assertTrue(stack.runJob!!.isActive)
            assertFalse(shadow.isStoppedBySelf)
            service.offAir()
            runCurrent()
            assertTrue(stack.runJob!!.isCompleted)
            assertNull(service.session.value)
            assertTrue(shadow.isStoppedBySelf)
            assertTrue(shadow.isForegroundStopped)
            assertTrue(shadow.notificationShouldRemoved)
            assertEquals(1, executor.closes)
            assertEquals(1, radio.calls.count { it == "close" })
            service.offAir()
            controller.destroy()
            assertEquals(1, executor.closes)
        } finally {
            service.offAir()
            runCurrent()
        }
    }

    @Test fun coldStickyRestartWithNoRememberedLoopStopsImmediately() {
        val controller = Robolectric.buildService(OnAirService::class.java).create()
        val service = controller.get()
        assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertNull(service.session.value)
        controller.destroy()
    }

    @Test fun oneEventCollectorFeedsTalkStateAndSendingRecordsAckProgress() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = Robolectric.buildService(OnAirService::class.java).create()
        val service = controller.get()
        try {
            val radio = FakeBleRadio()
            service.dependencies = OnAirDependencies(speechFactory = { RecordingSpeech() },
                executorFactory = { ClosingExecutor() }, radioFactory = { _, _ -> radio },
                dispatcher = dispatcher, mainDispatcher = dispatcher,
                monotonicSeconds = { testScheduler.currentTime / 1000.0 }, wallClockMillis = { NOW },
            )
            service.goOnAir(goldenLoop(), "REALME")
            runCurrent()
            val stack = service.activeStack!!
            peripheral(radio, stack.tags.advertised(NOW)!!)
            runCurrent()
            injectHello(radio, stack.cipher, stack.messenger.nodeId)
            runCurrent()
            assertEquals(listOf("ANA"), service.talkState.value.members.map { it.name })
            // No members would also work; no transport acceptance may become an ACK.
            val send = backgroundScope.async { service.broadcast("HAZARD", true) }
            runCurrent()
            flushNotifications(radio)
            runCurrent()
            assertNotNull(send.await())
            assertEquals(1, service.talkState.value.lines.size)
            assertTrue(service.talkState.value.lines.single().text.endsWith("YOU · HAZARD · ✓0/1"))
            assertTrue(service.talkState.value.lines.single().urgent)
            service.offAir()
            runCurrent()
            assertTrue(service.talkState.value.lines.isEmpty())
            assertNull(service.broadcast("LEFT", false))
            controller.destroy()
        } finally {
            service.offAir()
            runCurrent()
        }
    }

    @Test fun failedRadioConstructionCleansExecutorAndForegroundOwnership() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = Robolectric.buildService(OnAirService::class.java).create()
        val service = controller.get()
        try {
            val executor = ClosingExecutor()
            service.dependencies = OnAirDependencies(speechFactory = { RecordingSpeech() }, executorFactory = { executor },
                radioFactory = { _, _ -> error("radio failed") }, dispatcher = dispatcher, mainDispatcher = dispatcher,
                monotonicSeconds = { testScheduler.currentTime / 1000.0 }, wallClockMillis = { NOW })
            assertThrows(IllegalStateException::class.java) { service.goOnAir(goldenLoop(), "REALME") }
            runCurrent()
            assertEquals(1, executor.closes)
            assertNull(service.session.value)
            assertNull(service.activeStack)
            assertTrue(shadowOf(service).isForegroundStopped)
            assertTrue(shadowOf(service).isStoppedBySelf)
            controller.destroy()
            assertEquals(1, executor.closes)
        } finally {
            service.offAir()
            runCurrent()
        }
    }

    @Test fun destroyingActiveServiceStopsItsOwnedStack() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = Robolectric.buildService(OnAirService::class.java).create()
        val service = controller.get()
        try {
            val radio = FakeBleRadio()
            val executor = ClosingExecutor()
            service.dependencies = OnAirDependencies(speechFactory = { RecordingSpeech() }, executorFactory = { executor }, radioFactory = { _, _ -> radio },
                dispatcher = dispatcher, mainDispatcher = dispatcher,
                monotonicSeconds = { testScheduler.currentTime / 1000.0 }, wallClockMillis = { NOW })
            service.goOnAir(goldenLoop(), "REALME")
            runCurrent()
            val stack = service.activeStack!!
            controller.destroy()
            runCurrent()
            assertTrue(stack.runJob!!.isCompleted)
            assertEquals(1, executor.closes)
            assertNull(service.session.value)
        } finally {
            service.offAir()
            runCurrent()
        }
    }

    @Test fun receivedPresetsAreSpokenOnceAndSpeakerEndsWithSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = Robolectric.buildService(OnAirService::class.java).create()
        val service = controller.get()
        try {
            val radio = FakeBleRadio()
            val speech = RecordingSpeech()
            service.dependencies = OnAirDependencies(speechFactory = { speech },
                executorFactory = { ClosingExecutor() }, radioFactory = { _, _ -> radio },
                dispatcher = dispatcher, mainDispatcher = dispatcher,
                monotonicSeconds = { testScheduler.currentTime / 1000.0 }, wallClockMillis = { NOW })
            service.goOnAir(goldenLoop(), "REALME")
            runCurrent()
            val stack = service.activeStack!!
            peripheral(radio, stack.tags.advertised(NOW)!!)
            runCurrent()
            injectHello(radio, stack.cipher, stack.messenger.nodeId)
            runCurrent()
            repeat(2) { inject(radio, stack.cipher, MessageType.PRESET, TextPreset("WAIT UP", false).payload, 456u) }
            runCurrent()
            assertEquals(listOf("Wait up"), speech.spoken)
            assertEquals(1, service.talkState.value.lines.size)
            service.offAir()
            runCurrent()
            assertEquals(1, speech.closes)
            controller.destroy()
            assertEquals(1, speech.closes)
        } finally {
            service.offAir()
            runCurrent()
        }
    }

    @Test fun finishingOldSendCannotWriteIntoReplacementSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = Robolectric.buildService(OnAirService::class.java).create()
        val service = controller.get()
        try {
            val oldRadio = FakeBleRadio()
            var nextRadio = oldRadio
            service.dependencies = OnAirDependencies(speechFactory = { RecordingSpeech() },
                executorFactory = { ClosingExecutor() }, radioFactory = { _, _ -> nextRadio },
                dispatcher = dispatcher, mainDispatcher = dispatcher,
                monotonicSeconds = { testScheduler.currentTime / 1000.0 }, wallClockMillis = { NOW })
            service.goOnAir(goldenLoop(), "FIRST")
            runCurrent()
            val old = service.activeStack!!
            peripheral(oldRadio, old.tags.advertised(NOW)!!)
            runCurrent()
            injectHello(oldRadio, old.cipher, old.messenger.nodeId)
            runCurrent()
            val pending = async { service.broadcast("LEFT", false) }
            runCurrent()
            assertFalse(pending.isCompleted)
            nextRadio = FakeBleRadio()
            service.goOnAir(goldenLoop(), "SECOND")
            runCurrent()
            assertNull(pending.await())
            assertTrue(service.talkState.value.lines.isEmpty())
            assertEquals("SECOND", service.session.value!!.callSign)
            assertTrue(old.runJob!!.isCompleted)
            service.offAir()
            runCurrent()
            controller.destroy()
        } finally {
            service.offAir()
            runCurrent()
        }
    }

}

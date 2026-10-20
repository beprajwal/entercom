package com.beprajwal.entercom.ble.android

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import com.beprajwal.entercom.ble.BleExecutor
import java.util.concurrent.RejectedExecutionException

/** Call transport.stop() before close(): its queued cleanup precedes the quit marker. Never joins Main. */
class BleHandlerExecutor : BleExecutor, AutoCloseable {
    private val thread = HandlerThread("entercom.ble").apply { start() }
    val handler = Handler(thread.looper)
    override val isCurrentThread: Boolean get() = Looper.myLooper() === handler.looper

    override fun execute(command: Runnable) {
        if (!handler.post(command)) throw RejectedExecutionException("BLE executor closed")
    }

    override fun executeAfter(delayMillis: Long, task: Runnable) = postDelayed(task, delayMillis)

    fun postDelayed(task: Runnable, delayMillis: Long) {
        if (!handler.postDelayed(task, delayMillis)) throw RejectedExecutionException("BLE executor closed")
    }

    override fun cancel(task: Runnable) = handler.removeCallbacks(task)

    override fun close() {
        // Post even on our own thread so already-queued transport.stop() runs first.
        handler.post { thread.quitSafely() }
    }
}

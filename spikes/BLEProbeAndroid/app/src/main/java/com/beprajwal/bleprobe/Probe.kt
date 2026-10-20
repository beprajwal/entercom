package com.beprajwal.bleprobe

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Process-wide probe session (the Android counterpart of BLESession /
 * blepeer). Owns one role's link, the receive tracker, the CSV log and the
 * send loop. Link events and tracker work are confined to [handler]'s
 * thread; sends run on a single worker thread; the UI polls the @Volatile
 * fields. Lives in a singleton so the foreground service keeps it alive with
 * the screen locked.
 */
object Probe {
    const val TAG = "BLEProbe"

    enum class Test(val label: String, val size: Int, val count: Int, val gapMs: Int) {
        THROUGHPUT("SEND TEST", 180, 500, 5), // 500 x 180 B, 5 ms gap (same as BLEProbe/blepeer)
        BLOB("BLOB 1.5 KB", 180, 9, 0),     // 9 x 180 B, no gap: a 3 s Codec2 clip
        TEXT("TEXT 100 B", 100, 1, 0),      // one 100 B message
    }

    private lateinit var app: Context
    private val thread = HandlerThread("probe.state").also { it.start() }
    val handler = Handler(thread.looper)
    private val sender = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile var role: String? = null; private set
    @Volatile var state = "idle"; private set
    @Volatile var connected = false; private set
    @Volatile var peer: String? = null; private set
    @Volatile var mtu = 0; private set
    @Volatile var discoverySecs: Double? = null; private set
    @Volatile var sending = false; private set
    @Volatile var autoSend = false
    @Volatile var lastRun: String? = null; private set
    @Volatile var lastSend: String? = null; private set

    private var peripheral: PeripheralLink? = null
    private var central: CentralLink? = null
    private var readyAtNanos = 0L
    private val logLines = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    val tracker = ReceiveTracker(handler) { line, stats -> onRunClosed(line, stats) }

    val rssi: Int? get() = central?.rssi
    val phy: String get() = central?.phy ?: "n/a"
    val attMtu: Int get() = central?.attMtu ?: 0

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        handler.post(tick)
    }

    val csvFile: File get() = File(app.getExternalFilesDir(null), "bleprobe.csv")

    fun log(message: String) {
        Log.i(TAG, message)
        synchronized(logLines) {
            logLines.addFirst("${clock.format(Date())} $message")
            while (logLines.size > 60) logLines.removeLast()
        }
    }

    fun recentLog(): List<String> = synchronized(logLines) { logLines.toList() }

    fun startPeripheral() = handler.post {
        if (role != null) return@post
        role = "peripheral-android"
        tracker.role = role!!
        state = "starting"
        acquireWake()
        ProbeService.start(app)
        peripheral = PeripheralLink(app, ::post).also { it.start() }
        log("role: peripheral (GATT server + advertising)")
    }

    fun startCentral() = handler.post {
        if (role != null) return@post
        role = "central-android"
        tracker.role = role!!
        state = "starting"
        acquireWake()
        ProbeService.start(app)
        central = CentralLink(app, ::post).also { it.start() }
        log("role: central (scanning for service)")
    }

    fun stop() = handler.post {
        peripheral?.stop()
        central?.stop()
        peripheral = null
        central = null
        tracker.handleDisconnect()
        role = null
        connected = false
        peer = null
        mtu = 0
        state = "idle"
        autoSend = false
        releaseWake()
        ProbeService.stop(app)
        log("stopped")
    }

    /** Runs one test as the sender: TX writes as central, RX notifications as peripheral. */
    fun runTest(test: Test) {
        if (!connected) { log("${test.label}: not connected"); return }
        if (sending) { log("${test.label}: a send is already running"); return }
        sending = true
        sender.execute {
            try { send(test) } catch (t: Throwable) { log("send crashed: $t") } finally { sending = false }
        }
    }

    private fun send(test: Test) {
        val c = central
        val p = peripheral
        val write: (ByteArray) -> Boolean = when {
            c != null -> c::writeChunk
            p != null -> p::notifyChunk
            else -> return
        }
        if (c != null) {
            // Central -> peripheral: the CTRL write starts the receiver's run clock.
            if (!c.writeConfig(RunConfig(test.size, test.count, test.gapMs))) {
                log("${test.label}: CTRL write failed")
                return
            }
        }
        val start = SystemClock.elapsedRealtimeNanos()
        var bytes = 0L
        for (i in 0 until test.count) {
            val encoded = Chunk(i.toLong(), SystemClock.elapsedRealtimeNanos(), test.size).encoded()
            if (!write(encoded)) {
                log("${test.label}: aborted at chunk $i/${test.count} (link down or stuck)")
                lastSend = "aborted at $i/${test.count}"
                return
            }
            bytes += encoded.size
            if (test.gapMs > 0) Thread.sleep(test.gapMs.toLong())
        }
        val secs = (SystemClock.elapsedRealtimeNanos() - start) / 1e9
        val terminator = Chunk.terminator(test.count).encoded()
        repeat(3) {
            write(terminator)
            Thread.sleep(50)
        }
        val summary = String.format(
            Locale.US, "%s: sent %d x %d B (%d B) in %.3f s = %.1f kbps sender-side",
            test.label, test.count, test.size, bytes, secs, if (secs > 0) bytes * 8 / secs / 1000 else 0.0,
        )
        lastSend = summary
        log(summary)
    }

    private fun post(event: LinkEvent) {
        handler.post { handle(event) }
    }

    private fun handle(event: LinkEvent) {
        when (event) {
            LinkEvent.Ready -> {
                readyAtNanos = SystemClock.elapsedRealtimeNanos()
                state = if (peripheral != null) "advertising" else "scanning"
                log("ready, $state")
            }
            is LinkEvent.Connected -> {
                mtu = event.mtu
                tracker.mtu = event.mtu
                peer = event.peer
                connected = true
                discoverySecs = if (readyAtNanos > 0) (SystemClock.elapsedRealtimeNanos() - readyAtNanos) / 1e9 else null
                state = "connected"
                log(String.format(Locale.US, "connected peer=%s mtu=%d (%.2fs after ready)", event.peer, event.mtu, discoverySecs ?: 0.0))
            }
            is LinkEvent.RunConfigReceived -> {
                val c = event.config
                log("run config: chunkSize=${c.chunkSize} count=${c.count} gapMillis=${c.gapMillis}")
                tracker.startRun()
            }
            is LinkEvent.ChunkReceived -> tracker.handleChunk(event.data, event.receivedAtNanos)
            is LinkEvent.Disconnected -> {
                log("disconnected: ${event.reason}")
                tracker.handleDisconnect()
                connected = false
                peer = null
                state = "disconnected (${event.reason}); " + if (peripheral != null) "advertising" else "scanning"
            }
            is LinkEvent.Info -> log(event.message)
            is LinkEvent.Failed -> {
                log("FAILED: ${event.reason}")
                state = "failed: ${event.reason}"
            }
        }
    }

    private fun onRunClosed(line: String, stats: RunStats) {
        lastRun = String.format(
            Locale.US, "recv %d/%d · loss %.1f%% · %.1f kbps · %.3f s",
            stats.received, stats.expected, stats.lossPercent, stats.kbps, stats.durationSecs,
        )
        Log.i(TAG, "CSV $line")
        log("run closed: $lastRun")
        try {
            val file = csvFile
            if (!file.exists()) file.writeText(CsvLog.HEADER + "\n")
            file.appendText(line + "\n")
        } catch (t: Throwable) {
            log("CSV write failed: $t")
        }
    }

    // 1 s housekeeping: RSSI poll (central) and the optional auto-send.
    private var lastAutoSendMs = 0L
    private val tick = object : Runnable {
        override fun run() {
            central?.readRssi()
            val now = SystemClock.elapsedRealtime()
            if (autoSend && connected && !sending && now - lastAutoSendMs >= 10_000) {
                lastAutoSendMs = now
                runTest(Test.THROUGHPUT)
            }
            handler.postDelayed(this, 1_000)
        }
    }

    private fun acquireWake() {
        if (wakeLock != null) return
        val pm = app.getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bleprobe:session").also {
            it.setReferenceCounted(false)
            it.acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWake() {
        wakeLock?.release()
        wakeLock = null
    }
}

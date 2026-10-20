package com.beprajwal.bleprobe

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.view.WindowInsets
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * One utilitarian screen: role, tests, live numbers, event log.
 *
 * Also drivable from adb (singleTop, so a second `am start` lands in onNewIntent):
 *   adb shell am start -n com.beprajwal.bleprobe/.MainActivity --es role peripheral|central|stop
 *   adb shell am start -n com.beprajwal.bleprobe/.MainActivity --es test throughput|blob|text
 *   adb shell am start -n com.beprajwal.bleprobe/.MainActivity --ez auto true|false
 *   adb shell am start -n com.beprajwal.bleprobe/.MainActivity --ez unfiltered true --es role central
 *     (diagnostic: scan without the service filter, log every advert at debug level, still
 *     connect only to the probe service. Needs the screen on: Android suspends unfiltered
 *     scans with the screen off.)
 */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var live: TextView
    private lateinit var logView: TextView
    private lateinit var auto: CheckBox
    private val testButtons = mutableListOf<Button>()
    private val roleButtons = mutableListOf<Button>()
    private var pendingIntent: Intent? = null

    private val permissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Probe.init(this)
        setContentView(buildUi())
        pendingIntent = intent
        if (hasBlePermissions()) handleIntent() else requestPermissions(permissions, 1)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingIntent = intent
        if (hasBlePermissions()) handleIntent()
    }

    override fun onRequestPermissionsResult(requestCode: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, perms, results)
        if (hasBlePermissions()) handleIntent() else Probe.log("Bluetooth permissions denied")
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(refresh)
    }

    private fun hasBlePermissions() = permissions.take(3).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun handleIntent() {
        val i = pendingIntent ?: return
        pendingIntent = null
        if (i.hasExtra("unfiltered")) CentralLink.DEBUG_UNFILTERED = i.getBooleanExtra("unfiltered", false)
        when (i.getStringExtra("role")) {
            "peripheral" -> startRole(central = false)
            "central" -> startRole(central = true)
            "stop" -> Probe.stop()
        }
        when (i.getStringExtra("test")) {
            "throughput" -> Probe.runTest(Probe.Test.THROUGHPUT)
            "blob" -> Probe.runTest(Probe.Test.BLOB)
            "text" -> Probe.runTest(Probe.Test.TEXT)
        }
        if (i.hasExtra("auto")) {
            Probe.autoSend = i.getBooleanExtra("auto", false)
            auto.isChecked = Probe.autoSend
        }
    }

    private fun startRole(central: Boolean) {
        if (!hasBlePermissions()) {
            requestPermissions(permissions, 1)
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null || !adapter.isEnabled) {
            Probe.log("Bluetooth is OFF: turn it on, then press the role again")
            @Suppress("MissingPermission")
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        if (central) Probe.startCentral() else Probe.startPeripheral()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        fun row(vararg views: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
        }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = true
            setOnClickListener { onClick() }
        }

        root.addView(TextView(this).apply {
            text = "BLEProbe (SPIKE-01, Android)"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        })
        val p = button("Peripheral") { startRole(central = false) }
        val c = button("Central") { startRole(central = true) }
        val s = button("Stop") { Probe.stop() }
        roleButtons += listOf(p, c)
        root.addView(row(p, c, s))

        Probe.Test.entries.forEach { t -> testButtons += button(t.label) { Probe.runTest(t) } }
        root.addView(row(*testButtons.toTypedArray()))

        auto = CheckBox(this).apply {
            text = "Auto: SEND TEST every 10 s while connected (locked / walk-away)"
            setOnCheckedChangeListener { _, checked -> Probe.autoSend = checked }
        }
        root.addView(auto)

        live = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 14f
            setPadding(0, 16, 0, 16)
        }
        root.addView(live)

        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
        }
        root.addView(logView)

        // Android 15 draws edge to edge: pad by the status / nav bar insets so
        // the controls aren't hidden under them.
        return ScrollView(this).apply {
            addView(root, MATCH_PARENT, WRAP_CONTENT)
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            val t = Probe.tracker
            val liveLoss = if (t.liveExpected > 0) (t.liveExpected - t.liveReceived) * 100.0 / t.liveExpected else 0.0
            val mtuLine = when {
                Probe.mtu <= 0 -> "MTU -"
                Probe.discoverySecs != null -> String.format(Locale.US, "MTU %d · %.2fs to connect", Probe.mtu, Probe.discoverySecs)
                else -> "MTU ${Probe.mtu}"
            }
            live.text = buildString {
                appendLine("role      ${Probe.role ?: "-"}")
                appendLine("state     ${Probe.state}")
                appendLine("connected ${Probe.connected}  peer ${Probe.peer ?: "-"}")
                appendLine(mtuLine + if (Probe.attMtu > 0) "  (ATT ${Probe.attMtu})" else "")
                appendLine("RSSI      ${Probe.rssi?.let { "$it dBm" } ?: "n/a (central only)"}  PHY ${Probe.phy}")
                appendLine(String.format(Locale.US, "recv      %d  loss %.1f%%  live %.1f kbps", t.liveReceived, liveLoss, t.liveKbps))
                appendLine("last run  ${Probe.lastRun ?: "-"}")
                appendLine("last send ${Probe.lastSend ?: "-"}")
                append("CSV       ${Probe.csvFile.absolutePath}")
            }
            logView.text = Probe.recentLog().joinToString("\n")
            val running = Probe.role != null
            roleButtons.forEach { it.isEnabled = !running }
            testButtons.forEach { it.isEnabled = Probe.connected && !Probe.sending }
            ui.postDelayed(this, 250)
        }
    }
}

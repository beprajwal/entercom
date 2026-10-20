package com.beprajwal.entercom

import com.beprajwal.entercom.core.NodeId
import java.util.Locale

/** Operator copy pinned to reviewed Swift literals; platform/terminology exceptions are explicit below. */
object Strings {
    const val SETTINGS = "SETTINGS"
    const val CALL_SIGN = "CALL SIGN"
    const val LOOP = "LOOP"
    const val APPEARANCE = "APPEARANCE"
    const val SYSTEM = "SYSTEM"
    const val LIGHT = "LIGHT"
    const val DARK = "DARK"
    const val VOICE_SOUND = "VOICE & SOUND"
    const val VOICE_MODEL = "VOICE MODEL"
    const val CHECKING = "CHECKING…"
    const val NOT_SUPPORTED = "NOT SUPPORTED"
    const val NOT_INSTALLED = "NOT INSTALLED"
    const val DOWNLOAD_FAILED = "DOWNLOAD FAILED"
    const val INSTALLED = "INSTALLED"
    const val DOWNLOADING_PENDING = "DOWNLOADING…"
    const val DOWNLOAD_VOICE_MODEL = "DOWNLOAD VOICE MODEL"
    const val MODEL_DOWNLOAD_CAPTION = "One download, best on Wi-Fi before the ride. After that, listening runs on this phone, offline."
    const val EARCONS = "Earcons"
    const val EARCONS_CAPTION = "Short beeps for listen, sent, roger, error and members coming and going."
    const val EARBUD_VOICE = "Earbud button opens voice"
    const val WAKE_WORD = "“Entercom” wake word"
    const val WAKE_CAPTION = "Keeps the mic on all ride and uses more battery. Music plays on undimmed."
    const val MIC_STANDBY = "MIC STANDBY"
    const val SOUND_CREDITS = "SOUND CREDITS"
    const val CREDITS_GENERATED = "ALL EARCONS ARE GENERATED ON THIS DEVICE."
    const val CREDITS_NO_THIRD_PARTY = "NO THIRD-PARTY AUDIO. NOTHING TO CREDIT."
    const val CREDITS_EXPLANATION = "Square-wave tones and a radio-squelch tail, each under 400 ms, synthesized by Entercom itself."
    const val LISTEN_OPEN = "LISTEN-OPEN"
    const val LISTEN_OPEN_CAPTION = "A voice window opened, or PTT"
    const val SENT = "SENT"
    const val SENT_CAPTION = "A preset left this phone"
    const val ROGER = "ROGER"
    const val ROGER_CAPTION = "Your clip went out; after each clip played"
    const val ERROR = "ERROR"
    const val MEMBER_JOIN = "MEMBER JOIN"
    const val MEMBER_JOIN_CAPTION = "A member joined"
    const val MEMBER_LOST = "MEMBER LOST"
    const val MEMBER_LOST_CAPTION = "A member was lost"
    const val BACK_TO_SETTINGS = "BACK TO SETTINGS"
    const val NO_MEMBERS = "NO MEMBERS"

    // Approved Android/terminology differences; copy-parity.json records the original Swift and why.
    const val EARBUD_CAPTION = "Press a supported headset button, then say a preset or just talk. Press again to cancel. Needs the wake word or MIC STANDBY on."
    const val STANDBY_CAPTION = "Keeps the mic open while a loop is on air so TALK works from the notification and the loop stays relayed while the phone sleeps. Shows Android's green mic indicator while the mic is active."
    const val NOTIFICATION_CAPTION = "Shows the loop and its keys in the on-air notification. It stays on while a loop is on air."
    const val ERROR_CAPTION = "No match, nothing heard, no members"
    const val ALWAYS_ON = "ALWAYS ON"
    const val BATTERY = "BATTERY"
    const val ADD_TALK_TILE = "ADD THE TALK TILE"

    // P1 common notice copy and Android explainers, from the approved Android Permissions board.
    const val PERMISSION_NEEDED = "PERMISSION NEEDED"
    const val OPEN_SETTINGS = "OPEN SETTINGS"
    const val CONTINUE = "CONTINUE"
    const val NOT_NOW = "NOT NOW"
    const val NEARBY_DEVICES = "NEARBY DEVICES"
    const val BLUETOOTH_NEEDED = "Entercom needs Bluetooth to find nearby members."
    const val BLUETOOTH_EXPLANATION = "Entercom needs Bluetooth to find nearby members. Android calls it ‘Nearby devices’."
    const val BLUETOOTH_OFF = "BLUETOOTH IS OFF"
    const val BLUETOOTH_OFF_EXPLANATION = "Entercom’s radio is Bluetooth. Members can’t hear you until it’s on."
    const val TURN_ON_BLUETOOTH = "TURN ON BLUETOOTH"
    const val MICROPHONE = "MICROPHONE"
    const val MICROPHONE_NEEDED = "Entercom needs the microphone to send voice clips."
    const val MICROPHONE_EXPLANATION = "Entercom needs the microphone to send voice clips. Keys work without it."
    const val NOTIFICATIONS = "NOTIFICATIONS"
    const val NOTIFICATIONS_NEEDED = "Entercom needs notifications to show TALK on the lock screen. The loop stays on air without them."
    const val NOTIFICATIONS_EXPLANATION = "While a loop is on air one notification stays up. It is how TALK works without unlocking."
    const val CAMERA = "CAMERA"
    const val CAMERA_EXPLANATION = "Or skip it and type the code."
    const val TYPE_THE_CODE = "TYPE THE CODE"
    const val KEEP_LOOP_ON_AIR = "KEEP THE LOOP ON AIR"
    const val BATTERY_EXPLANATION = "Next, Android asks to let Entercom run in the background. Only matters while a loop is on air."
    const val REQUEST_EXEMPTION = "REQUEST EXEMPTION"
    const val WAITING_FOR_ANDROID = "WAITING FOR ANDROID…"
    const val BLUETOOTH_UNAVAILABLE = "BLUETOOTH LE UNAVAILABLE"
    const val BLUETOOTH_UNAVAILABLE_EXPLANATION = "This device has no Bluetooth LE radio. You can still browse your saved loops."

    const val CAMERA_SETTINGS_GUIDANCE = "ALLOW IT IN SETTINGS, OR TYPE THE CODE"
    const val BATTERY_SAVE_FAILED = "COULDN'T SAVE BATTERY CHOICE"
    val NEARBY_LINES = listOf("PHONE TO PHONE OVER BLUETOOTH", "NO INTERNET · NO LOCATION")
    val MICROPHONE_LINES = listOf("ONLY WHILE YOU TALK", "OR ALL RIDE WITH MIC STANDBY ON")
    val NOTIFICATION_LINES = listOf("THE LOOP ON YOUR LOCK SCREEN", "TALK · HAZARD · STOPPING · NO SOUND")
    val CAMERA_LINES = listOf("ONLY TO READ A LOOP CODE", "NOTHING IS SAVED OR SENT")
    val BATTERY_LINES = listOf("ANDROID PAUSES APPS TO SAVE BATTERY", "PAUSED, CLIPS ARRIVE LATE", "AND RELAYS STOP")
    fun bluetoothOffLines(loopName: String?) = listOf(loopName?.let { "$it · OFF AIR" } ?: "OFF AIR", "BACK ON AIR WHEN BLUETOOTH IS")

    fun downloading(fraction: Double): String {
        require(fraction.isFinite())
        return "DOWNLOADING ${(fraction * 100).toInt()}%"
    }

    fun footer(version: String, node: NodeId): String =
        "ENTERCOM $version · NODE ${node.toString().takeLast(4).uppercase(Locale.ROOT)}"
}

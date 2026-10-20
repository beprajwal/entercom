package com.beprajwal.entercom.settings

import com.beprajwal.entercom.Strings
import com.beprajwal.entercom.core.NodeId
import com.google.gson.JsonParser
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CopyParityTest {
    private val values: Map<String, String> get() = mapOf(
        "settings" to Strings.SETTINGS, "callSign" to Strings.CALL_SIGN, "loop" to Strings.LOOP,
        "appearance" to Strings.APPEARANCE, "system" to Strings.SYSTEM, "light" to Strings.LIGHT, "dark" to Strings.DARK,
        "voiceSound" to Strings.VOICE_SOUND, "voiceModel" to Strings.VOICE_MODEL,
        "checking" to Strings.CHECKING, "unsupported" to Strings.NOT_SUPPORTED, "notInstalled" to Strings.NOT_INSTALLED,
        "downloading" to Strings.downloading(.42), "downloadFailed" to Strings.DOWNLOAD_FAILED, "installed" to Strings.INSTALLED,
        "downloadingPending" to Strings.DOWNLOADING_PENDING, "downloadVoiceModel" to Strings.DOWNLOAD_VOICE_MODEL,
        "modelDownloadCaption" to Strings.MODEL_DOWNLOAD_CAPTION,
        "earcons" to Strings.EARCONS, "earconsCaption" to Strings.EARCONS_CAPTION,
        "earbudVoice" to Strings.EARBUD_VOICE, "earbudCaption" to Strings.EARBUD_CAPTION,
        "wakeWord" to Strings.WAKE_WORD, "wakeCaption" to Strings.WAKE_CAPTION,
        "micStandby" to Strings.MIC_STANDBY, "standbyCaption" to Strings.STANDBY_CAPTION,
        "notificationCaption" to Strings.NOTIFICATION_CAPTION,
        "soundCredits" to Strings.SOUND_CREDITS, "creditsGenerated" to Strings.CREDITS_GENERATED,
        "creditsNoThirdParty" to Strings.CREDITS_NO_THIRD_PARTY, "creditsExplanation" to Strings.CREDITS_EXPLANATION,
        "listenOpen" to Strings.LISTEN_OPEN, "listenOpenCaption" to Strings.LISTEN_OPEN_CAPTION,
        "sent" to Strings.SENT, "sentCaption" to Strings.SENT_CAPTION,
        "roger" to Strings.ROGER, "rogerCaption" to Strings.ROGER_CAPTION,
        "error" to Strings.ERROR, "errorCaption" to Strings.ERROR_CAPTION,
        "memberJoin" to Strings.MEMBER_JOIN, "memberJoinCaption" to Strings.MEMBER_JOIN_CAPTION,
        "memberLost" to Strings.MEMBER_LOST, "memberLostCaption" to Strings.MEMBER_LOST_CAPTION,
        "backToSettings" to Strings.BACK_TO_SETTINGS, "noMembers" to Strings.NO_MEMBERS,
        "footer" to Strings.footer("1.2 (3)", NodeId(0xabcdefuL)),
        "alwaysOn" to Strings.ALWAYS_ON, "battery" to Strings.BATTERY, "addTalkTile" to Strings.ADD_TALK_TILE,
    )
    private fun repository(): File {
        val android = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").isFile }
        return requireNotNull(android) { "Locate Android/settings.gradle.kts before checking Swift sources" }.let { requireNotNull(it.parentFile) }
    }
    private fun literals(source: String): Set<String> {
        val pattern = Regex(""""((?:\\.|[^"\\])*)"""")
        val unicode = Regex("""\\u\{([0-9a-fA-F]+)\}""")
        return pattern.findAll(source.lineSequence().filterNot { it.trimStart().startsWith("//") }.joinToString("\n"))
            .map { match -> unicode.replace(match.groupValues[1]) {
                String(Character.toChars(it.groupValues[1].toInt(16)))
            } }.toSet()
    }

    @Test fun reviewedCopyMatchesRealSwiftLiteralsWithExplicitPlatformExceptions() {
        val entries = javaClass.getResourceAsStream("/copy-parity.json")!!.reader().use { JsonParser.parseReader(it).asJsonArray }
        val seen = mutableSetOf<String>()
        val overrides = mutableSetOf<String>()
        for (element in entries) {
            val entry = element.asJsonObject
            val key = entry["key"].asString
            assertTrue("Duplicate copy key $key", seen.add(key))
            assertEquals(key, entry["value"].asString, values[key])
            if (entry["kind"].asString == "android") {
                assertTrue(entry["reason"].asString.isNotBlank())
                assertTrue(File(repository(), entry["designSource"].asString).isFile)
                continue
            }
            val sourceFile = File(repository(), entry["swiftSource"].asString)
            assertTrue("Real Swift source for $key", sourceFile.isFile)
            val source = sourceFile.readText()
            if (entry["kind"].asString == "derived") {
                assertTrue(source.substringAfter("enum AppearanceMode").substringBefore("var id")
                    .contains(Regex("""\b${entry["swiftCase"].asString}\b""")))
                assertTrue(source.contains("rawValue.uppercased()"))
                assertEquals(entry["swiftCase"].asString.uppercase(), values[key])
            } else {
                assertTrue("Swift literal for $key", entry["swiftLiteral"].asString in literals(source))
                if (entry["kind"].asString == "override") {
                    overrides += key
                    assertTrue(entry["reason"].asString.isNotBlank())
                } else if (entry["kind"].asString == "shared") {
                    assertEquals(key, entry["swiftLiteral"].asString, entry["value"].asString)
                }
            }
        }
        assertEquals(values.keys, seen)
        assertEquals(setOf("errorCaption", "standbyCaption", "earbudCaption", "notificationCaption"), overrides)
    }

    @Test fun dynamicCopyFormatsArgumentsWithoutChangingOperatorNames() {
        assertEquals("DOWNLOADING 0%", Strings.downloading(0.0))
        assertEquals("DOWNLOADING 42%", Strings.downloading(.429))
        assertEquals("DOWNLOADING 100%", Strings.downloading(1.0))
        assertEquals("ENTERCOM 2.0 · NODE FFFF", Strings.footer("2.0", NodeId(ULong.MAX_VALUE)))
        assertEquals("ENTERCOM dev · NODE 0001", Strings.footer("dev", NodeId(1u)))
    }

    @Test fun androidCaptionsDescribeAndroidHardwareAndApprovedTerminology() {
        val captions = listOf(Strings.STANDBY_CAPTION, Strings.EARBUD_CAPTION, Strings.NOTIFICATION_CAPTION).joinToString(" ")
        for (forbidden in listOf("AirPods", "Dynamic Island", "Control Center", "orange mic dot")) {
            assertFalse(forbidden, captions.contains(forbidden, ignoreCase = true))
        }
        assertTrue(Strings.STANDBY_CAPTION.contains("green mic indicator"))
        assertEquals("No match, nothing heard, no members", Strings.ERROR_CAPTION)
    }
}

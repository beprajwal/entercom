package com.beprajwal.entercom.app.qr

import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.loop.LoopConfig
import com.beprajwal.entercom.loop.LoopId
import com.beprajwal.entercom.loop.LoopStarter
import com.beprajwal.entercom.loop.LoopInvite
import com.beprajwal.entercom.loop.LoopTemplate
import com.beprajwal.entercom.loop.PresetKey
import com.beprajwal.entercom.loop.TemplateId
import com.beprajwal.entercom.ui.QRModules
import com.beprajwal.entercom.ui.QRQuietModules
import com.google.zxing.BarcodeFormat
import com.google.zxing.oned.Code128Writer
import org.junit.Assert.*
import org.junit.Test

class InviteQrTest {
    private fun fixtureLoop(name: String, template: LoopTemplate, node: NodeId, starterName: String): Loop {
        val seed = ByteArray(32) { (it + 64).toByte() }
        val starter = LoopStarter(Loop.publicKeyFor(seed), node, starterName, 1_760_000_000_000u)
        return Loop(requireNotNull(LoopId.of(ByteArray(16) { it.toByte() })), ByteArray(32) { (it + 32).toByte() },
            LoopConfig(name, template, 1u, node), starter, seed)
    }

    @Test fun generatedInviteDecodesToFullUrlAndNeverCarriesSigningSeed() {
        val loop = fixtureLoop("SUNDAY RIDE", LoopTemplate.RIDE, NodeId(7u), "RIDER")
        val modules = InviteQr.modules(loop)
        val text = QrDecoder().decode(image(modules))
        assertEquals(LoopInvite.url(loop), text)
        val member = LoopInvite.decodeText(requireNotNull(text))
        assertEquals(loop.withoutSigningKey, member)
        assertNull(member.signingKey)
        assertEquals(modules, InviteQr.modules(loop.withoutSigningKey))
        // No writer-added margin: the top-left finder module itself is dark.
        assertTrue(modules[0, 0])
    }

    @Test fun longestMultibyteInviteFitsPlateAndDecodesAtWholePixelScale() {
        val template = LoopTemplate(TemplateId.CUSTOM, (0 until 6).map { PresetKey("界".repeat(5) + it, it == 0) })
        val loop = fixtureLoop("界".repeat(10) + "AB", template, NodeId(ULong.MAX_VALUE), "界".repeat(10) + "CD")
        val modules = InviteQr.modules(loop)
        val availablePixels = 240 // 320dp handset minus plate/outer padding, at mdpi.
        val modulePixels = availablePixels / (modules.size + 2 * QRQuietModules)
        assertTrue(modulePixels >= 1)
        val side = (modules.size + 2 * QRQuietModules) * modulePixels
        assertTrue(side <= availablePixels)
        assertEquals(LoopInvite.url(loop), QrDecoder().decode(image(modules, modulePixels, QRQuietModules)))
    }

    @Test fun exactGeneratedInviteWithDifficultFinderPatternStillDecodes() {
        // A synthetic invite whose generated QR exposes ZXing's perspective detector ambiguity.
        val url = "entercom://join/AtvdypG46yfLT-e1d8GQPV9XqBRUbG58zesg46EG1_c0RjArAajj23VykTVsXo1o_Ujw6fVPTYnGcZ_fSDJcurZ9Rb2r2t-G_kNYngp_VaevAAAAAAAAAAcAAAGhWi4OIgVSSURFUgAAAAEAAAAAAAAABwtTVU5EQVkgUklERQEACFNUT1BQSU5HAQZIQVpBUkQAB1JFR1JPVVAACFBVTkNUVVJFAARMRUZUAAVSSUdIVA"
        val modules = InviteQr.modules(LoopInvite.decodeText(url))
        assertEquals(url, QrDecoder().decode(image(modules)))
    }

    @Test fun noQrReturnsNullAndDecoderCanBeReusedAfterNoMatch() {
        val decoder = QrDecoder()
        assertNull(decoder.decode(LumaImage(ByteArray(100 * 100) { -1 }, 100, 100)))
        assertNull(decoder.decode(LumaImage(ByteArray(100 * 100), 100, 100)))
        val loop = fixtureLoop("RIDE", LoopTemplate.RIDE, NodeId(7u), "RIDER")
        assertEquals(LoopInvite.url(loop), decoder.decode(image(InviteQr.modules(loop))))
    }

    @Test fun otherBarcodeFormatsAreNotOfferedAsQrInvites() {
        val matrix = Code128Writer().encode("not a QR invite", BarcodeFormat.CODE_128, 300, 80)
        val pixels = ByteArray(matrix.width * matrix.height) { i -> if (matrix[i % matrix.width, i / matrix.width]) 0 else -1 }
        assertNull(QrDecoder().decode(LumaImage(pixels, matrix.width, matrix.height)))
    }

    private fun image(modules: QRModules, scale: Int = 4, quiet: Int = 4): LumaImage {
        val side = (modules.size + 2 * quiet) * scale
        return LumaImage(ByteArray(side * side) { index ->
            val x = index % side / scale - quiet
            val y = index / side / scale - quiet
            if (x in 0 until modules.size && y in 0 until modules.size && modules[x, y]) 0 else -1
        }, side, side)
    }
}

package com.beprajwal.entercom.app.qr

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.ChecksumException
import com.google.zxing.DecodeHintType
import com.google.zxing.FormatException
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer

/** Offline QR-only decoder. Confined to the scanner's single analysis executor. */
class QrDecoder {
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true))
    }

    fun decode(image: LumaImage): String? = decodeUpright(image) ?: decodeUpright(LumaPlane.rotate(image, 90))

    // Finder candidates are searched by rows. A quarter turn avoids row-order ambiguities even
    // in some pristine symbols, while retaining the normal perspective detector for camera frames.
    // One retry bounds work; ImageAnalysis keeps only the latest frame while this lane is busy.
    private fun decodeUpright(image: LumaImage): String? = try {
        val source = PlanarYUVLuminanceSource(image.bytes, image.width, image.height,
            0, 0, image.width, image.height, false)
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: NotFoundException) {
        null
    } catch (_: ChecksumException) {
        null
    } catch (_: FormatException) {
        null
    } finally {
        reader.reset()
    }
}

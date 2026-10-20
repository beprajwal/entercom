package com.beprajwal.entercom.app.qr

import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.loop.LoopInvite
import com.beprajwal.entercom.ui.QRModules
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** Full member invite, exactly as the QR/COPY protocol; no pairing or signing seed. */
object InviteQr {
    fun modules(loop: Loop): QRModules {
        val matrix = QRCodeWriter().encode(LoopInvite.url(loop), BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0))
        return QRModules(matrix.width) { x, y -> matrix[x, y] }
    }
}

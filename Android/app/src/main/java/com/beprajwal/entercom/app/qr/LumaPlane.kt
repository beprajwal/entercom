package com.beprajwal.entercom.app.qr

import java.nio.ByteBuffer

/** Exclusive right/bottom, in the unrotated plane's coordinates. */
data class LumaCrop(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** Tightly packed, row-major luminance owned by this analysis frame. */
data class LumaImage(val bytes: ByteArray, val width: Int, val height: Int) {
    init { require(width > 0 && height > 0 && width.toLong() * height == bytes.size.toLong()) }
}

object LumaPlane {
    fun copy(buffer: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int, crop: LumaCrop): ByteArray {
        require(width > 0 && height > 0 && rowStride > 0 && pixelStride > 0)
        require((width - 1L) * pixelStride + 1 <= rowStride)
        require(crop.left >= 0 && crop.top >= 0 && crop.right > crop.left && crop.right <= width && crop.bottom > crop.top && crop.bottom <= height)
        val outputWidth = crop.right - crop.left
        val outputHeight = crop.bottom - crop.top
        require(outputWidth.toLong() * outputHeight <= Int.MAX_VALUE)
        val base = buffer.position()
        val last = base + (crop.bottom - 1L) * rowStride + (crop.right - 1L) * pixelStride
        require(last < buffer.limit()) { "luminance crop exceeds the available plane" }
        return ByteArray(outputWidth * outputHeight) { index ->
            buffer.get(base + (crop.top + index / outputWidth) * rowStride + (crop.left + index % outputWidth) * pixelStride)
        }
    }

    fun rotate(image: LumaImage, degrees: Int): LumaImage {
        require(degrees in setOf(0, 90, 180, 270))
        val width = if (degrees % 180 == 0) image.width else image.height
        val height = if (degrees % 180 == 0) image.height else image.width
        val bytes = ByteArray(image.bytes.size)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val (targetX, targetY) = when (degrees) {
                90 -> image.height - 1 - y to x
                180 -> image.width - 1 - x to image.height - 1 - y
                270 -> y to image.width - 1 - x
                else -> x to y
            }
            bytes[targetY * width + targetX] = image.bytes[y * image.width + x]
        }
        return LumaImage(bytes, width, height)
    }
}

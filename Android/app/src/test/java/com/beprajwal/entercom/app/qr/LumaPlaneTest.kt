package com.beprajwal.entercom.app.qr

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class LumaPlaneTest {
    @Test fun cropsRowPaddingPixelStrideAndBufferPositionWithoutMutatingBuffer() {
        val buffer = ByteBuffer.wrap(byteArrayOf(99, 1, 0, 2, 0, 3, 88, 4, 0, 5, 0, 6, 88, 7, 0, 8, 0, 9))
        buffer.position(1)
        val result = LumaPlane.copy(buffer, 3, 3, 6, 2, LumaCrop(1, 1, 3, 3))
        assertArrayEquals(byteArrayOf(5, 6, 8, 9), result)
        assertEquals(1, buffer.position())
    }

    @Test fun rotationsHaveExactDimensionsAndClockwiseCoordinates() {
        val image = LumaImage(byteArrayOf(1, 2, 3, 4, 5, 6), 3, 2)
        val expected = mapOf(0 to byteArrayOf(1, 2, 3, 4, 5, 6), 90 to byteArrayOf(4, 1, 5, 2, 6, 3),
            180 to byteArrayOf(6, 5, 4, 3, 2, 1), 270 to byteArrayOf(3, 6, 2, 5, 1, 4))
        for ((degrees, pixels) in expected) {
            val rotated = LumaPlane.rotate(image, degrees)
            assertArrayEquals(pixels, rotated.bytes)
            assertEquals(if (degrees % 180 == 0) 3 else 2, rotated.width)
            assertEquals(if (degrees % 180 == 0) 2 else 3, rotated.height)
        }
    }

    @Test fun invalidBoundsStridesBuffersAndRotationsAreNotSilentlySuppressed() {
        val buffer = ByteBuffer.wrap(ByteArray(6))
        assertThrows(IllegalArgumentException::class.java) { LumaPlane.copy(buffer, 3, 2, 2, 1, LumaCrop(0, 0, 3, 2)) }
        assertThrows(IllegalArgumentException::class.java) { LumaPlane.copy(buffer, 3, 2, 3, 1, LumaCrop(-1, 0, 2, 2)) }
        assertThrows(IllegalArgumentException::class.java) { LumaPlane.copy(buffer, 3, 2, 4, 1, LumaCrop(0, 0, 3, 2)) }
        assertThrows(IllegalArgumentException::class.java) { LumaPlane.rotate(LumaImage(ByteArray(6), 3, 2), 45) }
    }
}

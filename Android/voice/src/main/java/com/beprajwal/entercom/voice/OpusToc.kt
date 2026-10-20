package com.beprajwal.entercom.voice

/** RFC 6716 §3.1. The 2.5 ms CELT duration is rounded to 3 in this integer API. */
object OpusToc {
    fun frameMillis(toc: Byte): Int {
        val config = (toc.toInt() and 0xff) ushr 3
        return when {
            config < 12 -> intArrayOf(10, 20, 40, 60)[config % 4]
            config < 16 -> if (config % 2 == 0) 10 else 20
            else -> intArrayOf(3, 5, 10, 20)[config % 4]
        }
    }

    /** Code 3 stores the frame count in a second byte; a TOC alone cannot tell. */
    fun frameCount(toc: Byte): Int = when (toc.toInt() and 3) {
        0 -> 1
        1, 2 -> 2
        else -> -1
    }

    fun isTwentyMsSingleFrame(toc: Byte): Boolean = frameMillis(toc) == 20 && frameCount(toc) == 1
}

package com.beprajwal.entercom.voice

import org.junit.Assert.*
import org.junit.Test

class OpusTocTest {
    @Test fun exhaustiveTocTable() {
        val durations = intArrayOf(10,20,40,60,10,20,40,60,10,20,40,60,10,20,10,20,
            3,5,10,20,3,5,10,20,3,5,10,20,3,5,10,20)
        val twenties = setOf(1,5,9,13,15,19,23,27,31)
        for (i in 0..255) {
            val toc = i.toByte()
            assertEquals("duration $i", durations[i / 8], OpusToc.frameMillis(toc))
            assertEquals("count $i", intArrayOf(1,2,2,-1)[i % 4], OpusToc.frameCount(toc))
            assertEquals("20ms x1 $i", i / 8 in twenties && i % 4 == 0, OpusToc.isTwentyMsSingleFrame(toc))
        }
    }
}

package com.beprajwal.entercom.voice
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
class InputRingTest {
    @Test fun defaultsMatchSwift() {
        val r=InputRing();assertEquals(4800L,r.preRollFrames);assertEquals(160000L,r.capFrames)
        assertEquals(0L,r.mark().start)
    }
    @Test fun marksClampToStartOldestAndNonnegativePreRoll() {
        assertEquals(InputRing.Mark(45200,50000),InputRing.mark(50000,0,4800))
        assertEquals(InputRing.Mark(0,1000),InputRing.mark(1000,0,4800))
        assertEquals(InputRing.Mark(297000,300000),InputRing.mark(300000,297000,4800))
        assertEquals(InputRing.Mark(1000,1000),InputRing.mark(1000,0,-1))
    }
    @Test fun clipRangesIncludePreRollInCap() {
        val m=InputRing.Mark(45200,50000)
        assertEquals(listOf(45200L until 82000L),InputRing.clipRanges(m,82000,160000,0))
        assertEquals(listOf(45200L until 205200L),InputRing.clipRanges(m,400000,160000,0))
        assertEquals(listOf(45200L until 50000L),InputRing.clipRanges(m,50000,160000,0))
        assertTrue(InputRing.clipRanges(InputRing.Mark(9,9),9,160000,0).isEmpty())
    }
    @Test fun beepSkipClampsAndKeepsOnlyRealRanges() {
        val m=InputRing.Mark(45200,50000)
        assertEquals(listOf(45200L until 50000L,55000L until 82000L),InputRing.clipRanges(m,82000,160000,5000))
        assertEquals(listOf(45200L until 50000L),InputRing.clipRanges(m,52000,160000,5000))
        assertEquals(listOf(0L until 1000L,3000L until 20000L),InputRing.clipRanges(InputRing.Mark(0,1000),20000,160000,2000))
        assertEquals(listOf(45200L until 50000L),InputRing.clipRanges(m,99000,6000,5000))
        assertEquals(listOf(45200L until 82000L),InputRing.clipRanges(m,82000,160000,-1))
    }
    @Test fun cutsSamplesAndCapsBeforeSkippingBeep() {
        val r=InputRing(1.0,0.1,0.5);r.append(FloatArray(3200){it.toFloat()});val m=r.mark()
        assertEquals(InputRing.Mark(1600,3200),m);r.append(FloatArray(3200){(it+3200).toFloat()})
        assertArrayEquals(FloatArray(4800){(it+1600).toFloat()},r.cut(m),0f)
        r.append(FloatArray(9600){(it+6400).toFloat()});assertEquals(8000,r.cut(m).size)
        val skipped=r.cut(m,1000);assertEquals(7000,skipped.size);assertEquals(3199f,skipped[1599],0f);assertEquals(4200f,skipped[1600],0f)
    }
    @Test fun overrunClampsPieceOriginAndDropsEmptyPieces() {
        val r=InputRing(1.0,0.1,10.0);r.append(FloatArray(3200));val m=r.mark();r.append(FloatArray(32000){it.toFloat()})
        val p=r.cutPieces(m);assertEquals(1,p.size);assertEquals(19200L,p.single().start)
        assertEquals(16000,p.single().samples.size);assertEquals(31999f,p.single().samples.last(),0f)
        assertEquals(35200.0/16000,r.audioNow,0.0)
        assertTrue(r.cutPieces(InputRing.Mark(0,0)).isNotEmpty())
        assertTrue(r.cutPieces(InputRing.Mark(0,0),200000).isEmpty())
    }
    @Test fun preRollStopsAtCurrentInputRunWithoutResettingClock() {
        val r=InputRing(2.0,0.3,1.0);r.append(FloatArray(10000){9f});r.noteRunStart();r.append(FloatArray(1000){1f})
        assertEquals(InputRing.Mark(10000,11000),r.mark());assertArrayEquals(FloatArray(1000){1f},r.cut(r.mark()),0f)
        r.append(FloatArray(9000){1f});assertEquals(InputRing.Mark(15200,20000),r.mark())
    }
    @Test fun piecesKeepContiguousAbsoluteFrameOrigins() {
        val r=InputRing(2.0,0.1,1.0);r.append(FloatArray(3200){it.toFloat()});val m=r.mark();r.append(FloatArray(4800){(it+3200).toFloat()})
        val p=r.cutPieces(m,1000);assertEquals(listOf(1600L,4200L),p.map{it.start});assertEquals(4200f,p[1].samples.first(),0f)
    }
    @Test fun frameMathWorksBeyondIntAndSaturatesCapAddition() {
        val base=Int.MAX_VALUE.toLong()+10000
        val m=InputRing.mark(base,base-10000,4800);assertEquals(base-4800,m.start)
        assertEquals(listOf(m.start until base+500),InputRing.clipRanges(m,base+500,160000,0))
        assertEquals(listOf(Long.MAX_VALUE-10 until Long.MAX_VALUE),InputRing.clipRanges(InputRing.Mark(Long.MAX_VALUE-10,Long.MAX_VALUE-5),Long.MAX_VALUE,160000,0))
    }
    @Test fun concurrentAppendAndCutReturnCoherentSnapshots() {
        val r=InputRing(1.0,0.1,0.5);val pool=Executors.newSingleThreadExecutor()
        try { val writer=pool.submit { repeat(100){n->r.append(FloatArray(400){(n*400+it).toFloat()})} }
            repeat(100) { r.cutPieces(InputRing.Mark(0,0)).forEach { p->p.samples.forEachIndexed { i,v->assertEquals((p.start+i).toFloat(),v,0f) } } };writer.get()
            assertEquals(40000L,r.written)
        } finally { pool.shutdownNow() }
    }
    @Test fun rejectsInvalidDurations() {
        for(value in listOf(0.0,-1.0,Double.NaN,Double.POSITIVE_INFINITY)) try {InputRing(seconds=value);fail("seconds $value")}catch(_:IllegalArgumentException){}
        try {InputRing(preRollSeconds=-1.0);fail()}catch(_:IllegalArgumentException){}
        try {InputRing(capSeconds=0.0);fail()}catch(_:IllegalArgumentException){}
    }
}

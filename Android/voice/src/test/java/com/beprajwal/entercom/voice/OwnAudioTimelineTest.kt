package com.beprajwal.entercom.voice

import org.junit.Assert.*
import org.junit.Test

class OwnAudioTimelineTest {
    private fun word(text: String,start: Double,end: Double)=TranscriptSegment.Word(text,start,end)
    private fun segment(vararg words: TranscriptSegment.Word, final: Boolean=true)=TranscriptSegment(
        words.joinToString(" "){it.text},words.firstOrNull()?.start ?: 0.0,words.lastOrNull()?.end ?: 0.0,final,words.toList())

    @Test fun wordsInsideOurAudioAreDroppedHoweverLateTheyArrive() {
        val timeline=OwnAudioTimeline(before=.25,after=.25)
        timeline.mark(true,10.0);timeline.mark(false,11.5)
        assertNull(timeline.filter(segment(word("hazard",10.4,10.9))))
        assertNull(timeline.filter(segment(word("hazard",11.6,12.0))))
        val riders=segment(word("regroup",13.0,13.5))
        assertSame(riders,timeline.filter(riders))
    }
    @Test fun defaultSlackIsLongerAfterOwnAudioThanBefore() {
        val timeline=OwnAudioTimeline();timeline.mark(true,10.0);timeline.mark(false,11.0)
        assertNotNull(timeline.filter(segment(word("hazard",9.6,9.7))))
        assertNull(timeline.filter(segment(word("hazard",9.7,9.8))))
        assertNull(timeline.filter(segment(word("hazard",11.4,11.6))))
        assertNotNull(timeline.filter(segment(word("hazard",11.6,11.9))))
        val samples=FloatArray(60){it.toFloat()}
        assertArrayEquals(samples.copyOfRange(0,17)+samples.copyOfRange(35,60),timeline.removingOwnAudio(samples,8.0,10.0),0f)
    }
    @Test fun mixedSegmentKeepsOnlyRiderWordsAndTheirActualBounds() {
        val timeline=OwnAudioTimeline(.1,.1);timeline.mark(true,5.0);timeline.mark(false,6.0)
        val mixed=segment(word("hazard",5.2,5.6),word("entercom",7.0,7.4),word("left",7.5,7.8),final=false)
        val kept=timeline.filter(mixed)!!
        assertEquals("entercom left",kept.text);assertEquals(7.0,kept.start,0.0);assertEquals(7.8,kept.end,0.0)
        assertFalse(kept.isFinal);assertEquals(mixed.words.drop(1),kept.words)
    }
    @Test fun openIntervalCoversEverythingAfterItsStartIncludingSampleTail() {
        val timeline=OwnAudioTimeline(.1,.1);timeline.mark(true,3.0)
        assertTrue(timeline.isPlaying)
        assertNull(timeline.filter(segment(word("stopping",50.0,51.0))))
        assertNotNull(timeline.filter(segment(word("stopping",1.0,2.0))))
        assertArrayEquals(FloatArray(29){it.toFloat()},timeline.removingOwnAudio(FloatArray(50){it.toFloat()},0.0,10.0),0f)
    }
    @Test fun segmentWithoutWordTimesIsJudgedWhole() {
        val timeline=OwnAudioTimeline(0.0,0.0);timeline.mark(true,2.0);timeline.mark(false,3.0)
        assertNull(timeline.filter(TranscriptSegment("hazard",2.5,2.8,false)))
        val later=TranscriptSegment("hazard",4.0,4.3,false)
        assertSame(later,timeline.filter(later))
    }
    @Test fun ownAudioIsCutOutOfWindowByAudioFramesNotCallbackTime() {
        val timeline=OwnAudioTimeline(0.0,0.0);timeline.mark(true,11.0);timeline.mark(false,12.0)
        val samples=FloatArray(40){it.toFloat()}
        assertArrayEquals(samples.copyOfRange(0,10)+samples.copyOfRange(20,40),timeline.removingOwnAudio(samples,10.0,10.0),0f)
        val open=OwnAudioTimeline(0.0,0.0);open.mark(true,13.0)
        assertArrayEquals(samples.copyOfRange(0,30),open.removingOwnAudio(samples,10.0,10.0),0f)
    }
    @Test fun newPipelineStartsFreshClockAndCanRemainPlaying() {
        val timeline=OwnAudioTimeline(0.0,0.0);timeline.mark(true,100.0)
        timeline.reset();assertFalse(timeline.isPlaying)
        assertNotNull(timeline.filter(segment(word("hazard",100.0,101.0))))
        timeline.reset(true);assertTrue(timeline.isPlaying)
        assertNull(timeline.filter(segment(word("hazard",.2,.5))))
    }
    @Test fun overlapIncludesExactBeforeAndAfterBoundaries() {
        val timeline=OwnAudioTimeline(.25,.5);timeline.mark(true,1.0);timeline.mark(false,2.0)
        assertTrue(timeline.overlaps(.75,.75));assertTrue(timeline.overlaps(2.5,2.5))
        assertFalse(timeline.overlaps(0.0,.7499));assertFalse(timeline.overlaps(2.5001,3.0))
    }
    @Test fun marksOnlyStateTransitionsAndTrimsClosedIntervalsStrictlyBeyondHorizon() {
        val timeline=OwnAudioTimeline(0.0,0.0,30.0)
        timeline.mark(true,0.0);timeline.mark(true,.5);timeline.mark(false,1.0);timeline.mark(false,2.0)
        assertEquals(listOf(OwnAudioTimeline.Interval(0.0,1.0)),timeline.intervals)
        timeline.mark(true,31.0);assertEquals(2,timeline.intervals.size)
        timeline.mark(false,32.0);assertEquals(listOf(OwnAudioTimeline.Interval(31.0,32.0)),timeline.intervals)
    }
    @Test fun overlappingExpandedIntervalsMergeWithoutDuplicatingSamples() {
        val timeline=OwnAudioTimeline(.2,.5)
        timeline.mark(true,1.0);timeline.mark(false,2.0);timeline.mark(true,2.2);timeline.mark(false,3.0)
        val samples=FloatArray(50){it.toFloat()}
        assertArrayEquals(samples.copyOfRange(0,8)+samples.copyOfRange(35,50),timeline.removingOwnAudio(samples,0.0,10.0),0f)
    }
    @Test fun cutsOutsideWindowAreClampedAndFractionalEdgesRoundOutward() {
        val timeline=OwnAudioTimeline(0.0,0.0)
        timeline.mark(true,0.0);timeline.mark(false,2.0);timeline.mark(true,10.05);timeline.mark(false,10.15)
        timeline.mark(true,11.0);timeline.mark(false,30.0)
        assertArrayEquals(floatArrayOf(2f,3f,4f,5f,6f,7f,8f,9f),timeline.removingOwnAudio(FloatArray(20){it.toFloat()},10.0,10.0),0f)
    }
    @Test fun noOpTranscriptIsOriginalAndEverySampleResultIsOwned() {
        val timeline=OwnAudioTimeline();val segment=TranscriptSegment.timed("regroup now",1.0,2.0,true)
        assertSame(segment,timeline.filter(segment))
        val samples=floatArrayOf(1f,2f);val copy=timeline.removingOwnAudio(samples,0.0,16000.0)
        assertNotSame(samples,copy);copy[0]=9f;assertEquals(1f,samples[0],0f)
        assertTrue(timeline.removingOwnAudio(floatArrayOf(),0.0,16000.0).isEmpty())
    }
    @Test fun timedSegmentsMatchSwiftEvenWordBoundariesAndEmptyInput() {
        val segment=TranscriptSegment.timed("  left  now ",1.0,3.0,false)
        assertEquals(listOf(word("left",1.0,2.0),word("now",2.0,3.0)),segment.words)
        assertEquals("  left  now ",segment.text);assertFalse(segment.isFinal)
        assertTrue(TranscriptSegment.timed("",0.0,1.0,true).words.isEmpty())
    }
}

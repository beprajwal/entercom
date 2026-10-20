package com.beprajwal.entercom.listen
import com.beprajwal.entercom.voice.TranscriptSegment
import com.beprajwal.entercom.voice.OwnAudioTimeline
import com.google.gson.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ListenFixturesTest {
    private fun JsonObject.string(key:String)=get(key).asString
    private fun JsonObject.number(key:String)=get(key).asDouble
    private fun JsonObject.optional(key:String)=get(key).takeUnless { it==null || it.isJsonNull }?.asDouble
    private fun JsonObject.strings(key:String)=getAsJsonArray(key).map{it.asString}
    private fun JsonObject.segment():TranscriptSegment=TranscriptSegment(string("text"),number("start"),number("end"),get("final").asBoolean,
        getAsJsonArray("words").map{val w=it.asJsonObject;TranscriptSegment.Word(w.string("text"),w.number("start"),w.number("end"))})
    private fun outcome(e:JsonElement):Outcome?=if(e.isJsonNull)null else e.asJsonObject.let {
        when(it.string("kind")){"preset"->Outcome.Preset(it.string("label"));"speech"->Outcome.Speech;"silence"->Outcome.Silence;else->error(it)}
    }
    private fun compareOptional(message:String,expected:Double?,actual:Double?){
        if(expected==null)assertNull(message,actual) else {assertNotNull(message,actual);assertEquals(message,expected,actual!!,1e-6)}
    }
    @Test fun swiftVectorsExerciseProductionLogic() {
        val doc=JsonParser.parseString(File(System.getProperty("entercom.fixtures"),"listen.json").readText()).asJsonObject
        assertEquals("swift",doc.string("generatedBy"))
        val cases=doc.getAsJsonArray("cases")
        assertTrue(cases.size()>100)
        cases.forEach { vector ->
            val c=vector.asJsonObject;val id=c.string("kind")+"/"+c.string("id")
            when(c.string("kind")){
                "matcher"->{val m=KeyMatcher(c.strings("labels"));val text=c.string("text");val e=c.getAsJsonObject("expect")
                    assertEquals(id,e.strings("labels"),m.labels)
                    assertEquals(id,e.string("normalized"),KeyMatcher.normalize(text))
                    assertEquals(id,e.string("skeleton"),KeyMatcher.skeleton(text))
                    listOf("loose" to m.match(text),"command" to m.matchCommand(text),"exact" to m.exactUtterance(text)).forEach{(key,value)->
                        assertEquals(id+key,e.get(key).takeUnless{it.isJsonNull}?.asString,value)}
                }
                "similarity"->assertEquals(id,c.number("expect"),KeyMatcher.similarity(c.string("a"),c.string("b")),1e-6)
                "window"->{val b=c.getAsJsonObject("boundary");val t=c.getAsJsonObject("timing")
                    val w=CommandWindow(KeyMatcher(c.strings("labels")),Boundary(b.number("audioStart"),b.optional("wakeSegmentStart"),b.get("wordsThroughWake").asInt),c.number("openedAt"),
                        Timing(t.number("endOfSpeech"),t.number("noSpeechTimeout"),t.number("recognizerGrace"),t.number("hardCap"),t.number("boundarySlack"),t.get("maxExtraWords").asInt))
                    c.getAsJsonArray("events").forEach{item->val event=item.asJsonObject;val e=event.getAsJsonObject("expect")
                        val actual=if(event.string("op")=="tick")w.tick(event.number("now")) else w.ingest(event.getAsJsonObject("segment").segment(),event.number("now"))
                        assertEquals(id,outcome(e.get("produced")),actual);assertEquals(id,outcome(e.get("outcome")),w.outcome)
                        assertEquals(id,e.string("heard"),w.heard)
                        compareOptional(id+"deadline",e.optional("deadline"),w.nextDeadline)
                        compareOptional(id+"lastNew",e.optional("lastNew"),w.lastNewWordsAt)
                        compareOptional(id+"lastWordEnd",e.optional("lastWordEnd"),w.lastWordEnd)
                    }
                }
                "wake"->{var now=0.0;val d=WakeWordDetector(c.strings("variants"),now={now})
                    c.getAsJsonArray("events").forEach{item->val step=item.asJsonObject;now=step.number("now")
                        val hit=d.ingest(step.getAsJsonObject("segment").segment());val e=step.get("expect")
                        if(e.isJsonNull)assertNull(id,hit) else {val x=e.asJsonObject;assertNotNull(id,hit)
                            assertEquals(id,x.string("variant"),hit!!.variant);assertEquals(id,x.string("after"),hit.after)
                            assertEquals(id,x.get("wordsThroughWake").asInt,hit.wordsThroughWake)
                            assertEquals(id,x.number("wordEnd"),hit.wordEnd,1e-6);assertEquals(id,x.number("segmentStart"),hit.segmentStart,1e-6)
                        }
                    }
                }
                "clipRange"->{val range=CommandListener.clipRange(c.number("boundary"),c.optional("lastWordEnd"),c.number("audioNow"));val e=c.getAsJsonObject("expect")
                    assertEquals(id,e.number("from"),range.first,1e-6);assertEquals(id,e.number("to"),range.second,1e-6)}
                "echo"->{val t=OwnAudioTimeline(c.number("before"),c.number("after"))
                    c.getAsJsonArray("marks").forEach{val mark=it.asJsonObject;t.mark(mark.get("playing").asBoolean,mark.number("at"))}
                    if(c.get("reset").asBoolean)t.reset()
                    c.getAsJsonArray("segments").forEach{val step=it.asJsonObject
                        assertEquals(id,step.get("expect").takeUnless{it.isJsonNull}?.asJsonObject?.segment(),t.filter(step.getAsJsonObject("input").segment()))}
                    val samples=c.getAsJsonArray("samples").map{it.asFloat}.toFloatArray()
                    assertArrayEquals(id,c.getAsJsonArray("expectSamples").map{it.asFloat}.toFloatArray(),t.removingOwnAudio(samples,c.number("from"),c.number("sampleRate")),0f)
                }
                else->error(id)
            }
        }
    }
}

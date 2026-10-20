package com.beprajwal.entercom.listen
import org.junit.Assert.*
import org.junit.Test

private class Backend:RecognitionBackend {
    lateinit var events:(ProviderEvent)->Unit
    var stops=0;var destroys=0
    override fun start(language:String,labels:List<String>,source:AudioSource,events:(ProviderEvent)->Unit){this.events=events}
    override fun cancel(){stops++}
    override fun close(){destroys++}
}
class LocalRecognitionControllerTest {
    @Test fun ordinaryFinalEndsOnceWhileSegmentFinalKeepsSession() {
        val backend=Backend();val events=mutableListOf<RecognitionEvent>()
        val c=LocalRecognitionController({true},{backend},{it()})
        c.start(7,"en-US",emptyList(),FakeSource()){events+=it}
        backend.events(ProviderEvent.Text("hazard",true,false))
        assertEquals(1,events.size)
        backend.events(ProviderEvent.Text("left",true,true))
        backend.events(ProviderEvent.Ended);backend.events(ProviderEvent.Failed(FailureKind.Audio))
        assertEquals(3,events.size);assertTrue(events.last() is RecognitionEvent.Ended)
        assertEquals(1,backend.destroys)
    }
    @Test fun oldResultAndCancelDuringFinalCannotRestartOrDeliverTwice() {
        val backends=mutableListOf<Backend>();val events=mutableListOf<RecognitionEvent>()
        val c=LocalRecognitionController({true},{Backend().also{backends+=it}},{it()})
        c.start(1,"en-US",emptyList(),FakeSource()){events+=it}
        val old=backends.single()
        c.start(2,"en-US",emptyList(),FakeSource()){events+=it;c.cancel()}
        old.events(ProviderEvent.Text("old",true,true))
        backends.last().events(ProviderEvent.Text("hazard",true,true))
        assertEquals(1,events.size);assertEquals(2,(events.single() as RecognitionEvent.Text).session)
    }
    @Test fun missingLocalEngineNeverCreatesBackendAndClosesSource() {
        var created=false;val source=FakeSource();val events=mutableListOf<RecognitionEvent>()
        LocalRecognitionController({false},{created=true;Backend()},{it()})
            .start(1,"en-US",emptyList(),source){events+=it}
        assertFalse(created);assertTrue(source.closed)
        assertEquals(FailureKind.LanguageUnsupported,(events.single() as RecognitionEvent.Failed).kind)
    }
}

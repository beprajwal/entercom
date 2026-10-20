package com.beprajwal.entercom.listen
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*

private class ModelBackend:SpeechModelBackend {
    lateinit var evidence:(ModelEvidence)->Unit
    lateinit var failure:(String)->Unit
    lateinit var download:(ModelDownloadEvent)->Unit
    var checks=0;var downloads=0
    override fun check(language:String,onEvidence:(ModelEvidence)->Unit,onFailure:(String)->Unit){checks++;evidence=onEvidence;failure=onFailure}
    override fun download(language:String,onEvent:(ModelDownloadEvent)->Unit){downloads++;download=onEvent}
    override fun close(){}
}
@OptIn(ExperimentalCoroutinesApi::class)
class SpeechModelControllerTest {
    @Test fun synchronousCloseOnStatePublicationCannotStartBackendOperation()=runTest {
        for(download in listOf(false,true)){
            val b=ModelBackend();val c=SpeechModelController("en-US",b)
            if(!download){c.download();b.download(ModelDownloadEvent.Failed("prior"))}
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                c.state.collect { state ->
                    if((download&&state==SpeechModelState.DownloadRequested)||(!download&&state==SpeechModelState.Checking))c.close()
                }
            }
            val beforeChecks=b.checks;val beforeDownloads=b.downloads
            if(download)c.download() else c.refresh()
            assertEquals(beforeChecks,b.checks);assertEquals(beforeDownloads,b.downloads)
        }
    }
    @Test fun terminalFailureAndInvalidProgressRetireLaterCallbacks() {
        for(event in listOf(ModelDownloadEvent.Failed("NETWORK ERROR"),ModelDownloadEvent.Progress(101))){
            val b=ModelBackend();val c=SpeechModelController("en-US",b)
            c.download();val old=b.download;old(event);val failed=c.state.value
            old(ModelDownloadEvent.Progress(50));old(ModelDownloadEvent.Success)
            assertEquals(failed,c.state.value);assertTrue(failed is SpeechModelState.Failed);assertEquals(0,b.checks)
        }
    }

    @Test fun inFlightSupportQueryIsDistinctFromCompletedUnknownSupport() {
        val b=ModelBackend();val c=SpeechModelController("en-US",b)
        c.refresh();assertEquals(SpeechModelState.Checking,c.state.value)
        b.evidence(ModelEvidence(true,false,emptySet(),emptySet(),emptySet()))
        assertEquals(SpeechModelState.Unknown,c.state.value)
    }
    @Test fun downloadRequestedProgressSuccessRechecksRealLocalEvidence() {
        val b=ModelBackend();val c=SpeechModelController("en-US",b)
        c.refresh();assertEquals(SpeechModelState.Checking,c.state.value)
        b.evidence(ModelEvidence(true,true,emptySet(),emptySet(),setOf("en-US")))
        assertEquals(SpeechModelState.AvailableToDownload,c.state.value)
        c.download();c.download();assertEquals(1,b.downloads)
        b.download(ModelDownloadEvent.Progress(32));assertEquals(SpeechModelState.Downloading(32),c.state.value)
        b.download(ModelDownloadEvent.Success);assertEquals(2,b.checks)
        b.evidence(ModelEvidence(true,true,setOf("en-US"),emptySet(),emptySet()))
        assertEquals(SpeechModelState.Installed,c.state.value)
    }
    @Test fun scheduledApi33RequestNeverPretendsInstalledAndDisposalIgnoresCallbacks() {
        val b=ModelBackend();val c=SpeechModelController("en-US",b)
        c.download();val old=b.download
        old(ModelDownloadEvent.Scheduled)
        assertEquals(SpeechModelState.DownloadRequested,c.state.value)
        c.close();old(ModelDownloadEvent.Progress(99));old(ModelDownloadEvent.Success)
        assertEquals(SpeechModelState.DownloadRequested,c.state.value)
    }
    @Test fun failedDownloadRetainsReasonAndDoesNotMarkLanguageReady() {
        val b=ModelBackend();val c=SpeechModelController("en-US",b)
        c.download();b.download(ModelDownloadEvent.Failed("NETWORK ERROR"))
        assertEquals(SpeechModelState.Failed("NETWORK ERROR"),c.state.value)
        c.refresh();b.evidence(ModelEvidence(true,false,emptySet(),emptySet(),emptySet()))
        assertEquals(SpeechModelState.Unknown,c.state.value)
    }
}

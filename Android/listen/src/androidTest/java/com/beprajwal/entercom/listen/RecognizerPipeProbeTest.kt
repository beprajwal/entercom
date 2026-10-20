package com.beprajwal.entercom.listen
import android.Manifest
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.beprajwal.entercom.listen.android.*
import com.beprajwal.entercom.voice.*
import com.beprajwal.entercom.voice.android.AndroidStandbyInput
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit physical experiment. No recording asset or operator attestation means NOT MEASURED. */
@RunWith(AndroidJUnit4::class)
class RecognizerPipeProbeTest {
    @get:Rule val permission=GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)
    @Test fun discriminateRecordedPipePhraseFromLiveMicrophone() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val args=InstrumentationRegistry.getArguments()
        val mode=args.getString("probeMode")
        assumeTrue("NOT MEASURED — pass probeMode=pipe or live",mode=="pipe"||mode=="live")
        if(mode=="live")assumeTrue("NOT MEASURED — live phrase needs operatorAttested=true",args.getString("operatorAttested")=="true")
        val assets=instrumentation.context.assets
        val bytes=runCatching{assets.open("pipe-probe.pcm").use{it.readBytes()}}.getOrNull()
        val metadata=runCatching{JSONObject(assets.open("pipe-probe.json").bufferedReader().use{it.readText()})}.getOrNull()
        assumeTrue("NOT MEASURED — genuine recorded pipe-probe.pcm/json absent",bytes!=null&&metadata!=null)
        val pcm=requireNotNull(bytes);val meta=requireNotNull(metadata)
        assertEquals(16000,meta.getInt("sampleRate"));assertEquals(1,meta.getInt("channels"));assertEquals("PCM16LE",meta.getString("encoding"))
        assertEquals(pcm.size/2,meta.getInt("frames"))
        assertEquals(meta.getString("sha256"),MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it.toInt() and 255)})
        val local=CountDownLatch(1);var installed=false
        val model=AndroidSpeechModel(context)
        instrumentation.runOnMainSync { model.check("en-US",{installed=modelState(it,"en-US")==SpeechModelState.Installed;local.countDown()},{local.countDown()}) }
        val checked=local.await(5,TimeUnit.SECONDS)
        instrumentation.runOnMainSync { model.close() }
        assumeTrue("NOT MEASURED — support callback unavailable",checked)
        assumeTrue("NOT MEASURED — local en-US model not installed",installed)
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val mic=StandbyMic(AndroidStandbyInput(),scope=scope)
        val live=CountDownLatch(1);var lease:AutoCloseable?=null
        val done=CountDownLatch(1)
        var termination=ProbeTermination.Failed
        val transcripts=Collections.synchronizedList(mutableListOf<String>())
        val recognizer=AndroidRecognizer(context);val pipe=AudioPipe()
        try {
            instrumentation.runOnMainSync {
                mic.observeStatus{if(it.availability==InputAvailability.Active)live.countDown()}
                lease=mic.acquireListenCapture()
            }
            assumeTrue("NOT MEASURED — app capture not eligible/live",live.await(5,TimeUnit.SECONDS))
            instrumentation.runOnMainSync { recognizer.start(1,"en-US",listOf("HAZARD","REGROUP"),pipe){event->
                when(event){is RecognitionEvent.Text->transcripts+=event.text
                    is RecognitionEvent.Ended->{termination=ProbeTermination.Ended;done.countDown()}
                    is RecognitionEvent.Failed->{termination=when(event.kind){FailureKind.NoMatch->ProbeTermination.NoMatch;FailureKind.SpeechTimeout->ProbeTermination.SpeechTimeout;else->ProbeTermination.Failed};done.countDown()}
                    else->Unit}
            } }
            val supplied=if(mode=="pipe")pcm else ByteArray(pcm.size)
            val writer=scope.launch(Dispatchers.IO) {
                try { for(offset in supplied.indices step 640){
                    pipe.write(supplied.copyOfRange(offset,minOf(offset+640,supplied.size)));delay(20)
                } } finally {pipe.finishInput()}
            }
            assertTrue("Provider did not terminate after pipe EOF",done.await(45,TimeUnit.SECONDS))
            runBlocking {writer.cancelAndJoin()}
            assertTrue("Shared app input stopped",mic.ring.written>0)
            val heard=transcripts.toList()
            val verdict=if(mode=="pipe")ProbeDiscrimination.recordedPipe(heard,meta.getString("phrase"),termination)
                else ProbeDiscrimination.silentPipe(heard,termination)
            assertTrue(verdict.reason,verdict.passed)
            Log.i("EntercomWakeProbe","SOURCE PROBE PASS mode=$mode device=${android.os.Build.MODEL} sdk=${android.os.Build.VERSION.SDK_INT} frames=${mic.ring.written}; field metrics NOT MEASURED")
        } finally {
            pipe.close()
            instrumentation.runOnMainSync {recognizer.close();lease?.close();mic.close();model.close()}
            scope.cancel()
        }
    }
}

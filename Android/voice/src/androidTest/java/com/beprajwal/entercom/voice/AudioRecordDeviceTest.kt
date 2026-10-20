package com.beprajwal.entercom.voice

import android.Manifest
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.beprajwal.entercom.voice.android.AndroidCaptureFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Compiling these tests is not evidence of actual microphone/privacy/call behavior. */
@RunWith(AndroidJUnit4::class)
class AudioRecordDeviceTest {
    @get:Rule val microphone:GrantPermissionRule=GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)
    @Test fun supportedRatesCaptureFiniteNormalizedAudioAndRelease() {
        var supported=0
        for(rate in listOf(16000,48000)) {
            val factory=AndroidCaptureFactory(Executor{it.run()})
            val device=try{factory.open(rate,rate/10*2)}catch(error:CaptureUnsupportedException){Log.i("EntercomCapture","$rate unsupported: ${error.message}");continue}
            supported++
            assertEquals(rate,device.sampleRate)
            assertEquals(InputAvailability.Starting,device.snapshot().availability)
            val ring=InputRing();val captured=CountDownLatch(1);val released=CountDownLatch(1)
            val lane=Executors.newSingleThreadExecutor{Thread(it,"test.capture")}
            val wrapped=object:CaptureDevice by device {
                override fun read(dst:ShortArray):Int {
                    if(ring.written>=1600)captured.countDown()
                    return device.read(dst)
                }
                override fun close(){try{device.close()}finally{released.countDown()}}
            }
            val worker=AudioRecordWorker(CaptureFactory{_,_->wrapped},lane)
            try {
                worker.start(ring,rate.toLong()){Log.i("EntercomCapture","rate=$rate status=$it")}
                assertTrue("No 100 ms usable capture at $rate",captured.await(5,TimeUnit.SECONDS))
                worker.stop()
                assertTrue("Capture did not release",released.await(2,TimeUnit.SECONDS))
                val samples=ring.slice(0,ring.written)
                assertTrue(samples.size>=1600)
                assertTrue(samples.all{it.isFinite()&&it>=-1.5f&&it<=1.5f})
                Log.i("EntercomCapture","rate=$rate accepted16kFrames=${samples.size}")
            }finally{worker.close();lane.shutdown()}
        }
        assertTrue("Neither capture rate is supported",supported>0)
    }
}

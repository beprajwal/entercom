package com.beprajwal.entercom.listen
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.beprajwal.entercom.listen.android.AudioPipe
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.runBlocking
@RunWith(AndroidJUnit4::class)
class RecognizerLifecycleDeviceTest {
    @Test fun gracefulEofRetainsReadEndpointUntilProviderCleanup() = runBlocking {
        val pipe=AudioPipe()
        val read=pipe.read.fileDescriptor
        try {
            pipe.write(ByteArray(640));pipe.finishInput();pipe.finishInput()
            assertTrue(read.valid())
            try { pipe.write(ByteArray(2));fail("write after EOF accepted") } catch (_: IllegalStateException) { }
        } finally {pipe.close()}
        assertFalse(read.valid())
    }
    @Test fun fiftyPipeLifecyclesCloseBothLocalDescriptors() {
        repeat(50){
            val pipe=AudioPipe();val read=pipe.read.fileDescriptor
            assertTrue(read.valid());pipe.close();pipe.close();assertFalse(read.valid())
        }
    }
}

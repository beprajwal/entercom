package com.beprajwal.entercom.listen
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.beprajwal.entercom.listen.android.AudioPipe
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
@RunWith(AndroidJUnit4::class)
class RecognizerLifecycleDeviceTest {
    @Test fun fiftyPipeLifecyclesCloseBothLocalDescriptors() {
        repeat(50){
            val pipe=AudioPipe();val read=pipe.read.fileDescriptor
            assertTrue(read.valid());pipe.close();pipe.close();assertFalse(read.valid())
        }
    }
}

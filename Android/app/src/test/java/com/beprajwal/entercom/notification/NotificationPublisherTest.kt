package com.beprajwal.entercom.notification
import com.beprajwal.entercom.locked.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationPublisherTest {
    private fun ref(n:Long)=SessionRef(SessionKey("random-$n"),n)
    @Test fun burstKeepsOnlyTrailingLatestAtHalfSecondAndPassiveRevisionDoesNotRepeat()=runTest {
        val posted=mutableListOf<Int>();val p=NotificationPublisher<Int>(backgroundScope,{testScheduler.currentTime},posted::add)
        p.start(ref(1),0)
        repeat(20){advanceTimeBy(1);p.update(ref(1),(it+1).toLong(),it+1)}
        runCurrent();assertEquals(listOf(0),posted)
        advanceTimeBy(480);runCurrent();assertEquals(listOf(0,20),posted)
        p.update(ref(1),20,99);advanceTimeBy(1000);runCurrent();assertEquals(listOf(0,20),posted)
        p.close()
    }
    @Test fun replacementPostsPromptlyAndRetiresOldPendingAndOldSession()=runTest {
        val posted=mutableListOf<String>();val p=NotificationPublisher<String>(backgroundScope,{testScheduler.currentTime},posted::add)
        p.start(ref(1),"A");p.update(ref(1),1,"old pending")
        p.start(ref(2),"B");p.update(ref(1),2,"stale");advanceTimeBy(500);runCurrent()
        assertEquals(listOf("A","B"),posted);p.close()
    }
    @Test fun trueEventRepostsEqualContentAfterDismissButStopCancelsPending()=runTest {
        val posted=mutableListOf<Int>();val p=NotificationPublisher<Int>(backgroundScope,{testScheduler.currentTime},posted::add)
        p.start(ref(1),7);advanceTimeBy(500);p.update(ref(1),1,7);runCurrent()
        assertEquals(listOf(7,7),posted)
        p.update(ref(1),2,8);p.stop();advanceTimeBy(500);runCurrent();assertEquals(listOf(7,7),posted)
        p.close();p.start(ref(2),9);assertEquals(listOf(7,7),posted)
    }
}

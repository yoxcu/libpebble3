package io.rebble.libpebblecommon.connection

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class WatchLinkActivityTest {
    @Test
    fun busyFollowsSources() {
        val a = WatchLinkActivity()
        assertFalse(a.busy.value)
        a.report("ppog:w", 2)
        a.report("blobdb:w", 1)
        assertTrue(a.busy.value)
        assertEquals("ppog:w=2, blobdb:w=1", a.summary())
        a.report("ppog:w", 0)
        assertTrue(a.busy.value)
        a.report("blobdb:w", 0)
        assertFalse(a.busy.value)
        assertEquals("none", a.summary())
    }

    @Test
    fun concurrentReportsNeverLeaveStaleBusy() {
        val a = WatchLinkActivity()
        repeat(200) { round ->
            val start = CountDownLatch(1)
            val threads = (0 until 4).map { t ->
                thread {
                    start.await()
                    repeat(50) { i -> a.report("s$t", if (i % 2 == 0) 1 else 0) }
                    a.report("s$t", 0)
                }
            }
            start.countDown()
            threads.forEach { it.join() }
            assertFalse("round $round: ${a.summary()}", a.busy.value)
        }
    }

    @Test
    fun backlogIsNotBusy() {
        val a = WatchLinkActivity()
        assertNull(a.backlogSummary())
        a.reportBacklog("blobdb:w", 3)
        assertFalse(a.busy.value)
        assertEquals("blobdb:w=3", a.backlogSummary())
        a.reportBacklog("blobdb:w", 0)
        assertNull(a.backlogSummary())
    }

    @Test
    fun staleHintStopsHoldingBackTheSync() = runBlocking<Unit> {
        val activity = WatchLinkActivity()
        activity.setHostSuspending(true)
        assertTrue(activity.deferringWork)
        withTimeout(5.seconds) { activity.awaitHostAwake(maxAwake = 200.milliseconds) }
        assertFalse("ignored once outlived", activity.deferringWork)
        withTimeout(1.seconds) { activity.awaitHostAwake(maxAwake = 1.hours) } // no second wait
        activity.setHostSuspending(true) // the next suspend counts again
        assertTrue(activity.deferringWork)
        activity.setHostSuspending(false)
        assertFalse(activity.deferringWork)
    }
}

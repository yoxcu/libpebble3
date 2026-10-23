package io.rebble.libpebblecommon.connection.bt.classic.transport

import io.rebble.libpebblecommon.connection.ConnectionFailureReason
import io.rebble.libpebblecommon.connection.PebbleBtClassicIdentifier
import io.rebble.libpebblecommon.connection.PebbleConnectionResult
import io.rebble.libpebblecommon.connection.PebbleProtocolStreams
import io.rebble.libpebblecommon.connection.bt.classic.pebble.ClassicConnectionResult
import io.rebble.libpebblecommon.connection.bt.classic.pebble.PebbleBtClassic
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BluezBtClassicConnectorTest {
    private class FakeLink : RfcommLink {
        @Volatile var closed = false
        override fun read(buf: ByteArray): Int = 0
        override fun write(bytes: ByteArray) {}
        override fun close() { closed = true }
    }

    /** A connector whose single page blocks until [pageEnds], then runs [pageResult]. */
    private class Harness(pageResult: () -> RfcommLink) {
        val paging = CountDownLatch(1)
        val pageEnds = CountDownLatch(1)
        val scope = ConnectionCoroutineScope(SupervisorJob() + Dispatchers.Default)
        val connector = BluezBtClassicConnector(
            PebbleBtClassicIdentifier("00:11:22:33:44:55"),
            PebbleProtocolStreams(),
            scope,
            resolveSppChannel = { null },
            dialRfcomm = { _, _ ->
                paging.countDown()
                pageEnds.await()
                pageResult()
            },
        )

        /** Runs connect() in the connection scope, as WatchManager does, through [block]. */
        fun <T> start(block: suspend () -> T): CompletableDeferred<Result<T>> {
            val outcome = CompletableDeferred<Result<T>>()
            scope.launch {
                try {
                    outcome.complete(Result.success(block()))
                } catch (e: Throwable) {
                    outcome.complete(Result.failure(e))
                    throw e
                }
            }
            return outcome
        }

        suspend fun awaitPaging() = withContext(Dispatchers.IO) { assertTrue(paging.await(5, TimeUnit.SECONDS)) }
    }

    /**
     * Another watch takes the goal while the RFCOMM page is still blocking: the connection scope is
     * cancelled, then the page fails. The attempt must end as a cancellation, not as a Failure that
     * PebbleConnector logs as ClassicConnectionFailed and turns into a late Failed state.
     */
    @Test
    fun cancelledPageEndsSilently() = runBlocking {
        val h = Harness { throw IOException("RFCOMM connect failed (errno 112)") }
        val outcome = h.start { h.connector.connect() }
        h.awaitPaging()
        h.scope.cancel()
        h.pageEnds.countDown()

        val result = withTimeout(5_000) { outcome.await() }
        assertTrue("connect() returned $result", result.exceptionOrNull() is CancellationException)
        assertFalse(h.connector.disconnected.isCompleted)
    }

    /** The page links just as the scope is cancelled: the link is closed, not leaked without a reader. */
    @Test
    fun pageLinkedAfterCancelIsClosed() = runBlocking {
        val link = FakeLink()
        val h = Harness { link }
        val outcome = h.start { h.connector.connect() }
        h.awaitPaging()
        h.scope.cancel()
        h.pageEnds.countDown()

        val result = withTimeout(5_000) { outcome.await() }
        assertTrue("connect() returned $result", result.exceptionOrNull() is CancellationException)
        assertTrue("the linked socket must be closed", link.closed)
    }

    /**
     * disconnect() during the page, which then fails fast before WatchManager's cleanup cancels the
     * scope: a requested disconnect, NotAnError_DisconnectRequested, not ClassicConnectionFailed.
     */
    @Test
    fun disconnectDuringFailingPageIsNotAnError() = runBlocking {
        val h = Harness { throw IOException("RFCOMM connect failed (errno 111)") }
        val transport = PebbleBtClassic(h.connector)
        val outcome = h.start { transport.connect(null, null) }
        h.awaitPaging()
        transport.disconnect()
        h.pageEnds.countDown()

        val result = withTimeout(5_000) { outcome.await() }.getOrThrow()
        assertEquals(PebbleConnectionResult.Failed(ConnectionFailureReason.NotAnError_DisconnectRequested), result)
        assertEquals(ConnectionFailureReason.ClassicDisconnected, h.connector.disconnected.await())
        h.scope.cancel()
    }

    /** disconnect() during a page that then links: the link is closed and the attempt ends as Disconnected. */
    @Test
    fun disconnectDuringLinkingPageClosesTheLink() = runBlocking {
        val link = FakeLink()
        val h = Harness { link }
        val outcome = h.start { h.connector.connect() }
        h.awaitPaging()
        h.connector.disconnect()
        h.pageEnds.countDown()

        val result = withTimeout(5_000) { outcome.await() }.getOrThrow()
        assertEquals(ClassicConnectionResult.Disconnected, result)
        assertTrue("the linked socket must be closed", link.closed)
        h.scope.cancel()
    }
}

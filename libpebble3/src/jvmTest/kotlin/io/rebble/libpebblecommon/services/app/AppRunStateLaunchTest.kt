package io.rebble.libpebblecommon.services.app

import TestPebbleProtocolHandler
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.packets.AppRunStateMessage
import io.rebble.libpebblecommon.protocolhelpers.PebblePacket
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/**
 * stoandl: launchApp waits for the watch's AppRunStateStart at most [LAUNCH_ACK_TIMEOUT]. Some relaunches
 * (a system face on an aplite) are never acked; the wait used to have no limit and hung its caller for good.
 */
internal class AppRunStateLaunchTest {
    private val face = Uuid.parse("00000000-0000-0000-0000-00000000f001")
    private val other = Uuid.parse("00000000-0000-0000-0000-00000000a001")

    private class Fixture(val handler: TestPebbleProtocolHandler, val service: AppRunStateService, val sent: List<PebblePacket>)

    private fun TestScope.fixture(): Fixture {
        val sent = mutableListOf<PebblePacket>()
        val handler = TestPebbleProtocolHandler { sent += it }
        val service = AppRunStateService(handler, ConnectionCoroutineScope(backgroundScope.coroutineContext))
        service.init()
        runCurrent()
        return Fixture(handler, service, sent)
    }

    @Test
    fun `a launch returns once the watch acks it`() = runTest {
        val f = fixture()
        val launch = async { f.service.launchApp(face) }
        runCurrent()
        val start = assertIs<AppRunStateMessage.AppRunStateStart>(f.sent.single())
        assertEquals(face, start.uuid.get())
        assertFalse(launch.isCompleted)

        advanceTimeBy(2_000.milliseconds)
        f.handler.receivePacket(AppRunStateMessage.AppRunStateStart(face))
        runCurrent()
        assertTrue(launch.isCompleted)
        assertEquals(2_000L, testScheduler.currentTime)
        assertEquals(face, f.service.runningApp.value)
    }

    @Test
    fun `a launch the watch never acks returns after the timeout, without an exception`() = runTest {
        val f = fixture()
        val launch = async { f.service.launchApp(face) }
        advanceTimeBy(LAUNCH_ACK_TIMEOUT - 1.milliseconds)
        assertFalse(launch.isCompleted)
        advanceTimeBy(2.milliseconds)
        assertTrue(launch.isCompleted)
        launch.await()
        assertNull(f.service.runningApp.value)
    }

    @Test
    fun `another app's start is not the ack`() = runTest {
        val f = fixture()
        val launch = async { f.service.launchApp(face) }
        runCurrent()
        f.handler.receivePacket(AppRunStateMessage.AppRunStateStart(other))
        runCurrent()
        assertFalse(launch.isCompleted)
        assertEquals(other, f.service.runningApp.value)

        advanceTimeBy(LAUNCH_ACK_TIMEOUT + 1.milliseconds)
        assertTrue(launch.isCompleted)
        launch.await()
        assertEquals(other, f.service.runningApp.value)
    }
}

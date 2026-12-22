package io.rebble.libpebblecommon.connection.endpointmanager.phonecontrol

import TestPebbleProtocolHandler
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleConfigFlow
import io.rebble.libpebblecommon.calls.Call
import io.rebble.libpebblecommon.calls.SystemCallFilter
import io.rebble.libpebblecommon.connection.FakeLibPebble
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.packets.PhoneControl
import io.rebble.libpebblecommon.packets.phoneControlPacketsRegister
import io.rebble.libpebblecommon.protocolhelpers.PebblePacket
import io.rebble.libpebblecommon.services.PhoneControlService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** stoandl: one call following another on the watch, which shows one at a time and ignores an incoming call until
 *  the last one's End. */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneControlManagerJvmTest {
    private val libPebble = FakeLibPebble()
    private val sent = mutableListOf<Pair<PhoneControl.Message, UInt>>()
    private val link = TestPebbleProtocolHandler { packet ->
        packet as PhoneControl
        sent += PhoneControl.Message.entries.first { it.value == packet.command.get() } to packet.cookie.get()
    }

    private fun ringing(cookie: UInt, onAnswer: () -> Unit = {}, onEnd: () -> Unit = {}) =
        Call.RingingCall("A", "1", cookie, { onEnd() }, { onAnswer() })
    private fun active(cookie: UInt) = Call.ActiveCall("A", "1", cookie, {})

    private val config = LibPebbleConfig().let { it.copy(notificationConfig = it.notificationConfig.copy(respectDoNotDisturb = true)) }
    private val screen = WatchCallScreen()
    private var allowed = true
    private lateinit var connection: ConnectionCoroutineScope

    private fun TestScope.start() {
        connection = ConnectionCoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        PhoneControlManager(
            watchScope = connection,
            libPebble = libPebble,
            phoneControlService = PhoneControlService(link),
            watchPrefs = libPebble,
            libPebbleConfigFlow = LibPebbleConfigFlow(MutableStateFlow(config)),
            systemCallFilter = object : SystemCallFilter {
                override suspend fun allowsCall(number: String) = allowed
            },
            callScreen = screen,
        ).init(emptySet())
        runCurrent()
    }

    @Test
    fun aCallThatFollowsAnotherEndsItOnTheWatchFirst() = runTest {
        start()
        libPebble.currentCall.value = ringing(1u)
        runCurrent()
        // The collector never sees the null.
        libPebble.currentCall.value = null
        libPebble.currentCall.value = ringing(2u)
        runCurrent()
        libPebble.currentCall.value = null
        runCurrent()
        assertEquals(
            listOf(
                PhoneControl.Message.IncomingCall to 1u, PhoneControl.Message.End to 1u,
                PhoneControl.Message.IncomingCall to 2u, PhoneControl.Message.End to 2u,
            ),
            sent,
        )
    }

    @Test
    fun oneCallsStatesDontEndIt() = runTest {
        start()
        libPebble.currentCall.value = ringing(1u)
        runCurrent()
        libPebble.currentCall.value = active(1u)
        runCurrent()
        assertEquals(listOf(PhoneControl.Message.IncomingCall to 1u, PhoneControl.Message.Start to 1u), sent)
    }

    @Test
    fun aWristHangupClearsOnlyTheCallItEnded() = runTest {
        start()
        val next = ringing(2u)
        libPebble.currentCall.value = ringing(1u) { libPebble.currentCall.value = next }
        runCurrent()
        link.receivePacket(PhoneControl.Hangup(1u))
        runCurrent()
        assertSame(next, libPebble.currentCall.value)
        assertEquals(
            listOf(PhoneControl.Message.IncomingCall to 1u, PhoneControl.Message.End to 1u, PhoneControl.Message.IncomingCall to 2u),
            sent,
        )
        // With no next call, it is cleared as before.
        link.receivePacket(PhoneControl.Hangup(2u))
        runCurrent()
        assertNull(libPebble.currentCall.value)
        assertEquals(PhoneControl.Message.End to 2u, sent.last())
    }

    /** The press and the call's end cross on the air: the next call, never shown yet, must not get it. */
    @Test
    fun aButtonForACallThatIsOverDoesNothingToTheNextOne() = runTest {
        start()
        var pressed = 0
        libPebble.currentCall.value = ringing(1u)
        runCurrent()
        val next = ringing(2u, onAnswer = { pressed++ }) { pressed++ }
        libPebble.currentCall.value = next
        link.receivePacket(PhoneControl.Hangup(1u))
        link.receivePacket(PhoneControl.Answer(1u))
        runCurrent()
        assertEquals(0, pressed)
        assertSame(next, libPebble.currentCall.value)
        link.receivePacket(PhoneControl.Answer(2u))
        runCurrent()
        assertEquals(1, pressed)
    }

    @Test
    fun aButtonsCookieIsReadOffTheWire() {
        phoneControlPacketsRegister()
        val packet = PebblePacket.deserialize(PhoneControl.Hangup(0xDEADBEEFu).serialize())
        assertEquals(0xDEADBEEFu, assertIs<PhoneControl.Hangup>(packet).cookie.get())
    }

    @Test
    fun onlyACallThatRangOnTheWatchIsOnIt() = runTest {
        start()
        libPebble.currentCall.value = ringing(1u)
        runCurrent()
        assertTrue(screen.has(1u))
        libPebble.currentCall.value = active(1u)
        runCurrent()
        assertTrue(screen.has(1u))
        libPebble.currentCall.value = ringing(2u)
        runCurrent()
        assertTrue(!screen.has(1u) && screen.has(2u))
        libPebble.currentCall.value = null
        runCurrent()
        assertFalse(screen.has(2u))

        libPebble.currentCall.value = active(3u)
        runCurrent()
        assertFalse(screen.has(3u), "the watch ignores a call that starts without having rung")
        allowed = false
        libPebble.currentCall.value = ringing(4u)
        runCurrent()
        assertFalse(screen.has(4u), "kept off it by Do Not Disturb")

        allowed = true
        libPebble.currentCall.value = ringing(5u)
        runCurrent()
        assertTrue(screen.has(5u))
        connection.cancel()
        runCurrent()
        assertFalse(screen.has(5u), "gone with the connection")
    }
}

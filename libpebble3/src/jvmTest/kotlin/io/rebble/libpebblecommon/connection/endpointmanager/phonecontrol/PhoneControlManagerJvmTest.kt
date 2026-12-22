package io.rebble.libpebblecommon.connection.endpointmanager.phonecontrol

import TestPebbleProtocolHandler
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleConfigFlow
import io.rebble.libpebblecommon.calls.Call
import io.rebble.libpebblecommon.calls.SystemCallFilter
import io.rebble.libpebblecommon.connection.FakeLibPebble
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.packets.PhoneControl
import io.rebble.libpebblecommon.services.PhoneControlService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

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

    private fun ringing(cookie: UInt, onEnd: () -> Unit = {}) = Call.RingingCall("A", "1", cookie, { onEnd() }, {})
    private fun active(cookie: UInt) = Call.ActiveCall("A", "1", cookie, {})

    private fun TestScope.start() {
        PhoneControlManager(
            watchScope = ConnectionCoroutineScope(backgroundScope.coroutineContext),
            libPebble = libPebble,
            phoneControlService = PhoneControlService(link),
            watchPrefs = libPebble,
            libPebbleConfigFlow = LibPebbleConfigFlow(MutableStateFlow(LibPebbleConfig())),
            systemCallFilter = object : SystemCallFilter {
                override suspend fun allowsCall(number: String) = true
            },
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
        link.receivePacket(PhoneControl.Hangup())
        runCurrent()
        assertSame(next, libPebble.currentCall.value)
        assertEquals(
            listOf(PhoneControl.Message.IncomingCall to 1u, PhoneControl.Message.End to 1u, PhoneControl.Message.IncomingCall to 2u),
            sent,
        )
        // With no next call, it is cleared as before.
        link.receivePacket(PhoneControl.Hangup())
        runCurrent()
        assertNull(libPebble.currentCall.value)
        assertEquals(PhoneControl.Message.End to 2u, sent.last())
    }
}

package io.rebble.libpebblecommon.services

import TestPebbleProtocolHandler
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.WatchConfig
import io.rebble.libpebblecommon.WatchConfigFlow
import io.rebble.libpebblecommon.connection.PhoneCapabilities
import io.rebble.libpebblecommon.connection.PlatformFlags
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.packets.PhoneAppVersion
import io.rebble.libpebblecommon.packets.ProtocolCapsFlag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * stoandl: the host claims SupportsNotificationWindowState unconditionally and leaves the choice to
 * `WatchConfig.notificationWindowState`; the handshake must carry the bit exactly while that is on, and
 * every other claimed bit either way.
 */
class SystemServiceCapabilitiesTest {
    private val claimed = setOf(
        ProtocolCapsFlag.SupportsAppRunStateProtocol,
        ProtocolCapsFlag.SupportsTwoWayDismissal,
        ProtocolCapsFlag.SupportsNotificationWindowState,
    )

    private fun sentCapabilities(windowState: Boolean): Set<ProtocolCapsFlag> = runBlocking {
        var sent: PhoneAppVersion.AppVersionResponse? = null
        val handler = TestPebbleProtocolHandler { sent = it as PhoneAppVersion.AppVersionResponse }
        val config = WatchConfigFlow(MutableStateFlow(LibPebbleConfig(watchConfig = WatchConfig(notificationWindowState = windowState))))
        SystemService(handler, ConnectionCoroutineScope(Dispatchers.Unconfined), PhoneCapabilities(claimed), PlatformFlags(0u), config)
            .sendPhoneVersionResponse()
        ProtocolCapsFlag.fromFlags(sent!!.protocolCaps.get())
    }

    @Test
    fun `the window-state bit is sent only while notificationWindowState is on`() {
        assertEquals(claimed, sentCapabilities(windowState = true))
        assertEquals(claimed - ProtocolCapsFlag.SupportsNotificationWindowState, sentCapabilities(windowState = false))
    }
}

package io.rebble.libpebblecommon.host

import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.chat.ChatPlatform
import io.rebble.libpebblecommon.chat.JvmChatSupport
import io.rebble.libpebblecommon.chat.UnsupportedChatPlatform
import io.rebble.libpebblecommon.connection.PhoneCapabilities
import io.rebble.libpebblecommon.connection.PlatformFlags
import io.rebble.libpebblecommon.connection.WebServices
import io.rebble.libpebblecommon.di.CommonPhoneCapabilities
import io.rebble.libpebblecommon.di.stub
import io.rebble.libpebblecommon.imaging.NoNotificationImages
import io.rebble.libpebblecommon.js.InjectedPKJSHttpInterceptors
import io.rebble.libpebblecommon.packets.PhoneAppVersion
import io.rebble.libpebblecommon.plugin.PhoneBatteryMonitor
import io.rebble.libpebblecommon.plugin.PhoneNetworkMonitor
import io.rebble.libpebblecommon.storage.SecureStorage
import io.rebble.libpebblecommon.time.TimeChanged
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlin.uuid.Uuid

/**
 * A [JvmHost] for tests: one line per parameter, interface doubles from [stub] (which fail loudly if the
 * code under test calls into them). When the host contract grows, this is the one test edit.
 * Tests that need a parameter to work pass their own (`config`, `pluginSecrets`, …).
 *
 * It also writes [chatSupported] to [JvmChatSupport] (createJvmLibPebble does the same for a graph): a test that
 * reads the chatSupported() actual without building a graph then sees its own host, never a value an earlier
 * test in the same JVM left there.
 */
internal fun testJvmHost(
    config: LibPebbleConfig = LibPebbleConfig(),
    syncNotificationApps: Boolean = false,
    pluginSecrets: (Uuid) -> SecureStorage = { stub<SecureStorage>() },
    timeChanged: () -> TimeChanged = { stub() },
    chatSupported: Boolean = false,
    chat: () -> ChatPlatform = { UnsupportedChatPlatform },
    webServices: WebServices = stub(),
): JvmHost = JvmHost(
    config = config,
    webServices = webServices,
    tokenProvider = stub(),
    proxyTokenProvider = MutableStateFlow(null),
    transcription = stub(),
    pkjsInterceptors = InjectedPKJSHttpInterceptors(emptyList()),
    pluginOAuth = null,
    capabilities = PhoneCapabilities(CommonPhoneCapabilities),
    platformFlags = PlatformFlags(PhoneAppVersion.PlatformFlag.makeFlags(PhoneAppVersion.OSType.Android, emptyList())),
    syncNotificationApps = syncNotificationApps,
    chatSupported = chatSupported,
    notificationSource = { stub() },
    notificationActions = { stub() },
    timeChanged = timeChanged,
    music = { stub() },
    calendar = { stub() },
    callLog = { stub() },
    callFilter = { stub() },
    notificationImages = { NoNotificationImages() },
    geolocation = { stub() },
    phoneBattery = { PhoneBatteryMonitor(batteryLevel = flowOf(null)) },
    phoneNetwork = { PhoneNetworkMonitor(cellGeneration = flowOf(null), connection = flowOf(null)) },
    chat = chat,
    audioDecoder = { stub() },
    phoneSound = { stub() },
    pluginSecrets = pluginSecrets,
).also { JvmChatSupport.supported = chatSupported }

package io.rebble.libpebblecommon.host

import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.calendar.SystemCalendar
import io.rebble.libpebblecommon.calls.SystemCallFilter
import io.rebble.libpebblecommon.calls.SystemCallLog
import io.rebble.libpebblecommon.chat.ChatPlatform
import io.rebble.libpebblecommon.connection.NotificationReplies
import io.rebble.libpebblecommon.connection.PhoneCapabilities
import io.rebble.libpebblecommon.connection.PlatformFlags
import io.rebble.libpebblecommon.connection.TokenProvider
import io.rebble.libpebblecommon.connection.WebServices
import io.rebble.libpebblecommon.connection.endpointmanager.timeline.PlatformNotificationActionHandler
import io.rebble.libpebblecommon.imaging.NotificationImageProvider
import io.rebble.libpebblecommon.js.InjectedPKJSHttpInterceptors
import io.rebble.libpebblecommon.music.SystemMusicControl
import io.rebble.libpebblecommon.notification.NotificationListenerConnection
import io.rebble.libpebblecommon.plugin.PhoneBatteryMonitor
import io.rebble.libpebblecommon.plugin.PhoneNetworkMonitor
import io.rebble.libpebblecommon.plugin.PluginOAuthApi
import io.rebble.libpebblecommon.storage.SecureStorage
import io.rebble.libpebblecommon.time.TimeChanged
import io.rebble.libpebblecommon.util.SystemGeolocation
import io.rebble.libpebblecommon.voice.AudioFrameDecoder
import io.rebble.libpebblecommon.voice.TranscriptionProvider
import kotlinx.coroutines.flow.StateFlow
import kotlin.uuid.Uuid

/**
 * Fork (stoandl): the ONE list of what a JVM host supplies to libpebble3. It rides in
 * [io.rebble.libpebblecommon.connection.AppContext]; only the jvm `platformModule` and the jvm actuals read
 * it, so the production graph is exactly `initKoin`'s, with nothing overridden. A new requirement is a new
 * constructor parameter: a compile error in the host and in KoinGraphTest's `testJvmHost()` at once.
 *
 * Rule: OS-level plumbing with no host state goes into a fork actual or a `platformModule` binding.
 * Anything that depends on the host's state or policy is a parameter here. No no-op bindings on the JVM
 * for what a host owns: a missing one fails at compile time here, not silently at runtime.
 *
 * Service parameters are factories, each called once by a Koin single (or an actual Koin caches), which
 * keeps the graph's laziness: nothing is built before something needs it.
 */
internal class JvmHost(
    // initKoin / LibPebble3.create inputs
    /** The host's projection of its own config; written to the persisted holder before the graph is built. */
    val config: LibPebbleConfig,
    val webServices: WebServices,
    val tokenProvider: TokenProvider,
    val proxyTokenProvider: StateFlow<String?>,
    val transcription: TranscriptionProvider,
    val pkjsInterceptors: InjectedPKJSHttpInterceptors,
    val pluginOAuth: PluginOAuthApi?,
    // Static claims: what the phone tells the watch, the host's decision.
    val capabilities: PhoneCapabilities,
    val platformFlags: PlatformFlags,
    /** PlatformConfig.syncNotificationApps: the per-app list and mute states go to the watch. Restart-scoped. */
    val syncNotificationApps: Boolean,
    /**
     * Whether this host sends text messages: the watch's Chat (Send Text) app in the locker and ChatManager's
     * replies record. The SupportsSendTextApp capability bit is the host's to claim with it. Restart-scoped.
     */
    val chatSupported: Boolean,
    // Services
    val notificationSource: () -> NotificationListenerConnection,
    /** One object, bound as both [PlatformNotificationActionHandler] and [NotificationReplies]. */
    val notificationActions: () -> JvmNotificationActions,
    val timeChanged: () -> TimeChanged,
    val music: () -> SystemMusicControl,
    val calendar: () -> SystemCalendar,
    val callLog: () -> SystemCallLog,
    val callFilter: () -> SystemCallFilter,
    val notificationImages: () -> NotificationImageProvider,
    val geolocation: () -> SystemGeolocation,
    val phoneBattery: () -> PhoneBatteryMonitor,
    val phoneNetwork: () -> PhoneNetworkMonitor,
    /** Sends the Chat app's messages; `UnsupportedChatPlatform` for a host without [chatSupported]. */
    val chat: () -> ChatPlatform,
    /** Decodes the watch's voice frames (Speex); upstream's Speex binding has no jvm variant. */
    val audioDecoder: () -> AudioFrameDecoder,
    /** Find-my-phone ringing (PhoneSoundPlayer). */
    val phoneSound: () -> PhoneSoundOutput,
    /**
     * Plugins' `Pebble.secureStorage`: one store per plugin. [SecureStorage.destroy] must remove everything
     * stored for that plugin (it runs on app removal). Called per plugin, so it takes the plugin's uuid.
     */
    val pluginSecrets: (pluginUuid: Uuid) -> SecureStorage,
)

/** Watch-side notification actions and wrist replies to the displayed notification: one host object. */
internal interface JvmNotificationActions : PlatformNotificationActionHandler, NotificationReplies

/**
 * Plays the find-my-phone sound until the returned handle is closed (the watch or a plugin said stop).
 * [onStopped] is for a stop the host makes on its own (its own Stop button, the player exiting), so
 * PhoneSoundPlayer.isRinging follows; it is not called for a close, nor from within [start]. A failure
 * to start throws.
 */
internal fun interface PhoneSoundOutput {
    fun start(onStopped: () -> Unit): AutoCloseable
}

package io.rebble.libpebblecommon.di

import io.rebble.libpebblecommon.calendar.PlatformCalendarActionHandler
import io.rebble.libpebblecommon.calendar.SystemCalendar
import io.rebble.libpebblecommon.calls.Call
import io.rebble.libpebblecommon.calls.LegacyPhoneReceiver
import io.rebble.libpebblecommon.calls.SystemCallFilter
import io.rebble.libpebblecommon.calls.SystemCallLog
import io.rebble.libpebblecommon.chat.ChatPlatform
import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.connection.NotificationReplies
import io.rebble.libpebblecommon.connection.OtherPebbleApp
import io.rebble.libpebblecommon.connection.OtherPebbleApps
import io.rebble.libpebblecommon.connection.bt.ble.BlePlatformConfig
import io.rebble.libpebblecommon.connection.bt.classic.pebble.BtClassicConnector
import io.rebble.libpebblecommon.connection.bt.classic.transport.BluezBtClassicConnector
import io.rebble.libpebblecommon.connection.bt.classic.transport.BluezClassicScanner
import io.rebble.libpebblecommon.connection.bt.classic.transport.ClassicScanner
import io.rebble.libpebblecommon.connection.endpointmanager.timeline.PlatformNotificationActionHandler
import io.rebble.libpebblecommon.contacts.SystemContact
import io.rebble.libpebblecommon.contacts.SystemContacts
import io.rebble.libpebblecommon.database.entity.BaseAction
import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.host.JvmHost
import io.rebble.libpebblecommon.image.PebbleBitmap
import io.rebble.libpebblecommon.imaging.NotificationImageProvider
import io.rebble.libpebblecommon.music.SystemMusicControl
import io.rebble.libpebblecommon.notification.NotificationAppsSync
import io.rebble.libpebblecommon.notification.NotificationListenerConnection
import io.rebble.libpebblecommon.packets.blobdb.TimelineIcon
import io.rebble.libpebblecommon.plugin.MusicPlugin
import io.rebble.libpebblecommon.plugin.PhoneSoundPlayer
import io.rebble.libpebblecommon.plugin.PlatformPlugins
import io.rebble.libpebblecommon.services.blobdb.TimelineActionResult
import io.rebble.libpebblecommon.util.SystemGeolocation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.koin.core.module.Module
import org.koin.core.module.dsl.singleOf
import org.koin.core.scope.Scope
import org.koin.dsl.bind
import org.koin.dsl.binds
import org.koin.dsl.module

/** The host's half of the graph (see [JvmHost]): every binding below that needs host state reads it here. */
private val Scope.host: JvmHost get() = get<AppContext>().host

/**
 * A new module per read, so per graph: Koin keeps a module's single instances in the module's own factories,
 * and loading the same module object again (a second createJvmLibPebble in one test JVM) would hand the next
 * graph the first host's services. The daemon builds one graph.
 */
internal actual val platformModule: Module get() = module {
    // ---- From the host (JvmHost): its state and policy. Each binding has this one owner. ----

    // What the phone claims to the watch in the PhoneAppVersion handshake: capability bits and OS type.
    single { host.capabilities }
    single { host.platformFlags }
    // notification.sync_to_watch: the per-app list and mute states join the BlobDB sync set.
    single { PlatformConfig(syncNotificationApps = host.syncNotificationApps) }

    single<NotificationListenerConnection> { host.notificationSource() }
    // One object for watch-side actions and wrist replies, as on Android.
    single { host.notificationActions() } binds arrayOf(
        PlatformNotificationActionHandler::class,
        NotificationReplies::class,
    )
    single<SystemMusicControl> { host.music() }
    single<SystemCalendar> { host.calendar() }
    single<SystemCallLog> { host.callLog() }
    single<SystemCallFilter> { host.callFilter() }
    single<NotificationImageProvider> { host.notificationImages() }
    single<SystemGeolocation> { host.geolocation() }
    single { host.phoneBattery() }
    single { host.phoneNetwork() }
    // The watch's Chat (Send Text) app: the host's SMS sender. Whether the app exists at all is
    // JvmHost.chatSupported (the chatSupported() actual).
    single<ChatPlatform> { host.chat() }
    // Find-my-phone: the actual plays through JvmHost.phoneSound.
    singleOf(::PhoneSoundPlayer)
    // The built-in plugins only this platform offers: Music on top of the host's SystemMusicControl.
    single { PlatformPlugins(setOf(MusicPlugin(get()))) }
    // TimeChanged, AudioFrameDecoder and plugin secure storage come from the host too, through their
    // actuals (createTimeChanged, platformAudioFrameDecoder, pluginSecureStorage): commonMain binds those.

    // ---- OS-level plumbing (BlueZ, nothing host-specific) ----

    single {
        BlePlatformConfig(
            delayBleConnectionsAfterAppStart = false,
            // Brief settle in WatchManager.cleanup() before releasing the connection slot on
            // disconnect, so we don't re-arm the connect intent while the watch is still tearing the
            // old link down (the flag's documented purpose — "disconnect+reconnect so fast the watch
            // doesn't realize"). Matches the Android default. Independent of the standing-intent
            // reconnect model in BluezGattConnector; kept as a small reconnect hygiene margin.
            delayBleDisconnections = true,
            sendPpogResetOnDisconnection = true,
            // BR/EDR transport implemented (BluezBtClassicConnector). This also hides classic-capable
            // watches (e.g. Time Steel) from the BLE scan so they go through the reliable Classic path,
            // while BLE-native watches (Time 2 / Pebble 2) keep using BLE unaffected.
            supportsBtClassic = true,
            // BlueZ: the watch reads META and writes RESET_REQUEST to our GATT server seconds before
            // ServicesResolved, so register the forward-PPoG device (and publish the PPoG service)
            // before connecting. GattServer.initServer() registers nothing on JVM, so this is the
            // only thing that puts the service up before our Connect() (not necessarily before the
            // link: see GattServer.addServices()).
            registerForwardPpogBeforeConnect = true,
            // Keep the BlueZ GATT server across Bluetooth off/on (the state is real on the JVM since
            // nativeBluetoothStateFlow reads BlueZ): our exported objects and D-Bus connection survive,
            // GattServer re-registers the application itself when an adapter reappears, and the next
            // connect re-adds the service. Closing would tear down that watcher with the connection.
            closeGattServerWhenBtDisabled = false,
        )
    }

    // Per-connection BT Classic connector (mirrors the Android binding). Resolved only for a
    // PebbleBtClassicIdentifier; BLE connections never touch this.
    scope<ConnectionScope> {
        scoped { BluezBtClassicConnector(get(), get(), get()) } bind BtClassicConnector::class
    }

    single<ClassicScanner> { BluezClassicScanner() }

    // ---- Android-only machinery with nothing to do on Linux (not host-owned, never overridden) ----

    // Android re-reads installed apps' labels; desktop notifications name their app themselves.
    single<NotificationAppsSync> {
        object : NotificationAppsSync {
            override fun init() {}
        }
    }

    single<PlatformCalendarActionHandler> {
        object : PlatformCalendarActionHandler {
            override suspend fun invoke(pin: TimelinePin, action: BaseAction): TimelineActionResult =
                TimelineActionResult(false, TimelineIcon.ResultDismissed, "")
        }
    }

    // Android's pre-InCallService phone-state receiver; calls reach libpebble3 through currentCall.
    single<LegacyPhoneReceiver> {
        object : LegacyPhoneReceiver {
            override fun init(currentCall: MutableStateFlow<Call?>) {}
        }
    }

    single<SystemContacts> {
        object : SystemContacts {
            override fun registerForContactsChanges(): Flow<Unit> = emptyFlow()
            override suspend fun getContacts(): List<SystemContact> = emptyList()
            override fun hasPermission(): Boolean = false
            override suspend fun getContactImage(lookupKey: String): PebbleBitmap? = null
        }
    }

    single<OtherPebbleApps> {
        object : OtherPebbleApps {
            override fun otherPebbleCompanionAppsInstalled(): StateFlow<List<OtherPebbleApp>> =
                MutableStateFlow(emptyList())
        }
    }
}

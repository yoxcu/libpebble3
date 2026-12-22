package io.rebble.libpebblecommon.host

import io.rebble.libpebblecommon.LibPebbleConfigHolder
import io.rebble.libpebblecommon.LibPebbleStrings
import io.rebble.libpebblecommon.chat.JvmChatSupport
import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.connection.LibPebble
import io.rebble.libpebblecommon.connection.WatchConnector
import io.rebble.libpebblecommon.connection.WatchLinkActivity
import io.rebble.libpebblecommon.connection.bt.ble.transport.impl.configureKableCentral
import io.rebble.libpebblecommon.connection.endpointmanager.PendingFirmwareInstalls
import io.rebble.libpebblecommon.connection.endpointmanager.phonecontrol.WatchCallScreen
import io.rebble.libpebblecommon.database.dao.HealthSettingsEntryRealDao
import io.rebble.libpebblecommon.database.dao.LockerAppPermissionDao
import io.rebble.libpebblecommon.database.dao.NotificationAppRealDao
import io.rebble.libpebblecommon.database.dao.TimelineNotificationRealDao
import io.rebble.libpebblecommon.database.dao.VibePatternDao
import io.rebble.libpebblecommon.datalogging.Datalogging
import io.rebble.libpebblecommon.di.initKoin
import io.rebble.libpebblecommon.locker.Locker
import io.rebble.libpebblecommon.plugin.Plugin
import io.rebble.libpebblecommon.plugin.PluginRegistry
import io.rebble.libpebblecommon.web.LockerEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.io.files.Path
import org.koin.core.Koin

/**
 * Fork (stoandl): builds libpebble3 for a JVM host. Mirrors `LibPebble3.create` (connection/LibPebble.kt;
 * keep in step, FIRMWARE-GAPS §3 runbook step 5) with one change: [JvmHost.config] is written to the
 * persisted holder BEFORE the graph is built, so a value an earlier run left in Java Preferences can
 * never win over the host's (forward PPoG, the LAN developer connection, the catch-up window). After
 * this, `libPebble.config` / `libPebble.updateConfig` are the one source of truth. The watch-side text
 * ([LibPebbleStrings]) is create()'s default, English. Nothing is overridden:
 * the graph is exactly `initKoin`'s (jvmTest gets its hermetic Settings and database from a throwaway
 * `user.home`, set in build.gradle.kts, not from a seam here).
 */
internal fun createJvmLibPebble(host: JvmHost): JvmLibPebble {
    // Read through the chatSupported() actual, which has no graph to ask; LibPebble's construction reads it.
    JvmChatSupport.supported = host.chatSupported
    val koin = initKoin(
        defaultConfig = host.config,
        webServices = host.webServices,
        appContext = AppContext(host),
        tokenProvider = host.tokenProvider,
        proxyTokenProvider = host.proxyTokenProvider,
        transcriptionProvider = host.transcription,
        injectedPKJSHttpInterceptors = host.pkjsInterceptors,
        pluginOAuthApi = host.pluginOAuth,
        // As create()'s default: the watch-side text (action titles, results) in English.
        strings = MutableStateFlow(LibPebbleStrings()),
    )
    val holder = koin.get<LibPebbleConfigHolder>()
    holder.update(host.config)
    // As in create(): before anything touches Kable's shared central (only the first scan/connect does).
    configureKableCentral(holder.config.value.bleConfig.centralStateRestoration)
    return JvmLibPebble(koin, koin.get())
}

/**
 * Fork (stoandl): the internal services a JVM host reads, as typed doors onto the same upstream types (no
 * mirrors). Add a line only when no public [LibPebble] API covers the need; the host has no Koin access.
 */
internal class JvmLibPebble(private val koin: Koin, val libPebble: LibPebble) {
    /** SleepGuard, QuietTimeLink. */
    val linkActivity: WatchLinkActivity by lazy { koin.get() }
    /** ManualDisconnect, QuietTimeLink (holdDisconnected). */
    val watchConnector: WatchConnector by lazy { koin.get() }
    /** WatchNotifier, NotificationAppsControl. */
    val notificationApps: NotificationAppRealDao by lazy { koin.get() }
    val timelineNotifications: TimelineNotificationRealDao by lazy { koin.get() }
    val healthSettings: HealthSettingsEntryRealDao by lazy { koin.get() }
    /** PluginControl. */
    val appPermissions: LockerAppPermissionDao by lazy { koin.get() }
    /** DatalogStore. */
    val datalogging: Datalogging by lazy { koin.get() }
    val vibePatterns: VibePatternDao by lazy { koin.get() }
    /** FirmwareControl: the installs a disconnection interrupted. */
    val pendingFirmwareInstalls: PendingFirmwareInstalls by lazy { koin.get() }
    /** CallArbiter: whether a call reached the watch. */
    val callScreen: WatchCallScreen by lazy { koin.get() }

    private val pluginRegistry: PluginRegistry by lazy { koin.get() }
    private val locker: Locker by lazy { koin.get() }

    /** StoreInstall: a store app as a real locker entry, its pbw already downloaded by the host. */
    suspend fun installStoreApp(entry: LockerEntry, pbw: Path, loadOnWatch: Boolean): Boolean =
        locker.installStoreApp(entry, pbw, loadOnWatch)

    /**
     * The plugins served now, as instances (none while `WatchConfig.enablePlugins` is off): upstream's
     * `getAllPlugins()` gives only metadata. PluginControl tells a JsPlugin from a built-in by it, and the
     * resume refresh calls `JsPlugin.refreshAllSources()` on each (the coroutine clock stood still).
     */
    fun plugins(): List<Plugin> =
        pluginRegistry.getAllPlugins().mapNotNull { pluginRegistry.findPlugin(it.pluginUuid.toString()) }
}

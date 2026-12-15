package io.rebble.libpebblecommon.di

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.russhwolf.settings.Settings
import io.rebble.libpebblecommon.BleConfig
import io.rebble.libpebblecommon.BleConfigFlow
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleConfigFlow
import io.rebble.libpebblecommon.LibPebbleStrings
import io.rebble.libpebblecommon.LibPebbleStringsFlow
import io.rebble.libpebblecommon.NotificationConfig
import io.rebble.libpebblecommon.NotificationConfigFlow
import io.rebble.libpebblecommon.WatchConfig
import io.rebble.libpebblecommon.WatchConfigFlow
import io.rebble.libpebblecommon.chat.ChatAvailability
import io.rebble.libpebblecommon.chat.ChatManager
import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.connection.ConnectedPebbleDevice
import io.rebble.libpebblecommon.connection.CreatePlatformIdentifier
import io.rebble.libpebblecommon.connection.FakeAppMessages
import io.rebble.libpebblecommon.connection.LibPebble
import io.rebble.libpebblecommon.connection.asPebbleBleIdentifier
import io.rebble.libpebblecommon.connection.asPebbleBtClassicIdentifier
import io.rebble.libpebblecommon.connection.bt.ble.BlePlatformConfig
import io.rebble.libpebblecommon.connection.endpointmanager.blobdb.NotificationCatchUp
import io.rebble.libpebblecommon.connection.endpointmanager.blobdb.TimeProvider
import io.rebble.libpebblecommon.connection.fakeWatch
import io.rebble.libpebblecommon.database.DATABASE_FILENAME
import io.rebble.libpebblecommon.database.getRoomDatabase
import io.rebble.libpebblecommon.host.JvmHost
import io.rebble.libpebblecommon.host.JvmLibPebble
import io.rebble.libpebblecommon.host.createJvmLibPebble
import io.rebble.libpebblecommon.host.testJvmHost
import io.rebble.libpebblecommon.js.CompanionAppDevice
import io.rebble.libpebblecommon.js.GraalJsRunner
import io.rebble.libpebblecommon.js.JsRunner
import io.rebble.libpebblecommon.js.testAppInfo
import io.rebble.libpebblecommon.js.testLockerEntry
import io.rebble.libpebblecommon.metadata.WatchColor
import io.rebble.libpebblecommon.plugin.ActionResult
import io.rebble.libpebblecommon.plugin.IconPixelSize
import io.rebble.libpebblecommon.plugin.NativePlugin
import io.rebble.libpebblecommon.plugin.Plugin
import io.rebble.libpebblecommon.plugin.PluginErrors
import io.rebble.libpebblecommon.plugin.PluginRegistry
import io.rebble.libpebblecommon.plugin.SourceDeclaration
import io.rebble.libpebblecommon.plugin.SourceUpdate
import io.rebble.libpebblecommon.stoandlConfigDir
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.koin.core.Koin
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.parameter.parameterArrayOf
import org.koin.core.qualifier.named
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * Resolves the whole JVM Koin graph the way the stoandl daemon builds it: [createJvmLibPebble] with a
 * [testJvmHost], i.e. initKoin with the JVM platform + PKJS modules reading the host, nothing overridden.
 * jvmTest runs with a throwaway `user.home` (build.gradle.kts), so the production Settings (Java
 * Preferences) and Database (under stoandlConfigDir) bindings are hermetic as they are. A binding commonMain needs but nothing provides on JVM is a
 * NoDefinitionFoundException at daemon startup, not a compile error — upstream has no JVM module, so a
 * bump can add one silently. This test is where that shows up instead: bind it in the jvm platformModule
 * if it is OS-level, else add a JvmHost parameter (and a testJvmHost line).
 *
 * [existingV38DatabaseMigrates] covers the Database binding's migration chain on an old file.
 */
class KoinGraphTest {
    // The daemon's defaults: forward (non-reversed) PPoG, LAN developer connection, a 10-minute
    // notification catch-up window (notification.catch_up_minutes).
    private val config = LibPebbleConfig(
        bleConfig = BleConfig(legacyReversedPPoG = false, useReversedPpogV2 = false),
        watchConfig = WatchConfig(lanDevConnection = true),
        notificationConfig = NotificationConfig(missedNotificationCatchUpMs = 10.minutes.inWholeMilliseconds),
    )

    /** libpebble3's one process-wide Koin, which initKoin loads into (the daemon itself never sees it). */
    private fun graphKoin(): Koin = object : LibPebbleKoinComponent {}.getKoin()

    /**
     * Builds the graph as the daemon does, over Java Preferences holding [persisted]: what an earlier
     * daemon run left behind (LibPebbleConfigHolder saves its default on first use and loads storage over
     * it from then on). The host's config must win. Refuses to run against the real home.
     */
    private fun buildGraph(persisted: LibPebbleConfig, host: JvmHost = testJvmHost(config = config)): JvmLibPebble {
        val hermeticHome = assertNotNull(System.getProperty("libpebble3.hermeticHome"), "jvmTest must set libpebble3.hermeticHome")
        assertEquals(File(hermeticHome).absolutePath, File(System.getProperty("user.home")).absolutePath, "user.home is not the hermetic one")
        assertTrue(System.getenv("XDG_CONFIG_HOME").isNullOrBlank(), "XDG_CONFIG_HOME would put the database in the real config dir")
        Settings().putString(SETTINGS_KEY, Json.encodeToString(persisted))
        return createJvmLibPebble(host)
    }

    @OptIn(KoinInternalApi::class)
    @Test
    fun jvmGraphResolves() {
        // Persisted from before the catch-up window existed.
        buildGraph(persisted = config.copy(notificationConfig = NotificationConfig()))
        val koin = graphKoin()

        // What the daemon does first (createJvmLibPebble already resolved it).
        koin.get<LibPebble>()
        // Nothing fails to resolve without it (the flag defaults to false); PebbleBle then falls back
        // to upstream's post-discovery order and the watch's first RESET_REQUEST is dropped.
        assertTrue(
            koin.get<BlePlatformConfig>().registerForwardPpogBeforeConnect,
            "JVM must register forward PPoG before connecting (BlueZ)",
        )
        // WatchManager creates NotificationCatchUp with LibPebble; it must see the host's window, not
        // the persisted 0 (upstream: the threshold is always "now").
        val syncStart = koin.get<TimeProvider>().now() + 1.minutes
        assertTrue(
            koin.get<NotificationCatchUp>().insertOnlyAfter(
                "AA:BB:CC:DD:EE:02".asPebbleBtClassicIdentifier(), syncStart,
            ) < syncStart,
            "NotificationCatchUp must read the host's NotificationConfigFlow",
        )

        // The 1117046d merge's new roots: the watch's Chat app over the host's platform (testJvmHost's
        // Unsupported one), and the watch-side text createJvmLibPebble passes (English, as LibPebble3.create's default).
        assertEquals(ChatAvailability.Unsupported, koin.get<ChatManager>().chatAvailability.value)
        assertEquals(LibPebbleStrings(), koin.get<LibPebbleStringsFlow>().value)

        // Every root definition. Per-connection ones are resolved through real connection scopes
        // below, and the PKJS JsRunner factory, which needs per-app parameters, after this loop.
        val failures = mutableListOf<String>()
        // Koin has no public API that lists definitions (Module.mappings is @KoinInternalApi too),
        // so instanceRegistry is the one internal call; the rest is public. ConnectionScope is the
        // only scope archetype, so everything outside it must resolve from the root. A new archetype
        // then fails here, naming its scope, instead of going unchecked.
        koin.instanceRegistry.instances.values
            .map { it.beanDefinition }
            .distinct()
            .filterNot { it.scopeQualifier == named<ConnectionScope>() }
            .filterNot { JsRunner::class.java.isAssignableFrom(it.primaryType.java) }
            .forEach { definition ->
                try {
                    koin.get<Any>(definition.primaryType, definition.qualifier)
                } catch (e: Exception) {
                    failures += "${definition.primaryType.qualifiedName} (scope ${definition.scopeQualifier.value}): $e"
                }
            }
        assertTrue(failures.isEmpty(), "Unresolvable Koin definitions:\n" + failures.joinToString("\n"))

        // PKJSApp.injectJsRunner's parameters, in its order: Koin matches them by position and type
        // (two are Channel<String>), so a reordered or retyped one fails here, not at the first app.
        val watch = fakeWatch(connected = true) as ConnectedPebbleDevice
        val appUuid = Uuid.random()
        val jsPath = Path("/nonexistent/$appUuid.js")
        val runner = koin.get<JsRunner> {
            parameterArrayOf(
                CompanionAppDevice(watch.identifier, watch.watchInfo, FakeAppMessages()),
                CoroutineScope(SupervisorJob()),
                testAppInfo(appUuid),
                testLockerEntry(appUuid),
                jsPath,
                Channel<String>(),
                Channel<String>(),
            )
        }
        assertIs<GraalJsRunner>(runner)
        assertEquals(jsPath, runner.jsPath)
        assertEquals(appUuid.toString(), runner.appInfo.uuid)

        // One connection scope per JVM transport, created the way WatchManager does it. Creating it
        // resolves the whole per-connection graph (connector, services, endpoint managers).
        val scopeFactory = koin.get<ConnectionScopeFactory>()
        val createPlatformIdentifier = koin.get<CreatePlatformIdentifier>()
        listOf(
            """{"object_path":"/org/bluez/hci0/dev_AA_BB_CC_DD_EE_FF"}""".asPebbleBleIdentifier(),
            "AA:BB:CC:DD:EE:01".asPebbleBtClassicIdentifier(),
        ).forEach { identifier ->
            val platformIdentifier = assertNotNull(
                createPlatformIdentifier.identifier(identifier, "Pebble", lastAttemptFailed = false),
                "no platform identifier for $identifier",
            )
            val connectionScope = scopeFactory.createScope(
                ConnectionScopeProperties(
                    identifier = identifier,
                    scope = ConnectionCoroutineScope(SupervisorJob() + Dispatchers.Default),
                    platformIdentifier = platformIdentifier,
                    color = WatchColor.Unknown,
                )
            )
            connectionScope.close()
        }
    }

    /**
     * Java Preferences left by an earlier run (or by a libpebble3 default that later changed) must not
     * override what the host decides: createJvmLibPebble writes the host config to the holder BEFORE the
     * graph is built (this replaced the daemon's four pinned *ConfigFlow overrides). The *ConfigFlows are
     * live views of the holder, so reading them afterwards can't tell the order apart: the host's
     * TimeChanged factory, which LibPebble3's construction calls, records what the graph saw then.
     */
    @Test
    fun hostConfigWinsOverPersistedPreferences() {
        val persisted = LibPebbleConfig(
            bleConfig = BleConfig(legacyReversedPPoG = false, useReversedPpogV2 = true),
            watchConfig = WatchConfig(lanDevConnection = false),
            notificationConfig = NotificationConfig(missedNotificationCatchUpMs = 0),
        )
        var seenAtConstruction: LibPebbleConfig? = null
        var storedAtConstruction: String? = null
        val host = testJvmHost(config = config, timeChanged = {
            seenAtConstruction = graphKoin().get<LibPebbleConfigFlow>().value
            storedAtConstruction = Settings().getStringOrNull(SETTINGS_KEY)
            stub()
        })
        buildGraph(persisted, host)
        val koin = graphKoin()

        assertEquals(config, assertNotNull(seenAtConstruction, "LibPebble was built without TimeChanged"),
            "LibPebble was built before the host config was written")
        assertEquals(config, Json.decodeFromString<LibPebbleConfig>(assertNotNull(storedAtConstruction)),
            "the persisted config was still in place while LibPebble was built")
        assertFalse(koin.get<BleConfigFlow>().value.useReversedPpogV2, "BleConfigFlow: persisted reversed PPoG won")
        assertTrue(koin.get<WatchConfigFlow>().value.lanDevConnection, "WatchConfigFlow: persisted lanDevConnection won")
        // PebbleBle picks the transport from this one.
        assertEquals(config, koin.get<LibPebbleConfigFlow>().value, "LibPebbleConfigFlow: persisted config won")
        assertEquals(
            config.notificationConfig.missedNotificationCatchUpMs,
            koin.get<NotificationConfigFlow>().value.missedNotificationCatchUpMs,
            "NotificationConfigFlow: persisted catch-up window won",
        )
        // And the host's value is what is persisted from now on.
        assertEquals(config, koin.get<Json>().decodeFromString<LibPebbleConfig>(
            koin.get<Settings>().getString(SETTINGS_KEY, ""),
        ))
    }

    /**
     * [JvmLibPebble.plugins] hands the host the registry's own instances (it tells a JsPlugin from a
     * built-in and refreshes JS plugins on resume by them), and nothing while plugins are switched off.
     */
    @Test
    fun pluginsDoorServesTheRegistrysInstancesWhilePluginsAreOn() {
        val jvm = buildGraph(persisted = config)
        val plugin = BarePlugin(Uuid.random())
        graphKoin().get<PluginRegistry>().registerPlugin(plugin)

        assertSame(plugin, jvm.plugins().single { it.pluginUuid == plugin.pluginUuid })
        assertTrue(jvm.plugins().any { it is NativePlugin }, "no built-in served")

        jvm.libPebble.updateConfig(config.copy(watchConfig = config.watchConfig.copy(enablePlugins = false)))
        assertEquals(emptyList(), jvm.plugins())
        jvm.libPebble.updateConfig(config)
        assertSame(plugin, jvm.plugins().single { it.pluginUuid == plugin.pluginUuid })
    }

    /**
     * An existing stoandl libpebble3.db, opened through the same [getRoomDatabase] chain as the
     * production Database binding, must migrate up rather than throw or be wiped (a wipe loses known
     * watches, per-app mutes and the locker). The fork never changed an entity, so a stoandl
     * database is exactly the base's schema 38 export.
     */
    @Test
    fun existingV38DatabaseMigrates() {
        // stoandlConfigDir() prefers XDG_CONFIG_HOME, which a running JVM can't override: skip
        // rather than risk opening the user's real database.
        assumeTrue("XDG_CONFIG_HOME is set", System.getenv("XDG_CONFIG_HOME").isNullOrBlank())
        // Gradle runs tests from the project dir, where Room exports its schemas.
        val schemaDir = File("schema/io.rebble.libpebblecommon.database.Database")
        assertTrue(schemaDir.isDirectory, "no Room schema export at ${schemaDir.absolutePath}")
        val latestVersion = schemaDir.listFiles()!!.mapNotNull { it.nameWithoutExtension.toIntOrNull() }.max()

        val home = Files.createTempDirectory("stoandl-db-migration").toFile()
        val realHome = System.getProperty("user.home")
        System.setProperty("user.home", home.absolutePath)
        try {
            val dbFile = File(stoandlConfigDir().apply { mkdirs() }, DATABASE_FILENAME)
            val driver = BundledSQLiteDriver()
            driver.open(dbFile.absolutePath).use { connection ->
                connection.createRoomSchema(File(schemaDir, "38.json"))
                connection.execSQL(
                    "INSERT INTO KnownWatchItem (transportIdentifier, transportType, name, " +
                        "runningFwVersion, serial, connectGoal) " +
                        "VALUES ('AA:BB:CC:DD:EE:01', 'BluetoothClassic', 'Pebble Time', 'v4.4.0', 'Q0000', 1)"
                )
                connection.execSQL(
                    "INSERT INTO NotificationAppItemEntity (recordHashcode, deleted, packageName, " +
                        "name, muteState, channelGroups, stateUpdated, lastNotified) " +
                        "VALUES (0, 0, 'org.example.chat', 'Chat', 'Always', '[]', 0, 0)"
                )
                connection.execSQL(
                    "INSERT INTO LockerEntryEntity (recordHashcode, deleted, id, version, title, " +
                        "type, developerName, configurable, pbwVersionCode, sideloaded, platforms) " +
                        "VALUES (0, 0, '00000000-0000-0000-0000-000000000001', '1.0', 'App', " +
                        "'watchapp', 'Dev', 0, '1', 1, '[]')"
                )
                connection.execSQL(
                    "INSERT INTO LockerEntrySyncEntity (recordId, transport, watchSynchHashcode) " +
                        "VALUES ('00000000-0000-0000-0000-000000000001', 'AA:BB:CC:DD:EE:01', 5)"
                )
            }

            val database = getRoomDatabase(AppContext(testJvmHost()))
            try {
                // The first query opens the file: every migration runs and Room validates the result.
                val watches = runBlocking { database.knownWatchDao().knownWatches() }
                assertEquals(listOf("AA:BB:CC:DD:EE:01"), watches.map { it.transportIdentifier })
            } finally {
                database.close()
            }

            driver.open(dbFile.absolutePath).use { connection ->
                assertEquals(latestVersion.toLong(), connection.queryLong("PRAGMA user_version"))
                assertEquals(
                    "Always",
                    connection.queryText("SELECT muteState FROM NotificationAppItemEntity WHERE packageName = 'org.example.chat'"),
                )
                // MIGRATION_39_40 bumps every sync hash, so the locker re-syncs once after the upgrade.
                assertEquals(6L, connection.queryLong("SELECT watchSynchHashcode FROM LockerEntrySyncEntity"))
            }
        } finally {
            System.setProperty("user.home", realHome)
            home.deleteRecursively()
        }
    }
}

private const val SETTINGS_KEY = "libpebble.settings"

/** A plugin that serves nothing: only its identity matters here. */
private class BarePlugin(override val pluginUuid: Uuid) : Plugin {
    override val name: String = "Bare"
    override val description: String = ""
    override val sources: List<SourceDeclaration> = emptyList()

    override fun observe(
        category: String,
        item: String,
        properties: List<String>?,
        iconPixelSize: IconPixelSize?,
        limit: Int?,
        prompt: Boolean,
    ): Flow<SourceUpdate> = emptyFlow()

    override suspend fun invoke(action: String, args: JsonObject, prompt: Boolean): ActionResult =
        ActionResult.error(PluginErrors.PLUGIN_UNAVAILABLE, "none")
}

/** Recreates a Room schema export as the database file an app at that version leaves behind. */
private fun SQLiteConnection.createRoomSchema(schemaExport: File) {
    val database = Json.parseToJsonElement(schemaExport.readText()).jsonObject.getValue("database").jsonObject
    for (entity in database.getValue("entities").jsonArray.map { it.jsonObject }) {
        val table = entity.getValue("tableName").jsonPrimitive.content
        val indices = entity["indices"]?.jsonArray?.map { it.jsonObject.getValue("createSql") }.orEmpty()
        (listOf(entity.getValue("createSql")) + indices).forEach {
            execSQL(it.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
        }
    }
    database.getValue("setupQueries").jsonArray.forEach { execSQL(it.jsonPrimitive.content) }
    execSQL("PRAGMA user_version = ${database.getValue("version").jsonPrimitive.int}")
}

private fun SQLiteConnection.queryLong(sql: String): Long = prepare(sql).use { statement ->
    check(statement.step()) { "no row for: $sql" }
    statement.getLong(0)
}

private fun SQLiteConnection.queryText(sql: String): String = prepare(sql).use { statement ->
    check(statement.step()) { "no row for: $sql" }
    statement.getText(0)
}

/**
 * Interface double for a binding the daemon (or initKoin's caller) supplies. The code under test
 * (building the graph, running PKJS) must not call into it, so anything but Object's own methods
 * fails loudly with the member's name.
 */
internal inline fun <reified T : Any> stub(): T {
    val name = T::class.java.simpleName
    return Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
        when (method.name) {
            "toString" -> "stub $name"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            else -> throw UnsupportedOperationException("$name.${method.name} called on a test stub")
        }
    } as T
}

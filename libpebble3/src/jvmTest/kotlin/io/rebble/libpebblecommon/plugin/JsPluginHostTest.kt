package io.rebble.libpebblecommon.plugin

import com.russhwolf.settings.MapSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleStrings
import io.rebble.libpebblecommon.LibPebbleStringsFlow
import io.rebble.libpebblecommon.WatchConfig
import io.rebble.libpebblecommon.WatchConfigFlow
import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.database.dao.LockerEntryRealDao
import io.rebble.libpebblecommon.database.entity.LockerEntry
import io.rebble.libpebblecommon.di.LibPebbleCoroutineScope
import io.rebble.libpebblecommon.di.stub
import io.rebble.libpebblecommon.host.testJvmHost
import io.rebble.libpebblecommon.js.HttpInterceptorManager
import io.rebble.libpebblecommon.js.InjectedPKJSHttpInterceptors
import io.rebble.libpebblecommon.js.NoUsage
import io.rebble.libpebblecommon.js.RemoteTimelineEmulator
import io.rebble.libpebblecommon.js.testLockerEntry
import io.rebble.libpebblecommon.js.testPermissionDao
import io.rebble.libpebblecommon.js.testPermissions
import io.rebble.libpebblecommon.locker.AppFileReader
import io.rebble.libpebblecommon.permissions.NoWatches
import io.rebble.libpebblecommon.permissions.RunningApps
import io.rebble.libpebblecommon.plugin.files.FakePluginFileSystem
import io.rebble.libpebblecommon.plugin.files.PluginFileAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Fork (stoandl): what the host relies on around JS plugins from locker pbws. The plugin switch
 * (`WatchConfig.enablePlugins`) keeps LockerPluginLoader from loading any while it is off, and
 * [JsPlugin.refreshAllSources] re-reads every subscription at once (the host calls it on resume: the
 * coroutine clock its refresh interval runs on stood still while suspended). Upstream's stocks plugin,
 * as in JsEngineTest.
 */
class JsPluginHostTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lenientJson = Json { ignoreUnknownKeys = true }

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    private fun stocks(name: String): String =
        requireNotNull(JsPluginHostTest::class.java.getResource("/js/stocks/$name")) { "no stocks/$name" }.readText()

    /** The `pebble.plugin` object of the stocks package.json, as a LockerEntry stores it. */
    private val manifestJson: String =
        Json.parseToJsonElement(stocks("package.json")).jsonObject["pebble"]!!.jsonObject["plugin"].toString()
    private val manifest: PluginManifest = lenientJson.decodeFromString(PluginManifest.serializer(), manifestJson)

    private fun quotes(requested: MutableList<String>) = HttpClient(MockEngine { request ->
        requested += request.url.toString()
        respond(
            """{"chart":{"result":[{"meta":{"symbol":"^GSPC","shortName":"S&P 500","currency":"USD",""" +
                """"regularMarketPrice":5123.4,"previousClose":5100}}]}}""",
            HttpStatusCode.OK,
            headersOf(HttpHeaders.ContentType, "application/json"),
        )
    }) { install(WebSockets) }

    private fun factory(config: WatchConfigFlow, httpClient: HttpClient): JsPluginFactory {
        val permissions = testPermissions(config)
        val timeline = RemoteTimelineEmulator(config, Json, stub(), stub(), stub(), permissions, LibPebbleStringsFlow(MutableStateFlow(LibPebbleStrings())))
        val files = FakePluginFileSystem()
        return JsPluginFactory(
            appContext = AppContext(testJvmHost()),
            scope = LibPebbleCoroutineScope(scope.coroutineContext),
            httpClient = httpClient,
            httpInterceptorManager = HttpInterceptorManager(timeline, InjectedPKJSHttpInterceptors(emptyList()), NoUsage),
            permissions = permissions,
            runningApps = RunningApps(NoWatches),
            fileAccess = PluginFileAccess(permissions, testPermissionDao(), files),
            fileSystem = files,
            logs = PluginLogs(),
            dataUsage = NoUsage,
            // Nothing else serves a source.
            otherSources = PluginSources(PluginRegistry(emptySet(), MapSettings()), { null }, { _, key -> listOf(key) }) { _, _, _ ->
                emptyFlow()
            },
            timeline = timeline,
        )
    }

    /** Only the one query LockerPluginLoader makes. */
    private fun lockerRows(rows: MutableStateFlow<List<LockerEntry>>): LockerEntryRealDao = Proxy.newProxyInstance(
        LockerEntryRealDao::class.java.classLoader,
        arrayOf(LockerEntryRealDao::class.java),
    ) { _, method, args ->
        when {
            method.name == "getPluginEntriesFlow" && args.isNullOrEmpty() -> rows
            method.name == "toString" -> "locker rows"
            else -> throw UnsupportedOperationException("LockerEntryRealDao.${method.name}")
        }
    } as LockerEntryRealDao

    private suspend fun awaitCondition(what: String, condition: () -> Boolean) {
        withTimeout(TIMEOUT) { while (!condition()) delay(20) }
        assertTrue(condition(), what)
    }

    @Test
    fun aLockerPluginLoadsOnlyWhilePluginsAreOn() = runBlocking<Unit> {
        val config = MutableStateFlow(LibPebbleConfig(watchConfig = WatchConfig(enablePlugins = false)))
        val watchConfig = WatchConfigFlow(config)
        // Not gated itself, so only the loader's switch is under test.
        val registry = PluginRegistry(emptySet(), MapSettings())
        val uuid = Uuid.random()
        val rows = MutableStateFlow(listOf(testLockerEntry(uuid).copy(pluginManifest = manifestJson, manifestVersion = 2)))
        val scripts = object : AppFileReader {
            override suspend fun getAppFile(uuid: Uuid, name: String): String? = stocks(name)
        }
        LockerPluginLoader(
            registry, watchConfig, LibPebbleCoroutineScope(scope.coroutineContext), lockerRows(rows), scripts,
            factory(watchConfig, quotes(CopyOnWriteArrayList())),
        ).init()

        // Off from the start: the row is there, the plugin never is.
        delay(500)
        assertNull(registry.findPlugin(uuid.toString()), "loaded while plugins are off")

        config.value = LibPebbleConfig(watchConfig = WatchConfig(enablePlugins = true))
        awaitCondition("not loaded once plugins are on") { registry.findPlugin(uuid.toString()) is JsPlugin }

        config.value = LibPebbleConfig(watchConfig = WatchConfig(enablePlugins = false))
        awaitCondition("still registered after plugins went off") { registry.findPlugin(uuid.toString()) == null }
    }

    @Test
    fun refreshAllSourcesReReadsASubscriptionBeforeItsInterval() = runBlocking<Unit> {
        val requested = CopyOnWriteArrayList<String>()
        val config = WatchConfigFlow(MutableStateFlow(LibPebbleConfig()))
        val plugin = factory(config, quotes(requested)).create(Uuid.random(), "Stocks", manifest) { stocks(manifest.script) }
        // 60 s: a second read inside TIMEOUT can only come from the refresh.
        assertTrue(manifest.sources.single().suggestedRefreshIntervalSec > TIMEOUT.inWholeSeconds)

        val updates = Channel<SourceUpdate>(Channel.UNLIMITED)
        val subscription = scope.launch {
            plugin.observe("finance", "stock", properties = null, iconPixelSize = null, limit = null, prompt = false)
                .collect { updates.send(it) }
        }
        try {
            val first = withTimeout(TIMEOUT) { updates.receive() }
            assertIs<SourceUpdate.Data>(first, first.toString())
            assertEquals(1, requested.size)

            // The subscription waits on the refresh signal only once its answer is out: ask until it is.
            var second: SourceUpdate? = null
            withTimeout(TIMEOUT) {
                while (second == null) {
                    plugin.refreshAllSources()
                    delay(50)
                    second = updates.tryReceive().getOrNull()
                }
            }
            assertIs<SourceUpdate.Data>(second, second.toString())
            assertTrue(requested.size >= 2, "the source wasn't read again: $requested")
        } finally {
            subscription.cancel()
        }
    }

    private companion object {
        val TIMEOUT = 20.seconds
    }
}

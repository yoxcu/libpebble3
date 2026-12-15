package io.rebble.libpebblecommon.js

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
import io.rebble.libpebblecommon.WatchConfigFlow
import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.di.stub
import io.rebble.libpebblecommon.host.testJvmHost
import io.rebble.libpebblecommon.permissions.NetworkAccess
import io.rebble.libpebblecommon.permissions.PermissionDecision
import io.rebble.libpebblecommon.permissions.RunningApps
import io.rebble.libpebblecommon.plugin.JsPlugin
import io.rebble.libpebblecommon.plugin.PluginLogs
import io.rebble.libpebblecommon.plugin.PluginManifest
import io.rebble.libpebblecommon.plugin.PluginNetworkVerdict
import io.rebble.libpebblecommon.plugin.PluginRegistry
import io.rebble.libpebblecommon.plugin.PluginSources
import io.rebble.libpebblecommon.plugin.SourceUpdate
import io.rebble.libpebblecommon.plugin.files.FakePluginFileSystem
import io.rebble.libpebblecommon.plugin.files.PluginFileAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * The JVM [JsEngine] under upstream's real plugin host ([JsPlugin]: PLUGIN_HOST_JS, FETCH_JS,
 * localStorage, the XHR manager) with an unmodified example plugin (upstream's `test-apps/stocks`,
 * kept in `resources/js/stocks` since upstream moved its plugins out of the tree in d3e41414), and
 * the engine's own guarantees: one host method, JSON-shaped arguments, no way out to the JVM.
 */
class JsEngineTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tempDir = Files.createTempDirectory("stoandl-jsengine")
    private val realHome = System.getProperty("user.home")
    private val engines = mutableListOf<JsEngine>()
    private val lenientJson = Json { ignoreUnknownKeys = true }

    // localStorage lives under stoandlConfigDir(); keep it off the real ~/.config/stoandl.
    @BeforeTest
    fun isolateConfigDir() {
        System.setProperty("user.home", tempDir.toString())
    }

    @AfterTest
    fun tearDown() {
        runBlocking { engines.forEach { it.stop() } }
        scope.cancel()
        System.setProperty("user.home", realHome)
        tempDir.toFile().deleteRecursively()
    }

    /** Records what JS hands the host, and answers `echo` with its first argument. */
    private class Probe : JsEngineInterface {
        val calls = CopyOnWriteArrayList<Pair<String, List<Any?>>>()
        val reported = CompletableDeferred<List<Any?>>()
        override val name = "probe"
        override val methods = listOf("report", "echo", "fail")
        override fun dispatch(method: String, args: List<Any?>): Any? {
            calls += method to args
            return when (method) {
                "report" -> { reported.complete(args); null }
                "echo" -> args.firstOrNull()
                else -> error("host refused")
            }
        }
    }

    private suspend fun engineWith(vararg interfaces: JsEngineInterface, name: String = "test") =
        JsEngine(AppContext(testJvmHost()), scope, name, interfaces.toList()).also {
            engines += it
            it.start()
        }

    /** A file of the stocks plugin, as upstream last shipped it in `test-apps/stocks` (d3e41414^). */
    private fun stocks(name: String): String =
        requireNotNull(JsEngineTest::class.java.getResource("/js/stocks/$name")) { "no stocks/$name" }.readText()

    @Test
    fun stocksPluginServesItsSource() = runBlocking<Unit> {
        // The plugin as upstream shipped it, not a rewrite: whatever the host does next, this runs it.
        val manifest = lenientJson.decodeFromString(
            PluginManifest.serializer(),
            Json.parseToJsonElement(stocks("package.json"))
                .jsonObject["pebble"]!!.jsonObject["plugin"].toString(),
        )
        val requested = CopyOnWriteArrayList<String>()
        val yahoo = HttpClient(MockEngine { request ->
            requested += request.url.toString()
            respond(
                """{"chart":{"result":[{"meta":{"symbol":"^GSPC","shortName":"S&P 500","currency":"USD",""" +
                    """"regularMarketPrice":5123.4,"previousClose":5100}}]}}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }) { install(WebSockets) }
        val config = WatchConfigFlow(MutableStateFlow(LibPebbleConfig()))
        val permissions = testPermissions(config)
        val timeline = RemoteTimelineEmulator(config, Json, stub(), stub(), stub(), permissions, LibPebbleStringsFlow(MutableStateFlow(LibPebbleStrings())))
        val files = FakePluginFileSystem()
        val plugin = JsPlugin(
            pluginUuid = Uuid.random(),
            name = "Stocks",
            manifest = manifest,
            script = { stocks(manifest.script) },
            appContext = AppContext(testJvmHost()),
            scope = scope,
            httpClient = yahoo,
            httpInterceptorManager = HttpInterceptorManager(timeline, InjectedPKJSHttpInterceptors(emptyList()), NoUsage),
            networkAccess = { NetworkAccess { _, _ -> PluginNetworkVerdict.Allowed } },
            queryPermission = { PermissionDecision.Granted },
            runningApps = RunningApps(NoWatches),
            fileAccess = PluginFileAccess(permissions, testPermissionDao(), files),
            fileSystem = files,
            logs = PluginLogs(),
            dataUsage = NoUsage,
            // Nothing else serves a source: a read of another plugin's answers "unavailable".
            otherSources = PluginSources(PluginRegistry(emptySet(), MapSettings()), { null }, { _, key -> listOf(key) }) { _, _, _ ->
                emptyFlow()
            },
            timeline = timeline,
        )

        val update = withTimeout(TIMEOUT) {
            plugin.observe("finance", "stock", properties = null, iconPixelSize = null, limit = null, prompt = false).first()
        }
        val envelope = assertIs<SourceUpdate.Data>(update, update.toString()).envelope

        assertEquals(listOf("^GSPC"), envelope.instances.map { it.instanceId })
        val price = envelope.instances.single().properties.getValue("price")
        assertEquals("$5123.40  +0.46%", price.getValue("longText").jsonObject["text"]!!.jsonPrimitive.content)
        assertTrue(requested.single().startsWith("https://query1.finance.yahoo.com/v8/finance/chart/%5EGSPC"))
    }

    @Test
    fun onlyTheDispatcherIsReachable() = runBlocking<Unit> {
        val probe = Probe()
        val engine = engineWith(probe)
        engine.eval(
            """
            function attempt(f) { try { return String(f()); } catch (e) { return 'blocked'; } }
            probe.report(
              typeof __jsEngineDispatch.getClass,
              typeof __jsEngineDispatch.hashCode,
              attempt(function () { return __jsEngineDispatch.getClass().getClassLoader(); }),
              typeof Java,
              attempt(function () { return Java.type('java.lang.Runtime'); }),
              typeof Packages, typeof print, typeof load, typeof Graal, typeof Polyglot,
              typeof setTimeout
            );
            """.trimIndent()
        )
        assertEquals(
            listOf(
                "undefined", "undefined", "blocked", "undefined", "blocked",
                "undefined", "undefined", "undefined", "undefined", "undefined", "undefined",
            ),
            withTimeout(TIMEOUT) { probe.reported.await() },
        )
    }

    @Test
    fun argumentsAndResultsCrossAsJson() = runBlocking<Unit> {
        val probe = Probe()
        val engine = engineWith(probe)
        engine.eval(
            """
            var caught;
            try { probe.fail(); } catch (e) { caught = e instanceof Error ? e.message : 'not an Error'; }
            probe.report(1, 2.5, 'two', true, null, { a: [1] }, probe.echo(3) + 1, probe.echo('s'), caught);
            """.trimIndent()
        )
        assertEquals(
            listOf(1.0, 2.5, "two", true, null, """{"a":[1]}""", 4.0, "s", "host refused"),
            withTimeout(TIMEOUT) { probe.reported.await() },
        )
    }

    @Test
    fun cryptoFillsFromSecureRandom() = runBlocking<Unit> {
        val probe = Probe()
        val engine = engineWith(probe)
        engine.eval(
            """
            var a = new Uint8Array(32), b = new Uint32Array(4);
            var same = crypto.getRandomValues(a) === a;
            crypto.getRandomValues(b);
            var tooBig;
            try { crypto.getRandomValues(new Uint8Array(65537)); } catch (e) { tooBig = e.name; }
            probe.report(same, Array.prototype.some.call(a, function (x) { return x !== 0; }),
              Array.prototype.some.call(b, function (x) { return x !== 0; }), tooBig);
            """.trimIndent()
        )
        assertEquals(listOf(true, true, true, "RangeError"), withTimeout(TIMEOUT) { probe.reported.await() })
    }

    @Test
    fun stopCancelsAStuckScript() = runBlocking<Unit> {
        val engine = engineWith(name = "stuck")
        val looping = scope.async { engine.eval("while (true) {}") }
        delay(200)
        withTimeout(TIMEOUT) { engine.stop() }
        withTimeout(TIMEOUT) { looping.await() }
        fun alive() = Thread.getAllStackTraces().keys.any { it.name == "JsEngine-stuck" && it.isAlive }
        withTimeout(TIMEOUT) { while (alive()) delay(20) }
    }

    private companion object {
        // Generous: a cold GraalJS engine in interpreter mode on a busy host.
        val TIMEOUT = 20.seconds
    }
}

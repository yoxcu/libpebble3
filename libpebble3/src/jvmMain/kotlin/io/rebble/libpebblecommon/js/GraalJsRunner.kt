package io.rebble.libpebblecommon.js

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.rebble.libpebblecommon.NotificationConfigFlow
import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.database.entity.LockerEntry
import io.rebble.libpebblecommon.js.JsEngine.Companion.proxyJs
import io.rebble.libpebblecommon.metadata.pbw.appinfo.PbwAppInfo
import io.rebble.libpebblecommon.permissions.AppPermissions
import io.rebble.libpebblecommon.permissions.DataUsageRecorder
import io.rebble.libpebblecommon.permissions.NetworkAccess
import io.rebble.libpebblecommon.permissions.NetworkGate
import io.rebble.libpebblecommon.plugin.PluginClient
import io.rebble.libpebblecommon.plugin.PluginRegistry
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds
import org.graalvm.polyglot.Context as GraalContext
import org.graalvm.polyglot.HostAccess
import org.graalvm.polyglot.PolyglotException
import org.graalvm.polyglot.Source
import java.lang.reflect.Modifier

/**
 * PKJS on GraalJS: the JVM counterpart of Android's `WebViewJsRunner` and iOS's
 * `JavascriptCoreJsRunner`, built by [io.rebble.libpebblecommon.di.pkjsPlatformModule] from the
 * same parameters. XHR goes through [JvmXMLHTTPRequestManager] (the JDK client, per session),
 * WebSocket through upstream's shared [WebSocketManager] on the graph's [httpClient], both gated by
 * the app's [networkAccess] and counted in [dataUsage].
 */
internal class GraalJsRunner(
    private val appContext: AppContext,
    private val jsTokenUtil: JsTokenUtil,
    device: CompanionAppDevice,
    private val scope: CoroutineScope,
    appInfo: PbwAppInfo,
    lockerEntry: LockerEntry,
    jsPath: Path,
    urlOpenRequests: Channel<String>,
    private val logMessages: Channel<String>,
    private val remoteTimelineEmulator: RemoteTimelineEmulator,
    private val httpInterceptorManager: HttpInterceptorManager,
    private val notificationConfigFlow: NotificationConfigFlow,
    private val pluginRegistry: PluginRegistry,
    private val permissions: AppPermissions,
    private val pluginClient: PluginClient,
    httpClient: HttpClient,
    private val dataUsage: DataUsageRecorder,
) : JsRunner(appInfo, lockerEntry, jsPath, device, urlOpenRequests) {

    override val networkAccess: NetworkAccess = NetworkGate(permissions, appInfo.shortName, Uuid.parse(appInfo.uuid))

    private val jsExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(null, r, "JSRunner-${appInfo.uuid}", 4 * 1024 * 1024)
    }
    @OptIn(DelicateCoroutinesApi::class)
    private val jsThread = jsExecutor.asCoroutineDispatcher()
    private val jsScope = scope + jsThread

    @Volatile private var jsContext: GraalContext? = null
    /** Kept to close its HttpClient in [stop]. */
    @Volatile private var xhrManager: JvmXMLHTTPRequestManager? = null
    private val logger = Logger.withTag("GraalJsRunner-${appInfo.longName}")

    /**
     * What [webSockets] evaluates, in order, on the JS thread (it calls back from the socket's
     * coroutine): open before message before close, as Android queues them for its WebView.
     */
    private val nativeEvals = Channel<String>(Channel.UNLIMITED)
    @Volatile private var nativeEvalJob: Job? = null
    private val webSockets = WebSocketManager(
        scope, { js -> nativeEvals.trySend(js) }, httpClient, Uuid.parse(appInfo.uuid), networkAccess, dataUsage,
    )

    private val evalFn: (String) -> Unit = { js ->
        try {
            jsContext?.eval("js", js)
        } catch (e: PolyglotException) {
            if (!e.isInterrupted && !e.isCancelled) logger.e(e) { "JS callback error: ${e.message}" }
        } catch (e: IllegalStateException) {
            // Closed under us by stop()'s cancel fallback.
            if (jsContext != null) throw e
        }
    }

    override suspend fun start() {
        withContext(jsThread) {
            val ctx = GraalEngines.contextBuilder(PKJS_HOST_ACCESS)
                .allowHostClassLookup { _ -> false }
                .build()
            jsContext = ctx

            val bindings = ctx.getBindings("js")
            val xhrManager = JvmXMLHTTPRequestManager(jsScope, jsThread, evalFn, appInfo, networkAccess, dataUsage)
            this@GraalJsRunner.xhrManager = xhrManager
            val timeoutManager = JvmJSTimeout(jsScope, jsThread, evalFn)
            val pkjsIface = JvmPKJSInterface(this@GraalJsRunner, device, remoteTimelineEmulator, jsTokenUtil)
            val privatePkjsIface = JvmPrivatePKJSInterface(
                this@GraalJsRunner, device, jsScope,
                _outgoingAppMessages, logMessages, jsTokenUtil,
                remoteTimelineEmulator, httpInterceptorManager, notificationConfigFlow, pluginRegistry,
                permissions, pluginClient,
            )
            val localStorage = GraalJSLocalStorageInterface(appInfo.uuid, appContext)

            bindings.putMember("_pebblePublicNative", pkjsIface)
            bindings.putMember("_Pebble", privatePkjsIface)
            bindings.putMember("_XMLHTTPRequestManager", xhrManager)
            bindings.putMember("_Timeout", timeoutManager)
            bindings.putMember("_PebbleGeo", GraalGeolocationInterface(jsScope, this@GraalJsRunner))
            bindings.putMember("localStorage", localStorage)
            // Reaches only the JsEngineInterfaces listed here, through their proxy (JsEngine's own).
            bindings.putMember(JsEngine.DISPATCH_NAMESPACE, JsEngineDispatcher(listOf(webSockets), logger))

            SHIMS.forEach(ctx::eval)
            // After base64.js (binary frames cross as base64). The engine caches the parse by content.
            ctx.eval(jsSource("websocket.js", webSockets.proxyJs() + WEBSOCKET_JS))
            nativeEvalJob = jsScope.launch { for (js in nativeEvals) evalFn(js) }
        }
        loadAppJs(jsPath.toString())
    }

    override suspend fun loadAppJs(jsUrl: String) {
        withContext(jsThread) {
            val ctx = jsContext ?: return@withContext
            val content = SystemFileSystem.source(Path(jsUrl)).buffered().use { it.readString() }
            try {
                ctx.eval("js", content)
            } catch (e: PolyglotException) {
                logger.e(e) { "Error loading app JS: ${e.message}" }
            }
        }
        signalReady()
    }

    override suspend fun eval(js: String) {
        withContext(jsThread) {
            val ctx = jsContext ?: return@withContext
            try {
                ctx.eval("js", js)
            } catch (e: PolyglotException) {
                if (e.isInterrupted) logger.i { "JS execution interrupted" }
                else logger.e(e) { "JS eval error: ${e.message}" }
            }
        }
    }

    override suspend fun signalShowConfiguration() {
        val ctx = jsContext ?: return
        val watchdog = scope.launch {
            delay(30_000)
            logger.w { "signalShowConfiguration taking >30s, interrupting JS" }
            try { ctx.interrupt(java.time.Duration.ofSeconds(5)) } catch (_: Exception) {}
        }
        try {
            eval("signalShowConfiguration()")
        } finally {
            watchdog.cancel()
        }
    }

    override suspend fun evalWithResult(js: String): Any? = withContext(jsThread) {
        val ctx = jsContext ?: return@withContext null
        try {
            val v = ctx.eval("js", js)
            when {
                v.isNull -> null
                v.isString -> v.asString()
                v.isBoolean -> v.asBoolean()
                v.fitsInLong() -> v.asLong()
                v.isNumber -> v.asDouble()
                else -> v
            }
        } catch (e: PolyglotException) {
            logger.e(e) { "evalWithResult error: ${e.message}" }
            null
        }
    }

    /**
     * [s] as a JS string literal (or `null`). JSON-encoded, never hand-escaped: a raw newline or
     * control char inside a hand-quoted literal is a silent SyntaxError and the callback never fires.
     */
    private fun jsStringArg(s: String?): String = Json.encodeToString(s)

    override suspend fun signalNewAppMessageData(data: String?): Boolean {
        eval("signalNewAppMessageData(${jsStringArg(data)})")
        return true
    }

    override suspend fun signalReady(): Unit = eval("signalReady()")

    /** [json] as a JS string, which startup.js parses (and whose base64 `data` it turns into an ArrayBuffer). */
    override suspend fun signalAudioStream(json: String): Unit = eval("signalAudioStream(${jsStringArg(json)})")

    override suspend fun signalWebviewClosed(data: String?): Unit =
        eval("signalWebviewClosedEvent(${jsStringArg(data)})")

    override suspend fun signalInterceptResponse(callbackId: String, result: InterceptResponse) {
        val json = buildJsonObject {
            put("callbackId", callbackId)
            put("response", result.result)
            put("status", result.status)
        }
        // A raw object literal, not a quoted string: startup.js reads the fields directly.
        eval("signalInterceptResponse($json)")
    }

    override suspend fun signalTimelineToken(callId: String, token: String) {
        val json = buildJsonObject {
            put("callId", callId)
            put("userToken", token)
        }
        eval("signalTimelineTokenSuccess(${jsStringArg(json.toString())})")
    }

    override suspend fun signalTimelineTokenFail(callId: String) {
        val json = buildJsonObject { put("callId", callId) }
        eval("signalTimelineTokenFailure(${jsStringArg(json.toString())})")
    }

    /**
     * [json] is already JSON; it goes through [jsStringArg] + `JSON.parse` rather than being
     * spliced in raw (as Android/iOS do), so a malformed payload is a parse error, not code.
     */
    override suspend fun signalConfigMessage(requestId: Int, json: String): Unit =
        eval("signalConfigMessageEvent($requestId, JSON.parse(${jsStringArg(json)}))")

    override fun debugForceGC() { /* GraalJS does not expose GC control */ }

    override suspend fun stop() {
        _readyState.value = false
        // NonCancellable, as on Android: stop() is often called from an already-cancelled
        // connection scope (watch disconnect), and withContext would then throw before closing
        // the context, leaking it and its non-daemon JS thread.
        withContext(NonCancellable) {
            try {
                // Close on the JS thread, after any callback already queued there. Awaited through a
                // deferred, not withContext(jsThread), which waits out a busy JS thread whatever the
                // timeout; bounded, since app JS stuck in a synchronous loop would otherwise hold this
                // NonCancellable stop() (and the app switch or disconnect behind it) forever.
                val closedOnJsThread = CompletableDeferred<Unit>()
                jsExecutor.execute {
                    closedOnJsThread.completeWith(runCatching { closeContext(cancelIfExecuting = false) })
                }
                if (withTimeoutOrNull(STOP_TIMEOUT) { closedOnJsThread.await() } == null) {
                    logger.w { "JS thread still busy after $STOP_TIMEOUT; cancelling the running script" }
                    closeContext(cancelIfExecuting = true)
                }
            } catch (e: Exception) {
                logger.e(e) { "Error closing Graal context" }
            } finally {
                // Always, even if closing failed: the non-daemon JS thread must not outlive the app, nor the
                // XHR client's selector thread (a wakeup every 3 s) the session, nor a socket.
                nativeEvalJob?.cancel()
                nativeEvals.close()
                webSockets.close()
                xhrManager?.close()
                jsThread.close()
                jsExecutor.shutdown()
            }
        }
    }

    /**
     * Takes the context exactly once, so the JS-thread close and the timeout fallback never both
     * close it. `close(cancelIfExecuting = true)` may be called from any thread.
     */
    private fun closeContext(cancelIfExecuting: Boolean) {
        val ctx = synchronized(this) { jsContext.also { jsContext = null } } ?: return
        ctx.close(cancelIfExecuting)
    }

    private companion object {
        val STOP_TIMEOUT = 5.seconds

        /**
         * The shims every session runs before the app's JS, in order. Built once: the engine caches
         * a parse per [Source], so only the first session on it parses them.
         */
        val SHIMS: List<Source> by lazy {
            listOf(
                jsSource("bootstrap.js", BOOTSTRAP_JS),
                // atob/btoa: browser APIs GraalJS lacks, as on iOS (plugin sources hand bitmaps over as base64).
                jsSource("base64.js", BASE64_JS),
                resourceSource("JSTimeout.js"),
                resourceSource("XMLHTTPRequest.js"),
                resourceSource("startup.js"),
            )
        }

        fun jsSource(name: String, js: String): Source = Source.newBuilder("js", js, name).buildLiteral()

        fun resourceSource(name: String): Source {
            val content = GraalJsRunner::class.java.getResourceAsStream("/pkjs/$name")
                ?.bufferedReader()?.use { it.readText() }
                ?: error("JS resource not found: /pkjs/$name")
            return jsSource(name, content)
        }
    }
}

/**
 * JVM `navigator.geolocation` bridge, symmetric with Android's `WebViewGeolocationInterface` and
 * iOS's `JSCGeolocationInterface`: the shared [GeolocationInterface] does all the work (callback-id
 * bookkeeping, permission check, dispatching results back into the JS context via `_PebbleGeoCB`),
 * delegating the actual fix to the Koin-bound `SystemGeolocation`, which the JVM host supplies
 * (stoandl: GeoClue).
 *
 * Which of its methods JS may call is listed in [PKJS_HOST_API] (Android's `@JavascriptInterface`).
 */
internal class GraalGeolocationInterface(
    scope: CoroutineScope,
    jsRunner: JsRunner,
) : GeolocationInterface(scope, jsRunner::eval, Uuid.parse(jsRunner.appInfo.uuid))

/**
 * The host members PKJS may use on each object [GraalJsRunner.start] binds: exactly what the JVM
 * shims (BOOTSTRAP_JS, startup.js, XMLHTTPRequest.js, JSTimeout.js, the WebSocket proxy) call, plus the Storage API app
 * JS calls on `localStorage` directly. The JVM counterpart of Android's `@JavascriptInterface` and
 * iOS's interface maps. `HostAccess.ALL` exposed every public member instead, `getClass()` included,
 * and through it the class loader and reflection (and `_PebbleGeo.getKoin()`, the whole DI graph):
 * any watchapp's JS could run arbitrary code as the daemon's user.
 */
private val PKJS_HOST_API: Map<Class<*>, Set<String>> = mapOf(
    JvmPKJSInterface::class.java to setOf(
        "showSimpleNotificationOnPebble", "getAccountToken", "getWatchToken", "openURL", "showToast",
    ),
    JvmPrivatePKJSInterface::class.java to setOf(
        "onConsoleLog", "onError", "onUnhandledRejection", "privateFnConfirmReadySignal",
        "sendAppMessageString", "getTimelineTokenAsync", "getActivePebbleWatchInfo",
        "insertTimelinePin", "deleteTimelinePin", "subscribeToSource", "unsubscribeSource",
        "enumeratePlugins", "invokeAction", "configMessageReply", "sendConfigMessage",
        "shouldIntercept", "onIntercepted", "queryPermission",
    ),
    JvmXMLHTTPRequestManager::class.java to setOf("getXHRInstanceID", "open", "setRequestHeader", "send", "abort"),
    JvmJSTimeout::class.java to setOf("setTimeout", "clearTimeout", "setInterval", "clearInterval"),
    GraalGeolocationInterface::class.java to setOf(
        "getRequestCallbackID", "getWatchCallbackID", "getCurrentPosition", "watchPosition", "clearWatch",
    ),
    GraalJSLocalStorageInterface::class.java to setOf("getItem", "setItem", "removeItem", "clear", "key"),
    // `__jsEngineDispatch`: the WebSocket proxy's one way out, as in a plugin's JsEngine.
    JsEngineDispatcher::class.java to setOf("dispatch"),
)

private val PKJS_HOST_ACCESS: HostAccess by lazy {
    val builder = HostAccess.newBuilder()
    PKJS_HOST_API.forEach { (type, names) ->
        val methods = type.methods.filter { it.name in names && !Modifier.isStatic(it.modifiers) }
        // Fail at the first PKJS start, not with a silent "not a function" in some app's JS.
        val missing = names - methods.map { it.name }.toSet()
        check(missing.isEmpty()) { "PKJS host API: ${type.simpleName} has no public $missing" }
        methods.forEach { builder.allowAccess(it) }
    }
    // Storage.length, kept current by JSLocalStorageInterface.setLength().
    builder.allowAccess(GraalJSLocalStorageInterface::class.java.getField("length"))
    builder.build()
}

private val BOOTSTRAP_JS = """
var console = {
    log:function(){},warn:function(){},error:function(){},
    info:function(){},debug:function(){},trace:function(){},assert:function(){}
};
var navigator = { language: 'en-US', geolocation: {} };
var Pebble = {
    showSimpleNotificationOnPebble: function(t,n) { _pebblePublicNative.showSimpleNotificationOnPebble(t,n); },
    getAccountToken: function() { return _pebblePublicNative.getAccountToken(); },
    getWatchToken:   function() { return _pebblePublicNative.getWatchToken(); },
    openURL:         function(url) { return _pebblePublicNative.openURL(url); },
    showToast:       function(toast) { _pebblePublicNative.showToast(toast); }
};
""".trimIndent()

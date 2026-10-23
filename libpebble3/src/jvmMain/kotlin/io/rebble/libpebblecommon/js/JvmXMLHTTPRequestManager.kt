package io.rebble.libpebblecommon.js

import co.touchlab.kermit.Logger
import io.rebble.libpebblecommon.metadata.pbw.appinfo.PbwAppInfo
import io.rebble.libpebblecommon.permissions.NetworkAccess
import io.rebble.libpebblecommon.plugin.PluginNetworkVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

class JvmXMLHTTPRequestManager(
    private val scope: CoroutineScope,
    private val jsThread: ExecutorCoroutineDispatcher,
    private val evalFn: (String) -> Unit,
    appInfo: PbwAppInfo,
    /** The app's network permission, as commonMain's XMLHTTPRequestManager checks it. */
    private val networkAccess: NetworkAccess,
) {
    private val logger = Logger.withTag("JvmXHR-${appInfo.longName}")
    private val idCounter = AtomicInteger(0)

    private data class RequestState(
        val method: String = "GET",
        val url: String = "",
        val headers: MutableMap<String, String> = mutableMapOf(),
    )

    // Per instance, for the XHR's lifetime: an app may reuse one XMLHttpRequest (open, send,
    // open, send ...), as browsers, Android and upstream's shared manager allow.
    private val pending = ConcurrentHashMap<Int, RequestState>()
    private val jobs = ConcurrentHashMap<Int, Job>()

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(CONNECT_TIMEOUT.toJavaDuration())
        .build()

    fun getXHRInstanceID(): Int {
        val id = idCounter.incrementAndGet()
        pending[id] = RequestState()
        return id
    }

    fun open(instanceId: Int, method: String, url: String, async: Boolean, user: String, password: String) {
        // Like a browser, open() starts a fresh request: the previous request's headers don't carry over.
        val headers = mutableMapOf<String, String>()
        if (user.isNotEmpty()) {
            val creds = Base64.getEncoder().encodeToString("$user:$password".toByteArray())
            headers["Authorization"] = "Basic $creds"
        }
        pending[instanceId] = RequestState(method = method, url = url, headers = headers)
    }

    fun setRequestHeader(instanceId: Int, header: String, value: String) {
        pending[instanceId]?.headers?.set(header, value)
    }

    /** [timeoutMs] is the app's `xhr.timeout`: the whole request's deadline when > 0, else [DEFAULT_TIMEOUT]. */
    fun send(instanceId: Int, responseType: String, body: String?, timeoutMs: Double) {
        val opened = pending[instanceId] ?: return
        // Snapshot: a reuse's setRequestHeader() must not touch this request's headers mid-flight.
        val state = opened.copy(headers = opened.headers.toMutableMap())
        val timeout = if (timeoutMs > 0) timeoutMs.milliseconds else DEFAULT_TIMEOUT
        // Started once it is in [jobs], so a request that ends at once still finds its own entry to remove.
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                // As upstream's manager: without waiting for an answer, so a first request to an
                // unapproved host fails and leaves a request for the user. A no-op (http/https/ws/wss
                // only) until plugins are enabled.
                val verdict = networkAccess.check(state.url, wait = false)
                if (verdict is PluginNetworkVerdict.Denied) {
                    logger.w { "XHR $instanceId blocked: ${verdict.reason}" }
                    dispatchError(instanceId)
                    return@launch
                }
                val bodyPublisher = if (body != null && body.isNotEmpty())
                    HttpRequest.BodyPublishers.ofString(body)
                else
                    HttpRequest.BodyPublishers.noBody()

                val builder = HttpRequest.newBuilder()
                    .uri(URI.create(state.url))
                    .method(state.method, bodyPublisher)
                state.headers.forEach { (k, v) -> builder.header(k, v) }
                // A browser owns Accept-Encoding and decodes the reply; some APIs refuse clients that don't
                // accept compression (Brightsky's /radar answers 400).
                builder.setHeader("Accept-Encoding", "gzip")

                // Interruptible, so abort() and the session's end (its scope cancelled) stop a request that
                // blocks on a dead link and close its connection, and the deadline covers the body too
                // (HttpRequest.timeout() ends at the response headers).
                val request = builder.build()
                val response = withTimeoutOrNull(timeout) {
                    runInterruptible { httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray()) }
                }
                if (response == null) {
                    logger.w { "XHR $instanceId to ${hostOf(state.url)} timed out after ${timeout.inWholeMilliseconds} ms" }
                    dispatchFailure(instanceId, "timeout")
                    return@launch
                }
                val bytes = if (response.headers().firstValue("Content-Encoding").orElse("").equals("gzip", ignoreCase = true))
                    GZIPInputStream(response.body().inputStream()).use { it.readBytes() }
                else
                    response.body()

                val responseBody = when (responseType) {
                    "arraybuffer" -> Base64.getEncoder().encodeToString(bytes)
                    else -> String(bytes, Charsets.UTF_8)
                }
                val headersJson = buildJsonObject {
                    response.headers().map().entries.forEach { (k, v) ->
                        put(k.lowercase(), v.joinToString(", "))
                    }
                }.toString()
                val bodyJson = Json.encodeToString(responseBody)
                val status = response.statusCode()

                withContext(jsThread) {
                    evalFn("""(function(){
                        var xhr=XMLHttpRequest._instances.get($instanceId);
                        if(!xhr)return;
                        xhr.readyState=4;
                        xhr._onResponseComplete($headersJson,$status,'$status',$bodyJson);
                        xhr._dispatchEvent('readystatechange',{});
                        xhr._dispatchEvent('load',{});
                        xhr._dispatchEvent('loadend',{});
                    })();""")
                }
            } catch (e: CancellationException) {
                throw e // aborted: abort() reports it
            } catch (e: IOException) {
                // The network (offline, refused, reset, connect timeout): one line, and only the host, as
                // the query often carries a location or an API key. The stack (cause chain: TLS, proxy) is DEBUG.
                logger.w { "XHR $instanceId to ${hostOf(state.url)} failed: ${e::class.simpleName}: ${e.message}" }
                logger.d(e) { "XHR $instanceId failed" }
                dispatchError(instanceId)
            } catch (e: Exception) {
                logger.e(e) { "XHR failed for $instanceId: ${state.url}" }
                dispatchError(instanceId)
            } finally {
                // Only this request's entry: after an abort the app may already have sent the next one.
                jobs.remove(instanceId, coroutineContext.job)
            }
        }
        jobs[instanceId] = job
        job.start()
    }

    private suspend fun dispatchError(instanceId: Int) = dispatchFailure(instanceId, "error")

    /** Ends a request without a response: [type] (`error` or `timeout`), then `loadend`. */
    private suspend fun dispatchFailure(instanceId: Int, type: String) = withContext(jsThread) {
        evalFn("""(function(){
            var xhr=XMLHttpRequest._instances.get($instanceId);
            if(!xhr)return;
            xhr._dispatchEvent('$type',{type:'$type'});
            xhr._dispatchEvent('loadend',{});
        })();""")
    }

    private fun hostOf(url: String): String = runCatching { URI(url).host }.getOrNull() ?: "?"

    fun abort(instanceId: Int) {
        jobs.remove(instanceId)?.cancel()
        pending.remove(instanceId)
        scope.launch(jsThread) {
            evalFn("""(function(){
                var xhr=XMLHttpRequest._instances.get($instanceId);
                if(xhr){xhr._dispatchEvent('abort',{type:'abort'});xhr._dispatchEvent('loadend',{});}
            })();""")
        }
    }

    /**
     * Ends the session's requests and its client, from [GraalJsRunner.stop]. A JDK HttpClient's selector thread
     * wakes every 3 s while idle and would outlive the session until GC. A request after this fails at once
     * (IOException: closed), in an `error` event.
     */
    fun close() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        pending.clear()
        httpClient.shutdownNow()
    }

    private companion object {
        val CONNECT_TIMEOUT: Duration = 15.seconds
        /** For an app that sets no `xhr.timeout` (a browser waits forever): a request stalled on a dead
         *  link still ends, in an event the app handles. */
        val DEFAULT_TIMEOUT: Duration = 60.seconds
    }
}

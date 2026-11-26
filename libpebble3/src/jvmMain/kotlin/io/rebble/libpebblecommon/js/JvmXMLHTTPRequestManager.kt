package io.rebble.libpebblecommon.js

import co.touchlab.kermit.Logger
import io.rebble.libpebblecommon.metadata.pbw.appinfo.PbwAppInfo
import io.rebble.libpebblecommon.permissions.DataUsageRecorder
import io.rebble.libpebblecommon.permissions.NetworkAccess
import io.rebble.libpebblecommon.permissions.requestBytes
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
import kotlin.uuid.Uuid

/**
 * PKJS's `XMLHttpRequest` on the JDK client, one per session (closed with it). Checks the app's
 * network permission as upstream's shared XMLHTTPRequestManager does: the URL, the `Host` header,
 * and every redirect hop as if it were the first request ([nextRedirectHop]); counts each request
 * in [dataUsage] by the same measure.
 */
internal class JvmXMLHTTPRequestManager(
    private val scope: CoroutineScope,
    private val jsThread: ExecutorCoroutineDispatcher,
    private val evalFn: (String) -> Unit,
    appInfo: PbwAppInfo,
    /** The app's network permission, as commonMain's XMLHTTPRequestManager checks it. */
    private val networkAccess: NetworkAccess,
    private val dataUsage: DataUsageRecorder,
) {
    private val logger = Logger.withTag("JvmXHR-${appInfo.longName}")
    private val appUuid = Uuid.parse(appInfo.uuid)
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

    // NEVER: redirects are followed by hand ([fetch]), so each hop is checked before it is dialled.
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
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
            // Set once the request is let out: what it sent, and what came back over every hop so far.
            var sentBytes: Long? = null
            var receivedBytes = 0L
            fun recordUsage() {
                sentBytes?.let { dataUsage.record(appUuid, state.url, it, receivedBytes, requests = 1) }
            }
            try {
                // As upstream's manager: without waiting for an answer, so a first request to an
                // unapproved host fails and leaves a request for the user.
                val verdict = checkAccess(state.url, state.headers)
                if (verdict is PluginNetworkVerdict.Denied) {
                    logger.w { "XHR $instanceId blocked: ${verdict.reason}" }
                    dispatchError(instanceId)
                    return@launch
                }
                sentBytes = requestBytes(state.method, state.url, state.headers, body?.toByteArray()?.size?.toLong() ?: 0)

                // Interruptible, so abort() and the session's end (its scope cancelled) stop a request that
                // blocks on a dead link and close its connection, and the deadline covers the body and every
                // redirect too (HttpRequest.timeout() ends at the response headers).
                val response = withTimeoutOrNull(timeout) { fetch(state, body) { receivedBytes += it } }
                if (response == null) {
                    logger.w { "XHR $instanceId to ${hostOf(state.url)} timed out after ${timeout.inWholeMilliseconds} ms" }
                    recordUsage()
                    dispatchFailure(instanceId, "timeout")
                    return@launch
                }
                recordUsage()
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
                recordUsage()
                throw e // aborted: abort() reports it
            } catch (e: RedirectDeniedException) {
                // Only the host: the query often carries a location or an API key.
                logger.w { "XHR $instanceId to ${hostOf(state.url)}: redirect blocked: ${e.message}" }
                recordUsage()
                dispatchError(instanceId)
            } catch (e: IOException) {
                // The network (offline, refused, reset, connect timeout): one line, and only the host, as
                // the query often carries a location or an API key. The stack (cause chain: TLS, proxy) is DEBUG.
                logger.w { "XHR $instanceId to ${hostOf(state.url)} failed: ${e::class.simpleName}: ${e.message}" }
                logger.d(e) { "XHR $instanceId failed" }
                recordUsage()
                dispatchError(instanceId)
            } catch (e: Exception) {
                logger.e(e) { "XHR failed for $instanceId: ${state.url}" }
                recordUsage()
                dispatchError(instanceId)
            } finally {
                // Only this request's entry: after an abort the app may already have sent the next one.
                jobs.remove(instanceId, coroutineContext.job)
            }
        }
        jobs[instanceId] = job
        job.start()
    }

    /** The URL, and the host the app names in a `Host` header, as upstream's manager checks both. */
    private suspend fun checkAccess(url: String, headers: Map<String, String>): PluginNetworkVerdict {
        val verdict = networkAccess.check(url, wait = false)
        if (verdict is PluginNetworkVerdict.Denied) return verdict
        val hostUrl = hostHeaderUrl(url, headers) ?: return verdict
        return networkAccess.check(hostUrl, wait = false)
    }

    /**
     * Sends [state], following redirects as the JDK's `Redirect.NORMAL` did before (a POST becomes a GET
     * on 301/302/303, 307/308 resend it), but checking each hop first, as upstream's
     * `requestCheckingRedirects` does: a denied hop is never dialled ([RedirectDeniedException]), an
     * https page is never followed to http (the redirect itself is the answer), and Authorization stays
     * with the origin. [received] gets each hop's body size as read off the wire.
     */
    private suspend fun fetch(state: RequestState, body: String?, received: (Int) -> Unit): HttpResponse<ByteArray> {
        val origin = URI.create(state.url)
        var hop = XhrHop(origin, state.method, body)
        var redirects = 0
        while (true) {
            val sameOrigin = hop.uri.rawAuthority.equals(origin.rawAuthority, ignoreCase = true)
            val request = buildRequest(hop, state.headers, keepAuthorization = sameOrigin)
            val response = runInterruptible { httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray()) }
            received(response.body().size)
            val next = nextRedirectHop(hop, response.statusCode(), response.headers().firstValue("Location").orElse(null))
                ?: return response
            if (redirects++ >= MAX_REDIRECTS) return response
            val verdict = checkAccess(next.uri.toString(), state.headers)
            if (verdict is PluginNetworkVerdict.Denied) throw RedirectDeniedException(verdict.reason)
            hop = next
        }
    }

    private fun buildRequest(hop: XhrHop, headers: Map<String, String>, keepAuthorization: Boolean): HttpRequest {
        val bodyPublisher = if (!hop.body.isNullOrEmpty())
            HttpRequest.BodyPublishers.ofString(hop.body)
        else
            HttpRequest.BodyPublishers.noBody()
        val builder = HttpRequest.newBuilder()
            .uri(hop.uri)
            .method(hop.method, bodyPublisher)
        headers.forEach { (k, v) ->
            val dropped = (!keepAuthorization && k.equals("Authorization", ignoreCase = true)) ||
                (hop.bodyDropped && k.startsWith("Content-", ignoreCase = true))
            if (!dropped) builder.header(k, v)
        }
        // A browser owns Accept-Encoding and decodes the reply; some APIs refuse clients that don't
        // accept compression (Brightsky's /radar answers 400).
        builder.setHeader("Accept-Encoding", "gzip")
        return builder.build()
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
        /** As upstream's redirect-checking loop (and a browser's). */
        const val MAX_REDIRECTS = 20
        val CONNECT_TIMEOUT: Duration = 15.seconds
        /** For an app that sets no `xhr.timeout` (a browser waits forever): a request stalled on a dead
         *  link still ends, in an event the app handles. */
        val DEFAULT_TIMEOUT: Duration = 60.seconds
    }
}

/** One request of a possibly redirected XHR; [bodyDropped]: a redirect turned it into a bodiless GET. */
internal data class XhrHop(
    val uri: URI,
    val method: String,
    val body: String?,
    val bodyDropped: Boolean = false,
)

private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)

/**
 * The request a redirect answer to [hop] leads to, or null when there is none to follow: not a
 * redirect, no usable `Location`, not http(s), or https to http (then the redirect is the answer).
 * Methods change as the JDK's `Redirect.NORMAL` (and a browser) change them: 303 makes a GET (HEAD
 * stays), 301/302 turn a POST into a GET, 307/308 keep method and body.
 */
internal fun nextRedirectHop(hop: XhrHop, status: Int, location: String?): XhrHop? {
    if (status !in REDIRECT_STATUSES || location.isNullOrBlank()) return null
    // URI.resolve drops the slash between an empty path and a relative reference.
    val base = if (hop.uri.rawPath.isNullOrEmpty()) hop.uri.resolve("/") else hop.uri
    val next = runCatching { URI(base.resolve(location.trim()).toString().substringBefore('#')) }.getOrNull()
        ?: return null
    val scheme = next.scheme?.lowercase()
    if ((scheme != "http" && scheme != "https") || next.host == null) return null
    if (hop.uri.scheme.equals("https", ignoreCase = true) && scheme == "http") return null
    val toGet = (status == 303 && !hop.method.equals("HEAD", ignoreCase = true)) ||
        ((status == 301 || status == 302) && hop.method.equals("POST", ignoreCase = true))
    return if (toGet) {
        XhrHop(next, "GET", null, bodyDropped = hop.bodyDropped || hop.body != null)
    } else {
        hop.copy(uri = next)
    }
}

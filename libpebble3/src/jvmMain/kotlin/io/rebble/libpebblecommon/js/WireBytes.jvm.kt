package io.rebble.libpebblecommon.js

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.HttpRequestBuilder

/**
 * The graph's shared client (firmware and locker downloads, plugin fetches, PKJS WebSockets) on Ktor CIO,
 * named explicitly rather than taken from whatever engine is on the host's classpath. CIO is what this
 * client resolved to before upstream made the engine an actual (the fork's jvmMain had no client engine,
 * the daemon ships CIO), and it starts no timer of its own while idle; the JDK engine would keep a
 * process-lifetime selector thread that wakes every 3 s while the host is awake once first used
 * (stoandl docs/deep-sleep.md). WebSockets as on Android (the CloudPebble proxy, PKJS).
 */
internal actual fun createHttpClient(): HttpClient = HttpClient(CIO) { install(WebSockets) }

/**
 * CIO doesn't unpack gzip on its own and no ContentEncoding plugin is installed, so the body read is
 * already the wire size (as with OkHttp on Android): nothing to measure.
 */
internal actual class WireBytes actual constructor() {
    actual fun tag(request: HttpRequestBuilder) {}

    actual fun take(): Long? = null
}

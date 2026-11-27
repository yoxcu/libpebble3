package io.rebble.libpebblecommon.connection.devconnection

import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.WatchConfig
import io.rebble.libpebblecommon.connection.CreatePlatformIdentifier
import io.rebble.libpebblecommon.connection.asPebbleBtClassicIdentifier
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.di.ConnectionScope
import io.rebble.libpebblecommon.di.ConnectionScopeProperties
import io.rebble.libpebblecommon.di.LibPebbleKoinComponent
import io.rebble.libpebblecommon.host.createJvmLibPebble
import io.rebble.libpebblecommon.host.testJvmHost
import io.rebble.libpebblecommon.metadata.WatchColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.koin.core.Koin
import java.io.File
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * stoandl: the LAN developer server binds 0.0.0.0:9000 with no auth. A start that fails must say so when
 * [DevConnectionManager.startDevConnection] returns (the daemon's CLI and GUI read it then), and must not
 * stay in [DevConnectionResumer]: the next link's [DevConnectionManager.init] would bring the server up
 * after the user was told it failed. Ktor's CIO reports the failed bind as a cancellation, which used to
 * leave the connection reading active with nothing listening. Built from the JVM graph the daemon uses, on
 * the real port 9000.
 */
class DevConnectionManagerTest {
    private val identifier = "AA:BB:CC:DD:EE:09".asPebbleBtClassicIdentifier()

    @Test
    fun aFailedBindIsReportedOnReturnAndNotResumed(): Unit = withDevConnection { koin, dev ->
        val resumer = koin.get<DevConnectionResumer>()
        ServerSocket().use { taken ->
            // Held by something else already is as good: the server can't bind either way.
            try {
                taken.bind(InetSocketAddress(DevConnectionServer.PORT))
            } catch (_: BindException) {
            }
            withTimeout(30.seconds) { dev.startDevConnection(forceLan = true) }
            assertNotNull(dev.devConnectionError.value, "a taken port must be reported when the start returns")
            assertFalse(identifier in resumer.active.value, "a failed connection stays armed for the next link")
            withTimeout(5.seconds) { dev.devConnectionActive.first { !it } }
        }
        // The next link (TransportConnector) calls init(): nothing to resume, so nothing starts (a start
        // would clear the error).
        dev.init()
        assertNotNull(dev.devConnectionError.value, "init started the failed connection again")
    }

    @Test
    fun aStartReturnsOnceTheServerListens(): Unit = withDevConnection { koin, dev ->
        assumeTrue("port ${DevConnectionServer.PORT} is in use on this host", portFree())
        withTimeout(30.seconds) { dev.startDevConnection(forceLan = true) }
        assertNull(dev.devConnectionError.value)
        Socket("127.0.0.1", DevConnectionServer.PORT).close()
        assertEquals(true, koin.get<DevConnectionResumer>().active.value[identifier], "a running one is resumed")
        dev.stopDevConnection()
        withTimeout(10.seconds) { while (!portFree()) delay(50) }
        assertTrue(identifier !in koin.get<DevConnectionResumer>().active.value)
    }

    private fun portFree(): Boolean = try {
        ServerSocket().use { it.bind(InetSocketAddress(DevConnectionServer.PORT)); true }
    } catch (_: BindException) {
        false
    }

    private fun withDevConnection(block: suspend (Koin, DevConnectionManager) -> Unit) = runBlocking {
        val hermeticHome = assertNotNull(System.getProperty("libpebble3.hermeticHome"), "jvmTest must set libpebble3.hermeticHome")
        assertEquals(File(hermeticHome).absolutePath, File(System.getProperty("user.home")).absolutePath)
        createJvmLibPebble(testJvmHost(config = LibPebbleConfig(watchConfig = WatchConfig(lanDevConnection = true))))
        val koin = object : LibPebbleKoinComponent {}.getKoin()
        val coroutineScope = ConnectionCoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scope = koin.createScope<ConnectionScope>(
            "dev-connection-test",
            ConnectionScopeProperties(
                identifier = identifier,
                scope = coroutineScope,
                platformIdentifier = assertNotNull(
                    koin.get<CreatePlatformIdentifier>().identifier(identifier, "Pebble", lastAttemptFailed = false),
                ),
                color = WatchColor.Unknown,
            ),
        )
        try {
            block(koin, scope.get<DevConnectionManager>())
        } finally {
            scope.close()
            coroutineScope.cancel()
        }
    }
}

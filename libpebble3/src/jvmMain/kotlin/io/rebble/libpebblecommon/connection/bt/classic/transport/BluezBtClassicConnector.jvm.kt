package io.rebble.libpebblecommon.connection.bt.classic.transport

import co.touchlab.kermit.Logger
import io.ktor.utils.io.writeByteArray
import io.rebble.libpebblecommon.connection.ConnectionFailureReason
import io.rebble.libpebblecommon.connection.PebbleBtClassicIdentifier
import io.rebble.libpebblecommon.connection.PebbleProtocolStreams
import io.rebble.libpebblecommon.connection.bt.classic.pebble.BtClassicConnector
import io.rebble.libpebblecommon.connection.bt.classic.pebble.ClassicConnectionResult
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds

/**
 * JVM/Linux Bluetooth Classic connector — the BlueZ port of [AndroidBtClassicConnector]. Dials the
 * watch's SPP server over a secure RFCOMM socket ([BluezRfcommSocket]) and pumps the raw byte stream
 * straight into the Pebble protocol layer (no PPoGATT wrapper — over Classic the RFCOMM stream *is*
 * the Pebble protocol transport).
 *
 * Auto-pairs if the watch isn't BR/EDR-bonded (the host's pairing agent answers the numeric comparison —
 * stoandl's asks the user on a Pair/Repair window, accepts otherwise; the user confirms on the watch)
 * and resolves the SPP RFCOMM channel via SDP, falling back to [PebbleBtClassicIdentifier.rfcommChannel].
 */
internal class BluezBtClassicConnector internal constructor(
    private val identifier: PebbleBtClassicIdentifier,
    private val pebbleProtocolStreams: PebbleProtocolStreams,
    private val connectionCoroutineScope: ConnectionCoroutineScope,
    // The two blocking socket calls, replaceable so jvmTest can drive the loop without a radio.
    private val resolveSppChannel: (String) -> Int?,
    private val dialRfcomm: (String, Int) -> RfcommLink,
) : BtClassicConnector {
    constructor(
        identifier: PebbleBtClassicIdentifier,
        pebbleProtocolStreams: PebbleProtocolStreams,
        connectionCoroutineScope: ConnectionCoroutineScope,
    ) : this(
        identifier, pebbleProtocolStreams, connectionCoroutineScope,
        BluezRfcommSocket::resolveSppChannel, BluezRfcommSocket::connect,
    )

    private val logger = Logger.withTag("BluezBtClassicConnector/${identifier.macAddress}")
    private val _disconnected = CompletableDeferred<ConnectionFailureReason>()
    override val disconnected: Deferred<ConnectionFailureReason> = _disconnected

    @Volatile private var socket: RfcommLink? = null

    override suspend fun connect(): ClassicConnectionResult {
        // The watch must already be BR/EDR-bonded (the daemon pairs up-front). Resolve the SPP channel
        // via SDP once (needs the watch reachable); fall back to the configured/identifier channel.
        val sdpChannel = withContext(Dispatchers.IO) { resolveSppChannel(identifier.macAddress) }
        val channel = sdpChannel ?: identifier.rfcommChannel
        logger.i {
            "connecting RFCOMM to ${identifier.macAddress} channel $channel " +
                (if (sdpChannel != null) "(SDP-resolved)" else "(fallback)")
        }

        // Standing connection loop. BR/EDR has no kernel background auto-connect (that's BLE-only), so we
        // page the watch ourselves and retry with backoff until it's reachable — but QUIETLY (one INFO
        // when it goes out of range, DEBUG thereafter), so an out-of-range watch isn't noisy. (Returning
        // Failure per attempt made WatchManager re-spawn the connector and log an ERROR every cycle.)
        // Mirrors BluezGattConnector's standing-intent model. It never ends as a failure: a cancelled
        // connection scope ends it as that cancellation, disconnect() as [ClassicConnectionResult.Disconnected].
        var attempt = 0
        var away = false
        while (!_disconnected.isCompleted) {
            connectionCoroutineScope.ensureActive()
            // Outside withContext: on a cancel it discards a socket that linked meanwhile, which must be closed.
            var dialed: RfcommLink? = null
            val sock = try {
                withContext(Dispatchers.IO) { dialRfcomm(identifier.macAddress, channel).also { dialed = it } }
            } catch (e: CancellationException) {
                dialed?.close()
                throw e
            } catch (e: Exception) {
                // withContext rethrows the page's own error, not a cancel that came while it blocked.
                connectionCoroutineScope.ensureActive()
                null
            }
            if (sock != null) {
                socket = sock
                if (_disconnected.isCompleted) {
                    // disconnect() came while the page blocked.
                    sock.close()
                    break
                }
                logger.i { if (away) "RFCOMM reconnected" else "RFCOMM connected" }
                startPumps(sock)
                return ClassicConnectionResult.Success
            }
            attempt++
            if (!away) {
                logger.i { "${identifier.macAddress} not reachable (out of range?) — retrying quietly until it returns" }
                away = true
            } else {
                logger.d { "rfcomm connect retry $attempt failed" }
            }
            // Back off to keep airtime/noise low, but stay responsive to a disconnect within ~2s.
            val backoffSecs = when {
                attempt <= 4 -> 5
                attempt <= 12 -> 15
                else -> 30
            }
            var waited = 0
            while (waited < backoffSecs && !_disconnected.isCompleted) {
                delay(2.seconds)
                waited += 2
            }
        }
        connectionCoroutineScope.ensureActive()
        logger.d { "RFCOMM attempt ended: disconnect requested" }
        return ClassicConnectionResult.Disconnected
    }

    private fun startPumps(sock: RfcommLink) {
        // Inbound: socket → Pebble protocol. A read returning <=0 means the link closed.
        connectionCoroutineScope.launch(Dispatchers.IO) {
            val data = ByteArray(1024)
            try {
                while (true) {
                    val n = sock.read(data)
                    if (n <= 0) throw IllegalStateException("rfcomm stream ended (read=$n)")
                    pebbleProtocolStreams.inboundPPBytes.writeByteArray(data.copyOf(n))
                    pebbleProtocolStreams.inboundPPBytes.flush()
                }
            } catch (e: Exception) {
                logger.i { "inbound rfcomm ended: ${e.message}" }
                if (!_disconnected.isCompleted) _disconnected.complete(ConnectionFailureReason.ClassicDisconnected)
            }
        }
        // Outbound: Pebble protocol → socket.
        connectionCoroutineScope.launch {
            try {
                pebbleProtocolStreams.outboundPPBytes.consumeAsFlow().collect { bytes ->
                    withContext(Dispatchers.IO) { sock.write(bytes) }
                }
            } catch (e: Exception) {
                logger.i { "outbound rfcomm ended: ${e.message}" }
                if (!_disconnected.isCompleted) _disconnected.complete(ConnectionFailureReason.ClassicDisconnected)
            }
        }
    }

    override suspend fun disconnect() {
        logger.d { "disconnect()" }
        if (!_disconnected.isCompleted) _disconnected.complete(ConnectionFailureReason.ClassicDisconnected)
        socket?.close()
    }
}

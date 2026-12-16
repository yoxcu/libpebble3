package io.rebble.libpebblecommon.services.app

import co.touchlab.kermit.Logger
import io.rebble.libpebblecommon.connection.ConnectedPebble
import io.rebble.libpebblecommon.connection.PebbleProtocolHandler
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.packets.AppRunStateMessage
import io.rebble.libpebblecommon.services.ProtocolService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

internal val LAUNCH_ACK_TIMEOUT = 10.seconds

internal class AppRunStateService(
    private val protocolHandler: PebbleProtocolHandler,
    private val scope: ConnectionCoroutineScope,
) : ProtocolService,
    ConnectedPebble.AppRunState {
    private val _runningApp = MutableStateFlow<Uuid?>(null)
    private val initialRunningApp = CompletableDeferred<Uuid?>()
    override val runningApp: StateFlow<Uuid?> = _runningApp
    private val _previousApp = MutableStateFlow<Uuid?>(null)
    override val previousApp: StateFlow<Uuid?> = _previousApp
    private var lastStarted: Uuid? = null
    private val logger = Logger.withTag("AppRunStateService")

    override suspend fun launchApp(uuid: Uuid) {
        protocolHandler.send(AppRunStateMessage.AppRunStateStart(uuid))
        // stoandl: bounded wait; some relaunches (a system face on an aplite) are never acked
        withTimeoutOrNull(LAUNCH_ACK_TIMEOUT) { runningApp.first { it == uuid } }
            ?: logger.w { "No AppRunStateStart for $uuid" }
    }

    override suspend fun stopApp(uuid: Uuid) {
        protocolHandler.send(AppRunStateMessage.AppRunStateStop(uuid))
    }

    // Ideally only called right after negotiation, further updates will be sent unprompted via flow
    suspend fun waitForInitialAppRunState(): Uuid? {
        protocolHandler.send(AppRunStateMessage.AppRunStateRequest())
        return initialRunningApp.await()
    }

    fun init() {
        protocolHandler.inboundMessages.onEach { packet ->
            when (packet) {
                is AppRunStateMessage.AppRunStateStart -> {
                    val uuid = packet.uuid.get()
                    // Switching apps may send a stop first, so compare with the last start, not runningApp.
                    lastStarted?.takeIf { it != uuid }?.let { _previousApp.value = it }
                    lastStarted = uuid
                    _runningApp.value = uuid
                    if (!initialRunningApp.isCompleted) {
                        initialRunningApp.complete(packet.uuid.get())
                    }
                }

                is AppRunStateMessage.AppRunStateStop ->
                    _runningApp.value = null
            }
        }.launchIn(scope)
    }
}

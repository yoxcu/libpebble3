package io.rebble.libpebblecommon.services

import co.touchlab.kermit.Logger
import io.rebble.libpebblecommon.connection.PebbleProtocolHandler
import io.rebble.libpebblecommon.packets.OutgoingVoicePacket
import io.rebble.libpebblecommon.packets.Result
import io.rebble.libpebblecommon.packets.SessionSetupCommand
import io.rebble.libpebblecommon.packets.SessionSetupResult
import io.rebble.libpebblecommon.packets.SessionType
import io.rebble.libpebblecommon.packets.VoiceAttribute
import io.rebble.libpebblecommon.packets.VoiceAttributeType
import io.rebble.libpebblecommon.util.DataBuffer
import io.rebble.libpebblecommon.voice.VoiceEncoderInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.mapNotNull
import kotlin.uuid.Uuid

/** stoandl: setup flags bit 1, `service_retry_support` (firmware 4.47+, dictation sessions only). */
private const val SERVICE_RETRY_SUPPORT = 2u

internal class VoiceService(private val protocolHandler: PebbleProtocolHandler) : ProtocolService {
    private val logger = Logger.withTag("VoiceService")

    val sessionSetupRequests: Flow<VoiceService.SessionSetupRequest> = protocolHandler.inboundMessages
        .filterIsInstance<SessionSetupCommand>()
        .mapNotNull {
            // stoandl: a type this library can't serve (0x03 NLP, from the watch's Reminders app, or a
            // newer one) is refused as a disabled one would be, instead of throwing in the connection scope.
            val sessionType = SessionType.entries.firstOrNull { type -> type.value == it.sessionType.get() }
            if (sessionType == null) {
                logger.w { "Voice session ${it.sessionId.get()}: session type 0x${it.sessionType.get().toString(16)} not supported, refused" }
                send(SessionSetupResult(it.sessionType.get(), Result.FailDisabled).apply {
                    flags.set(it.flags.get() and 1u) // app-initiated, as asked
                })
                return@mapNotNull null
            }
            val uuidData = it.attributes.firstOrNull { attr ->
                attr.id.get() == VoiceAttributeType.AppUuid.value
            }?.content?.get()

            val uuid = if (uuidData != null) {
                val uuidAttr = VoiceAttribute.AppUuid()
                uuidAttr.fromBytes(DataBuffer(uuidData))
                uuidAttr.uuid.get()
            } else {
                Uuid.NIL
            }
            SessionSetupRequest(
                appUuid = uuid,
                sessionId = it.sessionId.get().toInt(),
                sessionType = sessionType,
                encoderInfo = VoiceEncoderInfo.fromProtocol(it.attributes),
                serviceRetry = (it.flags.get() and SERVICE_RETRY_SUPPORT) != 0u,
            )
        }

    suspend fun send(packet: OutgoingVoicePacket) {
        protocolHandler.send(packet)
    }

    data class SessionSetupRequest(
        val appUuid: Uuid,
        val sessionId: Int,
        val sessionType: SessionType,
        val encoderInfo: VoiceEncoderInfo?,
        /** stoandl: the watch accepts a [io.rebble.libpebblecommon.packets.ServiceRetryMessage] for this session. */
        val serviceRetry: Boolean = false,
    )
}
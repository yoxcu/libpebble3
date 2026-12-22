package io.rebble.libpebblecommon.services

import io.rebble.libpebblecommon.connection.PebbleProtocolHandler
import io.rebble.libpebblecommon.connection.endpointmanager.phonecontrol.CallAction
import io.rebble.libpebblecommon.connection.endpointmanager.phonecontrol.CallButton
import io.rebble.libpebblecommon.packets.PhoneControl
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.mapNotNull

internal class PhoneControlService(private val protocolHandler: PebbleProtocolHandler) : ProtocolService {
    val callActions: Flow<CallButton> = protocolHandler.inboundMessages
        .filterIsInstance<PhoneControl>()
        .mapNotNull {
            when (it) {
                is PhoneControl.Answer -> CallButton(CallAction.Answer, it.cookie.get())
                is PhoneControl.Hangup -> CallButton(CallAction.Hangup, it.cookie.get())
                else -> null
            }
        }

    suspend fun send(packet: PhoneControl) {
        protocolHandler.send(packet)
    }
}
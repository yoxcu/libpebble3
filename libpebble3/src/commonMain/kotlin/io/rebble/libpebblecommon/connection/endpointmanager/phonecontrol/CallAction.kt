package io.rebble.libpebblecommon.connection.endpointmanager.phonecontrol

internal enum class CallAction {
    Answer,
    Hangup
}

/** stoandl: a button on the watch's call screen, with the [cookie] of the call it was shown for. */
internal data class CallButton(val action: CallAction, val cookie: UInt)

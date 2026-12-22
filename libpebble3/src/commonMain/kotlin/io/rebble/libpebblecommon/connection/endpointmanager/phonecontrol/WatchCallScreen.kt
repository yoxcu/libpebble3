package io.rebble.libpebblecommon.connection.endpointmanager.phonecontrol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Fork addition (stoandl): the call the connected watch was told of and hasn't been told the end of. A call in
 * [io.rebble.libpebblecommon.connection.LibPebble.currentCall] needn't be there: Do Not Disturb kept it off, no
 * watch was connected while it rang, or it never rang.
 */
internal class WatchCallScreen {
    private val cookie = MutableStateFlow<UInt?>(null)

    fun has(cookie: UInt): Boolean = this.cookie.value == cookie

    fun rings(cookie: UInt) {
        this.cookie.value = cookie
    }

    fun ended(cookie: UInt): Unit = this.cookie.update { if (it == cookie) null else it }
}

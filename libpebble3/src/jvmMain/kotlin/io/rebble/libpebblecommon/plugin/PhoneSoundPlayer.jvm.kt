package io.rebble.libpebblecommon.plugin

import co.touchlab.kermit.Logger
import io.rebble.libpebblecommon.connection.AppContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Find-my-phone ringing on the host's sound output (JvmHost.phoneSound; stoandl: a looping alarm sound
 * plus a desktop notification with Stop). The Android actual's job, with the host owning the how.
 */
internal actual class PhoneSoundPlayer(
    private val appContext: AppContext,
) {
    private val logger = Logger.withTag("PhoneSoundPlayer")
    private val output by lazy { appContext.host.phoneSound() }
    private val _isRinging = MutableStateFlow(false)
    actual val isRinging: Flow<Boolean> = _isRinging.asStateFlow()

    private var playing: AutoCloseable? = null
    /** Which ring [playing] is, so a late host stop for an earlier ring changes nothing. */
    private var ring = 0

    actual fun startRinging() {
        synchronized(this) {
            if (playing != null) return
            val thisRing = ++ring
            playing = try {
                output.start(onStopped = { stoppedByHost(thisRing) })
            } catch (e: Exception) {
                logger.w(e) { "Failed to start ringing" }
                return
            }
            _isRinging.value = true
        }
    }

    actual fun stopRinging() {
        val handle = synchronized(this) {
            val h = playing ?: return
            playing = null
            _isRinging.value = false
            h
        }
        try {
            handle.close()
        } catch (e: Exception) {
            logger.w(e) { "Failed to stop ringing" }
        }
    }

    private fun stoppedByHost(stoppedRing: Int) {
        synchronized(this) {
            if (stoppedRing != ring || playing == null) return
            playing = null
            _isRinging.value = false
        }
    }
}

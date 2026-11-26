package io.rebble.libpebblecommon.connection

import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Fork addition (stoandl, for hosts that suspend aggressively — e.g. an s2idle phone that keeps the
 * BLE link up inside the controller while the SoC sleeps). One process-wide view of watch traffic
 * that is still owed or awaited, written by the per-connection transport/BlobDB code and read by the
 * host app, plus the host's "about to suspend" hint.
 *
 * Why the host needs it: a phone that wakes for a push message has a few seconds before it suspends
 * again. The notification that push produced goes out through BlobDB → PPoG, and if the system
 * suspends between the BlobDB insert and the watch's ACK the delivery stalls until the next wake. A
 * host holding a logind *delay* inhibitor can use [busy] to release it only once nothing is in flight
 * (bounded by logind's InhibitDelayMaxSec), instead of guessing with a fixed sleep.
 *
 * Writers report a pending count per *source* (a stable key such as `"ppog:<watch>"`); a count of 0
 * removes the source. Sources must report 0 when their connection ends (use try/finally), otherwise
 * [busy] would stick at true and every host suspend would wait out the full delay.
 *
 * [backlog] is the second, weaker channel: records still to sync that a suspend need not wait for (pins,
 * weather, apps, settings), for a host that wants a bulk sync finished before it pauses the link on purpose.
 */
internal class WatchLinkActivity {
    private val logger = Logger.withTag("WatchLinkActivity")
    private val _pending = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** Pending work per source (only sources with a count > 0). Mostly for logging. */
    val pending: StateFlow<Map<String, Int>> = _pending.asStateFlow()

    private val _busy = MutableStateFlow(false)

    /** True while any source reports pending work. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _backlog = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** Records still to sync per source that [busy] doesn't count (see [reportBacklog]). */
    val backlog: StateFlow<Map<String, Int>> = _backlog.asStateFlow()

    private val _hostSuspending = MutableStateFlow(false)
    // Set once a wait in [awaitHostAwake] outlived [HOST_HINT_MAX_AWAKE]; cleared by the next setHostSuspending.
    private val hintStale = MutableStateFlow(false)

    /**
     * Set by the host between logind's `PrepareForSleep(true)` and the matching `PrepareForSleep(false)`.
     * BlobDB starts no new non-notification transfer while it is set (they stay dirty until the resume,
     * see [deferringWork]); the host reads it to hold off its own new link work (e.g. discovery). False
     * when the host never sets it.
     */
    val hostSuspending: StateFlow<Boolean> = _hostSuspending.asStateFlow()

    /**
     * Whether deferrable link work should wait for the resume: [hostSuspending], unless a wait for it has
     * outlived [HOST_HINT_MAX_AWAKE] (a host that missed its resume signal must not stall syncing for good).
     */
    val deferringWork: Boolean get() = _hostSuspending.value && !hintStale.value

    /**
     * Suspends while [deferringWork]. Bounded by [maxAwake] on the coroutine clock, which is monotonic
     * and stops while the host sleeps, so a real suspend never runs it out: a hint still set after that
     * much awake time is stale. Then it is ignored (with one warning) until the host sets it again.
     */
    suspend fun awaitHostAwake(maxAwake: Duration = HOST_HINT_MAX_AWAKE) {
        if (!deferringWork) return
        val awake = withTimeoutOrNull(maxAwake) {
            combine(_hostSuspending, hintStale) { suspending, stale -> suspending && !stale }.first { !it }
        }
        if (awake == null && hintStale.compareAndSet(expect = false, update = true)) {
            logger.w { "Host-suspending hint still set after $maxAwake awake: ignoring it until the host sets it again" }
        }
    }

    fun report(source: String, count: Int) {
        _pending.update { it.withCount(source, count) }
        // Re-derive [busy] from the latest map. Loop until the map did not change under us, so a
        // concurrent report() can never leave a stale value behind (its own write is then re-checked).
        while (true) {
            val snapshot = _pending.value
            _busy.value = snapshot.isNotEmpty()
            if (_pending.value == snapshot) break
        }
    }

    /**
     * Records still to sync that a suspend need not wait for: [busy] ignores them. Same rules as [report]
     * (a stable source, 0 when its connection ends).
     */
    fun reportBacklog(source: String, count: Int) {
        _backlog.update { it.withCount(source, count) }
    }

    fun setHostSuspending(suspending: Boolean) {
        hintStale.value = false
        _hostSuspending.value = suspending
    }

    /** One-line summary of what is still pending (e.g. `ppog:AA:BB…=2, blobdb:AA:BB…=1`), or "none". */
    fun summary(): String =
        _pending.value.entries.joinToString { "${it.key}=${it.value}" }.ifEmpty { "none" }

    /** One-line summary of the [backlog], or null when there is none. */
    fun backlogSummary(): String? =
        _backlog.value.entries.joinToString { "${it.key}=${it.value}" }.ifEmpty { null }

    private fun Map<String, Int>.withCount(source: String, count: Int): Map<String, Int> = when {
        count > 0 && this[source] != count -> this + (source to count)
        count <= 0 && source in this -> this - source
        else -> this
    }

    companion object {
        /** Awake time after which a [hostSuspending] hint no longer defers work; see [awaitHostAwake]. */
        val HOST_HINT_MAX_AWAKE: Duration = 60.seconds
    }
}

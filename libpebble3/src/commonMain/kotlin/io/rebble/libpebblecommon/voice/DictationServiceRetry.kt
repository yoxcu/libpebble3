package io.rebble.libpebblecommon.voice

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * stoandl: present in the context of [TranscriptionProvider.transcribe] when the watch can be told that
 * the phone retries a dictation with another service (PebbleOS 4.47+, dictation sessions only). The watch
 * then restarts its result timeout, so the second service gets the full time again, and shows that it is
 * retrying. It ignores a retry that arrives as its timeout fires: announce it before then.
 *
 * Read it with `currentCoroutineContext()[DictationServiceRetry]`; absent, the watch's one timeout is all
 * there is. Internal like every fork addition: the daemon compiles as a friend of this module.
 */
internal class DictationServiceRetry(
    private val send: suspend (offline: Boolean) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    /** Tell the watch the phone now retries with another service: [offline] for a model on the phone. */
    suspend fun announce(offline: Boolean): Unit = send(offline)

    companion object Key : CoroutineContext.Key<DictationServiceRetry>
}

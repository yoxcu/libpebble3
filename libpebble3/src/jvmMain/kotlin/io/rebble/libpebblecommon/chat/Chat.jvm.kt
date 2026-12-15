package io.rebble.libpebblecommon.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Fork (stoandl): no JVM host sends text messages yet, so the watch's Chat app stays out of the locker
 * and the phone claims no SupportsSendTextApp. B10 replaces this with a JvmHost parameter.
 */
internal actual fun chatSupported(): Boolean = false

/** Fork (stoandl): the JVM's ChatPlatform until a host supplies one; never ready, never sends. */
internal object UnsupportedChatPlatform : ChatPlatform {
    override val availability: StateFlow<ChatAvailability> = MutableStateFlow(ChatAvailability.Unsupported)
    override suspend fun send(number: String, text: String): Boolean = false
}

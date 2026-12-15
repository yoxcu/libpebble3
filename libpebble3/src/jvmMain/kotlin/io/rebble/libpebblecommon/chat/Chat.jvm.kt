package io.rebble.libpebblecommon.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Fork (stoandl): whether the JVM host sends text messages (JvmHost.chatSupported), for the expect that
 * Locker and ChatManager read. It is a static because the expect is a plain function with no graph to
 * ask: createJvmLibPebble writes it before initKoin, and testJvmHost() writes its own value, so graphs
 * built one after another in one test JVM never see an earlier one's.
 */
internal object JvmChatSupport {
    @Volatile
    var supported: Boolean = false
}

/** The watch's Chat app in the locker, the replies record and ChatManager's work: only for a host that sends. */
internal actual fun chatSupported(): Boolean = JvmChatSupport.supported

/** Fork (stoandl): a ChatPlatform that is never ready and never sends, for a host or test that has none. */
internal object UnsupportedChatPlatform : ChatPlatform {
    override val availability: StateFlow<ChatAvailability> = MutableStateFlow(ChatAvailability.Unsupported)
    override suspend fun send(number: String, text: String): Boolean = false
}

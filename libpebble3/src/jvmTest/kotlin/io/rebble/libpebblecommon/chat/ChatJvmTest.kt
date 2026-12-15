package io.rebble.libpebblecommon.chat

import TestPebbleProtocolHandler
import io.rebble.libpebblecommon.connection.endpointmanager.timeline.PlatformNotificationActionHandler
import io.rebble.libpebblecommon.connection.endpointmanager.timeline.TimelineActionManager
import io.rebble.libpebblecommon.database.dao.LockerEntryRealDao
import io.rebble.libpebblecommon.database.entity.BaseAction
import io.rebble.libpebblecommon.database.entity.ChatRepliesEntry
import io.rebble.libpebblecommon.database.entity.ChatRepliesEntryDao
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.di.LibPebbleKoinComponent
import io.rebble.libpebblecommon.host.JvmLibPebble
import io.rebble.libpebblecommon.host.createJvmLibPebble
import io.rebble.libpebblecommon.host.testJvmHost
import io.rebble.libpebblecommon.locker.SystemApps
import io.rebble.libpebblecommon.packets.blobdb.TimelineAction
import io.rebble.libpebblecommon.packets.blobdb.TimelineAttribute
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem
import io.rebble.libpebblecommon.protocolhelpers.PebblePacket
import io.rebble.libpebblecommon.services.blobdb.TimelineService
import io.rebble.libpebblecommon.util.TimelineAttributeFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.Koin
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/**
 * stoandl: the watch's Chat (Send Text) app on a JVM host. JvmHost.chatSupported decides whether the app is in
 * the locker and ChatManager works at all; the host's ChatPlatform sends, and only while it says Ready.
 */
class ChatJvmTest {
    private class FakeChat(initial: ChatAvailability) : ChatPlatform {
        override val availability = MutableStateFlow(initial)
        val sent = CopyOnWriteArrayList<Pair<String, String>>()
        override suspend fun send(number: String, text: String): Boolean {
            sent += number to text
            return true
        }
    }

    private fun koin(): Koin = object : LibPebbleKoinComponent {}.getKoin()

    private fun build(supported: Boolean, platform: ChatPlatform): JvmLibPebble {
        assertNotNull(System.getProperty("libpebble3.hermeticHome"), "jvmTest must set libpebble3.hermeticHome")
        return createJvmLibPebble(testJvmHost(chatSupported = supported, chat = { platform }))
    }

    private suspend fun until(what: String, check: suspend () -> Boolean) {
        try {
            withTimeout(10_000) { while (!check()) delay(20) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for: $what", e)
        }
    }

    /** The graphs share the hermetic database, so the second one finds the Chat row the first one added. */
    @Test
    fun theChatAppIsInTheLockerOnlyWhileTheHostSends() = runBlocking {
        val other = SystemApps.entries.first { it != SystemApps.Chat }.uuid

        build(supported = true, FakeChat(ChatAvailability.Ready)).libPebble.restoreSystemAppOrder()
        val withChat = koin().get<LockerEntryRealDao>()
        until("the Chat row") { withChat.getEntry(SystemApps.Chat.uuid) != null }

        build(supported = false, UnsupportedChatPlatform).libPebble.restoreSystemAppOrder()
        val without = koin().get<LockerEntryRealDao>()
        until("the system apps without Chat") {
            without.getEntry(other) != null && without.getEntry(SystemApps.Chat.uuid) == null
        }
    }

    @Test
    fun aSendTextReplyFromTheWatchReachesTheHostsPlatform() = runBlocking {
        val platform = FakeChat(ChatAvailability.Ready)
        build(supported = true, platform)
        val koin = koin()
        val chat = koin.get<ChatManager>()
        chat.init()
        val replies = koin.get<ChatRepliesEntryDao>()
        until("the replies record") { replies.getEntry(ChatRepliesEntry.KEY) != null }

        val responses = Channel<PebblePacket>(Channel.UNLIMITED)
        val link = TestPebbleProtocolHandler { responses.send(it) }
        val scope = ConnectionCoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            TimelineActionManager(
                timelineService = TimelineService(link),
                notifActionHandler = object : PlatformNotificationActionHandler {
                    override suspend fun invoke(itemId: Uuid, action: BaseAction, attributes: List<TimelineItem.Attribute>) =
                        error("not a notification action")
                },
                calendarActionHandler = koin.get(),
                scope = scope,
                notificationDao = koin.get(),
                actionOverrides = koin.get(),
                pinDao = koin.get(),
                reminderDao = koin.get(),
                pluginRegistry = koin.get(),
                pluginClient = koin.get(),
                strings = koin.get(),
                chatManager = chat,
            ).init()
            // The init's collectors subscribe asynchronously; a packet before that is lost.
            delay(200)
            link.receivePacket(TimelineAction.InvokeAction(
                itemID = ChatManager.SEND_SMS_ITEM_ID,
                actionID = 0u,
                attributes = listOf(
                    TimelineAttributeFactory.createTextAttribute(TimelineAttribute.Title, "On the way!"),
                    TimelineAttributeFactory.createTextAttribute(TimelineAttribute.Sender, "+491701234567"),
                ),
            ))
            val response = assertIs<TimelineAction.ActionResponse>(withTimeout(10_000) { responses.receive() })
            assertEquals(ChatManager.SEND_SMS_ITEM_ID, response.itemID.get())
            assertEquals(0x00u.toUByte(), response.response.get(), "not an ACK (success)")
            assertEquals(listOf("+491701234567" to "On the way!"), platform.sent.toList())
        } finally {
            scope.cancel()
        }

        // Not Ready: the replies record goes (the watch hides the app), and nothing is handed to the platform.
        platform.availability.value = ChatAvailability.NeedsPermission
        until("the replies record withdrawn") { replies.getEntry(ChatRepliesEntry.KEY) == null }
        assertFalse(chat.sendChatMessage("+491701234567", "Ready?"))
        assertEquals(1, platform.sent.size)
    }

    @Test
    fun aHostThatDoesNotSendHasNoRepliesRecord() = runBlocking {
        build(supported = false, FakeChat(ChatAvailability.Ready))
        val koin = koin()
        val replies = koin.get<ChatRepliesEntryDao>()
        // The record an earlier run left (seeded here: no other test leaves one behind) goes too.
        replies.insertOrReplace(ChatRepliesEntry(ChatRepliesEntry.KEY, listOf("On the way!")))
        assertNotNull(replies.getEntry(ChatRepliesEntry.KEY))
        koin.get<ChatManager>().init()
        until("the replies record withdrawn") { replies.getEntry(ChatRepliesEntry.KEY) == null }
        delay(300)
        assertNull(replies.getEntry(ChatRepliesEntry.KEY))
    }
}

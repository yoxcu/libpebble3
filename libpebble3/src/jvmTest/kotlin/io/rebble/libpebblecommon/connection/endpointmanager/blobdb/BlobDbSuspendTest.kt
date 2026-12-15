package io.rebble.libpebblecommon.connection.endpointmanager.blobdb

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.russhwolf.settings.PropertiesSettings
import coredev.BlobDatabase
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleConfigFlow
import io.rebble.libpebblecommon.LibPebbleStrings
import io.rebble.libpebblecommon.LibPebbleStringsFlow
import io.rebble.libpebblecommon.NotificationConfig
import io.rebble.libpebblecommon.PacketPriority
import io.rebble.libpebblecommon.asFlow
import io.rebble.libpebblecommon.connection.PebbleProtocolHandler
import io.rebble.libpebblecommon.connection.PebbleSocketIdentifier
import io.rebble.libpebblecommon.connection.WatchLinkActivity
import io.rebble.libpebblecommon.database.Database
import io.rebble.libpebblecommon.database.entity.buildTimelineNotification
import io.rebble.libpebblecommon.database.entity.buildTimelinePin
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.di.PlatformConfig
import io.rebble.libpebblecommon.metadata.WatchType
import io.rebble.libpebblecommon.packets.blobdb.BlobCommand
import io.rebble.libpebblecommon.packets.blobdb.BlobResponse
import io.rebble.libpebblecommon.protocolhelpers.PebblePacket
import io.rebble.libpebblecommon.services.FirmwareVersion
import io.rebble.libpebblecommon.services.blobdb.BlobDBService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Properties
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Fork (stoandl): what BlobDB reports into [WatchLinkActivity] around a host suspend. Notifications
 * count until attempted and go out regardless; every other database starts nothing while the host is
 * suspending, counts only its record in flight as pending, and its unattempted records as backlog.
 */
class BlobDbSuspendTest {
    private val watchId = PebbleSocketIdentifier("ED:86:0A:D4:B3:49")
    private val countSource = "blobdb:${watchId.asString}"
    private val bulkSource = "blobdb-bulk:${watchId.asString}"

    private val database = Room.inMemoryDatabaseBuilder<Database>()
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
    private val scope = ConnectionCoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val watch = FakeWatch()
    private val linkActivity = WatchLinkActivity()

    @After
    fun tearDown() {
        // Wait for the queries in flight: closing the database under a running native prepare crashes the JVM.
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        database.close()
    }

    @Test
    fun bulkRecordQueuedWhileSuspendingIsNotSentNorCounted() = runBlocking<Unit> {
        linkActivity.setHostSuspending(true)
        start()
        database.timelinePinDao().insertOrReplace(pin())
        assertNull("sent while the host suspends", withTimeoutOrNull(1500.milliseconds) { watch.sent.receive() })
        assertEquals(emptyMap<String, Int>(), linkActivity.pending.value)
        assertEquals(mapOf(countSource to 1), linkActivity.backlog.value)

        linkActivity.setHostSuspending(false)
        val insert = withTimeout(5.seconds) { watch.sent.receive() }
        assertEquals(BlobDatabase.Pin.id, insert.database.get())
        watch.reply(insert)
        withTimeout(5.seconds) { linkActivity.backlog.first { it.isEmpty() } }
    }

    @Test
    fun recordChangedDuringTheSuspendGoesOutOnceInItsNewVersion() = runBlocking<Unit> {
        linkActivity.setHostSuspending(true)
        start()
        val old = pin()
        database.timelinePinDao().insertOrReplace(old)
        assertNull(withTimeoutOrNull(1500.milliseconds) { watch.sent.receive() })
        // Replaced while the old version waits for the resume (WeatherSync does this on `resumed`).
        val new = pin().copy(itemId = old.itemId)
        database.timelinePinDao().insertOrReplace(new)
        withTimeout(5.seconds) { linkActivity.backlog.first { it[countSource] == 1 } }
        delay(500.milliseconds) // let the fresh list reach the query

        linkActivity.setHostSuspending(false)
        // The old version first would mean a second insert once it is answered.
        val insert = withTimeout(5.seconds) { watch.sent.receive() }
        watch.reply(insert)
        assertNull("sent twice", withTimeoutOrNull(2500.milliseconds) { watch.sent.receive() })
    }

    @Test
    fun inFlightBulkRecordCountsUntilItsResponse() = runBlocking<Unit> {
        start()
        database.timelinePinDao().insertOrReplace(pin())
        val insert = withTimeout(5.seconds) { watch.sent.receive() }
        assertEquals(BlobDatabase.Pin.id, insert.database.get())
        assertEquals(mapOf(bulkSource to 1), linkActivity.pending.value)
        assertEquals(mapOf(countSource to 1), linkActivity.backlog.value)
        // PrepareForSleep mid-transfer: the drain still waits for the reply.
        linkActivity.setHostSuspending(true)
        assertTrue(linkActivity.busy.value)

        watch.reply(insert)
        withTimeout(5.seconds) { linkActivity.pending.first { it.isEmpty() } }
    }

    @Test
    fun notificationStillCountsWhileSuspending() = runBlocking<Unit> {
        linkActivity.setHostSuspending(true)
        start()
        database.timelineNotificationDao().insertOrReplace(notification())
        val insert = withTimeout(5.seconds) { watch.sent.receive() }
        assertEquals(BlobDatabase.Notification.id, insert.database.get())
        assertEquals(mapOf(countSource to 1), linkActivity.pending.value)
        assertEquals(emptyMap<String, Int>(), linkActivity.backlog.value)

        watch.reply(insert)
        withTimeout(5.seconds) { linkActivity.pending.first { it.isEmpty() } }
    }

    private suspend fun start() {
        val service = BlobDBService(watch, scope).apply { init() }
        watch.inbound.subscriptionCount.first { it > 0 }
        val time = RealTimeProvider()
        val notificationConfig = NotificationConfig().asFlow()
        BlobDB(
            watchScope = scope,
            blobDBService = service,
            identifier = watchId,
            blobDatabases = BlobDbDaos(
                lockerEntryDao = database.lockerEntryDao(),
                notificationsDao = database.timelineNotificationDao(),
                timelinePinDao = database.timelinePinDao(),
                timelineReminderDao = database.timelineReminderDao(),
                notificationAppRealDao = database.notificationAppDao(),
                healthSettingsDao = database.healthSettingsDao(),
                healthStatDao = database.healthStatDao(),
                vibePatternDao = database.vibePatternDao(),
                platformConfig = PlatformConfig(syncNotificationApps = false),
                watchPrefDao = database.watchPrefDao(),
                weatherAppDao = database.weatherAppDao(),
                appPrefsEntryDao = database.appPrefsDao(),
                notificationRuleDao = database.notificationRuleDao(),
                chatContactDao = database.chatContactDao(),
                chatRepliesDao = database.chatRepliesDao(),
            ),
            timeProvider = time,
            notificationConfigFlow = notificationConfig,
            settings = PropertiesSettings(Properties()),
            libPebbleConfigFlow = LibPebbleConfigFlow(MutableStateFlow(LibPebbleConfig())),
            linkActivity = linkActivity,
            notificationCatchUp = NotificationCatchUp(time, notificationConfig),
            strings = LibPebbleStringsFlow(MutableStateFlow(LibPebbleStrings())),
        ).init(
            watchType = WatchType.EMERY,
            unfaithful = false,
            previouslyConnected = true,
            capabilities = emptySet(),
            firmwareVersion = FW_TEST,
        )
    }

    // Created after the sync starts, so the notification query (catch-up window 0) picks it up.
    private fun notification() = buildTimelineNotification(Uuid.random(), Clock.System.now() + 1.seconds) {}

    private fun pin() = buildTimelinePin(Uuid.random(), Clock.System.now()) {}

    private class FakeWatch : PebbleProtocolHandler {
        val inbound = MutableSharedFlow<PebblePacket>(extraBufferCapacity = 16)
        override val inboundMessages: SharedFlow<PebblePacket> = inbound
        override val rawInboundMessages: Flow<ByteArray> = emptyFlow()
        val sent = Channel<BlobCommand>(Channel.UNLIMITED)

        override suspend fun send(message: PebblePacket, priority: PacketPriority) {
            if (message is BlobCommand) sent.send(message)
        }

        override suspend fun send(message: ByteArray, priority: PacketPriority) = Unit

        suspend fun reply(command: BlobCommand) {
            inbound.emit(BlobResponse.Success().apply { token.set(command.token.get()) })
        }
    }

    private companion object {
        val FW_TEST = FirmwareVersion(
            stringVersion = "v4.41.1",
            timestamp = Instant.DISTANT_PAST,
            major = 4,
            minor = 41,
            patch = 1,
            suffix = null,
            gitHash = "",
            isRecovery = false,
            isDualSlot = false,
            isSlot0 = false,
        )
    }
}

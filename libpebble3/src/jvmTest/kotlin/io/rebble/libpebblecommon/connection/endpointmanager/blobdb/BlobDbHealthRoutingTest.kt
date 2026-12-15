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
import io.rebble.libpebblecommon.database.asMillisecond
import io.rebble.libpebblecommon.database.entity.ActivityPrefsValue
import io.rebble.libpebblecommon.database.entity.ActivityPrefsValue.Companion.encodeToString
import io.rebble.libpebblecommon.database.entity.HealthSettingsEntry
import io.rebble.libpebblecommon.database.entity.KEY_SPO2_PREFERENCES
import io.rebble.libpebblecommon.database.entity.Spo2PreferencesValue
import io.rebble.libpebblecommon.database.entity.Spo2PreferencesValue.Companion.encodeToString
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.di.PlatformConfig
import io.rebble.libpebblecommon.metadata.WatchType
import io.rebble.libpebblecommon.packets.ProtocolCapsFlag
import io.rebble.libpebblecommon.packets.blobdb.BlobCommand
import io.rebble.libpebblecommon.packets.blobdb.BlobDB2Command
import io.rebble.libpebblecommon.packets.blobdb.BlobDB2Response
import io.rebble.libpebblecommon.packets.blobdb.BlobResponse
import io.rebble.libpebblecommon.protocolhelpers.PebblePacket
import io.rebble.libpebblecommon.services.FirmwareVersion
import io.rebble.libpebblecommon.services.blobdb.BlobDBService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Properties
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Fork (stoandl): upstream aa974e3c sends the health settings to a watch that takes watch prefs on the
 * WatchPrefs database (12), as the watch writes them, instead of HealthParams (7). A watch without
 * BlobDB v1 keeps HealthParams. The DataStale rule stays keyed on the record's own database
 * (HealthParams), so a stale answer on 12 still marks the record synced and no loop follows.
 */
class BlobDbHealthRoutingTest {
    private val watchId = PebbleSocketIdentifier("ED:86:0A:D4:B3:49")

    private val database = Room.inMemoryDatabaseBuilder<Database>()
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
    private val scope = ConnectionCoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val watch = FakeWatch()

    @After
    fun tearDown() {
        // Wait for the queries in flight: closing the database under a running native prepare crashes the JVM.
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        database.close()
    }

    @Test
    fun watchWithWatchPrefsGetsHealthSettingsOnWatchPrefs() = runBlocking<Unit> {
        insertHealthSettings()
        start(setOf(ProtocolCapsFlag.SupportsHealthInsights, ProtocolCapsFlag.SupportsBlobDbVersion))
        assertEquals(
            mapOf("activityPreferences" to BlobDatabase.WatchPrefs.id, KEY_SPO2_PREFERENCES to BlobDatabase.WatchPrefs.id),
            receiveInserts(2),
        )
    }

    @Test
    fun watchWithoutBlobDbVersionKeepsHealthParams() = runBlocking<Unit> {
        insertHealthSettings()
        start(setOf(ProtocolCapsFlag.SupportsHealthInsights))
        assertEquals(
            mapOf("activityPreferences" to BlobDatabase.HealthParams.id, KEY_SPO2_PREFERENCES to BlobDatabase.HealthParams.id),
            receiveInserts(2),
        )
    }

    @Test
    fun dataStaleOnWatchPrefsStillMarksTheRecordSynced() = runBlocking<Unit> {
        watch.answer = { BlobResponse.DataStale() }
        insertHealthSettings()
        start(setOf(ProtocolCapsFlag.SupportsHealthInsights, ProtocolCapsFlag.SupportsBlobDbVersion))
        receiveInserts(2)
        withTimeout(5.seconds) {
            database.healthSettingsDao()
                .dirtyRecordsForWatchInsert(watchId.asString, Clock.System.now().toEpochMilliseconds())
                .first { it.isEmpty() }
        }
    }

    private suspend fun insertHealthSettings() {
        val now = Clock.System.now().asMillisecond()
        val dao = database.healthSettingsDao()
        dao.insertOrReplace(HealthSettingsEntry("activityPreferences", ActivityPrefsValue().encodeToString(), now))
        dao.insertOrReplace(HealthSettingsEntry(KEY_SPO2_PREFERENCES, Spo2PreferencesValue(enabled = true).encodeToString(), now))
    }

    /** The key → database of the next [count] inserts, each answered with [FakeWatch.answer]. */
    private suspend fun receiveInserts(count: Int): Map<String, UByte> = buildMap {
        repeat(count) {
            val insert = withTimeout(10.seconds) { watch.sent.receive() }
            val key = when (insert) {
                is BlobCommand.InsertWithTimestampCommand -> insert.targetKey.get()
                is BlobCommand.InsertCommand -> insert.targetKey.get()
                else -> error("not an insert: $insert")
            }
            put(key.asByteArray().decodeToString().trimEnd('\u0000'), insert.database.get())
            watch.reply(insert)
        }
    }

    private suspend fun start(capabilities: Set<ProtocolCapsFlag>) {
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
            // enableWatchSettingsSync is on by default.
            libPebbleConfigFlow = LibPebbleConfigFlow(MutableStateFlow(LibPebbleConfig())),
            linkActivity = WatchLinkActivity(),
            notificationCatchUp = NotificationCatchUp(time, notificationConfig),
            strings = LibPebbleStringsFlow(MutableStateFlow(LibPebbleStrings())),
        ).init(
            watchType = WatchType.EMERY,
            unfaithful = false,
            previouslyConnected = true,
            capabilities = capabilities,
            firmwareVersion = FW_4_42,
        )
    }

    /** Answers BlobDB v2's version (1), mark-all-dirty and the watch prefs sync, and hands over each insert. */
    private class FakeWatch : PebbleProtocolHandler {
        val inbound = MutableSharedFlow<PebblePacket>(extraBufferCapacity = 16)
        override val inboundMessages: SharedFlow<PebblePacket> = inbound
        override val rawInboundMessages: Flow<ByteArray> = emptyFlow()
        val sent = Channel<BlobCommand>(Channel.UNLIMITED)
        var answer: () -> BlobResponse = { BlobResponse.Success() }

        override suspend fun send(message: PebblePacket, priority: PacketPriority) {
            when (message) {
                is BlobCommand -> sent.send(message)
                is BlobDB2Command.Version -> {
                    inbound.emit(BlobDB2Response.VersionResponseCmd().apply {
                        token.set(message.token.get())
                        version.set(1u)
                    })
                    inbound.emit(BlobDB2Command.SyncDone(database = BlobDatabase.WatchPrefs))
                }
                is BlobDB2Command.MarkAllDirty -> inbound.emit(
                    BlobDB2Response.MarkAllDirtyResponse(message.token.get(), BlobResponse.BlobStatus.Success)
                )
                else -> Unit
            }
        }

        override suspend fun send(message: ByteArray, priority: PacketPriority) = Unit

        suspend fun reply(command: BlobCommand) {
            inbound.emit(answer().apply { token.set(command.token.get()) })
        }
    }

    private companion object {
        val FW_4_42 = FirmwareVersion(
            stringVersion = "v4.42.0",
            timestamp = Instant.DISTANT_PAST,
            major = 4,
            minor = 42,
            patch = 0,
            suffix = null,
            gitHash = "",
            isRecovery = false,
            isDualSlot = false,
            isSlot0 = false,
        )
    }
}

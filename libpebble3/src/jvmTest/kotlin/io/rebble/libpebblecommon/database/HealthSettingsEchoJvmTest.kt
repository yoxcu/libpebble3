package io.rebble.libpebblecommon.database

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import coredev.BlobDatabase
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleConfigFlow
import io.rebble.libpebblecommon.database.dao.ValueParams
import io.rebble.libpebblecommon.database.entity.ActivityPrefsValue
import io.rebble.libpebblecommon.database.entity.ActivityPrefsValue.Companion.asBytes
import io.rebble.libpebblecommon.database.entity.HRMonitoringInterval
import io.rebble.libpebblecommon.database.entity.HealthGender
import io.rebble.libpebblecommon.database.entity.currentYear
import io.rebble.libpebblecommon.database.entity.setWatchSettings
import io.rebble.libpebblecommon.health.HealthSettings
import io.rebble.libpebblecommon.metadata.WatchType
import io.rebble.libpebblecommon.packets.blobdb.BlobResponse
import io.rebble.libpebblecommon.services.FirmwareVersion
import io.rebble.libpebblecommon.services.blobdb.DbWrite
import io.rebble.libpebblecommon.services.blobdb.WriteType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * stoandl: the health-settings echo loop (upstream aa974e3c). The watch knows only the age, so its copy of
 * the phone's activityPreferences comes back without the birth year. Storing it as is dropped the birth
 * year, re-deriving it made the record dirty again, and the next connection sent it once more, forever.
 */
class HealthSettingsEchoJvmTest {
    private val transport = "ED:86:0A:D4:B3:49"
    private val database = Room.inMemoryDatabaseBuilder<Database>()
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun watchEchoOfThePhonesActivityPreferencesChangesNothing() = runBlocking<Unit> {
        val dao = database.healthSettingsDao()
        val birthYear = currentYear() - 53 // 1973 in 2026
        dao.setWatchSettings(settings(ageYears = 53, birthYear = birthYear))
        // What BlobDB does once the watch has taken each record.
        dao.dirtyRecordsForWatchInsert(transport, Clock.System.now().toEpochMilliseconds()).first()
            .forEach { dao.markSyncedToWatch(transport, it, it.recordHashcode) }
        val sent = ActivityPrefsValue.fromString(dao.getEntry(KEY)!!.value)!!

        val echo = DbWrite(
            token = 1u,
            database = BlobDatabase.WatchPrefs,
            timestamp = (Clock.System.now() + 5.seconds).epochSeconds.toUInt(),
            key = KEY.encodeToByteArray().toUByteArray(),
            value = sent.asBytes(),
            writeType = WriteType.WriteBack,
        )
        assertEquals(BlobResponse.BlobStatus.Success, dao.handleWrite(echo, transport, PARAMS))

        assertEquals(birthYear, ActivityPrefsValue.fromString(dao.getEntry(KEY)!!.value)!!.birthYear)
        assertEquals(
            "a HealthParams record is dirty again",
            emptyList<String>(),
            dao.dirtyRecordsForWatchInsert(transport, Clock.System.now().toEpochMilliseconds()).first()
                .map { it.record.toString() },
        )
    }

    private fun settings(ageYears: Int, birthYear: Int) = HealthSettings(
        heightMm = 1800,
        weightDag = 8000,
        trackingEnabled = true,
        activityInsightsEnabled = true,
        sleepInsightsEnabled = true,
        ageYears = ageYears,
        birthYear = birthYear,
        gender = HealthGender.Male,
        imperialUnits = false,
        hrmEnabled = true,
        hrmMeasurementInterval = HRMonitoringInterval.TenMin,
        hrmActivityTrackingEnabled = true,
        restingHr = 60,
        elevatedHr = 100,
        maxHr = 167,
        hrZone1Threshold = 100,
        hrZone2Threshold = 117,
        hrZone3Threshold = 133,
    )

    private companion object {
        const val KEY = "activityPreferences"
        val PARAMS = ValueParams(
            platform = WatchType.EMERY,
            capabilities = emptySet(),
            firmwareVersion = FirmwareVersion(
                stringVersion = "v4.48.3",
                timestamp = Instant.DISTANT_PAST,
                major = 4,
                minor = 48,
                patch = 3,
                suffix = null,
                gitHash = "",
                isRecovery = false,
                isDualSlot = false,
                isSlot0 = false,
            ),
            libPebbleConfigFlow = LibPebbleConfigFlow(MutableStateFlow(LibPebbleConfig())),
        )
    }
}

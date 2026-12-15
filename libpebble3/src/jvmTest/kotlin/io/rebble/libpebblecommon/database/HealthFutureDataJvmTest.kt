package io.rebble.libpebblecommon.database

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.rebble.libpebblecommon.database.entity.HealthDataEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * stoandl: Housekeeping's clean-up of future-dated minutes (upstream a71337fb, after bad records logged
 * minutes far ahead): health_data rows more than a day past now go, nearer ones stay.
 */
class HealthFutureDataJvmTest {
    private val database = Room.inMemoryDatabaseBuilder<Database>()
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun rowsMoreThanADayAheadAreDeleted() = runBlocking<Unit> {
        val now = Clock.System.now()
        val soon = (now + 1.hours).epochSeconds
        val farAhead = (now + 2.days).epochSeconds
        val dao = database.healthDao()
        dao.insertHealthData(listOf(minute(soon), minute(farAhead)))

        // As Housekeeping calls it.
        assertEquals(1, dao.deleteHealthDataAfter((now + 1.days).epochSeconds))
        assertEquals(listOf(soon), dao.getHealthDataAfter(0).map { it.timestamp })
    }

    private fun minute(timestamp: Long) = HealthDataEntity(
        timestamp = timestamp,
        steps = 10,
        orientation = 0,
        intensity = 0,
        lightIntensity = 0,
        activeMinutes = 0,
        restingGramCalories = 0,
        activeGramCalories = 0,
        distanceCm = 0,
    )
}

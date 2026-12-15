package io.rebble.libpebblecommon.calendar

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.rebble.libpebblecommon.LibPebbleStrings
import io.rebble.libpebblecommon.LibPebbleStringsFlow
import io.rebble.libpebblecommon.WatchConfig
import io.rebble.libpebblecommon.asFlow
import io.rebble.libpebblecommon.connection.endpointmanager.blobdb.TimeProvider
import io.rebble.libpebblecommon.database.Database
import io.rebble.libpebblecommon.database.entity.CalendarEntity
import io.rebble.libpebblecommon.di.LibPebbleCoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * stoandl: a sync writes back only the system calendar's columns. It reads the rows, then asks the system
 * calendar for its calendars, which for stoandl's CalDAV sources takes seconds; writing the row it read
 * earlier back whole undid an icon or enabled flag the user set in between.
 */
class CalendarUserColumnsJvmTest {
    private val database = Room.inMemoryDatabaseBuilder<Database>()
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
    private val scope = LibPebbleCoroutineScope(Dispatchers.Default + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
        database.close()
    }

    @Test
    fun aChoiceMadeWhileTheSyncListsCalendarsStands() = runBlocking<Unit> {
        val dao = database.calendarDao()
        dao.insertOrReplace(calendar("a", "Home"))
        dao.insertOrReplace(calendar("b", "Work"))
        val listing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val eventsRead = CompletableDeferred<Unit>()
        val system = object : FakeSystemCalendar() {
            override suspend fun getCalendars(): List<CalendarEntity> {
                listing.complete(Unit)
                release.await()
                // Renamed on the server meanwhile: that still reaches the row.
                return listOf(calendar("a", "Home"), calendar("b", "Work (team)"))
            }

            override suspend fun getCalendarEvents(calendar: CalendarEntity, startDate: Instant, endDate: Instant): List<CalendarEvent> {
                eventsRead.complete(Unit)
                return emptyList()
            }
        }
        PhoneCalendarSyncer(
            timelinePinDao = database.timelinePinDao(),
            calendarDao = dao,
            timeProvider = object : TimeProvider { override fun now(): Instant = Clock.System.now() },
            systemCalendar = system,
            libPebbleCoroutineScope = scope,
            timelineReminderDao = database.timelineReminderDao(),
            watchConfig = WatchConfig().asFlow(),
            vibePatternDao = database.vibePatternDao(),
            strings = LibPebbleStringsFlow(MutableStateFlow(LibPebbleStrings())),
        ).init()

        withTimeout(10.seconds) { listing.await() }
        val work = dao.getAll().single { it.platformId == "b" }
        dao.setIconCode(work.id, "system://generic_email")
        dao.setEnabled(work.id, false)
        release.complete(Unit)
        withTimeout(10.seconds) { eventsRead.await() }

        val after = dao.getAll().single { it.platformId == "b" }
        assertEquals("system://generic_email", after.iconCode)
        assertEquals(false, after.enabled)
        assertEquals("Work (team)", after.name)
    }

    private fun calendar(platformId: String, name: String) = CalendarEntity(
        platformId = platformId,
        name = name,
        ownerName = "",
        ownerId = "",
        color = 0,
        enabled = true,
    )

    private abstract class FakeSystemCalendar : SystemCalendar {
        override suspend fun enableSyncForCalendar(calendar: CalendarEntity) = Unit
        override fun registerForCalendarChanges(): Flow<Unit>? = null
        override fun hasPermission(): Boolean = true
        override suspend fun createEvent(calendarId: String, event: NewCalendarEvent): String? = null
        override suspend fun defaultCalendarPlatformId(): String? = null
        override fun supportsPinActions(): Boolean = false
    }
}

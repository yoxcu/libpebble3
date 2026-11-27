package io.rebble.libpebblecommon.database.entity

import coredev.BlobDatabase
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleConfigFlow
import io.rebble.libpebblecommon.database.asMillisecond
import io.rebble.libpebblecommon.database.dao.ValueParams
import io.rebble.libpebblecommon.metadata.WatchType
import io.rebble.libpebblecommon.services.FirmwareVersion
import io.rebble.libpebblecommon.services.blobdb.DbWrite
import io.rebble.libpebblecommon.services.blobdb.WriteType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

private val TIMESTAMP = Instant.fromEpochSeconds(1760745600)

private fun params(tag: String) = ValueParams(
    platform = WatchType.EMERY,
    capabilities = emptySet(),
    firmwareVersion = FirmwareVersion.from(
        tag = tag,
        isRecovery = false,
        gitHash = "",
        timestamp = Instant.DISTANT_PAST,
        isDualSlot = false,
        isSlot0 = false,
    )!!,
    libPebbleConfigFlow = LibPebbleConfigFlow(MutableStateFlow(LibPebbleConfig())),
)

private fun item(pref: WatchPref<*>, value: String) = WatchPrefItem(
    id = pref.id,
    value = value,
    timestamp = TIMESTAMP.asMillisecond(),
)

private fun write(key: UByteArray, value: UByteArray) = DbWrite(
    token = 1.toUShort(),
    database = BlobDatabase.WatchPrefs,
    timestamp = TIMESTAMP.epochSeconds.toUInt(),
    key = key,
    value = value,
    writeType = WriteType.WriteBack,
)

/** The PebbleOS 4.42 Quiet Time schedule slots (do_not_disturb.h `DoNotDisturbScheduleSlot`, do_not_disturb.c). */
class QuietTimeSlotTest {
    private val night = QuietTimeSchedule(22, 0, 7, 0)
    private val mondayWednesday = 0x02 or 0x08
    private val custom = QuietTimeSlot(true, true, QuietTimeSlot.KIND_CUSTOM, 0x08, night, legacy = false) // Wednesday

    // 2026-10-05 is a Monday.
    private fun at(day: Int, hour: Int, minute: Int = 0) = LocalDateTime(2026, 10, day, hour, minute)
    private val monday = 5
    private val wednesday = 7
    private val thursday = 8

    @Test
    fun theFiveSlotsAreTheFirmwaresKeysFrom4_42() {
        assertEquals(
            listOf("qtSchedule0", "qtSchedule1", "qtSchedule2", "qtSchedule3", "qtSchedule4"),
            QuietTimeSlotWatchPref.entries.map { it.id },
        )
        assertSame(QuietTimeSlotWatchPref.QuietTimeSlot2, WatchPref.from("qtSchedule2"))
        assertEquals(WatchPrefMinFirmware(4, 42), QuietTimeSlotWatchPref.QuietTimeSlot0.minFirmware)
        assertEquals(QuietTimeSlot.UNUSED, QuietTimeSlotWatchPref.QuietTimeSlot4.defaultValue)
    }

    @Test
    fun sendsTheNineByteStructAndReadsItBack() {
        val slot = QuietTimeSlot(true, false, QuietTimeSlot.KIND_CUSTOM, mondayWednesday, QuietTimeSchedule(22, 30, 7, 5), legacy = true)
        val pref = QuietTimeSlotWatchPref.QuietTimeSlot1
        val sent = item(pref, pref.encodeValue(slot))
        val bytes = sent.value(params("v4.42.0"))
        assertContentEquals(ubyteArrayOf(1u, 0u, 3u, 0x0Au, 22u, 30u, 7u, 5u, 1u), bytes)
        val received = write(sent.key(), bytes!!).asWatchPrefItem(params("v4.42.0"))
        assertEquals(slot, pref.decodeValue(received!!.value))
    }

    @Test
    fun sundayIsBitZero() {
        val sunday = QuietTimeSlot.fromBytes(ubyteArrayOf(1u, 1u, 3u, 0x01u, 9u, 0u, 10u, 0u, 0u))!!
        assertEquals("Sun 09:00-10:00", sunday.text())
        assertTrue(sunday.isActiveAt(LocalDateTime(2026, 10, 4, 9, 30))) // a Sunday
        assertFalse(sunday.isActiveAt(at(monday, 9, 30)))
    }

    @Test
    fun anUnusedSlotIsAllZerosEitherWay() {
        val pref = QuietTimeSlotWatchPref.QuietTimeSlot3
        assertContentEquals(UByteArray(9), item(pref, pref.encodeValue(QuietTimeSlot.UNUSED)).value(params("v4.47.3")))
        assertEquals(QuietTimeSlot.UNUSED, QuietTimeSlot.fromBytes(ubyteArrayOf(0u, 1u, 3u, 8u, 22u, 0u, 7u, 0u, 0u)))
    }

    @Test
    fun aRecordOfAnotherLengthIsRejected() {
        val key = item(QuietTimeSlotWatchPref.QuietTimeSlot0, "").key()
        assertNull(write(key, ubyteArrayOf(1u, 1u, 0u, 0u, 22u, 0u, 7u, 0u)).asWatchPrefItem(params("v4.42.0")))
        assertNull(write(key, UByteArray(10)).asWatchPrefItem(params("v4.42.0")))
        assertNull(QuietTimeSlot.fromBytes(UByteArray(4)))
    }

    @Test
    fun isValidLikeTheFirmware() {
        assertTrue(custom.isValid())
        assertFalse(custom.copy(days = 0).isValid(), "custom days need a day")
        assertFalse(custom.copy(days = 0x80).isValid(), "and no bit past Saturday")
        assertTrue(custom.copy(kind = QuietTimeSlot.KIND_WEEKDAYS, days = 0).isValid(), "other kinds ignore the days")
        assertFalse(custom.copy(kind = 4).isValid())
        assertFalse(custom.copy(schedule = QuietTimeSchedule(24, 0, 7, 0)).isValid())
        assertFalse(custom.copy(schedule = QuietTimeSchedule(22, 0, 7, 60)).isValid())
    }

    @Test
    fun anInvalidSlotIsNotSent() {
        val pref = QuietTimeSlotWatchPref.QuietTimeSlot0
        assertNull(item(pref, pref.encodeValue(custom.copy(days = 0))).value(params("v4.47.3")))
    }

    @Test
    fun aPeriodPastMidnightBelongsToTheDayItStarts() {
        assertTrue(custom.isActiveAt(at(wednesday, 22, 0)))
        assertTrue(custom.isActiveAt(at(thursday, 2, 0)))
        assertFalse(custom.isActiveAt(at(thursday, 7, 0)))
        assertFalse(custom.isActiveAt(at(wednesday, 2, 0)))
        assertFalse(custom.isActiveAt(at(thursday, 22, 0)))
    }

    @Test
    fun aLegacySlotKeepsTheOldRule() {
        // The old weekday schedule: every weekday is quiet after the start and before the end.
        val legacy = QuietTimeSlot(true, true, QuietTimeSlot.KIND_WEEKDAYS, 0, night, legacy = true)
        assertTrue(legacy.isActiveAt(at(monday, 2, 0)))
        assertFalse(legacy.copy(legacy = false).isActiveAt(at(monday, 2, 0)), "Sunday night isn't a weekday's")
        assertFalse(legacy.isActiveAt(LocalDateTime(2026, 10, 10, 2, 0)), "Saturday 02:00 is the weekend's")
    }

    @Test
    fun startEqualToEndIsNever() {
        val zero = custom.copy(kind = QuietTimeSlot.KIND_EVERY_DAY, schedule = QuietTimeSchedule(22, 0, 22, 0))
        assertFalse(zero.isActiveAt(at(wednesday, 22, 0)))
        assertFalse(zero.copy(legacy = true).isActiveAt(at(wednesday, 23, 0)))
    }

    @Test
    fun unusedOrDisabledSlotsAreNeverActive() {
        assertFalse(custom.copy(enabled = false).isActiveAt(at(wednesday, 23, 0)))
        assertFalse(custom.copy(used = false).isActiveAt(at(wednesday, 23, 0)))
    }

    @Test
    fun theTextFormRoundTrips() {
        for (text in listOf("weekdays 22:00-07:00", "off weekends 00:00-06:00", "every day 13:00-14:30", "Mon,Wed 22:00-07:00", "none")) {
            assertEquals(text, QuietTimeSlot.parse(text, null)!!.text(), text)
        }
        assertEquals("Mon,Wed 22:00-07:00", QuietTimeSlot.parse(" off  wednesday, mon 22:00 - 7:00 ", null)!!.copy(enabled = true).text())
        assertEquals(mondayWednesday, QuietTimeSlot.parse("Mon,Wed 22:00-07:00", null)!!.days)
        assertNull(QuietTimeSlot.parse("Funday 22:00-07:00", null))
        assertNull(QuietTimeSlot.parse("weekdays", null))
        assertNull(QuietTimeSlot.parse("weekdays 25:00-07:00", null))
        assertNull(QuietTimeSlot.parse("22:00-07:00", null))
    }

    @Test
    fun aMigratedSlotStaysLegacyOnlyWhileItsDaysDo() {
        val migrated = QuietTimeSlot(true, true, QuietTimeSlot.KIND_WEEKDAYS, 0, night, legacy = true)
        assertTrue(QuietTimeSlot.parse("off weekdays 23:00-06:00", migrated)!!.legacy)
        assertTrue(QuietTimeSlot.parse("Mon,Tue,Wed,Thu,Fri 23:00-06:00", migrated)!!.legacy, "the same days")
        assertFalse(QuietTimeSlot.parse("Mon,Tue 23:00-06:00", migrated)!!.legacy)
        assertFalse(QuietTimeSlot.parse("weekdays 23:00-06:00", null)!!.legacy)
    }

    @Test
    fun theLegacyKeysAreNotSentToSlotFirmware() {
        val weekday = item(ScheduleWatchPref.QuietTimeWeekdaySchedule, "22:00-07:00")
        assertNotNull(weekday.value(params("v4.41.2")))
        assertNull(weekday.value(params("v4.42.0")))
        assertNull(item(BoolWatchPref.QuietTimeWeekendScheduleEnabled, "1").value(params("v4.47.3")))
        assertEquals(QuietTimeSlotWatchPref.retiredLegacy, WatchPref.enumeratePrefs().filter { it.retiredFrom != null }.toSet())
        assertEquals(WatchPrefMinFirmware(4, 42), ScheduleWatchPref.QuietTimeWeekendSchedule.retiredFrom)
    }

    @Test
    fun theWatchsOwnLegacyWritesAreStillStored() {
        val weekday = item(ScheduleWatchPref.QuietTimeWeekdaySchedule, "22:00-07:00")
        assertEquals(weekday, write(weekday.key(), ubyteArrayOf(22u, 0u, 7u, 0u)).asWatchPrefItem(params("v4.47.3")))
    }

    @Test
    fun theSlotsAreNotSentBefore4_42() {
        val pref = QuietTimeSlotWatchPref.QuietTimeSlot0
        assertNull(item(pref, pref.encodeValue(custom)).value(params("v4.41.2")))
    }
}

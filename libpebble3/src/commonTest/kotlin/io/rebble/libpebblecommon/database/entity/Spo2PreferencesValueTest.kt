package io.rebble.libpebblecommon.database.entity

import io.rebble.libpebblecommon.database.entity.Spo2PreferencesValue.Companion.asBytes
import io.rebble.libpebblecommon.database.entity.Spo2PreferencesValue.Companion.encodeToString
import io.rebble.libpebblecommon.health.HealthSettings
import io.rebble.libpebblecommon.services.FirmwareVersion
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

private fun fw(major: Int, minor: Int, patch: Int) = FirmwareVersion(
    stringVersion = "v$major.$minor.$patch",
    timestamp = Instant.DISTANT_PAST,
    major = major,
    minor = minor,
    patch = patch,
    suffix = null,
    gitHash = "",
    isRecovery = false,
    isDualSlot = false,
    isSlot0 = false,
)

private fun settings(enabled: Boolean, interval: HRMonitoringInterval) = HealthSettings(
    heightMm = 1700, weightDag = 7000, trackingEnabled = true, activityInsightsEnabled = false,
    sleepInsightsEnabled = false, ageYears = 35, gender = HealthGender.Other, imperialUnits = false,
    hrmEnabled = true, hrmMeasurementInterval = HRMonitoringInterval.TenMin, hrmActivityTrackingEnabled = false,
    restingHr = 70, elevatedHr = 100, maxHr = 190, hrZone1Threshold = 130, hrZone2Threshold = 154,
    hrZone3Threshold = 172, spo2Enabled = enabled, spo2MeasurementInterval = interval,
)

/** stoandl: ActivitySpO2Settings (`enabled`, `measurement_interval`, `activity_tracking_enabled`) both ways. */
class Spo2PreferencesValueTest {

    @Test
    fun `the 3 byte record from 4_42`() {
        val v = Spo2PreferencesValue(enabled = true, measurementInterval = HRMonitoringInterval.ThirtyMin)
        assertContentEquals(ubyteArrayOf(1u, 1u, 0u), v.asBytes(fw(4, 42, 0)))
        assertContentEquals(ubyteArrayOf(1u, 1u, 0u), v.asBytes(fw(4, 47, 3)))
    }

    @Test
    fun `nothing below 4_42`() {
        // v4.41.x stores a 1 byte interval-only record and refuses a write of another length.
        assertNull(Spo2PreferencesValue(enabled = true).asBytes(fw(4, 41, 1)))
        assertNull(Spo2PreferencesValue().asBytes(fw(4, 38, 2)))
    }

    @Test
    fun `the watch's bytes go back unchanged`() {
        val v = Spo2PreferencesValue.fromWatchBytes(ubyteArrayOf(1u, 2u, 1u), previous = null)
        assertEquals(Spo2PreferencesValue(true, HRMonitoringInterval.OneHour, activityTrackingEnabled = true), v)
        assertContentEquals(ubyteArrayOf(1u, 2u, 1u), v.asBytes(fw(4, 42, 0)))
        assertEquals(v, Spo2PreferencesValue.fromString(v.encodeToString()))
    }

    @Test
    fun `an interval code we can't name is kept`() {
        val previous = Spo2PreferencesValue(measurementInterval = HRMonitoringInterval.ThirtyMin)
        val v = Spo2PreferencesValue.fromWatchBytes(ubyteArrayOf(1u, 9u, 0u), previous)
        assertEquals(HRMonitoringInterval.ThirtyMin, v.measurementInterval)
        assertEquals(9.toByte(), v.unknownMeasurementInterval)
        assertContentEquals(ubyteArrayOf(1u, 9u, 0u), v.asBytes(fw(4, 42, 0)))
        // A save that leaves the interval alone hands the code back...
        val kept = Spo2PreferencesValue.from(settings(false, HRMonitoringInterval.ThirtyMin), v)
        assertContentEquals(ubyteArrayOf(0u, 9u, 0u), kept.asBytes(fw(4, 42, 0)))
        // ...a new interval replaces it.
        val picked = Spo2PreferencesValue.from(settings(true, HRMonitoringInterval.OneHour), v)
        assertContentEquals(ubyteArrayOf(1u, 2u, 0u), picked.asBytes(fw(4, 42, 0)))
    }

    @Test
    fun `a save keeps the watch's during-activities toggle`() {
        val previous = Spo2PreferencesValue(activityTrackingEnabled = true)
        val v = Spo2PreferencesValue.from(settings(true, HRMonitoringInterval.TenMin), previous)
        assertContentEquals(ubyteArrayOf(1u, 0u, 1u), v.asBytes(fw(4, 42, 0)))
        assertEquals(false, Spo2PreferencesValue.from(settings(true, HRMonitoringInterval.TenMin), null).activityTrackingEnabled)
    }

    @Test
    fun `a save that leaves SpO2 alone writes nothing`() {
        // A stored record: an unrelated profile save keeps it (and its timestamp), so a wrist change
        // that hasn't synced yet isn't overwritten.
        val stored = Spo2PreferencesValue(enabled = false, measurementInterval = HRMonitoringInterval.ThirtyMin,
            activityTrackingEnabled = true)
        assertNull(Spo2PreferencesValue.toWrite(settings(false, HRMonitoringInterval.ThirtyMin), stored))
        // No record: the defaults aren't written.
        assertNull(Spo2PreferencesValue.toWrite(settings(false, HRMonitoringInterval.TenMin), null))
        // A change is, with the watch's during-activities toggle kept.
        assertEquals(stored.copy(enabled = true),
            Spo2PreferencesValue.toWrite(settings(true, HRMonitoringInterval.ThirtyMin), stored))
        assertEquals(Spo2PreferencesValue(enabled = true),
            Spo2PreferencesValue.toWrite(settings(true, HRMonitoringInterval.TenMin), null))
    }
}

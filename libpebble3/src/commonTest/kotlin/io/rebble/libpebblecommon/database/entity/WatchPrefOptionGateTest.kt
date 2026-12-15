package io.rebble.libpebblecommon.database.entity

import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleConfigFlow
import io.rebble.libpebblecommon.database.asMillisecond
import io.rebble.libpebblecommon.database.dao.ValueParams
import io.rebble.libpebblecommon.metadata.WatchType
import io.rebble.libpebblecommon.services.FirmwareVersion
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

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

private fun item(pref: WatchPref<*>, value: String) =
    WatchPrefItem(id = pref.id, value = value, timestamp = Instant.fromEpochSeconds(1760745600).asMillisecond())

/**
 * stoandl: an enum option newer than the watch's firmware waits like a key newer than its whitelist
 * (`optionMinFirmware`): v4.41 resets m/s and knots to Automatic, v4.37 has no vibe scores 15 to 20.
 */
class WatchPrefOptionGateTest {
    @Test
    fun windInKnotsWaitsFor4_42() {
        val knots = item(EnumWatchPref.WindSpeed, WindUnits.Knots.code.toString())
        assertNull(knots.value(params("v4.41.2")))
        assertNull(knots.value(params("v4.41.3")))
        assertContentEquals(ubyteArrayOf(4u), knots.value(params("v4.42.0")))
        assertNull(item(EnumWatchPref.WindSpeed, "3").value(params("v4.41.2")))
        assertContentEquals(ubyteArrayOf(2u), item(EnumWatchPref.WindSpeed, "2").value(params("v4.41.2")))
    }

    @Test
    fun theNewVibeScoresWaitFor4_38() {
        val heartbeat = item(EnumWatchPref.VibeScoreNotifications, VibeScore.Heartbeat.code.toString())
        assertNull(heartbeat.value(params("v4.37.0")))
        assertContentEquals(ubyteArrayOf(17u), heartbeat.value(params("v4.38.0")))
        assertNull(item(EnumWatchPref.VibeScoreAlarms, "20").value(params("v4.37.0")))
        assertContentEquals(ubyteArrayOf(14u), item(EnumWatchPref.VibeScoreAlarms, "14").value(params("v4.37.0")))
    }

    @Test
    fun theGateCoversTheNewOptionsOnly() {
        assertEquals(WatchPrefMinFirmware(4, 42), EnumWatchPref.WindSpeed.optionMinFirmware(WindUnits.MetersPerSecond.code))
        assertNull(EnumWatchPref.WindSpeed.optionMinFirmware(WindUnits.Mph.code))
        assertNull(EnumWatchPref.WindSpeed.optionMinFirmware(21u), "a code from the watch has no gate")
        listOf(EnumWatchPref.VibeScoreNotifications, EnumWatchPref.VibeScoreCalls, EnumWatchPref.VibeScoreAlarms)
            .forEach { pref ->
                assertEquals((15..20).toList(), (0..30).filter { pref.optionMinFirmware(it.toUByte()) != null }, pref.id)
            }
        assertNull(EnumWatchPref.MenuScrollVibe.optionMinFirmware(1u))
        assertNull(EnumWatchPref.Temperature.optionMinFirmware(2u))
    }

    @Test
    fun theBiggerStatusBarsShipWithTheKey() {
        val statusBar = EnumWatchPref.NotificationStatusBar
        assertNull(statusBar.optionMinFirmware(NotificationStatusBarStyle.BiggerBolder.code))
        assertNull(statusBar.optionMinFirmware(NotificationStatusBarStyle.Huge.code))
        val huge = item(statusBar, NotificationStatusBarStyle.Huge.code.toString())
        assertContentEquals(ubyteArrayOf(4u), huge.value(params("v4.48.0")))
        assertNull(huge.value(params("v4.47.3")), "the key itself waits for 4.48")
    }
}

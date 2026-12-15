package io.rebble.libpebblecommon.database.entity

import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleConfigFlow
import io.rebble.libpebblecommon.database.asMillisecond
import io.rebble.libpebblecommon.database.dao.ValueParams
import io.rebble.libpebblecommon.metadata.WatchType
import io.rebble.libpebblecommon.services.FirmwareVersion
import io.rebble.libpebblecommon.timeline.TimelineColor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant

private fun params(platform: WatchType, tag: String = "v4.48.0") = ValueParams(
    platform = platform,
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
    timestamp = Instant.fromEpochSeconds(1765843200).asMillisecond(),
)

/** The boards a pref is sent to (the fork's `boards`): a key its firmware build doesn't read stays home. */
class WatchPrefBoardGateTest {
    @Test
    fun legacyAppDisplayGoesOnlyToBoardsThatScaleApps() {
        val mode = item(EnumWatchPref.LegacyAppDisplay, LegacyAppRenderMode.ScaledNearest.code.toString())
        assertNull(mode.value(params(WatchType.FLINT)))
        assertContentEquals(ubyteArrayOf(LegacyAppRenderMode.ScaledNearest.code), mode.value(params(WatchType.EMERY)))
        assertContentEquals(ubyteArrayOf(LegacyAppRenderMode.ScaledNearest.code), mode.value(params(WatchType.GABBRO)))
    }

    @Test
    fun dynamicBacklightSkipsTheBoardWithoutIt() {
        val dynamic = item(EnumWatchPref.DynamicBacklightMode, BacklightDynamicMode.Standard.code.toString())
        assertNull(dynamic.value(params(WatchType.FLINT)))
        assertNotNull(dynamic.value(params(WatchType.EMERY)))
    }

    @Test
    fun touchKeysGoOnlyToTouchBoards() {
        assertNull(item(BoolWatchPref.TouchEnabled, "1").value(params(WatchType.FLINT)))
        assertContentEquals(ubyteArrayOf(1u), item(BoolWatchPref.TouchEnabled, "1").value(params(WatchType.EMERY)))
        // An ungated key with a board gate: held back on any firmware.
        assertNull(item(BoolWatchPref.QuietTimeTouchBacklight, "1").value(params(WatchType.FLINT, "v4.41.0")))
    }

    @Test
    fun watchfaceFitGoesOnlyToTheTime2() {
        val fit = item(EnumWatchPref.TimelineQuickViewUnsupportedFaces, TimelinePeekFaceMode.ShiftUp.code.toString())
        assertNull(fit.value(params(WatchType.GABBRO)))
        assertNull(fit.value(params(WatchType.FLINT)))
        assertContentEquals(ubyteArrayOf(TimelinePeekFaceMode.ShiftUp.code), fit.value(params(WatchType.EMERY)))
    }

    @Test
    fun theTable() {
        val touch = setOf(WatchType.EMERY, WatchType.GABBRO)
        val expected = mapOf(
            "legacyAppRenderMode" to touch,
            "touchEnabled" to touch,
            "touchNavMenuEnabled" to touch,
            "lightTouch" to touch,
            "dndTouchBacklight" to touch,
            "lightDynamicMode" to WatchType.entries.toSet() - WatchType.FLINT,
            "timelineQuickViewWatchfaceFit" to setOf(WatchType.EMERY),
            "themeHighlightColor" to setOf(WatchType.BASALT, WatchType.CHALK, WatchType.EMERY, WatchType.GABBRO),
        )
        val gated = WatchPref.enumeratePrefs().mapNotNull { p -> p.boards?.let { p.id to it } }.toMap()
        assertEquals(expected, gated)
        assertNull(item(ColorWatchPref.ThemeHighlightColor, TimelineColor.Cyan.identifier).value(params(WatchType.DIORITE)))
    }
}

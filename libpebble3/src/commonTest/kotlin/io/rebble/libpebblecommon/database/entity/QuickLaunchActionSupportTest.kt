package io.rebble.libpebblecommon.database.entity

import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleConfigFlow
import io.rebble.libpebblecommon.SystemAppIDs
import io.rebble.libpebblecommon.database.asMillisecond
import io.rebble.libpebblecommon.database.dao.ValueParams
import io.rebble.libpebblecommon.database.entity.QuickLaunchSetting.Companion.toJson
import io.rebble.libpebblecommon.metadata.WatchType
import io.rebble.libpebblecommon.services.FirmwareVersion
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Fork (stoandl): PebbleOS 4.39.0 registers the Quick Launch "Toggle Touch" action only on CONFIG_TOUCH
 * boards (obelix, getafix). Any other watch reads the UUID as an uninstalled app, and before 4.40 a tap
 * on that button reboots it, so the setting must not reach such a watch.
 */
class QuickLaunchActionSupportTest {
    private fun params(type: WatchType, tag: String) = ValueParams(
        platform = type,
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

    private fun item(pref: QuicklaunchWatchPref, enabled: Boolean, uuid: Uuid?) = WatchPrefItem(
        id = pref.id,
        value = QuickLaunchSetting(enabled, uuid).toJson(),
        timestamp = Instant.fromEpochSeconds(1760745600).asMillisecond(),
    )

    @Test
    fun toggleTouchIsTheFirmwaresUuid() {
        assertEquals(Uuid.parse("5cc5a4e8-150d-4ec3-9afc-965e3fdec3c3"), SystemAppIDs.TOUCH_TOGGLE_UUID)
        val support = assertNotNull(QuickLaunchActionSupport.of(SystemAppIDs.TOUCH_TOGGLE_UUID))
        assertEquals(WatchPrefMinFirmware(4, 39), support.minFirmware)
        assertEquals(setOf(WatchType.EMERY, WatchType.GABBRO), support.watchTypes)
    }

    @Test
    fun toggleTouchGoesOnlyToATouchWatchOn439() {
        val ql = item(QuicklaunchWatchPref.QlSingleClickUp, true, SystemAppIDs.TOUCH_TOGGLE_UUID)
        assertNotNull(ql.value(params(WatchType.EMERY, "v4.39.0")))
        assertNotNull(ql.value(params(WatchType.GABBRO, "v4.41.2")))
        assertNull(ql.value(params(WatchType.EMERY, "v4.38.2")))
        assertNull(ql.value(params(WatchType.FLINT, "v4.41.2")))
        assertNull(ql.value(params(WatchType.BASALT, "v4.4.2")))
    }

    /** Fork (stoandl): Clear Notification History is a system app from fw 4.38.0 on, on every board. */
    @Test
    fun clearNotificationsNeeds438OnAnyWatch() {
        assertEquals(Uuid.parse("d9c0d758-54bd-45b1-99ac-2a3a889350c9"), SystemAppIDs.CLEAR_NOTIFICATIONS_UUID)
        val clear = SystemAppIDs.CLEAR_NOTIFICATIONS_UUID
        val support = assertNotNull(QuickLaunchActionSupport.of(clear))
        assertEquals(WatchPrefMinFirmware(4, 38), support.minFirmware)
        assertEquals(WatchType.entries.toSet(), support.watchTypes)
        assertEquals(true, QuickLaunchActionSupport.isLaunchableOn(clear, WatchType.BASALT, params(WatchType.BASALT, "v4.38.0").firmwareVersion))
        assertEquals(true, QuickLaunchActionSupport.isLaunchableOn(clear, WatchType.FLINT, params(WatchType.FLINT, "v4.41.2").firmwareVersion))
        assertEquals(false, QuickLaunchActionSupport.isLaunchableOn(clear, WatchType.EMERY, params(WatchType.EMERY, "v4.37.0").firmwareVersion))
        assertEquals(false, QuickLaunchActionSupport.isLaunchableOn(clear, WatchType.BASALT, params(WatchType.BASALT, "v4.4.2").firmwareVersion))
        val ql = item(QuicklaunchWatchPref.QlUp, true, clear)
        assertNotNull(ql.value(params(WatchType.DIORITE, "v4.38.2")))
        assertNull(ql.value(params(WatchType.DIORITE, "v4.37.1")))
    }

    /** Fork (stoandl): "Nothing" is a system app from fw 4.38.0 on, on every board; it is no launchable shortcut. */
    @Test
    fun nothingNeeds438OnAnyWatch() {
        val nothing = SystemAppIDs.QUICK_LAUNCH_NOTHING_UUID
        assertEquals(Uuid.parse("de6da17f-1a10-4725-adbb-1efc22e43f04"), nothing)
        assertEquals(false, nothing in SystemAppIDs.SYSTEM_SHORTCUTS)
        val ql = item(QuicklaunchWatchPref.QlUp, true, nothing)
        WatchType.entries.forEach { type ->
            assertNotNull(ql.value(params(type, "v4.38.0")), "$type on 4.38.0")
            assertNull(ql.value(params(type, "v4.37.1")), "$type on 4.37.1")
        }
    }

    @Test
    fun otherActionsAndAppsGoEverywhere() {
        assertNull(QuickLaunchActionSupport.of(SystemAppIDs.QUIET_TIME_TOGGLE_UUID))
        assertNull(QuickLaunchActionSupport.of(null))
        val flint = params(WatchType.FLINT, "v4.41.2")
        assertNotNull(item(QuicklaunchWatchPref.QlUp, true, SystemAppIDs.BACKLIGHT_UUID).value(flint))
        assertNotNull(item(QuicklaunchWatchPref.QlUp, true, SystemAppIDs.MUSIC_APP_UUID).value(flint))
        // A disabled button runs nothing, whatever UUID it remembers.
        assertNotNull(item(QuicklaunchWatchPref.QlUp, false, SystemAppIDs.TOUCH_TOGGLE_UUID).value(flint))
    }

    /** The same rule for a launch (upstream's Watch State plugin launches any system shortcut). */
    @Test
    fun toggleTouchIsOnlyLaunchedOnATouchWatchOn439() {
        fun launchable(uuid: Uuid, type: WatchType, tag: String) =
            QuickLaunchActionSupport.isLaunchableOn(uuid, type, params(type, tag).firmwareVersion)
        val touch = SystemAppIDs.TOUCH_TOGGLE_UUID
        assertEquals(true, launchable(touch, WatchType.EMERY, "v4.39.0"))
        assertEquals(true, launchable(touch, WatchType.GABBRO, "v4.41.2"))
        assertEquals(false, launchable(touch, WatchType.EMERY, "v4.38.2"))
        assertEquals(false, launchable(touch, WatchType.FLINT, "v4.41.2"))
        assertEquals(false, launchable(touch, WatchType.BASALT, "v4.4.2"))
        assertEquals(true, launchable(SystemAppIDs.BACKLIGHT_UUID, WatchType.BASALT, "v4.4.2"))
        assertEquals(true, launchable(Uuid.random(), WatchType.FLINT, "v4.41.2"))
    }
}

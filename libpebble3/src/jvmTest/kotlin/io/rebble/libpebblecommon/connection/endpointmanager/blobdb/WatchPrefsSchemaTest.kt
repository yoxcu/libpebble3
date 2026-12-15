package io.rebble.libpebblecommon.connection.endpointmanager.blobdb

import com.russhwolf.settings.PropertiesSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Properties

/**
 * Fork (stoandl): when BlobDB asks a watch for all its prefs. A watch synced before the fork knew the Quiet Time
 * slots kept them to itself (its dirty flags were cleared by the Success answer), so it is asked once more.
 */
class WatchPrefsSchemaTest {
    private val settings = PropertiesSettings(Properties())
    private val watch = "ED:86:0A:D4:B3:49"

    @Test
    fun aWatchSyncedBeforeTheSlotsIsAskedOnce() {
        val stored = WatchPrefsSchema.stored(settings, watch)
        assertEquals(0, stored)
        assertTrue(WatchPrefsSchema.needsFullSync(unfaithful = false, previouslySynced = true, storedSchema = stored))

        WatchPrefsSchema.markCurrent(settings, watch)
        val now = WatchPrefsSchema.stored(settings, watch)
        assertFalse(WatchPrefsSchema.needsFullSync(unfaithful = false, previouslySynced = true, storedSchema = now))
        // Per watch: another one synced before the slots still is.
        assertEquals(0, WatchPrefsSchema.stored(settings, "AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun aWatchSyncedBeforeActivitySummaryMinuteIsAskedOnce() {
        assertEquals(2, WatchPrefsSchema.CURRENT)
        assertTrue(WatchPrefsSchema.needsFullSync(unfaithful = false, previouslySynced = true, storedSchema = 1))
    }

    @Test
    fun aWipedOrNewWatchIsAlwaysAsked() {
        WatchPrefsSchema.markCurrent(settings, watch)
        val now = WatchPrefsSchema.stored(settings, watch)
        assertTrue(WatchPrefsSchema.needsFullSync(unfaithful = true, previouslySynced = true, storedSchema = now))
        assertTrue(WatchPrefsSchema.needsFullSync(unfaithful = false, previouslySynced = false, storedSchema = now))
    }
}

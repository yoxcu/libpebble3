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
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * stoandl: a code the watch holds that is none of the pref's options (a vibe score newer than this
 * libpebble3) reads as [UnknownWatchPrefEnum] and is written back unchanged, not as the default.
 */
class EnumWatchPrefUnknownCodeTest {
    private val pref = EnumWatchPref.VibeScoreNotifications

    private val params = ValueParams(
        platform = WatchType.EMERY,
        capabilities = emptySet(),
        firmwareVersion = FirmwareVersion.from(
            tag = "v4.47.3",
            isRecovery = false,
            gitHash = "",
            timestamp = Instant.DISTANT_PAST,
            isDualSlot = false,
            isSlot0 = false,
        )!!,
        libPebbleConfigFlow = LibPebbleConfigFlow(MutableStateFlow(LibPebbleConfig())),
    )

    @Test
    fun anUnknownCodeDecodesVerbatim() {
        val decoded = pref.decodeValue("21")
        assertEquals(UnknownWatchPrefEnum(21u), decoded)
        assertEquals("Unknown (21)", decoded.displayName)
        assertTrue(decoded !in pref.options)
        assertEquals("21", pref.encodeValue(decoded))
    }

    @Test
    fun aKnownCodeAndAnUnparsableValueStayAsBefore() {
        assertEquals(VibeScore.Heartbeat, pref.decodeValue("17"))
        assertEquals(pref.defaultValue, pref.decodeValue(""))
        assertEquals(pref.defaultValue, pref.decodeValue("vibe"))
        assertEquals(WindUnits.FromDistance, EnumWatchPref.WindSpeed.decodeValue("x"))
        assertEquals(UnknownWatchPrefEnum(7u), EnumWatchPref.WindSpeed.decodeValue("7"))
    }

    @Test
    fun theStatusBarStylesOf4_48AreKnown() {
        val statusBar = EnumWatchPref.NotificationStatusBar
        assertEquals(NotificationStatusBarStyle.BiggerBolder, statusBar.decodeValue("3"))
        assertEquals(NotificationStatusBarStyle.Huge, statusBar.decodeValue("4"))
        assertEquals(UnknownWatchPrefEnum(5u), statusBar.decodeValue("5"))
    }

    @Test
    fun theWatchsByteSurvivesARoundTrip() {
        val write = DbWrite(
            token = 1.toUShort(),
            database = BlobDatabase.WatchPrefs,
            timestamp = 1760745600u,
            key = WatchPrefItem(pref.id, "0", Instant.fromEpochSeconds(1760745600).asMillisecond()).key(),
            value = ubyteArrayOf(21u),
            writeType = WriteType.WriteBack,
        )
        val received = write.asWatchPrefItem(params)!!
        assertEquals("21", received.value)
        val value = pref.decodeValue(received.value)
        val sent = received.copy(value = pref.encodeValue(value))
        assertContentEquals(ubyteArrayOf(21u), sent.value(params))
    }
}

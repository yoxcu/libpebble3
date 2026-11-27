package io.rebble.libpebblecommon.database.entity

import coredev.BlobDatabase
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.LibPebbleConfigFlow
import io.rebble.libpebblecommon.database.asMillisecond
import io.rebble.libpebblecommon.database.dao.ValueParams
import io.rebble.libpebblecommon.metadata.WatchType
import io.rebble.libpebblecommon.packets.ProtocolCapsFlag
import io.rebble.libpebblecommon.services.FirmwareVersion
import io.rebble.libpebblecommon.services.blobdb.DbWrite
import io.rebble.libpebblecommon.services.blobdb.WriteType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

private val TIMESTAMP = Instant.fromEpochSeconds(1760745600)

private val MULTI_PACK = setOf(ProtocolCapsFlag.SupportsMultipleLanguagePacks)

private fun params(tag: String, capabilities: Set<ProtocolCapsFlag> = emptySet()) = ValueParams(
    platform = WatchType.EMERY,
    capabilities = capabilities,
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

private val pref = EnumWatchPref.Language

private fun item(language: WatchLanguage) = WatchPrefItem(
    id = pref.id,
    value = pref.encodeValue(language),
    timestamp = TIMESTAMP.asMillisecond(),
)

private fun watchWrite(code: UByte) = DbWrite(
    token = 1.toUShort(),
    database = BlobDatabase.WatchPrefs,
    timestamp = TIMESTAMP.epochSeconds.toUInt(),
    key = item(WatchLanguage.Custom).key(),
    value = ubyteArrayOf(code),
    writeType = WriteType.WriteBack,
)

/** stoandl: the `language` pref upstream b117d9a4 dropped, kept for one-pack firmware (4.28 until multi-pack). */
class WatchLanguagePrefTest {
    @Test
    fun isTheFirmwaresShellLanguageKey() {
        assertSame(pref, WatchPref.from("language"))
        assertEquals(WatchLanguage.Custom, pref.defaultValue)
        assertEquals(listOf(0u.toUByte(), 1u.toUByte()), pref.options.map { it.code })
        assertEquals(WatchPrefMinFirmware(4, 28), pref.minFirmware)
        assertEquals(ProtocolCapsFlag.SupportsMultipleLanguagePacks, pref.retiredBy)
    }

    @Test
    fun lowerEdgeIs428() {
        assertNull(item(WatchLanguage.English).value(params("v4.27.4")))
        assertContentEquals(ubyteArrayOf(1u), item(WatchLanguage.English).value(params("v4.28.0")))
        assertContentEquals(ubyteArrayOf(0u), item(WatchLanguage.Custom).value(params("v4.41.3")))
    }

    @Test
    fun upperEdgeIsTheMultiPackCapability() {
        assertTrue(pref.isReadBy(emptySet()))
        assertFalse(pref.isReadBy(MULTI_PACK))
        assertNull(item(WatchLanguage.English).value(params("v4.42.0", MULTI_PACK)))
        assertNull(item(WatchLanguage.Custom).value(params("v4.44.2", MULTI_PACK)))
        // The capability decides, not the version: a 4.42 build without it still takes the key.
        assertContentEquals(ubyteArrayOf(1u), item(WatchLanguage.English).value(params("v4.42.0")))
    }

    @Test
    fun aOnePackWatchsRecordIsReadBack() {
        val received = watchWrite(1u).asWatchPrefItem(params("v4.41.1"))
        assertEquals(item(WatchLanguage.English), received)
        assertEquals(WatchLanguage.English, pref.decodeValue(received!!.value))
    }

    @Test
    fun aMultiPackWatchsSlotRecordIsIgnored() {
        assertNull(watchWrite(2u).asWatchPrefItem(params("v4.42.0", MULTI_PACK)))
        assertNull(watchWrite(1u).asWatchPrefItem(params("v4.44.2", MULTI_PACK)))
    }

    @Test
    fun noOtherPrefIsRetired() {
        assertEquals(listOf(pref), WatchPref.enumeratePrefs().filter { it.retiredBy != null })
    }
}

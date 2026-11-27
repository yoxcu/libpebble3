package io.rebble.libpebblecommon.connection.endpointmanager

import TestPebbleProtocolHandler
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.WatchConfigFlow
import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.connection.FirmwareUpdateCheckResult
import io.rebble.libpebblecommon.connection.FirmwareUpdateCheckState
import io.rebble.libpebblecommon.connection.PebbleSocketIdentifier
import io.rebble.libpebblecommon.connection.PhoneCapabilities
import io.rebble.libpebblecommon.connection.PlatformFlags
import io.rebble.libpebblecommon.connection.endpointmanager.FirmwareUpdater.FirmwareUpdateStatus
import io.rebble.libpebblecommon.connection.endpointmanager.putbytes.PutBytesSession
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.host.testJvmHost
import io.rebble.libpebblecommon.metadata.WatchHardwarePlatform
import io.rebble.libpebblecommon.packets.SystemMessage
import io.rebble.libpebblecommon.protocolhelpers.PebblePacket
import io.rebble.libpebblecommon.services.FirmwareVersion
import io.rebble.libpebblecommon.services.PutBytesService
import io.rebble.libpebblecommon.services.SystemService
import io.rebble.libpebblecommon.util.crc32
import io.rebble.libpebblecommon.web.FirmwareDownloader
import io.rebble.libpebblecommon.web.FirmwareUpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Fork (stoandl): an install that needs recovery (a dual-slot watch that wouldn't boot the build from its
 * other slot, a downgrade) is recorded as [PendingFirmwareInstalls.Reason.ViaPrf] and the watch rebooted into
 * PRF; [RealFirmwareUpdater.init] on the next connection continues it. stoandl's daemon used to drive this
 * itself (its FirmwareControlDowngradeTest); the fork owns it now, so its three properties are tested here:
 * recovery installs the slot-0 build, once, and a watch that came back on its normal firmware ends the
 * install as failed instead of leaving it pending.
 */
class FirmwareInstallViaPrfTest {
    private val scope = ConnectionCoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sent = CopyOnWriteArrayList<PebblePacket>()
    private val handler = TestPebbleProtocolHandler { sent.add(it) }
    private val watchConfig = WatchConfigFlow(MutableStateFlow(LibPebbleConfig()))
    private val identifier = PebbleSocketIdentifier("ED:86:0A:D4:B3:49")
    private val pending = PendingFirmwareInstalls()
    private val httpClient = HttpClient(MockEngine { error("nothing is downloaded here") })
    private val pbz = File.createTempFile("downgrade", ".pbz")

    private val noUpdates = object : FirmwareUpdateManager {
        override fun init(watchInfo: io.rebble.libpebblecommon.services.WatchInfo) = Unit
        override fun checkForUpdates(force: Boolean) = Unit
        override val availableUpdates: Flow<FirmwareUpdateCheckState> = emptyFlow()
    }

    @After
    fun tearDown() {
        scope.cancel()
        httpClient.close()
        pbz.delete()
    }

    private fun version(tag: String, recovery: Boolean = false) = FirmwareVersion.from(
        tag = tag,
        isRecovery = recovery,
        gitHash = "",
        timestamp = Instant.fromEpochSeconds(1_792_000_000),
        isDualSlot = true,
        isSlot0 = true,
    )!!

    private fun updater() = RealFirmwareUpdater(
        identifier = identifier,
        systemService = SystemService(handler, scope, PhoneCapabilities(emptySet()), PlatformFlags(0u), watchConfig),
        putBytesSession = PutBytesSession(PutBytesService(handler, scope)),
        firmwareDownloader = FirmwareDownloader(httpClient, AppContext(testJvmHost())),
        connectionCoroutineScope = scope,
        firmwareUpdateManager = noUpdates,
        pendingInstalls = pending,
        lastStates = LastFirmwareUpdateStates(),
        watchConfig = watchConfig,
    )

    /** A dual-slot bundle of v4.44.0 for asterix: slot 0's build is [SLOT0_SIZE] bytes, slot 1's [SLOT1_SIZE]. */
    private fun writeDualSlotPbz() {
        fun manifest(slot: Int, body: ByteArray): String {
            val crc = Buffer().apply { write(body) }.crc32(body.size.toLong())!!.toLong()
            return """{"manifestVersion":2,"generatedAt":0,"type":"firmware","firmware":{"name":"fw.bin",""" +
                """"type":"normal","timestamp":1792000000000,"commit":"","hwrev":"asterix","size":${body.size},""" +
                """"crc":$crc,"versionTag":"v4.44.0","slot":$slot}}"""
        }
        ZipOutputStream(pbz.outputStream()).use { zip ->
            listOf(0 to ByteArray(SLOT0_SIZE) { 1 }, 1 to ByteArray(SLOT1_SIZE) { 2 }).forEach { (slot, body) ->
                zip.putNextEntry(ZipEntry("slot$slot/manifest.json")); zip.write(manifest(slot, body).toByteArray()); zip.closeEntry()
                zip.putNextEntry(ZipEntry("slot$slot/fw.bin")); zip.write(body); zip.closeEntry()
            }
        }
    }

    /** What [RealFirmwareUpdater.rebootIntoPrfToInstall] leaves behind for the next connection. */
    private fun recordViaPrf(): FirmwareInstall {
        writeDualSlotPbz()
        val install = FirmwareInstall(
            update = FirmwareUpdateCheckResult.FoundUpdate(version("v4.44.0"), url = "", notes = "Sideloaded", installsDirectly = false),
            path = Path(pbz.absolutePath),
            trigger = FirmwareUpdateTrigger.Sideload,
        )
        pending.record(identifier, install, PendingFirmwareInstalls.Reason.ViaPrf)
        return install
    }

    private fun FirmwareUpdater.initIn(running: FirmwareVersion) =
        init(WatchHardwarePlatform.CORE_ASTERIX, runningSlot = null, supportsResume = false, runningFwVersion = running)

    private fun starts() = sent.filterIsInstance<SystemMessage.FirmwareUpdateStart>()

    @Test
    fun recoveryInstallsTheSlot0BuildOnce() = runBlocking<Unit> {
        recordViaPrf()
        val first = updater()
        first.initIn(version("v4.45.0", recovery = true))
        withTimeout(10.seconds) { while (starts().isEmpty()) delay(10) }
        val start = starts().single()
        assertEquals(0u, start.bytesAlreadyTransferred.get())
        assertEquals("the slot-0 build, not slot 1's", SLOT0_SIZE.toUInt(), start.bytesToSend.get())
        val state = first.firmwareUpdateState.first { it is FirmwareUpdateStatus.Active }
        assertEquals(FirmwareUpdateTrigger.Sideload, state.trigger)
        assertNotEquals("the PRF hand-off is used up", PendingFirmwareInstalls.Reason.ViaPrf, pending.get(identifier)?.reason)

        // The next connection, the watch in recovery again after a dropped link (no resumable transfer: this
        // watch doesn't support resume), doesn't start it again: the hand-off is used once.
        updater().initIn(version("v4.45.0", recovery = true))
        delay(500)
        assertEquals(1, starts().size)
    }

    @Test
    fun aWatchBackOnItsNormalFirmwareEndsTheInstallAsFailed() = runBlocking<Unit> {
        recordViaPrf()
        val u = updater()
        u.initIn(version("v4.45.0"))
        val state = u.firmwareUpdateState.value
        assertTrue(state.toString(), state is FirmwareUpdateStatus.NotInProgress.Idle)
        state as FirmwareUpdateStatus.NotInProgress.Idle
        assertTrue(state.lastFailure.toString(), state.lastFailure is IllegalStateException)
        assertTrue(state.lastFailure!!.message!!.contains("didn't reboot into recovery"))
        assertEquals(FirmwareUpdateTrigger.Sideload, state.trigger)
        assertNull("nothing left pending", pending.get(identifier))
        delay(300)
        assertTrue("nothing was sent", starts().isEmpty())
    }

    private companion object {
        const val SLOT0_SIZE = 12
        const val SLOT1_SIZE = 20
    }
}

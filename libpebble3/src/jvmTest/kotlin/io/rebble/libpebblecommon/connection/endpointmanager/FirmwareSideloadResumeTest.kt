package io.rebble.libpebblecommon.connection.endpointmanager

import TestPebbleProtocolHandler
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.WatchConfigFlow
import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.connection.FirmwareUpdateCheckState
import io.rebble.libpebblecommon.connection.PebbleSocketIdentifier
import io.rebble.libpebblecommon.connection.PhoneCapabilities
import io.rebble.libpebblecommon.connection.PlatformFlags
import io.rebble.libpebblecommon.connection.endpointmanager.FirmwareUpdater.FirmwareUpdateStatus
import io.rebble.libpebblecommon.connection.endpointmanager.putbytes.PutBytesSession
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.host.testJvmHost
import io.rebble.libpebblecommon.metadata.WatchHardwarePlatform
import io.rebble.libpebblecommon.packets.ObjectType
import io.rebble.libpebblecommon.packets.PutBytesAbort
import io.rebble.libpebblecommon.packets.PutBytesCommit
import io.rebble.libpebblecommon.packets.PutBytesInit
import io.rebble.libpebblecommon.packets.PutBytesInstall
import io.rebble.libpebblecommon.packets.PutBytesPut
import io.rebble.libpebblecommon.packets.PutBytesResponse
import io.rebble.libpebblecommon.packets.PutBytesResult
import io.rebble.libpebblecommon.packets.SystemMessage
import io.rebble.libpebblecommon.services.FirmwareVersion
import io.rebble.libpebblecommon.services.PutBytesService
import io.rebble.libpebblecommon.services.SystemService
import io.rebble.libpebblecommon.util.crc32
import io.rebble.libpebblecommon.web.FirmwareDownloader
import io.rebble.libpebblecommon.web.FirmwareUpdateManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Fork (stoandl): a sideloaded firmware that a disconnection interrupted goes on when the watch is back. This flashes
 * a watch with nobody asking again, so what it must never do is tested next to what it does: another file or
 * build, a watch that moved on meanwhile, an install already reported as failed, an automatic one outside the
 * host's rules, or a loop. Each [Link] is one connection of a simulated watch that keeps its flash between them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FirmwareSideloadResumeTest {
    private val watchConfig = MutableStateFlow(LibPebbleConfig())
    private val identifier = PebbleSocketIdentifier("ED:86:0A:D4:B3:49")
    private val pending = PendingFirmwareInstalls()
    private val httpClient = HttpClient(MockEngine { error("nothing is downloaded here") })
    private val pbz = File.createTempFile("sideload", ".pbz")
    private val links = mutableListOf<Link>()

    // The watch's flash, which outlives a connection.
    private val firmwareBank = Buffer()
    private val resourceBank = Buffer()

    @After
    fun tearDown() {
        httpClient.close()
        pbz.delete()
    }

    /** runTest runs what is scheduled until idle once the body ends, and a live link's hourly time sync never is. */
    private fun linkTest(body: TestScope.() -> Unit) = runTest {
        try { body() } finally { links.forEach { it.drop() } }
    }

    private val noUpdates = object : FirmwareUpdateManager {
        override fun init(watchInfo: io.rebble.libpebblecommon.services.WatchInfo) = Unit
        override fun checkForUpdates(force: Boolean) = Unit
        override val availableUpdates: Flow<FirmwareUpdateCheckState> = emptyFlow()
    }

    private fun version(tag: String, recovery: Boolean = false) = FirmwareVersion.from(
        tag = tag, isRecovery = recovery, gitHash = "", timestamp = Instant.fromEpochSeconds(1_790_000_000),
        isDualSlot = false, isSlot0 = false,
    )!!

    /** One connection. [acks] is how many Puts the watch takes before it falls silent. */
    private inner class Link(
        test: TestScope,
        running: FirmwareVersion,
        var acks: Int = Int.MAX_VALUE,
        val startStatus: SystemMessage.FirmwareUpdateStartStatus = SystemMessage.FirmwareUpdateStartStatus.Started,
        supportsResume: Boolean = true,
    ) {
        private val scope = ConnectionCoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val starts = mutableListOf<SystemMessage.FirmwareUpdateStart>()
        var completed = false
        private var bank = firmwareBank

        private val handler = TestPebbleProtocolHandler { packet ->
            fun ack() = PutBytesResponse().apply { result.set(PutBytesResult.ACK.value); cookie.set(7u) }
            when (packet) {
                is SystemMessage.FirmwareUpdateStatusRequest -> receivePacket(SystemMessage.FirmwareUpdateStatusResponse().apply {
                    // One byte less than written, as the watch counts.
                    val fw = (firmwareBank.size - 1).coerceAtLeast(0)
                    val res = (resourceBank.size - 1).coerceAtLeast(0)
                    firmwareBytesWritten.set(fw.toUInt())
                    firmwareCrc.set(firmwareBank.copy().crc32(fw) ?: 0u)
                    resourcesBytesWritten.set(res.toUInt())
                    resourcesCrc.set(resourceBank.copy().crc32(res) ?: 0u)
                })
                is SystemMessage.FirmwareUpdateStart -> {
                    starts.add(packet)
                    receivePacket(SystemMessage.FirmwareUpdateStartResponse().apply { response.set(startStatus.value) })
                }
                is PutBytesInit -> {
                    bank = if (packet.objectType.get() == ObjectType.FIRMWARE.value) firmwareBank else resourceBank
                    val kept = bank.copy()
                    bank.clear()
                    if (packet.resumeOffset.present) bank.write(kept, packet.resumeOffset.value.get().toLong())
                    receivePacket(ack())
                }
                is PutBytesPut -> if (acks-- > 0) {
                    bank.write(packet.payload.get().asByteArray())
                    receivePacket(ack())
                }
                is PutBytesCommit, is PutBytesInstall, is PutBytesAbort -> receivePacket(ack())
                is SystemMessage.FirmwareUpdateComplete -> completed = true
                else -> Unit
            }
        }
        private val system = SystemService(handler, scope, PhoneCapabilities(emptySet()), PlatformFlags(0u), WatchConfigFlow(watchConfig))
        private val putBytes = PutBytesService(handler, scope)
        val updater = RealFirmwareUpdater(
            identifier = identifier,
            systemService = system,
            putBytesSession = PutBytesSession(putBytes),
            firmwareDownloader = FirmwareDownloader(httpClient, AppContext(testJvmHost())),
            connectionCoroutineScope = scope,
            firmwareUpdateManager = noUpdates,
            pendingInstalls = pending,
            lastStates = LastFirmwareUpdateStates(),
            watchConfig = WatchConfigFlow(watchConfig),
        )
        val state get() = updater.firmwareUpdateState.value
        val failure get() = (state as? FirmwareUpdateStatus.NotInProgress.Idle)?.lastFailure?.message

        init {
            links.add(this)
            system.init()
            putBytes.init()
            test.runCurrent()
            updater.init(WatchHardwarePlatform.CORE_ASTERIX, runningSlot = null, supportsResume = supportsResume, runningFwVersion = running)
            test.runCurrent()
        }

        fun drop() = scope.cancel()
    }

    private fun bytes(size: Int, seed: Int) = ByteArray(size) { (it * 31 + seed).toByte() }

    private fun writePbz(tag: String = TARGET, timestamp: Long = 1_792_000_000_000) {
        fun crc(body: ByteArray) = Buffer().apply { write(body) }.crc32(body.size.toLong())!!.toLong()
        val fw = bytes(FW_SIZE, 1)
        val res = bytes(RES_SIZE, 2)
        val manifest = """{"manifestVersion":2,"generatedAt":0,"type":"firmware","firmware":{"name":"fw.bin",""" +
            """"type":"normal","timestamp":$timestamp,"commit":"","hwrev":"asterix","size":${fw.size},""" +
            """"crc":${crc(fw)},"versionTag":"$tag"},"resources":{"name":"res.pbpack","timestamp":$timestamp,""" +
            """"size":${res.size},"crc":${crc(res)}}}"""
        ZipOutputStream(pbz.outputStream()).use { zip ->
            listOf("manifest.json" to manifest.toByteArray(), "fw.bin" to fw, "res.pbpack" to res).forEach { (name, body) ->
                zip.putNextEntry(ZipEntry(name)); zip.write(body); zip.closeEntry()
            }
        }
    }

    /** Starts the sideload on [running] and drops the link once the watch has taken [acks] chunks. */
    private fun TestScope.interrupt(
        running: FirmwareVersion = version(OLD),
        acks: Int = 2,
        trigger: FirmwareUpdateTrigger = FirmwareUpdateTrigger.Sideload,
    ) {
        writePbz()
        val link = Link(this, running, acks)
        link.updater.sideloadFirmware(Path(pbz.absolutePath), trigger)
        runCurrent()
        assertTrue(link.state.toString(), link.state is FirmwareUpdateStatus.InProgress)
        link.drop()
        runCurrent()
        assertEquals(PendingFirmwareInstalls.Reason.Interrupted, pending.get(identifier)?.reason)
    }

    private fun assertFinished(link: Link) {
        assertTrue(link.state.toString(), link.state is FirmwareUpdateStatus.WaitingForReboot)
        assertTrue(link.completed)
        assertNull(pending.get(identifier))
        assertTrue(bytes(FW_SIZE, 1).contentEquals(firmwareBank.copy().readBytes()))
        assertTrue(bytes(RES_SIZE, 2).contentEquals(resourceBank.copy().readBytes()))
    }

    private fun Buffer.readBytes(): ByteArray = ByteArray(size.toInt()).also { b -> var n = 0; while (n < b.size) n += readAtMostTo(b, n, b.size) }

    /** Nothing was sent to the watch, and the install is over. */
    private fun assertEnded(link: Link, failure: String?) {
        assertTrue("nothing sent", link.starts.isEmpty())
        assertNull("record gone", pending.get(identifier))
        if (failure == null) assertNull(link.failure)
        else assertTrue(link.failure.toString(), link.failure?.contains(failure) == true)
    }

    @Test
    fun goesOnAtTheWatchsOffset() = linkTest {
        interrupt()
        val link = Link(this, version(OLD))
        assertEquals((2 * CHUNK - 1).toUInt(), link.starts.single().bytesAlreadyTransferred.get())
        assertEquals((FW_SIZE + RES_SIZE - 2 * CHUNK + 1).toUInt(), link.starts.single().bytesToSend.get())
        assertEquals(FirmwareUpdateTrigger.Sideload, link.state.trigger)
        assertFinished(link)
    }

    @Test
    fun aDropDuringTheResourcesStartsOver() = linkTest {
        interrupt(acks = 4) // three chunks of firmware, one of resources
        val link = Link(this, version(OLD))
        assertEquals(0u, link.starts.single().bytesAlreadyTransferred.get())
        assertFinished(link)
    }

    @Test
    fun aDowngradeAndAReflashGoOnToo() = linkTest {
        interrupt(running = version("v4.50.0"))
        assertFinished(Link(this, version("v4.50.0")))
        firmwareBank.clear(); resourceBank.clear()
        interrupt(running = version(TARGET))
        assertFinished(Link(this, version(TARGET)))
    }

    @Test
    fun aWatchThatMovedOnIsLeftAlone() = linkTest {
        interrupt()
        assertEnded(Link(this, version("v4.47.1")), "restarted on v4.47.1")
    }

    @Test
    fun aWatchThatAlreadyRunsItIsDone() = linkTest {
        interrupt()
        assertEnded(Link(this, version(TARGET)), failure = null)
    }

    @Test
    fun recoveryGoesOnWhateverItsVersion() = linkTest {
        interrupt(running = version("v4.50.0", recovery = true))
        assertFinished(Link(this, version("v4.50.0", recovery = true)))
    }

    @Test
    fun recoveryOfTheSameVersionIsNotTheInstalledFirmware() = linkTest {
        interrupt(running = version(TARGET, recovery = true))
        assertFinished(Link(this, version(TARGET, recovery = true)))
        firmwareBank.clear(); resourceBank.clear()
        interrupt(running = version(TARGET, recovery = true))
        assertEnded(Link(this, version(TARGET)), failure = null)
    }

    @Test
    fun backOnNormalFirmwareAfterARecoveryStartIsAFailure() = linkTest {
        interrupt(running = version("v4.50.0", recovery = true))
        assertEnded(Link(this, version("v4.50.0")), "restarted on v4.50.0")
    }

    @Test
    fun aRecoveryStepIsResumedAsWell() = linkTest {
        // What a downgrade leaves behind before the watch is in recovery; the drop comes while it installs there.
        writePbz()
        interrupt(running = version("v4.50.0"), acks = 1)
        pending.record(identifier, pending.get(identifier)!!.install, PendingFirmwareInstalls.Reason.ViaPrf)
        val prf = version("v4.50.0", recovery = true)
        val first = Link(this, prf, acks = 1)
        assertEquals(1, first.starts.size)
        first.drop()
        runCurrent()
        assertEquals(PendingFirmwareInstalls.Reason.Interrupted, pending.get(identifier)?.reason)
        assertFinished(Link(this, prf))
    }

    @Test
    fun anAutomaticInstallIsTheHostsToRetry() = linkTest {
        interrupt(trigger = FirmwareUpdateTrigger.AutoUpdate)
        val link = Link(this, version(OLD))
        advanceTimeBy(1.minutes)
        assertTrue(link.starts.isEmpty())
        assertEquals(FirmwareUpdateStatus.NotInProgress.Idle(), link.state)
        // Still recorded, but no longer as interrupted: the next disconnection is only a disconnection.
        assertEquals(PendingFirmwareInstalls.Reason.Postponed, pending.get(identifier)?.reason)
        link.drop()
        val next = Link(this, version(OLD))
        assertTrue(next.starts.isEmpty())
        assertEquals(PendingFirmwareInstalls.Reason.Postponed, pending.get(identifier)?.reason)
        // The host starts it again: from there it is an install like the first.
        next.updater.sideloadFirmware(Path(pbz.absolutePath), FirmwareUpdateTrigger.AutoUpdate)
        runCurrent()
        assertFinished(next)
    }

    @Test
    fun anAutomaticInstallThatHadFinishedIsDone() = linkTest {
        interrupt(trigger = FirmwareUpdateTrigger.AutoUpdate)
        assertEnded(Link(this, version(TARGET)), failure = null)
    }

    @Test
    fun anAutomaticInstallCutOffInRecoveryGoesOn() = linkTest {
        // The host installs nothing on a watch in recovery, so it would stay there.
        val prf = version("v4.47.0", recovery = true)
        interrupt(running = prf, acks = 0, trigger = FirmwareUpdateTrigger.AutoUpdate)
        repeat(MAX_SIDELOAD_RESUMES - 1) { n ->
            val link = Link(this, prf, acks = 0)
            assertEquals("resume ${n + 1}", 1, link.starts.size)
            link.drop()
            runCurrent()
        }
        val last = Link(this, prf)
        assertFinished(last)
        assertEquals(FirmwareUpdateTrigger.AutoUpdate, last.state.trigger)
    }

    @Test
    fun anAutomaticInstallInRecoveryGivesUpToo() = linkTest {
        val prf = version("v4.47.0", recovery = true)
        interrupt(running = prf, acks = 0, trigger = FirmwareUpdateTrigger.AutoUpdate)
        repeat(MAX_SIDELOAD_RESUMES) {
            Link(this, prf, acks = 0).drop()
            runCurrent()
        }
        assertEnded(Link(this, prf), "kept disconnecting")
    }

    @Test
    fun withoutTheCapabilityItEnds() = linkTest {
        interrupt()
        assertEnded(Link(this, version(OLD), supportsResume = false), "disconnected during the install")
    }

    @Test
    fun switchedOffItEnds() = linkTest {
        interrupt()
        watchConfig.value = watchConfig.value.let { it.copy(watchConfig = it.watchConfig.copy(autoResumeFirmwareUpdate = false)) }
        assertEnded(Link(this, version(OLD)), "disconnected during the install")
    }

    @Test
    fun aMissingFileEnds() = linkTest {
        interrupt()
        pbz.delete()
        assertEnded(Link(this, version(OLD)), "gone or changed")
    }

    @Test
    fun anotherVersionInTheFileEnds() = linkTest {
        interrupt()
        writePbz(tag = "v4.49.0")
        assertEnded(Link(this, version(OLD)), "gone or changed")
    }

    @Test
    fun aRebuildUnderTheSameTagEnds() = linkTest {
        interrupt()
        writePbz(timestamp = 1_792_000_777_000)
        assertEnded(Link(this, version(OLD)), "gone or changed")
    }

    @Test
    fun itGivesUpAfterFiveResumes() = linkTest {
        interrupt(acks = 0)
        repeat(MAX_SIDELOAD_RESUMES) { n ->
            val link = Link(this, version(OLD), acks = 0)
            assertEquals("resume ${n + 1}", 1, link.starts.size)
            link.drop()
            runCurrent()
        }
        assertEnded(Link(this, version(OLD)), "kept disconnecting")
        assertEnded(Link(this, version(OLD)), failure = null)
    }

    @Test
    fun aRefusalWithTheLinkUpIsFinal() = linkTest {
        writePbz()
        val link = Link(this, version(OLD), startStatus = SystemMessage.FirmwareUpdateStartStatus.Cancelled)
        link.updater.sideloadFirmware(Path(pbz.absolutePath), FirmwareUpdateTrigger.Sideload)
        runCurrent()
        assertTrue(link.failure.toString(), link.failure!!.contains("Cancelled"))
        advanceTimeBy(6.seconds)
        assertNull(pending.get(identifier))
        link.drop()
        assertEnded(Link(this, version(OLD)), failure = null)
    }

    @Test
    fun aWatchThatStopsAnsweringWithTheLinkUpIsAFailure() = linkTest {
        writePbz()
        val link = Link(this, version(OLD), acks = 1)
        link.updater.sideloadFirmware(Path(pbz.absolutePath), FirmwareUpdateTrigger.Sideload)
        advanceTimeBy(21.seconds) // PutBytesService's ack timeout
        assertNotNull("undecided: the link may be going", pending.get(identifier))
        advanceTimeBy(5.seconds)
        assertNull(pending.get(identifier))
        assertEquals("The watch stopped answering during the install", link.failure)
        link.drop()
        assertEnded(Link(this, version(OLD)), failure = null)
    }

    @Test
    fun aWatchThatStopsAnsweringBecauseItIsLeavingIsResumed() = linkTest {
        writePbz()
        val link = Link(this, version(OLD), acks = 1)
        link.updater.sideloadFirmware(Path(pbz.absolutePath), FirmwareUpdateTrigger.Sideload)
        advanceTimeBy(22.seconds)
        link.drop()
        advanceTimeBy(1.minutes)
        assertNotNull(pending.get(identifier))
        assertFinished(Link(this, version(OLD)))
    }

    @Test
    fun aRetryOutlivesTheFirstAttemptsCleanup() = linkTest {
        writePbz()
        val link = Link(this, version(OLD), acks = 1)
        link.updater.sideloadFirmware(Path(pbz.absolutePath), FirmwareUpdateTrigger.Sideload)
        advanceTimeBy(22.seconds)
        val first = pending.get(identifier)
        // The same file again within the grace: an equal record, but the retry's own.
        link.acks = 1
        link.updater.sideloadFirmware(Path(pbz.absolutePath), FirmwareUpdateTrigger.Sideload)
        runCurrent()
        assertTrue(first !== pending.get(identifier))
        advanceTimeBy(6.seconds)
        assertNotNull("the retry is still recorded", pending.get(identifier))
        assertTrue(link.state.toString(), link.state is FirmwareUpdateStatus.InProgress)
        link.drop()
        runCurrent()
        assertFinished(Link(this, version(OLD)))
    }

    private companion object {
        const val OLD = "v4.47.0"
        const val TARGET = "v4.48.0"
        const val CHUNK = PutBytesSession.APP_PUT_CHUNK_SIZE
        const val FW_SIZE = 3 * CHUNK
        const val RES_SIZE = 2 * CHUNK
    }
}

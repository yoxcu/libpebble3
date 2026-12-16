package io.rebble.libpebblecommon.locker

import io.rebble.libpebblecommon.ErrorTracker
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.WatchConfig
import io.rebble.libpebblecommon.connection.FirmwareUpdateCheckResult
import io.rebble.libpebblecommon.connection.PebbleDevice
import io.rebble.libpebblecommon.connection.UserFacingError
import io.rebble.libpebblecommon.connection.WatchManager
import io.rebble.libpebblecommon.connection.WebServices
import io.rebble.libpebblecommon.connection.fakeWatch
import io.rebble.libpebblecommon.database.dao.LockerEntryRealDao
import io.rebble.libpebblecommon.di.LibPebbleKoinComponent
import io.rebble.libpebblecommon.disk.pbw.PbwApp
import io.rebble.libpebblecommon.disk.pbw.toLockerEntry
import io.rebble.libpebblecommon.host.JvmLibPebble
import io.rebble.libpebblecommon.host.createJvmLibPebble
import io.rebble.libpebblecommon.host.testJvmHost
import io.rebble.libpebblecommon.metadata.WatchType
import io.rebble.libpebblecommon.services.WatchInfo
import io.rebble.libpebblecommon.web.LockerEntry as WebLockerEntry
import io.rebble.libpebblecommon.web.LockerModelWrapper
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import org.koin.core.Koin
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/** The androidHostTest pbw both store tests use: uuid [STORE_PBW_UUID], versionLabel 1.0, a root and a chalk build. */
internal const val STORE_PBW = "variant_root_and_chalk.pbw"
internal val STORE_PBW_UUID = Uuid.parse("5bfacb04-9449-461e-b3e6-7637d490ed53")

internal fun storePbwFile(): Path {
    val file = File.createTempFile("store-test", ".pbw").apply { deleteOnExit() }
    file.outputStream().use { out ->
        (StoreInstallJvmTest::class.java.classLoader.getResourceAsStream(STORE_PBW) ?: error("no $STORE_PBW")).use { it.copyTo(out) }
    }
    return Path(file.absolutePath)
}

internal fun storePbwBytes(): ByteArray =
    StoreInstallJvmTest::class.java.classLoader.getResourceAsStream(STORE_PBW)!!.use { it.readBytes() }

private val storeJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** A store app in the Rebble locker shape, decoded by libpebble3's own serializer (as the daemon builds it). */
internal fun storeEntry(
    uuid: Uuid = STORE_PBW_UUID,
    version: String? = "2.0",
    pbwLink: String = "https://pbw.invalid/rebble-pbws/pbw/r1.pbw",
): WebLockerEntry {
    val compat = """{"supported":true,"firmware":{"major":3}}"""
    val versionJson = version?.let { "\"$it\"" } ?: "null"
    return storeJson.decodeFromString(WebLockerEntry.serializer(), """
        {
          "id": "52a207a0a38509f36600003c", "uuid": "$uuid", "title": "Store Variant", "type": "watchapp",
          "category": "Tools", "version": $versionJson, "hearts": 42,
          "is_configurable": false, "is_timeline_enabled": false,
          "links": {
            "remove": "https://appstore-api.rebble.io/api/v1/locker/$uuid",
            "href": "https://appstore-api.rebble.io/api/v1/locker/$uuid",
            "share": "https://apps.rebble.io/application/52a207a0a38509f36600003c"
          },
          "developer": {"id": "dev-7", "name": "Store Dev", "contact_email": ""},
          "hardware_platforms": [
            {"sdk_version": "9.99", "pebble_process_info_flags": 77, "name": "chalk", "description": "round",
             "images": {"icon": "https://img.invalid/chalk-icon.png", "list": "https://img.invalid/chalk-list.png",
                        "screenshot": "https://img.invalid/chalk-shot.png"}},
            {"sdk_version": "9.99", "pebble_process_info_flags": 77, "name": "gabbro", "description": "big round",
             "images": {"icon": "", "list": "", "screenshot": "https://img.invalid/gabbro-shot.png"}}
          ],
          "compatibility": {"ios": {"supported": true}, "android": {"supported": true}, "aplite": $compat,
            "basalt": $compat, "chalk": $compat, "diorite": $compat, "emery": $compat},
          "companions": {"android": null, "ios": null},
          "pbw": {"file": "$pbwLink", "icon_resource_id": 0, "release_id": "r1"},
          "source": "https://github.invalid/dev/store-variant"
        }
    """.trimIndent())
}

/**
 * stoandl: a store app installed through `JvmLibPebble.installStoreApp` is a real locker entry (not a sideload),
 * its pbw cached under the store's version; removing it works with a host whose removeFromLocker answers locally;
 * and with the pbw download gate closed, an evicted one isn't fetched again.
 */
class StoreInstallJvmTest {
    private val removed = CopyOnWriteArrayList<Uuid>()
    private val webServices = object : WebServices {
        override suspend fun fetchLocker(): LockerModelWrapper? = null
        override suspend fun removeFromLocker(id: Uuid): Boolean = true.also { removed += id }
        override suspend fun checkForFirmwareUpdate(watch: WatchInfo, force: Boolean): FirmwareUpdateCheckResult =
            error("not in this test")
        override fun uploadMemfaultChunk(chunk: ByteArray, watchInfo: WatchInfo) {}
        override fun uploadAnalyticsHeartbeat(payload: ByteArray, watchInfo: WatchInfo) {}
    }
    private val other = Uuid.parse("00000000-0000-0000-0000-00000000c0de")

    private fun build(hosts: List<String>? = null): JvmLibPebble {
        assertNotNull(System.getProperty("libpebble3.hermeticHome"), "jvmTest must set libpebble3.hermeticHome")
        return createJvmLibPebble(
            testJvmHost(config = LibPebbleConfig(watchConfig = WatchConfig(pbwDownloadHosts = hosts)), webServices = webServices),
        )
    }

    private fun koin(): Koin = object : LibPebbleKoinComponent {}.getKoin()

    @AfterTest
    fun clean() = runBlocking {
        val koin = koin()
        val dao = koin.get<LockerEntryRealDao>()
        listOf(STORE_PBW_UUID, other).forEach { dao.markForDeletion(it) }
        val cache = koin.get<LockerPBWCache>()
        listOf(STORE_PBW_UUID, other).forEach { cache.deleteApp(it) }
    }

    @Test
    fun aStoreInstallIsARealLockerEntryWithItsAppstoreData() = runBlocking {
        val jvm = build()
        assertTrue(jvm.installStoreApp(storeEntry(), storePbwFile(), loadOnWatch = false))
        val entry = assertNotNull(koin().get<LockerEntryRealDao>().getEntry(STORE_PBW_UUID))
        assertFalse(entry.sideloaded)
        assertEquals("2.0", entry.version)
        val store = assertNotNull(entry.appstoreData)
        assertEquals("52a207a0a38509f36600003c", store.storeId)
        assertEquals("https://pbw.invalid/rebble-pbws/pbw/r1.pbw", store.pbwLink)
        assertEquals("dev-7", store.developerId)
        assertEquals(42, store.hearts)
        assertEquals("https://github.invalid/dev/store-variant", store.sourceLink)
        assertEquals("https://appstore-api.rebble.io/api/v1/locker/$STORE_PBW_UUID", store.removeLink)
        assertEquals("https://apps.rebble.io/application/52a207a0a38509f36600003c", store.shareLink)

        val app = assertIs<LockerWrapper.NormalApp>(koin().get<Locker>().getLockerApp(STORE_PBW_UUID).first())
        assertFalse(app.sideloaded)
        assertEquals("52a207a0a38509f36600003c", app.properties.storeId)
        assertEquals("dev-7", app.properties.developerId)
        assertEquals("https://pbw.invalid/rebble-pbws/pbw/r1.pbw", app.properties.pbwUrl)

        // Cached under the store's version, not the pbw's versionLabel (1.0): the watch's fetch asks for that one.
        val cache = koin().get<LockerPBWCache>()
        assertNotNull(cache.cachedPBWFileForApp(STORE_PBW_UUID, "2.0"))
        assertNull(cache.cachedPBWFileForApp(STORE_PBW_UUID, "1.0"))
    }

    @Test
    fun theBinariesComeFromThePbwAndTheImagesFromTheStore() = runBlocking {
        val jvm = build()
        val pbw = storePbwFile()
        jvm.installStoreApp(storeEntry(), pbw, loadOnWatch = false)
        val entry = assertNotNull(koin().get<LockerEntryRealDao>().getEntry(STORE_PBW_UUID))
        val fromPbw = PbwApp(pbw).toLockerEntry(Clock.System.now(), 0).platforms.associateBy { it.name }
        // Only the boards the pbw has a build for; the store's gabbro row has no binary here.
        assertEquals(fromPbw.keys, entry.platforms.map { it.name }.toSet())
        assertTrue(WatchType.CHALK.codename in fromPbw.keys)
        entry.platforms.forEach {
            val pbwPlatform = fromPbw.getValue(it.name)
            assertEquals(pbwPlatform.sdkVersion, it.sdkVersion)
            assertEquals(pbwPlatform.processInfoFlags, it.processInfoFlags)
            assertEquals(pbwPlatform.pbwIconResourceId, it.pbwIconResourceId)
        }
        val chalk = entry.platforms.single { it.name == WatchType.CHALK.codename }
        assertEquals("https://img.invalid/chalk-shot.png", chalk.screenshotImageUrl)
        assertEquals("https://img.invalid/chalk-list.png", chalk.listImageUrl)
        assertEquals("https://img.invalid/chalk-icon.png", chalk.iconImageUrl)
        assertEquals("round", chalk.description)
    }

    @Test
    fun aDownloadOfAnotherAppIsRefusedAndChangesNothing() = runBlocking {
        val jvm = build()
        assertFailsWith<IllegalArgumentException> {
            jvm.installStoreApp(storeEntry(uuid = other), storePbwFile(), loadOnWatch = false)
        }
        assertFailsWith<IllegalArgumentException> {
            jvm.installStoreApp(storeEntry(version = null), storePbwFile(), loadOnWatch = false)
        }
        val dao = koin().get<LockerEntryRealDao>()
        assertNull(dao.getEntry(other))
        assertNull(dao.getEntry(STORE_PBW_UUID))
        val cache = koin().get<LockerPBWCache>()
        assertTrue(cache.allCachedVersions().keys.none { it == other.toString() || it == STORE_PBW_UUID.toString() })
    }

    @Test
    fun anUpdateKeepsTheEntrysLocalState() = runBlocking {
        val jvm = build()
        jvm.installStoreApp(storeEntry(version = "2.0"), storePbwFile(), loadOnWatch = false)
        val dao = koin().get<LockerEntryRealDao>()
        val first = assertNotNull(dao.getEntry(STORE_PBW_UUID))
        dao.insertOrReplaceAndOrder(first.copy(hiddenInLauncher = true, watchPermissions = 3), 50)
        val before = assertNotNull(dao.getEntry(STORE_PBW_UUID))

        jvm.installStoreApp(storeEntry(version = "2.1"), storePbwFile(), loadOnWatch = false)
        val after = assertNotNull(dao.getEntry(STORE_PBW_UUID))
        assertEquals("2.1", after.version)
        assertEquals(before.orderIndex, after.orderIndex)
        assertTrue(after.hiddenInLauncher)
        assertEquals(3, after.watchPermissions)
        assertEquals(listOf("2.1"), koin().get<LockerPBWCache>().allCachedVersions()[STORE_PBW_UUID.toString()])
    }

    @Test
    fun removingAStoreAppAsksTheHostAndDeletesTheEntryAndItsPbw() = runBlocking {
        val jvm = build()
        jvm.installStoreApp(storeEntry(), storePbwFile(), loadOnWatch = false)
        noWatches()
        assertTrue(koin().get<Locker>().removeApp(STORE_PBW_UUID))
        assertEquals(listOf(STORE_PBW_UUID), removed.toList())
        assertNull(koin().get<LockerEntryRealDao>().getEntry(STORE_PBW_UUID))
        assertNull(koin().get<LockerPBWCache>().cachedPBWFileForApp(STORE_PBW_UUID, "2.0"))
    }

    @Test
    fun withTheGateClosedAnEvictedStoreAppIsNotFetchedAgain() = runBlocking {
        val jvm = build(hosts = emptyList())
        val koin = koin()
        val errors = CopyOnWriteArrayList<UserFacingError>()
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            koin.get<ErrorTracker>().userFacingErrors.collect { errors += it }
        }
        try {
            jvm.installStoreApp(storeEntry(), storePbwFile(), loadOnWatch = false)
            val cache = koin.get<LockerPBWCache>()
            cache.deleteApp(STORE_PBW_UUID)
            assertFailsWith<IllegalStateException> { cache.getPBWFileForApp(STORE_PBW_UUID, "2.0", koin.get<Locker>()) }
            assertNull(cache.cachedPBWFileForApp(STORE_PBW_UUID, "2.0"))
            // A dial would have failed (.invalid) and been reported; a closed gate is policy, not an error.
            assertTrue(errors.none { it is UserFacingError.FailedToDownloadPbw }, "$errors")
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun aWatchThatNeverTakesTheAppEndsTheWaitWithFalseAndKeepsTheInstall() = runBlocking<Unit> {
        build()
        watches(listOf(fakeWatch(connected = true)))
        try {
            val started = TimeSource.Monotonic.markNow()
            assertFalse(koin().get<Locker>().installStoreApp(storeEntry(), storePbwFile(), loadOnWatch = true, launchTimeout = 300.milliseconds))
            assertTrue(started.elapsedNow() < 20.seconds, "the wait ends at its timeout")
            assertNotNull(koin().get<LockerEntryRealDao>().getEntry(STORE_PBW_UUID))
            assertNotNull(koin().get<LockerPBWCache>().cachedPBWFileForApp(STORE_PBW_UUID, "2.0"))
        } finally {
            noWatches()
        }
    }

    /** removeApp waits on `WatchManager.watches`, which has no value until init() has loaded the known watches. */
    private fun noWatches() = watches(emptyList())

    @Suppress("UNCHECKED_CAST")
    private fun watches(list: List<PebbleDevice>) {
        val manager = koin().get<WatchManager>()
        val field = WatchManager::class.java.getDeclaredField("_watches").apply { isAccessible = true }
        (field.get(manager) as MutableStateFlow<List<PebbleDevice>?>).value = list
    }
}

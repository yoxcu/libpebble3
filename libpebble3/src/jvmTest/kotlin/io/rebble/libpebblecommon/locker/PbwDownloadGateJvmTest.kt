package io.rebble.libpebblecommon.locker

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.rebble.libpebblecommon.ErrorTracker
import io.rebble.libpebblecommon.WatchConfig
import io.rebble.libpebblecommon.asFlow
import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.database.dao.LockerEntryRealDao
import io.rebble.libpebblecommon.di.LibPebbleKoinComponent
import io.rebble.libpebblecommon.host.createJvmLibPebble
import io.rebble.libpebblecommon.host.testJvmHost
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * stoandl: `WatchConfig.pbwDownloadHosts`, the host's gate on the one pbw download libpebble3 makes on its own
 * (StaticLockerPBWCache.handleCacheMiss: the watch's app fetch and the update prefetch). Empty: no request at all;
 * a list: https to those hosts only, every redirect hop checked before it is dialled; null: upstream's plain get.
 */
class PbwDownloadGateJvmTest {
    private val app = STORE_PBW_UUID
    private val otherApp = Uuid.parse("00000000-0000-0000-0000-0000000057a1")
    private val version = "3.2"
    private val first = "https://a.example/pbw/$app.pbw"
    private val requests = CopyOnWriteArrayList<String>()
    private val pbwBytes = storePbwBytes()

    private sealed interface Reply
    private object Pbw : Reply
    private class Redirect(val to: String) : Reply
    /** [size] bytes, with a Content-Length ([declared]) or streamed without one. */
    private class Big(val size: Long, val declared: Boolean) : Reply

    private val graph = run {
        createJvmLibPebble(testJvmHost())
        object : LibPebbleKoinComponent {}.getKoin()
    }
    private val locker = graph.get<Locker>()

    private fun cache(hosts: List<String>?, vararg routes: Pair<String, Reply>): StaticLockerPBWCache {
        val byUrl = routes.toMap()
        val engine = MockEngine { request ->
            val url = request.url.toString()
            requests += url
            when (val reply = byUrl[url]) {
                Pbw -> respond(pbwBytes, HttpStatusCode.OK)
                is Redirect -> respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, reply.to))
                is Big -> if (reply.declared) {
                    respond(ByteArray(reply.size.toInt()), HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, reply.size.toString()))
                } else {
                    respond(ByteReadChannel(ByteArray(reply.size.toInt())), HttpStatusCode.OK)
                }
                null -> respond("", HttpStatusCode.NotFound)
            }
        }
        return StaticLockerPBWCache(
            AppContext(testJvmHost()), HttpClient(engine), ErrorTracker(), WatchConfig(pbwDownloadHosts = hosts).asFlow(),
        )
    }

    private suspend fun storeApp(pbwLink: String = first, uuid: Uuid = app) =
        locker.addAppToLocker(storeEntry(uuid = uuid, version = version, pbwLink = pbwLink), emptyMap())

    @AfterTest
    fun clean() = runBlocking {
        listOf(app, otherApp).forEach {
            cache(null).deleteApp(it)
            graph.get<LockerEntryRealDao>().markForDeletion(it)
        }
    }

    @Test
    fun theRule() {
        assertTrue(pbwDownloadAllowed("http://anywhere.example/x.pbw", null))
        assertFalse(pbwDownloadAllowed("https://a.example/x.pbw", emptyList()))
        val hosts = listOf("a.example")
        assertTrue(pbwDownloadAllowed("https://a.example/x.pbw", hosts))
        assertTrue(pbwDownloadAllowed("https://A.Example/x.pbw?sig=1", hosts))
        assertFalse(pbwDownloadAllowed("http://a.example/x.pbw", hosts))
        assertFalse(pbwDownloadAllowed("https://b.example/x.pbw", hosts))
        assertFalse(pbwDownloadAllowed("https://a.example.b.example/x.pbw", hosts))
        assertFalse(pbwDownloadAllowed("https://user:pw@a.example/x.pbw", hosts))
        assertFalse(pbwDownloadAllowed("https://a.example:8443/x.pbw", hosts))
        assertFalse(pbwDownloadAllowed("", hosts))
    }

    @Test
    fun closedMeansNoRequest() = runBlocking {
        storeApp()
        val cache = cache(emptyList(), first to Pbw)
        assertFailsWith<IllegalStateException> { cache.getPBWFileForApp(app, version, locker) }
        assertEquals(emptyList(), requests.toList())
        assertNull(cache.cachedPBWFileForApp(app, version))
    }

    @Test
    fun aLinkToAnotherHostIsNotDialled() = runBlocking {
        storeApp()
        val cache = cache(listOf("b.example"), first to Pbw)
        assertFailsWith<IllegalStateException> { cache.getPBWFileForApp(app, version, locker) }
        assertEquals(emptyList(), requests.toList())
    }

    @Test
    fun aListedHostIsFetchedIntoTheCache() = runBlocking {
        storeApp()
        val cache = cache(listOf("a.example"), first to Pbw)
        val path = cache.getPBWFileForApp(app, version, locker)
        assertEquals("${app}_$version.pbw", path.name)
        assertContentEquals(pbwBytes, SystemFileSystem.source(path).buffered().use { it.readByteArray() })
        assertEquals(listOf(first), requests.toList())
    }

    @Test
    fun aRedirectToAnUnlistedHostIsNeverDialled() = runBlocking {
        storeApp()
        val cache = cache(listOf("a.example"), first to Redirect("https://b.example/x.pbw"), "https://b.example/x.pbw" to Pbw)
        assertFailsWith<IllegalStateException> { cache.getPBWFileForApp(app, version, locker) }
        assertEquals(listOf(first), requests.toList())
        assertNull(cache.cachedPBWFileForApp(app, version))
    }

    @Test
    fun aRedirectToAListedHostIsFollowed() = runBlocking {
        storeApp()
        val signed = "https://a2.example/bucket/x.pbw?X-Amz-Signature=abc"
        val cache = cache(listOf("a.example", "a2.example"), first to Redirect(signed), signed to Pbw)
        cache.getPBWFileForApp(app, version, locker)
        assertEquals(listOf(first, signed), requests.toList())
        assertContentEquals(pbwBytes, SystemFileSystem.source(cache.cachedPBWFileForApp(app, version)!!).buffered().use { it.readByteArray() })
    }

    @Test
    fun aRedirectToPlainHttpIsNotFollowed() = runBlocking {
        storeApp()
        val cache = cache(listOf("a.example"), first to Redirect("http://a.example/x.pbw"), "http://a.example/x.pbw" to Pbw)
        assertFailsWith<IllegalStateException> { cache.getPBWFileForApp(app, version, locker) }
        assertEquals(listOf(first), requests.toList())
    }

    @Test
    fun aGatedDownloadOverTheCapIsNotKept() = runBlocking {
        storeApp()
        for (declared in listOf(true, false)) {
            val cache = cache(listOf("a.example"), first to Big(STORE_PBW_MAX_BYTES + 1, declared))
            assertFailsWith<IllegalStateException>("declared=$declared") { cache.getPBWFileForApp(app, version, locker) }
            assertNull(cache.cachedPBWFileForApp(app, version))
        }
    }

    @Test
    fun aGatedDownloadOfAnotherAppIsNotKept() = runBlocking {
        storeApp(uuid = otherApp)
        val cache = cache(listOf("a.example"), first to Pbw)
        assertFailsWith<IllegalStateException> { cache.getPBWFileForApp(otherApp, version, locker) }
        assertEquals(listOf(first), requests.toList())
        assertNull(cache.cachedPBWFileForApp(otherApp, version))
    }

    @Test
    fun noGateIsUpstreamsPlainGet() = runBlocking {
        storeApp()
        val elsewhere = "https://b.example/x.pbw"
        val cache = cache(null, first to Redirect(elsewhere), elsewhere to Pbw)
        cache.getPBWFileForApp(app, version, locker)
        assertEquals(listOf(first, elsewhere), requests.toList())
    }
}

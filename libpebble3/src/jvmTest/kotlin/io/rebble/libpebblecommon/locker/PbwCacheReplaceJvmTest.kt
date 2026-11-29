package io.rebble.libpebblecommon.locker

import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.host.testJvmHost
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** A sideload replaces the app's cached pbw, also when the file it sideloads is that cached pbw (op6 2026-11-29:
 *  `stoandl apps install pbw-cache/<uuid>_3.4.1.pbw` deleted the file and then failed to read it). */
class PbwCacheReplaceJvmTest {
    private val context = AppContext(testJvmHost())
    private val cache = object : LockerPBWCache(context) {
        override suspend fun handleCacheMiss(appId: Uuid, version: String, locker: Locker): Path? = null
    }
    private val dir = getLockerPBWCacheDirectory(context)
    private val app = Uuid.parse("6812d8bb-71fd-4c7b-ab68-4175e58a37f5")
    private val other = Uuid.parse("00000000-0000-0000-0000-00000000b002")

    private fun file(name: String) = Path(dir, name)
    private fun write(name: String, bytes: ByteArray) {
        SystemFileSystem.createDirectories(dir)
        SystemFileSystem.sink(file(name)).buffered().use { it.write(bytes) }
    }
    private fun read(name: String) = SystemFileSystem.source(file(name)).buffered().use { it.readByteArray() }
    private fun names() = SystemFileSystem.list(dir).map { it.name }.filter { it.endsWith(".pbw") }.sorted()

    @AfterTest
    fun clean() {
        if (SystemFileSystem.exists(dir)) SystemFileSystem.list(dir).filter { it.name.endsWith(".pbw") }.forEach { SystemFileSystem.delete(it) }
    }

    @Test
    fun theCachedPbwItselfCanBeSideloadedAgain() {
        val bytes = ByteArray(70_000) { (it % 251).toByte() }
        write("${app}_3.4.1.pbw", bytes)
        SystemFileSystem.source(file("${app}_3.4.1.pbw")).buffered().use { cache.replacePBWFileForApp(app, "3.4.1", it) }
        assertEquals(listOf("${app}_3.4.1.pbw"), names())
        assertContentEquals(bytes, read("${app}_3.4.1.pbw"))
    }

    @Test
    fun anotherVersionReplacesTheOldOnesAndLeavesOtherApps() {
        write("${app}_2.1.0.pbw", byteArrayOf(1))
        write("${app}_3.4.1.pbw", byteArrayOf(2))
        write("${other}_1.0.pbw", byteArrayOf(3))
        write("incoming.pbw", byteArrayOf(4, 5))
        SystemFileSystem.source(file("incoming.pbw")).buffered().use { cache.replacePBWFileForApp(app, "3.5.0", it) }
        SystemFileSystem.delete(file("incoming.pbw"))
        assertEquals(listOf("${other}_1.0.pbw", "${app}_3.5.0.pbw").sorted(), names())
        assertContentEquals(byteArrayOf(4, 5), read("${app}_3.5.0.pbw"))
    }
}

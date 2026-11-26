package io.rebble.libpebblecommon.plugin.files

import com.russhwolf.settings.Settings
import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.plugin.PluginErrors
import io.rebble.libpebblecommon.plugin.PluginNativeException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.name

internal actual fun platformPluginFileSystem(appContext: AppContext, settings: Settings): PluginFileSystem =
    JvmPluginFileSystem()

/**
 * Fork (stoandl): a scope is the granted entry's absolute path, as on iOS, but a Linux path needs no
 * token to be reached again, so [retain] and [release] keep nothing (the grant itself lives in the
 * permission store, PluginFileAccess). Nothing on the JVM grants a scope yet (no picker; an
 * xdg-desktop-portal FileChooser would be the one); this is what a granted one is read through.
 *
 * Every entry stays inside its scope: [PluginFilePath] already refuses `..` and separators, and a
 * symlink under the scope that points out of it is refused here (PERMISSION_DENIED), since the plugin
 * was handed the entry, not whatever a link in it names.
 */
internal class JvmPluginFileSystem : PluginFileSystem {
    override suspend fun retain(scope: String, handle: String) {}

    override suspend fun release(scope: String) {}

    override suspend fun hasAccess(scope: String): Boolean = withContext(Dispatchers.IO) {
        val root = runCatching { rootPath(scope) }.getOrNull() ?: return@withContext false
        Files.exists(root) && Files.isReadable(root)
    }

    override suspend fun stat(scope: String, path: List<String>): FileEntryInfo? = withRoot(scope) { root ->
        root.child(path).info()
    }

    override suspend fun list(scope: String, path: List<String>): List<FileEntryInfo> = withRoot(scope) { root ->
        val dir = root.child(path)
        val info = dir.info() ?: throw notFound(path)
        if (info.kind != FileEntryKind.Directory) throw typeMismatch("'${info.name}' is not a directory")
        Files.list(dir).use { entries -> entries.toList() }
            .sortedBy { it.name }
            .mapNotNull { it.info() }
    }

    override suspend fun read(scope: String, path: List<String>): ByteArray = withRoot(scope) { root ->
        val file = root.child(path)
        val info = file.info() ?: throw notFound(path)
        if (info.kind == FileEntryKind.Directory) throw typeMismatch("'${info.name}' is a directory")
        Files.readAllBytes(file)
    }

    override suspend fun write(scope: String, path: List<String>, data: ByteArray, create: Boolean): Unit =
        withRoot(scope) { root ->
            val file = root.child(path)
            val existing = file.info()
            when {
                existing == null && (!create || path.isEmpty()) -> throw notFound(path)
                existing?.kind == FileEntryKind.Directory -> throw typeMismatch("'${existing.name}' is a directory")
            }
            // In place, so the file keeps its owner and mode (a temp-file-and-rename would not).
            Files.write(
                file, data,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
            )
        }

    override suspend fun createDirectory(scope: String, path: List<String>): Unit = withRoot(scope) { root ->
        val dir = root.child(path)
        when (dir.info()?.kind) {
            FileEntryKind.Directory -> return@withRoot
            FileEntryKind.File -> throw typeMismatch("'${path.last()}' is a file")
            null -> if (path.isEmpty()) throw notFound(path)
        }
        Files.createDirectory(dir)
    }

    override suspend fun remove(scope: String, path: List<String>, recursive: Boolean): Unit = withRoot(scope) { root ->
        val entry = root.child(path)
        val info = entry.info() ?: throw notFound(path)
        if (info.kind == FileEntryKind.Directory) {
            val empty = Files.list(entry).use { !it.findAny().isPresent }
            if (!empty && !recursive) {
                throw PluginNativeException(PluginFileErrors.INVALID_MODIFICATION, "'${info.name}' is not empty")
            }
            // Deepest first. Files.walk doesn't follow links, so a link is removed, not its target.
            Files.walk(entry).use { it.toList() }.asReversed().forEach(Files::delete)
        } else {
            Files.delete(entry)
        }
    }

    private suspend fun <T> withRoot(scope: String, block: (Path) -> T): T = withContext(Dispatchers.IO) {
        try {
            val root = rootPath(scope)
            // The granted entry itself is gone: tell plugins so, rather than that it's inaccessible.
            if (!Files.exists(root)) throw notFound(emptyList())
            block(root)
        } catch (e: PluginNativeException) {
            throw e
        } catch (e: NoSuchFileException) {
            throw notFound(emptyList())
        } catch (e: NotDirectoryException) {
            throw typeMismatch("'${e.file}' is not a directory")
        } catch (e: FileAlreadyExistsException) {
            throw PluginNativeException(PluginFileErrors.INVALID_MODIFICATION, "'${e.file}' already exists")
        } catch (e: DirectoryNotEmptyException) {
            throw PluginNativeException(PluginFileErrors.INVALID_MODIFICATION, "'${e.file}' is not empty")
        } catch (e: AccessDeniedException) {
            throw PluginNativeException(PluginErrors.PERMISSION_DENIED, "access to '${e.file}' was denied")
        } catch (e: SecurityException) {
            throw PluginNativeException(PluginErrors.PERMISSION_DENIED, e.message ?: "access denied")
        } catch (e: IOException) {
            throw PluginNativeException(PluginErrors.UNKNOWN, e.message ?: e.toString())
        }
    }

    private fun rootPath(scope: String): Path {
        val root = try {
            Paths.get(scope)
        } catch (e: Exception) {
            throw PluginNativeException(PluginErrors.PERMISSION_DENIED, "'$scope' is not a path")
        }
        if (!root.isAbsolute) throw PluginNativeException(PluginErrors.PERMISSION_DENIED, "'$scope' is not an absolute path")
        return root.normalize()
    }

    /** [path] is validated (PluginFilePath); the link check keeps the result under this root. */
    private fun Path.child(path: List<String>): Path {
        val target = path.fold(this) { p, segment -> p.resolve(segment) }
        if (!target.normalize().startsWith(this)) throw outside(path)
        // The nearest existing ancestor (the target itself when it exists) must resolve inside the
        // root's real path; a missing tail can't hold a link yet.
        var existing: Path? = target
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent
        if (existing != null && existing != this) {
            val realRoot = toRealPath()
            val real = runCatching { existing.toRealPath() }.getOrNull() ?: throw outside(path)
            if (!real.startsWith(realRoot)) throw outside(path)
        }
        return target
    }

    private fun outside(path: List<String>) = PluginNativeException(
        PluginErrors.PERMISSION_DENIED, "'${path.joinToString("/")}' leads outside the granted entry",
    )

    /** Null when nothing is there. */
    private fun Path.info(): FileEntryInfo? {
        // False too when a parent is a file (ENOTDIR), which readAttributes would report as an I/O error.
        if (!Files.exists(this)) return null
        val attributes = try {
            Files.readAttributes(this, BasicFileAttributes::class.java)
        } catch (e: NoSuchFileException) {
            return null
        }
        val isDirectory = attributes.isDirectory
        return FileEntryInfo(
            name = fileName?.toString().orEmpty(),
            kind = if (isDirectory) FileEntryKind.Directory else FileEntryKind.File,
            size = if (isDirectory) 0 else attributes.size(),
            lastModified = attributes.lastModifiedTime().toMillis(),
            type = if (isDirectory) null else runCatching { Files.probeContentType(this) }.getOrNull(),
        )
    }
}

package io.rebble.libpebblecommon.connection.devconnection

import kotlinx.io.files.Path

/**
 * One fixed file per extension under java.io.tmpdir: nothing deletes these, so a fixed name keeps a
 * developer session from leaving one file per install behind (the .pbw keeps the fork's old name). A
 * pbw and a pbz never share a file, so a firmware install can't be clobbered by an app install.
 */
internal actual fun getTempPath(extension: String): Path {
    val ext = extension.replace(Regex("[^A-Za-z0-9]"), "_").ifEmpty { "bin" }
    return Path(System.getProperty("java.io.tmpdir"), "stoandl-dev-$ext.$ext")
}

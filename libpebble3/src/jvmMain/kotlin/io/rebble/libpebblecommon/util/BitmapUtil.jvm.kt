package io.rebble.libpebblecommon.util

internal actual fun isScreenshotFinished(buffer: DataBuffer, expectedSize: Int): Boolean = buffer.remaining == 0

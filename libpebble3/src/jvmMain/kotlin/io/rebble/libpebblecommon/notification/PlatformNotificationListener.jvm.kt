package io.rebble.libpebblecommon.notification

import io.rebble.libpebblecommon.connection.AppContext
import io.rebble.libpebblecommon.image.PebbleBitmap

/** No package manager on the JVM: desktop notifications carry no app icon to look up. */
internal actual fun iconFor(packageName: String, appContext: AppContext): PebbleBitmap? = null

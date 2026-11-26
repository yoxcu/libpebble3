package io.rebble.libpebblecommon.connection

import io.rebble.libpebblecommon.host.JvmHost

/**
 * What a JVM host hands libpebble3 in place of an Android Context: everything it supplies, in one typed
 * [JvmHost]. Built only by createJvmLibPebble (and tests); read only by the jvm platformModule and actuals.
 */
public actual class AppContext internal constructor(internal val host: JvmHost)

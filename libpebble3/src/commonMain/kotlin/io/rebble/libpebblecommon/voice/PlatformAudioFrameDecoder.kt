package io.rebble.libpebblecommon.voice

import io.rebble.libpebblecommon.connection.AppContext

/**
 * Fork (stoandl): the [AudioFrameDecoder] Koin binds. Upstream binds SpeexAudioFrameDecoder in commonMain,
 * but its codec library has no jvm variant: nonJvmMain returns SpeexAudioFrameDecoder, the JVM the host's
 * decoder (JvmHost.audioDecoder).
 */
internal expect fun platformAudioFrameDecoder(appContext: AppContext): AudioFrameDecoder

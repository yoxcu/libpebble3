package io.rebble.libpebblecommon.voice

import io.rebble.libpebblecommon.connection.AppContext

/** Upstream's Speex library has no jvm variant: the host decodes (stoandl: libspeex over FFM). */
internal actual fun platformAudioFrameDecoder(appContext: AppContext): AudioFrameDecoder =
    appContext.host.audioDecoder()

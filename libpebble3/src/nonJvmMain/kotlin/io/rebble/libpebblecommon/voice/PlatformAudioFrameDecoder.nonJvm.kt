package io.rebble.libpebblecommon.voice

import io.rebble.libpebblecommon.connection.AppContext

// Fork (stoandl): Android and iOS keep upstream's Speex decoder.
internal actual fun platformAudioFrameDecoder(appContext: AppContext): AudioFrameDecoder = SpeexAudioFrameDecoder()

package io.rebble.libpebblecommon.js

import co.touchlab.kermit.Logger

internal class JvmPKJSInterface(
    jsRunner: JsRunner,
    device: CompanionAppDevice,
    remoteTimelineEmulator: RemoteTimelineEmulator,
    jsTokenUtil: JsTokenUtil,
) : PKJSInterface(jsRunner, device, remoteTimelineEmulator, jsTokenUtil) {
    private val logger = Logger.withTag("JvmPKJS-${jsRunner.appInfo.longName}")

    override fun showToast(toast: String) {
        logger.i { "[PKJS] $toast" }
    }
}

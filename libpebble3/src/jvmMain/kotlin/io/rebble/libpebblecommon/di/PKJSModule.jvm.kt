package io.rebble.libpebblecommon.di

import io.rebble.libpebblecommon.js.GraalJsRunner
import io.rebble.libpebblecommon.js.JsRunner
import org.koin.core.module.Module
import org.koin.dsl.bind
import org.koin.dsl.module

/** As androidMain's, with [GraalJsRunner] for `WebViewJsRunner` (no `libPebble`: nothing on JVM reads it). */
internal actual val pkjsPlatformModule: Module = module {
    factory { params ->
        GraalJsRunner(
            appContext = get(),
            jsTokenUtil = get(),

            device = params.get(),
            scope = params.get(),
            appInfo = params.get(),
            lockerEntry = params.get(),
            jsPath = params.get(),
            urlOpenRequests = params.get(),
            logMessages = params.get(),
            remoteTimelineEmulator = get(),
            httpInterceptorManager = get(),
            notificationConfigFlow = get(),
            pluginRegistry = get(),
            permissions = get(),
            pluginClient = get(),
            dataUsage = get(),
            httpClient = get(),
        )
    } bind JsRunner::class
}

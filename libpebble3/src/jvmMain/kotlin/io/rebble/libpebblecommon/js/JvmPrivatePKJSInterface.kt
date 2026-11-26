package io.rebble.libpebblecommon.js

import io.rebble.libpebblecommon.NotificationConfigFlow
import io.rebble.libpebblecommon.permissions.AppPermissions
import io.rebble.libpebblecommon.plugin.PluginClient
import io.rebble.libpebblecommon.plugin.PluginRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * `_Pebble` on GraalJS. Everything is the shared [PrivatePKJSInterface]'s; which of its members JS
 * may call (`queryPermission` for `Pebble.permissions.query` among them) is `PKJS_HOST_API` in
 * GraalJsRunner.kt, the JVM's `@JavascriptInterface`.
 */
internal class JvmPrivatePKJSInterface(
    jsRunner: JsRunner,
    device: CompanionAppDevice,
    scope: CoroutineScope,
    outgoingAppMessages: MutableSharedFlow<AppMessageRequest>,
    logMessages: Channel<String>,
    jsTokenUtil: JsTokenUtil,
    remoteTimelineEmulator: RemoteTimelineEmulator,
    httpInterceptorManager: HttpInterceptorManager,
    notificationConfigFlow: NotificationConfigFlow,
    pluginRegistry: PluginRegistry,
    permissions: AppPermissions,
    pluginClient: PluginClient,
) : PrivatePKJSInterface(
    jsRunner, device, scope, outgoingAppMessages, logMessages,
    jsTokenUtil, remoteTimelineEmulator, httpInterceptorManager, notificationConfigFlow, pluginRegistry,
    permissions, pluginClient,
) {
    override fun getVersionCode(): Int = 1
}

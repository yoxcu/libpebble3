package io.rebble.libpebblecommon.storage

import io.rebble.libpebblecommon.connection.AppContext
import kotlin.uuid.Uuid

/**
 * The JVM has no platform keystore: the host supplies one store per plugin (stoandl: the Secret Service
 * keyring, else its 0600 secrets file) through JvmHost.pluginSecrets. [SecureStorage.destroy] must remove
 * everything stored for that plugin: it runs on app removal.
 */
internal actual fun pluginSecureStorage(appContext: AppContext, pluginUuid: Uuid): SecureStorage =
    appContext.host.pluginSecrets(pluginUuid)

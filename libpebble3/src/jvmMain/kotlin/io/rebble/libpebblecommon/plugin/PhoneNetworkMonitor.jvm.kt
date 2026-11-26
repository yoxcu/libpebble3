package io.rebble.libpebblecommon.plugin

import kotlinx.coroutines.flow.Flow

/**
 * The phone's connectivity as the host reads it (stoandl: NetworkManager / ModemManager), for
 * [PhoneStatePlugin]. [cellGeneration] is one of [CellGenerations], [connection] one of
 * [Connections]; each emits null when the host can't say (no modem, say). Built by the host
 * (`JvmHost.phoneNetwork`), so the constructor adds no public API.
 */
public actual class PhoneNetworkMonitor internal constructor(
    public actual val cellGeneration: Flow<String?>,
    public actual val connection: Flow<String?>,
)

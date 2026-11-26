package io.rebble.libpebblecommon.time

import io.rebble.libpebblecommon.connection.AppContext

/**
 * The host's clock-change watcher (stoandl: systemd-timedated), so a timezone change while the watch stays
 * connected re-pushes the time. commonMain's single binds this, so the host doesn't bind it a second time.
 */
internal actual fun createTimeChanged(appContext: AppContext): TimeChanged = appContext.host.timeChanged()

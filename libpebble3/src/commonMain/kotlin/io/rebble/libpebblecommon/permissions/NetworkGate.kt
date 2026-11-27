package io.rebble.libpebblecommon.permissions

import io.rebble.libpebblecommon.plugin.PluginNetworkPolicy
import io.rebble.libpebblecommon.plugin.PluginNetworkVerdict
import io.rebble.libpebblecommon.plugin.PluginPermissions
import kotlin.uuid.Uuid

internal fun interface NetworkAccess {
    /** [wait]: never from a blocking callback. */
    suspend fun check(url: String, wait: Boolean): PluginNetworkVerdict
}

/** A legacy app is checked against `GlobalInternet` instead. */
internal class NetworkGate(
    private val permissions: AppPermissions,
    private val name: String,
    private val appUuid: Uuid,
    private val prompt: Boolean = true,
) : NetworkAccess {
    override suspend fun check(url: String, wait: Boolean): PluginNetworkVerdict {
        // stoandl: plugin switch (WatchConfig.enablePlugins): off, any requestable URL goes, unrecorded.
        if (!permissions.enforcing) {
            return if (PluginNetworkPolicy.isRequestable(url)) {
                PluginNetworkVerdict.Allowed
            } else {
                PluginNetworkVerdict.Denied("'$url' can't be requested")
            }
        }
        val scoped = PluginNetworkPolicy.permissionFor(url)
            ?: return PluginNetworkVerdict.Denied("'$url' can't be requested")
        val subject = permissions.subjectOf(appUuid)
            ?: return PluginNetworkVerdict.Denied("$name isn't installed")
        val permission = permissionOf(subject, scoped)
        val decision = if (prompt) permissions.request(subject, permission, wait) else permissions.check(subject, permission)
        return if (decision == PermissionDecision.Granted) {
            PluginNetworkVerdict.Allowed
        } else {
            PluginNetworkVerdict.Denied(refusalMessage(name, mapOf(permission to decision)))
        }
    }

    /** stoandl: the permission [check] decides [url] by, or null when it refuses [url] without asking. */
    suspend fun permissionFor(url: String): String? {
        val scoped = PluginNetworkPolicy.permissionFor(url) ?: return null
        return permissionOf(permissions.subjectOf(appUuid) ?: return null, scoped)
    }

    private fun permissionOf(subject: PermissionSubject, scoped: String) =
        if (subject.legacy) PluginPermissions.GLOBAL_INTERNET else scoped
}


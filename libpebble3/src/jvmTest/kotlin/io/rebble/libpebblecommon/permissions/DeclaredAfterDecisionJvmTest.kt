package io.rebble.libpebblecommon.permissions

import io.rebble.libpebblecommon.plugin.PluginPermission
import io.rebble.libpebblecommon.plugin.PluginPermissions
import io.rebble.libpebblecommon.plugin.PluginPermissions.INTERNET
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A permission the manifest declares stays declared once the user decides it, here or on another device:
 * upstream's [AppPermissions.setDecisions] and [AppPermissions.mergePermissionDecisions] rewrote the row with
 * `declared = false`, so a declared domain's traffic counted as "not declared" from the first Allow on.
 */
internal class DeclaredAfterDecisionJvmTest {
    private val dao = FakePermissionDao()
    private val permissions = permissions(dao)
    private val domain = internetKey("api.example.com")
    private val url = "https://api.example.com/forecast"

    private suspend fun declare() = permissions.recordRequested(
        APP,
        RequestedPermissions(
            declared = listOf(PluginPermission(INTERNET, mapOf(PluginPermissions.PARAM_DOMAINS to listOf("api.example.com")))),
            hasPkjs = true,
        ),
    )

    @Test
    fun allowingADeclaredDomainKeepsItDeclared() = runTest {
        declare()
        permissions.setDecisions(APP, mapOf(domain to true))
        assertEquals(true, dao.row(domain)!!.granted)
        assertEquals(UsageKey(domain, declared = true), permissions.usageKeys(APP, listOf(url))[url])
    }

    @Test
    fun aDecisionFromAnotherDeviceKeepsItDeclared() = runTest {
        declare()
        permissions.mergePermissionDecisions(APP, mapOf(domain to PermissionDecisionRecord(granted = true, decidedAtMs = 5_000)))
        assertEquals(true, dao.row(domain)!!.granted)
        assertEquals(UsageKey(domain, declared = true), permissions.usageKeys(APP, listOf(url))[url])
    }

    @Test
    fun aDomainOnlyDecidedIsStillNotDeclared() = runTest {
        declare()
        val other = internetKey("home.example.net")
        permissions.setDecisions(APP, mapOf(other to true))
        val otherUrl = "https://home.example.net/"
        assertEquals(UsageKey(other, declared = false), permissions.usageKeys(APP, listOf(otherUrl))[otherUrl])
    }
}

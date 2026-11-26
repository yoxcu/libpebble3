package io.rebble.libpebblecommon.permissions

import com.russhwolf.settings.MapSettings
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.WatchConfig
import io.rebble.libpebblecommon.WatchConfigFlow
import io.rebble.libpebblecommon.database.entity.LockerAppPermission
import io.rebble.libpebblecommon.plugin.ActionResult
import io.rebble.libpebblecommon.plugin.IconPixelSize
import io.rebble.libpebblecommon.plugin.NativePlugin
import io.rebble.libpebblecommon.plugin.PluginNetworkVerdict
import io.rebble.libpebblecommon.plugin.PluginPermissions.CALENDAR
import io.rebble.libpebblecommon.plugin.PluginPermissions.GLOBAL_INTERNET
import io.rebble.libpebblecommon.plugin.PluginPermissions.INTERNET
import io.rebble.libpebblecommon.plugin.PluginPermissions.LOCATION
import io.rebble.libpebblecommon.plugin.PluginPermissions.WATCH_MICROPHONE
import io.rebble.libpebblecommon.plugin.PluginRegistry
import io.rebble.libpebblecommon.plugin.SourceDeclaration
import io.rebble.libpebblecommon.plugin.SourceEnvelope
import io.rebble.libpebblecommon.plugin.SourceShapeNames
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * Fork (stoandl): the host's master plugin switch, `WatchConfig.enablePlugins`, which upstream removed in
 * bf66a5be ("Enable plugins for everyone"). stoandl's `plugins.enabled` (off by default) promises that no
 * plugin code runs and nothing is enforced or recorded while it is off. These are upstream's own off-state
 * cases from before bf66a5be, kept here.
 */
private val off = WatchConfig(enablePlugins = false)

private fun row(permission: String, granted: Boolean? = null) =
    LockerAppPermission(APP, permission, granted, requestedAtMs = 1, decidedAtMs = granted?.let { 1 })

class PluginSwitchDecisionTest {
    @Test
    fun withPluginsDisabledEverythingIsAllowedEvenWhatTheUserDenied() {
        assertEquals(PermissionDecision.Granted, decidePermission(CALENDAR, subject(legacy = true), listOf(row(GLOBAL_INTERNET)), off, emptyMap()))
        assertEquals(PermissionDecision.Granted, decidePermission(INTERNET, subject(), emptyList(), off, emptyMap()))
        assertEquals(PermissionDecision.Granted, decidePermission(LOCATION, subject(), listOf(row(LOCATION, false)), off, emptyMap()))
    }

    @Test
    fun aDisablingSwitchStillWinsWhilePluginsAreOff() {
        // config.disables() is checked first, as before bf66a5be: legacy PebbleKit switched off stays off.
        val pebbleKitOff = off.copy(enableLegacyPebbleKit = false)
        assertEquals(
            PermissionDecision.Denied,
            decidePermission(io.rebble.libpebblecommon.plugin.PluginPermissions.LEGACY_PEBBLEKIT, subject(), emptyList(), pebbleKitOff, emptyMap()),
        )
    }
}

class PluginSwitchAppPermissionsTest {
    private val dao = FakePermissionDao()

    @Test
    fun withPluginsOffNothingIsRecorded() = runTest {
        val permissions = permissions(dao, config = off)
        dao.insertOrReplace(row(CALENDAR))
        permissions.request(subject(), CALENDAR)
        permissions.check(subject(), CALENDAR)
        assertEquals(null, dao.row(CALENDAR)!!.lastUsedAtMs)
        // Nor is an unknown one inserted.
        permissions.request(subject(), LOCATION)
        assertNull(dao.row(LOCATION))
        assertEquals(false, permissions.enforcing)
    }

    @Test
    fun withPluginsOffEveryHostIsReachable() = runTest {
        assertNull(permissions(dao, config = off).grantedDomains(APP))
    }

    @Test
    fun withPluginsOffNoAppIsRestrictedOnTheWatch() = runTest {
        dao.insertOrReplace(row(WATCH_MICROPHONE, false))
        assertEquals(emptyMap(), permissions(dao, config = off).localWatchPermissions().first())
    }

    @Test
    fun withPluginsOffAnyRequestableUrlIsAllowedWithoutLookingAtTheHost() = runTest {
        val gate = NetworkGate(permissions(dao, config = off), "App", APP)
        assertIs<PluginNetworkVerdict.Allowed>(gate.check("http://0x7f000001/", wait = false))
        assertIs<PluginNetworkVerdict.Allowed>(gate.check("wss://example.com/socket", wait = false))
        assertIs<PluginNetworkVerdict.Denied>(gate.check("file:///data/libpebble3.db", wait = false))
        assertEquals(emptyMap(), dao.rows.value)
    }
}

class PluginSwitchRegistryTest {
    private class BuiltIn(override val pluginUuid: Uuid) : NativePlugin {
        override val name: String = "Built-in"
        override val description: String = ""
        override val sources: List<SourceDeclaration> = listOf(
            SourceDeclaration(
                category = "weather",
                items = listOf("location"),
                properties = mapOf("temperature" to listOf(SourceShapeNames.SHORT_TEXT)),
            )
        )

        override fun observe(
            category: String,
            item: String,
            properties: List<String>?,
            iconPixelSize: IconPixelSize?,
            limit: Int?,
        ): Flow<SourceEnvelope> = flowOf(SourceEnvelope(pluginUuid.toString(), null, emptyList()))

        override suspend fun invoke(action: String, args: JsonObject): ActionResult = ActionResult(ok = true)
    }

    @Test
    fun nothingIsVisibleWhilePluginsAreDisabledAndAllComesBackWhenEnabled() {
        val uuid = Uuid.parse("00000000-0000-0000-0002-0000000000aa")
        val config = MutableStateFlow(LibPebbleConfig(watchConfig = off))
        val registry = PluginRegistry(setOf(BuiltIn(uuid)), MapSettings(), WatchConfigFlow(config))

        assertTrue(registry.getAllPlugins().isEmpty())
        assertNull(registry.findPlugin(uuid.toString()))
        assertNull(registry.findSourcePlugin("weather", "location"))

        config.value = LibPebbleConfig(watchConfig = off.copy(enablePlugins = true))
        assertEquals(listOf(uuid), registry.getAllPlugins().map { it.pluginUuid })
        assertEquals(uuid, registry.findSourcePlugin("weather", "location")?.pluginUuid)
    }
}

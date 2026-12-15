package io.rebble.libpebblecommon.database

import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * stoandl: Room 58 = upstream 57 + health_data's SpO2 columns. The fork's old 55 (upstream 54 + SpO2, the
 * schema on phones before the 1117046d merge) clashes with upstream's 55, so [MIGRATION_55_58] lifts it in
 * one step; upstream's 54 and 55 reach 58 through the auto migrations and the same lift. Every database is
 * built from its exported schema, as Room would have created it, and opened with [ROOM_MIGRATIONS].
 */
class Room58MigrationTest {

    private fun schemaFile(version: Int) = File("schema/io.rebble.libpebblecommon.database.Database/$version.json")

    private fun forkSchema55(): String =
        checkNotNull(javaClass.classLoader.getResource("room/fork-55.json")) { "fork-55.json missing" }.readText()

    private fun database(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject["database"]!!.jsonObject

    /** A database at [version] built from [schemaJson] (createSql, indices and setupQueries), then [rows]. */
    private fun createFromSchema(path: String, schemaJson: String, version: Int, rows: SQLiteConnection.() -> Unit) {
        val schema = database(schemaJson)
        val connection = BundledSQLiteDriver().open(path)
        try {
            schema["entities"]!!.jsonArray.forEach { entity ->
                val e = entity.jsonObject
                val table = e["tableName"]!!.jsonPrimitive.content
                fun sql(o: JsonElement) =
                    o.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table)
                connection.execSQL(sql(e))
                e["indices"]?.jsonArray?.forEach { connection.execSQL(sql(it)) }
            }
            schema["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.rows()
            connection.execSQL("PRAGMA user_version = $version")
        } finally {
            connection.close()
        }
    }

    /** Opens [create]'s database through Room, runs [check] on it, then [afterClose] on the closed file. */
    private fun withMigrated(
        create: (path: String) -> Unit,
        afterClose: (path: String) -> Unit = {},
        check: suspend (Database) -> Unit,
    ) {
        val dir = Files.createTempDirectory("migration").toFile()
        try {
            val path = File(dir, "libpebble3.db").absolutePath
            create(path)
            val database = Room.databaseBuilder<Database>(name = path)
                .addMigrations(*ROOM_MIGRATIONS)
                .setDriver(BundledSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
            try {
                runBlocking { check(database) }
            } finally {
                database.close()
            }
            afterClose(path)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** The first column of [sql]'s rows, read past Room on the migrated file. */
    private fun query(path: String, sql: String): List<String?> {
        val connection = BundledSQLiteDriver().open(path)
        try {
            return connection.prepare(sql).use { stmt ->
                buildList { while (stmt.step()) add(if (stmt.isNull(0)) null else stmt.getText(0)) }
            }
        } finally {
            connection.close()
        }
    }

    private val minute54 = "INSERT INTO health_data VALUES (1700000000, 42, 1, 500, 10, 1, 10, 50, 7000, 61, 1, 100)"

    @Test
    fun `the fork's 55 lifts to 58 keeping SpO2`() = withMigrated(create = { path ->
        createFromSchema(path, forkSchema55(), 55) {
            execSQL("INSERT INTO health_data VALUES (1700000000, 42, 1, 500, 10, 1, 10, 50, 7000, 61, 1, 100, 97, 2)")
            execSQL(
                "INSERT INTO CalendarEntity (platformId, name, ownerName, ownerId, color, enabled) " +
                    "VALUES ('cal-1', 'Work', 'me', 'me', -16776961, 1)"
            )
            execSQL(
                "INSERT INTO LockerEntryEntity (recordHashcode, deleted, id, version, title, type, developerName, " +
                    "configurable, pbwVersionCode, sideloaded, platforms) VALUES (0, 0, " +
                    "'f4f0dfb1-1d44-4c1d-8f61-0c0e5d1b5e2a', '1.0', 'App', 'watchapp', 'dev', 0, '1', 1, '[]')"
            )
            execSQL("INSERT INTO ContactEntity (lookupKey, name, muteState) VALUES ('key-1', 'Ann', 'Never')")
        }
    }, afterClose = { path ->
        assertEquals(listOf("0"), query(path, "SELECT hiddenInLauncher FROM LockerEntryEntity"))
        assertEquals(listOf("0"), query(path, "SELECT hasPhoneNumber FROM ContactEntity"))
        assertEquals(listOf("0"), query(path, "SELECT COUNT(*) FROM ChatRepliesEntryEntity"))
        assertEquals(listOf("58"), query(path, "PRAGMA user_version"))
    }) { database ->
        val minutes = database.healthDao().getHealthDataAfter(0)
        assertEquals(1, minutes.size)
        assertEquals(42, minutes[0].steps)
        assertEquals(97, minutes[0].spo2Percent)
        assertEquals(2, minutes[0].spo2Quality)
        val calendars = database.calendarDao().getAll()
        assertEquals(listOf("Work"), calendars.map { it.name })
        assertNull(calendars[0].iconCode)
        assertTrue(database.chatContactDao().getAll().isEmpty())
    }

    @Test
    fun `upstream's 54 migrates to 58 with SpO2 at 0`() = withMigrated(create = { path ->
        createFromSchema(path, schemaFile(54).readText(), 54) { execSQL(minute54) }
    }, afterClose = { path ->
        assertEquals(listOf("58"), query(path, "PRAGMA user_version"))
    }) { database ->
        val minutes = database.healthDao().getHealthDataAfter(0)
        assertEquals(1, minutes.size)
        assertEquals(42, minutes[0].steps)
        assertEquals(61, minutes[0].heartRate)
        assertEquals(0, minutes[0].spo2Percent)
        assertEquals(0, minutes[0].spo2Quality)
    }

    @Test
    fun `upstream's 55 migrates to 58`() = withMigrated(create = { path ->
        createFromSchema(path, schemaFile(55).readText(), 55) {
            execSQL(minute54)
            execSQL(
                "INSERT INTO CalendarEntity (platformId, name, ownerName, ownerId, color, enabled, iconCode) " +
                    "VALUES ('cal-1', 'Work', 'me', 'me', -16776961, 1, 'system://images/SCHEDULED_EVENT')"
            )
        }
    }) { database ->
        assertEquals(0, database.healthDao().getHealthDataAfter(0).single().spo2Percent)
        assertEquals("system://images/SCHEDULED_EVENT", database.calendarDao().getAll().single().iconCode)
    }

    @Test
    fun `58 is upstream's 57 plus the two SpO2 columns`() {
        fun tables(version: Int): Map<String, JsonObject> =
            database(schemaFile(version).readText())["entities"]!!.jsonArray
                .associate { it.jsonObject["tableName"]!!.jsonPrimitive.content to it.jsonObject }
        fun fields(table: JsonObject): Map<String, JsonElement> =
            table["fields"]!!.jsonArray.associateBy { it.jsonObject["columnName"]!!.jsonPrimitive.content }
        val upstream = tables(57)
        val fork = tables(58)
        assertEquals(upstream.keys, fork.keys)
        for ((name, table) in upstream) {
            val forkTable = fork.getValue(name)
            for (key in listOf("primaryKey", "indices", "foreignKeys")) {
                assertEquals("$name.$key", table[key], forkTable[key])
            }
            val added = fields(forkTable) - fields(table).keys
            val upstreamFields = fields(forkTable) - added.keys
            assertEquals("$name fields", fields(table), upstreamFields)
            if (name == "health_data") {
                assertEquals(setOf("spo2Percent", "spo2Quality"), added.keys)
                added.values.forEach { f ->
                    assertEquals("INTEGER", f.jsonObject["affinity"]!!.jsonPrimitive.content)
                    assertEquals("0", f.jsonObject["defaultValue"]!!.jsonPrimitive.content)
                }
            } else {
                assertFalse("$name gained ${added.keys}", added.isNotEmpty())
            }
        }
    }
}

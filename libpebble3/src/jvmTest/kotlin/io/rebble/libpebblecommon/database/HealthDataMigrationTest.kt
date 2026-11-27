package io.rebble.libpebblecommon.database

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * stoandl: the fork's Room version 55 (health_data's SpO2 columns). A database built from upstream's
 * exported version 54 schema opens through the auto-migration and keeps its minutes.
 */
class HealthDataMigrationTest {

    private fun createVersion54(path: String) {
        val schema = Json.parseToJsonElement(
            File("schema/io.rebble.libpebblecommon.database.Database/54.json").readText()
        ).jsonObject["database"]!!.jsonObject
        val connection = BundledSQLiteDriver().open(path)
        try {
            schema["entities"]!!.jsonArray.forEach { entity ->
                val e = entity.jsonObject
                val table = e["tableName"]!!.jsonPrimitive.content
                fun sql(o: kotlinx.serialization.json.JsonElement) =
                    o.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table)
                connection.execSQL(sql(e))
                e["indices"]?.jsonArray?.forEach { connection.execSQL(sql(it)) }
            }
            schema["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.execSQL(
                "INSERT INTO health_data VALUES (1700000000, 42, 1, 500, 10, 1, 10, 50, 7000, 61, 1, 100)"
            )
            connection.execSQL("PRAGMA user_version = 54")
        } finally {
            connection.close()
        }
    }

    @Test
    fun `version 54 migrates to 55 with SpO2 at 0`() {
        val dir = Files.createTempDirectory("migration").toFile()
        try {
            val path = File(dir, "libpebble3.db").absolutePath
            createVersion54(path)
            val database = Room.databaseBuilder<Database>(name = path)
                .addMigrations(MIGRATION_39_40)
                .setDriver(BundledSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
            try {
                val rows = runBlocking { database.healthDao().getHealthDataAfter(0) }
                assertEquals(1, rows.size)
                assertEquals(42, rows[0].steps)
                assertEquals(61, rows[0].heartRate)
                assertEquals(0, rows[0].spo2Percent)
                assertEquals(0, rows[0].spo2Quality)
            } finally {
                database.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}

package io.rebble.libpebblecommon.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "health_data")
public data class HealthDataEntity internal constructor(
    @PrimaryKey
    val timestamp: Long,
    val steps: Int,
    val orientation: Int,
    val intensity: Int,
    val lightIntensity: Int,
    val activeMinutes: Int,
    val restingGramCalories: Int,
    val activeGramCalories: Int,
    val distanceCm: Int,
    val heartRate: Int = 0,
    val heartRateZone: Int = 0,
    val heartRateWeight: Int = 0,
    // stoandl: the v14 minute record's SpO2 (PebbleOS 4.38.0–4.38.1 and 4.39.0+, Time 2 only); 0 = no reading.
    @ColumnInfo(defaultValue = "0")
    val spo2Percent: Int = 0,
    @ColumnInfo(defaultValue = "0")
    val spo2Quality: Int = 0,
)

@Entity(
    tableName = "overlay_data",
    primaryKeys = ["startTime", "type"]
)
public data class OverlayDataEntity(
    val startTime: Long,
    val duration: Long,
    val type: Int,
    val steps: Int,
    val restingKiloCalories: Int,
    val activeKiloCalories: Int,
    val distanceCm: Int,
    val offsetUTC: Int
)

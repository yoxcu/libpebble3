package io.rebble.libpebblecommon.database.entity

import androidx.room.ColumnInfo
import coredev.BlobDatabase
import coredev.GenerateRoomEntity
import coredev.SendDeletions
import io.rebble.libpebblecommon.database.MillisecondInstant
import io.rebble.libpebblecommon.database.asMillisecond
import io.rebble.libpebblecommon.database.dao.BlobDbItem
import io.rebble.libpebblecommon.database.dao.ValueParams
import io.rebble.libpebblecommon.database.entity.ActivityPrefsValue.Companion.asBytes
import io.rebble.libpebblecommon.database.entity.ActivityPrefsValue.Companion.encodeToString
import io.rebble.libpebblecommon.database.entity.HeartRatePreferencesValue.Companion.asBytes
import io.rebble.libpebblecommon.database.entity.HeartRatePreferencesValue.Companion.encodeToString
import io.rebble.libpebblecommon.database.entity.HrmPreferencesValue.Companion.asBytes
import io.rebble.libpebblecommon.database.entity.HrmPreferencesValue.Companion.encodeToString
import io.rebble.libpebblecommon.database.entity.Spo2PreferencesValue.Companion.asBytes
import io.rebble.libpebblecommon.database.entity.Spo2PreferencesValue.Companion.encodeToString
import io.rebble.libpebblecommon.database.entity.UnitsDistanceValue.Companion.asBytes
import io.rebble.libpebblecommon.database.entity.UnitsDistanceValue.Companion.encodeToString
import io.rebble.libpebblecommon.health.HealthSettings
import io.rebble.libpebblecommon.packets.ProtocolCapsFlag
import io.rebble.libpebblecommon.services.FirmwareVersion
import io.rebble.libpebblecommon.structmapper.SBoolean
import io.rebble.libpebblecommon.structmapper.SByte
import io.rebble.libpebblecommon.structmapper.SFixedString
import io.rebble.libpebblecommon.structmapper.SOptional
import io.rebble.libpebblecommon.structmapper.SUByte
import io.rebble.libpebblecommon.structmapper.SUShort
import io.rebble.libpebblecommon.structmapper.StructMappable
import io.rebble.libpebblecommon.structmapper.StructMapper
import io.rebble.libpebblecommon.util.DataBuffer
import io.rebble.libpebblecommon.util.Endian
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Instant.Companion.DISTANT_PAST
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * This is the legacy database for health settings. WatchPrefEntity was introduced for new watches,
 * which actually contains these keys - but old watches only support this DB ID for health settings,
 * so this is the one we use.
 */
@GenerateRoomEntity(
    primaryKey = "id",
    databaseId = BlobDatabase.HealthParams,
    windowBeforeSecs = -1,
    windowAfterSecs = -1,
    onlyInsertAfter = false,
    sendDeletions = SendDeletions.All,
    manualSync = false,
)
internal data class HealthSettingsEntry(
    val id: String,
    val value: String,
    @ColumnInfo(defaultValue = "0")
    val timestamp: MillisecondInstant = MillisecondInstant(Instant.fromEpochMilliseconds(0)),
) : BlobDbItem {
    override fun key(): UByteArray = SFixedString(
        mapper = StructMapper(),
        initialSize = id.length,
        default = id,
    ).toBytes()

    override fun value(params: ValueParams): UByteArray? {
        if (!params.capabilities.contains(ProtocolCapsFlag.SupportsHealthInsights)) {
            return null
        }
        return when (id) {
            KEY_ACTIVITY_PREFERENCES -> ActivityPrefsValue.fromString(value)?.asBytes()
            KEY_HRM_PREFERENCES -> HrmPreferencesValue.fromString(value)?.asBytes(params.firmwareVersion)
            KEY_UNITS_DISTANCE -> UnitsDistanceValue.fromString(value)?.asBytes()
            KEY_HEART_RATE_PREFERENCES -> HeartRatePreferencesValue.fromString(value)?.asBytes()
            // stoandl: null below 4.42.0, so the record waits for a firmware that has its layout.
            KEY_SPO2_PREFERENCES -> Spo2PreferencesValue.fromString(value)?.asBytes(params.firmwareVersion)
            else -> null
        }
    }

    override fun recordHashCode(): Int = hashCode()

    override fun timestamp(): Instant = timestamp.instant
}

private const val KEY_ACTIVITY_PREFERENCES = "activityPreferences"
private const val KEY_HRM_PREFERENCES = "hrmPreferences"
private const val KEY_UNITS_DISTANCE = "unitsDistance"
private const val KEY_HEART_RATE_PREFERENCES = "heartRatePreferences"
// stoandl: ActivitySpO2Settings, synced through the same Prefs BlobDB as hrmPreferences.
internal const val KEY_SPO2_PREFERENCES = "spo2Preferences"
private val json = Json { ignoreUnknownKeys = true }

// ActivityHRMSettings struct grew in firmware:
//   v4.9.146: added uint8_t measurement_interval (1 → 2 bytes)
//   v4.9.150: added bool activity_tracking_enabled  (2 → 3 bytes)
private val FW_HRM_MEASUREMENT_INTERVAL = fwSentinel(4, 9, 146)
private val FW_HRM_ACTIVITY_TRACKING = fwSentinel(4, 9, 150)
private val FW_HRM_FIVE_MIN = fwSentinel(4, 39, 0)
// stoandl: ActivitySpO2Settings became the 3 byte record shaped like ActivityHRMSettings in
// v4.42.0 (PebbleOS 5507eafca). v4.41.x stores a 1 byte interval-only record and keeps the on/off
// toggle under a key of its own, and the watch refuses a write of the wrong length.
private val FW_SPO2_PREFERENCES = fwSentinel(4, 42, 0)

/** stoandl: whether [firmwareVersion] takes the `spo2Preferences` record libpebble3 sends; below it the
 *  record waits. The one SpO2 firmware gate; the daemon reports it too. */
internal fun supportsSpo2Preferences(firmwareVersion: FirmwareVersion): Boolean =
    firmwareVersion >= FW_SPO2_PREFERENCES

public fun currentYear(): Int = Clock.System.todayIn(TimeZone.currentSystemDefault()).year

private fun fwSentinel(major: Int, minor: Int, patch: Int) = FirmwareVersion(
    stringVersion = "v$major.$minor.$patch",
    timestamp = DISTANT_PAST,
    major = major,
    minor = minor,
    patch = patch,
    suffix = null,
    gitHash = "",
    isRecovery = false,
    isDualSlot = false,
    isSlot0 = false,
)

internal fun HealthSettingsEntryDao.getWatchSettings(): Flow<HealthSettings> {
    val activityPrefsFlow= getEntryFlow(KEY_ACTIVITY_PREFERENCES).map {
        ActivityPrefsValue.fromString(it?.value) ?: ActivityPrefsValue()
    }
    val unitPrefsFlow = getEntryFlow(KEY_UNITS_DISTANCE).map {
        UnitsDistanceValue.fromString(it?.value) ?: UnitsDistanceValue()
    }
    val hrmPrefsFlow = getEntryFlow(KEY_HRM_PREFERENCES).map {
        HrmPreferencesValue.fromString(it?.value) ?: HrmPreferencesValue()
    }
    val heartRatePrefsFlow = getEntryFlow(KEY_HEART_RATE_PREFERENCES).map {
        HeartRatePreferencesValue.fromString(it?.value) ?: HeartRatePreferencesValue()
    }
    // stoandl: the 5th flow, ActivitySpO2Settings.
    val spo2PrefsFlow = getEntryFlow(KEY_SPO2_PREFERENCES).map {
        Spo2PreferencesValue.fromString(it?.value) ?: Spo2PreferencesValue()
    }
    return combine(
        activityPrefsFlow,
        unitPrefsFlow,
        hrmPrefsFlow,
        heartRatePrefsFlow,
        spo2PrefsFlow,
    ) { activityPrefs, unitPrefs, hrmPrefs, heartRatePrefs, spo2Prefs ->
        HealthSettings(
            heightMm = activityPrefs.heightMm,
            weightDag = activityPrefs.weightDag,
            ageYears = activityPrefs.ageYears,
            birthYear = activityPrefs.birthYear,
            gender = activityPrefs.gender,
            trackingEnabled = activityPrefs.trackingEnabled,
            activityInsightsEnabled = activityPrefs.activityInsightsEnabled,
            sleepInsightsEnabled = activityPrefs.sleepInsightsEnabled,
            imperialUnits = unitPrefs.imperialUnits,
            hrmEnabled = hrmPrefs.enabled,
            hrmMeasurementInterval = hrmPrefs.measurementInterval,
            hrmActivityTrackingEnabled = hrmPrefs.activityTrackingEnabled,
            restingHr = heartRatePrefs.restingHr,
            elevatedHr = heartRatePrefs.elevatedHr,
            maxHr = heartRatePrefs.maxHr,
            hrZone1Threshold = heartRatePrefs.zone1Threshold,
            hrZone2Threshold = heartRatePrefs.zone2Threshold,
            hrZone3Threshold = heartRatePrefs.zone3Threshold,
            spo2Enabled = spo2Prefs.enabled,
            spo2MeasurementInterval = spo2Prefs.measurementInterval,
        )
    }
}

/** Writes only the units entry, leaving the other health settings untouched. */
internal suspend fun HealthSettingsEntryDao.setImperialUnits(imperialUnits: Boolean) {
    insertOrReplace(
        HealthSettingsEntry(
            id = KEY_UNITS_DISTANCE,
            value = UnitsDistanceValue(imperialUnits = imperialUnits).encodeToString(),
            timestamp = Clock.System.now().asMillisecond(),
        )
    )
}

internal suspend fun HealthSettingsEntryDao.setWatchSettings(healthSettings: HealthSettings) {
    val now = Clock.System.now().asMillisecond()
    val activityPrefs = ActivityPrefsValue(
        heightMm = healthSettings.heightMm,
        weightDag = healthSettings.weightDag,
        trackingEnabled = healthSettings.trackingEnabled,
        activityInsightsEnabled = healthSettings.activityInsightsEnabled,
        sleepInsightsEnabled = healthSettings.sleepInsightsEnabled,
        ageYears = healthSettings.ageYears,
        birthYear = healthSettings.birthYear,
        gender = healthSettings.gender,
    ).withBirthYear(currentYear())
    insertOrReplace(
        HealthSettingsEntry(
            id = KEY_ACTIVITY_PREFERENCES,
            value = activityPrefs.encodeToString(),
            timestamp = now,
        )
    )
    insertOrReplace(
        HealthSettingsEntry(
            id = KEY_UNITS_DISTANCE,
            value = UnitsDistanceValue(
                imperialUnits = healthSettings.imperialUnits,
            ).encodeToString(),
            timestamp = now,
        )
    )
    insertOrReplace(
        HealthSettingsEntry(
            id = KEY_HRM_PREFERENCES,
            value = HrmPreferencesValue.from(
                healthSettings,
                previous = HrmPreferencesValue.fromString(getEntry(KEY_HRM_PREFERENCES)?.value),
            ).encodeToString(),
            timestamp = now,
        )
    )
    insertOrReplace(
        HealthSettingsEntry(
            id = KEY_HEART_RATE_PREFERENCES,
            value = HeartRatePreferencesValue.forAge(
                ageYears = activityPrefs.ageYears,
                restingHr = healthSettings.restingHr,
                elevatedHr = healthSettings.elevatedHr,
            ).encodeToString(),
            timestamp = now,
        )
    )
    // stoandl: SpO2 next to the heart rate entries, written only when the save changes it.
    Spo2PreferencesValue.toWrite(
        healthSettings,
        previous = Spo2PreferencesValue.fromString(getEntry(KEY_SPO2_PREFERENCES)?.value),
    )?.let { spo2 ->
        insertOrReplace(
            HealthSettingsEntry(
                id = KEY_SPO2_PREFERENCES,
                value = spo2.encodeToString(),
                timestamp = now,
            )
        )
    }
}

/** Re-derives the age from the birth year (filling it in if missing), and the heart rate zones from the age. */
internal suspend fun HealthSettingsEntryDao.updateAgeDerivedSettings() {
    val stored = ActivityPrefsValue.fromString(getEntry(KEY_ACTIVITY_PREFERENCES)?.value) ?: return
    val activityPrefs = stored.withBirthYear(currentYear())
    if (activityPrefs != stored) {
        insertOrReplace(
            HealthSettingsEntry(
                id = KEY_ACTIVITY_PREFERENCES,
                value = activityPrefs.encodeToString(),
                timestamp = Clock.System.now().asMillisecond(),
            )
        )
    }
    val current = HeartRatePreferencesValue.fromString(getEntry(KEY_HEART_RATE_PREFERENCES)?.value)
        ?: HeartRatePreferencesValue()
    val derived = HeartRatePreferencesValue.forAge(
        ageYears = activityPrefs.ageYears,
        restingHr = current.restingHr,
        elevatedHr = current.elevatedHr,
    )
    if (derived == current) return
    insertOrReplace(
        HealthSettingsEntry(
            id = KEY_HEART_RATE_PREFERENCES,
            value = derived.encodeToString(),
            timestamp = Clock.System.now().asMillisecond(),
        )
    )
}

@Serializable
internal data class ActivityPrefsValue(
    val heightMm: Short = 1700, // 170cm in mm (default height)
    val weightDag: Short = 7000, // 70kg in decagrams (default weight)
    val trackingEnabled: Boolean = false,
    val activityInsightsEnabled: Boolean = false,
    val sleepInsightsEnabled: Boolean = false,
    val ageYears: Int = 35,
    val birthYear: Int? = null, // Phone-only; the watch only knows ageYears
    val gender: HealthGender = HealthGender.Female,
) {
    /** The watch doesn't know the birth year: keep the stored one unless the watch changed the age. */
    fun withBirthYearFrom(stored: ActivityPrefsValue?): ActivityPrefsValue =
        copy(birthYear = stored?.birthYear?.takeIf { stored.ageYears == ageYears })

    /** Derives age from birth year, or birth year from age if it isn't known yet. */
    fun withBirthYear(currentYear: Int): ActivityPrefsValue = when (birthYear) {
        null -> copy(birthYear = currentYear - ageYears)
        else -> copy(ageYears = currentYear - birthYear)
    }

    companion object {
        fun ActivityPrefsValue.encodeToString(): String = json.encodeToString(this)
        fun fromString(value: String?): ActivityPrefsValue? = value?.let { json.decodeFromString(value) }
        fun ActivityPrefsValue.asBytes(): UByteArray = ActivityPrefsBlobItem(
            heightMm = heightMm.toUShort(),
            weightDag = weightDag.toUShort(),
            trackingEnabled = trackingEnabled,
            activityInsightsEnabled = activityInsightsEnabled,
            sleepInsightsEnabled = sleepInsightsEnabled,
            ageYears = ageYears.toByte(),
            gender = gender.value,
        ).toBytes()
    }
}

@Serializable
internal data class UnitsDistanceValue(
    val imperialUnits: Boolean = false, // false = metric (km/kg), true = imperial (mi/lb)
) {
    companion object {
        fun UnitsDistanceValue.encodeToString(): String = json.encodeToString(this)
        fun fromString(value: String?): UnitsDistanceValue? = value?.let { json.decodeFromString(value) }
        fun UnitsDistanceValue.asBytes(): UByteArray = DistanceUnitsBlobItem(
            imperialUnits = imperialUnits,
        ).toBytes()
    }
}

@Serializable
internal data class HrmPreferencesValue(
    val enabled: Boolean = true,
    val measurementInterval: HRMonitoringInterval = HRMonitoringInterval.TenMin,
    val activityTrackingEnabled: Boolean = false,
    /**
     * The watch's interval code when [HRMonitoringInterval] has no name for it (an option a newer
     * firmware added). It wins on the wire, so writing the other fields hands the watch its own
     * choice back instead of the last interval we could name, which [measurementInterval] keeps.
     */
    val unknownMeasurementInterval: Byte? = null,
) {
    companion object {
        fun HrmPreferencesValue.encodeToString(): String = json.encodeToString(this)
        fun fromString(value: String?): HrmPreferencesValue? = value?.let { json.decodeFromString(value) }

        /**
         * Decodes the watch's ActivityHRMSettings blob. Fields the watch's firmware is too old to
         * send take the defaults. An interval code we can't name is kept verbatim in
         * [unknownMeasurementInterval]; [measurementInterval] then stays at [previous]'s.
         */
        fun fromWatchBytes(bytes: UByteArray, previous: HrmPreferencesValue?): HrmPreferencesValue {
            // SOptional auto-detects presence from the remaining buffer length.
            val blob = HrmPreferencesBlobItem(
                enabled = false,
                measurementInterval = 0,
                hasMeasurementInterval = true,
                activityTrackingEnabled = false,
                hasActivityTrackingEnabled = true,
            )
            blob.fromBytes(DataBuffer(bytes))
            val defaults = HrmPreferencesValue()
            val code = blob.measurementInterval.get()
            val named = code?.let { HRMonitoringInterval.fromInt(it) }
            val unknown = code?.takeIf { named == null }
            return HrmPreferencesValue(
                enabled = blob.enabled.get() != 0.toByte(),
                measurementInterval = named
                    ?: previous?.measurementInterval?.takeIf { unknown != null }
                    ?: defaults.measurementInterval,
                activityTrackingEnabled = blob.activityTrackingEnabled.get()
                    ?: defaults.activityTrackingEnabled,
                unknownMeasurementInterval = unknown,
            )
        }

        /**
         * The value to store for [settings]. An interval code from the watch that we can't name
         * survives as long as the interval in [settings] is the one [previous] showed for it, that
         * is until someone picks a different interval.
         */
        fun from(settings: HealthSettings, previous: HrmPreferencesValue?): HrmPreferencesValue =
            HrmPreferencesValue(
                enabled = settings.hrmEnabled,
                measurementInterval = settings.hrmMeasurementInterval,
                activityTrackingEnabled = settings.hrmActivityTrackingEnabled,
                unknownMeasurementInterval = previous?.unknownMeasurementInterval
                    ?.takeIf { settings.hrmMeasurementInterval == previous.measurementInterval },
            )

        // ActivityHRMSettings grew over time and the watch rejects writes whose length doesn't
        // match the compiled-in struct size. Cutoffs:
        //   < v4.9.146 → 1 byte (just `enabled`) — legacy Pebble hardware that can't be updated
        //   v4.9.146 to v4.9.149 → 2 bytes (added measurement_interval)
        //   ≥ v4.9.150 → 3 bytes (added activity_tracking_enabled)
        fun HrmPreferencesValue.asBytes(firmwareVersion: FirmwareVersion): UByteArray =
            HrmPreferencesBlobItem(
                enabled = enabled,
                measurementInterval = unknownMeasurementInterval ?: measurementInterval.value,
                hasMeasurementInterval = firmwareVersion >= FW_HRM_MEASUREMENT_INTERVAL,
                activityTrackingEnabled = activityTrackingEnabled,
                hasActivityTrackingEnabled = firmwareVersion >= FW_HRM_ACTIVITY_TRACKING,
            ).toBytes()
    }
}

/**
 * stoandl: the watch's ActivitySpO2Settings (`enabled`, `measurement_interval`,
 * `activity_tracking_enabled`), which shares ActivityHRMSettings' 3 byte layout from PebbleOS
 * 4.42.0. Only the Time 2 has the sensor; other watches store the record and ignore it.
 * `activity_tracking_enabled` is unused from 4.45 (fw 57e61e3f6), but stays in the record.
 */
@Serializable
internal data class Spo2PreferencesValue(
    val enabled: Boolean = false,
    /** The firmware treats [HRMonitoringInterval.FiveMin] (and any code it can't name) as 10 minutes. */
    val measurementInterval: HRMonitoringInterval = HRMonitoringInterval.TenMin,
    /**
     * SpO2 during activities: a wrist toggle on PebbleOS 4.42–4.44; unused from 4.45 (fw 57e61e3f6)
     * but still in the record, so stoandl hands the watch's value back unchanged.
     */
    val activityTrackingEnabled: Boolean = false,
    /** As [HrmPreferencesValue.unknownMeasurementInterval]: an interval code we can't name, kept verbatim. */
    val unknownMeasurementInterval: Byte? = null,
) {
    companion object {
        /** The record's length from 4.42.0 ([supportsSpo2Preferences]). */
        const val SIZE = 3

        fun Spo2PreferencesValue.encodeToString(): String = json.encodeToString(this)
        fun fromString(value: String?): Spo2PreferencesValue? = value?.let { json.decodeFromString(value) }

        /** Decodes the watch's 3 bytes ([SIZE]; the caller drops a pre-4.42 1 byte record). */
        fun fromWatchBytes(bytes: UByteArray, previous: Spo2PreferencesValue?): Spo2PreferencesValue {
            val hrm = HrmPreferencesValue.fromWatchBytes(
                bytes,
                previous?.let {
                    HrmPreferencesValue(measurementInterval = it.measurementInterval)
                },
            )
            return Spo2PreferencesValue(
                enabled = hrm.enabled,
                measurementInterval = hrm.measurementInterval,
                activityTrackingEnabled = hrm.activityTrackingEnabled,
                unknownMeasurementInterval = hrm.unknownMeasurementInterval,
            )
        }

        /** The value to store for [settings]; the rest comes from [previous], as [HrmPreferencesValue.from]. */
        fun from(settings: HealthSettings, previous: Spo2PreferencesValue?): Spo2PreferencesValue =
            Spo2PreferencesValue(
                enabled = settings.spo2Enabled,
                measurementInterval = settings.spo2MeasurementInterval,
                activityTrackingEnabled = previous?.activityTrackingEnabled ?: false,
                unknownMeasurementInterval = previous?.unknownMeasurementInterval
                    ?.takeIf { settings.spo2MeasurementInterval == previous.measurementInterval },
            )

        /**
         * The value a save of [settings] stores, or null when it leaves SpO2 as stored ([previous],
         * the defaults without a record). A fresh timestamp makes the record dirty and newer than a
         * choice made on the wrist that hasn't synced yet, so a profile save that never touched SpO2
         * would push the stale value back over it (the watch's write then answers `DataStale`).
         */
        fun toWrite(settings: HealthSettings, previous: Spo2PreferencesValue?): Spo2PreferencesValue? =
            from(settings, previous).takeIf { it != (previous ?: Spo2PreferencesValue()) }

        /** The wire form, or null when [supportsSpo2Preferences] says the firmware has another layout. */
        fun Spo2PreferencesValue.asBytes(firmwareVersion: FirmwareVersion): UByteArray? {
            if (!supportsSpo2Preferences(firmwareVersion)) return null
            return HrmPreferencesBlobItem(
                enabled = enabled,
                measurementInterval = unknownMeasurementInterval ?: measurementInterval.value,
                hasMeasurementInterval = true,
                activityTrackingEnabled = activityTrackingEnabled,
                hasActivityTrackingEnabled = true,
            ).toBytes()
        }
    }
}

@Serializable
internal data class HeartRatePreferencesValue(
    val restingHr: Short = 70,
    val elevatedHr: Short = 100,
    val maxHr: Short = 190, // 220 − default age (30)
    val zone1Threshold: Short = 130, // 50% of HRR
    val zone2Threshold: Short = 154, // 70% of HRR
    val zone3Threshold: Short = 172, // 85% of HRR
) {
    companion object {
        fun HeartRatePreferencesValue.encodeToString(): String = json.encodeToString(this)
        fun fromString(value: String?): HeartRatePreferencesValue? = value?.let { json.decodeFromString(value) }

        /**
         * Max HR is 220 - age and the zones start at 50%, 70% and 85% of the heart rate reserve,
         * as the firmware defaults do for age 30.
         */
        fun forAge(
            ageYears: Int,
            restingHr: Short = 70,
            elevatedHr: Short = 100,
        ): HeartRatePreferencesValue {
            val maxHr = (220 - ageYears.coerceIn(1, 120)).coerceAtLeast(elevatedHr.toInt())
            val reserve = (maxHr - restingHr).coerceAtLeast(0)
            fun threshold(percent: Int) = (restingHr + (reserve * percent + 50) / 100).toShort()
            return HeartRatePreferencesValue(
                restingHr = restingHr,
                elevatedHr = elevatedHr,
                maxHr = maxHr.toShort(),
                zone1Threshold = threshold(50),
                zone2Threshold = threshold(70),
                zone3Threshold = threshold(85),
            )
        }

        fun HeartRatePreferencesValue.asBytes(): UByteArray = HeartRatePreferencesBlobItem(
            restingHr = restingHr.toUByte(),
            elevatedHr = elevatedHr.toUByte(),
            maxHr = maxHr.toUByte(),
            zone1Threshold = zone1Threshold.toUByte(),
            zone2Threshold = zone2Threshold.toUByte(),
            zone3Threshold = zone3Threshold.toUByte(),
        ).toBytes()
    }
}

internal class ActivityPrefsBlobItem(
    heightMm: UShort,
    weightDag: UShort,
    trackingEnabled: Boolean,
    activityInsightsEnabled: Boolean,
    sleepInsightsEnabled: Boolean,
    ageYears: Byte,
    gender: Byte,
) : StructMappable(endianness = Endian.Little) {
    val heightMm: SUShort = SUShort(m, heightMm, endianness = Endian.Little)
    val weightDag: SUShort = SUShort(m, weightDag, endianness = Endian.Little)
    val trackingEnabled: SByte = SByte(m, if (trackingEnabled) 0x01 else 0x00)
    val activityInsightsEnabled: SByte = SByte(m, if (activityInsightsEnabled) 0x01 else 0x00)
    val sleepInsightsEnabled: SByte = SByte(m, if (sleepInsightsEnabled) 0x01 else 0x00)
    val ageYears: SByte = SByte(m, ageYears)
    val gender: SByte = SByte(m, gender)
}

internal class DistanceUnitsBlobItem(
    imperialUnits: Boolean,
) : StructMappable(endianness = Endian.Little) {
    val imperialUnits: SByte = SByte(m, if (imperialUnits) 0x01 else 0x00)
}

internal class HrmPreferencesBlobItem(
    enabled: Boolean,
    measurementInterval: Byte,
    hasMeasurementInterval: Boolean,
    activityTrackingEnabled: Boolean,
    hasActivityTrackingEnabled: Boolean,
) : StructMappable(endianness = Endian.Little) {
    val enabled: SByte = SByte(m, if (enabled) 0x01 else 0x00)
    val measurementInterval: SOptional<Byte> = SOptional(m, SByte(StructMapper(), measurementInterval), hasMeasurementInterval)
    val activityTrackingEnabled: SOptional<Boolean> = SOptional(m, SBoolean(StructMapper(), activityTrackingEnabled), hasActivityTrackingEnabled)
}

internal class HeartRatePreferencesBlobItem(
    restingHr: UByte,
    elevatedHr: UByte,
    maxHr: UByte,
    zone1Threshold: UByte,
    zone2Threshold: UByte,
    zone3Threshold: UByte,
) : StructMappable(endianness = Endian.Little) {
    val restingHr: SUByte = SUByte(m, restingHr)
    val elevatedHr: SUByte = SUByte(m, elevatedHr)
    val maxHr: SUByte = SUByte(m, maxHr)
    val zone1Threshold: SUByte = SUByte(m, zone1Threshold)
    val zone2Threshold: SUByte = SUByte(m, zone2Threshold)
    val zone3Threshold: SUByte = SUByte(m, zone3Threshold)
}

public enum class HealthGender(
    internal val value: Byte,
) {
    Female(0),
    Male(1),
    Other(2),
    ;

    public companion object {
        internal fun fromInt(value: Byte): HealthGender = entries.first { it.value == value }
    }
}

/**
 * The firmware's `HRMonitoringInterval` (`include/pbl/services/activity/activity.h`), in display
 * order: [FiveMin] was appended to the firmware enum (code 4) but is listed first.
 */
public enum class HRMonitoringInterval(public val value: Byte) {
    /** Firmware 4.39.0 and later (PebbleOS 2edd1c78c). Older firmware treats the code as invalid
     *  and shows and measures 10 minutes; see [isSupportedBy]. */
    FiveMin(4),
    TenMin(0),
    ThirtyMin(1),
    OneHour(2),
    Disabled(3),
    ;

    public fun isSupportedBy(firmwareVersion: FirmwareVersion): Boolean =
        this != FiveMin || firmwareVersion >= FW_HRM_FIVE_MIN

    public companion object {
        /** The interval for a firmware code, or null for one a newer firmware added. Never throws
         *  and never guesses: the code comes from the watch, and [HrmPreferencesValue] keeps an
         *  unnamed one verbatim (upstream maps it to [TenMin], which would write 10 minutes back). */
        internal fun fromInt(value: Byte): HRMonitoringInterval? = entries.firstOrNull { it.value == value }
    }
}

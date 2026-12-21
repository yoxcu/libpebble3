package io.rebble.libpebblecommon.database.entity

import co.touchlab.kermit.Logger
import coredev.BlobDatabase
import coredev.GenerateRoomEntity
import coredev.SendDeletions
import io.rebble.libpebblecommon.LibPebbleConfig
import io.rebble.libpebblecommon.SystemAppIDs.HEALTH_APP_UUID
import io.rebble.libpebblecommon.SystemAppIDs.QUIET_TIME_TOGGLE_UUID
import io.rebble.libpebblecommon.SystemAppIDs.TIMELINE_FUTURE_UUID
import io.rebble.libpebblecommon.SystemAppIDs.CLEAR_NOTIFICATIONS_UUID
import io.rebble.libpebblecommon.SystemAppIDs.QUICK_LAUNCH_NOTHING_UUID
import io.rebble.libpebblecommon.SystemAppIDs.TOUCH_TOGGLE_UUID
import io.rebble.libpebblecommon.database.MillisecondInstant
import io.rebble.libpebblecommon.database.asMillisecond
import io.rebble.libpebblecommon.database.dao.BlobDbItem
import io.rebble.libpebblecommon.database.dao.ValueParams
import io.rebble.libpebblecommon.database.dao.WatchPreference
import io.rebble.libpebblecommon.database.entity.QuickLaunchSetting.Companion.toJson
import io.rebble.libpebblecommon.metadata.WatchType
import io.rebble.libpebblecommon.packets.ProtocolCapsFlag
import io.rebble.libpebblecommon.packets.blobdb.TimelineAttribute
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem.Attribute
import io.rebble.libpebblecommon.services.FirmwareVersion
import io.rebble.libpebblecommon.services.blobdb.DbWrite
import io.rebble.libpebblecommon.structmapper.SBoolean
import io.rebble.libpebblecommon.structmapper.SFixedList
import io.rebble.libpebblecommon.structmapper.SFixedString
import io.rebble.libpebblecommon.structmapper.SNullTerminatedString
import io.rebble.libpebblecommon.structmapper.SUByte
import io.rebble.libpebblecommon.structmapper.SUInt
import io.rebble.libpebblecommon.structmapper.SUShort
import io.rebble.libpebblecommon.structmapper.SUUID
import io.rebble.libpebblecommon.structmapper.StructMappable
import io.rebble.libpebblecommon.structmapper.StructMapper
import io.rebble.libpebblecommon.timeline.TimelineColor
import io.rebble.libpebblecommon.timeline.toPebbleColor
import io.rebble.libpebblecommon.util.DataBuffer
import io.rebble.libpebblecommon.util.Endian
import io.rebble.libpebblecommon.util.asTimelineColor
import io.rebble.libpebblecommon.util.toPebbleColor
import io.rebble.libpebblecommon.util.toProtocolNumber
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.isoDayNumber
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

public fun watchReceivesWatchPrefs(capabilities: Set<ProtocolCapsFlag>, config: LibPebbleConfig): Boolean =
    ProtocolCapsFlag.SupportsBlobDbVersion in capabilities && config.watchConfig.enableWatchSettingsSync

@GenerateRoomEntity(
    primaryKey = "id",
    databaseId = BlobDatabase.WatchPrefs,
    windowBeforeSecs = -1,
    windowAfterSecs = -1,
    onlyInsertAfter = false,
    sendDeletions = SendDeletions.All,
    manualSync = false,
)
internal data class WatchPrefItem(
    val id: String,
    val value: String,
    val timestamp: MillisecondInstant,
) : BlobDbItem {
    override fun key(): UByteArray =
        SNullTerminatedString(StructMapper(), id).toBytes()

    override fun value(params: ValueParams): UByteArray? {
        if (!params.libPebbleConfigFlow.value.watchConfig.enableWatchSettingsSync) {
            logger.d("Watch settings sync disabled")
            return null
        }
        val type = WatchPref.from(id)
        if (type == null) {
            // stoandl: TRACE, so the DEBUG lines above and below (why a known key isn't sent) aren't buried in keys
            // the firmware has and libpebble3 doesn't map.
            logger.v { "Don't know how to encode watch pref key: $id" }
            return null
        }
        // Fork (stoandl): older firmware rejects the key, leaving the record dirty and re-sent on every connect.
        val minFirmware = type.minFirmware
        if (minFirmware != null && !minFirmware.isMetBy(params.firmwareVersion)) {
            logger.d { "Not sending watch pref $id: needs PebbleOS $minFirmware, watch runs ${params.firmwareVersion.stringVersion}" }
            return null
        }
        if (!type.isReadBy(params.capabilities)) { // stoandl
            logger.d { "Not sending watch pref $id: a watch with ${type.retiredBy} reads the key as something else" }
            return null
        }
        if (!type.isTakenBy(params.firmwareVersion)) { // stoandl
            logger.d { "Not sending watch pref $id: from PebbleOS ${type.retiredFrom} the watch only mirrors it from its Quiet Time schedules" }
            return null
        }
        if (!type.isReadOn(params.platform)) { // stoandl
            logger.d { "Not sending watch pref $id: ${params.platform.codename} firmware doesn't read the key" }
            return null
        }
        // stoandl: an option newer than the watch's firmware is refused (or reset to the default), so it waits
        // like a key newer than the whitelist.
        val optionMinFirmware = (type as? EnumWatchPref)?.let { pref -> value.toUByteOrNull()?.let { pref.optionMinFirmware(it) } }
        if (optionMinFirmware != null && !optionMinFirmware.isMetBy(params.firmwareVersion)) {
            logger.d { "Not sending watch pref $id = $value: the option needs PebbleOS $optionMinFirmware, watch runs ${params.firmwareVersion.stringVersion}" }
            return null
        }
        logger.v { "trying to insert watch pref to watch blobdb: $id / $value" }
        val bytes = try {
            when (type.type) {
                WatchPrefType.TypeString -> SNullTerminatedString(StructMapper(), value)
                    .toBytes()

                WatchPrefType.TypeUuid -> SFixedString(
                    StructMapper(),
                    value.length,
                    value
                ).toBytes()

                WatchPrefType.TypeUInt8, WatchPrefType.TypeBoolean -> SUByte(
                    StructMapper(),
                    value.toUByte().applyOffsetForSendToWatch(id, params.platform)
                ).toBytes()

                WatchPrefType.TypeUInt16 -> SUShort(
                    StructMapper(),
                    value.toUShort(),
                    endianness = Endian.Little
                ).toBytes()

                WatchPrefType.TypeUInt32 -> SUInt(
                    StructMapper(),
                    value.toUInt(),
                    endianness = Endian.Little
                ).toBytes()

                WatchPrefType.TypeSchedule -> {
                    val schedule = QuietTimeSchedule.parse(value)
                    if (schedule == null) {
                        logger.w { "Invalid schedule value: $value" }
                        null
                    } else {
                        ubyteArrayOf(
                            schedule.fromHour.toUByte(),
                            schedule.fromMinute.toUByte(),
                            schedule.toHour.toUByte(),
                            schedule.toMinute.toUByte(),
                        )
                    }
                }

                WatchPrefType.TypeQuickLaunch -> {
                    val setting = QuickLaunchSetting.fromJson(value)
                    // Fork (stoandl): a watch without the action reads its UUID as an uninstalled app, and
                    // before PebbleOS 4.40 a tap on such a button reboots the watch.
                    val support = QuickLaunchActionSupport.of(setting.uuid)
                    if (setting.enabled && support != null && !support.isMetBy(params.platform, params.firmwareVersion)) {
                        logger.d { "Not sending watch pref $id: ${params.platform.codename} on ${params.firmwareVersion.stringVersion} lacks the action ${setting.uuid}" }
                        return null
                    }
                    val struct = QLMappable(
                        enabled = setting.enabled,
                        uuid = setting.uuid,
                    )
                    struct.toBytes()
                }

                // stoandl: an unused slot goes as zeros; one the watch wouldn't take isn't sent (it would
                // revert it and leave the record dirty).
                WatchPrefType.TypeQuietTimeSlot -> {
                    val slot = QuietTimeSlot.fromJson(value)
                    if (slot.used && !slot.isValid()) {
                        logger.w { "Invalid Quiet Time schedule $id: $value" }
                        null
                    } else {
                        slot.toBytes()
                    }
                }

                WatchPrefType.TypeColor -> {
                    val color = TimelineColor.findByName(value)
                    if (color == null) {
                        logger.w { "Unknown color: $value" }
                        null
                    } else {
                        SUByte(StructMapper(), color.toPebbleColor().toProtocolNumber()).toBytes()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(e) { "Error encoding watch pref record $id" }
            return null
        }
        return bytes
    }

    override fun recordHashCode(): Int = hashCode()

    override fun timestamp(): Instant {
        return timestamp.instant
    }
}

public enum class WatchPrefType {
    TypeString,
    TypeUuid,
    TypeBoolean,
    TypeUInt8,
    TypeUInt16,
    TypeUInt32,
    TypeQuickLaunch,
    TypeColor,
    TypeSchedule,
    TypeQuietTimeSlot, // stoandl: QuietTimeSlot, a 9-byte struct
}

private val json = Json { ignoreUnknownKeys = true }
private val NULL_UUID = Uuid.parse("ffffffff-ffff-ffff-ffff-ffffffffffff")

@Serializable
public data class QuickLaunchSetting(
    val enabled: Boolean,
    val uuid: Uuid?,
) {
    public companion object {
        internal fun fromJson(str: String): QuickLaunchSetting = json.decodeFromString(str)
        internal fun QuickLaunchSetting.toJson(): String = json.encodeToString(this)
    }
}

/**
 * Fork (stoandl): a firmware Quick Launch action that only some watches have. The firmware registers it
 * only on [watchTypes] boards from [minFirmware] on; a host must not send it to any other watch.
 */
internal data class QuickLaunchActionSupport(
    val minFirmware: WatchPrefMinFirmware,
    val watchTypes: Set<WatchType>,
) {
    fun isMetBy(watchType: WatchType, firmware: FirmwareVersion): Boolean =
        watchType in watchTypes && minFirmware.isMetBy(firmware)

    companion object {
        private val byUuid = mapOf(
            // Toggle Touch (fw 4.39.0, `TOUCH_TOGGLE` under CONFIG_TOUCH): obelix (emery) and getafix (gabbro).
            TOUCH_TOGGLE_UUID to QuickLaunchActionSupport(WatchPrefMinFirmware(4, 39), setOf(WatchType.EMERY, WatchType.GABBRO)),
            // stoandl: Clear Notification History (`NOTIFICATIONS_CLEAR_HISTORY`, system app -100) came with the
            // Quick Launch action picker of fw 4.38.0 (with "Nothing", -101, below), on every board. Upstream lists it in
            // SYSTEM_SHORTCUTS for every watch; older firmware reads it as an uninstalled app (before 4.40 a tap
            // on such a button reboots the watch).
            CLEAR_NOTIFICATIONS_UUID to QuickLaunchActionSupport(WatchPrefMinFirmware(4, 38), WatchType.entries.toSet()),
            QUICK_LAUNCH_NOTHING_UUID to QuickLaunchActionSupport(WatchPrefMinFirmware(4, 38), WatchType.entries.toSet()),
        )

        /** What the action [uuid] needs, or null when every watch has it (or it is an app). */
        fun of(uuid: Uuid?): QuickLaunchActionSupport? = uuid?.let { byUuid[it] }

        /** Whether launching [uuid] on this watch reaches the action, not an uninstalled app (true unless [of] lists it). */
        fun isLaunchableOn(uuid: Uuid, watchType: WatchType, firmware: FirmwareVersion): Boolean =
            of(uuid)?.isMetBy(watchType, firmware) != false
    }
}

/**
 * Fork (stoandl): the oldest PebbleOS that takes the option [code] of this enum pref, or null when every
 * release with the key does. Older firmware refuses a newer code: v4.41 `prv_set_s_units_wind` resets the
 * watch to Automatic for m/s and knots (UnitsWind grew to 5 in v4.42.0), and the vibe scores 15 to 20 are
 * VIBE_DEFs of v4.38.0 (12 in v4.37.0, 18 from v4.38.0). [WatchPrefItem.value] sends nothing below it, as
 * for [minFirmware]; a code that is no option ([UnknownWatchPrefEnum]) came from the watch and has no gate.
 */
internal fun EnumWatchPref.optionMinFirmware(code: UByte): WatchPrefMinFirmware? = when {
    this == EnumWatchPref.WindSpeed && code in WIND_UNITS_4_42 -> WatchPrefMinFirmware(4, 42)
    options.any { it is VibeScore } && code in VIBE_SCORES_4_38 -> WatchPrefMinFirmware(4, 38)
    else -> null
}

private val WIND_UNITS_4_42 = setOf(WindUnits.MetersPerSecond.code, WindUnits.Knots.code)
private val VIBE_SCORES_4_38 = listOf(
    VibeScore.DoublePulseMedium, VibeScore.PebbleMorse, VibeScore.Heartbeat,
    VibeScore.DoubleTap, VibeScore.Wave, VibeScore.Imperial,
).map { it.code }.toSet()

internal class QLMappable(
    enabled: Boolean = true,
    uuid: Uuid? = null,
) : StructMappable() {
    val enabled: SBoolean = SBoolean(m, enabled)
    val uuid: SUUID = SUUID(m, uuid ?: NULL_UUID)
}

/**
 * A daily window in the watch's local time. A window whose end is before its start runs overnight
 * (e.g. 22:00 to 07:00).
 */
@Serializable
public data class QuietTimeSchedule(
    val fromHour: Int,
    val fromMinute: Int,
    val toHour: Int,
    val toMinute: Int,
) {
    public fun fromTime(): String = time(fromHour, fromMinute)
    public fun toTime(): String = time(toHour, toMinute)
    internal fun encode(): String = "${fromTime()}-${toTime()}"

    public fun contains(time: LocalTime): Boolean {
        val from = LocalTime(fromHour, fromMinute)
        val to = LocalTime(toHour, toMinute)
        return if (from < to) time >= from && time < to else time >= from || time < to
    }

    public companion object {
        private fun time(hour: Int, minute: Int): String =
            "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"

        internal fun parse(value: String): QuietTimeSchedule? {
            val times = value.split('-')
            if (times.size != 2) return null
            val (from, to) = times.map { parseTime(it) ?: return null }
            return QuietTimeSchedule(from.first, from.second, to.first, to.second)
        }

        private fun parseTime(value: String): Pair<Int, Int>? {
            val parts = value.trim().split(':')
            if (parts.size != 2) return null
            val hour = parts[0].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            val minute = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            return hour to minute
        }
    }
}

/**
 * Fork (stoandl): one of the five Quiet Time schedules of PebbleOS 4.42 (`DoNotDisturbScheduleSlot` in
 * do_not_disturb.h, keys `qtSchedule0` to `qtSchedule4`; the same at v4.47.3), which replaced the weekday
 * and weekend schedules ([QuietTimeSlotWatchPref.retiredLegacy]). [kind] is one of the KIND_ constants,
 * [days] the days of a [KIND_CUSTOM] slot as a `PBL_CRON_WDAY_` mask (Sunday is bit 0). A [legacy] slot
 * is one the watch migrated from an old weekday or weekend schedule; it keeps that schedule's rule until
 * its days change ([isActiveAt]).
 */
@Serializable
internal data class QuietTimeSlot(
    val used: Boolean,
    val enabled: Boolean,
    val kind: Int,
    val days: Int,
    val schedule: QuietTimeSchedule,
    val legacy: Boolean,
) {
    /** The days the slot applies to, as a `PBL_CRON_WDAY_` mask; 0 for a kind this firmware doesn't
     *  know (`do_not_disturb_schedule_slot_get_days`). */
    fun daysMask(): Int = when (kind) {
        KIND_EVERY_DAY -> ALL_DAYS
        KIND_WEEKDAYS -> WEEKDAYS
        KIND_WEEKENDS -> WEEKENDS
        KIND_CUSTOM -> days and ALL_DAYS
        else -> 0
    }

    /** Whether the watch takes the slot (`do_not_disturb_schedule_slot_is_valid`): a known kind, times
     *  within the day and, for custom days, at least one day and no other bit. */
    fun isValid(): Boolean {
        if (kind !in KIND_EVERY_DAY..KIND_CUSTOM) return false
        if (schedule.fromHour !in 0..23 || schedule.toHour !in 0..23) return false
        if (schedule.fromMinute !in 0..59 || schedule.toMinute !in 0..59) return false
        return kind != KIND_CUSTOM || (days != 0 && days and ALL_DAYS.inv() == 0)
    }

    /**
     * Whether this slot puts the watch in Quiet Time at [now] (watch-local time): used, enabled and
     * inside its period (`prv_is_in_slot_period`). A period whose end is before its start runs past
     * midnight and belongs to the day it starts: a Wednesday 22:00-07:00 slot covers Thursday 02:00,
     * not Wednesday 02:00. A [legacy] slot keeps the old rule instead: on each of its days, before the
     * end and after the start. Start = end is never.
     */
    fun isActiveAt(now: LocalDateTime): Boolean {
        if (!used || !enabled) return false
        val from = schedule.fromHour * 60 + schedule.fromMinute
        val to = schedule.toHour * 60 + schedule.toMinute
        val minute = now.hour * 60 + now.minute
        val days = daysMask()
        val today = 1 shl (now.dayOfWeek.isoDayNumber % 7)
        val onToday = days and today != 0
        return when {
            from < to -> onToday && minute >= from && minute < to
            from == to -> false
            legacy -> onToday && (minute >= from || minute < to)
            else -> (onToday && minute >= from) || (nextDays(days) and today != 0 && minute < to)
        }
    }

    /** The 9-byte struct the watch stores; an unused slot is all zeros, as the watch writes one. */
    fun toBytes(): UByteArray {
        if (!used) return UByteArray(SIZE)
        return ubyteArrayOf(
            1u, (if (enabled) 1 else 0).toUByte(), kind.toUByte(), days.toUByte(),
            schedule.fromHour.toUByte(), schedule.fromMinute.toUByte(),
            schedule.toHour.toUByte(), schedule.toMinute.toUByte(),
            (if (legacy) 1 else 0).toUByte(),
        )
    }

    /**
     * The slot as stoandl writes it: `none` when unused, else `[off ]<days> HH:MM-HH:MM`, where `off` marks a
     * disabled slot and the days are `every day`, `weekdays`, `weekends` or day names Monday first
     * (`Mon,Wed`). [parse] takes it back.
     */
    fun text(): String {
        if (!used) return NONE
        val dayText = when (kind) {
            KIND_EVERY_DAY -> "every day"
            KIND_WEEKDAYS -> "weekdays"
            KIND_WEEKENDS -> "weekends"
            KIND_CUSTOM -> DAY_NAMES.filter { (bit, _) -> days and bit != 0 }.joinToString(",") { it.second }
            else -> "unknown days"
        }
        return (if (enabled) "" else "off ") + "$dayText ${schedule.encode()}"
    }

    companion object {
        const val KIND_EVERY_DAY: Int = 0
        const val KIND_WEEKDAYS: Int = 1
        const val KIND_WEEKENDS: Int = 2
        const val KIND_CUSTOM: Int = 3
        const val SIZE: Int = 9
        private const val NONE = "none"
        private const val ALL_DAYS = 0x7F
        private const val WEEKDAYS = 0x3E
        private const val WEEKENDS = 0x41

        val UNUSED: QuietTimeSlot = QuietTimeSlot(false, false, KIND_EVERY_DAY, 0, QuietTimeSchedule(0, 0, 0, 0), false)

        /** `PBL_CRON_WDAY_` bit → name, Monday first. */
        private val DAY_NAMES = listOf(
            0x02 to "Mon", 0x04 to "Tue", 0x08 to "Wed", 0x10 to "Thu", 0x20 to "Fri", 0x40 to "Sat", 0x01 to "Sun",
        )
        private val FULL_DAY_NAMES = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
        private val TEXT = Regex("""^(?:(off)\s+)?(.+?)\s+(\S+\s*-\s*\S+)$""", RegexOption.IGNORE_CASE)

        /** Each day in a `PBL_CRON_WDAY_` mask moved to the day after (`prv_next_days`). */
        private fun nextDays(days: Int): Int = ((days shl 1) or (days shr 6)) and ALL_DAYS

        private fun dayBit(name: String): Int? {
            val n = name.trim().lowercase()
            val index = DAY_NAMES.indexOfFirst { it.second.lowercase() == n }.takeIf { it >= 0 }
                ?: FULL_DAY_NAMES.indexOf(n).takeIf { it >= 0 }
                ?: return null
            return DAY_NAMES[index].first
        }

        /**
         * [value] in the [text] form (case and spaces ignored, day names also in full), or null when it isn't
         * one or the watch wouldn't take it ([isValid]). The result is [legacy] only while [current] is and
         * the days stay the same: the watch clears the flag of a slot whose days change, and of one
         * written to a slot that wasn't in use (`prv_reload_schedule_slot`).
         */
        fun parse(value: String, current: QuietTimeSlot?): QuietTimeSlot? {
            val trimmed = value.trim()
            if (trimmed.equals(NONE, ignoreCase = true)) return UNUSED
            val match = TEXT.matchEntire(trimmed) ?: return null
            val (off, dayText, window) = match.destructured
            val schedule = QuietTimeSchedule.parse(window) ?: return null
            val (kind, days) = when (dayText.trim().lowercase().replace(Regex("\\s+"), " ")) {
                "every day", "everyday", "daily" -> KIND_EVERY_DAY to 0
                "weekdays" -> KIND_WEEKDAYS to 0
                "weekends" -> KIND_WEEKENDS to 0
                else -> KIND_CUSTOM to dayText.split(',').fold(0) { mask, day -> mask or (dayBit(day) ?: return null) }
            }
            val slot = QuietTimeSlot(true, off.isEmpty(), kind, days, schedule, legacy = false)
            val legacy = current != null && current.used && current.legacy && current.daysMask() == slot.daysMask()
            return slot.copy(legacy = legacy).takeIf { it.isValid() }
        }

        /** The 9-byte struct from the watch, or null for any other length. An unused slot reads as [UNUSED]. */
        fun fromBytes(bytes: UByteArray): QuietTimeSlot? {
            if (bytes.size != SIZE) return null
            if (bytes[0].toInt() == 0) return UNUSED
            return QuietTimeSlot(
                used = true,
                enabled = bytes[1].toInt() != 0,
                kind = bytes[2].toInt(),
                days = bytes[3].toInt(),
                schedule = QuietTimeSchedule(bytes[4].toInt(), bytes[5].toInt(), bytes[6].toInt(), bytes[7].toInt()),
                legacy = bytes[8].toInt() != 0,
            )
        }

        fun fromJson(str: String): QuietTimeSlot = json.decodeFromString(str)
    }

    fun toJson(): String = json.encodeToString(this)
}

/** Fork (stoandl): a PebbleOS release; a `-suffix` build counts as its release. */
internal data class WatchPrefMinFirmware(val major: Int, val minor: Int, val patch: Int = 0) {
    fun isMetBy(firmware: FirmwareVersion): Boolean = when {
        firmware.major != major -> firmware.major > major
        firmware.minor != minor -> firmware.minor > minor
        else -> firmware.patch >= patch
    }

    override fun toString(): String = if (patch == 0) "$major.$minor" else "$major.$minor.$patch"
}

/**
 * Fork (stoandl): PebbleOS v4.48.0, the first tag to whitelist the keys of 6f2f323b2, e8f13512e and 074ec30bb
 * (touch, theme, speaker, dark mode, grouping, status bar, insights style and summary time, hourly and
 * disconnect vibes). v4.47.1 to v4.47.3 lack them. `legacyAppRenderMode` is whitelisted only on a build with
 * CONFIG_APP_SCALING.
 */
private val FW_4_48 = WatchPrefMinFirmware(4, 48)

public sealed interface WatchPref<T> {
    public val id: String
    public val displayName: String
    public val type: WatchPrefType
    public val defaultValue: T
    public fun decodeValue(value: String): T
    public fun encodeValue(value: T): String
    public fun castParent(parent: WatchPreference<*>): WatchPreference<T> = parent as WatchPreference<T>
    public val isDebugSetting: Boolean

    public companion object {
        public fun enumeratePrefs(): List<WatchPref<*>> = BoolWatchPref.entries
            .plus(QuicklaunchWatchPref.entries)
            .plus(EnumWatchPref.entries)
            .plus(ColorWatchPref.entries)
            .plus(RgbColorWatchPref.entries)
            .plus(NumberWatchPref.entries)
            .plus(ScheduleWatchPref.entries)
            .plus(QuietTimeSlotWatchPref.entries) // stoandl

        public fun from(id: String): WatchPref<*>? = enumeratePrefs().find { it.id == id }
    }
}

/**
 * Fork (stoandl): the oldest PebbleOS whose settings_blob_db whitelist accepts this pref; null = any.
 * Set for every key added to the whitelist after v4.10.0 (`git show <tag>:…/settings_blob_db.c`);
 * keys whitelisted during the v4.9.x builds (by v4.9.184) carry none. Below it [WatchPrefItem.value]
 * sends nothing, so the record waits (dirty) for a firmware update instead of being re-sent and
 * refused on every connect. An extension, not a [WatchPref] member: an interface member can't be
 * internal, and the fork adds no public API.
 */
internal val WatchPref<*>.minFirmware: WatchPrefMinFirmware?
    get() = when (this) {
        is BoolWatchPref -> minFirmware
        is ScheduleWatchPref -> minFirmware
        is EnumWatchPref -> minFirmware
        is NumberWatchPref -> minFirmware
        is RgbColorWatchPref -> minFirmware
        is ColorWatchPref -> minFirmware
        is QuicklaunchWatchPref -> null
        is QuietTimeSlotWatchPref -> minFirmware
    }

/**
 * Fork (stoandl): the oldest PebbleOS that no longer takes this pref from a phone; null = every release with
 * the key does. From 4.42 the weekday and weekend Quiet Time keys only mirror schedule slots 0 and 1
 * (`prv_mirror_legacy_schedule`): a write that doesn't match its slot is reverted, so [WatchPrefItem.value]
 * sends none to such a watch ([QuietTimeSlotWatchPref] instead). The watch's own writes of them are still
 * stored.
 */
internal val WatchPref<*>.retiredFrom: WatchPrefMinFirmware?
    get() = QUIET_TIME_SLOTS_FIRMWARE.takeIf { this in QuietTimeSlotWatchPref.retiredLegacy }

/**
 * Fork (stoandl): the boards whose firmware reads this pref; null = every board. The one table of keys a
 * board's firmware build leaves out of its settings whitelist (or ignores): Legacy App Display only with
 * CONFIG_APP_SCALING (Pebble Time 2 and Round 2, `pebble/Kconfig`), Dynamic Backlight only with
 * CONFIG_DYNAMIC_BACKLIGHT (not on the Pebble 2 Duo's asterix board), the touch keys only on a PLATFORM_TOUCH
 * board (`Kconfig.emery`, `Kconfig.gabbro`), the accent colour not on a black-and-white display (PBL_BW
 * ignores it, `prefs.c`), the Timeline Quick View fit for unsupported faces only on the Pebble Time 2
 * (TIMELINE_PEEK_WATCHFACE_FIT_SUPPORTED: CONFIG_APP_SCALING and CONFIG_PLATFORM_EMERY, `shell/prefs.h`). [WatchPrefItem.value] sends none of them to another board: a whitelisted key there
 * does nothing, one left out of the whitelist is refused ("Rejecting non-whitelisted setting") and stays dirty.
 * Withholding a key that does nothing is harmless, so a board is left out wherever its firmware has no use for it.
 */
internal val WatchPref<*>.boards: Set<WatchType>?
    get() = when (this) {
        EnumWatchPref.LegacyAppDisplay,
        BoolWatchPref.TouchEnabled,
        BoolWatchPref.TouchNavigationMenu,
        EnumWatchPref.BacklightTouch,
        BoolWatchPref.QuietTimeTouchBacklight,
        -> TOUCH_BOARDS
        EnumWatchPref.DynamicBacklightMode -> DYNAMIC_BACKLIGHT_BOARDS
        EnumWatchPref.TimelineQuickViewUnsupportedFaces -> setOf(WatchType.EMERY)
        ColorWatchPref.ThemeHighlightColor -> COLOR_BOARDS
        else -> null
    }

/** Fork (stoandl): the Pebble Time 2 and the Pebble Round 2, the boards with a touch screen and app scaling. */
private val TOUCH_BOARDS = setOf(WatchType.EMERY, WatchType.GABBRO)

/** Fork (stoandl): every board but the Pebble 2 Duo's, which has no ambient-light dynamic backlight. */
private val DYNAMIC_BACKLIGHT_BOARDS = WatchType.entries.toSet() - WatchType.FLINT

/** Fork (stoandl): the boards with a colour display. */
private val COLOR_BOARDS = WatchType.entries.toSet() - setOf(WatchType.APLITE, WatchType.DIORITE, WatchType.FLINT)

/** Fork (stoandl): whether a [platform] watch's firmware reads this pref ([boards]). */
internal fun WatchPref<*>.isReadOn(platform: WatchType): Boolean = boards.let { it == null || platform in it }

/** Fork (stoandl): whether [firmware] still takes this pref from a phone ([retiredFrom]). */
internal fun WatchPref<*>.isTakenBy(firmware: FirmwareVersion): Boolean =
    retiredFrom.let { it == null || !it.isMetBy(firmware) }

/**
 * Fork (stoandl): the capability of the firmware that took this pref's key over for something else; null =
 * none. A watch that reports it is neither sent the pref ([WatchPrefItem.value]) nor read from
 * ([asWatchPrefItem]): there the key means something else (`language` holds the active pack's slot, set
 * through LanguagePackInstaller, the same capability LanguagePackInstaller.init reads).
 */
internal val WatchPref<*>.retiredBy: ProtocolCapsFlag?
    get() = (this as? EnumWatchPref)?.retiredBy

/** Fork (stoandl): whether a watch with [capabilities] still reads this pref's key as this pref. */
internal fun WatchPref<*>.isReadBy(capabilities: Set<ProtocolCapsFlag>): Boolean =
    retiredBy.let { it == null || it !in capabilities }

public enum class BoolWatchPref(
    override val id: String,
    override val displayName: String,
    override val defaultValue: Boolean,
    override val isDebugSetting: Boolean = false,
    internal val minFirmware: WatchPrefMinFirmware? = null,
) : WatchPref<Boolean> {
    TimezoneSourceIsManual("timezoneSource", "Timezone configured manually", false),
    Clock24h("clock24h", "24h clock", false),
    StandbyMode("stationaryMode", "Standby Mode", true),
    LeftHandedMode("displayOrientationLeftHanded", "Left-handed Mode", false),
    Backlight("lightEnabled", "Backlight", true),
    AmbientLightSensor("lightAmbientSensorEnabled", "Ambient Light Sensor", true),
    BacklightMotion("lightMotion", "Backlight Motion", true),
    BacklightColorDayNightEnabled("lightColorDayNightEnabled", "Change Backlight Color at Night", false, minFirmware = WatchPrefMinFirmware(4, 42)),
    TimelineQuickViewEnabled("timelineQuickViewEnabled", "Timeline Quick View", true),
    QuietTimeManuallyEnabled("dndManuallyEnabled", "Quiet Time - Manual", false),
    CalendarAwareQuietTime("dndSmartEnabled", "Quiet Time - Calendar Aware", false),
    QuietTimeWeekdayScheduleEnabled("dndWeekdayScheduleEnabled", "Quiet Time - Weekday Schedule", false),
    QuietTimeWeekendScheduleEnabled("dndWeekendScheduleEnabled", "Quiet Time - Weekend Schedule", false),
    AlternativeNotificationStyle("notifDesignStyle", "Alternative notification banner Style (B/W watches)", false),
    NotificationVibeDelay("notifVibeDelay", "Delay Notification Vibration", true),
    NotificationBacklight("notifBacklight", "Notifications - Backlight", true),
    RespectPhoneSilence("notifRespectPhoneSilence", "Respect Phone Do Not Disturb", false, minFirmware = WatchPrefMinFirmware(4, 44)),
    NotificationDismissalSync("notifDismissalSync", "Sync Notification Dismissals", false, minFirmware = WatchPrefMinFirmware(4, 46)),
    MenuScrollWrapAround("menuScrollWrapAround", "Menu Scrolling - Wrap Around", false),
    QuietTimeMotionBacklight("dndMotionBacklight", "Quiet Time - Motion Backlight", true),
    QuietTimeTouchBacklight("dndTouchBacklight", "Quiet Time - Touch Backlight", true),
    QuietTimeNotificationBacklight("dndNotificationBacklight", "Quiet Time - Notification Backlight", true, minFirmware = WatchPrefMinFirmware(4, 41)),
    QuietTimeAutoDismiss("dndAutoDismiss", "Quiet Time - Auto Dismiss", false, minFirmware = WatchPrefMinFirmware(4, 37)),
    MusicShowVolumeControls("musicShowVolumeControls", "Show Volume Controls", true),
    MusicShowProgressBar("musicShowProgressBar", "Show Progress Bar", true),
    MusicShowAlbumArt("musicShowAlbumArt", "Show Album Art", false, minFirmware = WatchPrefMinFirmware(4, 34)),
    TouchEnabled("touchEnabled", "Touch", true, minFirmware = FW_4_48),
    TouchNavigationMenu("touchNavMenuEnabled", "Touch Navigation", true, minFirmware = FW_4_48),
    SpeakerMuted("speakerMuted", "Mute Speaker", false, minFirmware = FW_4_48),
    QuietTimeMuteSpeaker("dndMuteSpeaker", "Quiet Time - Mute Speaker", false, minFirmware = FW_4_48),
    ;

    override val type: WatchPrefType = WatchPrefType.TypeBoolean
    override fun decodeValue(value: String): Boolean = value == "1"
    override fun encodeValue(value: Boolean): String = if (value) "1" else "0"
}

public enum class QuicklaunchWatchPref(
    override val id: String,
    override val displayName: String,
    override val defaultValue: QuickLaunchSetting,
    override val isDebugSetting: Boolean = false,
) : WatchPref<QuickLaunchSetting> {
    QlUp("qlUp", "Quick Launch: Hold Up", QuickLaunchSetting(false, null)),
    QlDown("qlDown", "Quick Launch: Hold Down", QuickLaunchSetting(false, null)),
    QlSelect("qlSelect", "Quick Launch: Hold Select", QuickLaunchSetting(false, null)),
    QlBack("qlBack", "Quick Launch: Hold Back", QuickLaunchSetting(true, QUIET_TIME_TOGGLE_UUID)),
    QlComboBackUp("qlComboBackUp", "Quick Launch: Hold Combo Back+Up", QuickLaunchSetting(false, null)),
    QlComboUpDown("qlComboUpDown", "Quick Launch: Hold Combo Up+Down", QuickLaunchSetting(false, null)),
    QlSingleClickUp(
        "qlSingleClickUp",
        "Quick Launch: Tap Up",
        QuickLaunchSetting(true, HEALTH_APP_UUID)
    ),
    QlSingleClickDown(
        "qlSingleClickDown",
        "Quick Launch: Tap Down",
        QuickLaunchSetting(true, TIMELINE_FUTURE_UUID)
    ),
    ;

    override val type: WatchPrefType = WatchPrefType.TypeQuickLaunch
    override fun decodeValue(value: String): QuickLaunchSetting = try {
        QuickLaunchSetting.fromJson(value)
    } catch (e: Exception) {
        defaultValue
    }
    override fun encodeValue(value: QuickLaunchSetting): String = value.toJson()
}

public enum class ScheduleWatchPref(
    override val id: String,
    override val displayName: String,
    override val defaultValue: QuietTimeSchedule,
    override val isDebugSetting: Boolean = false,
    internal val minFirmware: WatchPrefMinFirmware? = null,
) : WatchPref<QuietTimeSchedule> {
    QuietTimeWeekdaySchedule(
        "dndWeekdaySchedule",
        "Quiet Time - Weekday Hours",
        QuietTimeSchedule(0, 0, 6, 0),
    ),
    QuietTimeWeekendSchedule(
        "dndWeekendSchedule",
        "Quiet Time - Weekend Hours",
        QuietTimeSchedule(0, 0, 6, 0),
    ),
    DarkModeSchedule(
        "darkModeSchedule",
        "Dark Mode - Schedule",
        QuietTimeSchedule(19, 0, 7, 0),
        minFirmware = FW_4_48,
    ),
    ;

    override val type: WatchPrefType = WatchPrefType.TypeSchedule
    override fun decodeValue(value: String): QuietTimeSchedule =
        QuietTimeSchedule.parse(value) ?: defaultValue

    override fun encodeValue(value: QuietTimeSchedule): String = value.encode()
}

/**
 * Fork (stoandl): the five Quiet Time schedules of PebbleOS 4.42 ([QuietTimeSlot]; settings_blob_db
 * whitelists them from v4.42.0). Upstream has none of them. On such a watch they replace the weekday and
 * weekend keys ([retiredLegacy], [retiredFrom]); the watch writes slots 0 and 1 when it migrates those.
 */
internal enum class QuietTimeSlotWatchPref(
    override val id: String,
    override val displayName: String,
) : WatchPref<QuietTimeSlot> {
    QuietTimeSlot0("qtSchedule0", "Quiet Time - Schedule 1"),
    QuietTimeSlot1("qtSchedule1", "Quiet Time - Schedule 2"),
    QuietTimeSlot2("qtSchedule2", "Quiet Time - Schedule 3"),
    QuietTimeSlot3("qtSchedule3", "Quiet Time - Schedule 4"),
    QuietTimeSlot4("qtSchedule4", "Quiet Time - Schedule 5"),
    ;

    internal val minFirmware: WatchPrefMinFirmware get() = QUIET_TIME_SLOTS_FIRMWARE
    override val defaultValue: QuietTimeSlot get() = QuietTimeSlot.UNUSED
    override val isDebugSetting: Boolean get() = false
    override val type: WatchPrefType get() = WatchPrefType.TypeQuietTimeSlot
    override fun decodeValue(value: String): QuietTimeSlot = try {
        QuietTimeSlot.fromJson(value)
    } catch (e: Exception) {
        defaultValue
    }
    override fun encodeValue(value: QuietTimeSlot): String = value.toJson()

    internal companion object {
        /** The weekday and weekend keys the slots replaced. */
        val retiredLegacy: Set<WatchPref<*>> = setOf(
            BoolWatchPref.QuietTimeWeekdayScheduleEnabled, BoolWatchPref.QuietTimeWeekendScheduleEnabled,
            ScheduleWatchPref.QuietTimeWeekdaySchedule, ScheduleWatchPref.QuietTimeWeekendSchedule,
        )
    }
}

/** Fork (stoandl): the first PebbleOS with Quiet Time schedule slots (3e961b2da). */
private val QUIET_TIME_SLOTS_FIRMWARE = WatchPrefMinFirmware(4, 42)

public sealed interface WatchPrefEnum {
    public val code: UByte
    public val displayName: String
}

/**
 * Fork (stoandl): a code the watch holds that is none of the pref's options, e.g. a vibe score newer than
 * this libpebble3. Kept verbatim, so it shows as what it is and is written back unchanged, instead of
 * reading (and on the next write becoming) the default. In no options list.
 */
internal data class UnknownWatchPrefEnum(override val code: UByte) : WatchPrefEnum {
    override val displayName: String get() = "Unknown ($code)"
}

/** Matches NumPreferredContentSizes / NotificationContentSizeSystem in PebbleOS. */
internal const val CONTENT_SIZE_FOLLOW_SYSTEM_CODE: UByte = 4u

// Apply offset for obelix/etc so we can keep the same base enum in the app.
internal fun UByte.applyOffsetForSendToWatch(prefId: String, watchType: WatchType): UByte = when (prefId) {
    EnumWatchPref.SystemTextSize.id -> contentSizeToWatch(watchType)
    EnumWatchPref.NotificationTextSize.id ->
        if (this == NotificationContentSize.SameAsSystem.code) this else contentSizeToWatch(watchType)
    else -> this
}

internal fun UByte.applyOffsetForReceiveFromWatch(prefId: String, watchType: WatchType): UByte = when (prefId) {
    EnumWatchPref.SystemTextSize.id -> contentSizeFromWatch(watchType)
    EnumWatchPref.NotificationTextSize.id ->
        if (this == NotificationContentSize.SameAsSystem.code) this else contentSizeFromWatch(watchType)
    else -> this
}

private fun UByte.contentSizeToWatch(watchType: WatchType): UByte =
    (this + watchType.textSizeOffset()).toUByte()

private fun UByte.contentSizeFromWatch(watchType: WatchType): UByte =
    (this - watchType.textSizeOffset()).toUByte().let {
        // Clamp so we don't write an invalid enum value, e.g. for a new watch type
        if (it > ContentSize.Larger.code) ContentSize.Larger.code
        else if (it < ContentSize.Smaller.code) ContentSize.Smaller.code
        else it
    }

// These watch types use a different set of enum values (e.g. 1,2,3 instead of 0,1,2). So that we
// can use the same enum and map to all watch models, we offset them when writing to/from the watch.
internal fun WatchType.textSizeOffset(): UByte = when (this) {
    WatchType.EMERY -> 1u
    WatchType.GABBRO -> 1u
    else -> 0u
}

internal enum class ContentSize(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    // Note: obelix (and in future other platforms) offset this enum. See textSizeOffset()
    Smaller(0u, "Smaller"),
    Default(1u, "Default"),
    Larger(2u, "Larger"),
}

// Same sizes as ContentSize (and offset the same way), plus SameAsSystem, the firmware's
// NotificationContentSizeSystem sentinel (NumPreferredContentSizes) meaning "follow the system
// Text Size". The sentinel is platform-independent so it is NOT offset. See textSizeOffset().
internal enum class NotificationContentSize(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Smaller(0u, "Smaller"),
    Default(1u, "Default"),
    Larger(2u, "Larger"),
    SameAsSystem(CONTENT_SIZE_FOLLOW_SYSTEM_CODE, "Same as System"),
}

public enum class AlertMask(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    AllOff(0u, "All Off"),
    PhoneCalls(2u, "Phone Calls"),
    Other(4u, "Other"),
    AllOnLegacy(7u, "All On (Legacy)"),
    AllOn(15u, "All On"),
}

public enum class QuietTimeShowNotificationsMode(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Hide(0u, "Hide"),
    Show(1u, "Show"),
}

internal enum class LegacyVibeIntensityValue(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Low(0u, "Low"),
    Medium(1u, "Medium"),
    High(2u, "High"),
}

internal enum class VibeScore(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Disabled(1u, "Disabled"),
    StandardShortPulseLow(2u, "Standard - Low"),
    StandardLongPulseLow(3u, "Standard - Low"),
    StandardShortPulseHigh(4u, "Standard - High"),
    StandardLongPulseHigh(5u, "Standard - High"),
    Pulse(8u, "Pulse"),
    NudgeNudge(9u, "Nudge Nudge"),
    Jackhammer(10u, "Jackhammer"),
    Reveille(11u, "Reveille"),
    Mario(12u, "Mario"),
    AlarmsLPM(13u, "ALARMS LPM"),
    Gentle(14u, "Gentle"),
    DoublePulseMedium(15u, "Double Pulse Medium"),
    PebbleMorse(16u, "Pebble Morse"),
    Heartbeat(17u, "Heartbeat"),
    DoubleTap(18u, "Double Tap"),
    Wave(19u, "Wave"),
    Imperial(20u, "Imperial"),
}

private val HOURLY_DISCONNECT_VIBE_SCORES = listOf(
    VibeScore.Disabled,
    VibeScore.StandardShortPulseLow,
    VibeScore.StandardShortPulseHigh,
    VibeScore.Pulse,
    VibeScore.NudgeNudge,
    VibeScore.Jackhammer,
    VibeScore.Mario,
    VibeScore.DoublePulseMedium,
    VibeScore.PebbleMorse,
    VibeScore.Heartbeat,
    VibeScore.DoubleTap,
    VibeScore.Wave,
    VibeScore.Imperial,
)

internal enum class MenuScrollVibeBehaviour(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    NoVibe(0u, "No Vibe"),
    VibeOnWrapAround(1u, "Vibe On Wrap Around"),
    VibeOnLocked(2u, "Vibe On Locked"),
}

/** Wind is labelled separately from distance so the UK (metric, but mph wind) is expressible. */
public enum class WindUnits(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    FromDistance(0u, "Automatic"),
    KmH(1u, "km/h"),
    Mph(2u, "mph"),
    MetersPerSecond(3u, "m/s"),
    Knots(4u, "knots"),
    ;

    public fun resolved(imperialUnits: Boolean): WindUnits = when {
        this != FromDistance -> this
        imperialUnits -> Mph
        else -> KmH
    }
}

/** Temperature is labelled separately from distance so the UK (Celsius, but miles) is expressible. */
public enum class TemperatureUnits(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    FromDistance(0u, "Automatic"),
    Celsius(1u, "°C"),
    Fahrenheit(2u, "°F"),
    ;

    public fun isFahrenheit(imperialUnits: Boolean): Boolean =
        this == Fahrenheit || (this == FromDistance && imperialUnits)
}

internal enum class MotionSensitivityLevel(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    VeryLow(10u, "Very Low"),
    Low(25u, "Low"),
    MediumLow(40u, "Medium-Low"),
    Medium(55u, "Medium"),
    MediumHigh(70u, "Medium-High"),
    High(85u, "High"),
    VeryHigh(100u, "Very High"),
}

// Codes are the percent intensity values the firmware UI exposes; see
// pebble-firmware:pebble/apps/system/settings/display.c (s_intensity_values/s_intensity_labels).
internal enum class BacklightIntensityLevel(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Low(10u, "Low"),
    Medium(25u, "Medium"),
    High(50u, "High"),
    Blinding(100u, "Blinding"),
}

// Matches BacklightTouchWake in pebble-firmware:pebble/shell/prefs.h.
internal enum class BacklightTouchWakeMode(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    DoubleTap(0u, "Double Tap"),
    Tap(1u, "Tap"),
    Off(2u, "Off"),
}

// Matches DarkMode in pebble-firmware:pebble/shell/prefs.h.
public enum class DarkModeSetting(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Off(0u, "Off"),
    On(1u, "On"),
    Scheduled(2u, "Schedule"),
}

// Matches LegacyAppRenderMode in pebble-firmware:pebble/shell/prefs.h.
internal enum class LegacyAppRenderMode(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Centered(0u, "Centered"),
    ScaledNearest(1u, "Scaled (Nearest)"),
    ScaledBilinear(2u, "Scaled (Bilinear)"),
}

// Matches NotificationGroupingRange in pebble-firmware:pebble/include/pebble/services/notifications/alerts_preferences_private.h.
internal enum class NotificationGroupingRange(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Never(0u, "Never"),
    OneDay(1u, "1 Day"),
    OneWeek(2u, "1 Week"),
    All(3u, "All"),
}

// Matches NotificationStatusBarStyle in pebble-firmware:pebble/include/pebble/services/notifications/alerts_preferences_private.h.
internal enum class NotificationStatusBarStyle(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Default(0u, "Default"),
    Bold(1u, "Bold"),
    BigBold(2u, "Big & Bold"),
    BiggerBolder(3u, "Bigger & Bolder"), // stoandl: PebbleOS d95fe457a (v4.48.0)
    Huge(4u, "Huge"), // stoandl: PebbleOS d95fe457a (v4.48.0)
}

// Matches BacklightDynamicMode in pebble-firmware:pebble/shell/prefs.h. Off disables dynamic
// scaling; the other modes select how bright the environment must get before the backlight
// ramps to max intensity (Bright ramps up earliest, Dim latest).
internal enum class BacklightDynamicMode(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Off(0u, "Off"),
    Bright(1u, "Bright"),
    Standard(2u, "Standard"),
    Dim(3u, "Dim"),
}

// Matches BacklightPreset in pebble-firmware:pebble/shell/prefs.h. Each preset bundles the
// ambient sensor, dynamic mode, intensity and timeout settings; Advanced leaves them to be set
// individually.
public enum class BacklightPresetMode(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    MaxBrightness(0u, "Max Brightness"),
    Standard(1u, "Standard"),
    BatterySaver(2u, "Battery Saver"),
    Advanced(3u, "Advanced"),
}

// How the Timeline Quick View peek is drawn on watchfaces that don't support it. Codes match
// TimelinePeekUnsupportedFaceMode in pebble-firmware:pebble/shell/prefs.h. Only watch models with
// TIMELINE_PEEK_WATCHFACE_FIT_SUPPORTED honour this; others discard the synced value.
internal enum class TimelinePeekFaceMode(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Overlay(0u, "Overlay"),
    ShiftUp(2u, "Shift Up"),
    SquishUp(1u, "Squish Up"),
}

// stoandl: upstream b117d9a4 dropped this pref with multi-pack firmware; one-pack firmware (4.28 until
// SupportsMultipleLanguagePacks) still reads it, and nothing else switches such a watch back to English.
// Codes MUST match the ShellLanguage enum in pebble-firmware:pebble/shell/prefs.h. "Custom" (0) means
// the watch uses whatever language pack was uploaded via PutBytes (see LanguagePackInstaller).
internal enum class WatchLanguage(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Custom(0u, "Custom (Language Pack)"),
    English(1u, "English"),
}

internal enum class ActivityInsightsStyle(override val code: UByte, override val displayName: String) : WatchPrefEnum {
    Standard(0u, "Standard"),
    Playful(1u, "Playful"),
}

public enum class EnumWatchPref(
    override val id: String,
    override val displayName: String,
    override val defaultValue: WatchPrefEnum,
    public val options: List<WatchPrefEnum>,
    override val isDebugSetting: Boolean = false,
    internal val minFirmware: WatchPrefMinFirmware? = null,
    internal val retiredBy: ProtocolCapsFlag? = null, // stoandl: see WatchPref.retiredBy
) : WatchPref<WatchPrefEnum> {
    SystemTextSize(
        "systemTextSize",
        "Text Size",
        ContentSize.Default,
        ContentSize.entries,
        minFirmware = WatchPrefMinFirmware(4, 39),
    ),
    NotificationTextSize(
        "notifTextSize",
        "Notification Text Size",
        NotificationContentSize.Default,
        NotificationContentSize.entries,
        minFirmware = WatchPrefMinFirmware(4, 39),
    ),
    NotificationFilter(
        "mask",
        "Notification Filter",
        AlertMask.AllOn,
        listOf(AlertMask.AllOn, AlertMask.PhoneCalls, AlertMask.AllOff)
    ),
    QuietTimeInterruptions(
        "dndInterruptionsMask",
        "Quiet Time Interruptions",
        AlertMask.AllOff,
        listOf(AlertMask.AllOff, AlertMask.PhoneCalls)
    ),
    QuietTimeShowNotifications(
        "dndShowNotifications",
        "Quiet Time - Show Notifications",
        QuietTimeShowNotificationsMode.Show,
        QuietTimeShowNotificationsMode.entries
    ),
    LegacyVibeIntensity(
        "vibeIntensity",
        "System Vibration Intensity",
        LegacyVibeIntensityValue.High,
        LegacyVibeIntensityValue.entries
    ),
    VibeScoreNotifications(
        "vibeScoreNotifications",
        "Vibration - Notifications",
        VibeScore.NudgeNudge,
        listOf(
            VibeScore.Disabled,
            VibeScore.StandardShortPulseLow,
            VibeScore.StandardShortPulseHigh,
            VibeScore.Pulse,
            VibeScore.NudgeNudge,
            VibeScore.Jackhammer,
            VibeScore.Mario,
            VibeScore.DoublePulseMedium,
            VibeScore.PebbleMorse,
            VibeScore.Heartbeat,
            VibeScore.DoubleTap,
            VibeScore.Wave,
            VibeScore.Imperial,
        ),
    ),
    VibeScoreCalls(
        "vibeScoreIncomingCalls",
        "Vibration - Incoming Calls",
        VibeScore.Pulse,
        listOf(
            VibeScore.Disabled,
            VibeScore.StandardLongPulseLow,
            VibeScore.StandardLongPulseHigh,
            VibeScore.Pulse,
            VibeScore.NudgeNudge,
            VibeScore.Jackhammer,
            VibeScore.Mario,
            VibeScore.DoublePulseMedium,
            VibeScore.PebbleMorse,
            VibeScore.Heartbeat,
            VibeScore.DoubleTap,
            VibeScore.Wave,
            VibeScore.Imperial,
        ),
    ),
    VibeScoreAlarms(
        "vibeScoreAlarms", "Vibration - Alarms", VibeScore.Reveille,
        listOf(
            VibeScore.StandardLongPulseLow,
            VibeScore.StandardLongPulseHigh,
            VibeScore.Pulse,
            VibeScore.NudgeNudge,
            VibeScore.Jackhammer,
            VibeScore.Reveille,
            VibeScore.Mario,
            VibeScore.Gentle,
            VibeScore.DoublePulseMedium,
            VibeScore.PebbleMorse,
            VibeScore.Heartbeat,
            VibeScore.DoubleTap,
            VibeScore.Wave,
            VibeScore.Imperial,
        ),
    ),
    VibeScoreHourly(
        "vibeScoreHourly", "Vibration - Hourly Notice", VibeScore.Disabled, HOURLY_DISCONNECT_VIBE_SCORES,
        minFirmware = FW_4_48,
    ),
    VibeScoreOnDisconnect(
        "vibeScoreOnDisconnect", "Vibration - On Disconnect", VibeScore.Disabled, HOURLY_DISCONNECT_VIBE_SCORES,
        minFirmware = FW_4_48,
    ),
    MenuScrollVibe(
        "menuScrollVibeBehavior", "Menu Scrolling - Vibration", MenuScrollVibeBehaviour.NoVibe,
        MenuScrollVibeBehaviour.entries
    ),
    MotionSensitivity(
        id = "motionSensitivity",
        displayName = "Motion Sensitivity",
        defaultValue = MotionSensitivityLevel.Medium,
        options = MotionSensitivityLevel.entries,
        isDebugSetting = true,
    ),
    BacklightPreset(
        id = "lightPreset",
        displayName = "Backlight Preset",
        defaultValue = BacklightPresetMode.Standard,
        options = BacklightPresetMode.entries,
        minFirmware = WatchPrefMinFirmware(4, 22),
    ),
    BacklightIntensity(
        id = "lightIntensity",
        displayName = "Backlight Intensity",
        defaultValue = BacklightIntensityLevel.Medium,
        options = BacklightIntensityLevel.entries,
    ),
    DynamicBacklightMode(
        id = "lightDynamicMode",
        displayName = "Dynamic Backlight",
        defaultValue = BacklightDynamicMode.Standard,
        options = BacklightDynamicMode.entries,
        minFirmware = WatchPrefMinFirmware(4, 22),
    ),
    BacklightTouch(
        id = "lightTouch",
        displayName = "Backlight on Tap",
        defaultValue = BacklightTouchWakeMode.DoubleTap,
        options = BacklightTouchWakeMode.entries,
    ),
    WindSpeed(
        id = "unitsWind",
        displayName = "Wind Speed",
        defaultValue = WindUnits.FromDistance,
        options = WindUnits.entries,
        minFirmware = WatchPrefMinFirmware(4, 37),
    ),
    Temperature(
        id = "unitsTemperature",
        displayName = "Temperature",
        defaultValue = TemperatureUnits.FromDistance,
        options = TemperatureUnits.entries,
        minFirmware = WatchPrefMinFirmware(4, 45),
    ),
    TimelineQuickViewUnsupportedFaces(
        id = "timelineQuickViewWatchfaceFit",
        displayName = "Timeline Quick View - Unsupported Faces",
        defaultValue = TimelinePeekFaceMode.Overlay,
        options = TimelinePeekFaceMode.entries,
    ),
    DarkMode(
        id = "darkMode",
        displayName = "Dark Mode",
        defaultValue = DarkModeSetting.Off,
        options = DarkModeSetting.entries,
        minFirmware = FW_4_48,
    ),
    LegacyAppDisplay(
        id = "legacyAppRenderMode",
        displayName = "Legacy App Display",
        defaultValue = LegacyAppRenderMode.ScaledNearest,
        options = LegacyAppRenderMode.entries,
        minFirmware = FW_4_48,
    ),
    NotificationGrouping(
        id = "notifGroupingRange",
        displayName = "Group by Sender",
        defaultValue = NotificationGroupingRange.Never,
        options = NotificationGroupingRange.entries,
        minFirmware = FW_4_48,
    ),
    NotificationStatusBar(
        id = "notifStatusBarStyle",
        displayName = "Notification Status Bar",
        defaultValue = NotificationStatusBarStyle.Default,
        options = NotificationStatusBarStyle.entries,
        minFirmware = FW_4_48,
    ),
    InsightsStyle(
        id = "activityInsightsStyle",
        displayName = "Insights Style",
        defaultValue = ActivityInsightsStyle.Standard,
        options = ActivityInsightsStyle.entries,
        minFirmware = FW_4_48,
    ),
    // stoandl: see WatchLanguage.
    Language(
        id = "language",
        displayName = "Language",
        defaultValue = WatchLanguage.Custom,
        options = WatchLanguage.entries,
        minFirmware = WatchPrefMinFirmware(4, 28),
        retiredBy = ProtocolCapsFlag.SupportsMultipleLanguagePacks,
    ),
    ;

    override val type: WatchPrefType = WatchPrefType.TypeUInt8
    override fun decodeValue(value: String): WatchPrefEnum {
        val code = value.toUByteOrNull() ?: return defaultValue
        return options.firstOrNull { it.code == code } ?: UnknownWatchPrefEnum(code) // stoandl: was defaultValue
    }

    override fun encodeValue(value: WatchPrefEnum): String = value.code.toString()
}

public enum class NumberWatchPref(
    override val id: String,
    override val displayName: String,
    override val defaultValue: Long,
    override val type: WatchPrefType,
    public val min: Int,
    public val max: Int,
    public val unit: String,
    override val isDebugSetting: Boolean = false,
    internal val minFirmware: WatchPrefMinFirmware? = null,
) : WatchPref<Long> {
    BacklightTimeoutMs(
        id = "lightTimeoutMs",
        displayName = "Backlight Timeout",
        defaultValue = 3000,
        type = WatchPrefType.TypeUInt32,
        min = 1,
        max = 10000,
        unit = "ms",
    ),
    AmbientLightThreshold(
        id = "lightAmbientThreshold",
        displayName = "Ambient Light Threshold",
        defaultValue = 800,
        type = WatchPrefType.TypeUInt32,
        min = 1,
        max = 4096,
        unit = "",
        isDebugSetting = true,
    ),
    TimelineQuickViewMinsBefore(
        id = "timelineQuickViewBeforeTimeMin",
        displayName = "Timeline Quick View - minutes before event",
        defaultValue = 10,
        type = WatchPrefType.TypeUInt16,
        min = 0,
        max = 30,
        unit = "minutes",
    ),
    NotificationTimeoutMs(
        id = "notifWindowTimeout",
        displayName = "Notification Timeout",
        defaultValue = 3.minutes.inWholeMilliseconds,
        type = WatchPrefType.TypeUInt32,
        min = 15.seconds.inWholeMilliseconds.toInt(),
        max = 10.minutes.inWholeMilliseconds.toInt(),
        unit = "ms",
    ),
    BacklightColorSunriseMinute(
        id = "lightColorSunriseMinute",
        displayName = "Sunrise Time",
        defaultValue = 6L * 60,
        type = WatchPrefType.TypeUInt16,
        min = 0,
        max = 1439,
        unit = "",
        minFirmware = WatchPrefMinFirmware(4, 42),
    ),
    BacklightColorSunsetMinute(
        id = "lightColorSunsetMinute",
        displayName = "Sunset Time",
        defaultValue = 18L * 60,
        type = WatchPrefType.TypeUInt16,
        min = 0,
        max = 1439,
        unit = "",
        minFirmware = WatchPrefMinFirmware(4, 42),
    ),
    ActivitySummaryMinute(
        id = "activitySummaryMinute",
        displayName = "Daily Activity Summary Time",
        defaultValue = 20L * 60 + 30,
        type = WatchPrefType.TypeUInt16,
        min = 0,
        max = 1439,
        unit = "",
        minFirmware = FW_4_48, // stoandl: on the settings whitelist from 4.48.0
    ),
    SpeakerVolume(
        id = "speakerVolume",
        displayName = "Speaker Volume",
        defaultValue = 100,
        type = WatchPrefType.TypeUInt8,
        min = 0,
        max = 100,
        unit = "%",
        minFirmware = FW_4_48,
    ),
    ;

    override fun decodeValue(value: String): Long = value.toLongOrNull() ?: defaultValue
    override fun encodeValue(value: Long): String = value.toString()
}

public data class RgbColorPreset internal constructor(val rgb: UInt, val displayName: String)

// BACKLIGHT_COLOR_WARM_WHITE in PebbleOS include/pbl/drivers/backlight.h (v4.48; LED_WARM_WHITE in
// led_controller.h before) — also the firmware backlight default on color-backlight boards.
private val LED_WARM_WHITE_RGB: UInt = 0x00FFBFA2u

// Quick-pick presets shown above the RGB color picker. The wire value is a free-form 24-bit
// RGB UInt — the user can also dial in any custom color via the sliders or hex field.
private val BACKLIGHT_COLOR_PRESETS = listOf(
    RgbColorPreset(0x00FF0000u, "Red"),
    RgbColorPreset(0x00FF7F00u, "Orange"),
    RgbColorPreset(0x00FFFF00u, "Yellow"),
    RgbColorPreset(0x007FFF00u, "Lime"),
    RgbColorPreset(0x0000FF00u, "Green"),
    RgbColorPreset(0x0000FFFFu, "Cyan"),
    RgbColorPreset(0x000000FFu, "Blue"),
    RgbColorPreset(0x007F00FFu, "Purple"),
    RgbColorPreset(0x00FF00FFu, "Magenta"),
    RgbColorPreset(0x00FF66CCu, "Pink"),
    RgbColorPreset(LED_WARM_WHITE_RGB, "Warm White"),
    RgbColorPreset(0x00FFFFFFu, "Cool White"),
)

public enum class RgbColorWatchPref(
    override val id: String,
    override val displayName: String,
    override val defaultValue: UInt,
    public val presets: List<RgbColorPreset>,
    override val isDebugSetting: Boolean = false,
    internal val minFirmware: WatchPrefMinFirmware? = null,
) : WatchPref<UInt> {
    BacklightColor(
        id = "lightColor",
        displayName = "Backlight Color",
        defaultValue = LED_WARM_WHITE_RGB,
        presets = BACKLIGHT_COLOR_PRESETS,
    ),
    BacklightColorNight(
        id = "lightColorNight",
        displayName = "Night Backlight Color",
        defaultValue = LED_WARM_WHITE_RGB,
        presets = BACKLIGHT_COLOR_PRESETS,
        minFirmware = WatchPrefMinFirmware(4, 42),
    ),
    ;

    override val type: WatchPrefType = WatchPrefType.TypeUInt32
    override fun decodeValue(value: String): UInt = value.toUIntOrNull() ?: defaultValue
    override fun encodeValue(value: UInt): String = value.toString()
}

public enum class ColorWatchPref(
    override val id: String,
    override val displayName: String,
    override val defaultValue: TimelineColor,
    public val availableColors: List<TimelineColor>?,
    override val isDebugSetting: Boolean = false,
    internal val minFirmware: WatchPrefMinFirmware? = null,
) : WatchPref<TimelineColor> {
    // Choosing a color not in the seelction list crashes the watch - don't sync yet
//    SettingsMenuHighlightColor(
//        "settingsMenuHighlightColor",
//        "Settings Menu Highlight Color",
//        TimelineColor.CobaltBlue,
//        availableColors = listOf(
//            TimelineColor.DarkCandyAppleRed,
//            TimelineColor.WindsorTan,
//            TimelineColor.ArmyGreen,
//            TimelineColor.DarkGreen,
//            TimelineColor.MidnightGreen,
//            TimelineColor.CobaltBlue,
//            TimelineColor.DukeBlue,
//            TimelineColor.Indigo,
//            TimelineColor.Purple,
//            TimelineColor.JazzberryJam,
//        ),
//    ),
//    AppMenuHighlightColor(
//        "appsMenuHighlightColor",
//        "App Menu Highlight Color",
//        TimelineColor.VividCerulean,
//        availableColors = listOf(
//            TimelineColor.SunsetOrange,
//            TimelineColor.ChromeYellow,
//            TimelineColor.Yellow,
//            TimelineColor.Green,
//            TimelineColor.Cyan,
//            TimelineColor.VividCerulean,
//            TimelineColor.VeryLightBlue,
//            TimelineColor.LavenderIndigo,
//            TimelineColor.Magenta,
//            TimelineColor.BrilliantRose,
//        ),
//    ),
    ThemeHighlightColor(
        "themeHighlightColor",
        "Accent Color",
        TimelineColor.VividCerulean,
        availableColors = listOf(
            TimelineColor.SunsetOrange,
            TimelineColor.ChromeYellow,
            TimelineColor.Yellow,
            TimelineColor.Green,
            TimelineColor.Cyan,
            TimelineColor.VividCerulean,
            TimelineColor.BabyBlueEyes,
            TimelineColor.LavenderIndigo,
            TimelineColor.ShockingPink,
            TimelineColor.BrilliantRose,
        ),
        minFirmware = FW_4_48,
    ),
    ;

    override val type: WatchPrefType = WatchPrefType.TypeColor
    override fun decodeValue(value: String): TimelineColor = TimelineColor.findByName(value) ?: defaultValue
    override fun encodeValue(value: TimelineColor): String = value.identifier
}

/**
 * Not syncing right now:
- watchface (we already know what the default watchface is... or should)
- automaticTimezoneID (we set this every time we send a time message)
- qlSetupOpened
- timelineSettingsOpened
- unitsDistance (see HealthSettingsEntry)
- activityPreferences (see HealthSettingsEntry)
- activityHealthAppOpened
- activityWorkoutAppOpened
- alarmsAppOpened
- hrmPreferences (see HealthSettingsEntry)
- heartRatePreferences (see HealthSettingsEntry)
- spo2Preferences / bloodOxygenPreferences / bloodOxygenActivityPreferences (health toggles - belong with HealthSettingsEntry, not here)
- workerId (need UI to figure out which apps are eligible)
- langEnglish (legacy bool, superseded by the `language` enum)
- language on SupportsMultipleLanguagePacks firmware (holds a per-watch pack slot; set through
  LanguagePackInstaller instead). stoandl: synced only below it, see WatchLanguage.
- textStyle (legacy content size; firmware no longer reads it - superseded by systemTextSize/notifTextSize)
 */

private val logger = Logger.withTag("WatchPrefItem")

/**
 * Fork (stoandl): the pre-v4.39 text size key, superseded by systemTextSize and notifTextSize. A row an
 * older libpebble3 stored for it seeds notifTextSize until that has its own (RealWatchPrefs).
 */
internal const val LEGACY_TEXT_STYLE_PREF_ID: String = "textStyle"

internal fun DbWrite.asWatchPrefItem(params: ValueParams): WatchPrefItem? {
    try {
        val id = key.asByteArray().decodeToString().trimEnd('\u0000')
        if (id == LEGACY_TEXT_STYLE_PREF_ID) {
            logger.d { "Ignoring legacy textStyle blobdb record" }
            return null
        }
        val type = WatchPref.from(id)
        if (type == null) {
            logger.v { "Unknown watch pref type from blobdb: $id" } // stoandl: TRACE, as in value()
            return null
        }
        if (!type.isReadBy(params.capabilities)) { // stoandl
            logger.d { "Ignoring watch pref $id from blobdb: a watch with ${type.retiredBy} means something else by it" }
            return null
        }
        val strValue = try {
            when (type.type) {
                WatchPrefType.TypeString -> value.asByteArray().decodeToString().trimEnd('\u0000')
                WatchPrefType.TypeUuid -> Uuid.fromByteArray(value.asByteArray()).toString()
                WatchPrefType.TypeUInt8, WatchPrefType.TypeBoolean -> value[0].applyOffsetForReceiveFromWatch(id, params.platform)
                    .toString()

                WatchPrefType.TypeUInt16 -> SUShort(
                    StructMapper(),
                    endianness = Endian.Little
                ).apply {
                    fromBytes(
                        DataBuffer(value)
                    )
                }.get().toString()

                WatchPrefType.TypeUInt32 -> SUInt(
                    StructMapper(),
                    endianness = Endian.Little
                ).apply {
                    fromBytes(
                        DataBuffer(value)
                    )
                }.get().toString()

                WatchPrefType.TypeSchedule -> QuietTimeSchedule(
                    fromHour = value[0].toInt(),
                    fromMinute = value[1].toInt(),
                    toHour = value[2].toInt(),
                    toMinute = value[3].toInt(),
                ).encode()

                WatchPrefType.TypeQuickLaunch -> {
                    val struct = QLMappable().apply { fromBytes(DataBuffer(value)) }
                    val uuid = when (val u = struct.uuid.get()) {
                        NULL_UUID -> null
                        else -> u
                    }
                    val setting = QuickLaunchSetting(
                        enabled = struct.enabled.get(),
                        uuid = uuid,
                    )
                    setting.toJson()
                }

                WatchPrefType.TypeColor -> value.asByteArray()[0].toUByte().toPebbleColor()
                    .asTimelineColor().identifier

                WatchPrefType.TypeQuietTimeSlot -> QuietTimeSlot.fromBytes(value)?.toJson() // stoandl
                    ?: run {
                        logger.w { "Ignoring watch pref $id from blobdb: ${value.size} bytes, a Quiet Time schedule has ${QuietTimeSlot.SIZE}" }
                        return null
                    }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(e) { "Error decoding watch pref record $id" }
            return null
        }
        return WatchPrefItem(
            id = id,
            value = strValue,
            timestamp = Instant.fromEpochSeconds(timestamp.toLong()).asMillisecond(),
        )
    } catch (e: Exception) {
        logger.d("decoding watch pref record ${e.message}", e)
        return null
    }
}

private fun SFixedList<Attribute>.get(attribute: TimelineAttribute): UByteArray? =
    list.find { it.attributeId.get() == attribute.id }?.content?.get()

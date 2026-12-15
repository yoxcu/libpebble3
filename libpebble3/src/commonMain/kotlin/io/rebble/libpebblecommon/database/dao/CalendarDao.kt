package io.rebble.libpebblecommon.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import io.rebble.libpebblecommon.database.entity.CalendarEntity
import kotlinx.coroutines.flow.Flow

@Dao
internal interface CalendarDao {
//    @Insert(onConflict = OnConflictStrategy.REPLACE)
//    suspend fun insertOrReplaceCalendars(calendars: List<CalendarEntity>)
//
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrReplace(calendar: CalendarEntity)
//
    @Query("SELECT * FROM CalendarEntity")
    suspend fun getAll(): List<CalendarEntity>
//
//    @Query("DELETE FROM CalendarEntity")
//    suspend fun deleteAll()
//
    @Update
    suspend fun update(calendar: CalendarEntity)
//
    @Delete
    suspend fun delete(calendar: CalendarEntity)

    @Query("UPDATE CalendarEntity SET enabled = :enabled WHERE id = :calendarId")
    suspend fun setEnabled(calendarId: Int, enabled: Boolean)

    @Query("UPDATE CalendarEntity SET iconCode = :iconCode WHERE id = :calendarId")
    suspend fun setIconCode(calendarId: Int, iconCode: String?)

    // stoandl: the sync's update of a calendar it still finds, setting only what the system calendar
    // supplies. A whole-row @Update wrote back the enabled flag and icon read before getCalendars(), which
    // can take seconds (CalDAV), so a setEnabled/setIconCode committed meanwhile was silently undone.
    @Query(
        """UPDATE CalendarEntity SET platformId = :platformId, name = :name, ownerName = :ownerName,
        ownerId = :ownerId, color = :color, syncEvents = :syncEvents, visible = :visible, writable = :writable
        WHERE id = :calendarId"""
    )
    suspend fun updateFromSystem(
        calendarId: Int,
        platformId: String,
        name: String,
        ownerName: String,
        ownerId: String,
        color: Int,
        syncEvents: Boolean,
        visible: Boolean,
        writable: Boolean,
    )

    @Query("SELECT * FROM CalendarEntity")
    fun getFlow(): Flow<List<CalendarEntity>>
//
//    @Query("SELECT * FROM CalendarEntity WHERE id = :calendarId")
//    suspend fun get(calendarId: Long): CalendarEntity?
}
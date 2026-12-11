package dev.mishakov.pockethub.data

import androidx.room.Entity
import androidx.room.PrimaryKey

// dueLocal is the original local wall-clock anchor; never shift it after delivery.
// hourInterval: 1..24 for "hourly"; lastHandledLocal: last scheduled occurrence delivered.
@Entity(tableName = "reminders")
data class ReminderEntity(
    @PrimaryKey val id: String,
    val title: String,
    val dueLocal: String,
    val repeat: String,
    val active: Boolean,
    val repeatDay: Int?,
    val repeatMonth: Int?,
    val hourInterval: Int? = null,
    val lastHandledLocal: String? = null,
    @androidx.room.ColumnInfo(defaultValue = "1") val explicitlyActive: Boolean = active,
    val repeatWeekdays: Int? = null,
    val quietStartHour: Int? = null,
    val quietEndHour: Int? = null
)

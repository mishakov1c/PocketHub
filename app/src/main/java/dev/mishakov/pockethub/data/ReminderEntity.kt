package dev.mishakov.pockethub.data

import androidx.room.Entity
import androidx.room.PrimaryKey

// The fields match AppShelf's reminder JSON names for future mapping.
// dueLocal is local wall-clock time; cross-device timezone rules are not yet defined.
@Entity(tableName = "reminders")
data class ReminderEntity(
    @PrimaryKey val id: String,
    val title: String,
    val dueLocal: String,
    val repeat: String,
    val active: Boolean,
    val repeatDay: Int?,
    val repeatMonth: Int?
)

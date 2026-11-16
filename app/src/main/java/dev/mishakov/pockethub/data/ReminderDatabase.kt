package dev.mishakov.pockethub.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

@Database(entities = [ReminderEntity::class], version = 2, exportSchema = false)
abstract class ReminderDatabase : RoomDatabase() {
    abstract fun reminderDao(): ReminderDao

    companion object {
        // Migration preserves all user's reminders created in the previous version.
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE reminders ADD COLUMN hourInterval INTEGER")
                connection.execSQL("ALTER TABLE reminders ADD COLUMN lastHandledLocal TEXT")
            }
        }

        @Volatile private var instance: ReminderDatabase? = null

        fun getInstance(context: Context): ReminderDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    ReminderDatabase::class.java,
                    "pockethub-reminders.db"
                ).addMigrations(MIGRATION_1_2).build().also { instance = it }
            }
    }
}

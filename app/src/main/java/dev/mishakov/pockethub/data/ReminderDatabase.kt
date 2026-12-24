package dev.mishakov.pockethub.data

import android.content.Context
import dev.mishakov.pockethub.sync.SyncClockEntity
import dev.mishakov.pockethub.sync.SyncRecordEntity
import dev.mishakov.pockethub.sync.SyncOutboxEntity
import dev.mishakov.pockethub.sync.SyncDao
import dev.mishakov.pockethub.sync.SyncConnectionEntity
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import dev.mishakov.pockethub.data.timer.PomodoroSettingsEntity
import dev.mishakov.pockethub.data.timer.TabataPresetEntity
import dev.mishakov.pockethub.data.timer.TimerDao
import dev.mishakov.pockethub.data.timer.TimerSessionEntity

@Database(
    entities = [
        ReminderEntity::class,
        ReminderOccurrenceEntity::class,
        TimerSessionEntity::class,
        PomodoroSettingsEntity::class,
        TabataPresetEntity::class,
        SyncClockEntity::class,
        SyncRecordEntity::class,
        SyncOutboxEntity::class,
        SyncConnectionEntity::class
    ],
    version = 12,
    exportSchema = false
)
abstract class ReminderDatabase : RoomDatabase() {
    abstract fun reminderDao(): ReminderDao
    abstract fun occurrenceDao(): ReminderOccurrenceDao
    abstract fun timerDao(): TimerDao
    internal abstract fun syncDao(): SyncDao

    companion object {
        // Migration preserves all user's reminders created in version 1.
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE reminders ADD COLUMN hourInterval INTEGER")
                connection.execSQL("ALTER TABLE reminders ADD COLUMN lastHandledLocal TEXT")
            }
        }

        // Adds timer tables only; reminders and their diagnostics stay untouched.
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `timer_sessions` (" +
                        "`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `status` TEXT NOT NULL, " +
                        "`phase` TEXT NOT NULL, `phaseStartedElapsedMs` INTEGER NOT NULL, " +
                        "`phaseDurationMs` INTEGER NOT NULL, `remainingAtPauseMs` INTEGER NOT NULL, " +
                        "`round` INTEGER NOT NULL, `cycle` INTEGER NOT NULL, " +
                        "`completedWorkPhases` INTEGER NOT NULL, `config` TEXT NOT NULL, " +
                        "`startedWallMs` INTEGER NOT NULL, `startedElapsedMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pomodoro_settings` (" +
                        "`id` INTEGER NOT NULL, `workMinutes` INTEGER NOT NULL, " +
                        "`shortMinutes` INTEGER NOT NULL, `longMinutes` INTEGER NOT NULL, " +
                        "`intervalsBeforeLong` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tabata_presets` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `config` TEXT NOT NULL, " +
                        "`createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("CREATE TABLE IF NOT EXISTS sync_clock (id INTEGER NOT NULL PRIMARY KEY, deviceId TEXT NOT NULL, counter INTEGER NOT NULL)")
                connection.execSQL("CREATE TABLE IF NOT EXISTS sync_records (collection TEXT NOT NULL, recordId TEXT NOT NULL, counter INTEGER NOT NULL, deviceId TEXT NOT NULL, payload TEXT, schemaVersion INTEGER NOT NULL, PRIMARY KEY(collection, recordId))")
                connection.execSQL("CREATE TABLE IF NOT EXISTS sync_outbox (deviceId TEXT NOT NULL, counter INTEGER NOT NULL, collection TEXT NOT NULL, recordId TEXT NOT NULL, payload TEXT, schemaVersion INTEGER NOT NULL, PRIMARY KEY(deviceId, counter))")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE reminders ADD COLUMN repeatWeekdays INTEGER")
                connection.execSQL("ALTER TABLE reminders ADD COLUMN quietStartHour INTEGER")
                connection.execSQL("ALTER TABLE reminders ADD COLUMN quietEndHour INTEGER")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE reminders ADD COLUMN explicitlyActive INTEGER NOT NULL DEFAULT 1")
                connection.execSQL("UPDATE reminders SET explicitlyActive = active")
            }
        }

        // Occurrence exceptions are separate rows: the series schedule and its
        // delivery marker remain untouched. Only basic SQLite operations are used.
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `reminder_occurrences` (" +
                        "`id` TEXT NOT NULL, `seriesId` TEXT NOT NULL, `originalSlot` TEXT NOT NULL, " +
                        "`state` TEXT NOT NULL, `effectiveLocal` TEXT, `deliveredLocal` TEXT, " +
                        "PRIMARY KEY(`id`))"
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_reminder_occurrences_seriesId` " +
                        "ON `reminder_occurrences` (`seriesId`)"
                )
            }
        }

        // A durable confirmed space ID is committed with the initial import.
        // Existing profiles remain disconnected; credentials are not in Room.
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("CREATE TABLE IF NOT EXISTS sync_connection (id INTEGER NOT NULL PRIMARY KEY, spaceId TEXT NOT NULL)")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE reminders ADD COLUMN favorite INTEGER NOT NULL DEFAULT 0")
            }
        }

        // Optional causal origin, author time and the local-only series flag.
        // Existing rows stay compatible: no origin means a legacy beta.4 action.
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE reminder_occurrences ADD COLUMN baseCounter INTEGER")
                connection.execSQL("ALTER TABLE reminder_occurrences ADD COLUMN baseDevice TEXT")
                connection.execSQL("ALTER TABLE reminder_occurrences ADD COLUMN changedLocal TEXT")
                connection.execSQL("ALTER TABLE reminders ADD COLUMN syncLocalOnly INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE reminder_occurrences ADD COLUMN localAudit TEXT")
            }
        }

        // Nullable schedule, explicit Inbox mode, manual rank and schedule generation.
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("""
                    CREATE TABLE reminders_v12 (
                        id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, dueLocal TEXT,
                        repeat TEXT NOT NULL, active INTEGER NOT NULL, repeatDay INTEGER,
                        repeatMonth INTEGER, hourInterval INTEGER, lastHandledLocal TEXT,
                        explicitlyActive INTEGER NOT NULL DEFAULT 1, repeatWeekdays INTEGER,
                        quietStartHour INTEGER, quietEndHour INTEGER, favorite INTEGER NOT NULL DEFAULT 0,
                        syncLocalOnly INTEGER NOT NULL DEFAULT 0, kind TEXT NOT NULL DEFAULT 'scheduled',
                        inboxRank INTEGER, scheduleEpoch TEXT
                    )
                """.trimIndent())
                connection.execSQL("""
                    INSERT INTO reminders_v12 (id,title,dueLocal,repeat,active,repeatDay,repeatMonth,
                        hourInterval,lastHandledLocal,explicitlyActive,repeatWeekdays,quietStartHour,
                        quietEndHour,favorite,syncLocalOnly)
                    SELECT id,title,dueLocal,repeat,active,repeatDay,repeatMonth,hourInterval,lastHandledLocal,
                        explicitlyActive,repeatWeekdays,quietStartHour,quietEndHour,favorite,syncLocalOnly FROM reminders
                """.trimIndent())
                connection.execSQL("DROP TABLE reminders")
                connection.execSQL("ALTER TABLE reminders_v12 RENAME TO reminders")
                connection.execSQL("ALTER TABLE reminder_occurrences ADD COLUMN scheduleEpoch TEXT")
            }
        }
        @Volatile private var instance: ReminderDatabase? = null

        fun getInstance(context: Context): ReminderDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    ReminderDatabase::class.java,
                    "pockethub-reminders.db"
                ).addMigrations(
                    MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12
                ).build().also { instance = it }
            }
    }
}

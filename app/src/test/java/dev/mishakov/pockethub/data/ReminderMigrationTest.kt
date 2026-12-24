package dev.mishakov.pockethub.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderMigrationTest {
    @Test
    fun daoRejectsDuplicateOlderDisabledAndReplacedOccurrences() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val database = Room.inMemoryDatabaseBuilder(context, ReminderDatabase::class.java).build()
        try {
            val dao = database.reminderDao()
            val item = ReminderEntity("guard", "Test", "2026-11-16T09:00:00", "hourly", true, null, null, 2)
            dao.save(item)
            assertEquals(0, dao.markHandled(item.id, "2026-11-16T08:00:00", "2026-11-16T13:00:00"))
            assertEquals(1, dao.markHandled(item.id, item.dueLocal!!, "2026-11-16T13:00:00"))
            assertEquals(0, dao.markHandled(item.id, item.dueLocal!!, "2026-11-16T13:00:00"))
            assertEquals(0, dao.markHandled(item.id, item.dueLocal!!, "2026-11-16T11:00:00"))
            dao.setActive(item.id, false)
            assertEquals(0, dao.markHandled(item.id, item.dueLocal!!, "2026-11-16T15:00:00"))
        } finally {
            database.close()
        }
    }

    @Test
    fun versionOneDatabaseMigratesWithoutLosingOrChangingOldReminders() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val name = "migration-test.db"
        val oldItems = listOf(
            ReminderEntity("once", "Обычное", "2026-11-20T10:00:00", "once", true, null, null),
            ReminderEntity("daily", "Disabled", "2026-11-20T11:00:00", "daily", false, null, null),
            ReminderEntity("weekly", "Weekly", "2026-11-20T12:00:00", "weekly", true, null, null),
            ReminderEntity("monthly", "Day 31", "2026-12-31T09:00:00", "monthly", true, 31, null),
            ReminderEntity("yearly", "Leap day", "2028-02-29T09:00:00", "yearly", true, 29, 2)
        )
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
            // Actual v1 schema and Room identity from the stage-2 database.
            legacy.execSQL("""
                CREATE TABLE reminders (
                    id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL,
                    dueLocal TEXT NOT NULL, repeat TEXT NOT NULL, active INTEGER NOT NULL,
                    repeatDay INTEGER, repeatMonth INTEGER
                )
            """.trimIndent())
            legacy.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            legacy.execSQL("INSERT INTO room_master_table VALUES (42, 'b145a12f2ae11c3f19f47b123ba93f0a')")
            oldItems.forEach { item ->
                legacy.execSQL(
                    "INSERT INTO reminders VALUES (?, ?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>(item.id, item.title, item.dueLocal!!, item.repeat,
                        if (item.active) 1 else 0, item.repeatDay, item.repeatMonth)
                )
            }
            legacy.version = 1
        }

        fun open() = Room.databaseBuilder(context, ReminderDatabase::class.java, name)
            .addMigrations(
                ReminderDatabase.MIGRATION_1_2, ReminderDatabase.MIGRATION_2_3, ReminderDatabase.MIGRATION_3_4,
                ReminderDatabase.MIGRATION_4_5, ReminderDatabase.MIGRATION_5_6, ReminderDatabase.MIGRATION_6_7, ReminderDatabase.MIGRATION_7_8, ReminderDatabase.MIGRATION_8_9, ReminderDatabase.MIGRATION_9_10, ReminderDatabase.MIGRATION_10_11, ReminderDatabase.MIGRATION_11_12
            )
            .build()

        val updated = oldItems.last().copy(hourInterval = 2, lastHandledLocal = "2028-02-29T09:00:00")
        val weekdays = ReminderEntity(
            "custom", "Weekdays", "2026-11-20T10:00:00", "custom_weekdays", true, null, null, repeatWeekdays = 65
        )
        val quiet = weekdays.copy(
            id = "quiet", repeat = "hourly", hourInterval = 2, repeatWeekdays = null, quietStartHour = 22, quietEndHour = 9
        )
        val database = open()
        try {
            val migrated = database.reminderDao().observeAll().first()
            assertEquals(oldItems.associateBy { it.id }, migrated.associateBy { it.id })
            migrated.forEach {
                assertNull(it.hourInterval)
                assertNull(it.lastHandledLocal)
            }
            assertEquals(12, database.openHelper.writableDatabase.version)
            database.reminderDao().save(updated)
            database.reminderDao().save(weekdays)
            database.reminderDao().save(quiet)
        } finally {
            database.close()
        }
        val reopened = open()
        try {
            assertEquals(updated, reopened.reminderDao().getById(updated.id))
            assertEquals(weekdays, reopened.reminderDao().getById(weekdays.id))
            assertEquals(quiet, reopened.reminderDao().getById(quiet.id))
            assertEquals(oldItems.size + 2, reopened.reminderDao().observeAll().first().size)
        } finally {
            reopened.close()
        }
    }
}

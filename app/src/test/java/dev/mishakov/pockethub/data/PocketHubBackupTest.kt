package dev.mishakov.pockethub.data

import androidx.room.Room
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PocketHubBackupTest {
    @Test fun extendedSchedulesRoundTripThroughExportReadAndTransactionalRestore() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val custom = ReminderEntity(
            "custom", "Weekdays", "2026-12-10T09:00:00", "custom_weekdays", false, null, null,
            lastHandledLocal = "2026-12-14T09:00:00", repeatWeekdays = 65
        )
        val quiet = custom.copy(
            id = "hourly", repeat = "hourly", active = true, explicitlyActive = true, hourInterval = 5,
            repeatWeekdays = null, quietStartHour = 22, quietEndHour = 9
        )
        val items = listOf(custom, quiet)
        val source = Room.inMemoryDatabaseBuilder(context, ReminderDatabase::class.java).build()
        val target = Room.inMemoryDatabaseBuilder(context, ReminderDatabase::class.java).build()
        try {
            items.forEach { source.reminderDao().save(it) }
            val backup = PocketHubBackup(context, source).export().inputStream().use { PocketHubBackup.read(it) }
            assertEquals(items, backup.reminders)
            val restore = PocketHubBackup(context, target)
            restore.restore(backup)
            restore.restore(backup)
            assertEquals(items, target.reminderDao().getAllForBackup())
            assertEquals(items.map { it.copy(lastHandledLocal = null) }, target.syncDao().pending(10)
                .map { ReminderSyncCodec.decode(it.recordId, requireNotNull(it.payload)) })
        } finally {
            target.close()
            source.close()
        }
    }

    @Test fun legacyBackupDefaultsNewFieldsAndRejectsInvalidImportedSchedules() {
        val legacy = JSONObject("""
            {
                "format":"pockethub-backup","version":1,"tabata_presets":[],"pomodoro_settings":null,"preferences":{},
                "reminders":[{"id":"r1","title":"Legacy","dueLocal":"2026-12-10T09:00:00","repeat":"hourly",
                "active":false,"repeatDay":null,"repeatMonth":null,"hourInterval":24,"lastHandledLocal":null}]
            }
        """.trimIndent())
        fun read() = legacy.toString().byteInputStream().use { PocketHubBackup.read(it) }
        assertEquals(
            ReminderEntity("r1", "Legacy", "2026-12-10T09:00:00", "hourly", false, null, null, 24),
            read().reminders.single()
        )
        val item = legacy.getJSONArray("reminders").getJSONObject(0)
        item.put("quietStartHour", 8).put("quietEndHour", 10)
        assertThrows(IllegalArgumentException::class.java) { read() }
        item.remove("quietStartHour")
        item.remove("quietEndHour")
        item.put("repeat", "custom_weekdays").put("repeatWeekdays", 129)
        assertThrows(IllegalArgumentException::class.java) { read() }
    }
}

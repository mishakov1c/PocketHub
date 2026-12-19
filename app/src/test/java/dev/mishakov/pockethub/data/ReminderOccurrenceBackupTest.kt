package dev.mishakov.pockethub.data

import androidx.room.Room
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import dev.mishakov.pockethub.sync.SyncRecordEntity
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderOccurrenceBackupTest {
    private val item = ReminderEntity(
        "r1", "Test", "2026-12-11T09:00:00", "daily", true, null, null,
        lastHandledLocal = "2026-12-11T09:00:00"
    )
    private val occurrence = ReminderOccurrenceEntity(
        id = ReminderOccurrenceIdentity.id("r1", LocalDateTime.parse("2026-12-11T09:00:00")),
        seriesId = "r1",
        originalSlot = "2026-12-11T09:00:00",
        state = OccurrenceState.SNOOZED.key,
        effectiveLocal = "2026-12-11T10:10:00",
        deliveredLocal = "2026-12-11T10:10:00",
        baseCounter = 7,
        baseDevice = "device-a",
        changedLocal = "2026-12-11T10:10:00"
    )

    @Test fun occurrenceExceptionsRoundTripWithLocalDeliveryState() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val source = Room.inMemoryDatabaseBuilder(context, ReminderDatabase::class.java).build()
        val target = Room.inMemoryDatabaseBuilder(context, ReminderDatabase::class.java).build()
        try {
            source.reminderDao().save(item)
            source.occurrenceDao().save(occurrence)
            val backup = PocketHubBackup(context, source).export().inputStream()
                .use { PocketHubBackup.read(it) }
            assertEquals(listOf(occurrence), backup.occurrences)
            val restore = PocketHubBackup(context, target)
            restore.restore(backup)
            assertEquals(occurrence, target.occurrenceDao().getById(occurrence.id))
            assertEquals(item, target.reminderDao().getById(item.id))
            val pending = target.syncDao().pending(10)
            assertEquals(
                setOf(ReminderSyncCollections.REMINDERS, ReminderSyncCollections.OCCURRENCES),
                pending.map { it.collection }.toSet()
            )
            restore.restore(backup)
            assertEquals(pending, target.syncDao().pending(10))
        } finally {
            target.close()
            source.close()
        }
    }

    @Test fun skippedTimingHistorySurvivesBackupButNeverEntersTheSyncPayload() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val source = Room.inMemoryDatabaseBuilder(context, ReminderDatabase::class.java).build()
        val target = Room.inMemoryDatabaseBuilder(context, ReminderDatabase::class.java).build()
        try {
            val edited = occurrence.copy(localAudit = OccurrenceTimingAudit.append(
                occurrence, null, requireNotNull(occurrence.changedLocal)
            ))
            val skipped = edited.copy(state = OccurrenceState.SKIPPED.key, effectiveLocal = null, deliveredLocal = null)
            source.reminderDao().save(item)
            source.occurrenceDao().save(skipped)
            val backup = PocketHubBackup(context, source).export().inputStream().use { PocketHubBackup.read(it) }
            PocketHubBackup(context, target).restore(backup)
            val restored = requireNotNull(target.occurrenceDao().getById(skipped.id))
            assertEquals(skipped, restored)
            assertEquals(occurrence.effectiveDateTime(), restored.knownDueTime())
            val pending = target.syncDao().pending(10).single { it.collection == ReminderSyncCollections.OCCURRENCES }
            val payload = requireNotNull(pending.payload)
            assertTrue("localAudit" !in payload)
            assertEquals(skipped.copy(localAudit = null),
                dev.mishakov.pockethub.sync.ReminderOccurrenceCodec.decode(skipped.id, payload))
        } finally {
            target.close()
            source.close()
        }
    }

    @Test fun legacyBackupWithoutOccurrencesIsStillReadable() {
        val legacy = JSONObject("""
            {
                "format":"pockethub-backup","version":1,"tabata_presets":[],"pomodoro_settings":null,"preferences":{},
                "reminders":[{"id":"r1","title":"Legacy","dueLocal":"2026-12-10T09:00:00","repeat":"daily",
                "active":true,"repeatDay":null,"repeatMonth":null,"hourInterval":null,"lastHandledLocal":null}]
            }
        """.trimIndent())
        val backup = legacy.toString().byteInputStream().use { PocketHubBackup.read(it) }
        assertTrue(backup.occurrences.isEmpty())
    }

    @Test fun invalidOccurrencePayloadIsRejectedOnRead() {
        fun backup(state: String, effective: String?): String {
            val row = JSONObject()
                .put("id", occurrence.id).put("seriesId", "r1")
                .put("originalSlot", "2026-12-11T09:00:00").put("state", state)
                .put("effectiveLocal", effective ?: JSONObject.NULL)
                .put("deliveredLocal", JSONObject.NULL)
            return JSONObject()
                .put("format", "pockethub-backup")
                .put("version", 1)
                .put("reminders", org.json.JSONArray().put(JSONObject()
                    .put("id", "r1").put("title", "Test").put("dueLocal", "2026-12-11T09:00:00")
                    .put("repeat", "daily").put("active", true).put("repeatDay", JSONObject.NULL)
                    .put("repeatMonth", JSONObject.NULL).put("hourInterval", JSONObject.NULL)
                    .put("lastHandledLocal", JSONObject.NULL)))
                .put("reminder_occurrences", org.json.JSONArray().put(row))
                .put("tabata_presets", org.json.JSONArray())
                .put("pomodoro_settings", JSONObject.NULL)
                .put("preferences", JSONObject())
                .toString()
        }
        assertThrows(IllegalArgumentException::class.java) {
            backup("skipped", "2026-12-11T10:00:00").byteInputStream().use { PocketHubBackup.read(it) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            backup("unknown", null).byteInputStream().use { PocketHubBackup.read(it) }
        }
        backup("skipped", null).byteInputStream().use { PocketHubBackup.read(it) }
    }

    @Test fun staleBackupCannotResurrectDeletedOccurrence() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val target = Room.inMemoryDatabaseBuilder(context, ReminderDatabase::class.java).build()
        try {
            target.reminderDao().save(item)
            target.syncDao().saveRecord(SyncRecordEntity(
                ReminderSyncCollections.OCCURRENCES, occurrence.id, 5, "device-b", null, 1
            ))
            val backup = BackupContents(
                reminders = listOf(item),
                presets = emptyList(),
                pomodoro = null,
                preferences = emptyMap(),
                occurrences = listOf(occurrence)
            )
            assertThrows(BackupConflict::class.java) {
                runBlocking { PocketHubBackup(context, target).restore(backup) }
            }
            assertEquals(null, target.occurrenceDao().getById(occurrence.id))
        } finally {
            target.close()
        }
    }
}

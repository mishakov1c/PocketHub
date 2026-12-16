package dev.mishakov.pockethub.workout

import androidx.room.Room
import dev.mishakov.pockethub.data.PocketHubBackup
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.modules.PocketHubModule
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkoutStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, "journal.json")
    private val store get() = WorkoutStore(file)
    private fun draft() = WorkoutDraft(
        localDate = LocalDate.of(2026, 1, 31),
        rows = listOf(WorkoutRow("Движение А", listOf("11", "6"), "4,25"), WorkoutRow("Б", listOf("9")))
    )

    @Test fun emptyInstallTwoSameDayReopenEditAndConfirmedDeleteById() = runBlocking {
        assertTrue(store.load().isEmpty())
        assertFalse(file.exists())
        val first = store.save(draft()).single()
        val second = store.save(draft()).first()
        assertTrue(first.id != second.id)
        assertEquals(first.entries.first().exerciseId, second.entries.first().exerciseId)
        assertEquals(listOf(second, first), store.load())
        assertEquals(listOf(WorkoutSet(11, 4250), WorkoutSet(6, 4250)), first.entries.first().sets)
        assertNull(first.entries.last().sets.single().weightGrams)
        assertEquals(listOf(WorkoutRow("Движение А"), WorkoutRow("Б")), first.emptyRows())
        val changed = first.edit().copy(rows = listOf(WorkoutRow("Движение В", listOf("13"))))
        val after = store.save(changed)
        assertEquals(second, after.first())
        assertEquals(first.id, after.last().id)
        assertTrue(after.last().updatedAtUtc > first.updatedAtUtc)
        assertTrue(runCatching { store.save(first.edit()) }.exceptionOrNull() is WorkoutChanged)
        assertTrue(runCatching { store.delete(first) }.exceptionOrNull() is WorkoutChanged)
        assertEquals(listOf(second), store.delete(after.last()))
        assertTrue(runCatching { store.save(after.last().edit()) }.exceptionOrNull() is WorkoutChanged)
        assertEquals(listOf(second), store.load())
        assertTrue(store.delete(second).isEmpty())
        assertTrue(store.load().isEmpty())
    }

    @Test fun malformedOrNewerDataAndInvalidEditsNeverOverwriteTheFile() = runBlocking {
        store.save(draft())
        val original = file.readText()
        assertTrue(runCatching { store.save(WorkoutDraft()) }.isFailure)
        assertEquals(original, file.readText())
        val badReps = JSONObject(original)
        badReps.getJSONArray("workouts").getJSONObject(0).getJSONArray("entries").getJSONObject(0)
            .getJSONArray("sets").getJSONObject(0).put("reps", 1.5)
        for (value in listOf("", "{", original + "x", badReps.toString(),
                JSONObject(original).put("schemaVersion", 2).toString())) {
            file.writeText(value)
            assertTrue(runCatching { store.load() }.isFailure)
            assertTrue(runCatching { store.save(draft()) }.isFailure)
            assertEquals(value, file.readText())
        }
    }

    @Test fun preservesAdditiveV1FieldsAndIndividualLoadsAcrossEdit() = runBlocking {
        store.save(draft())
        val raw = JSONObject(file.readText()).put("extraRoot", "r")
        val item = raw.getJSONArray("workouts").getJSONObject(0).put("extraWorkout", "w")
        val row = item.getJSONArray("entries").getJSONObject(0).put("extraEntry", "e")
        row.getJSONArray("sets").getJSONObject(1).put("weightGrams", 750).put("extraSet", "s")
        file.writeText(raw.toString())
        val previous = store.load().single()
        val result = store.save(previous.edit()).single()
        assertEquals(previous.entries.flatMap { it.sets }, result.entries.flatMap { it.sets })
        val saved = JSONObject(file.readText())
        assertEquals("r", saved.getString("extraRoot"))
        val edited = saved.getJSONArray("workouts").getJSONObject(0)
        assertEquals("w", edited.getString("extraWorkout"))
        val retained = edited.getJSONArray("entries").getJSONObject(0)
        assertEquals("e", retained.getString("extraEntry"))
        assertEquals("s", retained.getJSONArray("sets").getJSONObject(1).getString("extraSet"))
    }

    @Test fun perSetWeightsKeepHistoryAndRepeatCopiesOnlyValues() = runBlocking {
        val original = store.save(WorkoutDraft(rows = listOf(
            WorkoutRow("Fixture squat", listOf("12", "10", "8", "5"), weightsBySet = listOf("8", "12", "16", ""))
        ))).single()
        val draft = original.edit()
        assertEquals(1, draft.rows.size)
        assertEquals(listOf(8000, 12000, 16000, null), original.entries.single().sets.map(WorkoutSet::weightGrams))
        assertEquals(344_000L, original.entries.single().sets.sumOf { (it.weightGrams ?: 0).toLong() * it.reps })
        assertEquals("", draft.rows.single().appendSet().weightAt(4))
        val lastLoaded = WorkoutRow("Test", listOf("6"), weightsBySet = listOf("12,125")).appendSet()
        assertEquals("12,125", lastLoaded.weightAt(1))
        val edited = store.save(draft.copy(rows = listOf(draft.rows.single().copy(
            weightsBySet = listOf("8", "12,125", "16", "")
        )))).single()
        assertEquals(original.id, edited.id)
        assertEquals(original.entries.single().exerciseId, edited.entries.single().exerciseId)
        assertEquals(listOf(8000, 12125, 16000, null), edited.entries.single().sets.map(WorkoutSet::weightGrams))
        val repeated = store.save(WorkoutDraft(localDate = edited.localDate.plusDays(1), rows = edited.repeatRows())).first()
        assertTrue(repeated.id != edited.id)
        assertTrue(repeated.localDate > edited.localDate)
        assertEquals(edited.entries.single().sets, repeated.entries.single().sets)
        assertEquals(edited, store.load().last())
    }

    @Test fun concurrentInstancesDoNotLoseAWorkout() = runBlocking {
        val a = draft()
        val b = draft()
        listOf(async { store.save(a) }, async { store.save(b) }).awaitAll()
        assertEquals(setOf(a.id, b.id), store.load().map { it.id }.toSet())
    }

    @Test fun moduleIsOffByDefaultAndIndependentOfRemindersAndTheirBackup() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
        try {
            val module = PocketHubModule.WORKOUT
            assertFalse(PocketHubModule.isEnabled(app, module))
            val reminder = ReminderEntity("isolated", "Тест", "2026-01-31T12:00:00", "daily", true, null, null)
            db.reminderDao().save(reminder)
            val backup = PocketHubBackup(app, db)
            val before = backup.export()
            val oldTimers = PocketHubModule.isEnabled(app, PocketHubModule.TIMERS)
            PocketHubModule.setEnabled(app, module, true)
            val saved = WorkoutStore(app).save(draft())
            PocketHubModule.setEnabled(app, module, false)
            assertFalse(PocketHubModule.isEnabled(app, module))
            assertEquals(oldTimers, PocketHubModule.isEnabled(app, PocketHubModule.TIMERS))
            assertTrue(PocketHubModule.isEnabled(app, PocketHubModule.REMINDERS))
            assertEquals(listOf(reminder), db.reminderDao().getAllForBackup())
            assertTrue(db.syncDao().pending(10).isEmpty())
            assertArrayEquals(before, backup.export())
            PocketHubModule.setEnabled(app, module, true)
            assertEquals(saved, WorkoutStore(app).load())
        } finally {
            db.close()
        }
    }
}

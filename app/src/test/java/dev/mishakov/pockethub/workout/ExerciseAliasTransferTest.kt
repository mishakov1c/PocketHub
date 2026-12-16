// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.workout

import dev.mishakov.pockethub.sync.transport.WorkoutDirectory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ExerciseAliasTransferTest {
    @get:Rule val temporary = TemporaryFolder()
    private val space = "00000000-0000-4000-8000-000000000001"
    private val legacy = "71000000-0000-4000-8000-000000000101"
    private val key = "a".repeat(64)
    private val push = StandardExercise.PUSH_UP.id
    private fun event(id: Int, target: String?, parents: List<String> = emptyList()): AliasCacheEntry {
        val e = ExerciseAliasEvent(space, "71000000-0000-4000-8000-0000000000" + id, legacy, parents, target)
        return AliasCacheEntry(exerciseAliasName(e.id), e.encode(), confirmed = false)
    }
    private fun AliasCacheEntry.id() = ExerciseAliasEvent.decode(space, name, body).id
    private class Directory : WorkoutDirectory {
        val files = linkedMapOf<String, String>()
        var exists = false
        var created = 0
        val writes = mutableListOf<String>()
        override suspend fun listNames() = if (exists) files.keys.toList() else error("Missing directory")
        override suspend fun listIfPresent(): List<String>? = if (exists) listNames() else null
        override suspend fun createFolder() { exists = true; created++ }
        override suspend fun read(name: String) = files.getValue(name)
        override suspend fun createIfAbsent(name: String, content: String) {
            check(exists)
            files.putIfAbsent(name, content)
            writes += name
        }
    }

    @Test fun replayIsReadOnlyAndSendsSingleCausallyOrderedExplicitOutboxToBoundSibling() = runBlocking {
        val directory = Directory()
        var enabled = true
        val transfer = ExerciseAliasTransfer(space, directory) { check(enabled) }
        assertEquals(emptyList<AliasCacheEntry>(), transfer.exchange(emptyList()))
        assertEquals(0, directory.created)
        val link = event(10, push)
        val unlink = event(11, null, listOf(link.id()))
        val done = transfer.exchange(listOf(unlink, link))
        assertEquals(1, directory.created)
        assertEquals(listOf(link.name, unlink.name), directory.writes)
        assertEquals(listOf(link.copy(confirmed = true), unlink.copy(confirmed = true)), done)
        assertEquals(done, transfer.exchange(done))
        assertEquals(2, directory.writes.size)
        enabled = false
        assertTrue(runCatching { transfer.exchange(done) }.isFailure)
        assertEquals(2, directory.writes.size)
    }

    @Test fun missingOrReplacedConfirmedFilesNeverTriggerNewProjectionOrTransportWrites() = runBlocking {
        val directory = Directory()
        val transfer = ExerciseAliasTransfer(space, directory) {}
        val link = event(10, push)
        val done = transfer.exchange(listOf(link))
        directory.files.clear()
        assertTrue(runCatching { transfer.exchange(done) }.isFailure)
        directory.files[link.name] = link.body.replace(push, StandardExercise.SQUAT.id)
        assertTrue(runCatching { transfer.exchange(done) }.isFailure)
        assertEquals(1, directory.writes.size)
    }

    @Test fun explicitLocalChoiceBacksUpRawJournalBeforeProjectionAndIsNeverRepublishedOnRebind() = runBlocking {
        val file = File(temporary.newFolder(), "workouts-v1.json")
        val workoutId = "71000000-0000-4000-8000-000000000012"
        val source = """{"schemaVersion":1,"exercises":[{"id":"$legacy","name":"Push-up legacy"}],"workouts":[{"id":"$workoutId","localDate":"2026-02-01","updatedAtUtc":"2026-02-01T12:00:00Z","entries":[{"exerciseId":"$legacy","nameAtTime":"Push-up legacy","sets":[{"reps":7,"weightGrams":1000}]}]}]}"""
        file.writeText(source)
        val journal = WorkoutStore(file)
        assertEquals(1, journal.load().size)
        val local = ExerciseAliasStore(journal, AliasScope.local)
        assertTrue(local.recordUserChoice(legacy, push, emptyList()))
        val initial = local.snapshot()
        assertEquals(push, local.graphOf(initial).resolve(legacy, setOf(legacy)).id)
        assertEquals(source, file.readText())
        assertEquals(source, File(file.parentFile, file.name + ".before-aliases").readText())
        assertFalse(local.recordUserChoice(legacy, push, local.graphOf(initial).heads(legacy).map { it.id }))
        val newBinding = ExerciseAliasStore(journal, AliasScope(space, key))
        assertTrue(newBinding.snapshot().entries.isEmpty())
        assertTrue(runCatching { local.recordUserChoice(legacy, null, emptyList()) }.isFailure)
        assertEquals(source, file.readText())
    }
    @Test fun standardIdentityIsExplicitAndDoesNotAbsorbSameNamedCustomHistory() = runBlocking {
        val journal = WorkoutStore(File(temporary.newFolder(), "workouts-v1.json"))
        val custom = WorkoutDraft(rows = listOf(WorkoutRow(name = "Отжимания", repetitions = listOf("7"))))
        val standard = WorkoutDraft(rows = listOf(WorkoutRow(name = "Отжимания", repetitions = listOf("10"),
            standard = StandardExercise.PUSH_UP)))
        journal.save(custom)
        journal.save(standard)
        val all = journal.load()
        assertNotEquals(push, all.single { it.id == custom.id }.entries.single().exerciseId.toString())
        assertEquals(push, all.single { it.id == standard.id }.entries.single().exerciseId.toString())
        val sameName = WorkoutDraft(rows = listOf(WorkoutRow(name = "Отжимания", repetitions = listOf("12"))))
        journal.save(sameName)
        val raw = journal.load()
        assertEquals(raw.single { it.id == custom.id }.entries.single().exerciseId,
            raw.single { it.id == sameName.id }.entries.single().exerciseId)
        assertEquals(StandardExercise.PUSH_UP, raw.single { it.id == standard.id }.emptyRows().single().standard)
    }
}

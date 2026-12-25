package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncConflictResolutionTest {
    private val series = ReminderEntity(
        "book", "Книга, минимум 10 минут", "2026-12-13T08:00:00", "daily", true, null, null
    )
    private val cats = ReminderEntity(
        "cats", "Покормить котов", "2026-12-13T10:30:00", "daily", true, null, null
    )

    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), ReminderDatabase::class.java
    ).build()

    private suspend fun ReminderDatabase.useDatabase(block: suspend (ReminderDatabase) -> Unit) {
        try { block(this) } finally { close() }
    }

    private class Cloud : SyncTransport {
        val objects = linkedMapOf<SyncRevision, SyncEnvelope>()
        var failRead = false

        override suspend fun verifyExisting(envelope: SyncEnvelope) {
            require(objects[envelope.revision] == envelope)
        }

        override suspend fun readAll(): List<SyncEnvelope> {
            if (failRead) throw IOException("Offline")
            return objects.values.reversed()
        }

        override suspend fun putImmutable(envelope: SyncEnvelope) {
            val previous = objects[envelope.revision]
            require(previous == null || previous == envelope)
            objects[envelope.revision] = envelope
        }
    }

    private suspend fun ReminderDatabase.seed() {
        reminderDao().save(series)
        reminderDao().save(cats)
    }

    private suspend fun ReminderDatabase.action(
        item: ReminderEntity,
        state: OccurrenceState,
        effective: String?
    ): String {
        val slot = requireNotNull(ReminderDates.parseStorage(requireNotNull(item.dueLocal)))
        val id = ReminderOccurrenceIdentity.id(item.id, slot)
        val base = syncDao().record(ReminderSyncCollections.OCCURRENCES, id)
        val row = ReminderOccurrenceEntity(
            id = id, seriesId = item.id, originalSlot = requireNotNull(item.dueLocal),
            state = state.key, effectiveLocal = effective,
            baseCounter = base?.counter, baseDevice = base?.deviceId,
            changedLocal = ReminderDates.formatStorage(LocalDateTime.now())
        )
        SyncJournal(this).recordLocal(ReminderSyncCollections.OCCURRENCES, id) {
            occurrenceDao().save(row)
            ReminderOccurrenceCodec.encode(row)
        }
        return id
    }

    private suspend fun ReminderDatabase.conflictViews() = loadSyncConflictViews(this)

    @Test fun concurrentSnoozeAndCompletionAreKeptAndDescribed() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.seed(); b.seed()
                left.synchronize(); right.synchronize()
                // PC snoozes the morning occurrence, the phone completes it.
                val id = a.action(series, OccurrenceState.SNOOZED, "2026-12-13T21:04:00")
                b.action(series, OccurrenceState.COMPLETED, "2026-12-13T08:05:00")
                assertEquals(1, left.synchronize().uploaded)
                val conflict = right.synchronize()
                assertEquals(1, conflict.conflicts)
                assertEquals(0, conflict.uploaded)
                assertEquals("2026-12-13T08:05:00", b.occurrenceDao().getById(id)?.effectiveLocal)
                assertEquals(OccurrenceState.COMPLETED.key, b.occurrenceDao().getById(id)?.state)

                val views = b.conflictViews()
                assertEquals(1, views.size)
                val view = views.single()
                assertEquals(series.title, view.title)
                assertTrue(view.original.contains("08:00"))
                assertEquals("выполнено", view.local)
                assertEquals("отложено до 13 декабря, 21:04", view.remote)
                assertEquals(OccurrenceState.COMPLETED, view.localAction?.stateValue())
                assertEquals(OccurrenceState.SNOOZED, view.remoteAction?.stateValue())
                assertEquals("2026-12-13T21:04:00", view.remoteAction?.effectiveLocal)
                assertTrue(view.device.isNotBlank())
                assertTrue(view.detected.isNotBlank())

                // A second pass keeps the same conflict and does not upload it.
                val again = right.synchronize()
                assertEquals(1, again.conflicts)
                assertEquals(0, again.uploaded)
                assertEquals(1, b.conflictViews().size)
                assertEquals(
                    view.snapshot!!.detectedAt, b.conflictViews().single().snapshot!!.detectedAt
                )
            }
        }
    }

    @Test fun sameTimeDifferentKindsRespectCausalOrderAndPreserveDeliveryMarker() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.seed(); b.seed()
                left.synchronize(); right.synchronize()
                val time = "2026-12-13T21:04:00"
                val id = a.action(series, OccurrenceState.SNOOZED, time)
                assertEquals(1, left.synchronize().uploaded)
                assertEquals(1, right.synchronize().applied)
                a.occurrenceDao().markDelivered(id, time)
                assertEquals(id, b.action(series, OccurrenceState.MOVED, time))
                assertEquals(1, right.synchronize().uploaded)
                assertEquals(1, left.synchronize().applied)
                val selected = requireNotNull(a.occurrenceDao().getById(id))
                assertEquals(OccurrenceState.MOVED, selected.stateValue())
                assertEquals(time, selected.deliveredLocal)
                assertTrue(a.conflictViews().isEmpty())
            }
        }
    }

    @Test fun sameTimeConcurrentMoveAndSnoozeKeepBothChoicesUntilExplicitResolution() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.seed(); b.seed()
                left.synchronize(); right.synchronize()
                val time = "2026-12-13T21:04:00"
                val id = a.action(series, OccurrenceState.SNOOZED, time)
                b.action(series, OccurrenceState.MOVED, time)
                assertEquals(1, left.synchronize().uploaded)
                val pass = right.synchronize()
                assertEquals(1, pass.conflicts)
                assertEquals(0, pass.uploaded)
                assertEquals(OccurrenceState.MOVED, b.occurrenceDao().getById(id)?.stateValue())
                val expectation = requireNotNull(b.conflictViews().single().snapshot).expectation
                assertEquals(ConflictOutcome.RESOLVED, right.resolveConflict(id, false, expectation).outcome)
                assertEquals(OccurrenceState.SNOOZED, b.occurrenceDao().getById(id)?.stateValue())
                assertTrue(b.conflictViews().isEmpty())
                assertTrue(b.syncDao().pending(10).isEmpty())
            }
        }
    }

    @Test fun conflictKeepsCurrentDeadlineWithoutLocalHistoryOnReplay() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.seed(); b.seed()
                left.synchronize(); right.synchronize()
                val id = a.action(series, OccurrenceState.SKIPPED, null)
                val clock = Clock.fixed(Instant.parse("2026-12-12T00:00:00Z"), ZoneOffset.UTC)
                val repository = ReminderOccurrenceRepository(b, clock)
                val slots = listOf(requireNotNull(series.dueLocal))
                val first = "2026-12-13T18:00:00"
                val second = "2026-12-14T08:00:00"
                assertTrue(repository.move(series.id, slots, requireNotNull(series.dueLocal), LocalDateTime.parse(first)).applied)
                val plan = requireNotNull(repository.plan(dev.mishakov.pockethub.data.OccurrenceTarget(
                    series.id, slots, first, series.title)))
                assertTrue(plan.warnings(LocalDateTime.parse(second)).isNotEmpty())
                assertTrue(repository.move(series.id, slots, first, LocalDateTime.parse(second), plan, confirmed = true).applied)
                assertNull(requireNotNull(b.occurrenceDao().getById(id)).localAudit)
                assertEquals(1, left.synchronize().uploaded)
                assertEquals(1, right.synchronize().conflicts)
                val expected = requireNotNull(b.conflictViews().single().snapshot).expectation
                assertEquals(ConflictOutcome.RESOLVED, right.resolveConflict(id, true, expected).outcome)
                assertEquals(1, left.synchronize().applied)
                repeat(2) {
                    assertEquals(SyncPassResult(0, 0, false), left.synchronize())
                    assertEquals(SyncPassResult(0, 0, false), right.synchronize())
                }
                val kept = b.occurrenceDao().getAll().single()
                assertNull(kept.localAudit)
                assertEquals(second, kept.effectiveLocal)
                val received = a.occurrenceDao().getAll().single()
                assertEquals(second, received.effectiveLocal)
                assertNull(received.localAudit)
                assertEquals(requireNotNull(series.dueLocal), a.reminderDao().getById(series.id)?.dueLocal)
            }
        }
    }

    @Test fun keepLocalUploadsChosenActionAndOtherDeviceAppliesIt() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.seed(); b.seed()
                left.synchronize(); right.synchronize()
                val id = a.action(series, OccurrenceState.SNOOZED, "2026-12-13T21:04:00")
                b.action(series, OccurrenceState.COMPLETED, "2026-12-13T08:05:00")
                left.synchronize(); right.synchronize()
                val view = b.conflictViews().single()
                val home = observeSyncConflictViews(b)
                assertEquals(listOf(view), home.first())
                val result = right.resolveConflict(id, keepLocal = true, expected = view.snapshot!!.expectation)
                assertEquals(ConflictOutcome.RESOLVED, result.outcome)
                assertTrue(home.first().isEmpty())
                assertTrue(b.conflictViews().isEmpty())
                assertTrue(b.syncDao().pending(10).isEmpty())
                assertEquals("2026-12-13T08:05:00", b.occurrenceDao().getById(id)?.effectiveLocal)
                assertEquals(OccurrenceState.COMPLETED.key, b.occurrenceDao().getById(id)?.state)
                assertEquals(0, result.pass?.conflicts)
                assertEquals(1, result.pass?.uploaded)

                // The decision reaches the other device and stays stable.
                assertEquals(1, left.synchronize().applied)
                assertEquals(OccurrenceState.COMPLETED.key, a.occurrenceDao().getById(id)?.state)
                assertEquals("2026-12-13T08:05:00", a.occurrenceDao().getById(id)?.effectiveLocal)
                assertEquals(SyncPassResult(0, 0, false), left.synchronize())
                assertEquals(SyncPassResult(0, 0, false), right.synchronize())
                assertTrue(a.conflictViews().isEmpty())
                assertTrue(b.conflictViews().isEmpty())
            }
        }
    }

    @Test fun acceptCloudAppliesRemoteActionWithoutDeletingHistory() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.seed(); b.seed()
                left.synchronize(); right.synchronize()
                val id = a.action(series, OccurrenceState.SNOOZED, "2026-12-13T21:04:00")
                b.action(series, OccurrenceState.COMPLETED, "2026-12-13T08:05:00")
                left.synchronize(); right.synchronize()
                val before = cloud.objects.toMap()
                val view = b.conflictViews().single()
                val result = right.resolveConflict(id, keepLocal = false, expected = view.snapshot!!.expectation)
                assertEquals(ConflictOutcome.RESOLVED, result.outcome)
                assertTrue(b.conflictViews().isEmpty())
                assertTrue(b.syncDao().pending(10).isEmpty())
                assertEquals("2026-12-13T21:04:00", b.occurrenceDao().getById(id)?.effectiveLocal)
                assertEquals(OccurrenceState.SNOOZED.key, b.occurrenceDao().getById(id)?.state)
                assertEquals(OccurrenceState.SNOOZED.key, a.occurrenceDao().getById(id)?.state)
                assertEquals("2026-12-13T21:04:00", a.occurrenceDao().getById(id)?.effectiveLocal)
                assertEquals(series, b.reminderDao().getById(series.id))
                // Explicitly choosing either verified version now writes an
                // authoritative newer causal revision. All previous immutable
                // events must remain intact and exactly one new action appears.
                assertTrue(before.all { (key,value) -> cloud.objects[key] == value })
                val decision = cloud.objects.filterKeys { it !in before }.values.single()
                assertEquals(id,decision.change.recordId)
                val chosen = ReminderOccurrenceCodec.decode(id,requireNotNull(decision.change.payload))
                assertEquals(OccurrenceState.SNOOZED.key,chosen.state)
                assertEquals("2026-12-13T21:04:00",chosen.effectiveLocal)
                val causalBase = before.values.filter { it.change.recordId == id }.maxBy { it.revision }.revision
                assertEquals(causalBase.counter,chosen.baseCounter)
                assertEquals(causalBase.deviceId,chosen.baseDevice)
                assertTrue(decision.revision > causalBase)
                assertEquals(1,result.pass?.uploaded)
                assertEquals(SyncPassResult(0, 0, false), right.synchronize())
            }
        }
    }

    @Test fun staleDecisionIsRefusedAndCurrentConflictIsShownAgain() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.seed(); b.seed()
                left.synchronize(); right.synchronize()
                val id = a.action(series, OccurrenceState.SNOOZED, "2026-12-13T21:04:00")
                b.action(series, OccurrenceState.COMPLETED, "2026-12-13T08:05:00")
                left.synchronize(); right.synchronize()
                val stale = b.conflictViews().single().snapshot!!.expectation
                // The other device changes the same action while the dialog is open.
                left.synchronize()
                val moved = ReminderOccurrenceEntity(
                    id = id, seriesId = series.id, originalSlot = requireNotNull(series.dueLocal),
                    state = OccurrenceState.SNOOZED.key, effectiveLocal = "2026-12-13T21:34:00"
                )
                SyncJournal(a).recordLocal(ReminderSyncCollections.OCCURRENCES, id) {
                    a.occurrenceDao().save(moved)
                    ReminderOccurrenceCodec.encode(moved)
                }
                left.synchronize()
                val result = right.resolveConflict(id, keepLocal = true, expected = stale)
                assertEquals(ConflictOutcome.STALE, result.outcome)
                assertEquals(OccurrenceState.COMPLETED.key, b.occurrenceDao().getById(id)?.state)
                val refreshed = b.conflictViews().single()
                assertEquals("2026-12-13T21:34:00", ReminderOccurrenceCodec.decode(id, refreshed.snapshot!!.remotePayload!!).effectiveLocal)
                assertEquals(refreshed.snapshot!!.expectation, b.conflictViews().single().snapshot!!.expectation)
            }
        }
    }

    @Test fun offlineResolutionFailsWithoutLosingConflictOrLocalAction() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.seed(); b.seed()
                left.synchronize(); right.synchronize()
                val id = a.action(series, OccurrenceState.SNOOZED, "2026-12-13T21:04:00")
                b.action(series, OccurrenceState.COMPLETED, "2026-12-13T08:05:00")
                left.synchronize(); right.synchronize()
                val expected = b.conflictViews().single().snapshot!!.expectation
                cloud.failRead = true
                try {
                    right.resolveConflict(id, keepLocal = true, expected = expected)
                    fail("Expected offline failure")
                } catch (_: IOException) {}
                assertEquals(1, b.conflictViews().size)
                assertEquals(1, b.syncDao().pending(10).size)
                assertEquals(OccurrenceState.COMPLETED.key, b.occurrenceDao().getById(id)?.state)
                cloud.failRead = false
                assertEquals(ConflictOutcome.RESOLVED,
                    right.resolveConflict(id, keepLocal = true, expected = expected).outcome)
                assertTrue(b.conflictViews().isEmpty())
            }
        }
    }

    @Test fun conflictSurvivesProcessRestartAndUnrelatedActionsStillSync() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                ReminderSyncEngine(a, cloud).synchronize()
                ReminderSyncEngine(b, cloud).synchronize()
                a.seed(); b.seed()
                ReminderSyncEngine(a, cloud).synchronize()
                ReminderSyncEngine(b, cloud).synchronize()
                val id = a.action(series, OccurrenceState.SNOOZED, "2026-12-13T21:04:00")
                b.action(series, OccurrenceState.COMPLETED, "2026-12-13T08:05:00")
                ReminderSyncEngine(a, cloud).synchronize()
                ReminderSyncEngine(b, cloud).synchronize()
                assertEquals(1, b.conflictViews().size)

                // A fresh engine (application restart) still sees the conflict.
                val recovered = ReminderSyncEngine(b, cloud)
                val pass = recovered.synchronize()
                assertEquals(1, pass.conflicts)
                assertEquals(1, b.conflictViews().size)

                // Another reminder action is not blocked by the unresolved one.
                val other = b.action(cats, OccurrenceState.MOVED, "2026-12-13T12:00:00")
                val unrelated = recovered.synchronize()
                assertTrue(unrelated.conflicts >= 1)
                assertEquals(1, unrelated.uploaded)
                val applied = ReminderSyncEngine(a, cloud).synchronize()
                assertEquals(0, applied.conflicts)
                assertEquals("2026-12-13T12:00:00", a.occurrenceDao().getById(other)?.effectiveLocal)
                assertEquals(OccurrenceState.COMPLETED.key, b.occurrenceDao().getById(id)?.state)
            }
        }
    }

    @Test fun alreadyUploadedActionConflictsWithSameCounterFromAnotherDevice() = runBlocking {
        database().useDatabase { db ->
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud)
            db.reminderDao().save(series)
            engine.synchronize()
            val id = db.action(series, OccurrenceState.SNOOZED, "2026-12-13T21:04:00")
            val uploaded = engine.synchronize()
            assertEquals(1, uploaded.uploaded)
            assertEquals(0, uploaded.conflicts)
            // Another device produced a different action with the same logical
            // counter and wins a plain revision comparison.
            val localDevice = requireNotNull(db.syncDao().clock()).deviceId
            val localRecord = requireNotNull(db.syncDao().record(ReminderSyncCollections.OCCURRENCES, id))
            val remoteDevice = localDevice + "-conflict"
            val remote = ReminderOccurrenceEntity(
                id = id, seriesId = series.id, originalSlot = requireNotNull(series.dueLocal),
                state = OccurrenceState.COMPLETED.key, effectiveLocal = "2026-12-13T08:05:00"
            )
            val envelope = SyncEnvelope(
                ReminderSyncCollections.OCCURRENCES,
                SyncChange(id, SyncRevision(localRecord.counter, remoteDevice), ReminderOccurrenceCodec.encode(remote))
            )
            cloud.objects[envelope.revision] = envelope
            val conflict = engine.synchronize()
            assertEquals(1, conflict.conflicts)
            assertEquals(OccurrenceState.SNOOZED.key, db.occurrenceDao().getById(id)?.state)
            assertEquals(1, db.conflictViews().size)
            val view = db.conflictViews().single()
            val result = engine.resolveConflict(id, keepLocal = true, expected = view.snapshot!!.expectation)
            assertEquals(ConflictOutcome.RESOLVED, result.outcome)
            assertTrue(db.conflictViews().isEmpty())
            assertEquals(OccurrenceState.SNOOZED.key, db.occurrenceDao().getById(id)?.state)
            assertEquals(SyncPassResult(0, 0, false), engine.synchronize())
        }
    }
}

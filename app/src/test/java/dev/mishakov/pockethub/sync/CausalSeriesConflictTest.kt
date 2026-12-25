package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import java.io.IOException
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CausalSeriesConflictTest {
    private val book = ReminderEntity(
        "book", "Книга", "2026-12-13T08:00:00", "daily", true, null, null
    )

    private suspend fun emitManualFixture(db: ReminderDatabase, scenario: String) {
        val output = System.getenv("REM002_MANUAL_OUTPUT")?.let { java.io.File(it) } ?: return
        val dao = db.syncDao()
        val writer = requireNotNull(dao.clock()).deviceId
        val rows = dao.records().filter { it.collection == ReminderSyncCollections.REMINDERS ||
            it.collection == ReminderSyncCollections.OCCURRENCES }.map { record ->
                SyncEnvelope(record.collection,SyncChange(record.recordId,SyncRevision(record.counter,record.deviceId),
                    record.payload,record.schemaVersion))
            }.sortedBy { it.revision }
        val snapshot = dev.mishakov.pockethub.sync.transport.ReminderSnapshot(
            "11111111-1111-4111-8111-111111111111",writer,1,rows,
            rows.groupBy { it.revision.deviceId }.mapValues { (_,rows) -> rows.maxOf { it.revision.counter } })
        val body = snapshot.encode()
        val file = java.io.File(output,scenario).apply { mkdirs() }.resolve(snapshot.key(body).name)
        file.writeText(body,Charsets.UTF_8)
        assertEquals(snapshot,dev.mishakov.pockethub.sync.transport.ReminderSnapshot.decode(snapshot.space,file.name,body))
        println("MANUAL-WIRE|$scenario|${file.name}|$body")
    }

    private fun restored(id: String) = "restore-" + dev.mishakov.pockethub.sync.transport.historyDigest("reminder-conflict-restore-v1\n$id")

    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), ReminderDatabase::class.java
    ).build()

    private suspend fun ReminderDatabase.use(block: suspend (ReminderDatabase) -> Unit) {
        try { block(this) } finally { close() }
    }

    private suspend fun ReminderDatabase.conflictViews() = loadSyncConflictViews(this)

    private class Cloud : SyncTransport {
        val objects = linkedMapOf<SyncRevision, SyncEnvelope>()
        override suspend fun readAll(): List<SyncEnvelope> = objects.values.reversed()
        override suspend fun verifyExisting(envelope: SyncEnvelope) {
            require(objects[envelope.revision] == envelope)
        }
        override suspend fun putImmutable(envelope: SyncEnvelope) {
            val previous = objects[envelope.revision]
            require(previous == null || previous == envelope)
            objects[envelope.revision] = envelope
        }
    }

    private suspend fun ReminderDatabase.action(
        series: ReminderEntity,
        state: OccurrenceState,
        effective: String?
    ): String {
        val slot = requireNotNull(ReminderDates.parseStorage(requireNotNull(series.dueLocal)))
        val id = ReminderOccurrenceIdentity.id(series.id, slot)
        val base = syncDao().record(ReminderSyncCollections.OCCURRENCES, id)
        val row = ReminderOccurrenceEntity(
            id = id, seriesId = series.id, originalSlot = requireNotNull(series.dueLocal),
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

    @Test fun independentBranchesWithDifferentCountersConflictAndKeepLocalResolves() = runBlocking {
        database().use { a ->
            database().use { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.reminderDao().save(book); b.reminderDao().save(book)
                left.synchronize(); right.synchronize(); left.synchronize(); right.synchronize()
                val id = b.action(book, OccurrenceState.SNOOZED, "2026-12-13T21:00:00")
                assertTrue(right.synchronize().uploaded >= 1)
                assertTrue(left.synchronize().applied >= 1)
                // A edits on top of the shared revision and uploads.
                a.action(book, OccurrenceState.SNOOZED, "2026-12-13T21:10:00")
                assertTrue(left.synchronize().uploaded >= 1)
                // B independently acts on the same origin before seeing A.
                b.action(book, OccurrenceState.MOVED, "2026-12-13T22:00:00")
                val conflict = right.synchronize()
                assertEquals(1, conflict.conflicts)
                assertEquals(0, conflict.uploaded)
                assertEquals("2026-12-13T22:00:00", b.occurrenceDao().getById(id)?.effectiveLocal)
                assertTrue(b.conflictViews().any { it.kind == ConflictKind.OCCURRENCE })
                val view = b.conflictViews().first { it.snapshot!!.recordId == id }
                val resolved = right.resolveConflict(id, keepLocal = true, expected = view.snapshot!!.expectation)
                assertEquals(ConflictOutcome.RESOLVED, resolved.outcome)
                assertEquals(1, resolved.pass?.uploaded)
                assertTrue(left.synchronize().applied >= 1)
                assertEquals("2026-12-13T22:00:00", a.occurrenceDao().getById(id)?.effectiveLocal)
            }
        }
    }

    @Test fun sequentialActionsNeverConflict() = runBlocking {
        database().use { a ->
            database().use { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.reminderDao().save(book); b.reminderDao().save(book)
                left.synchronize(); right.synchronize(); left.synchronize(); right.synchronize()
                val id = a.action(book, OccurrenceState.SNOOZED, "2026-12-13T21:00:00")
                left.synchronize(); right.synchronize()
                b.action(book, OccurrenceState.MOVED, "2026-12-13T22:00:00")
                assertEquals(0, right.synchronize().conflicts)
                left.synchronize()
                assertEquals("2026-12-13T22:00:00", a.occurrenceDao().getById(id)?.effectiveLocal)
                a.action(book, OccurrenceState.SNOOZED, "2026-12-13T22:30:00")
                assertEquals(0, left.synchronize().conflicts)
                assertEquals(0, right.synchronize().conflicts)
                assertEquals("2026-12-13T22:30:00", b.occurrenceDao().getById(id)?.effectiveLocal)
                assertEquals(SyncPassResult(0, 0, false, 0), left.synchronize())
                assertEquals(SyncPassResult(0, 0, false, 0), right.synchronize())
            }
        }
    }

    @Test fun threeDevicesConvergeAfterAnExplicitDecision() = runBlocking {
        database().use { a ->
            database().use { b ->
                database().use { c ->
                    val cloud = Cloud()
                    val left = ReminderSyncEngine(a, cloud)
                    val right = ReminderSyncEngine(b, cloud)
                    val third = ReminderSyncEngine(c, cloud)
                    a.reminderDao().save(book); b.reminderDao().save(book); c.reminderDao().save(book)
                    left.synchronize(); right.synchronize(); third.synchronize()
                    left.synchronize(); right.synchronize()
                    val noConflict = third.synchronize()
                    assertTrue("initial convergence: ${noConflict.conflicts}", noConflict.conflicts == 0)
                    val id = a.action(book, OccurrenceState.SNOOZED, "2026-12-13T21:00:00")
                    left.synchronize(); right.synchronize(); third.synchronize()
                    // B and C act on the same origin without seeing each other.
                    b.action(book, OccurrenceState.COMPLETED, "2026-12-13T08:05:00")
                    c.action(book, OccurrenceState.SKIPPED, null)
                    // B uploads first; C then conflicts with B's chosen action.
                    assertEquals("b upload", 0, right.synchronize().conflicts)
                    assertTrue("c conflict", third.synchronize().conflicts >= 1)
                    val cView = c.conflictViews().firstOrNull { it.snapshot?.recordId == id }
                    assertNotNull("c occurrence conflict", cView)
                    assertEquals(ConflictOutcome.RESOLVED,
                        third.resolveConflict(id, false, cView!!.snapshot!!.expectation).outcome)
                    assertEquals("b after c", 0, right.synchronize().conflicts)
                    left.synchronize()
                    assertEquals(OccurrenceState.COMPLETED.key, a.occurrenceDao().getById(id)?.state)
                    assertEquals(OccurrenceState.COMPLETED.key, b.occurrenceDao().getById(id)?.state)
                    assertEquals(OccurrenceState.COMPLETED.key, c.occurrenceDao().getById(id)?.state)
                }
            }
        }
    }

    private suspend fun ReminderDatabase.seriesWithHistory(): Pair<String, String> {
        reminderDao().save(book)
        // Must be a valid scheduled slot after the anchor, otherwise peers
        // legitimately retire it instead of keeping the history.
        val slot = requireNotNull(ReminderDates.parseStorage(requireNotNull(book.dueLocal))).plusDays(1)
        val closed = ReminderOccurrenceEntity(
            id = ReminderOccurrenceIdentity.id(book.id, slot), seriesId = book.id,
            originalSlot = ReminderDates.formatStorage(slot), state = OccurrenceState.COMPLETED.key,
            effectiveLocal = ReminderDates.formatStorage(slot.plusMinutes(5))
        )
        occurrenceDao().save(closed)
        return closed.id to closed.id
    }

    @Test fun remoteScheduleChangeWithAnOpenOccurrenceConflictsAndCanBeResolved() = runBlocking {
        database().use { a ->
            database().use { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.reminderDao().save(book); b.reminderDao().save(book)
                left.synchronize(); right.synchronize(); left.synchronize(); right.synchronize()
                val id = a.action(book, OccurrenceState.SNOOZED, "2026-12-13T21:00:00")
                left.synchronize(); right.synchronize()
                val changed = book.copy(dueLocal = "2026-12-14T09:00:00", repeat = "weekly")
                SyncJournal(b).recordLocal(ReminderSyncCollections.REMINDERS, book.id, stampFields = true) {
                    b.reminderDao().save(changed)
                    ReminderSyncCodec.encode(changed)
                }
                assertEquals("right upload", 1, right.synchronize().uploaded)
                val weeklyUploaded = cloud.objects.values
                    .filter { it.collection == ReminderSyncCollections.REMINDERS && it.change.recordId == book.id }
                    .maxBy { it.revision }.change.payload
                assertEquals("uploaded weekly", "weekly", ReminderSyncCodec.decode(book.id, requireNotNull(weeklyUploaded)).repeat)
                val conflict = left.synchronize()
                assertTrue("schedule conflict: ${conflict.conflicts} local=${a.reminderDao().getById(book.id)?.repeat}/" +
                    "${a.reminderDao().getById(book.id)?.dueLocal} open=${a.occurrenceDao().getForSeries(book.id).size} " +
                    "series=${a.syncDao().seriesConflicts().map { it.recordId }}",
                    conflict.conflicts >= 1)
                assertEquals("local schedule", "2026-12-13T08:00:00", a.reminderDao().getById(book.id)?.dueLocal)
                assertEquals("local occurrence", "2026-12-13T21:00:00", a.occurrenceDao().getById(id)?.effectiveLocal)
                val view = a.conflictViews().firstOrNull { it.kind == ConflictKind.SERIES }
                assertNotNull("series conflict view", view)
                val kept = left.resolveSeriesConflict(book.id, true, view!!.series!!)
                assertEquals("keep outcome ${kept.outcome}", ConflictOutcome.RESOLVED, kept.outcome)
                assertEquals("kept schedule", "2026-12-13T08:00:00", a.reminderDao().getById(book.id)?.dueLocal)
                assertEquals("kept occurrence", "2026-12-13T21:00:00", a.occurrenceDao().getById(id)?.effectiveLocal)
                assertTrue("conflict cleared", a.conflictViews().isEmpty())
                val uploaded = cloud.objects.values
                    .filter { it.collection == ReminderSyncCollections.REMINDERS && it.change.recordId == book.id }
                    .maxBy { it.revision }.change.payload
                assertEquals("uploaded schedule", "daily", ReminderSyncCodec.decode(book.id, requireNotNull(uploaded)).repeat)
            }
        }
    }

    @Test fun acceptingTheCloudScheduleKeepsHistoryAndRetiresTheOpenOccurrence() = runBlocking {
        database().use { a ->
            database().use { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.reminderDao().save(book); b.reminderDao().save(book)
                left.synchronize(); right.synchronize(); left.synchronize(); right.synchronize()
                val history = a.seriesWithHistory() // keeps a closed occurrence row
                // A pending snooze protects the schedule on the PC side.
                val id = a.action(book, OccurrenceState.SNOOZED, "2026-12-13T21:00:00")
                left.synchronize(); right.synchronize()
                val changed = book.copy(dueLocal = "2026-12-14T09:00:00", repeat = "weekly")
                SyncJournal(b).recordLocal(ReminderSyncCollections.REMINDERS, book.id, stampFields = true) {
                    b.reminderDao().save(changed)
                    ReminderSyncCodec.encode(changed)
                }
                right.synchronize()
                assertTrue("accept schedule conflict", left.synchronize().conflicts >= 1)
                val view = a.conflictViews().firstOrNull { it.kind == ConflictKind.SERIES }
                assertNotNull("accept series view", view)
                assertEquals(ConflictOutcome.RESOLVED,
                    left.resolveSeriesConflict(book.id, false, view!!.series!!).outcome)
                assertEquals("2026-12-14T09:00:00", a.reminderDao().getById(book.id)?.dueLocal)
                assertEquals(OccurrenceState.SKIPPED,a.occurrenceDao().getById(id)?.stateValue())
                assertNotNull("closed history", a.occurrenceDao().getById(history.first))
            }
        }
    }

    @Test fun rejectingARemoteDeletionRestoresDeterministicSynchronizedSuccessor() = runBlocking {
        database().use { a ->
            database().use { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.reminderDao().save(book); b.reminderDao().save(book)
                left.synchronize(); right.synchronize(); left.synchronize(); right.synchronize()
                a.seriesWithHistory()
                left.synchronize()
                SyncJournal(b).recordLocal(ReminderSyncCollections.REMINDERS, book.id) {
                    b.reminderDao().delete(book.id)
                    null
                }
                // This sender has not seen the completion. Simulate the old
                // client or an upload that already passed its inventory check.
                val deletion = b.syncDao().pending(10).single()
                assertEquals(0, right.synchronize().uploaded)
                cloud.putImmutable(deletion.toEnvelope())
                assertTrue("deletion conflict", left.synchronize().conflicts >= 1)
                val view = a.conflictViews().firstOrNull { it.kind == ConflictKind.SERIES }
                assertNotNull("deletion series view", view)
                assertEquals(ConflictOutcome.RESOLVED,
                    left.resolveSeriesConflict(book.id, true, view!!.series!!).outcome)
                assertNull(a.reminderDao().getById(book.id))
                assertFalse(requireNotNull(a.reminderDao().getById(restored(book.id))).syncLocalOnly)
                val quiet = left.synchronize()
                assertEquals("quiet conflicts ${quiet.conflicts} ${a.conflictViews().map { it.kind }} " +
                    "records=${a.syncDao().conflicts().map { it.recordId }} " +
                    "successor=${a.reminderDao().getById(restored(book.id))?.id}",
                    0, quiet.conflicts)
                assertEquals(0, quiet.uploaded)
                assertEquals(restored(book.id),a.reminderDao().getById(restored(book.id))?.id)
                assertTrue(cloud.objects.values.any { it.collection == ReminderSyncCollections.REMINDERS && it.change.recordId == restored(book.id) && it.change.payload != null })
                emitManualFixture(a,"restore-root")
            }
        }
    }

    @Test fun deletionOutranksAHigherLiveRevisionForBothChoices() = runBlocking {
        for (keep in listOf(true, false)) {
            database().use { db ->
                val cloud = Cloud()
                val engine = ReminderSyncEngine(db, cloud)
                val history = db.seriesWithHistory().first
                engine.synchronize()
                val collection = ReminderSyncCollections.REMINDERS
                val deletion = SyncRevision(10L, "pc")
                cloud.putImmutable(SyncEnvelope(collection, SyncChange(book.id, deletion, null)))
                cloud.putImmutable(SyncEnvelope(collection, SyncChange(
                    book.id, SyncRevision(15L, "tablet"), ReminderSyncCodec.encode(book.copy(title = "Правка"))
                )))
                engine.synchronize()
                val snapshot = requireNotNull(db.conflictViews().single { it.kind == ConflictKind.SERIES }.series)
                assertEquals(deletion, snapshot.remoteRevision)
                assertFalse(db.conflictViews().single { it.kind == ConflictKind.SERIES }.deletionBlocked)
                assertEquals(ConflictOutcome.RESOLVED,
                    engine.resolveSeriesConflict(book.id, keep, snapshot).outcome)
                assertEquals(0, engine.synchronize().conflicts)
                if (keep) {
                    assertNull(db.reminderDao().getById(book.id))
                    assertFalse(requireNotNull(db.reminderDao().getById(restored(book.id))).syncLocalOnly)
                    assertNull(db.occurrenceDao().getById(history))
                    assertTrue(db.occurrenceDao().getForSeries(restored(book.id)).any { it.stateValue() == OccurrenceState.COMPLETED })
                } else {
                    assertNull(db.reminderDao().getById(book.id))
                    assertNull(db.occurrenceDao().getById(history))
                }
            }
        }
    }

    // The old editor called repository.delete directly. Its v1 deletion includes
    // both the series and the occurrence, even when the user had completed it.
    @Test fun legacyDeleteWithChildTombstoneCannotEraseDownloadedCompletion() = runBlocking {
        database().use { old ->
            database().use { phone ->
                val cloud = Cloud()
                val sender = ReminderSyncEngine(old, cloud)
                val receiver = ReminderSyncEngine(phone, cloud)
                old.reminderDao().save(book)
                val id = old.seriesWithHistory().first
                sender.synchronize()
                receiver.synchronize()
                val completion = requireNotNull(phone.occurrenceDao().getById(id))
                assertEquals(OccurrenceState.COMPLETED, completion.stateValue())

                ReminderRepository(old).delete(book.id)
                val pending = old.syncDao().pending(Int.MAX_VALUE)
                assertEquals(listOf(book.id, id), pending.map { it.recordId })
                assertTrue(pending.all { it.payload == null })
                // Legacy v1 did not mark an explicit confirmation.
                for (row in pending) {
                    val proof = row.deletionOrigin()
                    assertEquals(1, old.syncDao().deleteRecord(proof.collection, proof.recordId))
                }
                assertEquals(0, sender.synchronize().uploaded)
                assertEquals(pending, old.syncDao().pending(Int.MAX_VALUE))
                // The legacy sender did publish these exact two objects.
                pending.forEach { cloud.putImmutable(it.toEnvelope()) }
                assertTrue(receiver.synchronize().conflicts >= 1)
                val view = phone.conflictViews().single { it.kind == ConflictKind.SERIES }
                assertFalse(view.deletionBlocked)
                assertEquals(completion, phone.occurrenceDao().getById(id))
                assertEquals(ConflictOutcome.RESOLVED,
                    receiver.resolveSeriesConflict(book.id, true, requireNotNull(view.series)).outcome)
                repeat(2) {
                    val replay = receiver.synchronize()
                    assertEquals(0, replay.uploaded)
                    assertEquals(0, replay.conflicts)
                    assertNull(phone.occurrenceDao().getById(id))
                    val recovered = phone.occurrenceDao().getForSeries(restored(book.id)).single()
                    assertEquals(completion.state,recovered.state)
                    assertEquals(completion.originalSlot,recovered.originalSlot)
                    assertFalse(requireNotNull(phone.reminderDao().getById(restored(book.id))).syncLocalOnly)
                }
                sender.synchronize()
                assertNull(old.reminderDao().getById(book.id))
                assertNull(old.occurrenceDao().getById(id))
            }
        }
    }

    @Test fun remoteDeleteProtectsDeviceLocalDeliveryWithoutOccurrenceRows() = runBlocking {
        database().use { db ->
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud)
            db.reminderDao().save(book)
            engine.synchronize()
            db.reminderDao().save(book.copy(lastHandledLocal = requireNotNull(book.dueLocal)))
            cloud.putImmutable(SyncEnvelope(ReminderSyncCollections.REMINDERS,
                SyncChange(book.id, SyncRevision(100, "pc"), null)))
            assertEquals(1, engine.synchronize().conflicts)
            val view = db.conflictViews().single()
            assertFalse(view.deletionBlocked)
            assertEquals(requireNotNull(book.dueLocal), db.reminderDao().getById(book.id)?.lastHandledLocal)
            assertEquals(ConflictOutcome.RESOLVED, engine.resolveSeriesConflict(book.id, true, requireNotNull(view.series)).outcome)
            assertNull(db.reminderDao().getById(book.id))
            assertFalse(requireNotNull(db.reminderDao().getById(restored(book.id))).syncLocalOnly)
        }
    }

    @Test fun pendingRenamePreservesCloudScheduleIdentityAndRejectsAnOldDialog() = runBlocking {
        database().use { db ->
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud)
            db.reminderDao().save(book)
            engine.synchronize()
            val collection = ReminderSyncCollections.REMINDERS
            val base = cloud.objects.values.single { it.collection == collection }.change
            val schedule = book.copy(dueLocal = "2026-12-14T09:00:00", repeat = "weekly")
            val revision = SyncRevision(base.revision.counter + 1, "pc")
            cloud.putImmutable(SyncEnvelope(collection,
                SeriesFieldMerge.stamp(SyncChange(book.id, revision, ReminderSyncCodec.encode(schedule)), base)))
            db.action(book, OccurrenceState.SNOOZED, "2026-12-13T21:00:00")
            suspend fun rename(title: String) {
                val renamed = book.copy(title = title)
                val change = SyncJournal(db).recordLocal(collection, book.id, stampFields = true) {
                    db.reminderDao().save(renamed)
                    ReminderSyncCodec.encode(renamed)
                }
                assertTrue(change.revision > revision)
                engine.synchronize()
            }
            rename("Первое название")
            val old = requireNotNull(db.conflictViews().single { it.kind == ConflictKind.SERIES }.series)
            assertEquals(revision, old.remoteRevision)
            rename("Новое название")
            assertEquals(ConflictOutcome.STALE, engine.resolveSeriesConflict(book.id, false, old).outcome)
            assertEquals(requireNotNull(book.dueLocal), db.reminderDao().getById(book.id)?.dueLocal)
            val fresh = requireNotNull(db.conflictViews().single { it.kind == ConflictKind.SERIES }.series)
            assertEquals(revision, fresh.remoteRevision)
            assertEquals(ConflictOutcome.RESOLVED, engine.resolveSeriesConflict(book.id, false, fresh).outcome)
            assertEquals(schedule.dueLocal, db.reminderDao().getById(book.id)?.dueLocal)
            assertEquals("Новое название", db.reminderDao().getById(book.id)?.title)
        }
    }

    @Test fun reconnectRetainsRecoveredSeriesAndItsHistoryWithUnrelatedReminders() = runBlocking {
        database().use { db ->
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud)
            val history = db.seriesWithHistory().first
            engine.synchronize()
            val series = ReminderSyncCollections.REMINDERS
            cloud.putImmutable(SyncEnvelope(series, SyncChange(book.id, SyncRevision(20L, "pc"), null)))
            engine.synchronize()
            val conflict = requireNotNull(db.conflictViews().single { it.kind == ConflictKind.SERIES }.series)
            assertEquals(ConflictOutcome.RESOLVED, engine.resolveSeriesConflict(book.id, true, conflict).outcome)
            // Disconnect drops the old space's journal, but the recovered record is a normal synchronized reminder.
            val dao = db.syncDao()
            assertTrue(dao.pending(1).isEmpty())
            dao.forgetRecords()
            dao.forgetClock()
            val other = book.copy(id = "other", title = "Прогулка")
            db.reminderDao().save(other)
            val empty = ReminderSyncEngine(db, Cloud()).prepareFirstSync()
            assertEquals(2, empty.remindersToUpload)
            assertEquals(1, empty.occurrencesToUpload)
            val preview = engine.prepareFirstSync()
            assertTrue(preview.conflicts.isEmpty())
            assertEquals(1, preview.remindersToUpload)
            // Cloud retains the old terminal as immutable journal evidence;
            // first-sync preview counts that one remote fact, not a new open item.
            assertEquals(1, preview.occurrencesToDownload)
            assertEquals(0, preview.occurrencesToUpload)
            val beforeReconnect = cloud.objects.toMap()
            val successorId = restored(book.id)
            val successorOccurrence = db.occurrenceDao().getForSeries(successorId).single()
            val pass = engine.confirmFirstSync(preview)
            // Dropping the old journal deliberately bootstraps all local
            // synchronizable records on reconnect. The recovered root and its
            // one completed child are normal records, no longer local-only.
            assertEquals(3, pass.uploaded)
            assertEquals(0, pass.conflicts)
            assertTrue(beforeReconnect.all { (revision,row) -> cloud.objects[revision] == row })
            val fresh = cloud.objects.filterKeys { it !in beforeReconnect }.values
            assertEquals(setOf(other.id, successorId, successorOccurrence.id),fresh.map { it.change.recordId }.toSet())
            assertTrue(fresh.all { it.change.payload != null })
            assertEquals(OccurrenceState.COMPLETED,ReminderOccurrenceCodec.decode(successorOccurrence.id,
                requireNotNull(fresh.single { it.change.recordId == successorOccurrence.id }.change.payload)).stateValue())
            assertNull(db.reminderDao().getById(book.id))
            assertFalse(requireNotNull(db.reminderDao().getById(successorId)).syncLocalOnly)
            assertNull(db.occurrenceDao().getById(history))
            assertEquals(OccurrenceState.COMPLETED,ReminderOccurrenceCodec.decode(history,
                requireNotNull(db.syncDao().record(ReminderSyncCollections.OCCURRENCES,history)?.payload)).stateValue())
            assertEquals(OccurrenceState.COMPLETED,db.occurrenceDao().getForSeries(successorId).single().stateValue())
            assertEquals(setOf(other.id,successorId),db.reminderDao().getAllForBackup().map { it.id }.toSet())
            // First readback of the freshly bootstrapped immutable revisions
            // can converge their metadata. No further write or visible
            // change may occur, and subsequent passes must be quiescent.
            val stableCloud = cloud.objects.toMap()
            val stableReminders = db.reminderDao().getAllForBackup()
            val stableOccurrences = db.occurrenceDao().getForSeries(successorId)
            val readback = engine.synchronize()
            assertEquals(0,readback.uploaded)
            assertEquals(0,readback.conflicts)
            assertFalse(readback.morePending)
            assertTrue(readback.applied in 0..1)
            repeat(2) { assertEquals(SyncPassResult(0,0,false),engine.synchronize()) }
            assertEquals(stableCloud,cloud.objects)
            assertEquals(stableReminders,db.reminderDao().getAllForBackup())
            assertEquals(stableOccurrences,db.occurrenceDao().getForSeries(successorId))
            assertTrue(db.syncDao().pending(10).isEmpty())
        }
    }

    @Test fun legacyAndEnrichedOccurrencePayloadsStayStrict() {
        val slot = requireNotNull(ReminderDates.parseStorage(requireNotNull(book.dueLocal)))
        val id = ReminderOccurrenceIdentity.id(book.id, slot)
        val legacy = """{"id":"$id","seriesId":"${book.id}","originalSlot":"${requireNotNull(book.dueLocal)}","state":"skipped","effectiveLocal":null}"""
        val decoded = ReminderOccurrenceCodec.decode(id, legacy)
        assertNull(decoded.baseCounter)
        assertNull(decoded.changedLocal)
        val enriched = ReminderOccurrenceCodec.decode(id,
            """{"id":"$id","seriesId":"${book.id}","originalSlot":"${requireNotNull(book.dueLocal)}","state":"snoozed","effectiveLocal":"2026-12-13T21:04:00","baseCounter":"5","baseDevice":"pc","changedLocal":"2026-12-13T21:04:00"}"""
        )
        assertEquals(5L, enriched.baseCounter)
        assertEquals("pc", enriched.baseDevice)
        assertEquals("2026-12-13T21:04:00", enriched.changedLocal)
        try {
            ReminderOccurrenceCodec.decode(id, enriched.let { ReminderOccurrenceCodec.encode(it) }
                .replace("\"state\"", "\"future\":\"1\",\"state\""))
            throw AssertionError("Unknown action field was accepted")
        } catch (_: IllegalArgumentException) {}
        try {
            ReminderOccurrenceCodec.decode(id,
                """{"id":"$id","seriesId":"${book.id}","originalSlot":"${requireNotNull(book.dueLocal)}","state":"snoozed","effectiveLocal":"2026-12-13T21:04:00","baseCounter":5,"baseDevice":"pc"}"""
            )
            throw AssertionError("Non-text origin counter was accepted")
        } catch (_: IllegalArgumentException) {}
    }
    @Test fun invalidOldSlotExplicitOpenChoiceCreatesOneDeterministicOverdueSuccessor() = runBlocking {
        for (keep in listOf(true,false)) {
            database().use { db ->
                val now = LocalDateTime.now().withSecond(0).withNano(0)
                val oldSlot = now.minusDays(1)
                val currentRoot = book.copy(dueLocal = ReminderDates.formatStorage(now.plusDays(2)),repeat = "once")
                ReminderRepository(db).save(currentRoot)
                val id = ReminderOccurrenceIdentity.id(book.id,oldSlot)
                val local = ReminderOccurrenceEntity(id,book.id,ReminderDates.formatStorage(oldSlot),"moved",
                    ReminderDates.formatStorage(now.minusMinutes(20)),deliveredLocal = ReminderDates.formatStorage(now.minusMinutes(20)))
                val mine = SyncJournal(db).recordLocal(ReminderSyncCollections.OCCURRENCES,id) {
                    db.occurrenceDao().save(local); ReminderOccurrenceCodec.encode(local)
                }
                val cloud = local.copy(state = "snoozed",effectiveLocal = ReminderDates.formatStorage(now.minusMinutes(10)),deliveredLocal = null)
                val remote = SyncEnvelope(ReminderSyncCollections.OCCURRENCES,SyncChange(id,SyncRevision(100,"peer"),ReminderOccurrenceCodec.encode(cloud)))
                val conflict = SyncConflictSnapshot(id,requireNotNull(mine.payload),mine.revision.counter,mine.revision.deviceId,
                    remote.change.payload,remote.revision.counter,remote.revision.deviceId,System.currentTimeMillis())
                db.syncDao().saveRecord(SyncRecordEntity(ReminderSyncCollections.LOCAL_CONFLICT,id,
                    remote.revision.counter,remote.revision.deviceId,SyncConflictCodec.encode(conflict),1))
                val successorId = "restore-slot-" + dev.mishakov.pockethub.sync.transport.historyDigest("reminder-conflict-restore-slot-v1\n$id")
                val inventory = mapOf(remote.revision to remote)
                val store = ReminderSyncStore(db)
                val incompatible = currentRoot.copy(id = successorId,title = "Другая сохранённая запись")
                db.reminderDao().save(incompatible)
                val savedBefore = db.syncDao().pending(Int.MAX_VALUE)
                assertEquals(ConflictOutcome.STALE,store.resolveOccurrenceConflict(inventory,id,keep,conflict.expectation).outcome)
                assertEquals(savedBefore,db.syncDao().pending(Int.MAX_VALUE))
                assertEquals(incompatible,db.reminderDao().getById(successorId))
                db.reminderDao().delete(successorId)
                assertEquals(ConflictOutcome.RESOLVED,store.resolveOccurrenceConflict(inventory,id,keep,conflict.expectation).outcome)
                assertEquals(currentRoot,db.reminderDao().getById(book.id))
                assertEquals("skipped",db.occurrenceDao().getById(id)?.state)
                val due = if (keep) local.effectiveLocal else cloud.effectiveLocal
                val successor = requireNotNull(db.reminderDao().getById(successorId))
                assertEquals(due,successor.dueLocal)
                assertEquals("once",successor.repeat)
                assertTrue(successor.explicitlyActive)
                val action = db.occurrenceDao().getForSeries(successorId).single()
                assertEquals(due,action.originalSlot)
                assertEquals(due,action.effectiveLocal)
                assertEquals(due,action.deliveredLocal)
                assertTrue(action.stateValue()!!.isDeliverable)
                assertEquals(if (keep) "moved" else "snoozed",action.state)
                assertEquals(ConflictOutcome.MISSING,store.resolveOccurrenceConflict(inventory,id,keep,conflict.expectation).outcome)
                assertEquals(1,db.reminderDao().getAllForBackup().count { it.id == successorId })
                emitManualFixture(db,if (keep) "restore-slot-local" else "restore-slot-cloud")
                // The receiving peer applies the identical deterministic
                // successor payload; overdue open action must not ring again.
                database().use { peer ->
                    val rows = db.syncDao().pending(Int.MAX_VALUE).filter { it.recordId == successorId || it.recordId == action.id }
                    val rootEnvelope = rows.single { it.recordId == successorId }.toEnvelope()
                    val slotEnvelope = rows.single { it.recordId == action.id }.toEnvelope()
                    val receiving = ReminderSyncStore(peer)
                    receiving.applyRemote(rootEnvelope.change)
                    receiving.applyOccurrenceRemote(slotEnvelope.change)
                    val remoteAction = requireNotNull(peer.occurrenceDao().getById(action.id))
                    assertEquals(due,remoteAction.deliveredLocal)
                    assertEquals(due,remoteAction.effectiveLocal)
                    assertTrue(remoteAction.stateValue()!!.isDeliverable)
                }
            }
        }
    }

}

package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderSyncEngineTest {
    private val item = ReminderEntity("r1", "Test", "2026-12-10T09:00:00", "daily", true, null, null)
    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), ReminderDatabase::class.java
    ).build()

    private suspend fun ReminderDatabase.useDatabase(block: suspend (ReminderDatabase) -> Unit) {
        try { block(this) } finally { close() }
    }

    private class Cloud : SyncTransport {
        val objects = linkedMapOf<SyncRevision, SyncEnvelope>()
        var failRead = false
        var loseReceipt = false
        var extra: List<SyncEnvelope> = emptyList()
        var uploads = 0
        var afterListing: () -> Unit = {}
        var afterVerification: () -> Unit = {}
        var verificationFailure: IOException? = null

        override suspend fun readAll(): List<SyncEnvelope> {
            if (failRead) throw IOException("Offline")
            return (objects.values.reversed() + extra).also { afterListing() }
        }

        override suspend fun verifyExisting(envelope: SyncEnvelope) {
            verificationFailure?.let { throw it }
            require(objects[envelope.revision] == envelope) { "Conflicting immutable object" }
            afterVerification()
        }

        override suspend fun putImmutable(envelope: SyncEnvelope) {
            uploads++
            val previous = objects[envelope.revision]
            require(previous == null || previous == envelope)
            objects[envelope.revision] = envelope
            if (loseReceipt) throw IOException("Receipt lost")
        }
    }

    @Test fun windowsActionsReplaceDeliveredDefaultsWithoutMovingTomorrow() = runBlocking {
        database().useDatabase { db ->
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud)
            val book = item.copy(id = "book", dueLocal = "2026-12-13T08:00:00", lastHandledLocal = "2026-12-13T08:00:00")
            val cats = item.copy(id = "cats", dueLocal = "2026-12-13T10:30:00", lastHandledLocal = "2026-12-13T10:30:00")
            db.reminderDao().save(book)
            db.reminderDao().save(cats)
            engine.synchronize()
            fun pc(series: ReminderEntity, state: String, time: String, counter: Long): String {
                val slot = requireNotNull(ReminderDates.parseStorage(requireNotNull(series.dueLocal)))
                val id = ReminderOccurrenceIdentity.id(series.id, slot)
                val json = """{"id":"$id","seriesId":"${series.id}","originalSlot":"${requireNotNull(series.dueLocal)}","state":"$state","effectiveLocal":"$time"}"""
                val revision = SyncRevision(counter, "pc")
                cloud.objects[revision] = SyncEnvelope(ReminderSyncCollections.OCCURRENCES, SyncChange(id, revision, json))
                return id
            }
            val id = pc(book, "snoozed", "2026-12-13T21:04:00", 20)
            pc(cats, "completed", requireNotNull(cats.dueLocal), 21)
            assertEquals(SyncPassResult(2, 0, false), engine.synchronize())
            val actionsForAgenda = db.occurrenceDao().getAll()
            fun agenda(day: Int) = dev.mishakov.pockethub.ui.home.homeAgenda(
                listOf(book, cats), actionsForAgenda,
                java.time.ZonedDateTime.parse("2026-12-${day}T18:20:00+07:00")
            )
            val today = agenda(13)
            assertTrue(today.today.none { it.item.id == cats.id })
            assertEquals("21:04", today.today.single().time.toLocalTime().toString())
            assertEquals("21:04", agenda(14).today.first().time.toLocalTime().toString())
            assertEquals("08:00", agenda(14).today.first { it.slot.toLocalDate().dayOfMonth == 14 }.time.toLocalTime().toString())
            assertEquals(book, db.reminderDao().getById(book.id))
            assertEquals(SyncPassResult(0, 0, false), engine.synchronize())
            val current = requireNotNull(db.occurrenceDao().getById(id))
            suspend fun edit(time: String) {
                val base = db.syncDao().record(ReminderSyncCollections.OCCURRENCES, id)
                val row = current.copy(
                    effectiveLocal = time,
                    baseCounter = base?.counter,
                    baseDevice = base?.deviceId,
                    changedLocal = ReminderDates.formatStorage(java.time.LocalDateTime.now())
                )
                SyncJournal(db).recordLocal(ReminderSyncCollections.OCCURRENCES, id) {
                    db.occurrenceDao().save(row)
                    ReminderOccurrenceCodec.encode(row)
                }
            }
            edit("2026-12-13T21:14:00")
            assertEquals(SyncPassResult(0, 1, false), engine.synchronize())
            edit("2026-12-13T21:24:00")
            pc(book, "completed", "2026-12-13T21:14:00", 100)
            pc(cats, "moved", "2026-12-13T22:00:00", 101)
            assertEquals(SyncPassResult(1, 0, false, 1), engine.synchronize())
            assertEquals("2026-12-13T21:24:00", db.occurrenceDao().getById(id)?.effectiveLocal)
            assertEquals(id, db.syncDao().pending(10).single().recordId)
            assertEquals(SyncPassResult(0, 0, false, 1), engine.synchronize())
        }
    }

    @Test fun twoDevicesBootstrapEditDeleteAndReplayWithoutEcho() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                a.reminderDao().save(item) // Legacy row, not journaled yet.
                assertEquals(1, left.synchronize().uploaded)
                assertEquals(1, right.synchronize().applied)
                assertEquals(item, b.reminderDao().getById(item.id))
                ReminderRepository(b).save(item.copy(title = "Edited"))
                assertEquals(1, right.synchronize().uploaded)
                assertEquals(1, left.synchronize().applied)
                assertEquals("Edited", a.reminderDao().getById(item.id)?.title)
                ReminderRepository(a).delete(item.id)
                left.synchronize()
                // v1 has no acknowledgement proving A saw B's rename before
                // deletion. Confirm the choice on the editing device.
                assertEquals(1, right.synchronize().conflicts)
                val view = loadSyncConflictViews(b).single { it.kind == ConflictKind.SERIES }
                assertEquals("Edited", b.reminderDao().getById(item.id)?.title)
                assertEquals(ConflictOutcome.RESOLVED,
                    right.resolveSeriesConflict(item.id, false, view.series!!).outcome)
                assertNull(b.reminderDao().getById(item.id))
                assertEquals(SyncPassResult(0, 0, false), right.synchronize())
                assertEquals(3, cloud.objects.size)
                assertTrue(b.syncDao().pending(10).isEmpty())
                database().useDatabase { recovered ->
                    ReminderSyncEngine(recovered, cloud).synchronize()
                    assertNull(recovered.reminderDao().getById(item.id))
                    assertNotNull(recovered.syncDao().record(ReminderSyncCollections.REMINDERS, item.id))
                }
            }
        }
    }

    @Test fun offlineTitleScheduleAndEnableMergeWithoutEcho() = runBlocking {
        for (leftFirst in listOf(true, false)) {
            database().useDatabase { a ->
                database().useDatabase { b ->
                    val cloud = Cloud()
                    val left = ReminderSyncEngine(a, cloud)
                    val right = ReminderSyncEngine(b, cloud)
                    ReminderRepository(a).save(item)
                    left.synchronize()
                    right.synchronize()
                    ReminderRepository(a).save(item.copy(title = "New title"))
                    ReminderRepository(b).save(item.copy(dueLocal = "2026-12-10T10:00:00"))
                    ReminderRepository(b).setActive(item.id, false)
                    if (leftFirst) { left.synchronize(); right.synchronize() }
                    else { right.synchronize(); left.synchronize() }
                    left.synchronize()
                    right.synchronize()
                    val expected = item.copy(title = "New title", dueLocal = "2026-12-10T10:00:00",
                        active = false, explicitlyActive = false)
                    assertEquals(expected, a.reminderDao().getById(item.id))
                    assertEquals(expected, b.reminderDao().getById(item.id))
                    assertEquals(SyncPassResult(0, 0, false), left.synchronize())
                    assertEquals(SyncPassResult(0, 0, false), right.synchronize())
                    ReminderRepository(a).setActive(item.id, true)
                    left.synchronize()
                    right.synchronize()
                    assertTrue(b.reminderDao().getById(item.id)!!.explicitlyActive)
                }
            }
        }
    }

    @Test fun favoriteRoundTripAgainstLegacyAndConcurrentRename() = runBlocking {
        val cloud = Cloud()
        database().useDatabase { a ->
            database().useDatabase { b ->
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                val repo = ReminderRepository(a)
                repo.save(item)
                left.synchronize()
                right.synchronize()
                repo.setFavorite(item.id, true)
                ReminderRepository(b).save(item.copy(title = "Other device"))
                left.synchronize()
                right.synchronize()
                left.synchronize()
                val expected = item.copy(title = "Other device", favorite = true)
                assertEquals(expected, a.reminderDao().getById(item.id))
                assertEquals(expected, b.reminderDao().getById(item.id))
                repo.setFavorite(item.id, false)
                left.synchronize()
                right.synchronize()
                assertFalse(b.reminderDao().getById(item.id)!!.favorite)
                assertEquals(SyncPassResult(0, 0, false), right.synchronize())
            }
        }
    }

    @Test fun windowsFavoritePayloadAndLegacyUnawareEditAreCompatible() {
        val original = SyncChange(item.id, SyncRevision(1, "a"), ReminderSyncCodec.encode(item))
        val starred = SyncChange(item.id, SyncRevision(2, "b"),
            """{"id":"r1","title":"Test","dueLocal":"2026-12-10T09:00:00","repeat":"daily","active":true,"favorite":true,"repeatDay":null,"repeatMonth":null,"hourInterval":null,"fieldRevisions":"1:YQ==;1:YQ==;1:YQ==;2:Yg=="}""")
        val renamed = SeriesFieldMerge.stamp(SyncChange(item.id, SyncRevision(3, "c"),
            ReminderSyncCodec.encode(item.copy(title = "Renamed"))), original)
        val change = SeriesFieldMerge.merge(listOf(starred, original, renamed)).change
        assertEquals(item.copy(title = "Renamed", favorite = true),
            ReminderSyncCodec.decode(item.id, requireNotNull(change.payload)))
        assertEquals(SyncRevision(2, "b"), SeriesFieldMerge.revisions(change)[3])
    }

    @Test fun firstPreviewMergesRemoteFieldClocks() = runBlocking {
        val cloud = Cloud()
        val original = SyncChange(item.id, SyncRevision(1, "legacy"), ReminderSyncCodec.encode(item))
        val title = SeriesFieldMerge.stamp(SyncChange(item.id, SyncRevision(2, "a"),
            ReminderSyncCodec.encode(item.copy(title = "New title"))), original)
        val schedule = SeriesFieldMerge.stamp(SyncChange(item.id, SyncRevision(2, "b"),
            ReminderSyncCodec.encode(item.copy(dueLocal = "2026-12-10T10:00:00"))), original)
        for (change in listOf(original, title, schedule))
            cloud.putImmutable(SyncEnvelope(ReminderSyncCollections.REMINDERS, change))
        database().useDatabase { db ->
            val engine = ReminderSyncEngine(db, cloud)
            val preview = engine.prepareFirstSync()
            assertTrue(preview.conflicts.isEmpty())
            assertEquals(1, engine.confirmFirstSync(preview).uploaded)
            assertEquals(item.copy(title = "New title", dueLocal = "2026-12-10T10:00:00"),
                db.reminderDao().getById(item.id))
            assertEquals(SyncPassResult(0, 0, false), engine.synchronize())
        }
    }

    @Test fun seriesDeletionWinsConcurrentEditInBothOrders() = runBlocking {
        for (deleteFirst in listOf(true, false)) {
            database().useDatabase { a ->
                database().useDatabase { b ->
                    val cloud = Cloud()
                    val left = ReminderSyncEngine(a, cloud)
                    val right = ReminderSyncEngine(b, cloud)
                    ReminderRepository(a).save(item)
                    left.synchronize()
                    right.synchronize()
                    ReminderRepository(a).delete(item.id)
                    ReminderRepository(b).save(item.copy(title = "Edited"))
                    ReminderRepository(b).save(item.copy(title = "Higher counter edit"))
                    if (deleteFirst) {
                        left.synchronize()
                        val conflict = right.synchronize()
                        assertTrue(conflict.conflicts >= 1)
                        val view = loadSyncConflictViews(b).first { it.kind == ConflictKind.SERIES }
                        assertEquals(ConflictOutcome.RESOLVED,
                            right.resolveSeriesConflict(item.id, false, view.series!!).outcome)
                    } else {
                        right.synchronize()
                        val queued = a.syncDao().pending(10).single()
                        val held = left.synchronize()
                        assertEquals(0, held.uploaded)
                        assertTrue(held.conflicts > 0)
                        assertEquals("Higher counter edit", b.reminderDao().getById(item.id)?.title)
                        // A legacy or in-flight concurrent delete still wins on
                        // the wire, but the receiving device protects its edit.
                        cloud.putImmutable(queued.toEnvelope())
                        assertTrue(right.synchronize().conflicts > 0)
                        val view = loadSyncConflictViews(b).single { it.kind == ConflictKind.SERIES }
                        assertEquals(ConflictOutcome.RESOLVED,
                            right.resolveSeriesConflict(item.id, false, view.series!!).outcome)
                    }
                    left.synchronize()
                    right.synchronize()
                    assertNull(a.reminderDao().getById(item.id))
                    assertNull(b.reminderDao().getById(item.id))
                    assertEquals(SyncPassResult(0, 0, false), left.synchronize())
                }
            }
        }
    }

    @Test fun offlineAndLostReceiptNeverDiscardPendingChanges() = runBlocking {
        database().useDatabase { db ->
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud)
            ReminderRepository(db).save(item)
            val pending = db.syncDao().pending(10)
            cloud.failRead = true
            try {
                engine.synchronize()
                fail("Expected offline failure")
            } catch (_: IOException) {}
            assertEquals(pending, db.syncDao().pending(10))
            cloud.failRead = false
            cloud.loseReceipt = true
            try {
                engine.synchronize()
                fail("Expected lost receipt")
            } catch (_: IOException) {}
            assertEquals(pending, db.syncDao().pending(10))
            assertEquals(1, cloud.objects.size)
            cloud.loseReceipt = false
            val existing = cloud.objects.values.single()
            cloud.afterListing = {
                cloud.objects[existing.revision] = existing.copy(
                    change = existing.change.copy(payload = "changed after listing")
                )
            }
            try {
                engine.synchronize()
                fail("Expected changed object to block acknowledgement")
            } catch (_: IllegalArgumentException) {}
            assertEquals(pending, db.syncDao().pending(10))
            assertEquals(1, cloud.uploads)

            cloud.afterListing = {}
            cloud.objects[existing.revision] = existing
            cloud.verificationFailure = java.net.SocketTimeoutException("Read-back timed out")
            try {
                engine.synchronize()
                fail("Expected timeout to block acknowledgement")
            } catch (_: java.net.SocketTimeoutException) {}
            assertEquals(pending, db.syncDao().pending(10))
            assertEquals(1, cloud.uploads)

            cloud.verificationFailure = null
            cloud.afterVerification = {
                cloud.objects.remove(existing.revision)
            }
            try {
                engine.synchronize()
                fail("Expected object removed after pre-merge verification to block acknowledgement")
            } catch (_: IllegalArgumentException) {}
            assertEquals(pending, db.syncDao().pending(10))
            assertEquals(1, cloud.uploads)

            cloud.afterVerification = {}
            cloud.objects[existing.revision] = existing
            assertEquals(SyncPassResult(0, 1, false), engine.synchronize())
            assertTrue(db.syncDao().pending(10).isEmpty())
            assertEquals(1, cloud.objects.size)
            assertEquals(1, cloud.uploads)
        }
    }

    @Test fun concurrentOfflineEditsConvergeByLogicalRevision() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                ReminderRepository(a).save(item)
                left.synchronize()
                right.synchronize()
                ReminderRepository(a).save(item.copy(title = "Left"))
                ReminderRepository(b).save(item.copy(title = "Right"))
                val winner = listOf(a, b).map { it.syncDao().pending(10).single().toEnvelope() }
                    .maxBy { it.revision }
                left.synchronize()
                right.synchronize()
                left.synchronize()
                val expected = ReminderSyncCodec.decode(item.id, winner.change.payload!!)
                assertEquals(expected, a.reminderDao().getById(item.id))
                assertEquals(expected, b.reminderDao().getById(item.id))
                assertEquals(3, cloud.objects.size)
            }
        }
    }

    @Test fun skippedOccurrenceFromAnOlderScheduleIsHistoryAndNeverTombstoned() = runBlocking {
        val cloud = Cloud()
        val original = requireNotNull(ReminderDates.parseStorage(requireNotNull(item.dueLocal)))
        val skipped = ReminderOccurrenceEntity(
            id = ReminderOccurrenceIdentity.id(item.id, original), seriesId = item.id,
            originalSlot = requireNotNull(item.dueLocal), state = OccurrenceState.SKIPPED.key, effectiveLocal = null
        )
        fun remote(collection: String, id: String, counter: Long, payload: String) {
            val change = SyncEnvelope(collection, SyncChange(id, SyncRevision(counter, "remote"), payload))
            cloud.objects[change.revision] = change
        }
        database().useDatabase { db ->
            val engine = ReminderSyncEngine(db, cloud)
            remote(ReminderSyncCollections.REMINDERS, item.id, 1, ReminderSyncCodec.encode(item))
            remote(ReminderSyncCollections.OCCURRENCES, skipped.id, 3, ReminderOccurrenceCodec.encode(skipped))
            val changed = item.copy(dueLocal = "2026-12-10T10:00:00")
            remote(ReminderSyncCollections.REMINDERS, item.id, 2, ReminderSyncCodec.encode(changed))
            assertEquals(SyncPassResult(2, 0, false), engine.synchronize())
            assertEquals(skipped, db.occurrenceDao().getById(skipped.id))
            assertEquals(changed, db.reminderDao().getById(item.id))
            val record = requireNotNull(db.syncDao().record(ReminderSyncCollections.OCCURRENCES, skipped.id))
            assertEquals(ReminderOccurrenceCodec.encode(skipped), record.payload)
            assertEquals(3L, record.counter)
            remote(ReminderSyncCollections.REMINDERS, item.id, 10, ReminderSyncCodec.encode(item))
            assertEquals(0, engine.synchronize().uploaded)
            assertEquals(skipped, db.occurrenceDao().getById(skipped.id))
            assertTrue(db.syncDao().pending(1).isEmpty())
        }
        database().useDatabase { recovered ->
            val engine = ReminderSyncEngine(recovered, cloud)
            assertEquals(0, engine.synchronize().uploaded)
            assertEquals(skipped, recovered.occurrenceDao().getById(skipped.id))
            assertEquals(SyncPassResult(0, 0, false), engine.synchronize())
            assertTrue(cloud.objects.values.none { it.change.isDeletion })
        }
    }

    @Test fun invalidConcurrentOccurrenceIsRetiredAndCannotReturnWithRestoredSchedule() = runBlocking {
        database().useDatabase { db ->
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud)
            val row = ReminderOccurrenceEntity(
                id = ReminderOccurrenceIdentity.id(item.id, requireNotNull(ReminderDates.parseStorage(requireNotNull(item.dueLocal)))),
                seriesId = item.id, originalSlot = requireNotNull(item.dueLocal),
                state = OccurrenceState.MOVED.key, effectiveLocal = "2026-12-10T11:00:00"
            )
            fun remote(collection: String, id: String, counter: Long, payload: String?) {
                val change = SyncEnvelope(collection, SyncChange(id, SyncRevision(counter, "remote"), payload))
                cloud.objects[change.revision] = change
            }
            remote(ReminderSyncCollections.REMINDERS, item.id, 1, ReminderSyncCodec.encode(item))
            remote(ReminderSyncCollections.OCCURRENCES, row.id, 3, ReminderOccurrenceCodec.encode(row))
            remote(ReminderSyncCollections.REMINDERS, item.id, 2,
                ReminderSyncCodec.encode(item.copy(dueLocal = "2026-12-10T10:00:00")))
            assertEquals(SyncPassResult(2, 1, false), engine.synchronize())
            assertNull(db.occurrenceDao().getById(row.id))
            val tombstone = db.syncDao().record(ReminderSyncCollections.OCCURRENCES, row.id)!!
            assertNull(tombstone.payload)
            assertTrue(tombstone.counter > 3)
            remote(ReminderSyncCollections.REMINDERS, item.id, 10, ReminderSyncCodec.encode(item))
            engine.synchronize()
            assertNull(db.occurrenceDao().getById(row.id))
            database().useDatabase { recovered ->
                ReminderSyncEngine(recovered, cloud).synchronize()
                assertNull(recovered.occurrenceDao().getById(row.id))
                assertEquals(item, recovered.reminderDao().getById(item.id))
            }
        }
    }

    @Test fun conflictingInventoryFailsBeforeApplyingRemoteChanges() = runBlocking {
        database().useDatabase { db ->
            val cloud = Cloud()
            val envelope = SyncEnvelope(ReminderSyncCollections.REMINDERS,
                SyncChange(item.id, SyncRevision(1, "remote"), ReminderSyncCodec.encode(item)))
            cloud.objects[envelope.revision] = envelope
            cloud.extra = listOf(envelope.copy(change = envelope.change.copy(payload = null)))
            try {
                ReminderSyncEngine(db, cloud).synchronize()
                fail("Expected immutable identity collision")
            } catch (_: IllegalArgumentException) {}
            assertNull(db.reminderDao().getById(item.id))
            assertNull(db.syncDao().record(ReminderSyncCollections.REMINDERS, item.id))
        }
    }

    @Test fun twoNonEmptyLegacyDatabasesMergeWithoutDeletingOrMatchingTitles() = runBlocking {
        database().useDatabase { a ->
            database().useDatabase { b ->
                val cloud = Cloud()
                val other = item.copy(id = "r2")
                a.reminderDao().save(item)
                b.reminderDao().save(other)
                val left = ReminderSyncEngine(a, cloud)
                val right = ReminderSyncEngine(b, cloud)
                left.synchronize()
                right.synchronize()
                left.synchronize()
                assertEquals(setOf(item, other), a.reminderDao().getAllForBackup().toSet())
                assertEquals(setOf(item, other), b.reminderDao().getAllForBackup().toSet())
                assertEquals(SyncPassResult(0, 0, false), left.synchronize())
                assertEquals(SyncPassResult(0, 0, false), right.synchronize())
                assertEquals(2, cloud.objects.size)
            }
        }
    }

    @Test fun unknownParentRollsBackEntireIncomingBatchAndBootstrap() = runBlocking {
        database().useDatabase { db ->
            db.reminderDao().save(item)
            val cloud = Cloud()
            val other = item.copy(id = "r2")
            val orphan = ReminderOccurrenceEntity(
                id = ReminderOccurrenceIdentity.id("missing", requireNotNull(ReminderDates.parseStorage(requireNotNull(item.dueLocal)))),
                seriesId = "missing", originalSlot = requireNotNull(item.dueLocal),
                state = OccurrenceState.SKIPPED.key, effectiveLocal = null
            )
            cloud.extra = listOf(
                SyncEnvelope(ReminderSyncCollections.REMINDERS,
                    SyncChange(other.id, SyncRevision(1, "remote"), ReminderSyncCodec.encode(other))),
                SyncEnvelope(ReminderSyncCollections.OCCURRENCES,
                    SyncChange(orphan.id, SyncRevision(2, "remote"), ReminderOccurrenceCodec.encode(orphan)))
            )
            try {
                ReminderSyncEngine(db, cloud).synchronize()
                fail("Expected unknown parent failure")
            } catch (_: IllegalArgumentException) {}
            assertEquals(listOf(item), db.reminderDao().getAllForBackup())
            assertNull(db.syncDao().record(ReminderSyncCollections.REMINDERS, other.id))
            assertNull(db.syncDao().record(ReminderSyncCollections.REMINDERS, item.id))
            assertNull(db.syncDao().clock())
            assertTrue(db.syncDao().pending(10).isEmpty())
            assertTrue(cloud.objects.isEmpty())
        }
    }

    @Test fun firstSyncPreviewIsReadOnlyAndConfirmationMergesBothSides() = runBlocking {
        database().useDatabase { db ->
            val cloud = Cloud()
            val other = item.copy(id = "remote-id")
            val remote = SyncEnvelope(ReminderSyncCollections.REMINDERS,
                SyncChange(other.id, SyncRevision(1, "remote"), ReminderSyncCodec.encode(other)))
            cloud.objects[remote.revision] = remote
            db.reminderDao().save(item)
            val engine = ReminderSyncEngine(db, cloud)
            val preview = engine.prepareFirstSync()
            assertEquals(1, preview.remindersToDownload)
            assertEquals(1, preview.remindersToUpload)
            assertTrue(preview.conflicts.isEmpty())
            assertEquals(listOf(item), db.reminderDao().getAllForBackup())
            assertNull(db.syncDao().clock())
            assertEquals(1, cloud.objects.size)
            engine.confirmFirstSync(preview)
            assertEquals(setOf(item, other), db.reminderDao().getAllForBackup().toSet())
            assertEquals(2, cloud.objects.size)
        }
    }

    @Test fun firstSyncPreviewBlocksRemoteDeletionAndSameIdEdit() = runBlocking {
        database().useDatabase { db ->
            db.reminderDao().save(item)
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud)
            for (payload in listOf(null, ReminderSyncCodec.encode(item.copy(title = "Different")))) {
                cloud.extra = listOf(SyncEnvelope(ReminderSyncCollections.REMINDERS,
                    SyncChange(item.id, SyncRevision(99, "remote"), payload)))
                val preview = engine.prepareFirstSync()
                assertEquals(setOf(ReminderSyncCollections.REMINDERS to item.id), preview.conflicts)
                try {
                    engine.confirmFirstSync(preview)
                    fail("Expected conflict rejection")
                } catch (_: IllegalArgumentException) {}
                assertEquals(item, db.reminderDao().getById(item.id))
                assertNull(db.syncDao().clock())
                assertTrue(cloud.objects.isEmpty())
            }
        }
    }

    @Test fun firstSyncPreviewExpiresAfterLocalOrRemoteChanges() = runBlocking {
        database().useDatabase { db ->
            db.reminderDao().save(item)
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud)
            val localStale = engine.prepareFirstSync()
            db.reminderDao().save(item.copy(title = "Changed locally"))
            try {
                engine.confirmFirstSync(localStale)
                fail("Expected stale local preview rejection")
            } catch (_: IllegalArgumentException) {}
            assertNull(db.syncDao().clock())
            assertTrue(cloud.objects.isEmpty())
            val remoteStale = engine.prepareFirstSync()
            val other = item.copy(id = "new-remote")
            cloud.extra = listOf(SyncEnvelope(ReminderSyncCollections.REMINDERS,
                SyncChange(other.id, SyncRevision(1, "remote"), ReminderSyncCodec.encode(other))))
            try {
                engine.confirmFirstSync(remoteStale)
                fail("Expected stale remote preview rejection")
            } catch (_: IllegalArgumentException) {}
            assertNull(db.reminderDao().getById(other.id))
            assertNull(db.syncDao().clock())
        }
    }

    @Test fun regularSyncRejectsMissingOrChangedAcknowledgedHistoryBeforeWrites() = runBlocking {
        database().useDatabase { db ->
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud)
            ReminderRepository(db).save(item)
            engine.synchronize()
            val known = cloud.objects.values.single()
            ReminderRepository(db).save(item.copy(id = "offline"))
            val pending = db.syncDao().pending(10)
            val local = db.reminderDao().getAllForBackup()
            val different = SyncEnvelope(ReminderSyncCollections.REMINDERS,
                SyncChange(item.id, SyncRevision(99, "other-space"), null))
            cloud.objects.clear()
            cloud.objects[different.revision] = different
            for (altered in listOf(null, known.copy(change = known.change.copy(payload = null)))) {
                cloud.objects.remove(known.revision)
                if (altered != null) cloud.objects[altered.revision] = altered
                try {
                    engine.synchronize()
                    fail("Expected account/history mismatch rejection")
                } catch (_: IllegalArgumentException) {}
                assertEquals(local, db.reminderDao().getAllForBackup())
                assertEquals(pending, db.syncDao().pending(10))
                assertFalse(cloud.objects.containsKey(pending.single().toEnvelope().revision))
                assertTrue(engine.prepareFirstSync().conflicts.contains(
                    ReminderSyncCollections.REMINDERS to item.id))
            }
            cloud.objects.clear()
            cloud.objects[known.revision] = known
            assertEquals(1, engine.synchronize().uploaded)
            assertEquals(item, db.reminderDao().getById(item.id))
        }
    }

    @Test fun deletionDuringReconciliationWaitsForFreshCloudReview() = runBlocking {
        database().useDatabase { db ->
            val cloud = Cloud()
            val repo = ReminderRepository(db)
            val future = item.copy(dueLocal = "2099-12-10T09:00:00")
            repo.save(future)
            assertEquals(1, ReminderSyncEngine(db, cloud).synchronize().uploaded)
            val engine = ReminderSyncEngine(db, cloud, onCommitted = { repo.deleteConfirmed(requireNotNull(db.reminderDao().getById(item.id))) })
            assertEquals(SyncPassResult(0, 0, true), engine.synchronize())
            val queued = db.syncDao().pending(2).single()
            assertNull(queued.payload)
            assertEquals(1, cloud.objects.size)
            val other = SyncRevision(10, "pc")
            cloud.objects[other] = SyncEnvelope(ReminderSyncCollections.REMINDERS,
                SyncChange(item.id, other, ReminderSyncCodec.encode(future.copy(title = "Changed"))))
            val next = ReminderSyncEngine(db, cloud).synchronize()
            assertEquals(1, next.conflicts)
            assertEquals(0, next.uploaded)
            assertEquals(listOf(queued), db.syncDao().pending(2))
        }
    }

    @Test fun offlineActionsReopen() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        val name = "offline.db" // Private Robolectric sandbox. Keep the SQLite path short on Windows.
        fun open() = Room.databaseBuilder(app, ReminderDatabase::class.java, name).build()
        val cloud = Cloud()
        val zone = java.time.ZoneId.systemDefault()
        val clock = java.time.Clock.fixed(java.time.LocalDateTime.parse("2026-12-10T09:15").atZone(zone).toInstant(), zone)
        val queued = mutableListOf<SyncOutboxEntity>()
        try {
            open().useDatabase { db ->
                val repo = ReminderRepository(db, clock)
                val actions = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(db, clock)
                val slots = listOf(requireNotNull(item.dueLocal))
                val temp = item.copy(id = "later", dueLocal = "2099-01-01T10:00:00")
                repo.save(temp)
                repo.save(item)
                val engine = ReminderSyncEngine(db, cloud)
                assertEquals(2, engine.synchronize().uploaded)
                cloud.failRead = true
                suspend fun change(op: suspend () -> Unit) {
                    op()
                    val rows = db.syncDao().pending(100)
                    assertEquals(queued.size + 1, rows.size)
                    queued.add(rows.last())
                    assertTrue(runCatching { engine.synchronize() }.exceptionOrNull() is IOException)
                    assertEquals(queued, db.syncDao().pending(100))
                }
                change { assertTrue(actions.snooze(item.id, slots, requireNotNull(item.dueLocal), 10).applied) }
                val plan = requireNotNull(actions.plan(dev.mishakov.pockethub.data.OccurrenceTarget(
                    item.id, slots, "2026-12-10T09:25:00", item.title)))
                val deadline = java.time.LocalDateTime.parse("2026-12-11T10:00")
                assertTrue(plan.warnings(deadline).isNotEmpty())
                change { assertTrue(actions.move(item.id, slots, "2026-12-10T09:25:00",
                    deadline, plan, confirmed = true).applied) }
                val another = item.copy(id = "skip")
                change { repo.save(another) }
                change { assertTrue(actions.snooze(another.id, slots, requireNotNull(another.dueLocal), 10).applied) }
                change { assertTrue(actions.skip(another.id, slots, "2026-12-10T09:25:00").applied) }
                change { repo.setActive(another.id, false) }
                change { repo.setActive(another.id, true) }
                change { repo.save(another.copy(title = "New title")) }
                change { repo.setFavorite(another.id, true) }
                change { repo.deleteConfirmed(temp) }
                val tomorrow = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(
                    db, java.time.Clock.offset(clock, java.time.Duration.ofDays(1)))
                change { assertTrue(tomorrow.complete(item.id, slots, "2026-12-11T10:00:00").applied) }
            }
            open().useDatabase { db ->
                assertEquals(queued, db.syncDao().pending(100))
                cloud.failRead = false
                val sender = ReminderSyncEngine(db, cloud)
                assertEquals(queued.size, sender.synchronize().uploaded)
                assertTrue(db.syncDao().pending(1).isEmpty())
                assertEquals(0, sender.synchronize().uploaded)
                database().useDatabase { other ->
                    val peer = ReminderSyncEngine(other, cloud)
                    peer.synchronize()
                    assertEquals(0, peer.synchronize().applied)
                    assertNull(other.reminderDao().getById("later"))
                    val reminder = requireNotNull(other.reminderDao().getById("skip"))
                    assertTrue(reminder.favorite && reminder.explicitlyActive && reminder.title == "New title")
                    assertEquals(OccurrenceState.COMPLETED, other.occurrenceDao().getForSeries(item.id).single().stateValue())
                    assertEquals(OccurrenceState.SKIPPED, other.occurrenceDao().getForSeries("skip").single().stateValue())
                }
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun stopAtCommitFinishesLocalAlarmWorkButDoesNotUpload() = runBlocking<Unit> {
        database().useDatabase { db ->
            val cloud = Cloud()
            val entered = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            val other = item.copy(id = "remote-stop")
            val rev = SyncRevision(3, "remote")
            cloud.objects[rev] = SyncEnvelope(ReminderSyncCollections.REMINDERS,
                SyncChange(other.id, rev, ReminderSyncCodec.encode(other)))
            ReminderRepository(db).save(item)
            var armed = false
            val engine = ReminderSyncEngine(db, cloud, onCommitted = {
                entered.complete(Unit)
                proceed.await()
                armed = db.reminderDao().getById(other.id) == other
            })
            val exchange = launch { engine.synchronize() }
            try {
                withTimeout(15_000) { entered.await() }
                exchange.cancel()
            } finally { proceed.complete(Unit) }
            exchange.join()
            assertTrue(exchange.isCancelled)
            assertTrue(armed)
            assertEquals(setOf(rev), cloud.objects.keys)
            assertEquals(1, db.syncDao().pending(10).size)
            assertEquals(1, engine.synchronize().uploaded)
            assertTrue(db.syncDao().pending(1).isEmpty())
        }
    }

    @Test fun committedBatchIsReportedBeforeUploadFailureAndNotOnRollback() = runBlocking {
        database().useDatabase { db ->
            val cloud = Cloud()
            val reports = mutableListOf<SyncAppliedBatch>()
            val other = item.copy(id = "remote-id")
            ReminderRepository(db).save(item)
            val valid = SyncEnvelope(ReminderSyncCollections.REMINDERS,
                SyncChange(other.id, SyncRevision(3, "remote"), ReminderSyncCodec.encode(other)))
            cloud.objects[valid.revision] = valid
            val engine = ReminderSyncEngine(db, cloud, onCommitted = { batch ->
                assertEquals(other, db.reminderDao().getById(other.id))
                reports.add(batch)
            })
            cloud.loseReceipt = true
            try {
                engine.synchronize()
                fail("Expected lost upload receipt")
            } catch (_: IOException) {}
            assertEquals(listOf(SyncAppliedBatch(1, setOf(other.id), false)), reports)
            cloud.loseReceipt = false
            engine.synchronize()
            assertEquals(SyncAppliedBatch(0, emptySet(), false), reports.last())
            assertEquals(2, reports.size)
            cloud.objects.remove(valid.revision)
            try {
                engine.synchronize()
                fail("Expected incomplete history rejection")
            } catch (_: IllegalArgumentException) {}
            assertEquals(2, reports.size)
        }
    }

    @Test fun boundedUploadLeavesRemainingOutboxForNextPass() = runBlocking {
        database().useDatabase { db ->
            val cloud = Cloud()
            val engine = ReminderSyncEngine(db, cloud, uploadLimit = 1)
            ReminderRepository(db).save(item)
            ReminderRepository(db).save(item.copy(title = "Second"))
            assertEquals(SyncPassResult(0, 1, true), engine.synchronize())
            assertEquals(1, db.syncDao().pending(10).size)
            assertEquals(SyncPassResult(0, 1, false), engine.synchronize())
            assertEquals(2, cloud.objects.size)
        }
    }
}

package dev.mishakov.pockethub.sync

import android.app.job.JobScheduler
import androidx.room.Room
import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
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
class ReminderConflictDeliveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val item = ReminderEntity("synthetic", "Тест", "2099-12-13T08:00:00", "daily", true, null, null)
    private val sibling = item.copy(id = "unrelated", title = "Другая запись")
    private val id = ReminderOccurrenceIdentity.id(item.id, requireNotNull(ReminderDates.parseStorage(requireNotNull(item.dueLocal))))

    private class Source : SyncConfigSource {
        var revision = UUID.randomUUID().toString()
        var config: SyncConfig? = SyncConfig(SyncProvider.WEBDAV, "https://fixture.example.test/sync/", "fixture", "fixture")
        override fun credentialRevision(create: Boolean) = revision
        override fun load() = config
        override fun save(config: SyncConfig) { this.config = config; revision = UUID.randomUUID().toString() }
        override fun clear() { config = null; revision = UUID.randomUUID().toString() }
    }

    private class Folder : ImmutableObjectStore {
        val rows = linkedMapOf<String, String>()
        var readBefore: suspend () -> Unit = {}
        var writeBefore: suspend () -> Unit = {}
        override suspend fun listNames(): List<String> { readBefore(); return rows.keys.toList() }
        override suspend fun read(name: String) = rows[name] ?: throw IOException("Missing fixture")
        override suspend fun createIfAbsent(name: String, content: String) {
            writeBefore()
            val prior = rows[name]
            require(prior == null || prior == content)
            rows[name] = content
        }
    }

    private fun db() = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
    private suspend fun action(db: ReminderDatabase, state: OccurrenceState, time: String) {
        val journal = SyncJournal(db)
        val base = journal.localBase(ReminderSyncCollections.OCCURRENCES, id)
        val row = ReminderOccurrenceEntity(
            id = id, seriesId = item.id, originalSlot = requireNotNull(item.dueLocal),
            state = state.key, effectiveLocal = time,
            baseCounter = base?.counter, baseDevice = base?.deviceId
        )
        journal.recordLocal(ReminderSyncCollections.OCCURRENCES, id) {
            db.occurrenceDao().save(row)
            ReminderOccurrenceCodec.encode(row)
        }
    }

    private class Fixture(
        val left: ReminderDatabase, val right: ReminderDatabase, val folder: Folder,
        val source: Source, val phone: ReminderCloudSync, val pc: ReminderCloudSync,
        val expected: SyncConflictExpectation, val scheduleCount: () -> Int
    )

    private suspend fun fixture(realJob: Boolean = false, block: suspend (Fixture) -> Unit) {
        val left = db()
        val right = db()
        val jobs = app.getSystemService(JobScheduler::class.java)
        val folder = Folder()
        val source = Source()
        val prefs = SyncHealth.prefs(app)
        val oldAuto = SyncHealth.enabled(app)
        prefs.edit().putBoolean(SyncHealth.AUTO, false).commit()
        jobs.cancelAll()
        var scheduled = 0
        val phone = ReminderCloudSync(app, right, source, scheduleDelivery = {
            scheduled++
            !realJob || ReminderSyncJob.scheduleConflictDelivery(it)
        }) { folder }
        val pc = ReminderCloudSync(app, left, Source(), scheduleDelivery = { error("Unexpected PC send") }) { folder }
        try {
            pc.confirmFirstSync(pc.prepareFirstSync())
            phone.confirmFirstSync(phone.prepareFirstSync())
            SyncJournal(left).recordLocal(ReminderSyncCollections.REMINDERS, item.id) {
                left.reminderDao().save(item)
                ReminderSyncCodec.encode(item)
            }
            pc.synchronize(); phone.synchronize()
            action(left, OccurrenceState.SNOOZED, "2099-12-13T08:20:00")
            action(right, OccurrenceState.COMPLETED, "2099-12-13T08:05:00")
            pc.synchronize()
            assertEquals(1, phone.synchronize().conflicts)
            val expected = requireNotNull(loadSyncConflictViews(right).single().snapshot).expectation
            block(Fixture(left, right, folder, source, phone, pc, expected) { scheduled })
        } finally {
            jobs.cancelAll()
            prefs.edit().putBoolean(SyncHealth.AUTO, oldAuto).commit()
            left.close()
            right.close()
        }
    }

    @Test fun todayCannotMutateAnotherSlotOrTheParentDuringConflict() = runBlocking<Unit> {
        fixture { f ->
            val before = f.right.syncDao().pending(20)
            val reminder = requireNotNull(f.right.reminderDao().getById(item.id))
            val actions = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(f.right)
            val other = "2099-12-14T08:00:00"
            val blocked = actions.complete(item.id, listOf(other), other)
            assertFalse(blocked.applied)
            assertEquals(dev.mishakov.pockethub.data.CONFLICT_PROTECTION, blocked.message)
            val series = dev.mishakov.pockethub.data.ReminderRepository(f.right)
            assertTrue(runCatching { series.setFavorite(item.id, true, reminder) }.isFailure)
            assertTrue(runCatching { series.setActive(item.id, false, expected = reminder) }.isFailure)
            assertTrue(runCatching { series.deleteConfirmed(reminder) }.isFailure)
            assertEquals(reminder, f.right.reminderDao().getById(item.id))
            assertEquals(before, f.right.syncDao().pending(20))
            assertEquals(1, loadSyncConflictViews(f.right).size)
        }
    }

    @Test fun queuedChoiceReturnsBeforeSlowWriteAndSurvivesWorkerCancellationWithAutoOff() = runBlocking<Unit> {
        fixture(realJob = true) { f ->
            val before = f.folder.rows.toMap()
            // An existing unrelated outbox row must not be sent by this consent.
            SyncJournal(f.right).recordLocal(ReminderSyncCollections.REMINDERS, sibling.id) {
                f.right.reminderDao().save(sibling)
                ReminderSyncCodec.encode(sibling)
            }
            val writing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.folder.writeBefore = { writing.complete(Unit); release.await() }
            val stages = mutableListOf<ConflictProgress>()
            val choice = withTimeout(10_000) {
                f.phone.resolveConflict(id, true, f.expected) { stages += it }
            }
            assertEquals(ConflictOutcome.RESOLVED, choice.outcome)
            assertEquals(listOf(ConflictProgress.WAITING, ConflictProgress.CHECKING, ConflictProgress.APPLYING), stages.distinct())
            assertEquals(1, choice.deliveries.size)
            assertEquals(1, f.scheduleCount())
            assertTrue(choice.alarmsReconciled)
            assertTrue(choice.jobQueued)
            assertTrue(loadSyncConflictViews(f.right).isEmpty())
            assertEquals(before, f.folder.rows)
            val job = app.getSystemService(JobScheduler::class.java).getPendingJob(ReminderSyncJob.CONFLICT_DELIVERY)
            assertNotNull(job)
            assertTrue(job!!.isPersisted)
            assertNotNull(job.requiredNetwork)
            assertFalse(SyncHealth.enabled(app))
            assertFalse(ReminderSyncJob.runPass(app, ReminderSyncJob.PENDING, f.phone))
            assertEquals(2, f.right.syncDao().pending(10).size)

            val worker = async { ReminderSyncJob.runPass(app, ReminderSyncJob.CONFLICT_DELIVERY, f.phone) }
            withTimeout(10_000) { writing.await() }
            assertEquals(ConflictDeliveryState.QUEUED, f.right.syncDao().conflictDeliveries().single().deliveryState)
            worker.cancelAndJoin()
            assertEquals(before, f.folder.rows)
            assertEquals(2, f.right.syncDao().pending(10).size)
            assertEquals(OccurrenceState.COMPLETED.key, f.right.occurrenceDao().getById(id)?.state)

            release.complete(Unit)
            assertFalse(ReminderSyncJob.runPass(app, ReminderSyncJob.CONFLICT_DELIVERY, f.phone))
            assertEquals(ConflictDeliveryState.SENT, f.right.syncDao().conflictDeliveries().single().deliveryState)
            assertEquals(listOf(sibling.id), f.right.syncDao().pending(10).map { it.recordId })
            assertEquals(before.size + 1, f.folder.rows.size)
            f.pc.synchronize()
            assertEquals(OccurrenceState.COMPLETED.key, f.left.occurrenceDao().getById(id)?.state)
        }
    }

    @Test fun failedDeliveryKeepsLocalChoiceAndNoAutomaticSendToReplacementEvenInSameSpace() = runBlocking<Unit> {
        fixture { f ->
            val saved = f.phone.resolveConflict(id, true, f.expected)
            assertEquals(ConflictOutcome.RESOLVED, saved.outcome)
            val before = f.folder.rows.toMap()
            f.folder.writeBefore = { throw IOException("Synthetic failure") }
            assertTrue(ReminderSyncJob.runPass(app, ReminderSyncJob.CONFLICT_DELIVERY, f.phone))
            assertEquals(ConflictDeliveryState.RETRY, f.right.syncDao().conflictDeliveries().single().deliveryState)
            assertTrue(loadSyncConflictViews(f.right).isEmpty())
            assertEquals(1, f.right.syncDao().pending(10).size)
            assertEquals(before, f.folder.rows)

            // Even with the same space marker and folder, a credential repair
            // must not silently renew the old automatic authorization.
            f.source.revision = UUID.randomUUID().toString()
            f.folder.readBefore = { error("Touched unapproved credentials") }
            assertFalse(ReminderSyncJob.runPass(app, ReminderSyncJob.CONFLICT_DELIVERY, f.phone))
            assertEquals(ConflictDeliveryState.MANUAL, f.right.syncDao().conflictDeliveries().single().deliveryState)
            assertEquals(1, f.right.syncDao().pending(10).size)
            assertEquals(before, f.folder.rows)
        }
    }

    @Test fun commitFailureRollsBackChoiceOutboxAndHandoff() = runBlocking<Unit> {
        fixture { f ->
            val before = f.right.syncDao().pending(10)
            f.right.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_delivery BEFORE INSERT ON sync_records " +
                    "WHEN NEW.collection = 'local_occurrence_base' AND NEW.recordId LIKE 'resolution:%' BEGIN SELECT RAISE(ABORT, 'fixture'); END"
            )
            val result = runCatching { f.phone.resolveConflict(id, true, f.expected) }
            assertTrue(result.isFailure)
            assertEquals(f.expected, loadSyncConflictViews(f.right).single().snapshot?.expectation)
            assertEquals(before, f.right.syncDao().pending(10))
            assertEquals(OccurrenceState.COMPLETED.key, f.right.occurrenceDao().getById(id)?.state)
            assertTrue(f.right.syncDao().conflictDeliveries().isEmpty())
            assertEquals(0, f.scheduleCount())
        }
    }

    @Test fun rejectsAnOutdatedChoiceAndRefreshesInsteadOfHandoff() = runBlocking<Unit> {
        fixture { f ->
            action(f.left, OccurrenceState.SNOOZED, "2099-12-13T08:40:00")
            f.pc.synchronize()
            val outcome = f.phone.resolveConflict(id, true, f.expected)
            assertEquals(ConflictOutcome.STALE, outcome.outcome)
            assertEquals(0, f.scheduleCount())
            assertTrue(f.right.syncDao().conflictDeliveries().isEmpty())
            assertNotEquals(f.expected, loadSyncConflictViews(f.right).single().snapshot?.expectation)
            assertEquals(OccurrenceState.COMPLETED.key, f.right.occurrenceDao().getById(id)?.state)
        }
    }

    @Test fun largeSeriesStatusReadsEveryReceiptWithoutExposingLocalMetadata() = runBlocking<Unit> {
        val database = db()
        try {
            val dao = database.syncDao()
            val scope = ConflictDeliveryScope(UUID.randomUUID().toString(), UUID.randomUUID().toString())
            database.withTransaction {
                for (n in 1L..1_000L) {
                    dao.saveRecord(SyncRecordEntity(
                        ReminderSyncCollections.LOCAL_OCCURRENCE_BASE, "resolution:fixture:$n", n, "fixture",
                        scope.payload(ConflictDeliveryState.QUEUED), 1
                    ))
                }
                dao.saveRecord(SyncRecordEntity(
                    ReminderSyncCollections.LOCAL_OCCURRENCE_BASE, "occ-fixture", 1L, "fixture", null, 1
                ))
            }
            val receipts = dao.observeConflictDelivery().first()
            assertEquals(1_000, receipts.size)
            assertTrue(receipts.all { scope.matches(it) && it.deliveryState == ConflictDeliveryState.QUEUED })
            assertTrue(dao.records().isEmpty())
        } finally {
            database.close()
        }
    }

    @Test fun cancelDuringCloudCheckDoesNotAlterTheConflict() = runBlocking<Unit> {
        fixture { f ->
            val started = CompletableDeferred<Unit>()
            val wait = CompletableDeferred<Unit>()
            f.folder.readBefore = { started.complete(Unit); wait.await() }
            val decision = async { f.phone.resolveConflict(id, false, f.expected) }
            withTimeout(10_000) { started.await() }
            decision.cancelAndJoin()
            assertEquals(0, f.scheduleCount())
            assertTrue(f.right.syncDao().conflictDeliveries().isEmpty())
            assertEquals(f.expected, loadSyncConflictViews(f.right).single().snapshot?.expectation)
            assertEquals(OccurrenceState.COMPLETED.key, f.right.occurrenceDao().getById(id)?.state)
        }
    }
}

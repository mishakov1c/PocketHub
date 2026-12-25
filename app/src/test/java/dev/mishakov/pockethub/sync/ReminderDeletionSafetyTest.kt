package dev.mishakov.pockethub.sync

import android.Manifest
import androidx.room.Room
import dev.mishakov.pockethub.data.PocketHubBackup
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.ImmutableObjectTransport
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderDeletionSafetyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val zone = TimeZone.getDefault()
    private val clock = Clock.fixed(Instant.parse("2032-04-11T12:03:00Z"), ZoneOffset.UTC)
    private val item = ReminderEntity("s", "Test", "2032-04-11T12:00:00", "once", true, null, null)
    private val other = item.copy(id = "other")
    private val databases = mutableListOf<ReminderDatabase>()
    private val folder = Folder()
    private val transport = ImmutableObjectTransport(folder)
    private val alerts = mutableListOf<String>()

    private class Folder : ImmutableObjectStore {
        val data = linkedMapOf<String, String>()
        var unavailable = false
        override suspend fun listNames(): List<String> {
            if (unavailable) throw java.io.IOException()
            return data.keys.reversed()
        }
        override suspend fun read(name: String) = data.getValue(name)
        override suspend fun createIfAbsent(name: String, content: String) {
            data.putIfAbsent(name, content)
        }
    }

    @Before fun start() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun stop() {
        databases.forEach { it.close() }
        TimeZone.setDefault(zone)
    }

    private fun database(file: String? = null) = (
        if (file == null) Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java)
        else Room.databaseBuilder(app, ReminderDatabase::class.java, file)
    ).build().also { databases.add(it) }

    private suspend fun reconcile(db: ReminderDatabase) {
        ReminderScheduler(app, db.reminderDao(), db.occurrenceDao(), clock) { row, _ ->
            alerts.add(row.id)
        }.reconcile("test")
    }

    private fun session(db: ReminderDatabase) = BoundReminderSyncSession(db, folder)
    private suspend fun connect(db: ReminderDatabase) {
        val sync = session(db)
        sync.confirmFirstSync(sync.prepareFirstSync())
    }

    private suspend fun seed(): ReminderDatabase {
        val db = database()
        ReminderRepository(db).save(item)
        connect(db)
        return db
    }

    private suspend fun complete(db: ReminderDatabase) {
        assertTrue(ReminderOccurrenceRepository(db, clock).complete(item.id, listOf(requireNotNull(item.dueLocal)), requireNotNull(item.dueLocal)).applied)
    }

    private suspend fun legacyDelete(db: ReminderDatabase) {
        ReminderRepository(db).delete(item.id)
        val dao = db.syncDao()
        for (row in dao.pending(100).filter { it.payload == null }) {
            val proof = row.deletionOrigin()
            assertEquals(1, dao.deleteRecord(proof.collection, proof.recordId))
        }
    }

    private suspend fun resolve(db: ReminderDatabase, keep: Boolean, view: SeriesConflictSnapshot): ConflictOutcome {
        val scope = ConflictDeliveryScope(db.syncDao().connection()!!.spaceId, UUID.randomUUID().toString())
        return session(db).resolveSeriesConflict(item.id, keep, view, scope, {}, { true }).outcome
    }

    private fun restored(id: String) = "restore-" + dev.mishakov.pockethub.sync.transport.historyDigest("reminder-conflict-restore-v1\n$id")

    private suspend fun conflict(db: ReminderDatabase) =
        requireNotNull(loadSyncConflictViews(db).single { it.kind == ConflictKind.SERIES }.series)

    @Test fun oldDeletesSurviveRestart() = runBlocking {
        val source = seed()
        complete(source)
        session(source).synchronize()
        val filename = "test.db"
        val db = database(filename)
        connect(db)
        legacyDelete(db)
        val before = db.syncDao().pending(10)
        assertEquals(2, before.size)
        db.close()
        val restarted = database(filename)
        ReminderRepository(restarted).save(other)
        val first = session(restarted).synchronize()
        assertEquals(1, first.uploaded)
        assertTrue(first.conflicts > 0)
        assertEquals(before, restarted.syncDao().pending(10))
        assertEquals(0, session(restarted).synchronize().uploaded)
        val view = conflict(restarted)
        assertEquals(SeriesConflictCodec.QUEUED_DELETE, view.kind)
        assertFalse(loadSyncConflictViews(restarted).single { it.kind == ConflictKind.SERIES }.deletionBlocked)
        ReminderRepository(source).setFavorite(item.id, true)
        session(source).synchronize()
        assertEquals(ConflictOutcome.STALE, resolve(restarted, false, view))
        assertEquals(before, restarted.syncDao().pending(10))
        session(restarted).synchronize()
        assertEquals(ConflictOutcome.RESOLVED, resolve(restarted, false, conflict(restarted)))
        assertTrue(restarted.reminderDao().getById(item.id)!!.favorite)
        assertEquals("completed", restarted.occurrenceDao().getForSeries(item.id).single().state)
        assertTrue(restarted.syncDao().pending(10).all { it.recordId == item.id && it.payload != null })
        assertEquals(1, session(restarted).synchronize().uploaded)
        assertTrue(restarted.syncDao().pending(10).isEmpty())
        assertTrue(transport.readAll().none { it.change.isDeletion })
        reconcile(restarted)
        assertEquals(listOf(other.id), alerts)
    }

    @Test fun userCanConfirmPreviouslyHeldDeletionAfterExactCloudReview() = runBlocking {
        val source = seed()
        val phone = database()
        connect(phone)
        legacyDelete(phone)
        complete(source)
        session(source).synchronize()
        val before = phone.syncDao().pending(10)
        assertTrue(before.isNotEmpty())
        assertTrue(session(phone).synchronize().conflicts > 0)
        val shown = conflict(phone)
        assertEquals(SeriesConflictCodec.QUEUED_DELETE,shown.kind)
        assertEquals(ConflictOutcome.RESOLVED,resolve(phone,true,shown))
        assertNull(phone.reminderDao().getById(item.id))
        val replacement = phone.syncDao().pending(10).single()
        assertTrue(replacement.payload == null && replacement.recordId == item.id)
        assertTrue(replacement.counter > before.maxOf { it.counter })
        assertEquals(1,session(phone).synchronize().uploaded)
        assertTrue(phone.syncDao().pending(10).isEmpty())
        // Pre-snapshot immutable transport lacks peer review proof and
        // deliberately retains the old automatic history-protection guard.
        assertEquals(1,session(source).synchronize().conflicts)
        assertNotNull(source.reminderDao().getById(item.id))
        val remoteDelete = conflict(source)
        assertEquals(SeriesConflictCodec.DELETE,remoteDelete.kind)
        assertFalse(loadSyncConflictViews(source).single { it.kind == ConflictKind.SERIES }.deletionBlocked)
        assertEquals(ConflictOutcome.RESOLVED,resolve(source,false,remoteDelete))
        assertNull(source.reminderDao().getById(item.id))
        assertTrue(source.occurrenceDao().getForSeries(item.id).isEmpty())
        assertEquals(0,session(source).synchronize().conflicts)
        assertTrue(source.syncDao().pending(10).isEmpty())
    }

    @Test fun offlineCompletionIsHeldUntilExplicitLocalChoiceRestoresSuccessor() = runBlocking {
        val deleter = seed()
        val phone = database()
        connect(phone)
        complete(phone)
        val queue = phone.syncDao().pending(10)
        ReminderRepository(deleter).deleteConfirmed(requireNotNull(deleter.reminderDao().getById(item.id)))
        assertEquals(1, session(deleter).synchronize().uploaded)
        repeat(2) {
            assertEquals(0, session(phone).synchronize().uploaded)
            assertEquals(queue, phone.syncDao().pending(10))
        }
        val view = conflict(phone)
        assertEquals(SeriesConflictCodec.DELETE, view.kind)
        assertEquals(ConflictOutcome.RESOLVED, resolve(phone, true, view))
        assertNull(phone.reminderDao().getById(item.id))
        val successor = restored(item.id)
        assertFalse(requireNotNull(phone.reminderDao().getById(successor)).syncLocalOnly)
        assertTrue(phone.syncDao().pending(10).all { it.recordId != item.id })
        assertEquals(2, session(phone).synchronize().uploaded)
        assertTrue(phone.syncDao().pending(10).isEmpty())
        assertEquals("completed", phone.occurrenceDao().getForSeries(successor).single().state)
        assertEquals(4, transport.readAll().size)
        assertTrue(transport.readAll().any { it.change.recordId == item.id && it.change.isDeletion })
    }

    @Test fun completionReceivedBeforePendingDeletionProtectsBothSides() = runBlocking {
        val source = seed()
        val phone = database()
        connect(phone)
        ReminderRepository(phone).deleteConfirmed(requireNotNull(phone.reminderDao().getById(item.id)))
        complete(source)
        session(source).synchronize()
        val queue = phone.syncDao().pending(10)
        repeat(2) {
            assertEquals(0, session(phone).synchronize().uploaded)
            assertEquals(queue, phone.syncDao().pending(10))
        }
        assertEquals(ConflictOutcome.RESOLVED, resolve(phone, false, conflict(phone)))
        assertEquals("completed", phone.occurrenceDao().getForSeries(item.id).single().state)
        assertTrue(transport.readAll().none { it.change.isDeletion })
        reconcile(phone)
        assertTrue(alerts.isEmpty())
    }

    @Test fun lateCompletionAfterPublishedDeletionKeepsItsRevisionWithoutAnotherTombstone() = runBlocking {
        val source = seed()
        val phone = database()
        connect(phone)
        complete(source)
        val completed = source.syncDao().pending(10).single().toEnvelope()
        ReminderRepository(phone).deleteConfirmed(requireNotNull(phone.reminderDao().getById(item.id)))
        session(phone).synchronize()
        transport.putImmutable(completed)
        repeat(2) { assertEquals(0, session(phone).synchronize().uploaded) }
        val saved = phone.syncDao().record(completed.collection, completed.change.recordId)
        assertEquals(completed.change.payload, saved?.payload)
        assertEquals(3, transport.readAll().size)
        assertNull(phone.reminderDao().getById(item.id))
        reconcile(phone)
        assertTrue(alerts.isEmpty())
    }

    @Test fun restoredAlarmStaysPaused() = runBlocking {
        val source = seed()
        val backup = PocketHubBackup(app, source).export().inputStream().use { PocketHubBackup.read(it) }
        ReminderRepository(source).deleteConfirmed(requireNotNull(source.reminderDao().getById(item.id)))
        session(source).synchronize()
        val filename = "test.db"
        val db = database(filename)
        PocketHubBackup(app, db).restore(backup)
        ReminderRepository(db).save(other)
        reconcile(db)
        assertEquals(listOf(other.id), alerts)
        db.close()
        val restarted = database(filename)
        folder.unavailable = true
        assertTrue(runCatching { connect(restarted) }.isFailure)
        folder.unavailable = false
        val sync = session(restarted)
        val preview = sync.prepareFirstSync()
        assertTrue(preview.merge.conflicts.isNotEmpty())
        assertTrue(runCatching { sync.confirmFirstSync(preview) }.isFailure)
        reconcile(restarted)
        assertEquals(listOf(other.id), alerts)
        assertNull(restarted.reminderDao().getById(item.id)?.lastHandledLocal)
    }

    @Test fun verifiedLiveRestoreReleasesSchedulerOnceAfterConfirmation() = runBlocking {
        val source = seed()
        val backup = PocketHubBackup(app, source).export().inputStream().use { PocketHubBackup.read(it) }
        val db = database()
        PocketHubBackup(app, db).restore(backup)
        val sync = session(db)
        val preview = sync.prepareFirstSync()
        reconcile(db)
        assertTrue(alerts.isEmpty())
        sync.confirmFirstSync(preview)
        reconcile(db)
        session(db).synchronize()
        reconcile(db)
        assertEquals(listOf(item.id), alerts)
    }

    @Test fun deliveredScheduleRequiresExplicitChoiceButEitherVersionCanBeAccepted() = runBlocking {
        val source = seed()
        val phone = database()
        connect(phone)
        reconcile(phone)
        assertEquals(requireNotNull(item.dueLocal), phone.reminderDao().getById(item.id)?.lastHandledLocal)
        val changed = item.copy(dueLocal = "2032-04-11T13:00:00")
        // Editing after delivery is allowed. A stale editor must still fail.
        assertTrue(runCatching { ReminderRepository(phone).saveEdit(changed, false,
            expected = item.copy(title = "устарело")) }.isFailure)
        ReminderRepository(source).save(changed)
        session(source).synchronize()
        assertEquals(1, session(phone).synchronize().conflicts)
        val view = conflict(phone)
        assertEquals(SeriesConflictCodec.SCHEDULE, view.kind)
        assertFalse(loadSyncConflictViews(phone).single { it.kind == ConflictKind.SERIES }.deletionBlocked)
        assertEquals(ConflictOutcome.RESOLVED, resolve(phone, false, view))
        assertEquals(changed.dueLocal,phone.reminderDao().getById(item.id)?.dueLocal)
        assertNull(phone.reminderDao().getById(item.id)?.lastHandledLocal)
        assertEquals(1,session(phone).synchronize().uploaded)
        reconcile(phone)
        assertEquals(listOf(item.id), alerts)
    }

    @Test fun alreadySentRenameAtSameCounterAsConcurrentDeleteIsProtected() = runBlocking {
        val source = seed()
        val phone = database()
        connect(phone)
        ReminderRepository(source).deleteConfirmed(requireNotNull(source.reminderDao().getById(item.id)))
        val deletion = source.syncDao().pending(10).single()
        ReminderRepository(phone).save(item.copy(title = "Edited"))
        assertEquals(deletion.counter, phone.syncDao().pending(10).single().counter)
        session(phone).synchronize()
        assertTrue(phone.syncDao().pending(10).isEmpty())
        // A concurrent sender already took its inventory before our upload.
        transport.putImmutable(deletion.toEnvelope())
        assertEquals(1, session(phone).synchronize().conflicts)
        assertEquals("Edited", phone.reminderDao().getById(item.id)?.title)
        assertEquals(ConflictOutcome.RESOLVED, resolve(phone, true, conflict(phone)))
        assertNull(phone.reminderDao().getById(item.id))
        assertFalse(requireNotNull(phone.reminderDao().getById(restored(item.id))).syncLocalOnly)
    }

    @Test fun oldDeletionWithoutRemoteRecordNeverUploadsAtFirstConnectionOrRetry() = runBlocking {
        val db = database()
        db.reminderDao().save(item)
        legacyDelete(db)
        val queue = db.syncDao().pending(10)
        ReminderRepository(db).save(other)
        connect(db)
        assertEquals(queue, db.syncDao().pending(10))
        assertEquals(other.id, transport.readAll().single().change.recordId)
        repeat(2) {
            assertEquals(0, session(db).synchronize().uploaded)
            assertEquals(queue, db.syncDao().pending(10))
        }
    }

    @Test fun verifiedLostDeletionReceiptIsAcknowledgedWithoutRewritingTheCloud() = runBlocking {
        val db = seed()
        legacyDelete(db)
        val sent = db.syncDao().pending(10).single().toEnvelope()
        transport.putImmutable(sent)
        val before = folder.data.toMap()
        session(db).synchronize()
        assertTrue(db.syncDao().pending(10).isEmpty())
        assertEquals(before, folder.data)
        assertEquals(0, session(db).synchronize().uploaded)
    }

    @Test fun incomingClosedHistoryFromOldScheduleSurvivesReplayAndBackup() = runBlocking {
        val source = seed()
        val phone = database()
        connect(phone)
        val changed = item.copy(dueLocal = "2032-04-11T14:00:00")
        ReminderRepository(phone).saveEdit(changed, false)
        session(phone).synchronize()
        complete(source)
        val completed = source.syncDao().pending(10).single().toEnvelope()
        transport.putImmutable(completed)
        repeat(2) { assertEquals(0, session(phone).synchronize().uploaded) }
        assertEquals("completed", phone.occurrenceDao().getForSeries(item.id).single().state)
        assertNull(phone.reminderDao().getById(item.id)?.lastHandledLocal)
        assertTrue(phone.reminderDao().getById(item.id)!!.active)
        val backup = PocketHubBackup(app, phone).export().inputStream().use { PocketHubBackup.read(it) }
        val copy = database()
        PocketHubBackup(app, copy).restore(backup)
        assertEquals(phone.occurrenceDao().getForSeries(item.id), copy.occurrenceDao().getForSeries(item.id))
        val fresh = database()
        connect(fresh)
        assertEquals("completed", fresh.occurrenceDao().getForSeries(item.id).single().state)
        assertTrue(transport.readAll().none { it.change.isDeletion })
        reconcile(phone)
        assertTrue(alerts.isEmpty())
    }

    @Test fun previousClientPendingDeletionCanBeReviewedOnFirstConnection() = runBlocking {
        seed()
        val db = database()
        db.reminderDao().save(item)
        legacyDelete(db)
        val original = db.syncDao().pending(10)
        val s = session(db)
        val preview = s.prepareFirstSync()
        assertEquals(1, preview.merge.heldDeletionCount)
        assertTrue(preview.merge.conflicts.isEmpty())
        s.confirmFirstSync(preview)
        assertEquals(original, db.syncDao().pending(10))
        assertEquals(ConflictOutcome.RESOLVED, resolve(db, false, conflict(db)))
        assertEquals(item, db.reminderDao().getById(item.id))
        assertTrue(transport.readAll().none { it.change.isDeletion })
    }

    @Test fun higherDeletionCounterCannotEraseAnAlreadyUploadedOfflineRename() = runBlocking {
        val source = seed()
        val phone = database()
        connect(phone)
        ReminderRepository(source).save(item.copy(title = "Source edit"))
        ReminderRepository(source).deleteConfirmed(requireNotNull(source.reminderDao().getById(item.id)))
        val pending = source.syncDao().pending(10)
        ReminderRepository(phone).save(item.copy(title = "Phone edit"))
        val edited = phone.syncDao().pending(10).single()
        assertTrue(pending.last().counter > edited.counter)
        assertEquals(1, session(phone).synchronize().uploaded)
        assertTrue(phone.syncDao().pending(10).isEmpty())
        // A concurrent uploader commits its already-selected batch.
        pending.forEach { transport.putImmutable(it.toEnvelope()) }
        repeat(2) {
            assertEquals(1, session(phone).synchronize().conflicts)
            assertEquals("Phone edit", phone.reminderDao().getById(item.id)?.title)
        }
        assertEquals(ConflictOutcome.RESOLVED, resolve(phone, true, conflict(phone)))
        assertEquals(0, session(phone).synchronize().conflicts)
        assertNull(phone.reminderDao().getById(item.id))
        val kept = requireNotNull(phone.reminderDao().getById(restored(item.id)))
        assertFalse(kept.syncLocalOnly)
        assertEquals("Phone edit", kept.title)
    }

    @Test fun loneCreationThenRemoteDeletionDoesNotCreateAConflict() = runBlocking {
        val source = seed()
        val phone = database()
        connect(phone)
        ReminderRepository(phone).deleteConfirmed(requireNotNull(phone.reminderDao().getById(item.id)))
        assertEquals(1, session(phone).synchronize().uploaded)
        repeat(2) {
            assertEquals(0, session(source).synchronize().conflicts)
            assertTrue(loadSyncConflictViews(source).isEmpty())
            assertNull(source.reminderDao().getById(item.id))
        }
    }
}

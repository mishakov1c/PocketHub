package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import dev.mishakov.pockethub.data.OccurrenceTimingAudit
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OccurrenceAuditExchangeV1Test {
    private val space = "12345678-1234-4123-8123-123456789abc"
    private val slot = "2026-12-17T08:00:00"
    private val moved = "2026-12-18T16:11:00"
    private val clock = Clock.fixed(Instant.parse("2026-12-17T09:10:00Z"), ZoneOffset.UTC)

    private class ProtectedMemoryDirectory(private val space: String) : OccurrenceAuditDirectoryV1 {
        val items = mutableMapOf<String, String>()
        var safe = false
        var reads = 0
        var writes = 0
        override suspend fun requireLiveBinding(spaceId: String) { require(spaceId == space) }
        override suspend fun requireProvenCreateOnly(spaceId: String) { require(spaceId == space && safe) }
        override suspend fun readExact(name: String, maxBytes: Int): String? {
            reads++
            return items[name]?.also { require(it.toByteArray().size <= maxBytes) }
        }
        override suspend fun createOnly(name: String, document: String) {
            writes++
            items.putIfAbsent(name, document)
        }
    }

    @Test fun historyTransfersOnlyAfterAuthoritativeActionAndProtectionAndNeverAppliesReminderChanges() = runBlocking {
        val oldZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val app = RuntimeEnvironment.getApplication()
        val publisher = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
        val receiver = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
        try {
            publisher.syncDao().bindConnection(SyncConnectionEntity(spaceId = space))
            receiver.syncDao().bindConnection(SyncConnectionEntity(spaceId = space))
            val reminder = ReminderEntity("s", "Test", slot, "daily", true, null, null)
            publisher.reminderDao().save(reminder)
            receiver.reminderDao().save(reminder)
            val repo = ReminderOccurrenceRepository(publisher, clock)
            assertTrue(repo.move(reminder.id, listOf(slot), slot, LocalDateTime.parse(moved)).applied)
            val row = publisher.occurrenceDao().getForSeries(reminder.id).single()
            val directory = ProtectedMemoryDirectory(space)
            val outgoing = OccurrenceAuditExchangeV1(publisher, directory)
            val incoming = OccurrenceAuditExchangeV1(receiver, directory)
            assertEquals(OccurrenceAuditExchangeResult.STALE, outgoing.exchange(space, row.id))
            assertEquals(0, directory.reads)
            val pending = publisher.syncDao().pending(1).single()
            publisher.syncDao().acknowledge(pending.deviceId, pending.counter)
            assertEquals(OccurrenceAuditExchangeResult.UNAVAILABLE, outgoing.exchange(space, row.id))
            assertEquals(0, directory.writes)
            // The same accepted payload can exist after rebinding, but private
            // history retained from an old space must not be uploaded there.
            val originalAudit = requireNotNull(OccurrenceTimingAudit.read(row))
            val otherAudit = originalAudit.copy(boundSpaceId = "87654321-4321-4432-8321-abcdef012345")
            publisher.occurrenceDao().save(row.copy(localAudit = otherAudit.encodeLocal()))
            assertEquals(OccurrenceAuditExchangeResult.MISSING, outgoing.exchange(space, row.id))
            assertEquals(0, directory.writes)
            publisher.occurrenceDao().save(row)
            directory.safe = true
            assertEquals(OccurrenceAuditExchangeResult.VERIFIED, outgoing.exchange(space, row.id))
            assertEquals(1, directory.writes)
            assertEquals(OccurrenceAuditExchangeResult.STALE, incoming.exchange(space, row.id))
            val change = SyncChange(row.id, SyncRevision(pending.counter, pending.deviceId), pending.payload, 1)
            SyncJournal(receiver).applyRemote(ReminderSyncCollections.OCCURRENCES, change) { payload ->
                receiver.occurrenceDao().save(ReminderOccurrenceCodec.decode(row.id, requireNotNull(payload)))
            }
            val without = requireNotNull(receiver.occurrenceDao().getById(row.id))
            assertNull(without.localAudit)
            assertEquals(OccurrenceAuditExchangeResult.VERIFIED, incoming.exchange(space, row.id))
            val with = requireNotNull(receiver.occurrenceDao().getById(row.id))
            assertEquals(without, with.copy(localAudit = null))
            assertEquals(OccurrenceTimingAudit.read(row), OccurrenceTimingAudit.read(with))
            assertEquals(reminder, receiver.reminderDao().getById(reminder.id))
            assertTrue(receiver.syncDao().pending(10).isEmpty())
        } finally {
            receiver.close()
            publisher.close()
            TimeZone.setDefault(oldZone)
        }
    }
}

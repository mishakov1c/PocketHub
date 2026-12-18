package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.OccurrenceTimingAudit
import dev.mishakov.pockethub.data.OccurrenceTimingEdit
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import java.io.IOException
import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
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
class OccurrenceAuditCoordinatorV1Test {
    private val space = "12345678-1234-4123-8123-123456789abc"
    private val slot = "2026-12-17T08:00:00"
    private val next = "2026-12-17T12:00:00"
    private val changed = "2026-12-17T09:00:00"

    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), ReminderDatabase::class.java
    ).build()

    private suspend fun seed(db: ReminderDatabase, seq: Long): OccurrenceAuditWireV1.Binding {
        val series = "test-$seq"
        val id = ReminderOccurrenceIdentity.id(series, LocalDateTime.parse(slot))
        val row = ReminderOccurrenceEntity(id, series, slot, OccurrenceState.MOVED.key, next, changedLocal = changed)
        db.occurrenceDao().save(row)
        db.syncDao().saveRecord(SyncRecordEntity(ReminderSyncCollections.OCCURRENCES, id, seq, "another-device",
            ReminderOccurrenceCodec.encode(row), 1))
        return OccurrenceAuditWireV1.Binding(space, SyncRevision(seq, "another-device"), row)
    }

    private abstract class RemoteReadOnly : OccurrenceAuditDirectoryV1 {
        override suspend fun requireLiveBinding(spaceId: String) = Unit
        override suspend fun requireProvenCreateOnly(spaceId: String) = error("A remote head must not be republished")
        override suspend fun createOnly(name: String, document: String) = error("Unexpected remote write")
    }

    @Test fun boundedFairPagesAndOneRetryNeverWriteOrAcknowledge() = runBlocking {
        val db = database()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            db.syncDao().bindConnection(SyncConnectionEntity(spaceId = space))
            val bindings = (1L..7L).map { seed(db, it) }.sortedBy { it.occurrence.id }
            // Exclude an exact head still awaiting authoritative acknowledgment.
            val pending = bindings.last()
            db.syncDao().enqueue(SyncOutboxEntity(pending.revision.deviceId,
                pending.revision.counter, ReminderSyncCollections.OCCURRENCES, pending.occurrence.id,
                ReminderOccurrenceCodec.encode(pending.occurrence), 1))
            val calls = CopyOnWriteArrayList<String>()
            val directory = object : RemoteReadOnly() {
                override suspend fun readExact(name: String, maxBytes: Int): String? {
                    calls += name
                    throw IOException("Deliberate transport failure")
                }
            }
            val coordinator = OccurrenceAuditCoordinatorV1(db, worker, { 1L }) {
                OccurrenceAuditLeaseV1(space, 1, directory) {}
            }
            withTimeout(5_000) { requireNotNull(coordinator.afterAuthoritativePass(space)).join() }
            val names = bindings.map { it.name }
            assertEquals(listOf(names[0], names[0], names[1], names[2], names[3]), calls.toList())
            calls.clear()
            withTimeout(5_000) { requireNotNull(coordinator.afterAuthoritativePass(space)).join() }
            assertEquals(listOf(names[4], names[4], names[5]), calls.toList())
            assertEquals(1, db.syncDao().pending(1).size)
        } finally { worker.cancel(); db.close() }
    }

    @Test fun disconnectCancelsAnInFlightOptionalRead() = runBlocking {
        val db = database()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            db.syncDao().bindConnection(SyncConnectionEntity(spaceId = space))
            val binding = seed(db, 1)
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val directory = object : RemoteReadOnly() {
                override suspend fun readExact(name: String, maxBytes: Int): String? {
                    started.complete(Unit)
                    try { awaitCancellation() } finally { stopped.complete(Unit) }
                }
            }
            val coordinator = OccurrenceAuditCoordinatorV1(db, worker, { 1L }) {
                OccurrenceAuditLeaseV1(space, 1, directory) {}
            }
            val pass = requireNotNull(coordinator.afterAuthoritativePass(space))
            withTimeout(5_000) { started.await() }
            coordinator.cancel(space)
            withTimeout(5_000) { stopped.await(); pass.join() }
            assertTrue(pass.isCancelled)
            assertNull(db.occurrenceDao().getById(binding.occurrence.id)?.localAudit)
        } finally { worker.cancel(); db.close() }
    }

    @Test fun switchedGenerationDiscardsDataReadForTheOldAccountBeforeAnyFurtherNetwork() = runBlocking {
        val db = database()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            db.syncDao().bindConnection(SyncConnectionEntity(spaceId = space))
            val binding = seed(db, 1)
            val generation = AtomicLong(1)
            val calls = AtomicInteger()
            val directory = object : RemoteReadOnly() {
                override suspend fun requireLiveBinding(spaceId: String) { calls.incrementAndGet() }
                override suspend fun readExact(name: String, maxBytes: Int): String {
                    generation.incrementAndGet()
                    return document(binding)
                }
            }
            val coordinator = OccurrenceAuditCoordinatorV1(db, worker, { generation.get() }) {
                val expected = generation.get()
                OccurrenceAuditLeaseV1(space, expected, directory) { check(generation.get() == expected) }
            }
            withTimeout(5_000) { requireNotNull(coordinator.afterAuthoritativePass(space)).join() }
            assertEquals(1, calls.get())
            assertNull(db.occurrenceDao().getById(binding.occurrence.id)?.localAudit)
        } finally { worker.cancel(); db.close() }
    }

    @Test fun oldPassCannotOpenCapabilityOfANewerGenerationWithSameSpaceId() = runBlocking {
        val db = database()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val actualGeneration = AtomicLong(1)
            val captures = AtomicInteger()
            val coordinator = OccurrenceAuditCoordinatorV1(db, worker, { actualGeneration.get() }) {
                captures.incrementAndGet()
                error("The older pass may not construct this newer provider")
            }
            val atAuthoritativeStart = coordinator.snapshotGeneration(space)
            actualGeneration.incrementAndGet()
            withTimeout(5_000) {
                requireNotNull(coordinator.afterAuthoritativePass(space, atAuthoritativeStart)).join()
            }
            assertEquals(0, captures.get())
        } finally { worker.cancel(); db.close() }
    }

    @Test fun generationFailureAtPostSaveCheckpointRollsBackMetadata() = runBlocking {
        val db = database()
        try {
            db.syncDao().bindConnection(SyncConnectionEntity(spaceId = space))
            val binding = seed(db, 1)
            val directory = object : RemoteReadOnly() {
                override suspend fun readExact(name: String, maxBytes: Int) = document(binding)
            }
            val checks = AtomicInteger()
            val result = OccurrenceAuditExchangeV1(db, directory) {
                // The ninth/last guard is inside the transaction, after save.
                check(checks.incrementAndGet() < 9)
            }.exchange(space, binding.occurrence.id)
            assertEquals(9, checks.get())
            assertEquals(OccurrenceAuditExchangeResult.UNAVAILABLE, result)
            assertEquals(binding.occurrence, db.occurrenceDao().getById(binding.occurrence.id))
        } finally { db.close() }
    }

    private fun document(binding: OccurrenceAuditWireV1.Binding) = OccurrenceAuditWireV1.encode(binding,
        OccurrenceTimingAudit(listOf(OccurrenceTimingEdit(OccurrenceState.MOVED, slot, next, changed)), false))
}

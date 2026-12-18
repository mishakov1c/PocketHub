package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class OccurrenceAuditHeadV1(val id: String, val revision: SyncRevision, val payloadHash: String)

/** Supplied only by an explicitly opted-in, qualified provider/profile. Capture uses local state, not network. */
internal fun interface OccurrenceAuditCapabilityV1 {
    fun capture(spaceId: String): OccurrenceAuditLeaseV1?
}

internal data class OccurrenceAuditLeaseV1(
    val spaceId: String,
    val generation: Long,
    val directory: OccurrenceAuditDirectoryV1,
    /** Must fail immediately if this exact account/config generation no longer owns the connection. */
    val requireCurrent: () -> Unit
)

/**
 * Consumes normal committed evidence, never participates in committing it.
 * One bounded page per pass, an exact key per accepted head, one extra attempt
 * total, and no new scheduler work or bindings. Defaults to no integration.
 */
internal class OccurrenceAuditCoordinatorV1(
    private val db: ReminderDatabase,
    private val scope: CoroutineScope,
    /** Cheap local generation read; does not create a provider or do I/O. */
    private val profileGeneration: (String) -> Long?,
    private val capability: OccurrenceAuditCapabilityV1
) {
    private val monitor = Any()
    private var owner: Pair<String, Long>? = null
    private var requestedOwner: Pair<String, Long>? = null
    private var requestSerial = 0L
    private var cursor = ""
    private var active: Job? = null

    fun snapshotGeneration(spaceId: String): Long? = try {
        profileGeneration(spaceId)
    } catch (_: Exception) { null }

    /** Non-blocking observer of a pass which began in this exact generation. */
    fun afterAuthoritativePass(spaceId: String, expectedGeneration: Long? = snapshotGeneration(spaceId)): Job? {
        if (expectedGeneration == null) return null
        val requested = spaceId to expectedGeneration
        val worker = synchronized(monitor) {
            if (requestedOwner == requested && active?.isCompleted == false) return active
            active?.cancel()
            requestedOwner = requested
            val serial = ++requestSerial
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    withTimeoutOrNull(PASS_TIMEOUT_MS) {
                        if (snapshotGeneration(spaceId) != expectedGeneration) return@withTimeoutOrNull
                        val lease = capability.capture(spaceId)?.takeIf {
                            it.spaceId == spaceId && it.generation == expectedGeneration
                        }
                            ?: return@withTimeoutOrNull
                        checkLease(lease)
                        val key = lease.spaceId to lease.generation
                        val startAfter = synchronized(monitor) {
                            if (requestSerial != serial) null else {
                                if (owner != key) {
                                    owner = key
                                    cursor = ""
                                }
                                cursor
                            }
                        } ?: return@withTimeoutOrNull
                        runPage(lease, key, serial, startAfter)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // This observer must never affect reminders, their status, or delivery.
                }
            }.also { active = it }
        }
        worker.start()
        return worker
    }

    fun cancel(spaceId: String): Unit = synchronized(monitor) {
        if (requestedOwner?.first == spaceId) {
            active?.cancel()
            active = null
            requestedOwner = null
            owner = null
            requestSerial++
            cursor = ""
        }
    }

    private suspend fun runPage(lease: OccurrenceAuditLeaseV1, key: Pair<String, Long>, serial: Long, after: String) {
        checkLease(lease)
        val records = db.withTransaction {
            checkLease(lease)
            if (db.syncDao().connection()?.spaceId != lease.spaceId) return@withTransaction emptyList()
            db.syncDao().acceptedAuditPage(after, PAGE_LIMIT)
        }
        val exchange = OccurrenceAuditExchangeV1(db, lease.directory) {
            check(snapshotGeneration(lease.spaceId) == lease.generation)
            lease.requireCurrent()
        }
        var retries = MAX_EXTRA_ATTEMPTS
        for (record in records) {
            checkLease(lease)
            // Advance before I/O: a timed-out head cannot starve later rows.
            synchronized(monitor) { if (owner == key && requestSerial == serial) cursor = record.recordId }
            val head = try {
                val payload = ReminderOccurrenceCodec.decode(record.recordId, requireNotNull(record.payload))
                OccurrenceAuditHeadV1(record.recordId, SyncRevision(record.counter, record.deviceId),
                    OccurrenceAuditWireV1.fingerprint(payload))
            } catch (_: IllegalArgumentException) { null }
            if (head != null) {
                val outcome = exchange.exchange(lease.spaceId, head.id, head)
                if (outcome == OccurrenceAuditExchangeResult.UNAVAILABLE && retries > 0) {
                    checkLease(lease)
                    retries--
                    exchange.exchange(lease.spaceId, head.id, head)
                }
            }
            checkLease(lease)
        }
        if (records.size < PAGE_LIMIT) synchronized(monitor) { if (owner == key && requestSerial == serial) cursor = "" }
    }

    private suspend fun checkLease(lease: OccurrenceAuditLeaseV1) {
        currentCoroutineContext().ensureActive()
        check(snapshotGeneration(lease.spaceId) == lease.generation)
        lease.requireCurrent()
    }

    private companion object {
        const val PAGE_LIMIT = 4
        const val MAX_EXTRA_ATTEMPTS = 1
        const val PASS_TIMEOUT_MS = 20_000L
    }
}

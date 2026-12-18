package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class OccurrenceAuditHeadV1(val id: String, val revision: SyncRevision, val payloadHash: String)

/** Supplied only by an explicitly opted-in, qualified provider/profile. */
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
    private val capability: OccurrenceAuditCapabilityV1
) {
    private val monitor = Any()
    private var owner: Pair<String, Long>? = null
    private var cursor = ""
    private var active: Job? = null

    /** Non-blocking optional observer; a capability error cannot change normal sync. */
    fun afterAuthoritativePass(spaceId: String): Job? {
        val lease = try {
            capability.capture(spaceId)?.takeIf { it.spaceId == spaceId }?.also { it.requireCurrent() }
        } catch (_: Exception) { null } ?: return null
        val key = lease.spaceId to lease.generation
        val worker = synchronized(monitor) {
            if (owner == key && active?.isCompleted == false) return active
            if (owner != key) {
                active?.cancel()
                owner = key
                cursor = ""
            }
            val startAfter = cursor
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    withTimeoutOrNull(PASS_TIMEOUT_MS) { runPage(lease, key, startAfter) }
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
        if (owner?.first == spaceId) {
            active?.cancel()
            active = null
            owner = null
            cursor = ""
        }
    }

    private suspend fun runPage(lease: OccurrenceAuditLeaseV1, key: Pair<String, Long>, after: String) {
        checkLease(lease)
        val records = db.withTransaction {
            checkLease(lease)
            if (db.syncDao().connection()?.spaceId != lease.spaceId) return@withTransaction emptyList()
            db.syncDao().acceptedAuditPage(after, PAGE_LIMIT)
        }
        val exchange = OccurrenceAuditExchangeV1(db, lease.directory, lease.requireCurrent)
        var retries = MAX_EXTRA_ATTEMPTS
        for (record in records) {
            checkLease(lease)
            // Advance before I/O: a timed-out head cannot starve later rows.
            synchronized(monitor) { if (owner == key) cursor = record.recordId }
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
        if (records.size < PAGE_LIMIT) synchronized(monitor) { if (owner == key) cursor = "" }
    }

    private suspend fun checkLease(lease: OccurrenceAuditLeaseV1) {
        currentCoroutineContext().ensureActive()
        lease.requireCurrent()
    }

    private companion object {
        const val PAGE_LIMIT = 4
        const val MAX_EXTRA_ATTEMPTS = 1
        const val PASS_TIMEOUT_MS = 20_000L
    }
}

package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.OccurrenceTimingAudit
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import kotlinx.coroutines.CancellationException

/** Adapter must restrict all operations to the already-bound private audit child. */
internal interface OccurrenceAuditDirectoryV1 {
    suspend fun requireLiveBinding(spaceId: String)
    /** Must prove atomic create, rejected overwrite, and unchanged readback in this child. */
    suspend fun requireProvenCreateOnly(spaceId: String)
    /** Exact key only, no listing; enforce the byte bound at the transport. */
    suspend fun readExact(name: String, maxBytes: Int): String?
    suspend fun createOnly(name: String, document: String)
}

internal enum class OccurrenceAuditExchangeResult { VERIFIED, MISSING, STALE, UNAVAILABLE }

/**
 * Optional one-occurrence exchange; no reminder acknowledgments, actions,
 * delivery state, scheduler calls, discovery, or writes before conformance.
 */
internal class OccurrenceAuditExchangeV1(
    private val db: ReminderDatabase,
    private val directory: OccurrenceAuditDirectoryV1
) {
    private data class Snapshot(
        val binding: OccurrenceAuditWireV1.Binding,
        val row: ReminderOccurrenceEntity,
        val ownedRevision: Boolean
    )

    suspend fun exchange(spaceId: String, occurrenceId: String): OccurrenceAuditExchangeResult = try {
        exchangeBound(spaceId, occurrenceId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        OccurrenceAuditExchangeResult.UNAVAILABLE
    }

    private suspend fun exchangeBound(spaceId: String, occurrenceId: String): OccurrenceAuditExchangeResult {
        val snapshot = db.withTransaction { current(spaceId, occurrenceId) }
            ?: return OccurrenceAuditExchangeResult.STALE
        val binding = snapshot.binding
        directory.requireLiveBinding(spaceId)
        var document = directory.readExact(binding.name, OccurrenceAuditWireV1.MAX_BYTES)
        if (document == null) {
            val local = OccurrenceTimingAudit.read(snapshot.row)
            if (!snapshot.ownedRevision || local?.boundSpaceId != spaceId) return OccurrenceAuditExchangeResult.MISSING
            val serialized = OccurrenceAuditWireV1.encode(binding, requireNotNull(local))
            directory.requireProvenCreateOnly(spaceId)
            if (db.withTransaction { current(spaceId, occurrenceId)?.binding } != binding)
                return OccurrenceAuditExchangeResult.STALE
            directory.requireLiveBinding(spaceId)
            directory.createOnly(binding.name, serialized)
            document = directory.readExact(binding.name, OccurrenceAuditWireV1.MAX_BYTES)
            require(document == serialized)
        }
        val remote = OccurrenceAuditWireV1.decode(binding, binding.name, requireNotNull(document))
            .copy(boundSpaceId = spaceId)
        directory.requireLiveBinding(spaceId)
        return db.withTransaction {
            val latest = current(spaceId, occurrenceId) ?: return@withTransaction OccurrenceAuditExchangeResult.STALE
            if (latest.binding != binding) return@withTransaction OccurrenceAuditExchangeResult.STALE
            val existing = OccurrenceTimingAudit.read(latest.row)
            if (existing != null && existing != remote) return@withTransaction OccurrenceAuditExchangeResult.UNAVAILABLE
            if (existing == null) db.occurrenceDao().save(latest.row.copy(localAudit = remote.encodeLocal()))
            OccurrenceAuditExchangeResult.VERIFIED
        }
    }

    /** Call only inside the same transaction as the optional metadata update. */
    private suspend fun current(spaceId: String, id: String): Snapshot? {
        val dao = db.syncDao()
        if (dao.connection()?.spaceId != spaceId) return null
        val accepted = dao.record(ReminderSyncCollections.OCCURRENCES, id) ?: return null
        if (accepted.schemaVersion != 1 || dao.hasPendingRevision(accepted.deviceId, accepted.counter)) return null
        val payload = accepted.payload ?: return null
        val authoritative = ReminderOccurrenceCodec.decode(id, payload)
        val row = db.occurrenceDao().getById(id) ?: return null
        if (authoritative.stateValue()?.isDeliverable != true ||
            OccurrenceAuditWireV1.fingerprint(row) != OccurrenceAuditWireV1.fingerprint(authoritative)) return null
        if (dao.record(ReminderSyncCollections.LOCAL_CONFLICT, id) != null) return null
        return Snapshot(OccurrenceAuditWireV1.Binding(spaceId,
            SyncRevision(accepted.counter, accepted.deviceId), authoritative), row,
            dao.clock()?.deviceId == accepted.deviceId)
    }
}

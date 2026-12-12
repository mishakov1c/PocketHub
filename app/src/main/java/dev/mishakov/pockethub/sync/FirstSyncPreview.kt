package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.isScheduledSlot

/** Logical state only: delivery markers remain device-local. */
internal data class FirstSyncState(
    val reminders: Map<String, String>,
    val occurrences: Map<String, String>,
    val records: List<SyncRecordEntity>,
    val pending: List<SyncOutboxEntity>
)

/**
 * First connection never silently replaces or removes an existing record.
 * Same-ID divergent content and live/tombstone collisions require resolution.
 * Names are not identities. The preview is in-memory and bound to its engine.
 */
internal class FirstSyncPreview private constructor(
    internal val owner: Any,
    internal val local: FirstSyncState,
    internal val inventory: Map<SyncRevision, SyncEnvelope>,
    val remindersToDownload: Int,
    val remindersToUpload: Int,
    val occurrencesToDownload: Int,
    val occurrencesToUpload: Int,
    val conflicts: Set<Pair<String, String>>
) {
    companion object {
        internal fun create(
            owner: Any,
            local: FirstSyncState,
            inventory: Map<SyncRevision, SyncEnvelope>
        ): FirstSyncPreview {
            val remote = inventory.values
                .groupBy { it.collection to it.change.recordId }
                .mapValues { (_, changes) -> changes.maxBy { it.revision }.change.payload }
            val localPayloads = mutableMapOf<Pair<String, String>, String?>()
            for (record in local.records) {
                localPayloads[record.collection to record.recordId] = record.payload
            }
            for ((id, payload) in local.reminders) {
                localPayloads[ReminderSyncCollections.REMINDERS to id] = payload
            }
            for ((id, payload) in local.occurrences) {
                localPayloads[ReminderSyncCollections.OCCURRENCES to id] = payload
            }
            fun canonical(key: Pair<String, String>, payload: String?): String? =
                payload?.let {
                    if (key.first == ReminderSyncCollections.REMINDERS)
                        ReminderSyncCodec.encode(ReminderSyncCodec.decode(key.second, it))
                    else ReminderOccurrenceCodec.encode(ReminderOccurrenceCodec.decode(key.second, it))
                }

            val conflicts = mutableSetOf<Pair<String, String>>()
            // A previously acknowledged revision missing from the chosen space
            // may indicate a different account or incomplete cloud history.
            // Do not silently treat that as a fresh upload.
            val pendingRevisions = local.pending.map { SyncRevision(it.counter, it.deviceId) }.toSet()
            for (record in local.records) {
                val revision = SyncRevision(record.counter, record.deviceId)
                if (revision !in inventory && revision !in pendingRevisions) {
                    conflicts.add(record.collection to record.recordId)
                }
            }
            for ((key, payload) in remote) {
                if (localPayloads.containsKey(key) &&
                    canonical(key, localPayloads[key]) != canonical(key, payload)) {
                    conflicts.add(key)
                }
            }
            // Never retire an occurrence as a hidden side effect of first sync.
            val merged = localPayloads + remote
            for ((key, payload) in merged) {
                if (key.first != ReminderSyncCollections.OCCURRENCES || payload == null) continue
                val occurrence = ReminderOccurrenceCodec.decode(key.second, payload)
                val parent = merged[ReminderSyncCollections.REMINDERS to occurrence.seriesId]
                    ?.let { ReminderSyncCodec.decode(occurrence.seriesId, it) }
                if (parent == null || !parent.isScheduledSlot(requireNotNull(
                        occurrence.originalDateTime()))) {
                    conflicts.add(key)
                }
            }
            fun additions(
                source: Map<Pair<String, String>, String?>,
                target: Map<Pair<String, String>, String?>,
                collection: String
            ) = source.count { (key, payload) ->
                key.first == collection && payload != null && !target.containsKey(key)
            }
            return FirstSyncPreview(owner, local, inventory.toMap(),
                additions(remote, localPayloads, ReminderSyncCollections.REMINDERS),
                additions(localPayloads, remote, ReminderSyncCollections.REMINDERS),
                additions(remote, localPayloads, ReminderSyncCollections.OCCURRENCES),
                additions(localPayloads, remote, ReminderSyncCollections.OCCURRENCES),
                conflicts.toSet())
        }
    }
}

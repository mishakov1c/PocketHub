package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.data.canReturnToInbox
import dev.mishakov.pockethub.data.scheduleIssue
import dev.mishakov.pockethub.data.isScheduledSlot
import dev.mishakov.pockethub.sync.transport.*
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal class SnapshotPending : IllegalStateException("Previous publication needs verification")
internal class SnapshotRemoteConflict : IllegalStateException("Ambiguous reminder state")
internal class SnapshotMigrationRequired : IllegalStateException("Reminder snapshot migration requires confirmation")

/** Receipt and inventory metadata are local-only Room rows, scoped to the binding.
 * The file cache is disposable. In particular it never supplies an upload receipt. */
internal class SnapshotSession(
    private val database: ReminderDatabase,
    private val root: ImmutableObjectStore,
    private val directory: ReminderSnapshotDirectory,
    private val files: File,
    private val migrate: Boolean,
    private val validate: () -> Unit
) {
    private val dao = database.syncDao()
    private var space = ""
    private var heads = emptyMap<String, SnapshotKey>()
    private var inbox = InboxInventory(null, null, emptyMap())
    private var candidateCount = 0
    private var explicitRecovery = false
    fun allowInboxRecovery() { explicitRecovery = true }
    private var remote = emptyList<SyncEnvelope>()
    private var own = emptyList<SyncEnvelope>()
    private val authors = mutableMapOf<String, List<SyncEnvelope>>()
    private var competingFields = false
    private var seen = emptyMap<String, Long>()
    private var initial = false
    private var missing = false
    var importingLegacy = false
        private set
    private val fresh = hashSetOf<String>()
    private val activeOrigins = hashSetOf<String>()
    private val source = mutableMapOf<SyncRevision, SnapshotKey>()

    companion object {
        const val LOCAL = "local_snapshot_v2"
        suspend fun initialized(dao: SyncDao, space: String) = dao.record(LOCAL, space) != null
        suspend fun prepared(dao: SyncDao, space: String) = dao.record(LOCAL, "prepared:$space") != null
        suspend fun unfinished(dao: SyncDao, space: String) =
            dao.record(LOCAL, "plan:$space") != null || dao.record(LOCAL, "cleanup:$space") != null
    }

    /** Persist the already confirmed transition in the same transaction as
     * the first merge. A crash before freezing an upload, or an unresolved
     * conflict, can resume without starting a second import procedure. */
    suspend fun markPrepared() {
        if (dao.connection()?.spaceId == space && inbox.prepared != null) {
            val local = dao.inboxLocalState(space)
            dao.saveInboxLocalState(space, local.copy(prepared = inbox.prepared?.first?.name, active = inbox.active?.first?.name))
        }
        if (initial && !prepared(dao,space)) {
            dao.saveRecord(SyncRecordEntity(LOCAL, "prepared:$space", 1, space,
                if (importingLegacy) "legacy" else "snapshot", 2))
        }
    }

    suspend fun requireUnboundEmpty() {
        validate()
        require(directory.listIfPresent().isNullOrEmpty()) { "Missing marker for existing snapshots" }
    }

    private suspend fun pinned(): Map<String, SnapshotKey> {
        val raw = dao.record(LOCAL, space)?.payload ?: return emptyMap()
        val names = JSONArray(raw)
        return List(names.length()) { SnapshotKey.parse(names.getString(it)) }.associateBy { it.owner }
    }

    private suspend fun pin(next: Map<String, SnapshotKey>) {
        require(dao.connection()?.spaceId == space)
        dao.saveRecord(SyncRecordEntity(LOCAL, space, 1, space,
            JSONArray(next.values.map { it.name }).toString(), 2))
    }

    private fun file(key: SnapshotKey) = File(files, key.name)
    private fun cache(key: SnapshotKey, raw: String) {
        require(files.isDirectory || files.mkdirs())
        val target = file(key)
        val tmp = File.createTempFile("snap", ".tmp", files)
        try {
            FileOutputStream(tmp).use { it.write(raw.toByteArray()); it.fd.sync() }
            check(tmp.renameTo(target))
        } finally { tmp.delete() }
    }

    private fun staleEvidence(key: SnapshotKey): File = File(File(files, "inbox-stale-evidence/$space"), key.name)

    private suspend fun preserveLateLegacy(key: SnapshotKey, raw: String) {
        if (dao.connection()?.spaceId != space) return
        // Mark the incident durably before depending on local evidence storage.
        // A missing/full/unreadable cache can never turn it into safe recovery.
        database.withTransaction {
            val current = dao.inboxLocalState(space)
            dao.saveInboxLocalState(space, current.copy(blocked = true, stale = current.stale + key.name))
        }
        val target = staleEvidence(key)
        val folder = requireNotNull(target.parentFile)
        require(folder.isDirectory || folder.mkdirs())
        if (target.isFile) {
            require(target.readText(Charsets.UTF_8) == raw) { "Legacy recovery evidence changed" }
            return
        }
        val tmp = File.createTempFile("legacy-", ".tmp", folder)
        try {
            FileOutputStream(tmp).use { it.write(raw.toByteArray(Charsets.UTF_8)); it.fd.sync() }
            check(tmp.renameTo(target))
            require(target.readText(Charsets.UTF_8) == raw)
        } finally { tmp.delete() }
    }

    private suspend fun readHead(key: SnapshotKey, recoverPlan: Boolean = false,
        retainLateLegacy: Boolean = false): ReminderSnapshot {
        val raw = directory.readForVerification(key.name)
        val snapshot = ReminderSnapshot.decode(space, key.name, raw)
        if (retainLateLegacy && snapshot.gate == null) preserveLateLegacy(key, raw)
        fresh.add(key.name)
        transferCount("downloaded")
        // Only an interrupted PUT needs durable bytes. An ordinary read must
        // not depend on local storage or rewrite every head on every poll.
        if (recoverPlan) cache(key, raw)
        return snapshot
    }

    /** Read both immutable control objects and the latest regular head of every
     * author; controls are never compacted, retired or used as journal data. */
    private suspend fun scanInbox(recoverName: String? = null, initialRead: Boolean = false): InboxInventory {
        val local = dao.inboxLocalState(space)
        val control = historyDigest(InboxGate.controlWriter(space))
        var sawControl = false
        try {
            validate()
            require(SyncSpaceIdentity.decode(root.readForVerification(SyncSpaceIdentity.OBJECT_NAME)).id == space)
            val names = directory.listIfPresent()
            if (initialRead) missing = names == null
            require(names != null || initial) { "Snapshot directory missing" }
            val candidates = names.orEmpty().map(SnapshotKey::parse)
            sawControl = candidates.any { it.owner == control }
            candidateCount = candidates.size
            require(candidateCount <= 512 && candidates.map { it.owner to it.seq }.distinct().size == candidateCount)
            val selected = candidates.filter { it.owner == control } + candidates.filter { it.owner != control }
                .groupBy { it.owner }.values.map { rows -> rows.maxBy { it.seq } }
            val activeObjectPresent = local.active != null || candidates.any { it.owner == control && it.seq == 2L }
            val inventory = validateInboxInventory(space, selected.map { key ->
                key to readHead(key, recoverPlan = key.name == recoverName,
                    retainLateLegacy = activeObjectPresent && key.owner != control)
            }, local)
            val sticky = dao.inboxLocalState(space)
            if (sticky.stale.isNotEmpty()) {
                if (!explicitRecovery || !inventory.activePhase) throw InboxOldClient()
                val currentRecords = inventory.regular.values.flatMap { it.second.records }
                    .groupBy { it.revision }
                // Do not accept disappearance of the late object as proof of
                // reconciliation. Every exact captured revision (including the
                // raw legacy payload or tombstone) must be present in the
                // verified active inventory after the user's explicit review.
                for (name in sticky.stale) {
                    val key = SnapshotKey.parse(name)
                    val path = staleEvidence(key)
                    if (!path.isFile) throw InboxOldClient()
                    val old = ReminderSnapshot.decode(space, name, path.readText(Charsets.UTF_8))
                    if (old.gate != null || old.records.any { record ->
                            currentRecords[record.revision]?.contains(record) != true
                        }) throw InboxOldClient()
                }
                database.withTransaction {
                    val latest = dao.inboxLocalState(space)
                    require(latest.stale == sticky.stale)
                    dao.saveInboxLocalState(space, latest.copy(stale = emptySet()))
                }
            }
            // Include devices joined after PREPARE/ACTIVE in durable known set.
            for ((owner, prior) in pinned()) {
                val current = requireNotNull(inventory.regular[owner]) { "Missing known snapshot" }.first
                require(current == prior || current.seq > prior.seq) { "Snapshot rollback or fork" }
            }
            if (dao.connection()?.spaceId == space && (local.prepared != null || local.stale.isNotEmpty() || sawControl)) {
                database.withTransaction {
                    val current = dao.inboxLocalState(space)
                    require(current.active == null || current.active == inventory.active?.first?.name)
                    dao.saveInboxLocalState(space, current.copy(prepared = inventory.prepared?.first?.name,
                        active = inventory.active?.first?.name, blocked = false,
                        readyIntent = current.readyIntent && !inventory.activePhase))
                }
            }
            return inventory
        } catch (error: Exception) {
            // A missing object, malformed body, or missing known device is a
            // blocker. A transient network outage alone keeps offline use.
            val missingObject = error is java.io.IOException && error.message?.contains("HTTP 404") == true
            if ((error !is java.io.IOException || missingObject) && error !is kotlinx.coroutines.CancellationException &&
                dao.connection()?.spaceId == space && (local.prepared != null || local.stale.isNotEmpty() || sawControl)) {
                database.withTransaction { dao.saveInboxLocalState(space, dao.inboxLocalState(space).copy(blocked = true)) }
            }
            throw error
        }
    }

    private suspend fun checkInbox(expected: InboxInventory = inbox, target: SnapshotKey? = null): InboxInventory {
        val current = scanInbox()
        val targetOwner = target?.owner
        val expectedNames = if (target == null) expected.observedNames else
            (expected.observedNames.filter { SnapshotKey.parse(it).owner != targetOwner ||
                targetOwner == historyDigest(InboxGate.controlWriter(space)) } + target.name).distinct().sorted()
        if (current.observedNames != expectedNames) {
            if (current.activePhase && dao.connection()?.spaceId == space)
                database.withTransaction { dao.saveInboxLocalState(space, dao.inboxLocalState(space).copy(blocked = true)) }
            throw SnapshotPending()
        }
        return current
    }

    // The normal outbox remains authoritative. Only retire an old terminal
    // revision when the current, fully verified heads prove that no edit is
    // lost. This is local bookkeeping, never a fabricated upload receipt.
    private data class LegacyRetirement(
        val row: SyncOutboxEntity,
        val root: SyncRecordEntity,
        val current: SyncRecordEntity,
        val covered: SyncEnvelope?
    )
    private var legacyRetirementProofs = emptyList<LegacyRetirement>()

    // An immutable series ID is never reused after deletion. The null root
    // payload carries no epoch, so only exact same-author ordering and the
    // decoded, generation-bound slot identity can establish supersession.
    private data class DeletedRootRetirement(
        val rows: List<SyncOutboxEntity>,
        val root: SyncRecordEntity,
        val current: SyncRecordEntity
    )
    private var deletedRootRetirementProofs = emptyList<DeletedRootRetirement>()

    private fun SyncRecordEntity.asEnvelope() = SyncEnvelope(collection,
        SyncChange(recordId, SyncRevision(counter,deviceId),payload,schemaVersion))

    private suspend fun deletedRootRetirements(): List<DeletedRootRetirement> {
        if (initial || importingLegacy || missing || competingFields || inbox.regular.isEmpty() ||
            dao.connection()?.spaceId != space || unfinished(dao,space) || prepared(dao,space) ||
            dao.record(LOCAL,gatePlanKey(space)) != null || heads.isEmpty() ||
            heads.values.any { it.name !in fresh }) return emptyList()
        val gate = dao.inboxLocalState(space)
        if (gate.blocked || gate.withdrawing || gate.readyIntent || gate.stale.isNotEmpty()) return emptyList()
        if (inbox.gate == null) {
            if (gate.active != null || gate.prepared != null) return emptyList()
        } else if (!inbox.activePhase || gate.active != inbox.active?.first?.name ||
            inbox.regular.values.any { it.second.gate?.phase != "active" }) return emptyList()

        // Inspect raw validated heads, not the compacted union: compaction
        // intentionally hides obsolete children beneath a deleted root.
        val observed = inbox.regular.values.flatMap { it.second.records }.distinct()
        val pending = dao.pending(Int.MAX_VALUE)
        val writer = dao.clock()?.deviceId ?: return emptyList()
        val collection = ReminderSyncCollections.OCCURRENCES
        val roots = ReminderSyncCollections.REMINDERS
        val conflictedSlots = dao.conflicts().mapTo(hashSetOf()) { it.recordId }
        val conflictedRoots = dao.seriesConflicts().mapTo(hashSetOf()) { it.recordId }
        val restoreHolds = dao.unverifiedRestores().toSet()
        val result = mutableListOf<DeletedRootRetirement>()
        for ((id, unsorted) in pending.filter { it.collection == collection }.groupBy { it.recordId }) {
            if (id in conflictedSlots || database.occurrenceDao().getById(id) != null) continue
            val rows = unsorted.sortedBy { it.counter }
            val actions = rows.mapNotNull { row ->
                row.payload?.let { payload -> runCatching {
                    ReminderOccurrenceCodec.decode(id,payload,row.schemaVersion)
                }.getOrNull() }
            }
            if (actions.size != rows.size || actions.isEmpty()) continue
            val action = actions.first()
            if (actions.any { it.id != id || it.seriesId != action.seriesId ||
                    it.originalSlot != action.originalSlot || it.scheduleEpoch != action.scheduleEpoch ||
                    it.state !in setOf("skipped","completed") || it.state != action.state ||
                    it.effectiveLocal != action.effectiveLocal || it.baseCounter != action.baseCounter ||
                    it.baseDevice != action.baseDevice } ||
                rows.any { it.deviceId != writer || it.schemaVersion != rows.first().schemaVersion }) continue
            val rootId = action.seriesId
            if (rootId in conflictedRoots || rootId in restoreHolds ||
                pending.any { it.collection == roots && it.recordId == rootId } ||
                dao.record(LOCAL,heldInboxKey(roots,rootId)) != null ||
                database.reminderDao().getById(rootId) != null ||
                database.occurrenceDao().getForSeries(rootId).isNotEmpty()) continue
            if (rows.any { dao.inboxHeld(it) ||
                    dao.record(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,it.deliveryKey()) != null }) continue
            val root = dao.record(roots,rootId) ?: continue
            if (root.payload != null || root.deviceId != writer || rows.any { it.counter >= root.counter }) continue
            val rootEnvelope = root.asEnvelope()
            val rootHeads = observed.filter { it.collection == roots && it.change.recordId == rootId }
            if (rootEnvelope !in rootHeads || rootHeads.any { e ->
                    e != rootEnvelope && (e.change.isDeletion || e.revision.counter >= root.counter ||
                        runCatching { ReminderSyncCodec.decode(rootId,requireNotNull(e.change.payload),e.change.schemaVersion)
                            .scheduleEpoch != action.scheduleEpoch }.getOrDefault(true))
                }) continue
            val current = dao.record(collection,id) ?: continue
            if (current.asEnvelope() != rows.last().toEnvelope()) continue
            // A pending terminal chain may be old history, but another
            // actual slot variant or explicit conflict decision is not.
            if (observed.any { it.collection == collection && it.change.recordId == id }) continue
            if (dao.record(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,id) != null) continue
            val base = dao.record(LOCAL,snapshotBaseId(collection,id))
            if (base != null && rows.none { row -> row.deviceId == base.deviceId &&
                    row.counter == base.counter && row.payload == base.payload &&
                    row.schemaVersion == base.schemaVersion }) continue
            result += DeletedRootRetirement(rows,root,current)
        }
        return result
    }

    private fun oldTerminal(action: dev.mishakov.pockethub.data.ReminderOccurrenceEntity, today: LocalDate): Boolean =
        action.scheduleEpoch == null && action.stateValue()?.isDeliverable == false &&
            action.originalDateTime()!!.toLocalDate() < today &&
            (action.effectiveDateTime()?.toLocalDate() ?: LocalDate.MIN) < today

    private fun sameTerminal(
        a: dev.mishakov.pockethub.data.ReminderOccurrenceEntity,
        b: dev.mishakov.pockethub.data.ReminderOccurrenceEntity,
        today: LocalDate
    ): Boolean = oldTerminal(a, today) && oldTerminal(b, today) &&
        a.id == b.id && a.seriesId == b.seriesId && a.originalSlot == b.originalSlot &&
        a.state == b.state && a.effectiveLocal == b.effectiveLocal

    private fun terminal(envelope: SyncEnvelope, today: LocalDate): dev.mishakov.pockethub.data.ReminderOccurrenceEntity? =
        envelope.change.payload?.takeIf { envelope.change.schemaVersion == 1 }?.let {
            ReminderOccurrenceCodec.decode(envelope.change.recordId, it, 1).takeIf { action -> oldTerminal(action, today) }
        }

    private suspend fun legacyRetirements(): List<LegacyRetirement> {
        if (initial || importingLegacy || missing || competingFields || inbox.regular.isEmpty() ||
            dao.connection()?.spaceId != space || unfinished(dao, space) || prepared(dao, space) ||
            dao.record(LOCAL, gatePlanKey(space)) != null || dao.conflicts().isNotEmpty() ||
            dao.seriesConflicts().isNotEmpty() || dao.unverifiedRestores().isNotEmpty()) return emptyList()
        val gate = dao.inboxLocalState(space)
        if (gate.blocked || gate.withdrawing || gate.readyIntent || gate.stale.isNotEmpty()) return emptyList()
        if (inbox.gate == null) {
            if (gate.active != null || gate.prepared != null) return emptyList()
        } else {
            if (!inbox.activePhase || gate.active != inbox.active?.first?.name ||
                inbox.regular.values.any { it.second.gate?.phase != "active" }) return emptyList()
        }
        // Every current head must have been fetched and content-validated in
        // this inventory; names or old cache files alone are not evidence.
        if (heads.values.any { it.name !in fresh }) return emptyList()
        val pending = dao.pending(Int.MAX_VALUE)
        val writer = dao.clock()?.deviceId ?: return emptyList()
        val today = LocalDate.now()
        val collection = ReminderSyncCollections.OCCURRENCES
        val seriesCollection = ReminderSyncCollections.REMINDERS
        val byHead = inbox.regular.values.map { it.second.records }
        val allSlots = byHead.flatten().filter { it.collection == collection }
            .groupBy { it.change.recordId }
        val proved = mutableListOf<LegacyRetirement>()
        for ((id, rows) in pending.filter { it.collection == collection }.groupBy { it.recordId }) {
            val row = rows.singleOrNull() ?: continue
            val payload = row.payload ?: continue
            if (row.schemaVersion != 1 || row.deviceId != writer ||
                database.occurrenceDao().getById(id) != null || dao.inboxHeld(row) ||
                dao.record(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE, row.deliveryKey()) != null) continue
            val action = ReminderOccurrenceCodec.decode(id, payload, 1)
            if (!oldTerminal(action, today)) continue
            val rootId = action.seriesId
            if (pending.any { it.collection == seriesCollection && it.recordId == rootId } ||
                dao.record(LOCAL, heldInboxKey(seriesCollection, rootId)) != null) continue
            val root = dao.record(seriesCollection, rootId) ?: continue
            if (root.schemaVersion != 1 || root.payload == null) continue
            val expectedRoot = SyncEnvelope(seriesCollection, SyncChange(rootId,
                SyncRevision(root.counter, root.deviceId), root.payload, root.schemaVersion))
            val scheduled = ReminderSyncCodec.decode(rootId, root.payload, 1)
            val actual = database.reminderDao().getById(rootId) ?: continue
            if (scheduled.repeat == "once" || scheduled.scheduleEpoch != null || scheduled.kind != "scheduled" ||
                actual.syncLocalOnly || actual.explicitlyActive != scheduled.explicitlyActive ||
                !actual.hasSameSchedule(scheduled)) continue
            if (byHead.any { records ->
                    val rootRows = records.filter { it.collection == seriesCollection && it.change.recordId == rootId }
                    rootRows.isEmpty() || rootRows.any { it.change.payload == null || it.change.schemaVersion != 1 } ||
                        SeriesFieldMerge.merge(rootRows.map { it.change }).let { it.derived || it.change != expectedRoot.change }
                }) continue
            val current = dao.record(collection, id) ?: continue
            val currentEnvelope = SyncEnvelope(collection, SyncChange(id, SyncRevision(current.counter,current.deviceId),
                current.payload,current.schemaVersion))
            val anchor = requireNotNull(dev.mishakov.pockethub.model.ReminderDates.parseStorage(scheduled.dueLocal))
            val original = requireNotNull(action.originalDateTime())
            val onHeads = allSlots[id].orEmpty()
            if (onHeads.isEmpty()) {
                // The exact local journal action is now outside an agreed
                // recurring schedule. A later unambiguous terminal occurrence
                // of this generation must cover retired history in EVERY head.
                if (currentEnvelope != row.toEnvelope() || action.baseCounter != null ||
                    original >= anchor || (action.effectiveDateTime() ?: original) >= anchor) continue
                if (dao.record(LOCAL, snapshotBaseId(collection, id)) != null) continue
                val commonLater = allSlots.values.any { candidates ->
                    val later = terminal(candidates.winningEnvelope(),today)
                    later != null && later.seriesId == rootId && later.originalDateTime()!! > original &&
                        scheduled.isScheduledSlot(later.originalDateTime()!!) &&
                        candidates.all { terminal(it,today)?.let { remote -> sameTerminal(later,remote,today) } == true } &&
                        byHead.all { records -> records.any { it.collection == collection && it.change.recordId == later.id } } &&
                        pending.filter { it.collection == collection && it.recordId == later.id }.all { sibling ->
                            terminal(sibling.toEnvelope(),today)?.let { sameTerminal(later,it,today) } == true
                        }
                }
                if (!commonLater) continue
                proved += LegacyRetirement(row,root,current,null)
            } else {
                // A covered retry must match the actual semantic action, not
                // just a Lamport clock. Require a single strictly newer winner
                // present in all verified heads and no competing slot choice.
                if (!scheduled.isScheduledSlot(original) || onHeads.any {
                        terminal(it,today)?.let { remote -> sameTerminal(action,remote,today) } != true
                    }) continue
                val newer = onHeads.winningEnvelope()
                if (newer.revision.counter <= row.counter ||
                    byHead.any { records -> newer !in records } ||
                    (currentEnvelope != row.toEnvelope() && currentEnvelope != newer)) continue
                proved += LegacyRetirement(row,root,current,newer)
            }
        }
        return proved
    }

    // Network stays outside the Room transaction. A second fresh inventory is
    // only needed when an actionable proof exists; any head race fails closed.
    suspend fun verifyLegacyRetirements() {
        legacyRetirementProofs = emptyList()
        deletedRootRetirementProofs = emptyList()
        val candidates = legacyRetirements()
        val deleted = deletedRootRetirements()
        if (candidates.isEmpty() && deleted.isEmpty()) return
        checkInbox()
        validate()
        legacyRetirementProofs = candidates
        deletedRootRetirementProofs = deleted
    }

    /** A user decision must use the currently verified complete heads, not
     * just the inventory that happened to create the displayed conflict. */
    suspend fun verifyManualResolutionInventory() {
        checkInbox()
        validate()
    }

    // Called inside the existing mutation lock and merge transaction. A local
    // edit after preflight, including a new occurrence, invalidates the proof.
    suspend fun retireVerifiedLegacyQueue(conflicts: Set<String>) {
        val expectedDeleted = deletedRootRetirementProofs
        deletedRootRetirementProofs = emptyList()
        // Re-evaluate in the merge transaction under the mutation lock.
        // Neither a local edit nor a changed accepted root can reuse proof.
        if (expectedDeleted.isNotEmpty()) {
            for (proof in deletedRootRetirements().filter { it in expectedDeleted &&
                    it.root.recordId !in conflicts && it.current.recordId !in conflicts }) {
                val id = proof.current.recordId
                val collection = proof.current.collection
                require(dao.deleteRecord(collection,id) == 1)
                for (row in proof.rows) require(dao.acknowledge(row.deviceId,row.counter) == 1)
                dao.deleteRecord(LOCAL,snapshotBaseId(collection,id))
            }
        }
        val expected = legacyRetirementProofs
        legacyRetirementProofs = emptyList()
        if (expected.isEmpty() || conflicts.isNotEmpty()) return
        for (proof in legacyRetirements().filter { it in expected }) {
            val row = proof.row
            val replacement = proof.covered
            if (replacement == null) {
                require(dao.deleteRecord(row.collection,row.recordId) == 1)
            } else {
                dao.saveRecord(SyncRecordEntity(row.collection,row.recordId,replacement.revision.counter,
                    replacement.revision.deviceId,replacement.change.payload,replacement.change.schemaVersion))
            }
            require(dao.acknowledge(row.deviceId,row.counter) == 1)
            dao.deleteRecord(LOCAL, snapshotBaseId(row.collection,row.recordId))
            dao.deleteRecord(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,row.recordId)
        }
    }

    // Android previously sent an orphan before its settled schedule anchor.
    // If the complete retirement proof is absent, keep that exact terminal
    // edit pending: publishing it can recreate a permanently unmatched action
    // on the peer. This is not an acknowledgement or a conflict resolution.
    suspend fun deferUnprovenLegacyTerminal(row: SyncOutboxEntity): Boolean {
        if (initial || importingLegacy || missing || row.collection != ReminderSyncCollections.OCCURRENCES || row.schemaVersion != 1 ||
            row.payload == null || row.deviceId != dao.clock()?.deviceId ||
            database.occurrenceDao().getById(row.recordId) != null ||
            dao.record(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,row.deliveryKey()) != null) return false
        val action = ReminderOccurrenceCodec.decode(row.recordId,row.payload,1)
        if (!oldTerminal(action,LocalDate.now())) return false
        val root = dao.record(ReminderSyncCollections.REMINDERS,action.seriesId) ?: return false
        if (root.payload == null || root.schemaVersion != 1) return false
        val rule = ReminderSyncCodec.decode(action.seriesId,root.payload,1)
        val current = database.reminderDao().getById(action.seriesId) ?: return false
        if (rule.repeat == "once" || rule.kind != "scheduled" || rule.scheduleEpoch != null ||
            current.syncLocalOnly || !current.hasSameSchedule(rule)) return false
        val latest = dao.record(row.collection,row.recordId) ?: return false
        if (SyncEnvelope(row.collection,SyncChange(row.recordId,SyncRevision(latest.counter,latest.deviceId),
                latest.payload,latest.schemaVersion)) != row.toEnvelope() ||
            dao.pending(Int.MAX_VALUE).count { it.collection == row.collection && it.recordId == row.recordId } != 1) return false
        val anchor = requireNotNull(dev.mishakov.pockethub.model.ReminderDates.parseStorage(rule.dueLocal))
        val original = requireNotNull(action.originalDateTime())
        return original < anchor && (action.effectiveDateTime() ?: original) < anchor
    }

    suspend fun deferUnprovenDeletedAction(row: SyncOutboxEntity): Boolean {
        if (row.collection != ReminderSyncCollections.OCCURRENCES || row.payload == null) return false
        val action = ReminderOccurrenceCodec.decode(row.recordId,row.payload,row.schemaVersion)
        val actual = database.reminderDao().getById(action.seriesId)
        // An orphan with no authoritative root must also stay queued. Sending
        // it would give another client an action with no valid schedule.
        val root = dao.record(ReminderSyncCollections.REMINDERS,action.seriesId)
        if (root == null || root.payload != null) {
            // This extra uncertainty guard addresses only closed orphan
            // actions. A legitimate queued creation or a parent applied in
            // this very batch keeps its existing publication path.
            if (actual != null || action.state !in setOf("completed","skipped")) return false
            return dao.pending(Int.MAX_VALUE).none { parent ->
                parent.collection == ReminderSyncCollections.REMINDERS &&
                    parent.recordId == action.seriesId && parent.payload != null
            }
        }
        // An inconsistent live projection under an accepted deletion is not
        // an authorization to silently discard its intervening action.
        if (actual != null) return true
        // Preserve a deliberate same-slot deletion's ordinary upload
        // receipt: the newer exact local child tombstone (with its durable
        // origin) covers this action independently of the root.
        // Otherwise send the root deletion first, leave the orphan queued
        // for the next fully verified inventory, and never treat compaction
        // as a child receipt. This also handles already-accepted tombstones.
        return dao.pending(Int.MAX_VALUE).none { later ->
            later.collection == row.collection && later.recordId == row.recordId &&
                later.payload == null && later.deviceId == row.deviceId && later.counter > row.counter &&
                later.deletionOrigin().let { dao.record(it.collection,it.recordId) == it }
        }
    }

    suspend fun mayPublish(row: SyncOutboxEntity): Boolean {
        if (inbox.activePhase) return true
        if (dao.inboxHeld(row)) return false
        if (row.schemaVersion == 2) throw InboxTransitionRequired()
        return true
    }

    suspend fun inboxStatus(): InboxStatus {
        val state = dao.inboxLocalState(space)
        val writer = requireNotNull(dao.clock()).deviceId
        return InboxStatus(inbox.gate?.phase, inbox.gate?.leader == writer,
            inbox.regular.size, inbox.regular.values.count { it.second.gate?.ready == true },
            inbox.allReady, state.readyIntent, state.blocked, dao.pending(Int.MAX_VALUE).count { dao.inboxHeld(it) },
            inbox.regular.values.sortedBy { it.first.owner }.mapIndexed { index, pair ->
                InboxDeviceStatus(if (pair.second.writer == writer) "Это устройство" else "Устройство ${index + 1}",
                    if (pair.second.gate == null) "Старый формат" else if (pair.second.gate!!.ready) "Готово" else
                        if (pair.second.gate!!.phase == "active") "Активный формат" else "Подготовка")
            }, normalPending().size, dao.conflicts().size + dao.seriesConflicts().size, unfinished(dao, space) ||
                dao.record(LOCAL, gatePlanKey(space)) != null)
    }

    private suspend fun normalPending() = dao.pending(Int.MAX_VALUE).filter { !dao.inboxHeld(it) }

    private suspend fun requireSettled() {
        require(normalPending().isEmpty() && dao.conflicts().isEmpty() && dao.seriesConflicts().isEmpty() &&
            !unfinished(dao, space)) { "Сначала завершите обмен и разрешите конфликты на этом устройстве." }
    }

    private suspend fun writeControl(next: ReminderSnapshot) {
        val raw = next.encode()
        val target = next.key(raw)
        val planId = gatePlanKey(space)
        val existing = dao.record(LOCAL, planId)
        if (existing == null) {
            checkInbox()
            require(candidateCount < 512 && (next.seq != 1L || candidateCount <= 510))
            dao.saveRecord(SyncRecordEntity(LOCAL, planId, next.seq, next.gate!!.leader,
                JSONObject().put("name", target.name).put("raw", raw).toString(), 3))
        } else {
            val plan = JSONObject(requireNotNull(existing.payload))
            require(plan.getString("name") == target.name && plan.getString("raw") == raw) {
                "Незавершённое включение Inbox требует проверки. Данные сохранены."
            }
        }
        checkInbox()
        validate()
        directory.createIfAbsent(target.name, raw)
        require(directory.readForVerification(target.name) == raw)
        inbox = checkInbox(target = target)
        dao.deleteRecord(LOCAL, planId)
    }

    suspend fun prepareInbox() = withContext(Dispatchers.IO) {
        requireSettled()
        require(inbox.active == null)
        // A lost response recovers the exact durable control body; no new
        // UUID/leader may be minted for the same reserved generation.
        val pending = dao.record(LOCAL, gatePlanKey(space))?.payload?.let(::JSONObject)
        if (pending != null) {
            val target = SnapshotKey.parse(pending.getString("name"))
            val raw = pending.getString("raw")
            val next = ReminderSnapshot.decode(space, target.name, raw)
            require(next.seq == 1L)
            if (inbox.prepared?.first == target) {
                checkInbox()
                require(directory.readForVerification(target.name) == raw)
                dao.deleteRecord(LOCAL, gatePlanKey(space))
            } else {
                require(inbox.prepared == null && next.gate?.proof == inbox.names)
                writeControl(next)
            }
            return@withContext
        }
        if (inbox.prepared != null) return@withContext
        val writer = requireNotNull(dao.clock()).deviceId
        val control = InboxGate(java.util.UUID.randomUUID().toString(), "prepared", writer, false, inbox.names)
        writeControl(ReminderSnapshot(space, InboxGate.controlWriter(space), 1L, emptyList(), emptyMap(), control))
    }

    suspend fun setInboxReady(ready: Boolean) = withContext(Dispatchers.IO) {
        require(inbox.prepared != null && inbox.active == null)
        dev.mishakov.pockethub.data.ReminderRepository.mutationLock.withLock {
            database.withTransaction {
                if (ready) requireSettled()
                val state = dao.inboxLocalState(space)
                dao.saveInboxLocalState(space, state.copy(readyIntent = ready || state.readyIntent,
                    withdrawing = !ready))
            }
        }
        // Publication uses the same immutable snapshot plan/receipt code.
        publish(emptyList(), emptySet(), false) { error("Readiness proof may not acknowledge data") }
    }

    suspend fun activateInbox() = withContext(Dispatchers.IO) {
        requireSettled()
        val writer = requireNotNull(dao.clock()).deviceId
        val gate = requireNotNull(inbox.gate)
        require(gate.leader == writer)
        val pending = dao.record(LOCAL, gatePlanKey(space))?.payload?.let(::JSONObject)
        if (pending != null) {
            val target = SnapshotKey.parse(pending.getString("name"))
            val raw = pending.getString("raw")
            val next = ReminderSnapshot.decode(space, target.name, raw)
            require(next.seq == 2L && next.gate?.matches(gate) == true)
            if (inbox.active?.first == target) {
                checkInbox()
                require(directory.readForVerification(target.name) == raw)
                dao.deleteRecord(LOCAL, gatePlanKey(space))
            } else {
                require(inbox.allReady && next.gate?.proof == inbox.names)
                writeControl(next)
            }
            return@withContext
        }
        require(inbox.allReady && dao.inboxLocalState(space).let { it.readyIntent && !it.withdrawing })
        val own = inbox.regular[historyDigest(writer)]
        require(own?.second?.gate?.ready == true)
        val control = gate.copy(phase = "active", ready = false, proof = inbox.names)
        writeControl(ReminderSnapshot(space, InboxGate.controlWriter(space), 2L, emptyList(), emptyMap(), control))
    }

    /** A v1 directory can predate the marker. Preview its current state
     * with the same retry policy and compaction as the confirmed read. */
    suspend fun previewUnbound(): List<SyncEnvelope> = withContext(Dispatchers.IO) {
        requireUnboundEmpty()
        val rows = ImmutableObjectTransport(root).readListed(root.listNames(), migration = true)
        importingLegacy = rows.isNotEmpty()
        val compact = currentRecords(rows)
        validate()
        compact
    }

    suspend fun read(id: String, preview: Boolean): List<SyncEnvelope> = withContext(Dispatchers.IO) {
        validate()
        space = id
        legacyRetirementProofs = emptyList()
        val old = pinned()
        initial = !initialized(dao, id)
        val connected = dao.connection() != null
        val preparation = dao.record(LOCAL, "prepared:$id")
        if (connected && initial && !migrate && preparation == null) throw SnapshotMigrationRequired()
        fresh.clear()
        val pendingName = dao.record(LOCAL, "plan:$id")?.payload?.let(::JSONObject)?.getString("name")
        inbox = scanInbox(pendingName, initialRead = true)
        if (connected && !preview) {
            val controlPlan = dao.record(LOCAL, gatePlanKey(id))
            if (controlPlan?.payload != null) {
                val pendingControl = JSONObject(controlPlan.payload)
                val target = SnapshotKey.parse(pendingControl.getString("name"))
                if (target == inbox.prepared?.first || target == inbox.active?.first) {
                    // An interrupted control PUT is recovered by its exact
                    // verified bytes without allocating a second gate.
                    require(directory.readForVerification(target.name) == pendingControl.getString("raw"))
                    database.withTransaction {
                        require(dao.record(LOCAL, gatePlanKey(id)) == controlPlan)
                        dao.deleteRecord(LOCAL, gatePlanKey(id))
                    }
                }
            }
        }
        heads = inbox.regular.mapValues { it.value.first }
        for ((writer, prior) in old) {
            val head = requireNotNull(heads[writer]) { "Missing known snapshot" }
            require(head == prior || head.seq > prior.seq) { "Snapshot rollback or fork" }
        }
        val clock = dao.clock()
        val writer = clock?.deviceId?.let(::historyDigest)
        // A second installation using the same writer must never take over its stream.
        val pending = dao.record(LOCAL, "plan:$id")?.payload?.let(::JSONObject)
        val ownHead = writer?.let(heads::get)
        if (ownHead != null && ownHead != old[ownHead.owner]) {
            require(pending?.getString("name") == ownHead.name) { "Unrecognized writer generation" }
        }
        competingFields = false
        authors.clear()
        source.clear()
        own = emptyList()
        transferCount("found", candidateCount)
        val records = linkedMapOf<SyncRevision, SyncEnvelope>()
        val clocks = mutableMapOf<String, Long>()
        for (head in heads.values) {
            // A content hash in the listed name identifies bytes, but cannot
            // attest that these bytes are still stored at that path. No adapter
            // currently attests the body with reliable metadata, so read each
            // current head afresh (bounded by the device count).
            val snap = requireNotNull(inbox.regular[head.owner]).second
            authors[snap.writer] = snap.records
            if (head == ownHead) own = snap.records
            for (e in snap.records) {
                val prev = records.put(e.revision, e)
                require(prev == null || prev == e)
                if (head == ownHead || e.revision !in source) source[e.revision] = head
            }
            for ((device, counter) in snap.seen) clocks[device] = maxOf(clocks[device] ?: 0, counter)
        }
        seen = clocks
        // Legacy objects are read only at the controlled boundary. An existing
        // v2 folder is authoritative for a newly connecting installation.
        importingLegacy = false
        val includeLegacy = preparation?.let { it.payload == "legacy" } ?: (connected || candidateCount == 0)
        // Once a verified import has been frozen, recovery must finish those
        // exact bytes. A later failure or change in v1 must not block the
        // receipt of an already published v2 snapshot.
        if (initial && includeLegacy && pending == null) {
            val legacy = ImmutableObjectTransport(root, File(files, "legacy")).readListed(
                SyncSpaceIdentityStore(root).listBound(SyncSpaceIdentity(id)), id, migration = true)
            importingLegacy = legacy.isNotEmpty()
            for (e in legacy) {
                val prev = records.put(e.revision, e)
                require(prev == null || prev == e)
            }
        }
        remote = currentRecords(records.values)
        checkRemoteAuthors(clock?.deviceId)
        validate()
        if (!preview && !initial) database.withTransaction {
            pin(if (pending != null && ownHead != null) heads - ownHead.owner + old.filterKeys { it == ownHead.owner } else heads)
        }
        remote
    }

    private suspend fun currentRecords(records: Collection<SyncEnvelope>): List<SyncEnvelope> {
        val pendingIds = dao.pending(Int.MAX_VALUE).mapTo(hashSetOf()) { it.recordId }
        dao.conflicts().mapTo(pendingIds) { it.recordId }
        dao.seriesConflicts().mapTo(pendingIds) { it.recordId }
        // A stale peer can retain an older move under the same author's stamp.
        // Keep the closing marker through both the read and the publish pass.
        activeOrigins.clear()
        for (entry in records) {
            val payload = entry.change.payload ?: continue
            if (entry.collection == ReminderSyncCollections.OCCURRENCES &&
                ReminderOccurrenceCodec.decode(entry.change.recordId,payload).stateValue()?.isDeliverable == true
            ) activeOrigins.add(entry.change.recordId)
        }
        return compactReminderRecords(records, LocalDate.now(), pendingIds + activeOrigins)
    }

    suspend fun verify(envelope: SyncEnvelope) = withContext(Dispatchers.IO) {
        val key = source[envelope.revision]
        if (key == null) {
            require(initial && importingLegacy)
            readLegacyObject { ImmutableObjectTransport(root).verifyExisting(envelope) }
        } else if (key.name !in fresh) {
            require(envelope in readHead(key).records)
        }
    }

    /** The undecimated, verified current regular heads for one slot. A
     * compacted union cannot establish consensus or a missing causal link. */
    fun excludedSlotHeads(recordId: String): List<List<SyncEnvelope>>? {
        if (initial || importingLegacy || missing || competingFields || heads.isEmpty() ||
            heads.values.any { it.name !in fresh } || authors.size != heads.size) return null
        return authors.toSortedMap().values.map { rows ->
            rows.filter { it.collection == ReminderSyncCollections.OCCURRENCES && it.change.recordId == recordId }
                .sortedBy { it.revision }
        }
    }

    /** History coverage uses only the fully verified inventory, not receipts. */
    fun covers(row: SyncRecordEntity, inventory: Collection<SyncEnvelope>, protection: HistoryProtection): Boolean =
        snapshotCoversHistory(row,inventory,protection,LocalDate.now())

    /** A third device cannot resolve an unseen fork on behalf of its authors.
     * Keep its data unchanged until one of the editing devices makes a choice. */
    private fun checkRemoteAuthors(writer: String?) {
        val signed = remote.filter { row ->
            row.collection == ReminderSyncCollections.REMINDERS && !row.change.isDeletion &&
                row.revision.deviceId != writer && row.revision.deviceId in authors
        }.groupBy { it.change.recordId }
        for ((id, group) in signed) {
            if (group.size < 2) continue
            for (i in group.indices) for (j in 0 until i) {
                val a = group[i].change
                val b = group[j].change
                val ar = SeriesFieldMerge.revisions(a)
                val br = SeriesFieldMerge.revisions(b)
                for (index in 0 until minOf(ar.size, br.size)) {
                    val left = ar[index]
                    val right = br[index]
                    if (left.deviceId != a.revision.deviceId || right.deviceId != b.revision.deviceId ||
                        SeriesFieldMerge.sameField(a,b,index)) continue
                    if (!knows(id,left.deviceId,right) && !knows(id,right.deviceId,left)) {
                        throw SnapshotRemoteConflict()
                    }
                }
            }
        }
    }

    private fun knows(id: String, author: String, revision: SyncRevision) =
        authors[author].orEmpty().any { row ->
            row.collection == ReminderSyncCollections.REMINDERS && row.change.recordId == id &&
                row.revision.deviceId == revision.deviceId && row.revision.counter >= revision.counter
        }

    /** Proof of observation is per author and per series. Seeing some other
     * record at a higher Lamport counter is not evidence of causality. */
    suspend fun competing(local: SyncChange, changes: List<SyncChange>, pending: Boolean): Pair<SyncChange, Set<Int>>? {
        if (local.payload == null || changes.any { it.isDeletion }) return null
        val writer = requireNotNull(dao.clock()).deviceId
        val others = changes.filter { it.revision.deviceId != writer }
        if (others.isEmpty()) return null
        val peer = SeriesFieldMerge.merge(others).change
        val first = SeriesFieldMerge.revisions(local)
        val second = SeriesFieldMerge.revisions(peer)
        val base = if (pending) dao.record(LOCAL, snapshotBaseId(ReminderSyncCollections.REMINDERS, local.recordId))?.let {
            if (it.payload == null) null else SeriesFieldMerge.revisions(SyncChange(
                local.recordId, SyncRevision(it.counter, it.deviceId), it.payload, it.schemaVersion))
        } else null
        val fields = first.indices.filter { index ->
            val mine = first[index]
            val theirs = second.getOrNull(index) ?: return@filter false
            if (mine.deviceId != writer || theirs.deviceId == writer || mine == theirs ||
                SeriesFieldMerge.sameField(local, peer, index)) return@filter false
            val origin = base?.getOrNull(index)
            if (origin != null && (mine == origin || theirs <= origin)) return@filter false
            !knows(local.recordId, writer, theirs) && !knows(local.recordId, theirs.deviceId, mine)
        }
        if (fields.isEmpty()) return null
        competingFields = true
        val selected = fields.toMutableSet()
        if (2 in selected &&
            ReminderSyncCodec.decode(local.recordId, requireNotNull(local.payload)).kind !=
            ReminderSyncCodec.decode(peer.recordId, requireNotNull(peer.payload)).kind) selected.add(1)
        return peer to selected
    }

    /**
     * A schedule conflict normally protects local actions and delivery
     * markers. A past consumed one-off is different: a causally observed,
     * newer future schedule must not be vetoed by an old local-only marker.
     * A new explicit epoch likewise retires only projections when the peer
     * demonstrably observed all current actions. Never infer observation
     * from an unrelated Lamport counter or a cached/unverified inventory.
     */
    suspend fun canAcceptObservedScheduleAdvance(
        local: dev.mishakov.pockethub.data.ReminderEntity, previous: SyncChange, incoming: SyncChange
    ): Boolean {
        if (initial || importingLegacy || missing || competingFields || heads.isEmpty() ||
            heads.values.any { it.name !in fresh } || dao.connection()?.spaceId != space ||
            unfinished(dao,space) || prepared(dao,space) || dao.record(LOCAL, gatePlanKey(space)) != null ||
            local.syncLocalOnly || previous.payload == null || incoming.payload == null ||
            dao.record(ReminderSyncCollections.LOCAL_RESTORE_HOLD,local.id) != null) return false
        val gate = dao.inboxLocalState(space)
        if (gate.blocked || gate.withdrawing || gate.readyIntent || gate.stale.isNotEmpty()) return false
        val epochChange = local.scheduleEpoch != ReminderSyncCodec.decode(local.id,incoming.payload,incoming.schemaVersion).scheduleEpoch
        if (inbox.gate == null) {
            if (epochChange || gate.active != null || gate.prepared != null) return false
        } else if (!inbox.activePhase || gate.active != inbox.active?.first?.name ||
            inbox.regular.values.any { it.second.gate?.phase != "active" }) return false
        val old = ReminderSyncCodec.decode(local.id,previous.payload,previous.schemaVersion)
        val next = ReminderSyncCodec.decode(local.id,incoming.payload,incoming.schemaVersion)
        if (!local.hasSameSchedule(old) || local.explicitlyActive != old.explicitlyActive ||
            local.kind != old.kind || local.scheduleEpoch != old.scheduleEpoch) return false
        val from = SeriesFieldMerge.revisions(previous)[1]
        val to = SeriesFieldMerge.revisions(incoming)[1]
        if (to.counter <= from.counter) return false
        val observed = authors[to.deviceId] ?: return false
        val roots = observed.filter { it.collection == ReminderSyncCollections.REMINDERS &&
            it.change.recordId == local.id && it.change.payload != null }.map { it.change }
        if (roots.none { SeriesFieldMerge.revisions(it)[1] == to && SeriesFieldMerge.sameField(it,incoming,1) } ||
            (from.deviceId != to.deviceId && roots.none { SeriesFieldMerge.revisions(it)[1] == from &&
                SeriesFieldMerge.sameField(it,previous,1) })) return false
        val slots = database.occurrenceDao().getForSeries(local.id)
        val knownIds = slots.mapTo(hashSetOf()) { it.id }
        val history = authors.values.flatten().filter { it.collection == ReminderSyncCollections.OCCURRENCES &&
            it.change.payload != null }
        for (entry in history) {
            if (ReminderOccurrenceCodec.decode(entry.change.recordId,entry.change.payload!!,entry.change.schemaVersion).seriesId == local.id)
                knownIds.add(entry.change.recordId)
        }
        if (dao.conflicts().any { it.recordId in knownIds }) return false
        val pending = dao.pending(Int.MAX_VALUE)
        fun belongsToSeries(row: SyncOutboxEntity): Boolean =
            row.collection == ReminderSyncCollections.OCCURRENCES && (row.recordId in knownIds ||
                row.payload?.let { ReminderOccurrenceCodec.decode(row.recordId,it,row.schemaVersion).seriesId == local.id } == true)
        if (pending.any { it.collection == ReminderSyncCollections.REMINDERS && it.recordId == local.id }) return false
        // A deliberate whole recurring-series conversion is defined by its
        // new kind/epoch and causally verified root, not by individually
        // deleting occurrences. Offline old-generation actions may still
        // queue on the other peer until it sees that conversion. A peer may
        // miss the intermediate Inbox state if a new one-off deadline was
        // assigned before synchronization; ordinary schedule edits do not
        // create a new epoch. Preserve
        // those journal envelopes and receipts, but do not project them.
        val explicitOnceAfterInbox = next.kind == "scheduled" && next.repeat == "once" &&
            next.active && next.explicitlyActive && next.repeatDay == null && next.repeatMonth == null &&
            next.hourInterval == null && next.repeatWeekdays == null && next.quietStartHour == null &&
            next.quietEndHour == null && next.lastHandledLocal == null && next.inboxRank == null
        if (epochChange && local.repeat != "once" && (next.kind == "inbox" || explicitOnceAfterInbox)) {
            if (!local.canReturnToInbox(false) || incoming.schemaVersion != 2 || next.scheduleEpoch == null ||
                next.scheduleIssue() != null || dao.record(ReminderSyncCollections.LOCAL_SERIES_CONFLICT,local.id) != null ||
                slots.any { it.scheduleEpoch != local.scheduleEpoch }) return false
            return pending.filter(::belongsToSeries).all { row ->
                val payload = row.payload ?: return@all false
                val action = ReminderOccurrenceCodec.decode(row.recordId,payload,row.schemaVersion)
                action.seriesId == local.id && action.scheduleEpoch == local.scheduleEpoch &&
                    action.originalDateTime()?.let(local::isScheduledSlot) == true
            }
        }
        // Every other schedule advance, including the existing once-to-Inbox
        // transition, retains the previous open-action proof and queue guard.
        if (pending.any(::belongsToSeries)) return false
        val currentOpen = slots.filter { it.scheduleEpoch == local.scheduleEpoch &&
            it.originalDateTime()?.let(local::isScheduledSlot) == true && it.stateValue()?.isDeliverable == true }
        if (epochChange) {
            if (next.scheduleEpoch == null || next.kind == "scheduled" && next.repeat != "once") return false
            // Keep old immutable actions; do not require the peer to know
            // local notification metadata, which is not a synchronized action.
            return currentOpen.all { slot ->
                val record = dao.record(ReminderSyncCollections.OCCURRENCES,slot.id) ?: return@all false
                record.payload != null && observed.any { envelope ->
                    envelope.collection == record.collection && envelope.change.recordId == slot.id &&
                        envelope.revision == SyncRevision(record.counter,record.deviceId) &&
                        envelope.change.payload == record.payload && envelope.change.schemaVersion == record.schemaVersion
                }
            }
        }
        val oldDue = dev.mishakov.pockethub.model.ReminderDates.parseStorage(local.dueLocal) ?: return false
        val newDue = dev.mishakov.pockethub.model.ReminderDates.parseStorage(next.dueLocal) ?: return false
        val handled = local.lastHandledLocal?.let(dev.mishakov.pockethub.model.ReminderDates::parseStorage) ?: return false
        val now = LocalDateTime.now()
        if (local.kind != "scheduled" || next.kind != "scheduled" || local.repeat != "once" ||
            next.repeat != "once" || local.active || !next.explicitlyActive ||
            handled != oldDue || oldDue.toLocalDate() >= now.toLocalDate() || newDue <= now ||
            currentOpen.isNotEmpty() || slots.any { it.scheduleEpoch == local.scheduleEpoch && it.stateValue()?.isDeliverable == true })
            return false
        // A locally delivered notification is not a completed task. Accept
        // automatically only an explicitly closed old slot, proven by every
        // current head and the exact local journal. The user can explicitly
        // choose the newer future date for an unclosed delivered task.
        val closed = slots.singleOrNull { it.scheduleEpoch == null &&
            it.originalDateTime() == oldDue && oldTerminal(it,now.toLocalDate()) } ?: return false
        val record = dao.record(ReminderSyncCollections.OCCURRENCES,closed.id) ?: return false
        if (record.payload == null || record.schemaVersion != 1) return false
        val winner = SyncEnvelope(ReminderSyncCollections.OCCURRENCES,
            SyncChange(closed.id,SyncRevision(record.counter,record.deviceId),record.payload,record.schemaVersion))
        if (terminal(winner,now.toLocalDate())?.let { sameTerminal(closed,it,now.toLocalDate()) } != true ||
            authors.values.any { winner !in it }) return false
        val versions = history.filter { it.change.recordId == closed.id }.distinct()
        if (versions.isEmpty() || versions.winningEnvelope() != winner) return false
        val chain = versions.associateBy { it.revision }
        fun provenAncestor(earlier: SyncEnvelope): Boolean {
            var node = winner
            repeat(512) {
                if (node == earlier) return true
                val action = node.change.payload?.let {
                    ReminderOccurrenceCodec.decode(node.change.recordId,it,node.change.schemaVersion)
                } ?: return false
                val counter = action.baseCounter ?: return false
                val device = action.baseDevice ?: return false
                val parent = chain[SyncRevision(counter,device)] ?: return false
                if (parent.revision >= node.revision) return false
                node = parent
            }
            return false
        }
        // Include tombstones in the same-slot review (the history list above
        // intentionally contains only payload-bearing actions).
        val sameSlot = authors.values.flatten().filter { it.collection == ReminderSyncCollections.OCCURRENCES &&
            it.change.recordId == closed.id }
        return sameSlot.all { version ->
            version.change.payload != null && (terminal(version,now.toLocalDate())?.let {
                sameTerminal(closed,it,now.toLocalDate())
            } == true || provenAncestor(version))
        }
    }

    private fun verifyCoverage(rows: List<SyncOutboxEntity>, target: ReminderSnapshot) {
        val published = target.records.groupBy { it.collection to it.change.recordId }
        val deleted = target.records.filter { it.collection == ReminderSyncCollections.REMINDERS &&
            it.change.isDeletion }.mapTo(hashSetOf()) { it.change.recordId }
        for (row in rows) {
            val versions = published[row.collection to row.recordId].orEmpty()
            if (versions.any { it == row.toEnvelope() ||
                    it.revision.deviceId == row.deviceId && it.revision.counter > row.counter }) continue
            if (row.collection == ReminderSyncCollections.REMINDERS && row.recordId in deleted) continue
            if (row.collection == ReminderSyncCollections.OCCURRENCES && row.payload != null &&
                ReminderOccurrenceCodec.decode(row.recordId, row.payload).seriesId in deleted) continue
            error("Snapshot omits a queued record")
        }
    }

    private suspend fun retirePrevious() {
        val id = "cleanup:$space"
        val name = dao.record(LOCAL, id)?.payload ?: return
        val key = SnapshotKey.parse(name)
        require(key.owner == historyDigest(requireNotNull(dao.clock()).deviceId))
        require(requireNotNull(heads[key.owner]).seq > key.seq)
        validate()
        checkInbox()
        directory.retire(name)
        checkInbox()
        file(key).delete()
        dao.deleteRecord(LOCAL, id)
    }

    /** Finish the earlier, already authorized bytes before reconciling a
     * new inventory. Never let a later conflict decision withdraw a PUT
     * that could have reached the provider while its reply was lost. */
    suspend fun recover(
        authorized: Set<SyncRevision>?,
        acknowledge: suspend (SyncOutboxEntity) -> Unit
    ): Boolean {
        if (dao.record(LOCAL, "plan:$space") == null) return false
        val rows = dao.pending(Int.MAX_VALUE).filter {
            (authorized == null || SyncRevision(it.counter,it.deviceId) in authorized) && mayPublish(it)
        }
        publish(rows, emptySet(), authorized != null, acknowledge)
        return true
    }

    /** Freeze bytes and the exact outbox boundary before sending. The durable
     * plan remains if a successful PUT loses its response or Android kills us. */
    suspend fun publish(
        rows: List<SyncOutboxEntity>,
        held: Set<String>,
        restricted: Boolean,
        acknowledge: suspend (SyncOutboxEntity) -> Unit
    ) = withContext(Dispatchers.IO) {
        validate()
        retirePrevious()
        if (competingFields) return@withContext
        val writer = requireNotNull(dao.clock()).deviceId
        val owner = historyDigest(writer)
        val id = "plan:$space"
        val pending = dao.record(LOCAL, id)?.payload?.let(::JSONObject)
        val oldHead = heads[owner]
        val plan: JSONObject
        val target: SnapshotKey
        val raw: String
        val accepted: List<SyncOutboxEntity>
        if (pending != null) {
            plan = pending
            target = SnapshotKey.parse(plan.getString("name"))
            require(target.owner == owner && (oldHead == null || oldHead.seq <= target.seq))
            val keys = plan.getJSONArray("keys")
            val counters = List(keys.length()) { keys.getLong(it) }.toSet()
            accepted = rows.filter { it.deviceId == writer && it.counter in counters }
            if (accepted.size != counters.size || restricted && accepted.isEmpty()) throw SnapshotPending()
            raw = file(target).readText()
            val frozen = ReminderSnapshot.decode(space, target.name, raw)
            if (target != oldHead && (inbox.gate != null && (frozen.gate == null || frozen.gate.phase != inbox.gate?.phase || frozen.gate.matches(requireNotNull(inbox.gate)) != true))) throw SnapshotPending()
            verifyCoverage(accepted, frozen)
        } else {
            val incoming = remote + rows.map { it.toEnvelope() }
            val protected = held + activeOrigins + rows.map { it.recordId }
            val frozen = compactReminderRecords(incoming, LocalDate.now(), protected)
            val versions = frozen.mapTo(hashSetOf()) { it.revision }
            val obsolete = own.any { e -> e.revision !in versions &&
                (e.revision.deviceId == writer || e.collection == ReminderSyncCollections.OCCURRENCES) }
            val state = dao.inboxLocalState(space)
            val desiredGate = inbox.gate?.peer(ready = !inbox.activePhase && state.readyIntent && !state.withdrawing && normalPending().isEmpty() && rows.isEmpty())
            val gateChanged = desiredGate != inbox.regular[owner]?.second?.gate
            if (rows.isEmpty() && !initial && !obsolete && !gateChanged) {
                database.withTransaction {
                    if (state.withdrawing && desiredGate?.ready == false)
                        dao.saveInboxLocalState(space, state.copy(readyIntent = false, withdrawing = false))
                    pruneClosed(frozen, held)
                }
                pruneCache()
                return@withContext
            }
            require(!restricted || !initial)
            val clocks = seen.toMutableMap()
            for (e in frozen) {
                val revision = e.revision
                clocks[revision.deviceId] = maxOf(clocks[revision.deviceId] ?: 0, revision.counter)
            }
            val next = ReminderSnapshot(space, writer, Math.addExact(oldHead?.seq ?: 0L, 1L), frozen, clocks, desiredGate)
            verifyCoverage(rows, next)
            raw = next.encode()
            target = next.key(raw)
            accepted = rows
            require(rows.all { it.deviceId == writer })
            plan = JSONObject().put("name", target.name).put("keys", JSONArray(rows.map { it.counter }))
            oldHead?.let { plan.put("old", it.name) }
            cache(target, raw)
            database.withTransaction {
                require(dao.connection()?.spaceId == space)
                dao.saveRecord(SyncRecordEntity(LOCAL, id, target.seq, writer, plan.toString(), 2))
            }
        }
        if (missing) directory.createFolder()
        validate()
        if (target != oldHead) {
            checkInbox()
            require(candidateCount < 512)
            directory.createIfAbsent(target.name, raw)
            transferCount("verify", 0)
            require(directory.readForVerification(target.name) == raw) { "Invalid snapshot receipt" }
        } else require(target.name in fresh)
        inbox = checkInbox(target = target)
        validate()
        val committed = heads + (target.owner to target)
        val checked = ReminderSnapshot.decode(space, target.name, raw)
        database.withTransaction {
            require(dao.connection()?.spaceId == space)
            pin(committed)
            for (row in accepted) acknowledge(row)
            val stillPending = dao.pending(Int.MAX_VALUE).mapTo(hashSetOf()) { it.recordId }
            for (entry in accepted.distinctBy { it.collection to it.recordId }) {
                if (entry.recordId !in stillPending)
                    dao.deleteRecord(LOCAL, snapshotBaseId(entry.collection, entry.recordId))
            }
            if (plan.has("old")) dao.saveRecord(
                SyncRecordEntity(LOCAL, "cleanup:$space", target.seq, writer, plan.getString("old"), 2))
            dao.deleteRecord(LOCAL, id)
            val gateState = dao.inboxLocalState(space)
            if (checked.gate?.ready == false && gateState.withdrawing)
                dao.saveInboxLocalState(space, gateState.copy(readyIntent = false, withdrawing = false))
            dao.deleteRecord(LOCAL, "prepared:$space")
            pruneClosed(checked.records, held)
        }
        heads = committed
        initial = false
        retirePrevious()
        pruneCache()
    }

    // Only terminal slots proven superseded by verified state can disappear
    // locally. The current window, an open override, or a queued action wins.
    private suspend fun pruneClosed(verified: List<SyncEnvelope>, held: Set<String>) {
        val slots = database.occurrenceDao()
        val today = LocalDate.now().toString()
        val all = slots.getAll()
        val keep = slots.currentSlots(today).mapTo(hashSetOf()) { it.id }
        if (keep.size == all.size) return
        dao.pending(Int.MAX_VALUE).mapTo(keep) { it.recordId }
        dao.conflicts().mapTo(keep) { it.recordId }
        val conflicts = held + dao.seriesConflicts().map { it.recordId }
        for (row in all) {
            if (row.id in keep || row.seriesId in conflicts || row.id in conflicts ||
                row.stateValue()?.isDeliverable != false) continue
            val record = dao.record(ReminderSyncCollections.OCCURRENCES, row.id) ?: continue
            // Same-slot revisions are never pruned here. This is the existing retirement path only.
            if (verified.any { it.change.recordId == row.id } || !covers(record, verified, HistoryProtection())) continue
            slots.delete(row.id)
            dao.deleteRecord(ReminderSyncCollections.OCCURRENCES, row.id)
            dao.deleteRecord(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE, row.id)
        }
    }

    private fun pruneCache() {
        val keep = heads.values.mapTo(hashSetOf()) { it.name }
        files.listFiles()?.forEach { f ->
            if (SnapshotKey.allows(f.name) && f.name !in keep) f.delete()
        }
    }
}

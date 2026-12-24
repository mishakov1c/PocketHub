package dev.mishakov.pockethub.sync

import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.sync.transport.ReminderSnapshot
import dev.mishakov.pockethub.sync.transport.SnapshotKey
import dev.mishakov.pockethub.sync.transport.historyDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

internal class InboxTransitionRequired(message: String = "Обновите все устройства и завершите подготовку Inbox.") :
    IllegalStateException(message)
internal class InboxOldClient : IllegalStateException(
    "Обнаружено устройство со старой версией. Обновите его. Обмен временно приостановлен, данные и очередь сохранены.")

internal data class InboxGate(
    val id: String, val phase: String, val leader: String, val ready: Boolean, val proof: List<String> = emptyList()
) {
    init {
        ReminderSyncCodec.canonicalEpoch(id)
        require(phase in setOf("prepared", "active") && leader.isNotBlank() && leader.length <= 256 &&
            !leader.startsWith(CONTROL_PREFIX))
        require(proof == proof.distinct().sorted() && proof.size <= 512)
        require(proof.all { SnapshotKey.allows(it) })
    }
    fun matches(other: InboxGate) = id == other.id && leader == other.leader
    fun peer(ready: Boolean, phase: String = this.phase) = copy(phase = phase, ready = ready, proof = emptyList())
    fun json(): JSONObject = JSONObject().put("id", id).put("phase", phase).put("leader", leader)
        .put("ready", ready).put("proof", JSONArray(proof))

    companion object {
        const val CONTROL_PREFIX = "inbox-control:"
        fun controlWriter(space: String) = CONTROL_PREFIX + space
        fun decode(json: JSONObject): InboxGate {
            require(json.keys().asSequence().toSet() == setOf("id", "phase", "leader", "ready", "proof"))
            val array = json.getJSONArray("proof")
            return InboxGate(json.get("id") as String, json.get("phase") as String,
                json.get("leader") as String, json.get("ready") as Boolean,
                List(array.length()) { array.get(it) as String })
        }
    }
}

internal data class InboxInventory(
    val prepared: Pair<SnapshotKey, ReminderSnapshot>?,
    val active: Pair<SnapshotKey, ReminderSnapshot>?,
    val regular: Map<String, Pair<SnapshotKey, ReminderSnapshot>>
) {
    val gate: InboxGate? get() = (active ?: prepared)?.second?.gate
    val activePhase get() = active != null
    val allReady get() = prepared != null && active == null && regular.isNotEmpty() &&
        regular.values.all { it.second.gate?.ready == true && it.second.gate?.phase == "prepared" }
    val names get() = regular.values.map { it.first.name }.sorted()
    val observedNames get() = (names + listOfNotNull(prepared?.first?.name, active?.first?.name)).sorted()
}

/** Complete fresh inventory, not a cached/metadata readiness proof. Keep both
 * control objects and reject an old writer appearing after activation. */
internal fun validateInboxInventory(
    space: String,
    snapshots: List<Pair<SnapshotKey, ReminderSnapshot>>,
    previous: InboxLocalState? = null
): InboxInventory {
    val controls = snapshots.filter { it.second.writer.startsWith(InboxGate.CONTROL_PREFIX) }
    val owner = historyDigest(InboxGate.controlWriter(space))
    require(controls.all { (key, snapshot) -> key.owner == owner && snapshot.writer == InboxGate.controlWriter(space) })
    val prep = controls.singleOrNull { it.first.seq == 1L }
    val active = controls.singleOrNull { it.first.seq == 2L }
    require(controls.size == listOfNotNull(prep, active).size && (active == null || prep != null))
    require(previous?.prepared == null || previous.prepared == prep?.first?.name) { "Missing prepared control" }
    require(previous?.active == null || previous.active == active?.first?.name) { "Missing active control" }
    val regular = snapshots.filterNot { it.second.writer.startsWith(InboxGate.CONTROL_PREFIX) }
        .associateBy { it.first.owner }
    require(regular.size + controls.size == snapshots.size) { "Duplicate regular writer" }
    fun proof(gate: InboxGate): Map<String, SnapshotKey> {
        val keys = gate.proof.map(SnapshotKey::parse)
        require(keys.none { it.owner == owner } && keys.map { it.owner }.distinct().size == keys.size)
        return keys.associateBy { it.owner }
    }
    if (prep == null) {
        require(regular.values.all { it.second.gate == null }) { "Unverified Inbox control" }
        return InboxInventory(null, null, regular)
    }
    val prepGate = requireNotNull(prep.second.gate)
    require(prepGate.phase == "prepared")
    val baseline = proof(prepGate)
    for ((writer, key) in baseline) {
        val current = requireNotNull(regular[writer]) { "Missing known device" }.first
        require(current == key || current.seq > key.seq) { "Snapshot rollback or fork" }
    }
    if (active == null) {
        require(regular.values.all { (_, snapshot) ->
            snapshot.gate == null || snapshot.gate.matches(prepGate) && snapshot.gate.phase == "prepared"
        }) { "Unverified Inbox activation" }
    } else {
        val activeGate = requireNotNull(active.second.gate)
        require(activeGate.matches(prepGate) && activeGate.phase == "active")
        val proof = proof(activeGate)
        require(proof.keys.containsAll(baseline.keys) && proof.isNotEmpty() &&
            historyDigest(activeGate.leader) in proof)
        for ((writer, key) in proof) {
            val (current, snapshot) = regular[writer] ?: throw InboxOldClient()
            val gate = snapshot.gate ?: throw InboxOldClient()
            if (!gate.matches(activeGate) ||
                !(current == key && gate.phase == "prepared" && gate.ready ||
                    current.seq > key.seq && gate.phase == "active" && !gate.ready)) throw InboxOldClient()
        }
        for ((writer, pair) in regular) {
            val gate = pair.second.gate ?: throw InboxOldClient()
            if (writer !in proof && (!gate.matches(activeGate) || gate.phase != "active" || gate.ready))
                throw InboxOldClient()
        }
    }
    return InboxInventory(prep, active, regular)
}

internal data class InboxLocalState(
    val prepared: String? = null,
    val active: String? = null,
    val readyIntent: Boolean = false,
    val blocked: Boolean = false,
    val withdrawing: Boolean = false,
    val stale: Set<String> = emptySet()
) {
    fun encode(): String = JSONObject().put("prepared", prepared ?: JSONObject.NULL)
        .put("active", active ?: JSONObject.NULL).put("readyIntent", readyIntent).put("blocked", blocked).put("withdrawing", withdrawing)
        .put("stale", JSONArray(stale.sorted())).toString()
    companion object {
        fun decode(raw: String?): InboxLocalState = if (raw == null) InboxLocalState() else JSONObject(raw).let {
            InboxLocalState(it.optString("prepared").takeUnless { s -> s == "null" || s.isBlank() },
                it.optString("active").takeUnless { s -> s == "null" || s.isBlank() },
                it.getBoolean("readyIntent"), it.getBoolean("blocked"), it.optBoolean("withdrawing"),
                it.optJSONArray("stale")?.let { rows -> List(rows.length()) { i -> rows.getString(i) }.toSet() }.orEmpty())
        }
    }
}

internal data class InboxBindingGate(val spaceId: String, val payload: String?)
internal fun InboxBindingGate?.inboxAllowed() = this == null ||
    InboxLocalState.decode(payload).let { it.active != null && !it.blocked && !it.withdrawing && it.stale.isEmpty() }
internal fun InboxBindingGate?.mutationAllowed() = this == null ||
    InboxLocalState.decode(payload).let { !it.blocked && it.stale.isEmpty() && (!it.readyIntent || it.active != null) }

internal suspend fun inboxMutationAllowed(database: ReminderDatabase): Boolean =
    database.syncDao().inboxBindingGate().inboxAllowed()
internal suspend fun reminderMutationAllowed(database: ReminderDatabase): Boolean =
    database.syncDao().inboxBindingGate().mutationAllowed()
internal fun observeInboxMutationAllowed(database: ReminderDatabase): Flow<Boolean> =
    database.syncDao().observeInboxBindingGate().map { it.inboxAllowed() }
internal fun observeReminderMutationAllowed(database: ReminderDatabase): Flow<Boolean> =
    database.syncDao().observeInboxBindingGate().map { it.mutationAllowed() }

internal fun gateStateKey(space: String) = "inbox-gate:" + space
internal fun gatePlanKey(space: String) = "inbox-control-plan:" + space
internal fun heldInboxKey(collection: String, id: String) = "inbox-hold:" + collection + ":" + id
internal suspend fun SyncDao.inboxLocalState(space: String): InboxLocalState =
    InboxLocalState.decode(record(SnapshotSession.LOCAL, gateStateKey(space))?.payload)
internal suspend fun SyncDao.saveInboxLocalState(space: String, state: InboxLocalState) =
    saveRecord(SyncRecordEntity(SnapshotSession.LOCAL, gateStateKey(space), 1, space, state.encode(), 3))
internal suspend fun SyncDao.inboxHeld(row: SyncOutboxEntity): Boolean =
    record(SnapshotSession.LOCAL, heldInboxKey(row.collection, row.recordId)) != null

internal enum class InboxCommand { CHECK, PREPARE, READY, WITHDRAW, ACTIVATE, RECOVER }
internal data class InboxStatus(val phase: String?, val leader: Boolean, val devices: Int,
    val readyDevices: Int, val allReady: Boolean, val localReady: Boolean, val blocked: Boolean, val held: Int,
    val known: List<InboxDeviceStatus>, val pending: Int, val conflicts: Int, val unfinished: Boolean,
    val backupVerified: Boolean = false)
internal data class InboxDeviceStatus(val label: String, val state: String)
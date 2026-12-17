package dev.mishakov.pockethub.shopping

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/** Only persisted receipts from verification, projection and commit may enter this boundary. */
internal data class NoticeBinding(val workspace: String, val generation: Long, val ownPrincipal: String) {
    init { require(workspace.isNotBlank() && workspace.length <= 128 && ownPrincipal.isNotBlank() &&
        ownPrincipal.length <= 128 && generation > 0) }
}

internal enum class NoticeAction { ADD, EDIT, CHECK, DELETE }

internal data class CommittedListNotice(
    val fingerprint: String, val sequence: Long, val actor: String, val listId: String,
    val action: NoticeAction, val effective: Boolean, val localReceiptMs: Long, val itemId: String? = null
) {
    init { require(fingerprint.isNotBlank() && fingerprint.length <= 128 && sequence > 0 &&
        actor.isNotBlank() && actor.length <= 128 && (itemId == null || itemId.isNotBlank() && itemId.length <= 128) && listId.isNotBlank() &&
        listId.length <= 128 && localReceiptMs in 0..(Long.MAX_VALUE - 45_000)) }
}

internal data class ListNoticePolicy(
    val enabled: Boolean = true,
    val actions: Set<NoticeAction> = setOf(NoticeAction.ADD),
    val includeNames: Boolean = true,
    val disabledLists: Set<String> = emptySet(),
    val muted: Boolean = false,
    val quiet: Boolean = false,
    val systemAllowed: Boolean = true
)

internal data class PresentedListSnapshot(val binding: NoticeBinding, val listId: String, val through: Long)
internal data class ClaimedListNotice(
    val binding: NoticeBinding, val listId: String, val batchId: Long,
    val counts: Map<NoticeAction, Int>, val nameCandidates: List<String>
)

/**
 * Local per-profile consumer. The caller owns shared membership validation, persistent commit receipts,
 * and calling [claimDue] after original durable receipts are delivered. Use a dedicated no-backup file
 * per profile; this class never drops state after corrupt/unknown-version input.
 *
 * Claim is persisted before returning an alert for OS delivery. A process death between commit and
 * posting may miss an alert, but cannot post a duplicate or erase unread. Resolve candidate IDs
 * against the current accessible board immediately before posting; never persist display names.
 */
internal class SharedListNotices(profileFile: File) {
    private val storage = AtomicFile(profileFile)

    private data class Entry(val seq: Long, val action: NoticeAction, val item: String?)
    private data class Batch(val due: Long, val items: MutableList<Entry>)
    private class State(val binding: NoticeBinding) {
        var active = true
        var baselineComplete = false
        var sequence = 0L
        var tick = 0L
        val fingerprints = linkedSetOf<String>()
        val unreadThrough = linkedMapOf<String, Long>()
        val queue = linkedMapOf<String, MutableList<Batch>>()
        fun current(scope: NoticeBinding) = active && binding == scope
    }

    /** Rotate only when a trusted caller explicitly establishes a newer generation of this profile. */
    fun bind(binding: NoticeBinding): Boolean = synchronized(lock) {
        val old = load()
        if (old?.binding == binding) return@synchronized old.active
        if (old != null && binding.generation <= old.binding.generation) return@synchronized false
        save(State(binding))
        true
    }

    fun finishBaseline(binding: NoticeBinding): Boolean = update(binding, false) { s ->
        if (!s.baselineComplete) {
            s.baselineComplete = true
            save(s)
        }
        true
    }

    fun apply(binding: NoticeBinding, receipt: CommittedListNotice, policy: ListNoticePolicy): Boolean =
        update(binding, false) { s ->
            if (receipt.sequence <= s.sequence) return@update false
            s.sequence = receipt.sequence
            if (receipt.fingerprint in s.fingerprints) {
                save(s)
                return@update false
            }
            check(s.fingerprints.size < MAX_RECEIPTS) { "Shared notice receipt limit reached" }
            s.fingerprints.add(receipt.fingerprint)
            val changed = s.baselineComplete && receipt.actor != binding.ownPrincipal && receipt.effective
            if (changed) {
                s.unreadThrough[receipt.listId] = receipt.sequence
                if (policy.enabled && receipt.action in policy.actions && receipt.listId !in policy.disabledLists) {
                    s.tick = maxOf(s.tick, receipt.localReceiptMs)
                    val batches = s.queue.getOrPut(receipt.listId) { mutableListOf() }
                    if (batches.isEmpty() || s.tick >= batches.last().due)
                        batches += Batch(s.tick + 45_000, mutableListOf())
                    batches.last().items += Entry(receipt.sequence, receipt.action, receipt.itemId)
                }
            }
            save(s)
            changed
        }

    fun unread(binding: NoticeBinding): Set<String> = update(binding, emptySet()) {
        it.unreadThrough.keys.toSet()
    }

    fun capture(binding: NoticeBinding, listId: String, renderedBoardThrough: Long): PresentedListSnapshot? =
        update<PresentedListSnapshot?>(binding, null) {
            if (renderedBoardThrough in 0..it.sequence)
                PresentedListSnapshot(binding, listId, renderedBoardThrough)
            else null
        }

    fun acknowledge(snapshot: PresentedListSnapshot, presented: Boolean) {
        if (!presented) return
        update(snapshot.binding, Unit) {
            val unread = it.unreadThrough[snapshot.listId]
            if (snapshot.through <= it.sequence && unread != null && unread <= snapshot.through) {
                it.unreadThrough.remove(snapshot.listId)
                save(it)
            }
        }
    }

    fun revoke(binding: NoticeBinding) = update(binding, Unit) {
        it.active = false
        it.fingerprints.clear()
        it.unreadThrough.clear()
        it.queue.clear()
        save(it)
    }

    fun claimDue(
        binding: NoticeBinding, nowMs: Long, visibleLists: Set<String>, policy: ListNoticePolicy
    ): List<ClaimedListNotice> = update(binding, emptyList()) { s ->
        require(nowMs in 0..(Long.MAX_VALUE - 45_000))
        s.tick = maxOf(s.tick, nowMs)
        val out = mutableListOf<ClaimedListNotice>()
        val iterator = s.queue.iterator()
        while (iterator.hasNext()) {
            val (id, batches) = iterator.next()
            if (id !in visibleLists) { iterator.remove(); continue }
            val consumed = batches.takeWhile { it.due <= s.tick }
            for (batch in consumed) {
                if (!policy.enabled || policy.muted || policy.quiet || !policy.systemAllowed || id in policy.disabledLists) continue
                val eligible = batch.items.filter { it.action in policy.actions }
                if (eligible.isEmpty()) continue
                out += ClaimedListNotice(binding, id, batch.items.first().seq,
                    eligible.groupingBy { it.action }.eachCount(),
                    if (policy.includeNames) eligible.mapNotNull { it.item }.take(3) else emptyList())
            }
            batches.subList(0, consumed.size).clear()
            if (batches.isEmpty()) iterator.remove()
        }
        save(s)
        out.sortedBy { it.batchId }
    }

    private fun <T> update(scope: NoticeBinding, absent: T, action: (State) -> T): T =
        synchronized(lock) {
            val s = load()
            if (s == null || !s.current(scope)) absent else action(s)
        }

    private fun load(): State? {
        val obj = try {
            storage.openRead().use { stream ->
                check(stream.channel.size() <= MAX_BYTES) { "Oversized shared notice state" }
                JSONObject(stream.bufferedReader(Charsets.UTF_8).readText())
            }
        } catch (missing: FileNotFoundException) {
            if (storage.baseFile.exists() || File(storage.baseFile.path + ".bak").exists()) throw missing
            return null
        }
        check(obj.getInt("v") == 1) { "Unsupported shared notice state" }
        val s = State(NoticeBinding(obj.getString("workspace"), obj.getLong("generation"), obj.getString("principal")))
        s.active = obj.getBoolean("active")
        s.baselineComplete = obj.getBoolean("baseline")
        s.sequence = obj.getLong("sequence")
        s.tick = obj.getLong("tick")
        val seen = obj.getJSONArray("seen")
        check(seen.length() <= MAX_RECEIPTS)
        for (i in 0 until seen.length()) check(s.fingerprints.add(seen.getString(i)))
        val unread = obj.getJSONObject("unread")
        for (list in unread.keys()) s.unreadThrough[list] = unread.getLong(list)
        val queue = obj.getJSONObject("queue")
        for (list in queue.keys()) {
            val batches = queue.getJSONArray(list)
            s.queue[list] = (0 until batches.length()).mapTo(mutableListOf()) { i ->
                val batch = batches.getJSONObject(i)
                val entries = batch.getJSONArray("items")
                Batch(batch.getLong("due"), (0 until entries.length()).mapTo(mutableListOf()) { j ->
                    val entry = entries.getJSONObject(j)
                    Entry(entry.getLong("seq"), NoticeAction.valueOf(entry.getString("action")),
                        if (entry.isNull("item")) null else entry.getString("item"))
                }.also { check(it.isNotEmpty()) })
            }
        }
        return s
    }

    private fun save(s: State) {
        val encoded = JSONObject().put("v", 1).put("workspace", s.binding.workspace)
            .put("generation", s.binding.generation).put("principal", s.binding.ownPrincipal)
            .put("active", s.active).put("baseline", s.baselineComplete).put("sequence", s.sequence)
            .put("tick", s.tick).put("seen", JSONArray(s.fingerprints.toList()))
            .put("unread", JSONObject(s.unreadThrough)).put("queue", JSONObject().apply {
                s.queue.forEach { (list, batches) -> put(list, JSONArray(batches.map { batch ->
                    JSONObject().put("due", batch.due).put("items", JSONArray(batch.items.map { entry ->
                        JSONObject().put("seq", entry.seq).put("action", entry.action.name)
                            .put("item", entry.item ?: JSONObject.NULL)
                    }))
                })) }
            }).toString().toByteArray(Charsets.UTF_8)
        check(encoded.size.toLong() <= MAX_BYTES) { "Oversized shared notice state" }
        val stream = storage.startWrite()
        try {
            stream.write(encoded)
            stream.fd.sync()
        } catch (failure: Exception) {
            storage.failWrite(stream)
            throw failure
        }
        storage.finishWrite(stream)
        // AtomicFile can log a platform rename failure without throwing; verify the committed file
        // before returning a claim that the caller might publish via NotificationManager.
        check(storage.openRead().use { it.readBytes().contentEquals(encoded) }) {
            "Shared notice state write was not confirmed"
        }
    }

    private companion object {
        val lock = Any()
        const val MAX_RECEIPTS = 100_000
        const val MAX_BYTES = 16L * 1024 * 1024
    }
}

package dev.mishakov.pockethub.shopping

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ShoppingLocalItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val quantity: String? = null,
    val purchased: Boolean = false,
    val revision: String = UUID.randomUUID().toString(),
)

data class ShoppingLocalList(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val items: List<ShoppingLocalItem> = emptyList(),
    val purchasedCollapsed: Boolean = false,
)

internal data class ShoppingLocalState(
    val lists: List<ShoppingLocalList> = emptyList(),
    val selectedListId: String? = null,
    internal val history: ShoppingHistory? = null,
) {
    // A stale undo cannot undo a newer edit, even if the values match again.
    fun undoItem(listId: String, expectedRevision: String, before: ShoppingLocalItem): ShoppingLocalState =
        copy(lists = lists.map { list ->
            if (list.id != listId) list else list.copy(items = list.items.map {
                if (it.id != before.id || it.revision != expectedRevision) it
                else before.copy(revision = UUID.randomUUID().toString())
            })
        })
}

internal class ShoppingConcurrentEdit : IllegalStateException("Lists changed; retry")

internal class ShoppingLocal private constructor(private val file: AtomicFile) {
    constructor(context: Context) : this(AtomicFile(File(context.noBackupFilesDir, "shopping-local-v1.json")))

    val changes get() = revisions.asStateFlow()

    fun read(): ShoppingLocalState = synchronized(lock) { readLocked() }

    fun mutate(moved: ShoppingEntity? = null, transform: (ShoppingLocalState) -> ShoppingLocalState): ShoppingLocalState =
        synchronized(lock) {
            val current = readLocked()
            val draft = transform(current)
            val previous = current.lists.flatMap { list -> list.items.map { it.id to (list.id to it) } }.toMap()
            val next = draft.copy(
                selectedListId = draft.selectedListId?.takeIf { id -> draft.lists.any { it.id == id } },
                lists = draft.lists.map { l -> l.copy(items = l.items.map { item ->
                    val prior = previous[item.id]
                    val old = prior?.second
                    when {
                        old == null -> item.copy()
                        old.copy(revision = item.revision) != item ||
                            prior?.first != l.id ->
                            item.copy(revision = UUID.randomUUID().toString())
                        else -> item.copy(revision = old.revision)
                    }
                }) },
            )
            val saved = current.history?.let { projectShopping(next, buildShoppingHistory(current, next, it, moved)) } ?: next
            if (saved != current) writeLocked(saved)
            saved
        }

    fun compareAndSet(expected: ShoppingLocalState, updated: ShoppingLocalState): ShoppingLocalState = synchronized(lock) {
        if (readLocked() != expected) throw ShoppingConcurrentEdit()
        if (updated != expected) writeLocked(updated)
        updated
    }

    fun disableCloud(): ShoppingLocalState = synchronized(lock) {
        val before = readLocked()
        val history = before.history ?: return@synchronized before
        if (!history.active) return@synchronized before
        before.copy(history = history.copy(active = false)).also { writeLocked(it) }
    }

    private fun writeLocked(next: ShoppingLocalState) {
        val bytes = ShoppingLocalCodec.encode(next).toByteArray(Charsets.UTF_8)
        require(bytes.size <= maxBytes)
        val output = file.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            file.finishWrite(output)
            revisions.value++
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun readLocked(): ShoppingLocalState {
        val stream = try {
            file.openRead()
        } catch (missing: java.io.FileNotFoundException) {
            if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw missing
            return ShoppingLocalState()
        }
        return stream.use {
            val buffer = ByteArray(8192)
            val sink = java.io.ByteArrayOutputStream()
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                require(sink.size() + count <= maxBytes)
                sink.write(buffer, 0, count)
            }
            val bytes = sink.toByteArray()
            ShoppingLocalCodec.decode(bytes.decodeToString(throwOnInvalidSequence = true))
        }
    }

    companion object {
        private val revisions = MutableStateFlow(0L)
        private val lock = Any()
        private const val maxBytes = 40 * 1024 * 1024
    }
}

internal object ShoppingLocalCodec {
    private fun canonical(id: String) = UUID.fromString(id).toString() == id

    fun validate(state: ShoppingLocalState): ShoppingLocalState {
        val ids = hashSetOf<String>()
        require(state.lists.size <= SHOPPING_LIST_LIMIT)
        require(state.selectedListId == null || state.lists.any { it.id == state.selectedListId })
        for (list in state.lists) {
            require(ids.add(list.id) && canonical(list.id))
            require(list.title.isNotBlank() && list.title.length <= 120)
            require(list.items.size <= SHOPPING_ITEM_LIMIT)
            for (item in list.items) {
                require(ids.add(item.id) && canonical(item.id) && canonical(item.revision))
                require(item.title.isNotBlank() && item.title.length <= 200)
                require(item.quantity == null || item.quantity.length <= 120)
            }
        }
        return state
    }

    fun encode(state: ShoppingLocalState): String = JSONObject()
        .put("version", if (state.history == null) 1 else 2)
        .also { json -> state.history?.let { history ->
            json.put("cloud", JSONObject().put("space", history.spaceId).put("account", history.account)
                .put("active", history.active).put("confirmed", JSONArray(history.confirmed.sorted()))
                .put("records", JSONArray(history.records.map { it.json() })))
        } }
        .put("selected", state.selectedListId ?: JSONObject.NULL)
        .put("lists", JSONArray(validate(state).lists.map { l ->
            JSONObject().put("id", l.id).put("title", l.title).put("collapsed", l.purchasedCollapsed)
                .put("items", JSONArray(l.items.map { i ->
                    JSONObject().put("id", i.id).put("title", i.title)
                        .put("quantity", i.quantity ?: JSONObject.NULL)
                        .put("purchased", i.purchased).put("revision", i.revision)
                }))
        })).toString()

    fun decode(raw: String): ShoppingLocalState {
        val document = JSONObject(raw)
        val version = document.get("version")
        require(version == 1 || version == 2)
        val history = if (version == 2) document.getJSONObject("cloud").let { cloud ->
            val space = cloud.string("space")
            val records = cloud.getJSONArray("records")
            val ids = cloud.getJSONArray("confirmed")
            require(records.length() <= SHOPPING_V2_LIMIT && ids.length() <= records.length())
            ShoppingHistory(space, cloud.string("account"), cloud.get("active") as Boolean,
                List(records.length()) { n ->
                    val rawRecord = records.get(n) as String
                    val id = JSONObject(rawRecord).get("eventId") as String
                    readShoppingOperation("phs2-$id.json", rawRecord, space)
                }, List(ids.length()) { ids.get(it) as String }.toSet().also { require(it.size == ids.length()) })
                .also { it.replica() }
        } else null
        val lists = document.getJSONArray("lists")
        require(lists.length() <= SHOPPING_LIST_LIMIT)
        return validate(ShoppingLocalState(
            lists = List(lists.length()) { index ->
                val l = lists.getJSONObject(index)
                val items = l.getJSONArray("items")
                require(items.length() <= SHOPPING_ITEM_LIMIT)
                ShoppingLocalList(l.string("id"), l.string("title"), List(items.length()) { item ->
                    val i = items.getJSONObject(item)
                    ShoppingLocalItem(i.string("id"), i.string("title"), i.nullableString("quantity"),
                        i.get("purchased") as Boolean, i.string("revision"))
                }, l.get("collapsed") as Boolean)
            },
            selectedListId = document.nullableString("selected"),
            history = history,
        ))
    }

    private fun JSONObject.string(key: String): String = get(key) as String
    private fun JSONObject.nullableString(key: String): String? = get(key).let {
        if (it === JSONObject.NULL) null else it as String
    }
}

package dev.mishakov.pockethub.shopping

import java.util.PriorityQueue
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader

internal const val SHOPPING_V2_NAMESPACE = "shopping-v1"
internal const val SHOPPING_V2_PROBE = "shopping-create-check-v2.dat"
internal const val SHOPPING_V2_PROBE_BODY = "shopping-conditional-create-v2"
internal const val SHOPPING_V2_PROBE_ATTEMPT = "shopping-overwrite-must-fail-v2"
internal const val SHOPPING_V2_LIMIT = 4096
internal const val SHOPPING_V2_BYTES = 16L * 1024 * 1024
internal const val SHOPPING_LIST_LIMIT = 100
internal const val SHOPPING_ITEM_LIMIT = 2048
private const val OBJECT_LIMIT = 64 * 1024

internal fun shoppingUuid(value: String): String {
    require(value.matches(Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")))
    require(value != "00000000-0000-0000-0000-000000000000")
    return value
}

internal fun shoppingV2File(name: String): Boolean = name.startsWith("phs2-") && name.endsWith(".json") &&
    runCatching { shoppingUuid(name.substring(5, name.length - 5)) }.isSuccess

internal data class ShoppingPlace(val left: String?, val right: String?)
internal data class ShoppingEntity(val listId: String, val itemId: String?) {
    val ownId get() = itemId ?: listId
}
internal data class ShoppingPatch(
    val title: String? = null, val quantity: String? = null, val purchased: Boolean? = null,
    val deleted: Boolean? = null, val place: ShoppingPlace? = null,
    val observed: List<String>? = null, val after: List<String>? = null
)
internal data class ShoppingOperation(
    val spaceId: String, val id: String, val entity: ShoppingEntity,
    val parents: List<String>, val patch: ShoppingPatch
) {
    init {
        shoppingUuid(spaceId); shoppingUuid(id); shoppingUuid(entity.listId)
        entity.itemId?.let(::shoppingUuid)
        require(entity.itemId != entity.listId)
        checkIds(parents, 64)
        require(id !in parents)
        patch.title?.let { require(it.isNotBlank() && it.length <= 100 && it.none(Char::isISOControl)) }
        patch.quantity?.let { require(entity.itemId != null && it.length <= 40 && it.none(Char::isISOControl)) }
        require(patch.purchased == null || entity.itemId != null)
        patch.place?.let { place ->
            place.left?.let(::shoppingUuid)
            place.right?.let(::shoppingUuid)
            require(place.left == null || place.left != place.right)
            require(place.left != entity.ownId && place.right != entity.ownId)
        }
        require((patch.observed != null) == (entity.itemId == null && patch.deleted != null))
        patch.observed?.let { checkIds(it, 1024) }
        patch.after?.let { require(patch.place != null); checkIds(it, 64) }
        require(patch.title != null || patch.quantity != null || patch.purchased != null ||
            patch.deleted != null || patch.place != null)
        if (parents.isEmpty()) require(patch.title != null && patch.place != null && patch.deleted != true && patch.observed.orEmpty().isEmpty())
    }
    val filename get() = "phs2-$id.json"
    fun json(): String {
        val edit = JSONObject()
        patch.title?.let { edit.put("title", it) }
        patch.quantity?.let { edit.put("quantity", it) }
        patch.purchased?.let { edit.put("purchased", it) }
        patch.deleted?.let { edit.put("deleted", it) }
        patch.place?.let { edit.put("place", JSONObject().put("left", it.left ?: JSONObject.NULL)
            .put("right", it.right ?: JSONObject.NULL)) }
        patch.observed?.let { edit.put("observed", JSONArray(it)) }
        patch.after?.let { edit.put("after", JSONArray(it)) }
        return JSONObject().put("schemaVersion", 2).put("spaceId", spaceId).put("eventId", id)
            .put("listId", entity.listId).put("itemId", entity.itemId ?: JSONObject.NULL)
            .put("parents", JSONArray(parents)).put("patch", edit).toString().also {
                require(utf8Size(it) <= OBJECT_LIMIT)
            }
    }
}
private fun checkIds(ids: List<String>, limit: Int) {
    require(ids.size <= limit && ids == ids.distinct().sorted())
    ids.forEach(::shoppingUuid)
}
private fun utf8Size(value: String) = value.encodeToByteArray(throwOnInvalidSequence = true).size

internal fun readShoppingOperation(filename: String, text: String, spaceId: String): ShoppingOperation {
    require(shoppingV2File(filename) && utf8Size(text) <= OBJECT_LIMIT)
    val reader = JsonReader(StringReader(text)).apply { isLenient = false }
    val root = reader.use {
        val value = it.readValue(0)
        require(it.peek() == JsonToken.END_DOCUMENT)
        value as JSONObject
    }
    require(root.keys().asSequence().toSet() ==
        setOf("schemaVersion", "spaceId", "eventId", "listId", "itemId", "parents", "patch"))
    require(root.get("schemaVersion") == 2L)
    fun JSONObject.text(key: String): String = get(key) as String
    fun JSONObject.optional(key: String): String? = if (get(key) == JSONObject.NULL) null else text(key)
    fun JSONObject.ids(key: String): List<String> = getJSONArray(key).let { a -> List(a.length()) { a.get(it) as String } }
    val p = root.getJSONObject("patch")
    require(p.keys().asSequence().all { it in setOf("title", "quantity", "purchased", "deleted", "place", "observed", "after") })
    val place = if (p.has("place")) p.getJSONObject("place").let {
        require(it.keys().asSequence().toSet() == setOf("left", "right"))
        ShoppingPlace(it.optional("left"), it.optional("right"))
    } else null
    val op = ShoppingOperation(root.text("spaceId"), root.text("eventId"),
        ShoppingEntity(root.text("listId"), root.optional("itemId")), root.ids("parents"),
        ShoppingPatch(if (p.has("title")) p.text("title") else null,
            if (p.has("quantity")) p.text("quantity") else null,
            if (p.has("purchased")) p.get("purchased") as Boolean else null,
            if (p.has("deleted")) p.get("deleted") as Boolean else null, place,
            if (p.has("observed")) p.ids("observed") else null,
            if (p.has("after")) p.ids("after") else null))
    require(op.spaceId == spaceId && op.filename == filename)
    return op
}
private fun JsonReader.readValue(depth: Int): Any {
    require(depth <= 6)
    return when (peek()) {
        JsonToken.BEGIN_OBJECT -> JSONObject().also { result ->
            beginObject()
            while (hasNext()) {
                val name = nextName()
                require(!result.has(name))
                result.put(name, readValue(depth + 1))
            }
            endObject()
        }
        JsonToken.BEGIN_ARRAY -> JSONArray().also {
            beginArray()
            while (hasNext()) {
                require(it.length() < 1025)
                it.put(readValue(depth + 1))
            }
            endArray()
        }
        JsonToken.STRING -> nextString()
        JsonToken.BOOLEAN -> nextBoolean()
        JsonToken.NUMBER -> nextString().also { require(it == "2") }.toLong()
        JsonToken.NULL -> { nextNull(); JSONObject.NULL }
        else -> error("Invalid shopping event")
    }
}

internal enum class ShoppingField { TITLE, QUANTITY, PURCHASED, DELETED, PLACE }
internal data class ShoppingFieldChoice(val eventId: String, val value: Any)
internal data class ShoppingProjection(
    val entity: ShoppingEntity, val title: String, val quantity: String?, val purchased: Boolean,
    val hidden: Boolean, val heads: List<String>, val placementHeads: List<String>,
    val conflicts: Map<ShoppingField, List<ShoppingFieldChoice>>,
    val deleteVsEdit: List<String>
)
internal class ShoppingIncompleteV2 : IllegalArgumentException()

internal class ShoppingReplica(space: String, input: List<ShoppingOperation>) {
    val events: Map<String, ShoppingOperation>
    val ordered: List<ShoppingOperation>
    val projection: Map<ShoppingEntity, ShoppingProjection>
    val listOrder: List<String>
    val itemOrder: Map<String, List<String>>

    init {
        require(input.size <= 2 * SHOPPING_V2_LIMIT)
        val byId = mutableMapOf<String, ShoppingOperation>()
        var bytes = 0L
        input.forEach {
            require(it.spaceId == space)
            val old = byId.putIfAbsent(it.id, it)
            if (old == null) bytes += utf8Size(it.json())
            else require(old == it)
            require(bytes <= SHOPPING_V2_BYTES && byId.size <= SHOPPING_V2_LIMIT)
        }
        events = byId
        val groups = byId.values.groupBy { it.entity }
        val roots = groups.mapValues { (_, versions) -> versions.filter { it.parents.isEmpty() }.map { it.id } }
        val entitiesById = groups.keys.associateBy { it.ownId }
        require(entitiesById.size == groups.size)
        fun required(id: String) = byId[id] ?: throw ShoppingIncompleteV2()
        val deps = byId.values.associate { op ->
            val link = linkedSetOf<String>()
            op.parents.forEach { require(required(it).entity == op.entity); link += it }
            op.patch.observed.orEmpty().forEach {
                val child = required(it)
                require(child.entity.itemId != null && child.entity.listId == op.entity.listId)
                link += it
            }
            op.patch.after.orEmpty().forEach {
                val sibling = required(it)
                require(sibling.entity != op.entity && sibling.patch.place != null && sameOrder(sibling.entity, op.entity))
                link += it
            }
            if (op.entity.itemId != null) {
                val list = ShoppingEntity(op.entity.listId, null)
                link += roots[list] ?: throw ShoppingIncompleteV2()
            }
            op.patch.place?.let { place ->
                listOfNotNull(place.left, place.right).forEach { anchor ->
                    entitiesById[anchor]?.let { require(sameOrder(it, op.entity)) }
                }
            }
            op.id to link
        }
        val children = mutableMapOf<String, MutableList<String>>()
        val count = deps.mapValues { it.value.size }.toMutableMap()
        deps.forEach { (id, parents) -> parents.forEach { children.getOrPut(it) { mutableListOf() }.add(id) } }
        val ready = PriorityQueue<String>()
        ready.addAll(count.filterValues { it == 0 }.keys)
        ordered = buildList {
            while (ready.isNotEmpty()) {
                val id = ready.remove()
                add(byId.getValue(id))
                children[id].orEmpty().forEach {
                    val n = count.getValue(it) - 1
                    count[it] = n
                    if (n == 0) ready.add(it)
                }
            }
        }
        require(ordered.size == byId.size)
        fun walk(starts: List<String>, accept: (ShoppingOperation) -> Boolean): Set<String> {
            val seen = hashSetOf<String>()
            val todo = ArrayDeque(starts)
            while (todo.isNotEmpty()) {
                val id = todo.removeLast()
                if (seen.add(id)) {
                    val op = byId.getValue(id)
                    if (accept(op)) todo.addAll(op.parents)
                }
            }
            return seen
        }
        val headsByEntity = groups.mapValues { (_, group) ->
            val overwritten = group.flatMap { it.parents }.toHashSet()
            group.filterNot { it.id in overwritten }.map { it.id }.sorted().also { require(it.size <= 64) }
        }
        projection = groups.mapValues { (entity, _) ->
            val heads = headsByEntity.getValue(entity)
            fun maxima(field: ShoppingField): List<ShoppingFieldChoice> {
                val found = mutableListOf<ShoppingFieldChoice>()
                walk(heads) { op ->
                    val v = fieldValue(op.patch, field)
                    if (v == null) true else {
                        found += ShoppingFieldChoice(op.id, v)
                        false
                    }
                }
                // A revision found along one head can be dominated by a revision
                // found along another head sharing ancestry on a different branch.
                val dominated = found.flatMap { choice ->
                    walk(byId.getValue(choice.eventId).parents) { true }
                }.toHashSet()
                return found.filterNot { it.eventId in dominated }.sortedBy { it.eventId }
            }
            val choices = ShoppingField.entries.associateWith(::maxima)
            val deletes = choices.getValue(ShoppingField.DELETED).filter { it.value == true }
            val incompatible = sortedSetOf<String>()
            for (death in deletes) {
                val event = byId.getValue(death.eventId)
                val before = walk(event.parents) { true }
                ShoppingField.entries.filter { it != ShoppingField.DELETED }.forEach { field ->
                    for (other in choices.getValue(field)) if (other.eventId !in before &&
                        other.eventId != death.eventId &&
                        death.eventId !in walk(byId.getValue(other.eventId).parents) { true }) incompatible += other.eventId
                }
                if (entity.itemId == null) {
                    val observed = walk(event.patch.observed.orEmpty()) { true }
                    headsByEntity.forEach { (child, childHeads) ->
                        if (child.itemId != null && child.listId == entity.listId)
                            incompatible += childHeads.filter { it !in observed }
                    }
                }
            }
            fun single(field: ShoppingField) = choices.getValue(field).map { it.value }.distinct().singleOrNull()
            ShoppingProjection(entity, (single(ShoppingField.TITLE) ?: choices.getValue(ShoppingField.TITLE).first().value) as String,
                (single(ShoppingField.QUANTITY) as? String)?.ifBlank { null },
                single(ShoppingField.PURCHASED) == true, deletes.isNotEmpty(), heads, choices.getValue(ShoppingField.PLACE).map { it.eventId },
                choices.filterValues { it.map { c -> c.value }.distinct().size > 1 }, incompatible.toList())
        }
        val lists = mutableListOf<String>()
        val items = mutableMapOf<String, MutableList<String>>()
        ordered.forEach { event ->
            val place = event.patch.place ?: return@forEach
            val scope = if (event.entity.itemId == null) lists else items.getOrPut(event.entity.listId) { mutableListOf() }
            val id = event.entity.ownId
            if (projection.getValue(event.entity).hidden) return@forEach
            scope.remove(id)
            val l = place.left?.let(scope::indexOf) ?: -1
            val r = place.right?.let(scope::indexOf) ?: -1
            val index = when {
                l >= 0 && r >= 0 -> if (l < r) r else l + 1
                r >= 0 -> r
                l >= 0 -> l + 1
                else -> scope.size
            }
            scope.add(index, id)
        }
        listOrder = lists.toList()
        itemOrder = items.mapValues { it.value.toList() }
    }
}
private fun sameOrder(a: ShoppingEntity, b: ShoppingEntity) =
    if (a.itemId == null) b.itemId == null else b.itemId != null && a.listId == b.listId
private fun fieldValue(patch: ShoppingPatch, field: ShoppingField): Any? = when (field) {
    ShoppingField.TITLE -> patch.title
    ShoppingField.QUANTITY -> patch.quantity
    ShoppingField.PURCHASED -> patch.purchased
    ShoppingField.DELETED -> patch.deleted
    ShoppingField.PLACE -> patch.place
}

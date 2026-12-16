package dev.mishakov.pockethub.shopping

import java.util.UUID

internal data class ShoppingHistory(
    val spaceId: String, val account: String, val active: Boolean,
    val records: List<ShoppingOperation>, val confirmed: Set<String>
) {
    init {
        shoppingUuid(spaceId)
        require(account.matches(Regex("[0-9a-f]{64}")))
        val ids = records.map { it.id }.toSet()
        require(records.size <= SHOPPING_V2_LIMIT && ids.size == records.size)
        require(records.all { it.spaceId == spaceId })
        require(ids.containsAll(confirmed))
    }

    val pending get() = records.size - confirmed.size
    fun replica() = ShoppingReplica(spaceId, records)
}

internal fun projectShopping(state: ShoppingLocalState, history: ShoppingHistory): ShoppingLocalState {
    val replica = history.replica()
    val priorLists = state.lists.associateBy { it.id }
    val lists = replica.listOrder.mapNotNull { id ->
        val list = replica.projection.getValue(ShoppingEntity(id, null))
        if (list.hidden) return@mapNotNull null
        val prior = priorLists[id]
        val oldItems = prior?.items.orEmpty().associateBy { it.id }
        val rows = replica.itemOrder[id].orEmpty().mapNotNull itemLoop@{ itemId ->
            val item = replica.projection.getValue(ShoppingEntity(id, itemId))
            if (item.hidden) return@itemLoop null
            // Event identity, not timestamps, invalidates an undo after a remote edit.
            val priorItem = oldItems[itemId]
            val revision = UUID.nameUUIDFromBytes(item.heads.joinToString(":").encodeToByteArray()).toString()
            if (priorItem != null && priorItem.revision == revision) priorItem
            else ShoppingLocalItem(itemId, item.title, item.quantity, item.purchased, revision)
        }
        ShoppingLocalList(id, list.title, rows, prior?.purchasedCollapsed ?: false)
    }
    return ShoppingLocalCodec.validate(state.copy(lists = lists, history = history,
        selectedListId = state.selectedListId?.takeIf { id -> lists.any { it.id == id } } ?: lists.firstOrNull()?.id))
}

/** The edit and its immutable outbox event are committed in the same local AtomicFile. */
internal fun buildShoppingHistory(
    before: ShoppingLocalState, after: ShoppingLocalState, history: ShoppingHistory,
    moved: ShoppingEntity? = null
): ShoppingHistory {
    val graph = history.replica()
    val new = mutableListOf<ShoppingOperation>()
    val localPlacements = mutableMapOf<String, String>()

    fun emit(entity: ShoppingEntity, patch: ShoppingPatch) {
        val state = graph.projection[entity]
        if (state != null) require(state.conflicts.isEmpty() && state.deleteVsEdit.isEmpty()) {
            "Resolve this shopping conflict before editing"
        }
        val op = ShoppingOperation(history.spaceId, UUID.randomUUID().toString(), entity, state?.heads.orEmpty(), patch)
        new += op
        if (patch.place != null) localPlacements[entity.ownId] = op.id
    }
    fun placement(ids: List<String>, id: String): ShoppingPlace {
        val i = ids.indexOf(id)
        check(i >= 0)
        return ShoppingPlace(ids.getOrNull(i - 1), ids.getOrNull(i + 1))
    }
    fun rootPlacement(ids: List<String>, id: String, previous: Set<String>): ShoppingPlace {
        val i = ids.indexOf(id)
        check(i >= 0)
        return ShoppingPlace(ids.getOrNull(i - 1),
            ids.drop(i + 1).firstOrNull { it in previous })
    }
    fun witnesses(place: ShoppingPlace, listId: String?): List<String> =
        listOfNotNull(place.left, place.right).flatMap { anchor ->
            localPlacements[anchor]?.let(::listOf) ?: graph.projection[
                if (listId == null) ShoppingEntity(anchor, null) else ShoppingEntity(listId, anchor)
            ]?.placementHeads.orEmpty()
        }.distinct().sorted()

    val parents = before.lists.associateBy { it.id }
    val now = after.lists.associateBy { it.id }
    val listIds = after.lists.map { it.id }
    before.lists.filter { it.id !in now }.forEach { removed ->
        val witnessed = graph.projection.values.filter { it.entity.listId == removed.id && it.entity.itemId != null }
            .flatMap { it.heads }.distinct().sorted()
        emit(ShoppingEntity(removed.id, null), ShoppingPatch(deleted = true, observed = witnessed))
    }
    for (list in after.lists) {
        val old = parents[list.id]
        val listEntity = ShoppingEntity(list.id, null)
        val listPlace = when {
            old == null -> rootPlacement(listIds, list.id, parents.keys)
            moved == listEntity -> placement(listIds, list.id)
            else -> null
        }
        if (old == null || old.title != list.title || listPlace != null) {
            if (old == null) require(listEntity !in graph.projection)
            emit(listEntity, ShoppingPatch(title = list.title.takeIf { it != old?.title },
                place = listPlace, after = listPlace?.let { witnesses(it, null) }))
        }
        val oldItems = old?.items.orEmpty().associateBy { it.id }
        val itemIds = list.items.map { it.id }
        oldItems.keys.filter { it !in itemIds }.forEach {
            emit(ShoppingEntity(list.id, it), ShoppingPatch(deleted = true))
        }
        for (item in list.items) {
            val prev = oldItems[item.id]
            val entity = ShoppingEntity(list.id, item.id)
            val place = when {
                prev == null -> rootPlacement(itemIds, item.id, oldItems.keys)
                moved == entity -> placement(itemIds, item.id)
                else -> null
            }
            val title = item.title.takeIf { it != prev?.title }
            val quantity = if (item.quantity != prev?.quantity) item.quantity.orEmpty() else null
            val purchased = item.purchased.takeIf { it != (prev?.purchased ?: false) }
            if (title != null || quantity != null || purchased != null || place != null) {
                if (prev == null) require(entity !in graph.projection)
                emit(entity, ShoppingPatch(title, quantity, purchased, place = place,
                    after = place?.let { witnesses(it, list.id) }))
            }
        }
    }
    return history.copy(records = history.records + new)
}

internal fun chooseShoppingConflict(
    history: ShoppingHistory, entity: ShoppingEntity, expected: List<String>,
    field: ShoppingField, chosen: String? = null, keepDeleted: Boolean? = null
): ShoppingHistory {
    val replica = history.replica()
    val row = replica.projection.getValue(entity)
    require(row.heads == expected)
    val choices = row.conflicts[field].orEmpty()
    val choice = choices.firstOrNull { it.eventId == chosen }?.value
    val patch = when (field) {
        ShoppingField.TITLE -> ShoppingPatch(title = choice as String)
        ShoppingField.QUANTITY -> ShoppingPatch(quantity = choice as String)
        ShoppingField.PURCHASED -> ShoppingPatch(purchased = choice as Boolean)
        ShoppingField.PLACE -> {
            val place = choice as ShoppingPlace
            val after = replica.events.getValue(requireNotNull(chosen)).patch.after
            ShoppingPatch(place = place, after = after)
        }
        ShoppingField.DELETED -> {
            require(row.deleteVsEdit.isNotEmpty() || choices.isNotEmpty())
            val deleted = keepDeleted ?: (choice as Boolean)
            val seen = if (entity.itemId == null) replica.projection.values
                .filter { it.entity.listId == entity.listId && it.entity.itemId != null }
                .flatMap { it.heads }.distinct().sorted() else null
            ShoppingPatch(deleted = deleted, observed = seen)
        }
    }
    val latest = ShoppingOperation(history.spaceId, UUID.randomUUID().toString(), entity, row.heads, patch)
    return history.copy(records = history.records + latest).also { it.replica() }
}

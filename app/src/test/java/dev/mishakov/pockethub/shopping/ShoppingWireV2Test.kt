package dev.mishakov.pockethub.shopping

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShoppingWireV2Test {
    private fun id(n: Int) = "10000000-0000-4000-8000-" + n.toString().padStart(12, '0')
    private val space = id(1)
    private val list = ShoppingEntity(id(2), null)
    private val a = ShoppingEntity(list.listId, id(3))
    private val b = ShoppingEntity(list.listId, id(4))
    private val c = ShoppingEntity(list.listId, id(5))
    private fun op(n: Int, entity: ShoppingEntity, patch: ShoppingPatch, vararg parents: Int) =
        ShoppingOperation(space, id(n), entity, parents.map(::id).sorted(), patch)
    private fun create(n: Int, entity: ShoppingEntity, title: String) =
        op(n, entity, ShoppingPatch(title = title, place = ShoppingPlace(null, null)))
    private val start = listOf(create(10, list, "Weekly"), create(11, a, "Tea"),
        create(12, b, "Rice"), create(13, c, "Apples"))

    @Test fun roundTripIsStrictAndRejectsDuplicateKeysWrongNameAndUnknownFields() {
        val source = op(14, a, ShoppingPatch(quantity = "2 bags", purchased = true,
            place = ShoppingPlace(null, b.itemId), after = listOf(id(12))), 11)
        assertEquals(source, readShoppingOperation(source.filename, source.json(), space))
        for (bad in listOf(source.json().replaceFirst("\"schemaVersion\":2", "\"schemaVersion\":2,\"schemaVersion\":2"),
            source.json().replaceFirst("\"quantity\":", "\"unexpected\":"))) {
            assertThrows(IllegalArgumentException::class.java) { readShoppingOperation(source.filename, bad, space) }
        }
        assertThrows(IllegalArgumentException::class.java) { readShoppingOperation(start[0].filename, source.json(), space) }
    }

    @Test fun distinctFieldsAndSiblingMovesConvergeAcrossDifferentArrivalOrders() {
        val edits = listOf(op(20, a, ShoppingPatch(quantity = "2"), 11),
            op(21, a, ShoppingPatch(purchased = true), 11),
            op(22, b, ShoppingPatch(place = ShoppingPlace(c.itemId, null), after = listOf(id(13))), 12),
            op(23, c, ShoppingPatch(place = ShoppingPlace(null, a.itemId), after = listOf(id(11))), 13))
        val normal = ShoppingReplica(space, start + edits)
        val reverse = ShoppingReplica(space, (start + edits).reversed())
        assertEquals(normal.itemOrder, reverse.itemOrder)
        assertEquals(normal.projection, reverse.projection)
        assertEquals("2", normal.projection.getValue(a).quantity)
        assertTrue(normal.projection.getValue(a).purchased)
        assertTrue(normal.projection.getValue(a).conflicts.isEmpty())
        assertEquals(listOf(c.itemId, a.itemId, b.itemId), normal.itemOrder.getValue(list.listId))
    }

    @Test fun listDeletePreservesUnobservedChildAndCompetingFieldChoices() {
        val edit = op(20, a, ShoppingPatch(title = "Green tea"), 11)
        val competing = op(21, a, ShoppingPatch(title = "Black tea"), 11)
        val deleted = op(22, list, ShoppingPatch(deleted = true, observed = listOf(id(11), id(12), id(13))), 10)
        val replica = ShoppingReplica(space, start + listOf(deleted, edit, competing))
        assertTrue(replica.projection.getValue(list).hidden)
        assertEquals(listOf(id(20), id(21)), replica.projection.getValue(list).deleteVsEdit)
        assertEquals(listOf("Green tea", "Black tea"),
            replica.projection.getValue(a).conflicts.getValue(ShoppingField.TITLE).map { it.value })
        val resolved = op(23, list, ShoppingPatch(deleted = false, observed = listOf(id(12), id(13), id(20), id(21))), 22)
        assertFalse(ShoppingReplica(space, start + listOf(deleted, edit, competing, resolved)).projection.getValue(list).hidden)
    }

    @Test fun missingCausalParentRefusesPartialProjection() {
        val move = op(22, b, ShoppingPatch(place = ShoppingPlace(c.itemId, null), after = listOf(id(99))), 12)
        assertThrows(ShoppingIncompleteV2::class.java) { ShoppingReplica(space, start + move) }
    }
}

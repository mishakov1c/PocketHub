package dev.mishakov.pockethub.shopping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShoppingLocalTest {
    @Test fun roundTripPreservesOrderSelectionCollapseAndExactQuantity() {
        val a = ShoppingLocalItem(title = "Молоко", quantity = " ½ л / две пачки ")
        val b = ShoppingLocalItem(title = "Молоко", purchased = true)
        val first = ShoppingLocalList(title = "Магазин", items = listOf(b, a), purchasedCollapsed = true)
        val second = ShoppingLocalList(title = "Магазин")
        val state = ShoppingLocalState(listOf(second, first), first.id)
        assertEquals(state, ShoppingLocalCodec.decode(ShoppingLocalCodec.encode(state)))
    }

    @Test fun staleUndoCannotClobberANewerEditOrRestoreMissingItem() {
        val before = ShoppingLocalItem(title = "Рис")
        val changed = ShoppingLocalItem(id = before.id, title = "Рис", purchased = true)
        val newer = changed.copy(title = "Рис басмати")
        val list = ShoppingLocalList(title = "Магазин", items = listOf(newer))
        val state = ShoppingLocalState(listOf(list))
        assertEquals(state, state.undoItem(list.id, before.revision, before))
        val undone = state.undoItem(list.id, newer.revision, before).lists.single().items.single()
        assertEquals(before.title, undone.title)
        assertEquals(false, undone.purchased)
        assertNotEquals(newer.revision, undone.revision)
        val empty = ShoppingLocalState(listOf(list.copy(items = emptyList())))
        assertEquals(empty, empty.undoItem(list.id, newer.revision, before))
    }

    @Test fun invalidVersionAndDuplicateIdsFailClosed() {
        assertThrows(IllegalArgumentException::class.java) {
            ShoppingLocalCodec.decode("""{"version":3,"lists":[],"selected":null}""")
        }
        val row = ShoppingLocalItem(title = "Рис")
        assertThrows(IllegalArgumentException::class.java) {
            ShoppingLocalCodec.encode(ShoppingLocalState(listOf(
                ShoppingLocalList(title = "Магазин", items = listOf(row, row))
            )))
        }
    }
}

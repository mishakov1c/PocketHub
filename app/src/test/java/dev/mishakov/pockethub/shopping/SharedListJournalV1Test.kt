package dev.mishakov.pockethub.shopping

import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedListJournalV1Test {
    @get:Rule val temp = TemporaryFolder()
    private val room = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val me = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val peer = UUID.fromString("33333333-3333-4333-8333-333333333333")
    private val manifest = SharedListManifestV1(room, 1, me)
    private val pin = SharedListBindingV1(manifest, "test", "scope", "acct", "g1", me)
    private var generation: String? = "g1"

    private fun journal(p: SharedListBindingV1 = pin) = SharedListJournalV1(temp.root, p) { generation }
    private fun proof() = SharedMountProofV1(manifest.encode(), SharedListProviderObservationV1(
        "test", "scope", "acct", "g1", me, me, SharedListRole.OWNER, true, true, true))
    private fun id(n: Int) = "cccccccc-cccc-4ccc-8ccc-" + n.toString().padStart(12, '0')
    private fun root(n: Int) = ShoppingOperation(room.toString(), id(n), ShoppingEntity(id(n + 30), null),
        emptyList(), ShoppingPatch(title = "List $n", place = ShoppingPlace(null, null)))
    private fun record(op: ShoppingOperation, author: UUID = me) =
        SharedVerifiedRecordV1(op.filename, author, op.json().encodeToByteArray())

    @Test fun durableAckRejectsConcurrentEditAndNeverMakesBaselineUnread() = runBlocking<Unit> {
        assertEquals(1L, journal().initialize(proof()))
        val first = root(1)
        val other = root(2)
        val newPeer = root(3)
        val afterFirst = journal().queue(1, first)
        val receipt = SharedDurableReceiptV1(pin, afterFirst, listOf(record(first)), emptyList(), setOf(first.id))
        val afterSecond = journal().queue(afterFirst, other)
        assertFalse(journal().commit(receipt))
        assertEquals(listOf(first.id, other.id), journal().snapshot().pending.map { it.id })
        assertTrue(journal().snapshot().trusted.isEmpty())
        assertTrue(journal().commit(receipt.copy(expectedRevision = afterSecond)))
        val baseline = journal().snapshot()
        assertEquals(listOf(other.id), baseline.pending.map { it.id })
        assertEquals(listOf(first.filename), baseline.trusted.map { it.name })
        assertTrue(journal().let { it.noticeBatchesAfter(it.noticeCursor()).batches.isEmpty() })
        val verified = baseline.trusted + record(newPeer, peer)
        assertTrue(journal().commit(SharedDurableReceiptV1(pin, baseline.revision, verified,
            listOf(record(newPeer, peer)), emptySet())))
        val batch = journal().let { it.noticeBatchesAfter(it.noticeCursor(baseline.revision)).batches.single() }
        assertEquals(listOf(first.entity.listId), batch.before.listOrder)
        assertEquals(setOf(first.entity.listId, newPeer.entity.listId), batch.after.listOrder.toSet())
        assertEquals(peer, batch.records.single().author)
        assertEquals(listOf(other.id), journal().snapshot().pending.map { it.id })
    }

    @Test fun mismatchedAuthorCannotAcknowledgeAndRevocationKeepsDurablePendingBytes() = runBlocking<Unit> {
        val op = root(1)
        journal().initialize(proof())
        val revision = journal().queue(1, op)
        val receipt = SharedDurableReceiptV1(pin, revision, listOf(record(op, peer)), emptyList(), setOf(op.id))
        assertTrue(runCatching { journal().commit(receipt) }.isFailure)
        assertEquals(listOf(op.id), journal().snapshot().pending.map { it.id })
        journal().revoke()
        assertFalse(journal().commit(receipt))
        assertTrue(runCatching { journal().snapshot() }.isFailure)
        val raw = File(temp.root, "SharedLists-v1/journal.json").readText()
        assertTrue(raw.contains(op.filename))
        assertTrue(raw.contains("\"revoked\":true"))
    }

    @Test fun changedCredentialsOrDifferentPinRejectsAccessWithoutResettingState() = runBlocking<Unit> {
        journal().initialize(proof())
        val op = root(1)
        val revision = journal().queue(1, op)
        val storage = File(temp.root, "SharedLists-v1/journal.json")
        val original = storage.readBytes()
        generation = "g2"
        assertFalse(journal().isCurrent(pin, revision))
        assertFalse(journal().commit(SharedDurableReceiptV1(pin, revision, listOf(record(op)), emptyList(), setOf(op.id))))
        assertTrue(runCatching { journal(pin.copy(credentialGeneration = "g2")).snapshot() }.isFailure)
        assertArrayEquals(original, storage.readBytes())
        generation = "g1"
        assertEquals(op.id, journal().snapshot().pending.single().id)
        assertFalse(File(temp.root, "shopping-local-v1.json").exists())
    }
    @Test fun noticePagesNeverSkipAnAdmittedCommitAndCursorIsPinned() = runBlocking<Unit> {
        val journal = journal()
        journal.initialize(proof())
        val initial = journal.snapshot()
        assertTrue(journal.commit(SharedDurableReceiptV1(pin, initial.revision, emptyList(), emptyList(), emptySet())))
        for (n in 1..18) {
            val old = journal.snapshot()
            val record = record(root(n), peer)
            assertTrue(journal.commit(SharedDurableReceiptV1(pin, old.revision,
                old.trusted + record, listOf(record), emptySet())))
        }
        val first = journal.noticeBatchesAfter(journal.noticeCursor())
        assertEquals(16, first.batches.size)
        assertTrue(first.hasMore)
        assertEquals(first.batches.last().revision, first.next.through)
        assertTrue(runCatching { journal.noticeBatchesAfter(first.next, 17) }.isFailure)
        assertTrue(runCatching {
            journal.noticeBatchesAfter(first.next.copy(binding = pin.copy(authenticatedAccountIdentity = "other")))
        }.isFailure)
        val reopened = journal()
        val next = reopened.noticeBatchesAfter(first.next)
        assertFalse(next.hasMore)
        assertEquals((1..18).map { root(it).filename },
            (first.batches + next.batches).map { it.records.single().name })
        assertEquals(first.batches.last().after.listOrder, next.batches.first().before.listOrder)
        assertTrue(reopened.noticeBatchesAfter(next.next).batches.isEmpty())
        generation = "g2"
        assertTrue(runCatching { reopened.noticeBatchesAfter(next.next) }.isFailure)
    }

}

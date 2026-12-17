package dev.mishakov.pockethub.shopping

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedListExchangeV1Test {
    private val room = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val alice = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val bob = UUID.fromString("33333333-3333-4333-8333-333333333333")
    private val manifest = SharedListManifestV1(room, 1, alice)

    private fun binding(account: String, actor: UUID) =
        SharedListBindingV1(manifest, "test-only", "synthetic-shared", account, "epoch-1", actor)

    private class MemoryJournal(private val binding: SharedListBindingV1) : SharedExchangeJournalV1 {
        private var revision = 1L
        var active = true
        var trusted = emptyList<SharedVerifiedRecordV1>()
        var pending = emptyList<ShoppingOperation>()
        var receipt: SharedDurableReceiptV1? = null
        override suspend fun snapshot() = SharedExchangeSnapshotV1(binding, revision, trusted, pending)
        override suspend fun isCurrent(binding: SharedListBindingV1, revision: Long) =
            active && binding == this.binding && revision == this.revision
        override suspend fun commit(receipt: SharedDurableReceiptV1): Boolean {
            if (!isCurrent(receipt.binding, receipt.expectedRevision)) return false
            trusted = receipt.verified
            pending = pending.filterNot { it.id in receipt.acknowledgedIds }
            this.receipt = receipt
            revision++
            return true
        }
    }

    private inner class Fixture {
        val docs = linkedMapOf<String, SharedVerifiedRecordV1>()
        val denied = mutableSetOf<String>()
        val demoted = mutableSetOf<String>()
        var afterCreate: () -> Unit = {}
        var afterRead: () -> Unit = {}
        val offline = mutableSetOf<String>()
        var incomplete = false
        var unproven = false
        var loseAck = false
        var hideAfterWrite = false
        var writes = 0
        fun mount(b: SharedListBindingV1): SharedListTransportV1 = object : SharedListTransportV1 {
            override suspend fun proveMount(): SharedMountProofV1? {
                if (b.authenticatedAccountIdentity in offline) throw IOException("synthetic offline")
                if (b.authenticatedAccountIdentity in denied) return null
                return SharedMountProofV1(manifest.encode(), SharedListProviderObservationV1(
                    b.authority, b.folderIdentity, b.authenticatedAccountIdentity, b.credentialGeneration,
                    b.actor, alice, when {
                        b.authenticatedAccountIdentity in demoted -> SharedListRole.VIEWER
                        b.actor == alice -> SharedListRole.OWNER
                        else -> SharedListRole.EDITOR
                    }, mayRead = true, mayCreate = b.authenticatedAccountIdentity !in demoted,
                    atomicCreateVerified = !unproven))
            }
            override suspend fun inventory() = SharedCompleteInventoryV1(docs.keys.toList(), !incomplete)
            override suspend fun read(name: String, byteLimit: Int): SharedVerifiedRecordV1 {
                if (hideAfterWrite) throw IOException("synthetic eventual visibility")
                return docs.getValue(name).also { check(it.size <= byteLimit); afterRead() }
            }
            override suspend fun createOnly(name: String, bytes: ByteArray): SharedCreateResultV1 {
                if (name in docs) return SharedCreateResultV1.EXISTS
                docs[name] = SharedVerifiedRecordV1(name, b.actor, bytes)
                writes++
                afterCreate()
                return if (loseAck) SharedCreateResultV1.UNKNOWN else SharedCreateResultV1.CREATED
            }
        }
    }

    private val list = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val item = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private fun id(i: Int) = "cccccccc-cccc-4ccc-8ccc-" + i.toString().padStart(12, '0')
    private fun rootOp() = ShoppingOperation(room.toString(), id(1), ShoppingEntity(list, null), emptyList(),
        ShoppingPatch(title = "Shared", place = ShoppingPlace(null, null)))
    private fun itemOp() = ShoppingOperation(room.toString(), id(2), ShoppingEntity(list, item), emptyList(),
        ShoppingPatch(title = "Original", place = ShoppingPlace(null, null)))

    @Test fun separateAccountsRecoverThenApplyForeignAndDoNotRepeatAfterReload() = runBlocking<Unit> {
        val f = Fixture()
        val a = binding("account-A", alice)
        val b = binding("account-B", bob)
        val ja = MemoryJournal(a)
        val jb = MemoryJournal(b)
        val first = SharedListExchangeV1(ja, f.mount(a))
        val second = SharedListExchangeV1(jb, f.mount(b))
        ja.pending = listOf(rootOp(), itemOp())
        f.offline += "account-A"
        assertTrue(runCatching { first.exchange() }.isFailure)
        assertEquals(2, ja.pending.size)
        assertEquals(0, f.writes)
        f.offline.clear()
        f.loseAck = true
        assertEquals(setOf(id(1), id(2)), first.exchange().acknowledgedIds)
        assertTrue(ja.pending.isEmpty())
        assertEquals(2, second.exchange().appliedRemote.size)
        assertTrue(second.exchange().appliedRemote.isEmpty())
        val change = ShoppingOperation(room.toString(), id(3), ShoppingEntity(list, item), listOf(id(2)),
            ShoppingPatch(quantity = "2 kg"))
        jb.pending = listOf(change)
        assertEquals(setOf(id(3)), second.exchange().acknowledgedIds)
        assertEquals(bob, first.exchange().appliedRemote.single().author)
        assertTrue(first.exchange().appliedRemote.isEmpty())
        assertEquals(3, f.writes)
        f.denied += "account-B"
        val local = ShoppingOperation(room.toString(), id(4), ShoppingEntity(list, item), listOf(id(3)),
            ShoppingPatch(title = "Offline queued"))
        jb.pending = listOf(local)
        assertTrue(runCatching { second.exchange() }.isFailure)
        assertEquals(listOf(local), jb.pending)
        assertEquals(3, f.writes)
    }

    @Test fun incompleteProofAndUncertainReadbackKeepPendingUntilExactRetry() = runBlocking<Unit> {
        val f = Fixture()
        val a = binding("account-A", alice)
        val journal = MemoryJournal(a)
        journal.pending = listOf(rootOp())
        val exchange = SharedListExchangeV1(journal, f.mount(a))
        f.incomplete = true
        assertTrue(runCatching { exchange.exchange() }.isFailure)
        f.incomplete = false
        f.unproven = true
        assertTrue(runCatching { exchange.exchange() }.isFailure)
        assertEquals(0, f.writes)
        f.unproven = false
        f.loseAck = true
        f.hideAfterWrite = true
        assertTrue(runCatching { exchange.exchange() }.isFailure)
        assertEquals(1, journal.pending.size)
        assertNull(journal.receipt)
        assertEquals(1, f.writes)
        f.hideAfterWrite = false
        assertEquals(setOf(id(1)), exchange.exchange().acknowledgedIds)
        assertEquals(1, f.writes)
        assertTrue(journal.pending.isEmpty())
    }

    @Test fun duplicateBytesFromWrongAuthorAndMissingTrustedHistoryFailClosed() = runBlocking<Unit> {
        val f = Fixture()
        val a = binding("account-A", alice)
        val journal = MemoryJournal(a)
        val exchange = SharedListExchangeV1(journal, f.mount(a))
        val root = rootOp()
        journal.pending = listOf(root)
        f.docs[root.filename] = SharedVerifiedRecordV1(root.filename, bob, root.json().encodeToByteArray())
        assertTrue(runCatching { exchange.exchange() }.isFailure)
        f.docs.clear()
        exchange.exchange()
        f.docs.clear()
        assertTrue(runCatching { exchange.exchange() }.isFailure)
        assertEquals(1, journal.trusted.size)
        assertEquals(1, f.writes)
    }
    @Test fun demotionAfterCreateOrAtClosingVerificationNeverAcknowledgesPending() = runBlocking<Unit> {
        for (late in listOf(false, true)) {
            val f = Fixture()
            val account = "account-B"
            val b = binding(account, bob)
            val journal = MemoryJournal(b)
            val root = rootOp()
            journal.pending = listOf(root)
            if (late) {
                var reads = 0
                f.afterRead = { if (++reads == 2) f.demoted += account }
            } else f.afterCreate = { f.demoted += account }
            val exchange = SharedListExchangeV1(journal, f.mount(b))

            assertTrue(runCatching { exchange.exchange() }.isFailure)
            assertEquals(1, f.writes)
            assertEquals(listOf(root), journal.pending)
            assertNull(journal.receipt)
            assertTrue(journal.trusted.isEmpty())
            assertTrue(runCatching { exchange.exchange() }.isFailure)
            assertEquals(listOf(root), journal.pending)

            // Read-only replication with no local pending work still works for a viewer.
            val viewer = MemoryJournal(b)
            assertEquals(1, SharedListExchangeV1(viewer, f.mount(b)).exchange().verified.size)
            f.demoted.clear()
            assertEquals(setOf(root.id), exchange.exchange().acknowledgedIds)
            assertTrue(journal.pending.isEmpty())
            assertEquals(1, f.writes)
        }
    }

}

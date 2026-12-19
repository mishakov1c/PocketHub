package dev.mishakov.pockethub.shopping

import android.content.ContextWrapper
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** Same immutable Windows journal, distinct AtomicFiles, real cloud merge and queue logic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShoppingRecoveryTest {
    private val space = "00000000-0000-4000-8000-000000000064"
    private val seed = requireNotNull(javaClass.getResourceAsStream("/shopping-windows-outbox.jsonl"))
        .bufferedReader().useLines { lines ->
            lines.associateBy { "phs2-" + JSONObject(it).getString("eventId") + ".json" }
        }
    private val remote = object : ShoppingRemote {
        val docs = seed.toMutableMap()
        val writes = mutableListOf<String>()
        var probes = 0
        var offline = false
        var beforeList: () -> Unit = {}
        var beforeRead: () -> Unit = {}
        var afterPut: () -> Unit = {}
        var inventory: (List<String>) -> List<String> = { it }
        private var reversed = false

        override suspend fun list(): List<String> {
            if (offline) throw IOException("offline")
            beforeList()
            reversed = !reversed
            return inventory(if (reversed) docs.keys.reversed() else docs.keys.toList())
        }

        override suspend fun read(name: String): String {
            beforeRead()
            return docs.getValue(name)
        }

        override suspend fun prove(create: Boolean) { probes++ }

        override suspend fun upload(name: String, body: String) {
            writes += name
            assertNull("Repeated PUT for $name", docs.putIfAbsent(name, body))
            afterPut()
        }
    }

    private inner class Device(name: String) {
        private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getNoBackupFilesDir() = File(baseContext.noBackupFilesDir, name).apply {
                check(isDirectory || mkdirs())
            }
        }
        // No in-memory client or disk object survives retries.
        val disk get() = ShoppingLocal(context)
        val cloud get() = ShoppingCloud(disk) { ShoppingEndpoint(space, "e".repeat(64), remote) }
        suspend fun join() {
            val initial = cloud.enable(cloud.preview())
            assertEquals(5, initial.history!!.confirmed.size)
            assertEquals(listOf("Яблоки", "Овсянка"), initial.lists.single().items.map { it.title })
        }

        fun edit(change: (ShoppingLocalItem) -> ShoppingLocalItem) = disk.mutate { state ->
            val list = state.lists.single()
            state.copy(lists = listOf(list.copy(items = listOf(change(list.items.first()), list.items.last()))))
        }
    }

    private val ShoppingLocalState.apple get() = lists.single().items.first()
    private val ShoppingLocalState.entity get() = ShoppingEntity(lists.single().id, apple.id)

    private suspend fun converge(a: Device, b: Device, changes: Int): ShoppingLocalState {
        val result = a.cloud.sync()
        assertEquals(result, b.cloud.pull())
        assertEquals(result, a.disk.read())
        assertEquals(result, b.disk.read())
        val history = requireNotNull(result.history)
        assertEquals(0, history.pending)
        assertEquals(changes + 5, history.records.size)
        assertEquals(history.records.map { it.id }.toSet(), history.confirmed)
        assertEquals(history.records.map { it.filename }.toSet(), remote.docs.keys)
        assertEquals(changes, remote.writes.size)
        seed.forEach { (path, raw) -> assertEquals(raw, remote.docs[path]) }
        assertEquals(2, result.lists.single().items.map { it.id }.toSet().size)
        assertEquals(2, result.lists.single().items.size)
        return result
    }

    @Test fun fortyOfflineChangesSurviveLostRepliesAndCompetingPulls() = runBlocking<Unit> {
        val a = Device("a")
        val b = Device("b")
        a.join()
        b.join()
        remote.offline = true
        repeat(40) { n ->
            val saved = a.edit { it.copy(quantity = "${n + 1} кг", purchased = n % 2 == 1) }
            assertEquals(n + 1, saved.history!!.pending)
            if (n % 5 == 4) {
                assertTrue(runCatching { a.cloud.sync() }.exceptionOrNull() is IOException)
                assertEquals(saved, a.disk.read())
            }
        }
        val ids = a.disk.read().history!!.records.map { it.id }.toSet()
        remote.offline = false
        remote.afterPut = { if (remote.writes.size % 5 == 0) throw IOException("reply lost") }
        repeat(8) { n ->
            assertTrue(runCatching { a.cloud.sync() }.exceptionOrNull() is IOException)
            assertEquals((n + 1) * 5, remote.writes.size)
            val probes = remote.probes
            val pulled = a.cloud.pull()
            val history = requireNotNull(pulled.history)
            assertEquals(40 - (n + 1) * 5, history.pending)
            assertEquals(ids, history.records.map { it.id }.toSet())
            assertEquals("40 кг", pulled.apple.quantity)
            assertEquals("${(n + 1) * 5} кг", b.cloud.pull().apple.quantity)
            assertEquals(probes, remote.probes)
        }
        remote.afterPut = {}
        b.edit { it.copy(title = "Яблоки с дачи") }
        (1..16).map { n -> async { if (n % 2 == 0) b.cloud.sync() else a.cloud.pull() } }.awaitAll()
        val result = converge(a, b, 41)
        assertTrue(result.apple.purchased)
        assertEquals("40 кг", result.apple.quantity)
        assertEquals("Яблоки с дачи", result.apple.title)
    }

    @Test fun partialReadAndUnstableInventoryNeverCommitHalfAFeed() = runBlocking<Unit> {
        val a = Device("a")
        val b = Device("b")
        a.join()
        b.join()
        val before = a.edit { it.copy(purchased = true) }
        b.edit { it.copy(quantity = "7 кг") }
        b.cloud.sync()
        var reads = 0
        remote.beforeRead = { if (++reads == 4) throw IOException("read failed") }
        assertTrue(runCatching { a.cloud.pull() }.exceptionOrNull() is IOException)
        assertEquals(before, a.disk.read())
        remote.beforeRead = {}
        var snapshots = 0
        remote.inventory = { if (++snapshots == 2) it.dropLast(1) else it }
        assertTrue(runCatching { a.cloud.pull() }.exceptionOrNull() is IllegalStateException)
        assertEquals(before, a.disk.read())
        remote.inventory = { it + it.first() }
        assertTrue(runCatching { a.cloud.pull() }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(before, a.disk.read())
        remote.inventory = { it }
        val merged = a.cloud.pull()
        assertTrue(merged.apple.purchased)
        assertEquals("7 кг", merged.apple.quantity)
        val history = requireNotNull(merged.history)
        assertEquals(1, history.pending)
        assertEquals(1, remote.writes.size)
        assertTrue(history.replica().projection.getValue(merged.entity).conflicts.isEmpty())
        converge(a, b, 2)
    }

    @Test fun localEditDuringUploadAndLostVerificationDoNotRegressTheQueue() = runBlocking<Unit> {
        val a = Device("a")
        val b = Device("b")
        a.join()
        b.join()
        a.edit { it.copy(quantity = "4 кг") }
        remote.afterPut = { a.edit { it.copy(quantity = "5 кг") } }
        assertTrue(runCatching { a.cloud.sync() }.exceptionOrNull() is ShoppingConcurrentEdit)
        assertEquals("5 кг", a.disk.read().apple.quantity)
        assertEquals(2, a.disk.read().history!!.pending)
        assertEquals("4 кг", b.cloud.pull().apple.quantity)
        remote.afterPut = { remote.beforeList = { throw IOException("verification unavailable") } }
        assertTrue(runCatching { a.cloud.sync() }.exceptionOrNull() is IOException)
        assertEquals(1, a.disk.read().history!!.pending)
        assertEquals(2, remote.writes.size)
        remote.beforeList = {}
        remote.afterPut = {}
        assertEquals("5 кг", converge(a, b, 2).apple.quantity)
    }

    @Test fun unobservedThirdEditSurvivesAnOfflineConflictChoice() = runBlocking<Unit> {
        val a = Device("a")
        val b = Device("b")
        val c = Device("c")
        a.join()
        b.join()
        c.join()
        val key = a.edit { it.copy(quantity = "3 кг") }.entity
        b.edit { it.copy(quantity = "4 кг") }
        c.edit { it.copy(quantity = "5 кг") }
        val field = ShoppingField.QUANTITY
        b.cloud.sync()
        val original = a.cloud.sync().history!!.replica().projection.getValue(key)
        val first = original.conflicts.getValue(field)
        assertEquals(setOf("3 кг", "4 кг"), first.map { it.value }.toSet())
        remote.offline = true
        val choice = first.single { it.value == "4 кг" }.eventId
        assertTrue(runCatching { a.cloud.choose(key, original.heads, field, choice) }.exceptionOrNull() is IOException)
        assertEquals("4 кг", a.disk.read().apple.quantity)
        assertEquals(1, a.disk.read().history!!.pending)
        remote.offline = false
        c.cloud.sync()
        val state = a.cloud.pull()
        val updated = state.history!!.replica().projection.getValue(key)
        val second = updated.conflicts.getValue(field)
        assertEquals(setOf("4 кг", "5 кг"), second.map { it.value }.toSet())
        assertTrue(runCatching { a.cloud.choose(key, original.heads, field, choice) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(state, a.disk.read())
        a.cloud.choose(key, updated.heads, field, second.single { it.value == "5 кг" }.eventId)
        val result = converge(a, b, 5)
        assertEquals(result, c.cloud.pull())
        assertEquals("5 кг", result.apple.quantity)
        assertTrue(result.history!!.replica().projection.getValue(key).conflicts.isEmpty())
    }

    @Test fun deletionAndConcurrentEditRequireExplicitRestoreWithoutCloningTheItem() = runBlocking<Unit> {
        val a = Device("a")
        val b = Device("b")
        a.join()
        b.join()
        val before = b.edit { it.copy(quantity = "10 кг") }
        val key = before.entity
        a.disk.mutate { state ->
            val list = state.lists.single()
            state.copy(lists = listOf(list.copy(items = list.items.drop(1))))
        }
        a.cloud.sync()
        val hidden = b.cloud.sync()
        assertEquals(listOf("Овсянка"), hidden.lists.single().items.map { it.title })
        val conflict = hidden.history!!.replica().projection.getValue(key)
        assertTrue(conflict.hidden)
        assertEquals(1, conflict.deleteVsEdit.size)
        b.cloud.choose(key, conflict.heads, ShoppingField.DELETED, null, delete = false)
        val result = converge(a, b, 3)
        assertEquals(before.apple.id, result.apple.id)
        assertEquals("10 кг", result.apple.quantity)
        assertTrue(result.history!!.replica().projection.getValue(key).deleteVsEdit.isEmpty())
    }
}

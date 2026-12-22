package dev.mishakov.pockethub.shopping

import dev.mishakov.pockethub.notifications.DeliveryJournal
import dev.mishakov.pockethub.notifications.DeliverySource
import dev.mishakov.pockethub.notifications.DeliveryStep
import dev.mishakov.pockethub.notifications.DeliveryStage
import dev.mishakov.pockethub.notifications.DeliveryStop
import dev.mishakov.pockethub.notifications.DeliveryTrace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import dev.mishakov.pockethub.sync.transport.ShoppingCreateOnlyUnverified
import dev.mishakov.pockethub.sync.transport.ShoppingCreateOnlyFailure
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShoppingCloudTest {
    private val space = "00000000-0000-4000-8000-000000000064"
    private class Remote : ShoppingRemote {
        val docs = linkedMapOf<String, String>()
        var exists = false
        var unsafe = false
        var failAfterUpload = false
        var offline = false
        var uploads = 0
        var probes = 0
        var afterUpload: () -> Unit = {}
        override suspend fun list(): List<String>? {
            check(!offline)
            return if (exists) docs.keys.toList() else null
        }
        override suspend fun read(name: String) = docs.getValue(name)
        override suspend fun prove(create: Boolean) {
            probes++
            if (unsafe) throw ShoppingCreateOnlyUnverified(ShoppingCreateOnlyFailure.CONFLICT_ACCEPTED)
            if (!exists && !create) error("Missing folder")
            exists = true
        }
        override suspend fun upload(name: String, body: String) {
            uploads++
            check(docs.putIfAbsent(name, body) in listOf(null, body))
            afterUpload()
            if (failAfterUpload) error("Interrupted after PUT")
        }
    }
    private fun local(): ShoppingLocal {
        val context = RuntimeEnvironment.getApplication()
        File(context.noBackupFilesDir, "shopping-local-v1.json").delete()
        return ShoppingLocal(context)
    }

    @Test fun diagnosticsDoNotAcknowledgePendingListEditsOrConfuseFailedReadsWithSuccess() = runBlocking<Unit> {
        val disk = local()
        disk.mutate { it.copy(lists = listOf(ShoppingLocalList(title = "PRIVATE_ITEM"))) }
        val remote = Remote()
        val app = RuntimeEnvironment.getApplication()
        val endpoint = ShoppingEndpoint(space, "a".repeat(64), remote)
        val ui = ShoppingCloud(disk, diagnostics = app) { endpoint }
        ui.enable(ui.preview())
        disk.mutate { it.copy(lists = it.lists.map { list -> list.copy(title = "NEW_TITLE") }) }
        val before = disk.read()
        val pull = ShoppingCloud(disk, diagnostics = app, origin = DeliverySource.LIST_PULL) { endpoint }
        remote.offline = true
        assertTrue(runCatching { pull.pull() }.isFailure)
        val failure = DeliveryJournal.read(app)
        assertEquals(DeliveryStage.DOWNLOAD, failure.entries.first().stage)
        val failedTrace = failure.entries.filter { it.source == DeliverySource.LIST_PULL }
        assertEquals(1, failedTrace.map { it.trace }.distinct().size)
        assertEquals(DeliveryStep.EXCHANGE, failedTrace.last().step)
        assertEquals(DeliveryStep.ERROR, failedTrace.first().step)
        assertEquals("нет записи", failure.last(DeliveryStep.OK, DeliverySource.LIST_PULL))
        assertNotEquals("нет записи", failure.last(DeliveryStep.OK, DeliverySource.LIST_UI))
        remote.offline = false
        assertEquals(1, pull.pull().history!!.pending)
        assertEquals(before.history!!.confirmed, disk.read().history!!.confirmed)
        val after = DeliveryJournal.read(app)
        assertNotEquals("нет записи", after.last(DeliveryStep.OK, DeliverySource.LIST_PULL))
        assertEquals("нет записи", after.last(DeliveryStep.OK, DeliverySource.LIST_SYNC))
        assertFalse(after.entries.any { it.describe().contains("NEW_TITLE") || it.encode().contains(space) })
    }

    @Test fun pullAndSyncHaveDistinctTracesAndOnlyCountNewlyInstalledRecords() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        val remote = Remote()
        val ep = ShoppingEndpoint(space, "a".repeat(64), remote)
        // Two synthetic peers author one independent list each.
        suspend fun authored(title: String): Map<String, String> {
            val peer = local()
            peer.mutate { it.copy(lists = listOf(ShoppingLocalList(title = title))) }
            val cloud = ShoppingCloud(peer) { ep }
            cloud.enable(cloud.preview())
            return remote.docs.toMap().also { remote.docs.clear() }
        }
        val incoming = authored("private remote A")
        val duringUpload = authored("private remote B")
        val disk = local()
        disk.mutate { it.copy(lists = listOf(ShoppingLocalList(title = "private local"))) }
        val ui = ShoppingCloud(disk, diagnostics = app) { ep }
        remote.failAfterUpload = true
        assertTrue(runCatching { ui.enable(ui.preview()) }.isFailure)
        assertEquals(1, disk.read().history!!.pending)
        remote.failAfterUpload = false
        remote.docs.putAll(incoming)
        DeliveryJournal.clear(app)

        suspend fun execute(source: DeliverySource) {
            val runner = ShoppingJobRunner(app, source, this@runBlocking)
            val cloud = ShoppingCloud(disk, diagnostics = app, origin = source) { ep }
            val done = CompletableDeferred<Exception?>()
            runner.start({
                if (source == DeliverySource.LIST_PULL) cloud.pull() else cloud.sync()
            }) { done.complete(it) }
            assertNull(done.await())
        }
        execute(DeliverySource.LIST_PULL)
        assertEquals(0, disk.read().history!!.pending)
        disk.mutate { it.copy(lists = it.lists + ShoppingLocalList(title = "private pending")) }
        remote.afterUpload = { remote.docs.putAll(duringUpload) }
        execute(DeliverySource.LIST_SYNC)
        val rows = DeliveryJournal.read(app).entries.reversed()
        assertEquals(2, rows.map { it.trace }.distinct().size)
        for (source in listOf(DeliverySource.LIST_PULL, DeliverySource.LIST_SYNC)) {
            val events = rows.filter { it.source == source }
            assertNotNull(events.first().trace)
            assertEquals(1, events.map { it.trace }.distinct().size)
            assertEquals(DeliveryStep.START, events.first().step)
            assertTrue(events.any { it.step == DeliveryStep.EXCHANGE })
            assertEquals(1, events.single { it.step == DeliveryStep.APPLIED }.count)
            assertEquals(DeliveryStep.OK, events.last().step)
            assertTrue(events.none { "private" in it.describe() || space in it.encode() })
        }
        assertEquals(4, disk.read().lists.size)
        assertEquals(0, disk.read().history!!.pending)
    }

    @Test fun stoppingOneJobAndReplacingTheOtherCannotFinishALaterRun() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        DeliveryJournal.clear(app)
        val pull = ShoppingJobRunner(app, DeliverySource.LIST_PULL, this)
        val sync = ShoppingJobRunner(app, DeliverySource.LIST_SYNC, this)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        pull.start({
            val pass = requireNotNull(kotlin.coroutines.coroutineContext[ShoppingPass])
            assertEquals(pass.trace, DeliveryTrace.current())
            pass.event(DeliveryStep.STAGE, DeliveryStage.DOWNLOAD)
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            pass.event(DeliveryStep.APPLIED, count = 99)
            null
        }) { fail("stopped worker finished") }
        entered.await()
        sync.start({ error("must not start") }) { fail("replaced worker finished") }
        assertTrue(pull.cancel(DeliveryStop.QUOTA))
        val done = CompletableDeferred<Exception?>()
        sync.start({ throw java.io.IOException("private remote URL") }) { done.complete(it) }
        release.complete(Unit)
        assertTrue(done.await() is java.io.IOException)
        yield()
        val rows = DeliveryJournal.read(app).entries.reversed()
        val groups = rows.groupBy { it.trace }.values.toList()
        assertEquals(3, groups.size)
        assertEquals(listOf(DeliveryStep.START, DeliveryStep.STAGE, DeliveryStep.STOP, DeliveryStep.CANCEL),
            groups[0].map { it.step })
        assertTrue(groups[0].takeLast(2).all { it.stop == DeliveryStop.QUOTA && it.stage == DeliveryStage.DOWNLOAD })
        assertEquals(listOf(DeliveryStep.START, DeliveryStep.CANCEL), groups[1].map { it.step })
        assertEquals(listOf(DeliveryStep.START, DeliveryStep.NETWORK), groups[2].map { it.step })
        assertTrue(rows.filter { it.source == DeliverySource.LIST_SYNC }.all { it.stop == null })
        assertTrue(rows.none { "private" in it.describe() })
    }

    @Test fun enrollmentNeverWritesBeforeConsentOrWithUnsafeProvider() = runBlocking {
        val disk = local()
        val list = ShoppingLocalList(title = "Test list", items = listOf(ShoppingLocalItem(title = "Water", quantity = "2 l")))
        disk.mutate { it.copy(lists = listOf(list)) }
        val remote = Remote()
        val cloud = ShoppingCloud(disk) { ShoppingEndpoint(space, "a".repeat(64), remote) }
        val preview = cloud.preview()
        assertEquals(0, remote.uploads)
        assertNull(disk.read().history)
        remote.unsafe = true
        assertTrue(runCatching { cloud.enable(preview) }.exceptionOrNull() is ShoppingCreateOnlyUnverified)
        assertEquals(0, remote.uploads)
        assertEquals(list, disk.read().lists.single())
    }

    @Test fun lostAckRetriesWithoutDuplicatesAndNeverSendsOldQueueToChangedAccount() = runBlocking {
        val disk = local()
        val item = ShoppingLocalItem(title = "Water", quantity = "2 l")
        val list = ShoppingLocalList(title = "Test list", items = listOf(item))
        disk.mutate { it.copy(lists = listOf(list)) }
        val remote = Remote()
        var account = "a".repeat(64)
        val cloud = ShoppingCloud(disk) { ShoppingEndpoint(space, account, remote) }
        val preview = cloud.preview()
        remote.failAfterUpload = true
        assertTrue(runCatching { cloud.enable(preview) }.isFailure)
        assertEquals(1, remote.docs.size)
        assertTrue(disk.read().history!!.active)
        assertEquals(2, disk.read().history!!.pending)
        account = "b".repeat(64)
        assertTrue(runCatching { cloud.sync() }.exceptionOrNull() is ShoppingAccountChanged)
        assertEquals(1, remote.uploads)
        account = "a".repeat(64)
        remote.failAfterUpload = false
        cloud.sync()
        val synced = cloud.sync()
        assertEquals(0, synced.history!!.pending)
        assertEquals(2, remote.docs.size)
        assertEquals(2, remote.uploads)
        assertEquals("2 l", synced.lists.single().items.single().quantity)
        val missing = remote.docs.keys.first()
        remote.docs.remove(missing)
        assertTrue(runCatching { cloud.sync() }.isFailure)
        assertEquals(synced, disk.read())
    }

    @Test fun invalidatedLeaseDoesNotSendTheNextEventOrDropPendingChanges() = runBlocking<Unit> {
        val disk = local()
        val list = ShoppingLocalList(title = "Test list")
        disk.mutate { it.copy(lists = listOf(list)) }
        val remote = Remote()
        var current = true
        val cloud = ShoppingCloud(disk) { ShoppingEndpoint(space, "a".repeat(64), remote) { current } }
        cloud.enable(cloud.preview())
        disk.mutate { state ->
            state.copy(lists = state.lists.map { row ->
                row.copy(items = listOf(ShoppingLocalItem(title = "Keys"), ShoppingLocalItem(title = "Gloves")))
            })
        }
        val oldUploads = remote.uploads
        remote.afterUpload = { current = false }
        assertTrue(runCatching { cloud.sync() }.exceptionOrNull() is ShoppingAccountChanged)
        assertEquals(oldUploads + 1, remote.uploads)
        assertEquals(2, disk.read().history!!.pending)
        assertEquals(2, disk.read().lists.single().items.size)
    }

    @Test fun pullDoesNotProbeOrUploadPendingEditsAndRejectsAChangedBinding() = runBlocking<Unit> {
        val disk = local()
        disk.mutate { it.copy(lists = listOf(ShoppingLocalList(title = "Personal list"))) }
        val remote = Remote()
        var epoch = "a".repeat(64)
        val cloud = ShoppingCloud(disk) { ShoppingEndpoint(space, epoch, remote) }
        cloud.enable(cloud.preview())
        disk.mutate { old ->
            old.copy(lists = old.lists.map { it.copy(items = listOf(ShoppingLocalItem(title = "Local draft"))) })
        }
        val uploads = remote.uploads
        val probes = remote.probes
        val pulled = cloud.pull()
        assertEquals(uploads, remote.uploads)
        assertEquals(probes, remote.probes)
        assertEquals(1, pulled.history!!.pending)
        assertEquals("Local draft", pulled.lists.single().items.single().title)

        epoch = "b".repeat(64)
        assertTrue(runCatching { cloud.pull() }.exceptionOrNull() is ShoppingAccountChanged)
        assertEquals(pulled, disk.read())
        cloud.disable()
        assertFalse(cloud.pull().history!!.active)
        assertEquals(uploads, remote.uploads)
    }

    @Test fun realAndroidOutboxProducesPortableOrderedOperations() = runBlocking<Unit> {
        val disk = local()
        val tea = ShoppingLocalItem(title = "Synthetic tea", quantity = "2,5 кг")
        val rice = ShoppingLocalItem(title = "Synthetic rice")
        val list = ShoppingLocalList(title = "Android smoke", items = listOf(tea, rice))
        disk.mutate { it.copy(lists = listOf(list), selectedListId = list.id) }
        val remote = Remote()
        val cloud = ShoppingCloud(disk) { ShoppingEndpoint(space, "a".repeat(64), remote) }
        cloud.enable(cloud.preview())
        disk.mutate(ShoppingEntity(list.id, tea.id)) { old ->
            val rows = old.lists.single().items.associateBy { it.id }
            old.copy(lists = listOf(old.lists.single().copy(items = listOf(rows.getValue(rice.id),
                rows.getValue(tea.id).copy(quantity = "2,75 кг")))))
        }
        val state = cloud.sync()
        assertEquals(4, remote.docs.size)
        assertEquals(listOf(rice.id, tea.id), state.lists.single().items.map { it.id })
        assertEquals("2,75 кг", state.lists.single().items.last().quantity)
        val out = System.getenv("GITHUB_WORKSPACE")?.let { File(it, "build/shopping-interop/android.jsonl") }
        if (out != null) {
            out.parentFile.mkdirs()
            out.writeText(remote.docs.values.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        }
    }

    @Test fun explicitChoiceIsLocalEvenWhenTheNetworkFailsAndLaterRetries() = runBlocking<Unit> {
        val disk = local()
        val item = ShoppingLocalItem(title = "Original")
        val list = ShoppingLocalList(title = "Synthetic list", items = listOf(item))
        disk.mutate { it.copy(lists = listOf(list)) }
        val remote = Remote()
        val cloud = ShoppingCloud(disk) { ShoppingEndpoint(space, "a".repeat(64), remote) }
        val enrolled = cloud.enable(cloud.preview())
        val entity = ShoppingEntity(list.id, item.id)
        val itemRoot = enrolled.history!!.replica().projection.getValue(entity).heads
        disk.mutate { local -> local.copy(lists = listOf(local.lists.single().copy(
            items = listOf(local.lists.single().items.single().copy(title = "Phone"))))) }
        val windows = ShoppingOperation(space, "00000000-0000-4000-8000-000000000099",
            entity, itemRoot, ShoppingPatch(title = "Windows"))
        remote.docs[windows.filename] = windows.json()
        val conflict = cloud.sync().history!!.replica().projection.getValue(entity)
        assertEquals(setOf("Phone", "Windows"), conflict.conflicts.getValue(ShoppingField.TITLE).map { it.value }.toSet())
        remote.offline = true
        assertTrue(runCatching { cloud.choose(entity, conflict.heads, ShoppingField.TITLE, windows.id) }.isFailure)
        val chosen = disk.read()
        assertEquals("Windows", chosen.lists.single().items.single().title)
        assertEquals(1, chosen.history!!.pending)
        assertTrue(chosen.history.replica().projection.getValue(entity).conflicts.isEmpty())
        remote.offline = false
        assertEquals(0, cloud.sync().history!!.pending)
    }

    @Test fun actualWindowsOutboxImportsThenReturnsExplicitAndroidEditWithoutDuplication() = runBlocking<Unit> {
        val windows = requireNotNull(javaClass.getResourceAsStream("/shopping-windows-outbox.jsonl"))
            .bufferedReader(Charsets.UTF_8).use { it.readLines() }
        assertEquals(5, windows.size)
        val server = Remote().apply { exists = true }
        val scope = JSONObject(windows.first()).getString("spaceId")
        windows.forEach { line ->
            val event = JSONObject(line)
            val file = "phs2-${event.getString("eventId")}.json"
            assertNull(server.docs.put(file, line))
        }
        val seed = server.docs.toMap()
        val disk = local()
        disk.mutate { it.copy(lists = listOf(ShoppingLocalList(
            title = "Synthetic Android copy", items = listOf(ShoppingLocalItem(title = "Android honey"))))) }
        val cloud = ShoppingCloud(disk) { ShoppingEndpoint(scope, "a".repeat(64), server) }
        val enrolled = cloud.enable(cloud.preview())
        assertEquals(2, enrolled.lists.size)
        val target = enrolled.lists.single { it.title == "Синтетический список" }
        assertEquals(listOf("Яблоки", "Овсянка"), target.items.map { it.title })
        assertEquals("2,5 кг", target.items.first().quantity)
        val apple = target.items.first().id
        disk.mutate { current ->
            current.copy(lists = current.lists.map { list ->
                if (list.id != target.id) list else list.copy(items = list.items.map {
                    if (it.id == apple) it.copy(quantity = "3 кг") else it
                })
            })
        }
        val sent = cloud.sync()
        val uploads = server.uploads
        assertEquals(8, server.docs.size)
        assertEquals(3, uploads)
        seed.forEach { (path, line) -> assertEquals(line, server.docs[path]) }
        val reopened = ShoppingLocal(RuntimeEnvironment.getApplication()).read()
        assertEquals(sent, reopened)
        assertEquals(sent, cloud.sync())
        assertEquals(uploads, server.uploads)
        assertEquals("3 кг", sent.lists.single { it.id == target.id }.items.first().quantity)
        System.getenv("GITHUB_WORKSPACE")?.let { root ->
            val artifact = File(root, "build/shopping-interop/windows-roundtrip.jsonl")
            artifact.parentFile.mkdirs()
            artifact.writeText(server.docs.values.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        }
    }

    @Test fun exactWindowsFixtureConvergesWithReverseInventoryAndExplicitDeletion() {
        val text = javaClass.getResourceAsStream("/shopping-v2-golden.json")!!.bufferedReader().use { it.readText() }
        val fixture = JSONObject(text)
        val events = fixture.getJSONArray("events").let { arr ->
            (0 until arr.length()).associate { i ->
                val json = arr.getJSONObject(i)
                val id = json.getString("eventId")
                id to readShoppingOperation("phs2-$id.json", json.toString(), space)
            }
        }
        val cases = fixture.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val selected = case.getJSONArray("events").let { arr -> (0 until arr.length()).map { events.getValue(arr.getString(it)) } }
            val graph = ShoppingReplica(space, selected.reversed())
            assertEquals(ShoppingReplica(space, selected).ordered, graph.ordered)
            val lists = case.getJSONArray("lists")
            assertEquals((0 until lists.length()).map { lists.getString(it) }, graph.listOrder)
            val items = case.getJSONObject("items")
            graph.listOrder.forEach { list ->
                val expected = items.getJSONArray(list)
                assertEquals((0 until expected.length()).map { expected.getString(it) }, graph.itemOrder[list].orEmpty())
            }
            val expected = case.getJSONArray("conflicts").let { arr -> (0 until arr.length()).map { k ->
                val c = arr.getJSONObject(k)
                Triple(c.getString("listId"), if (c.isNull("itemId")) null else c.getString("itemId"), c.getString("field"))
            }.toSet() }
            val actual = graph.projection.values.flatMap { projection ->
                val fields = projection.conflicts.keys.map { it.name.lowercase(Locale.ROOT) } +
                    if (projection.deleteVsEdit.isNotEmpty()) listOf("delete/edit") else emptyList()
                fields.map { Triple(projection.entity.listId, projection.entity.itemId, it) }
            }.toSet()
            assertEquals(case.getString("name"), expected, actual)
        }
    }
}

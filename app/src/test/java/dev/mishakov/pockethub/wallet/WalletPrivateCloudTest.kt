package dev.mishakov.pockethub.wallet

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.robolectric.RuntimeEnvironment
import dev.mishakov.pockethub.modules.PocketHubModule
import android.app.job.JobScheduler
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WalletPrivateCloudTest {
    @get:Rule val work = TemporaryFolder()
    private val scope = UUID.randomUUID()
    private val card = UUID.randomUUID()
    private val value = WalletReplica("Synthetic A", CardFormat.QR, "SYNTHETIC-ALPHA",
        true, 1, Instant.parse("2026-01-01T00:00:00.123456789Z"))

    private class Local(var state: WalletJournal = WalletJournal()) : WalletJournalPort {
        override fun snapshot() = state
        override fun commit(expected: WalletJournal, next: WalletJournal): Boolean {
            if (state != expected) return false
            state = next
            return true
        }
        fun change(id: UUID, value: WalletReplica?) {
            state = state.edit(id, value, state.history.tips[id].orEmpty().map { it.id })
        }
    }

    private inner class Memory : WalletPrivateSpace {
        override var pin = WalletPin(scope, "a".repeat(64))
        var current = true
        var online = true
        var failAfterEvent = false
        var failBeforeEvent = false
        var writes = 0
        var beforeKey: suspend () -> Unit = {}
        var afterEvent: () -> Unit = {}
        var listHook: (WalletArea, List<String>) -> List<String> = { _, items -> items }
        val files = mutableMapOf<WalletArea, MutableMap<String, String>>()
        val keys get() = files.getValue(WalletArea.KEYS)
        val events get() = files.getValue(WalletArea.EVENTS)
        override suspend fun checkIdentity() {
            check(current)
            if (!online) throw IOException()
        }
        override suspend fun names(area: WalletArea) = files[area]?.keys?.toList()?.let { listHook(area, it) }
        override suspend fun verifyCreateOnly(area: WalletArea) = checkIdentity()
        override suspend fun createFolder(area: WalletArea) {
            writes++
            files.getOrPut(area) { linkedMapOf() }
        }
        override suspend fun read(area: WalletArea, name: String) = files.getValue(area).getValue(name)
        override suspend fun createOnly(area: WalletArea, name: String, body: String) {
            require(area.accepts(name))
            if (area == WalletArea.KEYS) beforeKey()
            if (area == WalletArea.EVENTS && failBeforeEvent) throw IOException()
            check(files.getValue(area).putIfAbsent(name, body) == null)
            writes++
            if (area == WalletArea.EVENTS) {
                afterEvent()
                if (failAfterEvent) throw IOException()
            }
        }
    }

    private suspend fun attach(local: Local, remote: Memory): WalletCloud =
        WalletCloud(local, remote).also { it.enable(it.preview()) }

    private suspend fun rejected(action: suspend () -> Unit) {
        val stopped = try { action(); false } catch (_: Exception) { true }
        assertTrue("Invalid or incomplete state must stop", stopped)
    }

    private fun key() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun walletDiskKeepsExistingFormatsIsAtomicAndReplaysAcrossProcessRestarts() = runBlocking<Unit> {
        val folder = work.newFolder()
        val secret = key()
        var hints = 0
        fun store() = WalletStore(File(folder, WalletStore.FILENAME), WalletLocalJournal(folder) { secret }) { hints++ }
        val source = store()
        val item = source.add(value.name, WalletCode(value.format, value.payload), favorite = true).single()
        val watchCounter = File(folder, "wallet-watch-revision")
        val bytes = File(folder, WalletStore.FILENAME).readBytes()
        val remote = Memory()
        fun app() = WalletController(store(), { WalletConnection("Synthetic", remote) })
        val first = app()
        rejected { first.preview(false) }
        val plan = first.preview(true)
        assertFalse(source.hasPrivateJournal())
        assertEquals(0, remote.writes)
        assertEquals(0, hints)
        first.enable(plan)
        assertArrayEquals(bytes, File(folder, WalletStore.FILENAME).readBytes())
        assertFalse(watchCounter.exists())
        remote.online = false
        source.edit(item, "Changed", false)
        source.add("Barcode", WalletCode(CardFormat.EAN8, "96385074"))
        rejected { app().sync() }
        assertEquals(2, app().status().pending)
        assertEquals(2, hints)
        remote.online = true
        remote.failAfterEvent = true
        rejected { app().sync() }
        remote.failAfterEvent = false
        val retry = app()
        retry.sync()
        assertEquals(3, remote.events.size)
        assertEquals(0, retry.status().pending)
        assertTrue(folder.listFiles()!!.filter { it.extension == "bin" }.all {
            !it.readBytes().decodeToString().contains(value.payload)
        })
        val target = work.newFolder()
        val otherKey = key()
        val receiver = WalletStore(File(target, WalletStore.FILENAME), WalletLocalJournal(target) { otherKey })
        val newDevice = WalletController(receiver, { WalletConnection("Synthetic", remote) })
        newDevice.enable(newDevice.preview(true))
        assertEquals(source.load().map { it.id }, receiver.load().map { it.id })
        assertEquals("96385074", receiver.load().first().code.payload)
        assertEquals("Changed", receiver.load().last().name)
        assertFalse(receiver.load().last().favorite)
        retry.disable()
        source.delete(source.load().last())
        val count = remote.writes
        retry.sync()
        assertEquals(count, remote.writes)
        assertEquals(2, receiver.load().size)
        retry.enable(retry.preview(true))
        newDevice.sync()
        assertEquals("Barcode", receiver.load().single().name)
        assertFalse(watchCounter.exists())
    }

    @Test fun aCrashOnEitherSideOfTheDocumentSwapRecoversByDigestNotAbsence() = runBlocking<Unit> {
        val root = work.newFolder()
        val material = key()
        val remote = Memory()
        val local = Local()
        local.change(card, value)
        val original = local.state
        attach(local, remote)
        fun journal() = WalletLocalJournal(root) { material }
        var digest = "before"
        rejected { journal().persist(digest, "after", original, local.state) { throw IOException() } }
        assertEquals(original, journal().current(digest))
        rejected {
            journal().persist(digest, "after", original, local.state) {
                digest = "after"
                throw IOException()
            }
        }
        assertEquals(local.state, journal().current(digest))
        rejected { journal().current("changed") }
        val file = File(root, "wallet-private-journal-1.bin")
        val data = file.readBytes()
        data[data.lastIndex] = (data.last().toInt() xor 1).toByte()
        file.writeBytes(data)
        rejected { journal().current(digest) }
        assertTrue(file.delete())
        rejected { journal().current("before") }
    }

    @Test fun lostKeystoreCannotGenerateReplacementOrHideLocalCards() = runBlocking<Unit> {
        val folder = work.newFolder()
        var material: SecretKey? = key()
        var createRequests = 0
        val journal = WalletLocalJournal(folder) { if (it) createRequests++; material }
        val store = WalletStore(File(folder, WalletStore.FILENAME), journal)
        val remote = Memory()
        store.add(value.name, WalletCode(value.format, value.payload))
        val controller = WalletController(store, { WalletConnection("Synthetic", remote) })
        controller.enable(controller.preview(true))
        val before = remote.writes
        material = null
        rejected { controller.sync() }
        assertEquals(value.payload, store.load().single().code.payload)
        store.add("Local only", WalletCode(CardFormat.EAN8, "96385074"))
        assertEquals(2, store.load().size)
        rejected { controller.sync() }
        assertEquals(before, remote.writes)
        assertEquals(1, createRequests)
    }

    @Test fun twoEditsKeepEachVisibleLocalChoiceUntilExplicitResolution() = runBlocking<Unit> {
        val remote = Memory()
        val a = Local()
        val b = Local()
        a.change(card, value)
        val first = attach(a, remote)
        val second = attach(b, remote)
        val fromA = value.copy(name = "Edited A")
        val fromB = value.copy(name = "Edited B")
        a.change(card, fromA)
        b.change(card, fromB)
        first.synchronize()
        second.synchronize()
        first.synchronize()
        assertEquals(fromA, a.state.visible[card])
        assertEquals(fromB, b.state.visible[card])
        val fresh = Local()
        attach(fresh, remote)
        assertTrue(fresh.state.visible.isEmpty())
        val clash = a.state.history.conflicts.getValue(card)
        a.state = a.state.resolve(card, clash.map { it.id }, clash.single { it.value == fromB }.id)
        first.synchronize()
        second.synchronize()
        assertEquals(fromB, a.state.visible[card])
        assertEquals(fromB, b.state.visible[card])
        assertTrue(b.state.history.conflicts.isEmpty())
    }

    @Test fun jobsRequireModuleAndSeparateConsentAndNeverCancelOtherModules() {
        val app = RuntimeEnvironment.getApplication()
        val scheduler = app.getSystemService(JobScheduler::class.java)
        val original = PocketHubModule.isEnabled(app, PocketHubModule.WALLET)
        try {
            WalletTransferJob.consent(app, false)
            PocketHubModule.setEnabled(app, PocketHubModule.WALLET, true)
            WalletTransferJob.changed(app)
            assertNull(scheduler.getPendingJob(WalletTransferJob.PENDING))
            WalletTransferJob.consent(app, true)
            WalletTransferJob.changed(app)
            val job = requireNotNull(scheduler.getPendingJob(WalletTransferJob.PENDING))
            assertNotNull(job.requiredNetwork)
            assertTrue(job.isPersisted)
            assertTrue(requireNotNull(scheduler.getPendingJob(WalletTransferJob.PERIODIC)).isPeriodic)
            assertNull(scheduler.getPendingJob(8410))
            PocketHubModule.setEnabled(app, PocketHubModule.WALLET, false)
            assertNull(scheduler.getPendingJob(WalletTransferJob.PERIODIC))
            assertNull(scheduler.getPendingJob(WalletTransferJob.PENDING))
        } finally {
            WalletTransferJob.consent(app, false)
            PocketHubModule.setEnabled(app, PocketHubModule.WALLET, original)
        }
    }

    @Test fun noConsentNoWriteAndStalePreviewCannotUpload() = runBlocking<Unit> {
        val disk = Local()
        disk.change(card, value)
        val cloud = Memory()
        val client = WalletCloud(disk, cloud)
        val preview = client.preview()
        assertTrue(preview.createsKey)
        assertEquals(1, preview.local)
        assertEquals(0, preview.incoming)
        rejected { client.synchronize() }
        disk.change(card, value.copy(name = "Changed"))
        rejected { client.enable(preview) }
        assertFalse(disk.state.active)
        assertEquals(0, cloud.writes)
        assertTrue(cloud.files.isEmpty())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun cipherCoversNamesMetadataAndIconAndBindsObjectSpaceAndKey() = runBlocking<Unit> {
        val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        bitmap.recycle()
        val png = bytes.toByteArray()
        val decoded = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(png, 0, png.size, decoded)
        assertEquals("image/png", decoded.outMimeType)
        assertEquals(128, decoded.outWidth)
        assertEquals(128, decoded.outHeight)
        val icon = walletBase64(png)
        val withIcon = value.copy(icon = icon)
        val item = WalletEvent(UUID.randomUUID(), card, emptyList(), withIcon)
        WalletKey.fresh(scope).use { key ->
            val body = key.seal(item)
            assertNotEquals(body, key.seal(item))
            assertEquals(item, key.open(item.filename, body))
            listOf(card.toString(), value.name, value.payload, value.updated.toString(), icon, "favorite", "QR-code")
                .forEach { assertFalse((item.filename + key.name + key.export() + body).contains(it)) }
            assertFalse(key.toString().contains(key.export()))
            assertFalse(item.toString().contains(value.payload))
            rejected { key.open("we1-" + UUID.randomUUID() + ".dat", body) }
            rejected { key.open(item.filename, body.dropLast(6) + "AAAAAA") }
            rejected { WalletKey.read(UUID.randomUUID(), key.name, key.export()) }
            WalletKey.fresh(scope).use { wrong ->
                rejected { WalletKey.read(scope, key.name, wrong.export()) }
                rejected { wrong.open(item.filename, body.replace(key.name, wrong.name)) }
            }
        }
        rejected { value.copy(icon = walletBase64("not-a-png".encodeToByteArray())) }
        rejected { value.copy(payload = "otpauth://synthetic") }
    }

    @Test fun twoProfilesMergeRecoverLiteralCodesAndEditsWithoutAnotherCredential() = runBlocking<Unit> {
        val alice = Local()
        val bob = Local()
        val remote = Memory()
        val second = UUID.randomUUID()
        val bar = value.copy(name = "Synthetic B", format = CardFormat.EAN8, payload = "96385074",
            favorite = false, position = 2)
        alice.change(card, value)
        bob.change(second, bar)
        val a = attach(alice, remote)
        val b = WalletCloud(bob, remote)
        val preview = b.preview()
        assertFalse(preview.createsKey)
        assertEquals(1, preview.incoming)
        b.enable(preview)
        val merged = a.synchronize()
        assertEquals(listOf(second, card), merged.history.live.keys.toList())
        assertEquals(bar, merged.history.live[second])
        val changed = value.copy(name = "Renamed", favorite = false, position = 3)
        bob.change(card, changed)
        b.synchronize()
        val result = a.synchronize()
        assertEquals(changed, result.history.live[card])
        assertEquals(card, result.history.live.keys.first())
        val count = remote.writes
        val fresh = Local()
        attach(fresh, remote).synchronize()
        assertEquals(result.history.live, fresh.state.history.live)
        assertEquals(1, remote.keys.size)
        assertEquals(count, remote.writes)
    }

    @Test fun offlineAndUncertainUploadReplayExactlyTheSameCiphertextAndId() = runBlocking<Unit> {
        val disk = Local()
        val remote = Memory()
        val client = attach(disk, remote)
        remote.online = false
        disk.change(card, value)
        rejected { client.synchronize() }
        assertEquals(1, disk.state.pending)
        remote.online = true
        remote.failBeforeEvent = true
        rejected { client.synchronize() }
        val staged = disk.state.staged.values.single()
        remote.failBeforeEvent = false
        remote.failAfterEvent = true
        rejected { WalletCloud(disk, remote).synchronize() }
        assertEquals(staged, remote.events.values.single())
        assertEquals(1, disk.state.pending)
        remote.failAfterEvent = false
        val writes = remote.writes
        assertEquals(0, WalletCloud(disk, remote).synchronize().pending)
        assertEquals(writes, remote.writes)
    }

    @Test fun missingOrSubstitutedKeyAndDisappearingHistoryNeverCauseRegeneration() = runBlocking<Unit> {
        val disk = Local()
        disk.change(card, value)
        val remote = Memory()
        val client = attach(disk, remote)
        val state = disk.state
        val writes = remote.writes
        val name = remote.keys.keys.single()
        val body = remote.keys.remove(name)!!
        rejected { client.synchronize() }
        rejected { WalletCloud(Local(), remote).preview() }
        remote.keys[name] = WalletKey.fresh(scope).use { it.export() }
        rejected { client.synchronize() }
        rejected { WalletCloud(Local(), remote).preview() }
        remote.keys[name] = body
        val event = remote.events.keys.single()
        val encrypted = remote.events.remove(event)!!
        rejected { client.synchronize() }
        remote.events[event] = encrypted.dropLast(1)
        rejected { client.synchronize() }
        remote.files.remove(WalletArea.EVENTS)
        rejected { client.synchronize() }
        assertEquals(writes, remote.writes)
        assertEquals(state, disk.state)
    }

    @Test fun identityChangeEvenWithClonedSpaceCannotSendOldQueue() = runBlocking<Unit> {
        val disk = Local()
        val remote = Memory()
        val client = attach(disk, remote)
        disk.change(card, value)
        val before = remote.writes
        remote.pin = WalletPin(scope, "b".repeat(64))
        rejected { client.synchronize() }
        rejected { WalletCloud(disk, remote).synchronize() }
        client.disable()
        rejected { WalletCloud(disk, remote).preview() }
        assertEquals(before, remote.writes)
        assertEquals(1, disk.state.pending)
        assertEquals(value, disk.state.history.live[card])
    }

    @Test fun mismatchedDuplicateAndChangingInventoriesCannotBecomeAnEmptyWallet() = runBlocking<Unit> {
        val disk = Local()
        disk.change(card, value)
        val remote = Memory()
        val client = attach(disk, remote)
        val before = disk.state
        remote.listHook = { _, rows -> rows + rows }
        rejected { client.synchronize() }
        remote.listHook = { _, rows -> rows + "we2-invalid" }
        rejected { client.synchronize() }
        var lists = 0
        remote.listHook = { area, rows -> if (area == WalletArea.EVENTS && ++lists == 2) emptyList() else rows }
        rejected { client.synchronize() }
        assertEquals(before, disk.state)
    }

    @Test fun concurrentEditAndDeletionKeepRecoverableCopyWithoutResurrectingId() = runBlocking<Unit> {
        val remote = Memory()
        val left = Local()
        left.change(card, value)
        val a = attach(left, remote)
        val right = Local()
        val b = attach(right, remote)
        val alternative = value.copy(name = "Retained copy")
        right.change(card, alternative)
        left.change(card, null)
        a.synchronize()
        val conflict = b.synchronize()
        assertFalse(conflict.history.live.containsKey(card))
        val group = conflict.history.conflicts.getValue(card)
        val keep = group.single { it.value != null }.id
        rejected { conflict.resolve(card, listOf(keep), keep) }
        right.state = conflict.resolve(card, group.map { it.id }, keep)
        b.synchronize()
        val final = a.synchronize()
        assertEquals(alternative, final.history.live.values.single())
        assertNotEquals(card, final.history.live.keys.single())
        assertNull(final.history.tips.getValue(card).single().value)
        assertTrue(final.history.conflicts.isEmpty())
        val empty = Local()
        attach(empty, remote)
        assertEquals(final.history.live, empty.state.history.live)
    }

    @Test fun corruptGraphsAndLiveChildrenOfTombstonesAreRefused() = runBlocking<Unit> {
        val first = WalletEvent(UUID.randomUUID(), card, emptyList(), value)
        val next = WalletEvent(UUID.randomUUID(), card, listOf(first.id), null)
        rejected { WalletHistory(listOf(next)) }
        rejected { WalletHistory(listOf(first, first.copy(value = value.copy(name = "Other")))) }
        rejected { WalletHistory(listOf(first, next.copy(card = UUID.randomUUID()))) }
        rejected { WalletHistory(listOf(first.copy(parents = listOf(next.id)), next.copy(value = value))) }
        rejected { WalletHistory(listOf(first, next, first.copy(id = UUID.randomUUID(), parents = listOf(next.id)))) }
        rejected { WalletEvent(UUID.randomUUID(), card, emptyList(), null) }
        rejected { WalletHistory(listOf(first, next.copy(parents = listOf(first.id, first.id)))) }
    }

    @Test fun aRacingDirectoryCreationWithAStalePreviewMustStopBeforeTheFirstKey() = runBlocking<Unit> {
        val remote = Memory()
        val disk = Local()
        val app = WalletCloud(disk, remote)
        val preview = app.preview()
        remote.createFolder(WalletArea.KEYS)
        remote.createFolder(WalletArea.EVENTS)
        rejected { app.enable(preview) }
        assertEquals(2, remote.writes)
        assertTrue(remote.keys.isEmpty() && remote.events.isEmpty())
        assertFalse(disk.state.active)
    }

    @Test fun twoSimultaneousFirstKeysNeverCompeteForAnOverwriteOrOrphanEvents() = runBlocking<Unit> {
        val remote = Memory()
        // Both previews must reach the empty-key race, not the (earlier) stale-folder guard.
        remote.createFolder(WalletArea.KEYS)
        remote.createFolder(WalletArea.EVENTS)
        val left = Local()
        val right = Local()
        val second = UUID.randomUUID()
        left.change(card, value)
        right.change(second, value.copy(name = "Other"))
        val a = WalletCloud(left, remote)
        val b = WalletCloud(right, remote)
        val pa = a.preview()
        val pb = b.preview()
        val arrived = CompletableDeferred<Unit>()
        var participants = 0
        remote.beforeKey = {
            if (++participants == 2) arrived.complete(Unit)
            arrived.await()
        }
        withTimeout(5_000) {
            val one = async { runCatching { a.enable(pa) } }
            val two = async { runCatching { b.enable(pb) } }
            val results = listOf(one.await(), two.await())
            assertTrue(results.any { it.isSuccess })
            assertTrue(results.all { it.isSuccess || it.exceptionOrNull() is IllegalArgumentException })
        }
        assertEquals(2, remote.keys.size)
        remote.beforeKey = {}
        // Stale previews must be re-confirmed if the other peer published data first.
        if (!left.state.active) a.enable(a.preview())
        if (!right.state.active) b.enable(b.preview())
        a.synchronize()
        b.synchronize()
        val fresh = Local()
        attach(fresh, remote)
        assertEquals(setOf(card, second), fresh.state.history.live.keys)
        assertEquals(2, remote.events.size)
        assertEquals(2, fresh.state.keys.size)
    }

    @Test fun disableDuringUploadStopsRemainingWritesAndDoesNotLoseNewerEdits() = runBlocking<Unit> {
        val remote = Memory()
        val local = Local()
        val client = attach(local, remote)
        local.change(card, value)
        local.change(card, value.copy(name = "Changed again"))
        remote.afterEvent = { client.disable() }
        rejected { client.synchronize() }
        assertEquals(1, remote.events.size)
        assertFalse(local.state.active)
        assertEquals(2, local.state.pending)
        remote.afterEvent = {}
        client.enable(client.preview())
        assertEquals(0, local.state.pending)
        assertEquals(2, remote.events.size)
    }
}

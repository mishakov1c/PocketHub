package dev.mishakov.pockethub.workout

import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.SyncSpaceIdentity
import dev.mishakov.pockethub.sync.transport.WorkoutDirectory
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.util.UUID
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkoutCloudTest {
    @get:Rule val folder = TemporaryFolder()
    private val space = "00000000-0000-4000-8000-000000000001"
    private val file get() = File(folder.root, "journal.json")
    private val store get() = WorkoutStore(file)
    private val fixture by lazy {
        val raw = requireNotNull(javaClass.getResourceAsStream("/tests/fixtures/workout-v1.json"))
            .bufferedReader().use { it.readText() }
        assertEquals("59403ab523ed4a452118ec67f40ee2b09393b4671261fd4618349d2a74632586", digest(raw))
        val data = JSONObject(raw).getJSONArray("events")
        List(data.length()) { i ->
            val obj = data.getJSONObject(i)
            WorkoutEvent.decode(space, workoutFileName(obj.getString("eventId")), obj.toString())
        }
    }

    private class Directory : WorkoutDirectory {
        var exists = false
        var lists = 0
        var writes = 0
        var afterPut: (suspend () -> Unit)? = null
        var afterList: (() -> Unit)? = null
        var beforePut: (() -> Unit)? = null
        val files = linkedMapOf<String, String>()
        fun add(event: WorkoutEvent) { exists = true; files[event.name] = event.json().toString() }
        override suspend fun listIfPresent() = if (exists) listNames() else null
        override suspend fun createFolder() { check(!exists); exists = true }
        override suspend fun listNames(): List<String> {
            check(exists)
            lists++
            val result = files.keys.reversed()
            afterList?.invoke()
            return result
        }
        override suspend fun read(name: String) = files.getValue(name)
        override suspend fun createIfAbsent(name: String, content: String) {
            check(exists && isWorkoutFile(name))
            beforePut?.invoke()
            writes++
            files.putIfAbsent(name, content)
            afterPut?.invoke()
        }
    }

    private val dir = Directory()
    private var marker = space
    private var valid = true
    private var sameAccount = true
    private var binding = WorkoutBinding(space, "a", "initial")
    private val parent = object : ImmutableObjectStore {
        override suspend fun listNames(): List<String> = error("No reminder inventory access")
        override suspend fun read(name: String): String {
            assertEquals(SyncSpaceIdentity.OBJECT_NAME, name)
            return SyncSpaceIdentity(marker).encode()
        }
        override suspend fun createIfAbsent(name: String, content: String): Unit = error("Parent is read-only")
    }
    private fun client(local: WorkoutStore = store) = WorkoutCloud(local) {
        WorkoutEndpoint(binding, "Test", parent, dir, sameAccount = { sameAccount }) { valid }
    }
    private fun draft(id: UUID = UUID.randomUUID()) = WorkoutDraft(id, LocalDate.of(2026, 2, 1),
        rows = listOf(WorkoutRow("Пример A", listOf("7"))))
    private fun events() = dir.files.map { WorkoutEvent.decode(space, it.key, it.value) }

    @Test fun sharedFixturePreservesUnknownAndRestAndValidatesAllHeads() = runBlocking {
        val (a, b, c, d) = fixture
        assertEquals(listOf(b, c), WorkoutGraph(listOf(c, a, b, a)).heads.getValue(a.key))
        assertEquals(listOf(d), WorkoutGraph(fixture.reversed()).heads.getValue(a.key))
        dir.add(a)
        val cloud = client()
        assertFalse(cloud.status().enabled)
        val preview = cloud.preview()
        assertFalse(file.exists())
        assertEquals(0, dir.writes)
        assertEquals(1, cloud.confirm(preview).received)
        val row = store.load().single()
        assertEquals(90, row.restSeconds)
        assertEquals(listOf(null, 1250), row.entries.single().sets.map { it.weightGrams })
        val edit = row.edit()
        store.save(edit.copy(rows = edit.rows.map { it.copy(name = "Новое имя") }))
        cloud.synchronize()
        val updated = events().single { it.id != a.id }
        val payload = JSONObject(requireNotNull(updated.payload))
        assertEquals(listOf(a.id), updated.parents)
        assertEquals(90, payload.getInt("restSeconds"))
        assertTrue(payload.getJSONObject("future").getBoolean("flag"))
        assertEquals("set", payload.getJSONArray("entries").getJSONObject(0)
            .getJSONArray("sets").getJSONObject(0).getString("extra"))
        assertFalse(payload.has(SYNC_STATE))
        assertFalse(payload.has("exercises"))
    }

    @Test fun firstUnionAcrossTwoStoresIsReadOnlyUntilConfirmedAndIdempotent() = runBlocking {
        val remote = WorkoutStore(File(folder.root, "other.json"))
        val first = remote.save(draft()).single()
        val other = client(remote)
        val preview = other.preview()
        assertFalse(dir.exists)
        assertFalse(other.status().enabled)
        assertTrue(runCatching { other.synchronize() }.isFailure)
        other.confirm(preview)
        val second = store.save(draft()).single()
        val mine = client()
        val sameDay = mine.preview()
        assertEquals(1, sameDay.local)
        assertEquals(1, sameDay.cloud)
        assertEquals(0, sameDay.conflicts)
        mine.confirm(sameDay)
        assertTrue(File(file.path + ".before-sync").isFile)
        other.synchronize()
        assertEquals(setOf(first.id, second.id), remote.load().map { it.id }.toSet())
        assertEquals(setOf(first.id, second.id), store.load().map { it.id }.toSet())
        assertEquals(2, store.load().map { it.entries.first().exerciseId }.distinct().size)
        assertEquals(0, mine.synchronize().sent)
        assertEquals(0, other.synchronize().sent)
        assertEquals(2, dir.writes)
        val saved = store.load().first()
        store.delete(saved)
        mine.synchronize()
        other.synchronize()
        assertEquals(1, remote.load().size)
        assertNotEquals(saved.id, remote.load().single().id)
        assertEquals(1, events().count { it.payload == null })
    }

    @Test fun removingSetsOnEachReplicaNeverResurrectsTheirOldOrder() = runBlocking {
        val otherStore = WorkoutStore(File(folder.root, "set-peer.json"))
        val initial = store.save(WorkoutDraft(rows = listOf(
            WorkoutRow("Fixture press", listOf("10", "11", "12", "13"), "4"),
            WorkoutRow("Fixture squat", listOf("20"))
        ))).single()
        val mine = client()
        mine.confirm(mine.preview())
        val other = client(otherStore)
        other.confirm(other.preview())
        suspend fun remove(local: WorkoutStore, position: Int) {
            val draft = local.load().single().edit()
            local.save(draft.copy(rows = listOf(draft.rows[0].removeSet(position), draft.rows[1])))
        }
        remove(store, 1)
        mine.synchronize()
        other.synchronize()
        assertEquals(listOf(10, 12, 13), otherStore.load().single().entries[0].sets.map(WorkoutSet::reps))
        remove(otherStore, 0)
        other.synchronize()
        mine.synchronize()
        repeat(2) {
            assertEquals(0, mine.synchronize().sent)
            assertEquals(0, other.synchronize().sent)
        }
        for (local in listOf(store, otherStore)) {
            val after = local.load().single()
            assertEquals(initial.id, after.id)
            assertEquals(listOf(12, 13), after.entries[0].sets.map(WorkoutSet::reps))
            assertEquals(initial.entries[1], after.entries[1])
        }
        assertEquals(3, events().size)
    }

    @Test fun windowsSetRemovalReplayAndAndroidReturnRetainOnlyChosenSets() = runBlocking {
        val raw = requireNotNull(javaClass.getResourceAsStream("/tests/fixtures/set-removal-appshelf-v1.jsonl"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertEquals("1100e1ced2fd4da25076cc6c4e8c2f1f826401d3739a7d94266228604abdeaf2", digest(raw))
        val lines = raw.trimEnd().lines()
        assertEquals(5, lines.size)
        fun add(body: String): WorkoutEvent {
            val name = workoutFileName(JSONObject(body).getString("eventId"))
            val event = WorkoutEvent.decode(space, name, body)
            dir.exists = true
            dir.files[name] = body
            return event
        }
        val initial = add(lines[0])
        val cloud = client()
        assertEquals(1, cloud.confirm(cloud.preview()).received)
        assertEquals(listOf(WorkoutSet(5, null), WorkoutSet(7, 1000), WorkoutSet(9, 2500)),
            store.load().single().entries.first().sets)
        val left = add(lines[1])
        val right = add(lines[2])
        assertEquals(setOf(left.id, right.id), cloud.synchronize().conflicts.single().variants.map { it.id }.toSet())
        val resolved = add(lines[3])
        assertEquals(setOf(left.id, right.id), resolved.parents.toSet())
        val final = add(lines[4])
        assertTrue(cloud.synchronize().conflicts.isEmpty())
        val saved = store.load().single()
        assertEquals(initial.key, saved.id.toString())
        assertEquals(90, saved.restSeconds)
        assertEquals(listOf(WorkoutSet(9, 2500)), saved.entries.first().sets)
        assertEquals(listOf(WorkoutSet(31, null)), saved.entries.last().sets)
        val edit = saved.edit()
        assertEquals(2, edit.rows.size)
        // The remaining row contains one set; selecting it for removal removes its draft exercise.
        store.save(edit.copy(rows = edit.rows.dropLast(1)))
        cloud.synchronize()
        val returned = events().last()
        assertEquals(listOf(final.id), returned.parents)
        val payload = JSONObject(requireNotNull(returned.payload))
        assertEquals(90, payload.getInt("restSeconds"))
        val entries = payload.getJSONArray("entries")
        assertEquals(1, entries.length())
        val kept = entries.getJSONObject(0).getJSONArray("sets").getJSONObject(0)
        assertEquals(9, kept.getInt("reps"))
        assertEquals(2500, kept.getInt("weightGrams"))
        assertEquals("preserved-last", kept.getString("syntheticMarker"))
        assertFalse(payload.toString().contains("removed-middle"))
        repeat(2) { assertEquals(WorkoutReport(0, 0, emptyList()), cloud.synchronize()) }
        assertEquals(1, dir.writes)
        val output = File(System.getenv("GITHUB_WORKSPACE") ?: ".", "build/workout-interop/set-removal-roundtrip.jsonl")
        requireNotNull(output.parentFile).mkdirs()
        output.writeText(dir.files.values.joinToString("\n", postfix = "\n"))
    }

    @Test fun firstSameUuidDifferentContentsConflictAndExplicitResolutionJoinsBoth() = runBlocking {
        val a = fixture.first()
        dir.add(a)
        val local = store.save(draft(UUID.fromString(a.key))).single()
        val mine = client()
        val preview = mine.preview()
        assertEquals(1, preview.conflicts)
        assertEquals(0, dir.writes)
        val conflict = mine.confirm(preview).conflicts.single()
        assertEquals(local, store.load().single())
        assertEquals(1, mine.status().conflicts)
        assertEquals(2, conflict.variants.size)
        assertEquals(1, conflict.local.size)
        val decision = WorkoutChoice(conflict, a.id)
        assertTrue(mine.synchronize(decision).conflicts.isEmpty())
        assertEquals(90, store.load().single().restSeconds)
        assertEquals(conflict.variants.map { it.id }, events().last().parents)
        assertEquals(3, dir.files.size)
        assertTrue(runCatching { mine.synchronize(decision) }.exceptionOrNull() is WorkoutChanged)
        assertEquals(3, dir.files.size)
    }

    @Test fun concurrentUpdateAndDeleteAreNotResolvedByWallClockAndStaleDraftIsRejected() = runBlocking {
        val (a, b, c, d) = fixture
        dir.add(a)
        val mine = client()
        mine.confirm(mine.preview())
        val stale = store.load().single()
        dir.add(b); dir.add(c)
        val conflict = mine.synchronize().conflicts.single()
        assertEquals(stale, store.load().single())
        dir.add(d)
        assertTrue(runCatching { mine.synchronize(WorkoutChoice(conflict, c.id)) }.exceptionOrNull() is WorkoutChanged)
        mine.synchronize()
        val actual = store.load().single()
        assertEquals(stale.updatedAtUtc, actual.updatedAtUtc)
        assertEquals(8, actual.entries.single().sets.single().reps)
        assertTrue(runCatching { store.save(stale.edit()) }.exceptionOrNull() is WorkoutChanged)
        assertTrue(runCatching { store.delete(stale) }.exceptionOrNull() is WorkoutChanged)
        assertEquals(0, dir.writes)
    }

    @Test fun failureBeforeAndAfterPersistenceReusesTheExactEventAfterReopen() = runBlocking {
        store.save(draft())
        val mine = client()
        dir.beforePut = { throw IOException() }
        assertTrue(runCatching { mine.confirm(mine.preview()) }.isFailure)
        assertEquals(1, mine.status().pending)
        val pending = JSONObject(store.snapshot()).getJSONObject(SYNC_STATE).getJSONObject("spaces")
            .getJSONObject(binding.scope).getJSONArray("pending").getJSONObject(0)
        dir.beforePut = null
        dir.afterPut = { throw CancellationException() }
        assertTrue(runCatching { client().synchronize() }.exceptionOrNull() is CancellationException)
        assertEquals(1, mine.status().pending)
        assertEquals(pending.getString("eventId"), events().single().id)
        dir.afterPut = null
        assertEquals(0, client().synchronize().sent)
        assertEquals(0, mine.status().pending)
        assertEquals(1, dir.writes)
    }

    @Test fun localEditDuringUploadAndStalePreviewsLeaveBothRecordsRecoverable() = runBlocking {
        store.save(draft())
        val mine = client()
        val preview = mine.preview()
        dir.add(fixture.first())
        assertTrue(runCatching { mine.confirm(preview) }.exceptionOrNull() is WorkoutChanged)
        assertFalse(mine.status().enabled)
        val second = mine.preview()
        dir.afterPut = { store.save(draft()) }
        assertTrue(runCatching { mine.confirm(second) }.exceptionOrNull() is WorkoutChanged)
        assertEquals(3, store.load().size)
        dir.afterPut = null
        mine.synchronize()
        assertEquals(3, dir.files.size)
        assertEquals(0, mine.status().pending)
    }

    @Test fun disconnectAndRebindNeverReuseConsentOrIssueImplicitTombstones() = runBlocking {
        dir.add(fixture.first())
        val mine = client()
        mine.confirm(mine.preview())
        mine.disable()
        store.delete(store.load().single())
        assertTrue(runCatching { mine.synchronize() }.isFailure)
        mine.confirm(mine.preview())
        assertEquals(1, store.load().size)
        assertEquals(0, dir.writes)
        binding = binding.copy(generation = "reconnected")
        assertFalse(mine.status().enabled)
        assertTrue(runCatching { mine.synchronize() }.isFailure)
        binding = binding.copy(profile = "new-provider")
        assertFalse(mine.status().enabled)
        val preview = mine.preview()
        marker = UUID.randomUUID().toString()
        assertTrue(runCatching { mine.confirm(preview) }.exceptionOrNull() is WorkoutDisconnected)
        assertEquals(1, store.load().size)
        assertEquals(0, dir.writes)
    }

    @Test fun copiedMarkerInAnotherAccountDoesNotInheritConsentOrPendingDeletion() = runBlocking {
        dir.add(fixture.first())
        val mine = client()
        mine.confirm(mine.preview())
        store.delete(store.load().single())
        assertEquals(1, mine.status().pending)
        val oldScope = binding.scope
        // Same provider, username, path and copied cloud space ID. Disconnect recreated the device identity.
        binding = binding.copy(generation = "fresh-local-device")
        assertNotEquals(oldScope, binding.scope)
        assertFalse(mine.status().enabled)
        assertTrue(runCatching { mine.synchronize() }.isFailure)
        mine.confirm(mine.preview())
        assertTrue(mine.status().enabled)
        assertEquals(0, mine.status().pending)
        assertEquals(0, dir.writes)
        assertEquals(1, store.load().size)
        val previous = JSONObject(store.snapshot()).getJSONObject(SYNC_STATE).getJSONObject("spaces")
            .getJSONObject(oldScope).getJSONArray("pending")
        assertEquals(1, previous.length())
        assertTrue(previous.getJSONObject(0).isNull("workout"))
    }

    @Test fun credentialRecoveryOrKeystoreLossCannotReplayConsentWithTheSameClockAndSpace() = runBlocking {
        val firstKey = SecretKeySpec(ByteArray(32) { 1 }, "HmacSHA256")
        val freshKey = SecretKeySpec(ByteArray(32) { 2 }, "HmacSHA256")
        val device = "unchanged-test-device"
        val first = localConsentTag(firstKey, device, "fictional-profile-A")
        val changed = localConsentTag(firstKey, device, "fictional-profile-B")
        val reset = localConsentTag(freshKey, device, "fictional-profile-A")
        assertNotEquals(first, changed)
        assertNotEquals(first, reset)
        assertNotEquals(first, localConsentTag(firstKey, "another-device", "fictional-profile-A"))
        binding = binding.copy(generation = first)
        val mine = client()
        dir.add(fixture.first())
        mine.confirm(mine.preview())
        store.delete(store.load().single())
        assertEquals(1, mine.status().pending)
        val oldScope = binding.scope
        val before = store.snapshot()
        assertFalse(before.contains("fictional-profile-A"))
        val reads = dir.lists
        for (replacement in listOf(reset, changed)) {
            binding = binding.copy(generation = replacement)
            assertFalse(mine.status().enabled)
            assertTrue(runCatching { mine.synchronize() }.exceptionOrNull() is WorkoutDisconnected)
            assertEquals(reads, dir.lists)
            assertEquals(before, store.snapshot())
        }
        mine.confirm(mine.preview())
        assertEquals(0, mine.status().pending)
        assertEquals(0, dir.writes)
        val oldPending = JSONObject(store.snapshot()).getJSONObject(SYNC_STATE).getJSONObject("spaces")
            .getJSONObject(oldScope).getJSONArray("pending")
        assertEquals(1, oldPending.length())
        assertTrue(oldPending.getJSONObject(0).isNull("workout"))
    }

    @Test fun noLocalRecordDoesNotSelectAnArbitraryRemoteConflict() = runBlocking {
        val (a, b) = fixture
        val secondEdit = WorkoutEvent.create(space, a.key, listOf(a.id), JSONObject(requireNotNull(a.payload)))
        dir.add(a); dir.add(b); dir.add(secondEdit)
        val mine = client()
        val conflict = mine.confirm(mine.preview()).conflicts.single()
        assertTrue(store.load().isEmpty())
        assertEquals(0, dir.writes)
        mine.synchronize(WorkoutChoice(conflict, b.id))
        assertEquals(8, store.load().single().entries.single().sets.single().reps)
        assertEquals(1, dir.writes)
    }

    @Test fun equivalentHeadsJoinOnNextEditAndNeverLeakAdjacentSetExtras() = runBlocking {
        val a = fixture.first()
        val payload = JSONObject(requireNotNull(a.payload))
        val sets = payload.getJSONArray("entries").getJSONObject(0).getJSONArray("sets")
        sets.getJSONObject(1).put("secondOnly", true)
        payload.remove("restSeconds")
        val first = WorkoutEvent.create(space, a.key, emptyList(), payload)
        payload.put("restSeconds", JSONObject.NULL)
        sets.getJSONObject(0).remove("weightGrams")
        val second = WorkoutEvent.create(space, a.key, emptyList(), payload)
        dir.add(first); dir.add(second)
        val mine = client()
        assertTrue(mine.confirm(mine.preview()).conflicts.isEmpty())
        val edit = store.load().single().edit()
        val row = edit.rows.first()
        val appended = row.appendSet().let { it.copy(repetitions = it.repetitions.dropLast(1) + "2") }
        store.save(edit.copy(rows = listOf(appended) + edit.rows.drop(1)))
        mine.synchronize()
        val event = events().last()
        assertEquals(listOf(first.id, second.id).sorted(), event.parents)
        val entries = JSONObject(requireNotNull(event.payload)).getJSONArray("entries")
        assertTrue(entries.getJSONObject(0).getJSONArray("sets").getJSONObject(1).getBoolean("secondOnly"))
        assertFalse(entries.getJSONObject(0).getJSONArray("sets").getJSONObject(2).has("secondOnly"))
    }

    @Test fun accountChangedWhileReadingNeverCommitsOrWrites() = runBlocking {
        dir.add(fixture.first())
        val mine = client()
        store.save(draft())
        val preview = mine.preview()
        val before = store.snapshot()
        dir.afterList = { sameAccount = false }
        assertTrue(runCatching { mine.confirm(preview) }.exceptionOrNull() is WorkoutDisconnected)
        assertEquals(before, store.snapshot())
        assertEquals(0, dir.writes)
    }

    @Test fun previousEmptyFolderMustNotBeSilentlyRecreated() = runBlocking {
        val mine = client()
        mine.confirm(mine.preview())
        mine.disable()
        dir.exists = false
        assertTrue(runCatching { mine.preview() }.exceptionOrNull() is IncompleteWorkoutHistory)
        assertFalse(dir.exists)
        assertEquals(0, dir.writes)
    }

    @Test fun rejectedMissingChangedOrTruncatedCloudDoesNotRewriteLocalOrUpload() = runBlocking {
        val (a, b) = fixture
        dir.add(a)
        val mine = client()
        mine.confirm(mine.preview())
        val original = store.snapshot()
        dir.files.clear()
        assertTrue(runCatching { mine.synchronize() }.exceptionOrNull() is IncompleteWorkoutHistory)
        dir.add(a.copy(payload = b.payload))
        assertTrue(runCatching { mine.synchronize() }.exceptionOrNull() is IncompleteWorkoutHistory)
        dir.add(a)
        dir.afterList = { dir.add(b) }
        assertTrue(runCatching { mine.synchronize() }.exceptionOrNull() is IncompleteWorkoutHistory)
        dir.afterList = null
        dir.files.remove(a.name)
        assertTrue(runCatching { mine.synchronize() }.isFailure)
        assertEquals(original, store.snapshot())
        assertEquals(0, dir.writes)
    }

    @Test fun offlineEditVersusDeleteKeepsHistoryEvenWhenChoosingDeletion() = runBlocking {
        dir.add(fixture.first())
        val mine = client()
        mine.confirm(mine.preview())
        val original = store.load().single()
        valid = false
        store.save(original.edit())
        assertTrue(runCatching { mine.synchronize() }.isFailure)
        dir.add(fixture[2])
        valid = true
        val conflict = mine.synchronize().conflicts.single()
        assertEquals(1, store.load().size)
        mine.synchronize(WorkoutChoice(conflict, fixture[2].id))
        assertTrue(store.load().isEmpty())
        assertEquals(4, dir.files.size)
        assertEquals(2, events().last().parents.size)
        assertEquals(0, mine.synchronize().sent)
    }

    /** Captured by the AppShelf .NET 8 journal Save → Push path, not handcrafted Android events. */
    @Test fun appShelfAndPocketHubExchangeBothHistoriesAndReturnAReplayableConflictDecision() = runBlocking {
        val history = requireNotNull(javaClass.getResourceAsStream("/tests/fixtures/duplex-windows-v1.jsonl"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertEquals("f60da1286fc022b97e17a1bacdca7fc07ab62ac932f4d13808eb8e1d4e862473", digest(history))
        val lines = history.trimEnd().lines()
        assertEquals(2, lines.size)
        fun admit(body: String): WorkoutEvent {
            val name = workoutFileName(JSONObject(body).getString("eventId"))
            val event = WorkoutEvent.decode(space, name, body)
            dir.exists = true
            dir.files[name] = body
            return event
        }
        val pc = admit(lines.first())
        val phoneId = UUID.fromString("70000000-0000-4000-8000-000000000022")
        val own = store.save(WorkoutDraft(phoneId, LocalDate.of(2026, 2, 1),
            rows = listOf(WorkoutRow("Test A", listOf("4", "6", "8"), "2,75")))).single()
        val phone = client()
        val initial = phone.confirm(phone.preview())
        assertEquals(1, initial.received)
        assertEquals(1, initial.sent)
        assertTrue(initial.conflicts.isEmpty())
        val received = store.load().single { it.id.toString() == pc.key }
        assertEquals(own.localDate, received.localDate)
        assertEquals(75, received.restSeconds)
        assertEquals("Test W", received.entries.single().nameAtTime)
        assertEquals(WorkoutSet(5, 1500), received.entries.single().sets.single())

        // Each client edits W1 independently, using precisely the original W1 as parent.
        val edit = received.edit()
        store.save(edit.copy(rows = listOf(edit.rows.single().copy(repetitions = listOf("9")))))
        val pcEdit = admit(lines.last())
        val conflict = client().synchronize().conflicts.single()
        assertEquals(2, conflict.variants.size)
        val mobile = conflict.variants.single { it.id != pcEdit.id }
        assertEquals(listOf(pc.id), mobile.parents)
        assertEquals(mobile.parents, pcEdit.parents)
        assertEquals(listOf(mobile.id), conflict.local)
        assertEquals(4, dir.files.size)
        val choice = WorkoutChoice(conflict, mobile.id)
        assertTrue(client().synchronize(choice).conflicts.isEmpty())
        val result = events().last()
        assertEquals(listOf(pcEdit.id, mobile.id).sorted(), result.parents)
        assertEquals(mobile.payload, result.payload)
        val reopened = store.load()
        assertEquals(2, reopened.size)
        assertEquals(own, reopened.single { it.id == phoneId })
        val resolved = reopened.single { it.id == received.id }
        assertEquals(75, resolved.restSeconds)
        assertEquals(WorkoutSet(9, 1500), resolved.entries.single().sets.single())
        assertEquals(5, dir.files.size)
        val stable = dir.files.toMap()
        assertEquals(WorkoutReport(0, 0, emptyList()), client().synchronize())
        assertEquals(stable, dir.files)
        assertEquals(3, dir.writes)

        // Only these five in-memory, synthetic objects may leave the test. No vault or local metadata.
        val output = File(System.getenv("GITHUB_WORKSPACE") ?: ".", "build/workout-interop/roundtrip.jsonl")
        requireNotNull(output.parentFile).mkdirs()
        val body = dir.files.values.joinToString("\n", postfix = "\n")
        require(!body.contains(SYNC_STATE))
        output.writeText(body, Charsets.UTF_8)
        assertEquals(digest(body), digest(output.readText(Charsets.UTF_8)))
    }

    @Test fun duplicateIdsCyclesDanglingParentsUnknownSchemaAndBadPayloadsFailClosed() {
        val (a, b, c) = fixture
        fun rejected(action: () -> Any) = assertTrue(runCatching(action).isFailure)
        rejected { WorkoutGraph(listOf(a, a.copy(payload = b.payload))) }
        rejected { WorkoutGraph(listOf(a.copy(parents = listOf(b.id)), b)) }
        rejected { WorkoutGraph(listOf(b)) }
        rejected { WorkoutGraph(listOf(a, b.copy(key = UUID.randomUUID().toString()))) }
        rejected { WorkoutGraph(List(65) { a.copy(id = UUID.randomUUID().toString()) }) }
        rejected { c.copy(parents = emptyList()) }
        val body = a.json().toString()
        fun reject(value: String) = rejected { WorkoutEvent.decode(space, a.name, value) }
        reject(body + "{}")
        reject(body.replace("2026-02-01T04", "0000-02-01T04"))
        reject(body.replace("T04:05:06", "T24:00:00"))
        reject(body.replace("00000000-0000-4000-8000-000000000003", "00000000-0000-0000-0000-000000000000"))
        reject(body.replace("flag", "__type"))
        assertFalse(isWorkoutFile("phw1-00000000-0000-0000-0000-000000000000.json"))
        reject(body.replace("\"reps\":3", "\"reps\":3,\"reps\":3"))
        reject(body.replace("\"schemaVersion\":1", "\"schemaVersion\":2"))
        reject(body.replace("\"restSeconds\":90", "\"restSeconds\":6000"))
        reject(body.replace("\"weightGrams\":1250", "\"weightGrams\":0"))
        reject(body.replace("\"reps\":3", "\"reps\":3.5"))
        reject(body.replace("\"eventId\"", "\"unknownField\""))
        reject(body.replace("\"future\"", "\"futureLost\":123456789012345678901,\"future\""))
        reject(" ".repeat(OBJECT_LIMIT + 1))
        rejected { WorkoutEvent.decode(space, b.name, body) }
        rejected { WorkoutEvent.decode(UUID.randomUUID().toString(), a.name, body) }
        assertFalse(isWorkoutFile("phw1-../outside.json"))
    }

    @Test fun pairedPerSetWindowsOutboxMergesIndependentWeightsAndKeepsSameIdConflict() = runBlocking {
        val a = "22bbbf66-27a4-47cc-9c42-5d90182c1c41"
        val b = "22bbbf66-27a4-47cc-9c42-5d90182c1c42"
        val c = "22bbbf66-27a4-47cc-9c42-5d90182c1c43"
        val exercise = "641aa356-c2d2-48c8-9e03-a726d9240881"
        fun read(name: String, hash: String): List<String> {
            val raw = requireNotNull(javaClass.getResourceAsStream("/tests/fixtures/$name"))
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            assertEquals(hash, digest(raw))
            return raw.trimEnd().lines()
        }
        fun admit(body: String): WorkoutEvent {
            val name = workoutFileName(JSONObject(body).getString("eventId"))
            val event = WorkoutEvent.decode(space, name, body)
            dir.exists = true
            assertTrue(dir.files.putIfAbsent(name, body).let { it == null || it == body })
            return event
        }
        fun checkOpaque(body: String) {
            val workout = JSONObject(body).getJSONObject("workout")
            val entry = workout.getJSONArray("entries").getJSONObject(0)
            val set = entry.getJSONArray("sets").getJSONObject(0)
            listOf(workout to "workout", entry to "entry", set to "set").forEach { (value, mark) ->
                assertEquals(mark, value.getJSONObject("fixtureExtra").getString("mark"))
            }
        }
        suspend fun weights(id: String, g1: Int, g2: Int, g3: Int) {
            val item = store.load().single { it.id.toString() == id }
            assertEquals(LocalDate.of(2026, 2, 1), item.localDate)
            assertEquals(75, item.restSeconds)
            val row = item.entries.single()
            assertEquals(exercise, row.exerciseId.toString())
            assertEquals("Synthetic Squat", row.nameAtTime)
            assertEquals(listOf(WorkoutSet(12, g1), WorkoutSet(10, g2), WorkoutSet(8, g3), WorkoutSet(5, null)), row.sets)
        }
        suspend fun edit(id: String, slot: Int, kg: String) {
            val original = store.load().single { it.id.toString() == id }
            val draft = original.edit()
            val row = draft.rows.single()
            val loads = row.weightsBySet.toMutableList().apply { set(slot, kg) }
            store.save(draft.copy(rows = listOf(row.copy(weightsBySet = loads))))
        }

        val seed = read("paired-weight-windows-seed.jsonl", "dfdb5293d27879b924ed584aabed098cb93167e8e19425207fa472799a6da07d")
        val windows = read("paired-weight-windows-edits.jsonl", "796e920bb8236f01857f02c7153e88aea8822013a8a919f71ecbb8ca20bd6b1a")
        assertEquals(3, seed.size)
        assertEquals(5, windows.size)
        val roots = seed.map(::admit).associateBy { it.key }
        assertEquals(setOf(a, b, c), roots.keys)
        val phone = client()
        val initial = phone.confirm(phone.preview())
        assertEquals(3, initial.received)
        assertEquals(0, initial.sent)
        edit(b, 0, "8,125")
        edit(c, 2, "17")
        assertEquals(3, dir.files.size)
        assertEquals(0, dir.writes)
        val fromWindows = windows.map(::admit)
        val windowsC = fromWindows.single { it.key == c && it.parents.isNotEmpty() }
        val joined = client().synchronize()
        val conflict = joined.conflicts.single()
        assertEquals(2, conflict.variants.size)
        val phoneC = conflict.variants.single { it.id != windowsC.id }
        assertEquals(listOf(roots.getValue(c).id), windowsC.parents)
        assertEquals(windowsC.parents, phoneC.parents)
        assertEquals(listOf(phoneC.id), conflict.local)
        assertEquals(2, dir.writes)
        assertEquals(7, dir.files.size)
        assertTrue(windows.all { it in dir.files.values })
        assertEquals(listOf(roots.getValue(b).id), events().single { it.key == b && it.parents.isNotEmpty() }.parents)
        dir.files.values.forEach(::checkOpaque)
        weights(a, 8000, 12125, 16000)
        weights(b, 8125, 12000, 16000)
        weights(c, 8000, 12000, 17000)
        assertEquals(setOf(a, b, c), store.load().map { it.id.toString() }.toSet())
        assertEquals(3, store.load().size)
        val stable = dir.files.toMap()
        val repeat = client().synchronize()
        assertEquals(0, repeat.sent)
        assertEquals(conflict.variants.map { it.id }, repeat.conflicts.single().variants.map { it.id })
        assertEquals(stable, dir.files)
        val output = File(System.getenv("GITHUB_WORKSPACE") ?: ".", "build/workout-weights-interop/android-return.jsonl")
        requireNotNull(output.parentFile).mkdirs()
        val body = dir.files.values.joinToString("\n", postfix = "\n")
        output.writeText(body, Charsets.UTF_8)
        assertEquals(digest(body), digest(output.readText(Charsets.UTF_8)))
        println("PAIRED-PER-SET-WEIGHT-return-sha256 " + digest(body))
    }

}

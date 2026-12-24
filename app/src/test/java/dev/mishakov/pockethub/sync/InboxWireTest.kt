package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.sync.transport.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InboxWireTest {
    private fun fixture(name: String): String = requireNotNull(javaClass.classLoader?.getResourceAsStream("inbox-wire/$name"))
        .bufferedReader(Charsets.UTF_8).use { it.readText() }
    private val manifest get() = JSONObject(fixture("manifest.json"))
    private val space get() = manifest.getString("space")
    private fun snapshot(name: String) = SnapshotKey.parse(name) to ReminderSnapshot.decode(space, name, fixture(name))
    private fun envelope(raw: JSONObject, allow: Boolean = true): SyncEnvelope {
        val key = SyncRevision(raw.getLong("counter"), raw.getString("deviceId"))
        val e = SyncWire.decode(SyncWire.name(key), raw.toString(), allowSchema2 = allow)
        e.change.payload?.let { payload ->
            if (e.collection == ReminderSyncCollections.REMINDERS) {
                ReminderSyncCodec.decode(e.change.recordId, payload, e.change.schemaVersion)
                SeriesFieldMerge.revisions(e.change)
            } else ReminderOccurrenceCodec.decode(e.change.recordId, payload, e.change.schemaVersion)
        }
        return e
    }
    private fun change(name: String) = envelope(manifest.getJSONObject("records").getJSONObject(name)).change

    @Test fun exactSharedSnapshotsAndInventories() {
        val all = manifest.getJSONObject("snapshots")
        for (key in all.keys()) snapshot(all.getString(key))
        val inventories = manifest.getJSONArray("inventories")
        for (i in 0 until inventories.length()) {
            val row = inventories.getJSONObject(i)
            val files = row.getJSONArray("files")
            val snaps = List(files.length()) { snapshot(files.getString(it)) }
            val expected = row.getString("expected")
            val result = runCatching { validateInboxInventory(space, snaps) }
            if (expected.startsWith("block")) assertTrue(row.getString("name"), result.isFailure)
            else {
                val state = result.getOrThrow()
                assertEquals(expected == "active", state.activePhase)
                assertEquals(expected == "prepared/eligible", state.allReady)
                assertEquals(expected == "normal-v2", state.gate == null)
            }
        }
    }

    @Test fun rejectsEveryInvalidRecordAndLegacyDecoderRejectsSchema2() {
        val invalid = manifest.getJSONObject("invalid")
        for (name in invalid.keys()) assertTrue(name, runCatching {
            envelope(invalid.getJSONObject(name))
        }.isFailure)
        // A completed action has always required its effective time; only a skipped
        // action may omit it. Prove that the corrected stale fixture is valid but
        // a malformed completed action remains rejected.
        val old = manifest.getJSONObject("records").getJSONObject("oldOccurrence")
        envelope(old)
        val invalidCompleted = JSONObject(old.toString())
        invalidCompleted.put("payload", JSONObject(old.getString("payload")).put("effectiveLocal", JSONObject.NULL).toString())
        assertTrue(runCatching { envelope(invalidCompleted) }.isFailure)
        val live = manifest.getJSONObject("records").getJSONObject("inbox")
        assertTrue(runCatching { envelope(live, false) }.isFailure)
        assertEquals(1, envelope(manifest.getJSONObject("records").getJSONObject("legacy"), false).change.schemaVersion)
    }

    @Test fun independentTitleAndRankAndGenerationAndTombstoneAreStable() {
        val merged = SeriesFieldMerge.merge(listOf(change("rename"), change("rank"))).change
        val item = ReminderSyncCodec.decode(merged.recordId, requireNotNull(merged.payload))
        assertEquals(-1024L, item.inboxRank)
        assertEquals(ReminderSyncCodec.decode(change("rename").recordId, requireNotNull(change("rename").payload)).title, item.title)
        val newer = SeriesFieldMerge.merge(listOf(change("returned"), change("staleRank"))).change
        assertEquals(2048L, ReminderSyncCodec.decode(newer.recordId, requireNotNull(newer.payload)).inboxRank)
        assertTrue(SeriesFieldMerge.merge(listOf(change("deleted"), change("staleLive"))).change.isDeletion)
        val planned = ReminderSyncCodec.decode(change("planned").recordId, requireNotNull(change("planned").payload))
        val replanned = ReminderSyncCodec.decode(change("replanned").recordId, requireNotNull(change("replanned").payload))
        val due = java.time.LocalDateTime.parse(requireNotNull(planned.dueLocal))
        assertNotEquals(dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(planned.id, due, planned.scheduleEpoch),
            dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(replanned.id, due, replanned.scheduleEpoch))
    }

    @Test fun oldGenerationClosedActionCannotCloseReplannedSameSlot() = kotlinx.coroutines.runBlocking {
        val db = androidx.room.Room.inMemoryDatabaseBuilder(
            org.robolectric.RuntimeEnvironment.getApplication(), dev.mishakov.pockethub.data.ReminderDatabase::class.java
        ).build()
        try {
            val store = ReminderSyncStore(db)
            val initial = change("planned")
            val current = change("replanned")
            store.applyRemote(initial)
            store.applyRemote(change("returned"))
            store.applyRemote(current)
            store.applyOccurrenceRemote(change("oldOccurrence"), retireInvalidSlot = true)
            val item = requireNotNull(db.reminderDao().getById(current.recordId))
            assertTrue(item.active)
            assertNull(item.lastHandledLocal)
            assertTrue(db.occurrenceDao().getForSeries(item.id).isEmpty())

            val due = java.time.LocalDateTime.parse(requireNotNull(item.dueLocal))
            val id = dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(item.id, due, item.scheduleEpoch)
            val row = dev.mishakov.pockethub.data.ReminderOccurrenceEntity(id = id, seriesId = item.id,
                originalSlot = requireNotNull(item.dueLocal), state = "completed", effectiveLocal = item.dueLocal,
                scheduleEpoch = item.scheduleEpoch)
            store.applyOccurrenceRemote(SyncChange(id, SyncRevision(20, "device-A"), ReminderOccurrenceCodec.encode(row), 2))
            val closed = requireNotNull(db.reminderDao().getById(item.id))
            assertFalse(closed.active)
            assertEquals(item.dueLocal, closed.lastHandledLocal)
            assertEquals(id, db.occurrenceDao().getForSeries(item.id).single().id)
            store.applyOccurrenceRemote(change("oldOccurrenceTombstone"), retireInvalidSlot = true)
            assertEquals(id, db.occurrenceDao().getForSeries(item.id).single().id)
            assertEquals(closed, db.reminderDao().getById(item.id))
        } finally { db.close() }
    }

    @Test fun stickyControlsDoNotPermitDowngrade() {
        val all = manifest.getJSONObject("snapshots")
        val previous = InboxLocalState(prepared = all.getString("prepare"), active = all.getString("active"))
        assertTrue(runCatching {
            validateInboxInventory(space, listOf(snapshot(all.getString("v2A")), snapshot(all.getString("v2B"))), previous)
        }.isFailure)
    }
}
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

    @Test fun stickyControlsDoNotPermitDowngrade() {
        val all = manifest.getJSONObject("snapshots")
        val previous = InboxLocalState(prepared = all.getString("prepare"), active = all.getString("active"))
        assertTrue(runCatching {
            validateInboxInventory(space, listOf(snapshot(all.getString("v2A")), snapshot(all.getString("v2B"))), previous)
        }.isFailure)
    }
}
package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.OccurrenceTarget
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.ImmutableObjectTransport
import dev.mishakov.pockethub.sync.transport.SyncWire
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the real v1 transport, Room journal and user actions with AppShelf's CI output. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderPairInteropTest {
    private val series = "as048-pair"
    private val sameTime = "2032-04-11T20:00:00"
    private val movedTime = "2032-04-12T20:30:00"
    private fun slot(day: Int) = "2032-04-${day}T18:00:00"

    private class Objects(lines: List<String>) : ImmutableObjectStore {
        val data = linkedMapOf<String, String>()
        val sent = mutableListOf<String>()

        init {
            for (line in lines) {
                val obj = JSONObject(line)
                val name = SyncWire.name(SyncRevision(obj.getLong("counter"), obj.getString("deviceId")))
                check(data.put(name, line) == null)
            }
        }

        override suspend fun listNames() = data.keys.reversed()
        override suspend fun read(name: String) = data.getValue(name)
        override suspend fun createIfAbsent(name: String, content: String) {
            check(name !in data)
            data[name] = content
            sent.add(content)
        }
    }

    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), ReminderDatabase::class.java
    ).build()

    private fun actions(db: ReminderDatabase, instant: String) = ReminderOccurrenceRepository(
        db, Clock.fixed(Instant.parse(instant), ZoneOffset.UTC)
    )

    @Test fun windowsSlotsStayDistinctOnReplayAndProduceCausalAndroidReplies() = runBlocking {
        val lines = requireNotNull(javaClass.getResourceAsStream("/tests/fixtures/as048-windows.jsonl"))
            .bufferedReader(Charsets.UTF_8).use { it.readLines() }
        assertEquals(4, lines.size)
        val objects = Objects(lines)
        val transport = ImmutableObjectTransport(objects)
        val originals = transport.readAll().associateBy { it.change.recordId }
        assertEquals(4, originals.size)
        val zone = TimeZone.getDefault()
        val db = database()
        val other = database()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            db.syncDao().saveClock(SyncClockEntity(deviceId = "04800000-0000-4000-8000-000000000002", counter = 0))
            val engine = ReminderSyncEngine(db, transport)
            val peer = ReminderSyncEngine(other, transport)
            val initial = SyncPassResult(4, 0, false)
            val idle = SyncPassResult(0, 0, false)
            assertEquals(initial, engine.synchronize())
            assertEquals(initial, peer.synchronize())
            assertEquals(idle, engine.synchronize())
            val rule = db.reminderDao().getAllForBackup().single()
            assertEquals(series, rule.id)
            assertEquals("daily", rule.repeat)
            assertEquals(slot(10), rule.dueLocal)
            val rows = db.occurrenceDao().getAll()
            assertEquals(3, rows.size)
            val before = rows.associateBy { it.originalSlot }
            val first = before.getValue(slot(10))
            val second = before.getValue(slot(11))
            val third = before.getValue(slot(12))
            assertEquals("moved", first.state)
            assertEquals("snoozed", second.state)
            assertEquals(sameTime, first.effectiveLocal)
            assertEquals(sameTime, second.effectiveLocal)
            assertEquals("skipped", third.state)
            assertNull(third.effectiveLocal)
            assertTrue(db.syncDao().pending(1).isEmpty())

            val editTime = "2032-04-11T19:55:00Z"
            val edits = actions(db, editTime)
            // Same effective time, different originals supplied by the exact Windows
            // candidate wire. A grouped single action must not be journaled.
            val group = requireNotNull(edits.plan(OccurrenceTarget(series,
                listOf(first.originalSlot,second.originalSlot),sameTime,rule.title)))
            assertTrue(edits.skip(series,group.target.slots,sameTime,group).stale)
            assertTrue(db.syncDao().pending(1).isEmpty())
            val selected = group.selectOriginal(requireNotNull(first.originalDateTime()))
            assertTrue(edits.skip(series,selected.target.slots,sameTime,selected).applied)
            assertEquals(second, db.occurrenceDao().getById(second.id))
            val remaining = requireNotNull(edits.plan(OccurrenceTarget(series,
                listOf(second.originalSlot),sameTime,rule.title)))
            assertTrue(edits.move(series,remaining.target.slots,sameTime,LocalDateTime.parse(movedTime),
                remaining,confirmed=true).applied)
            assertFalse(edits.skip(series, listOf(second.originalSlot), sameTime).applied)
            assertTrue(actions(db, "2032-04-13T18:00:00Z").snooze(series, listOf(slot(13)), slot(13), 10).applied)

            // The other replica edits only the first slot before it receives the skip.
            val competing = LocalDateTime.parse("2032-04-11T21:30:00")
            assertTrue(actions(other, editTime).move(series, listOf(first.originalSlot), sameTime, competing).applied)
            assertEquals(SyncPassResult(0, 3, false), engine.synchronize())
            repeat(2) { assertEquals(idle, engine.synchronize()) }
            assertTrue(db.syncDao().pending(1).isEmpty())
            assertEquals(rule, db.reminderDao().getAllForBackup().single())
            val after = db.occurrenceDao().getAll()
            assertEquals(4, after.size)
            assertEquals(third, after.single { it.id == third.id })
            assertEquals(3, objects.sent.size)
            val replies = objects.sent.map { json ->
                val obj = JSONObject(json)
                val revision = SyncRevision(obj.getLong("counter"), obj.getString("deviceId"))
                assertEquals("04800000-0000-4000-8000-000000000002", revision.deviceId)
                val message = SyncWire.decode(SyncWire.name(revision), json)
                assertEquals(ReminderSyncCollections.OCCURRENCES, message.collection)
                val payload = requireNotNull(message.change.payload)
                val row = ReminderOccurrenceCodec.decode(message.change.recordId, payload)
                assertEquals(series, row.seriesId)
                assertEquals(originals[row.id]?.revision?.counter, row.baseCounter)
                assertEquals(originals[row.id]?.revision?.deviceId, row.baseDevice)
                assertEquals(after.single { it.id == row.id }.copy(localAudit = null), row)
                row.originalSlot to (row.state to row.effectiveLocal)
            }.toMap()
            assertEquals(mapOf(
                slot(10) to ("skipped" to null),
                slot(11) to ("moved" to movedTime),
                slot(13) to ("snoozed" to "2032-04-13T18:10:00")
            ), replies)

            val concurrent = peer.synchronize()
            assertEquals(1, concurrent.conflicts)
            assertEquals(2, concurrent.applied)
            assertEquals(0, concurrent.uploaded)
            assertEquals(1, peer.synchronize().conflicts)
            assertEquals("2032-04-11T21:30:00", other.occurrenceDao().getById(first.id)?.effectiveLocal)
            assertEquals(movedTime, other.occurrenceDao().getById(second.id)?.effectiveLocal)
            assertEquals(4, other.occurrenceDao().getAll().size)
            assertEquals(7, objects.data.size)

            // Export only synthetic replies, never the database or the replica's pending conflict.
            val output = File(System.getenv("GITHUB_WORKSPACE") ?: ".", "build/reminder-interop/android-return.jsonl")
            requireNotNull(output.parentFile).mkdirs()
            output.writeText(objects.sent.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        } finally {
            TimeZone.setDefault(zone)
            other.close()
            db.close()
        }
    }
}

package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.*
import dev.mishakov.pockethub.data.ReminderEntity
import java.io.File
import java.time.LocalDate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderSnapshotTest {
    private val space = "11111111-1111-4111-8111-111111111111"
    private val day = LocalDate.of(2032, 4, 12)
    private fun record(counter: Long, id: String = "v2-book", writer: String = "phone") =
        SyncEnvelope(ReminderSyncCollections.REMINDERS, SyncChange(id, SyncRevision(counter, writer),
            ReminderSyncCodec.encode(ReminderEntity(id, "Книга $counter", "2032-04-10T09:00:00",
                "daily", true, null, null))))

    @Test fun snapshotRejectsWrongSpaceHashOwnerRevisionAndDuplicate() {
        val s = ReminderSnapshot(space, "phone", 12, listOf(record(23)), mapOf("phone" to 23L))
        val raw = s.encode()
        val name = s.key(raw).name
        assertEquals(s, ReminderSnapshot.decode(space, name, raw))
        assertThrows(IllegalArgumentException::class.java) { ReminderSnapshot.decode(space, name, raw + " ") }
        assertThrows(IllegalArgumentException::class.java) { ReminderSnapshot.decode(space.reversed(), name, raw) }
        assertThrows(IllegalArgumentException::class.java) { ReminderSnapshot.decode(space, s.copy(writer = "clone").key(raw).name, raw) }
        assertThrows(IllegalArgumentException::class.java) { ReminderSnapshot.decode(space, s.copy(seq = 13).key(raw).name, raw) }
        assertThrows(IllegalArgumentException::class.java) { s.copy(records = s.records + s.records.single()) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotKey.parse(name.replace("-12-", "-012-")) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotKey.parse("../$name") }
        val duplicate = raw.replaceFirst("{", "{\"v\":2,")
        assertTrue(runCatching { ReminderSnapshot.decode(space,s.key(duplicate).name,duplicate) }.isFailure)
        val trailing = raw + "{}"
        assertTrue(runCatching { ReminderSnapshot.decode(space,s.key(trailing).name,trailing) }.isFailure)
    }

    @Test fun independentFieldsAndExplicitDeleteSurviveCompaction() {
        val phone = record(1)
        val pc = record(2, writer = "pc")
        val both = compactReminderRecords(listOf(phone, pc), day)
        assertEquals(listOf(phone, pc), both)
        val deleted = SyncEnvelope(phone.collection, SyncChange(phone.change.recordId, SyncRevision(3,"pc"), null))
        val onlyDelete = compactReminderRecords(both + deleted + record(4), day)
        assertEquals(listOf(deleted), onlyDelete)
    }

    @Test fun latestAfterTenThousandLogicalEditsNeedsOneRecord() {
        val stream = (1L..10000L).map { record(it) }
        val frozen = compactReminderRecords(stream, day)
        assertEquals(listOf(stream.last()), frozen)
    }

    @Test fun roundTripWindowsEnvelopesAndOptionalInteropFolder() {
        val items = requireNotNull(javaClass.getResourceAsStream("/tests/fixtures/as048-windows.jsonl"))
            .bufferedReader().useLines { rows -> rows.map { raw ->
                val value = JSONObject(raw)
                val revision = SyncRevision(value.getLong("counter"), value.getString("deviceId"))
                SyncWire.decode(SyncWire.name(revision),raw)
            }.toList() }
        val s = ReminderSnapshot(space,"phone",1,items,items.groupBy { it.revision.deviceId }
            .mapValues { entry -> entry.value.maxOf { it.revision.counter } })
        val bytes = s.encode()
        assertEquals(s, ReminderSnapshot.decode(space,s.key(bytes).name,bytes))
        val folder = System.getenv("REMINDER_V2_INTEROP")?.let(::File) ?: return
        require(folder.isDirectory)
        val windows = requireNotNull(folder.listFiles()).filter { SnapshotKey.allows(it.name) && it.name != s.key(bytes).name }
        require(windows.isNotEmpty())
        for (input in windows) {
            val data = input.readText()
            val decoded = ReminderSnapshot.decode(JSONObject(data).getString("space"),input.name,data)
            assertTrue(decoded.records.isNotEmpty())
        }
        File(folder,s.key(bytes).name).writeText(bytes)
    }

    @Test fun pastClosingsCollapseWithoutLosingHeldSlotsOrSameAuthorMoves() {
        val series = record(1)
        fun slot(dayOffset: Long, counter: Long, move: Boolean = false): SyncEnvelope {
            val original = day.plusDays(dayOffset).atTime(9,0)
            val parent = series.change.recordId
            val id = dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(parent,original)
            val row = dev.mishakov.pockethub.data.ReminderOccurrenceEntity(id,parent,
                dev.mishakov.pockethub.model.ReminderDates.formatStorage(original),
                if (move) "moved" else "skipped",
                if (move) "2032-04-13T12:00:00" else null)
            return SyncEnvelope(ReminderSyncCollections.OCCURRENCES,
                SyncChange(id,SyncRevision(counter,"phone"),ReminderOccurrenceCodec.encode(row)))
        }
        val old = slot(-4,2)
        val moving = slot(-3,3,true)
        val closed = slot(-3,4)
        val last = slot(-1,5)
        val now = slot(0,6)
        val next = slot(1,7,true)
        val records = listOf(series,old,moving,closed,last,now,next)
        assertEquals(listOf(series,closed,last,now,next),compactReminderRecords(records,day))
        assertEquals(listOf(series,old,closed,last,now,next),
            compactReminderRecords(records,day,setOf(old.change.recordId)))
    }
}

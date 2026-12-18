package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.OccurrenceTimingAudit
import dev.mishakov.pockethub.data.OccurrenceTimingEdit
import dev.mishakov.pockethub.model.OccurrenceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OccurrenceAuditWireV1Test {
    private val id = "occ-5b433dd5d8ba6418a460d8ddafcb9486801bfd585662b16f8e1591c58356b4b6"
    private val slot = "2026-12-17T08:00:00"
    private val next = "2026-12-18T16:11:00"
    private val changed = "2026-12-17T09:10:00"
    private val payload = """{"id":"$id","seriesId":"series-7","originalSlot":"$slot","state":"moved","effectiveLocal":"$next","changedLocal":"$changed"}"""
    private val row get() = ReminderOccurrenceCodec.decode(id, payload)
    private val binding get() = OccurrenceAuditWireV1.Binding("12345678-1234-4123-8123-123456789abc", SyncRevision(17, "device-a"), row)
    private val history = OccurrenceTimingAudit(listOf(OccurrenceTimingEdit(OccurrenceState.MOVED, slot, next, changed)), false)

    @Test fun sharedSemanticFingerprintDoesNotDependOnWirePropertyOrder() {
        val reordered = """{"changedLocal":"$changed","effectiveLocal":"$next","state":"moved","seriesId":"series-7","originalSlot":"$slot","id":"$id"}"""
        assertEquals("d7fb7ae1f8447edbac101460b4c065f73e0857efca15e456ecaf08ae5115c003",
            OccurrenceAuditWireV1.fingerprint(row))
        assertEquals(binding.payloadSha256, OccurrenceAuditWireV1.fingerprint(ReminderOccurrenceCodec.decode(id, reordered)))
        assertEquals("audit-c8337933a87da14c1deabe04fee141ecba84f068c6034df310762db562855316.json", binding.name)
    }

    @Test fun actualEditTimeMayDifferFromEnvelopeCaptureTime() {
        val earlier = history.copy(edits = listOf(history.edits.single().copy(at = "2026-12-17T08:55:00")))
        val content = OccurrenceAuditWireV1.encode(binding, earlier)
        assertEquals(earlier, OccurrenceAuditWireV1.decode(binding, binding.name, content))
        assertEquals(earlier, OccurrenceTimingAudit.read(row.copy(localAudit = earlier.encodeLocal())))
    }

    @Test fun mismatchedBindingDuplicateFieldAndFabricatedHeadAreRejected() {
        val content = OccurrenceAuditWireV1.encode(binding, history)
        assertEquals(history, OccurrenceAuditWireV1.decode(binding, binding.name, content))
        val wrong = binding.copy(revision = SyncRevision(18, "device-a"))
        assertThrows(IllegalArgumentException::class.java) { OccurrenceAuditWireV1.decode(wrong, wrong.name, content) }
        val duplicate = content.replace("\"kind\":\"moved\"", "\"kind\":\"moved\",\"kind\":\"moved\"")
        assertThrows(IllegalArgumentException::class.java) { OccurrenceAuditWireV1.decode(binding, binding.name, duplicate) }
        val wrongTail = content.replace("\"toLocal\":\"$next\"", "\"toLocal\":\"$slot\"")
        assertThrows(IllegalArgumentException::class.java) { OccurrenceAuditWireV1.decode(binding, binding.name, wrongTail) }
    }
}

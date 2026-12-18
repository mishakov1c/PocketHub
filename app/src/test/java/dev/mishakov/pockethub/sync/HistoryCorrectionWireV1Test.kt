package dev.mishakov.pockethub.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HistoryCorrectionWireV1Test {
    private val space = "12345678-1234-4123-8123-123456789abc"
    private val id = "occ-5b433dd5d8ba6418a460d8ddafcb9486801bfd585662b16f8e1591c58356b4b6"
    private val skipped = SyncChange(id, SyncRevision(17, "device-a"),
        """{"id":"$id","seriesId":"series-7","originalSlot":"2026-12-17T08:00:00","state":"skipped","effectiveLocal":null,"changedLocal":"2026-12-17T09:10:00"}""")
    private val completed = SyncChange(id, SyncRevision(18, "device-b"),
        """{"id":"$id","seriesId":"series-7","originalSlot":"2026-12-17T08:00:00","state":"completed","effectiveLocal":"2026-12-18T16:11:00","baseCounter":"17","baseDevice":"device-a","changedLocal":"2026-12-18T17:03:00"}""")
    private val aHash = "2e5b974af2f0fd19bed8d1be6df18e072bd5636904128636c56513ef643433c5"
    private val bHash = "0d70f2a60db331f129f5e0740d8f3b4ffa33663c02fb0924db3e516758727091"
    private val aBody =
        """{"schema":1,"spaceId":"$space","occurrenceId":"$id","op":"cancel_result","head":{"counter":"17","device":"device-a","payloadSha256":"$aHash"}}"""
    private val bBody =
        """{"schema":1,"spaceId":"$space","occurrenceId":"$id","op":"cancel_result","head":{"counter":"18","device":"device-b","payloadSha256":"$bHash"}}"""

    private fun expected(head: SyncChange, spaceId: String = space) =
        HistoryCorrectionWireV1.forAcceptedHead(spaceId, ReminderSyncCollections.OCCURRENCES, head)

    @Test fun skippedAndCompletedMatchWindowsReferenceVectors() {
        val a = expected(skipped)
        val b = expected(completed)
        assertEquals("correction-57795657b8d262d8f75447249c38d86583f09ef7372fbbec827c189b54c86d76.json", a.name)
        assertEquals("correction-713519a157036d0ed4443a303030a967fbb14ba8e20c5598e3a8f1710fb694b5.json", b.name)
        assertEquals(295, a.bytes().size)
        assertEquals(295, b.bytes().size)
        assertArrayEquals(aBody.toByteArray(Charsets.US_ASCII), a.bytes())
        assertArrayEquals(bBody.toByteArray(Charsets.US_ASCII), b.bytes())
        assertTrue(a.matches(a.name, a.bytes()))
        assertTrue(b.matches(b.name, b.bytes()))
        // A genuinely new accepted outcome remains independent of the old correction,
        // even if the immutable A object is still present and read back repeatedly.
        assertFalse(b.matches(a.name, a.bytes()))
        assertFalse(b.matches(b.name, a.bytes()))
        assertFalse(a.matches(a.name, b.bytes()))
    }

    @Test fun repeatedCancellationOfSameAcceptedHeadHasIdenticalBytesAndName() {
        val differentJsonOrder = skipped.copy(payload =
            """{"changedLocal":"2026-12-17T09:10:00","effectiveLocal":null,"state":"skipped","originalSlot":"2026-12-17T08:00:00","seriesId":"series-7","id":"$id"}""")
        val first = expected(skipped)
        val second = expected(differentJsonOrder)
        assertEquals(first.name, second.name)
        assertArrayEquals(first.bytes(), second.bytes())
        assertTrue(second.matches(first.name, first.bytes()))
        val differentRevision = expected(skipped.copy(revision = SyncRevision(18, "device-a")))
        assertFalse(differentRevision.matches(first.name, first.bytes()))
    }

    @Test fun unicodeAndJsonQuotingMatchWindowsReferenceVector() {
        val device = "a\"\\/\n\u00e9\uD83C\uDF10"
        val unicode = expected(skipped.copy(revision = SyncRevision(17, device)))
        assertEquals(11, device.toByteArray(Charsets.UTF_8).size)
        assertEquals("correction-39923d6bcbc57ceffb1c58f8bac311d11dfc1a587551886cc346a08574e9a10a.json", unicode.name)
        val body = aBody.replace("\"device-a\"", """"a\"\\/\u000a\u00e9\ud83c\udf10"""")
        assertArrayEquals(body.toByteArray(Charsets.US_ASCII), unicode.bytes())
        assertEquals(317, unicode.bytes().size)
        assertTrue(unicode.matches(unicode.name, unicode.bytes()))
        assertFalse(unicode.matches(unicode.name, body.replace("\\u000a", "\\n").toByteArray()))
    }

    @Test fun rejectsDuplicateReorderedTamperedAndNonCanonicalDocuments() {
        val a = expected(skipped)
        val variants = listOf(
            aBody.replace("\"schema\":1", "\"schema\":1,\"schema\":1"),
            aBody.replace("\"counter\":\"17\"", "\"counter\":\"17\",\"counter\":\"17\""),
            aBody.replace("\"schema\":1,\"spaceId\":\"$space\"", "\"spaceId\":\"$space\",\"schema\":1"),
            aBody.replace("\"counter\":\"17\"", "\"counter\":\"017\""),
            aBody.replace("\"op\":\"cancel_result\"", "\"op\":\"cancel_result\",\"year\":\"2026\""),
            aBody.replace(aHash, bHash),
            aBody + "\n",
            "\uFEFF" + aBody
        )
        for (variant in variants) assertFalse(a.matches(a.name, variant.toByteArray(Charsets.UTF_8)))
        assertFalse(a.matches(a.name, byteArrayOf(0xC0.toByte(), 0x80.toByte())))
        assertFalse(a.matches("../" + a.name, a.bytes()))
        val wrongSpace = expected(skipped, "22345678-1234-4123-8123-123456789abc")
        assertFalse(wrongSpace.matches(a.name, a.bytes()))
        val changedYear = expected(skipped.copy(payload = skipped.payload!!.replace("2026-12-17T09:10:00", "2025-12-17T09:10:00")))
        assertFalse(changedYear.matches(a.name, a.bytes()))
        assertFalse(changedYear.matches(changedYear.name, a.bytes()))
    }

    @Test fun boundCountsEscapedAsciiBytesAndRejectsOversize() {
        val last = skipped.copy(revision = SyncRevision(Long.MAX_VALUE, "x".repeat(7888)))
        val exact = expected(last)
        assertEquals(8192, exact.bytes().size)
        assertTrue(exact.matches(exact.name, exact.bytes()))
        assertFalse(exact.matches(exact.name, exact.bytes() + byteArrayOf(32)))
        assertThrows(IllegalArgumentException::class.java) {
            expected(last.copy(revision = last.revision.copy(deviceId = "x".repeat(7889))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            expected(last.copy(revision = last.revision.copy(deviceId = "é".repeat(1400))))
        }
    }

    @Test fun onlyCanonicalAcceptedTerminalOccurrenceHeadsAreEligible() {
        assertThrows(IllegalArgumentException::class.java) { expected(skipped.copy(payload = null)) }
        assertThrows(IllegalArgumentException::class.java) {
            expected(completed.copy(payload = completed.payload!!.replace("\"completed\"", "\"moved\"")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            expected(completed.copy(payload = completed.payload!!.replace("\"2026-12-18T16:11:00\"", "null")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            expected(completed.copy(payload = completed.payload!!.replace("2026-12-17T08:00:00", "2025-12-17T08:00:00")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            expected(skipped.copy(payload = skipped.payload!!.replace("\"effectiveLocal\":null", "\"effectiveLocal\":\"2026-12-17T14:00:00\"")))
        }
        assertThrows(IllegalArgumentException::class.java) { expected(skipped, space.uppercase()) }
        assertThrows(IllegalArgumentException::class.java) { expected(skipped, "1-1-1-1-1") }
        assertThrows(IllegalArgumentException::class.java) {
            HistoryCorrectionWireV1.forAcceptedHead(space, ReminderSyncCollections.REMINDERS, skipped)
        }
        assertThrows(IllegalArgumentException::class.java) {
            expected(skipped.copy(revision = SyncRevision(17, "bad\uD800")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            expected(skipped.copy(revision = SyncRevision(17, "bad\uDC00")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            expected(completed.copy(payload = completed.payload!!.replace("\"baseDevice\":\"device-a\"", """"baseDevice":"\ud800"""")))
        }
    }

    @Test fun standaloneProjectionPreservesTerminalHeadAndObjectAcrossReaders() {
        val objects = mutableMapOf<String, ByteArray>()
        val otherSpace = "22345678-1234-4123-8123-123456789abc"

        fun createOnly(proposal: SyncChange): Boolean {
            val canonical = expected(proposal)
            val bytes = canonical.bytes()
            val existing = objects.putIfAbsent(canonical.name, bytes) ?: bytes
            return canonical.matches(canonical.name, existing)
        }

        // Read projection, not scheduler or transport composition.
        fun result(head: SyncChange, original: String, bound: String = space,
                   pending: Boolean = false, conflict: Boolean = false, modern: Boolean = true): String {
            if (!modern || bound != space || pending || conflict) return original
            val canonical = expected(head)
            val bytes = objects[canonical.name] ?: return original
            return if (canonical.matches(canonical.name, bytes)) "cancelled" else original
        }

        val reordered = skipped.copy(payload =
            """{"changedLocal":"2026-12-17T09:10:00","effectiveLocal":null,"state":"skipped","originalSlot":"2026-12-17T08:00:00","seriesId":"series-7","id":"$id"}""")
        assertTrue(createOnly(skipped))
        assertTrue(createOnly(reordered))
        assertEquals(1, objects.size)
        assertEquals("cancelled", result(skipped, "skipped"))
        assertEquals("skipped", result(skipped, "skipped", modern = false))
        assertEquals("completed", result(completed, "completed"))
        assertEquals("skipped", result(skipped, "skipped", bound = otherSpace))
        assertEquals("skipped", result(skipped, "skipped", pending = true))
        assertEquals("skipped", result(skipped, "skipped", conflict = true))
        val key = expected(skipped).name
        val foreign = expected(completed).bytes()
        objects[key] = foreign
        assertFalse(createOnly(skipped))
        assertEquals("skipped", result(skipped, "skipped"))
        assertArrayEquals(foreign, objects[key])
    }
}

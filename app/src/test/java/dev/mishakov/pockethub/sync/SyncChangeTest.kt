package dev.mishakov.pockethub.sync

import org.junit.Assert.*
import org.junit.Test

class SyncChangeTest {
    private val original = SyncChange("r", SyncRevision(1, "a"), "payload")

    @Test fun duplicateIsIdentical() {
        assertEquals(ChangeRelation.IDENTICAL, original.copy().relationTo(original))
    }

    @Test fun deletionIsVersioned() {
        val deletion = original.copy(revision = SyncRevision(2, "a"), payload = null)
        assertTrue(deletion.isDeletion)
        assertEquals(ChangeRelation.NEWER, deletion.relationTo(original))
        assertEquals(ChangeRelation.OLDER, original.relationTo(deletion))
    }

    @Test fun seriesTombstoneOverridesHigherCounterButNotOccurrence() {
        val removal = original.copy(payload = null)
        val later = original.copy(revision = SyncRevision(10, "b"))
        assertEquals(ChangeRelation.NEWER, removal.seriesRelationTo(later))
        assertEquals(ChangeRelation.OLDER, later.seriesRelationTo(removal))
        assertEquals(ChangeRelation.NEWER, later.relationTo(removal))
        assertEquals(ChangeRelation.INCONSISTENT, removal.seriesRelationTo(original))
    }

    @Test fun sameRevisionDifferentPayloadIsInconsistent() {
        assertEquals(ChangeRelation.INCONSISTENT, original.copy(payload = "other").relationTo(original))
    }

    @Test(expected = IllegalArgumentException::class)
    fun unrelatedRecordsCannotBeCompared() {
        original.copy(recordId = "other").relationTo(original)
    }
}

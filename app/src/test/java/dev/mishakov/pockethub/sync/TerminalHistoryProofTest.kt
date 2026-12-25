package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.sync.transport.compactReminderRecords
import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TerminalHistoryProofTest {
    private val today = LocalDate.of(2032,4,10)
    private val past = today.minusDays(1).atTime(9,0)
    private val epoch = "11111111-1111-4111-8111-111111111111"
    private val collection = ReminderSyncCollections.OCCURRENCES

    private fun action(slot: LocalDateTime = past, id: String = "synthetic-series", state: String = "skipped",
        effective: String? = if (state == "completed") ReminderDates.formatStorage(slot) else null, generation: String? = null, baseCounter: Long? = 17L, baseDevice: String? = "origin",
        changed: LocalDateTime = slot.plusMinutes(4)): ReminderOccurrenceEntity =
        ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(id,slot,generation),id,ReminderDates.formatStorage(slot),
            state,effective,baseCounter=baseCounter,baseDevice=baseDevice,changedLocal=ReminderDates.formatStorage(changed),
            scheduleEpoch=generation)

    private fun wire(a: ReminderOccurrenceEntity, counter: Long, author: String): SyncEnvelope =
        SyncEnvelope(collection,SyncChange(a.id,SyncRevision(counter,author),ReminderOccurrenceCodec.encode(a),
            if(a.scheduleEpoch == null) 1 else 2))
    private fun row(e: SyncEnvelope) = SyncRecordEntity(e.collection,e.change.recordId,e.revision.counter,
        e.revision.deviceId,e.change.payload,e.change.schemaVersion)
    private fun covers(old: SyncEnvelope, entries: List<SyncEnvelope>, guard: HistoryProtection = HistoryProtection()) =
        snapshotCoversHistory(row(old),entries,guard,today)

    @Test fun equivalentTerminalHistoryRequiresStrictCounterExactStateGenerationBaseAndPast() {
        for (source in listOf(action(),action(baseCounter=null,baseDevice=null),action(generation=epoch),
                action(state="completed"))) {
            val old = wire(source,40,"first")
            val newer = wire(source.copy(changedLocal=ReminderDates.formatStorage(past.plusMinutes(8))),50,"second")
            assertTrue(equivalentTerminalHistoryCovered(old,listOf(newer),today))
            assertTrue(covers(old,listOf(newer)))
            assertFalse(covers(old,listOf(newer.copy(change=newer.change.copy(revision=SyncRevision(40,"second"))))))
            assertFalse(covers(old,listOf(newer.copy(change=newer.change.copy(revision=SyncRevision(39,"second"))))))
            assertFalse(covers(old,listOf(wire(source.copy(baseCounter=18L,baseDevice="other"),50,"second"))))
            val changedState=if(source.state=="skipped") "completed" else "skipped"
            val distinct=source.copy(state=changedState,effectiveLocal=if(changedState=="completed") source.originalSlot else null)
            assertFalse(covers(old,listOf(wire(distinct,50,"second"))))
            if(source.state=="completed") {
                val changedEffective=source.copy(effectiveLocal=ReminderDates.formatStorage(past.plusHours(1)))
                assertFalse(covers(old,listOf(wire(changedEffective,50,"second"))))
                val futureEffective=source.copy(effectiveLocal=ReminderDates.formatStorage(today.plusDays(1).atTime(9,0)))
                assertFalse(covers(wire(futureEffective,40,"first"),listOf(wire(futureEffective,50,"second"))))
            }
            val moved = source.copy(state="moved",effectiveLocal=ReminderDates.formatStorage(today.atTime(10,0)))
            assertFalse(covers(old,listOf(wire(moved,50,"second"))))
            assertFalse(covers(old,listOf(newer),HistoryProtection(occurrenceIds=setOf(source.id))))
            assertFalse(covers(old,listOf(newer),HistoryProtection(seriesIds=setOf(source.seriesId))))
            val incompatible = wire(distinct,51,"third")
            assertFalse(covers(old,listOf(newer,incompatible)))
            val tied = wire(distinct,50,"third")
            assertFalse(covers(old,listOf(newer,tied)))
            assertTrue(covers(old,listOf(newer,wire(source.copy(changedLocal=ReminderDates.formatStorage(past.plusMinutes(9))),50,"third"))))
            assertFalse(equivalentTerminalHistoryCovered(old,listOf(wire(source,50,"first")),today))
            assertTrue(covers(old,listOf(wire(source,50,"first")),HistoryProtection(occurrenceIds=setOf(source.id))))
        }
        val current = action(slot=today.atTime(9,0))
        assertFalse(covers(wire(current,40,"first"),listOf(wire(current,50,"second"))))
        val future = action(slot=today.plusDays(1).atTime(9,0))
        assertFalse(covers(wire(future,40,"first"),listOf(wire(future,50,"second"))))
        val active = action(state="moved",effective=ReminderDates.formatStorage(past.plusHours(1)))
        assertFalse(covers(wire(active,40,"first"),listOf(wire(active,50,"second"))))
        val old = wire(action(),40,"first")
        val changedEpoch = wire(action(generation=epoch),50,"second")
        assertFalse(covers(old,listOf(changedEpoch)))
    }

    @Test fun tombstonesSameAuthorAndWholeSlotRetirementStaySeparateFromEquivalence() {
        val old = wire(action(),40,"first")
        val tombstone = SyncEnvelope(collection,SyncChange(old.change.recordId,SyncRevision(50,"second"),null))
        assertFalse(covers(old,listOf(tombstone)))
        val sameAuthorTombstone=tombstone.copy(change=tombstone.change.copy(revision=SyncRevision(50,"first")))
        assertTrue(covers(old,listOf(sameAuthorTombstone)))
        assertFalse(equivalentTerminalHistoryCovered(old,listOf(tombstone),today))
        // A legitimate explicit reschedule tombstone retains both author
        // revisions in compaction, so the acknowledged older action remains exact.
        val root=ReminderEntity("synthetic-series","Тест",ReminderDates.formatStorage(past.minusDays(3)),"daily",true,null,null)
        val rootEnvelope=SyncEnvelope(ReminderSyncCollections.REMINDERS,SyncChange(root.id,SyncRevision(10,"root"),ReminderSyncCodec.encode(root)))
        val retained=compactReminderRecords(listOf(rootEnvelope,old,tombstone),today)
        assertTrue(old in retained && tombstone in retained)
        assertFalse(covers(old,listOf(tombstone.copy(change=tombstone.change.copy(revision=SyncRevision(39,"second"))))))
        val rootDeletion=SyncEnvelope(ReminderSyncCollections.REMINDERS,SyncChange("synthetic-series",SyncRevision(51,"root"),null))
        assertTrue(covers(old,listOf(rootDeletion)))
        val earlier=wire(action(slot=past.minusDays(1)),35,"first")
        assertTrue(covers(earlier,listOf(old)))
        // The later closure cannot mask an incompatible revision of the
        // SAME older slot when the older slot remains in an inventory.
        assertFalse(covers(earlier,listOf(old,wire(action(slot=past.minusDays(1),state="completed"),45,"second"))))
    }

    @Test fun pendingSameSlotAndRootCannotBeUsedAsNewHistoryProof() {
        val a=action(); val old=wire(a,40,"first"); val peer=wire(a,50,"second")
        val pendingSlot = SyncOutboxEntity("local",51,collection,a.id,ReminderOccurrenceCodec.encode(a),1)
        val pendingSeries = SyncOutboxEntity("local",52,ReminderSyncCollections.REMINDERS,a.seriesId,null,1)
        val sibling=action(slot=past.minusDays(1))
        val pendingSibling=SyncOutboxEntity("local",53,collection,sibling.id,ReminderOccurrenceCodec.encode(sibling),1)
        for (pending in listOf(pendingSlot,pendingSeries,pendingSibling))
            assertFalse(covers(old,listOf(peer),HistoryProtection().includingPending(listOf(pending))))
        assertTrue(covers(old,listOf(peer)))
    }

    @Test fun typedHistoryDiagnosticIsSafeAndNotRetriedAsNetwork() {
        val error = IncompleteCloudHistory()
        assertEquals(HISTORY_INCOMPLETE_MESSAGE,syncErrorMessage(error))
        assertFalse(SyncHealth.retryable(error))
        val app=RuntimeEnvironment.getApplication()
        val prefs=SyncHealth.prefs(app)
        prefs.edit().clear().commit()
        try {
            SyncHealth.failed(app,error,dev.mishakov.pockethub.notifications.DeliveryStage.MERGE,now=1500000000L)
            assertEquals(HISTORY_INCOMPLETE_CODE,prefs.getString(SyncHealth.ERROR_CODE,null))
            assertEquals(HISTORY_INCOMPLETE_MESSAGE,SyncHealth.failureDescription(prefs.all))
            assertEquals(0L,prefs.getLong(SyncHealth.RETRY_AT,-1))
        } finally { prefs.edit().clear().commit() }
    }
}

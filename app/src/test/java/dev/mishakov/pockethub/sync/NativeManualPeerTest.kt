package dev.mishakov.pockethub.sync

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.sync.transport.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
class NativeManualPeerTest {
    @Test fun windowsResolutionSnapshotsConvergeWithExactRecoverySemantics() = runBlocking<Unit> {
        val source = File(requireNotNull(System.getenv("REM002_MANUAL_PEER")))
        for (scenario in listOf("restore","detached")) {
            val files = requireNotNull(File(source,scenario).listFiles()).filter { it.name.startsWith("ph2-") }
            assertTrue(files.isNotEmpty())
            val inventory = linkedMapOf<SyncRevision,SyncEnvelope>()
            for (file in files) {
                val raw=file.readText(Charsets.UTF_8)
                assertTrue(file.name.endsWith("-"+historyDigest(raw)+".json"))
                val space=JSONObject(raw).getString("space")
                val snapshot=ReminderSnapshot.decode(space,file.name,raw)
                for (row in snapshot.records) {
                    val previous=inventory.put(row.revision,row)
                    assertTrue(previous==null||previous==row)
                }
            }
            val roots=inventory.values.filter { it.collection==ReminderSyncCollections.REMINDERS }.groupBy { it.change.recordId }
                .mapValues { (_,rows) -> SeriesFieldMerge.merge(rows.map { it.change }).change }
            val slots=inventory.values.filter { it.collection==ReminderSyncCollections.OCCURRENCES }.groupBy { it.change.recordId }
                .mapValues { (_,rows) -> rows.winningEnvelope().change }
            val successor=roots.values.single { it.payload!=null && it.recordId.startsWith(if(scenario=="restore") "restore-" else "restore-slot-") }
            val item=ReminderSyncCodec.decode(successor.recordId,requireNotNull(successor.payload),successor.schemaVersion)
            if(scenario=="restore") {
                val old=roots.values.single { it.isDeletion && successor.recordId=="restore-"+historyDigest("reminder-conflict-restore-v1\n"+it.recordId) }
                assertTrue(old.isDeletion)
            } else {
                val old=slots.values.single { successor.recordId=="restore-slot-"+historyDigest("reminder-conflict-restore-slot-v1\n"+it.recordId) }
                val closed=ReminderOccurrenceCodec.decode(old.recordId,requireNotNull(old.payload),old.schemaVersion)
                assertEquals(OccurrenceState.SKIPPED,closed.stateValue())
                val originalParent=roots.getValue(closed.seriesId)
                assertNotNull(originalParent.payload)
                assertEquals("once",item.repeat)
                val newSlot=slots.values.single { row -> row.payload?.let { ReminderOccurrenceCodec.decode(row.recordId,it,row.schemaVersion).seriesId==item.id }==true }
                val selected=ReminderOccurrenceCodec.decode(newSlot.recordId,requireNotNull(newSlot.payload),newSlot.schemaVersion)
                assertEquals(item.dueLocal,selected.originalSlot)
                assertEquals(item.dueLocal,selected.effectiveLocal)
                assertTrue(selected.stateValue()!!.isDeliverable)
                assertEquals(ReminderOccurrenceIdentity.id(item.id,requireNotNull(selected.originalDateTime()),item.scheduleEpoch),selected.id)
            }
            val db=Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(),ReminderDatabase::class.java).build()
            try {
                val store=ReminderSyncStore(db)
                val changes=inventory.values.filter { it.collection==ReminderSyncCollections.REMINDERS }.map { it.change }
                val actions=slots.values.toList()
                val first=store.applyBatch(changes,actions,inventory=inventory)
                assertTrue(first.applied.conflicts.isEmpty())
                val installed=requireNotNull(db.reminderDao().getById(successor.recordId))
                assertEquals(item.title,installed.title)
                assertEquals(item.dueLocal,installed.dueLocal)
                assertFalse(installed.syncLocalOnly)
                if(scenario=="restore") {
                    val old=roots.values.single { it.isDeletion && successor.recordId=="restore-"+historyDigest("reminder-conflict-restore-v1\n"+it.recordId) }
                    assertNull(db.reminderDao().getById(old.recordId))
                    assertTrue(db.occurrenceDao().getForSeries(old.recordId).isEmpty())
                } else {
                    val selected=db.occurrenceDao().getForSeries(item.id).single()
                    assertEquals(item.dueLocal,selected.effectiveLocal)
                    assertTrue(selected.stateValue()!!.isDeliverable)
                    if (!requireNotNull(selected.effectiveDateTime()).isAfter(LocalDateTime.now())) assertEquals(item.dueLocal,selected.deliveredLocal)
                }
                val before=db.reminderDao().getAllForBackup().map{it.id}.toSet()
                val second=store.applyBatch(changes,actions,inventory=inventory)
                assertTrue(second.applied.conflicts.isEmpty())
                assertEquals(before,db.reminderDao().getAllForBackup().map{it.id}.toSet())
                assertEquals(1,db.reminderDao().getAllForBackup().count{it.id==successor.recordId})
                assertEquals(0L,db.syncDao().outboxSize())
            } finally { db.close() }
            println("PASS Android applied Windows-native $scenario exactly without duplicate or stale alert")
        }
    }
}

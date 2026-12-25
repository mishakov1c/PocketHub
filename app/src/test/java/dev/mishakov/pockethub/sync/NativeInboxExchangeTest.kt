package dev.mishakov.pockethub.sync
import dev.mishakov.pockethub.sync.transport.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
class NativeInboxExchangeTest {
    private fun fixture(name: String)=requireNotNull(javaClass.classLoader?.getResourceAsStream(if(name=="manifest.json") "rem002-native/manifest.json" else "inbox-wire/$name")).bufferedReader(Charsets.UTF_8).use{it.readText()}
    private val manifest get()=JSONObject(fixture("manifest.json"))
    private val space get()=manifest.getString("space")
    private fun golden(key:String):ReminderSnapshot {
        val name=manifest.getJSONObject("snapshots").getString(key)
        return ReminderSnapshot.decode(space,name,fixture(name))
    }
    private fun record(key:String):SyncEnvelope {
        val json=manifest.getJSONObject("records").getJSONObject(key)
        val revision=SyncRevision(json.getLong("counter"),json.getString("deviceId"))
        return SyncWire.decode(SyncWire.name(revision),json.toString(),allowSchema2=true)
    }
    private fun edit(prior:String,counter:Long,title:String?=null,rank:Long?=null):SyncEnvelope {
        val old=record(prior)
        val item=ReminderSyncCodec.decode(old.change.recordId,requireNotNull(old.change.payload),old.change.schemaVersion)
        val altered=item.copy(title=title?:item.title,inboxRank=rank?:item.inboxRank)
        val change=SyncChange(item.id,SyncRevision(counter,"device-B"),ReminderSyncCodec.encode(altered),2)
        return old.copy(change=SeriesFieldMerge.stamp(change,old.change))
    }
    private fun emit(output:File,scenario:String,rows:List<SyncEnvelope>){
        val snapshot=ReminderSnapshot(space,"device-B",4,rows,rows.groupBy{it.revision.deviceId}.mapValues{(_,v)->v.maxOf{it.revision.counter}},golden("activeB").gate)
        val raw=snapshot.encode();val name=snapshot.key(raw).name
        File(output,scenario).apply{mkdirs()}.resolve(name).writeText(raw,Charsets.UTF_8)
        println("NATIVE|$scenario|$name|$raw")
    }
    private fun native(dir:File,scenario:String):ReminderSnapshot {
        val file=File(dir,scenario).listFiles()!!.single{it.name.startsWith("ph2-")}
        return ReminderSnapshot.decode(space,file.name,file.readText(Charsets.UTF_8))
    }
    private fun merge(output:File,peer:File,scenario:String):SyncChange {
        val mine=native(output,scenario); val other=native(peer,scenario)
        assertEquals("device-A",other.writer);assertEquals(4L,other.seq)
        assertEquals(mine.gate?.id,other.gate?.id);assertEquals("active",other.gate?.phase);assertFalse(other.gate!!.ready)
        val controlPrepare=golden("prepare");val controlActive=golden("active")
        val all=listOf(controlPrepare,controlActive,mine,other).map { snapshot ->
            val key=when(snapshot.writer) {
                "device-A" -> SnapshotKey.parse(File(peer,scenario).listFiles()!!.single{it.name.startsWith("ph2-")}.name)
                "device-B" -> SnapshotKey.parse(File(output,scenario).listFiles()!!.single{it.name.startsWith("ph2-")}.name)
                else -> SnapshotKey.parse(manifest.getJSONObject("snapshots").getString(if(snapshot.seq==1L)"prepare" else "active"))
            }
            key to snapshot
        }
        assertTrue(validateInboxInventory(space,all).activePhase)
        if(scenario=="rank") { val staleName=manifest.getJSONObject("snapshots").getString("staleV2C"); assertTrue(runCatching{validateInboxInventory(space,all+(SnapshotKey.parse(staleName) to ReminderSnapshot.decode(space,staleName,fixture(staleName))))}.isFailure) }
        val revisions=linkedMapOf<SyncRevision,SyncEnvelope>()
        for(row in mine.records+other.records){
            val previous=revisions.put(row.revision,row)
            assertTrue(previous==null||previous==row)
        }
        return SeriesFieldMerge.merge(revisions.values.filter{it.collection==ReminderSyncCollections.REMINDERS}.map{it.change}).change
    }
    @Test fun nativeSnapshots(){
        val output=File(requireNotNull(System.getenv("REM002_NATIVE_OUTPUT")));output.mkdirs()
        emit(output,"rank",listOf(record("inbox"),edit("inbox",21,rank=-2048)))
        emit(output,"epoch",listOf(record("staleRank"),edit("staleRank",25,rank=9000)))
        emit(output,"delete",listOf(edit("staleLive",31,title="Старая запись МП")))
        emit(output,"replan",listOf(record("planned"),record("oldOccurrence")))
        println("PASS Android native emit 4 scenarios")
        val peer=System.getenv("REM002_NATIVE_PEER")?.let(::File)
        if(peer!=null&&peer.isDirectory){
            val rank=merge(output,peer,"rank").let{ReminderSyncCodec.decode(it.recordId,requireNotNull(it.payload))}
            assertEquals("Позвонить с ПК",rank.title);assertEquals(-2048L,rank.inboxRank);assertEquals("00000000-0000-4000-8000-000000000011",rank.scheduleEpoch)
            val epoch=merge(output,peer,"epoch").let{ReminderSyncCodec.decode(it.recordId,requireNotNull(it.payload))}
            assertEquals(2048L,epoch.inboxRank);assertEquals("00000000-0000-4000-8000-000000000013",epoch.scheduleEpoch)
            assertTrue(merge(output,peer,"delete").isDeletion)
            val plan=merge(output,peer,"replan").let{ReminderSyncCodec.decode(it.recordId,requireNotNull(it.payload))}
            assertEquals(record("inbox").change.recordId,plan.id);assertEquals("00000000-0000-4000-8000-000000000014",plan.scheduleEpoch)
            val exp=manifest.getJSONObject("mergeExpectations").getJSONObject("sameSlotNewEpoch")
            val due=java.time.LocalDateTime.parse(exp.getString("originalSlot"))
            assertEquals(exp.getString("newId"),dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(plan.id,due,plan.scheduleEpoch))
            println("PASS Android consumed exact Windows-native snapshots: active inventory, immutable revision bytes, rank/title, stale epoch, tombstone, same root replan")
        }
    }
}

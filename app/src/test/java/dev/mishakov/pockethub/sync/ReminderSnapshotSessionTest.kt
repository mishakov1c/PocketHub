package dev.mishakov.pockethub.sync

import androidx.room.Room
import androidx.room.withTransaction
import dev.mishakov.pockethub.data.BackupConflict
import dev.mishakov.pockethub.data.PocketHubBackup
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.ui.EditorDraft
import dev.mishakov.pockethub.sync.transport.*
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderSnapshotSessionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val legacyIdentity = SyncSpaceIdentity("11111111-1111-4111-8111-111111111111")
    private val item = ReminderEntity("book", "Книга", "2032-04-10T09:00:00", "daily", true, null, null)
    private val databases = mutableMapOf<ReminderDatabase, File>()
    private fun database(file: String? = null) = (
        if (file == null) Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java)
        else Room.databaseBuilder(app, ReminderDatabase::class.java, file)
    ).build().also { databases[it] = File(app.cacheDir, UUID.randomUUID().toString()) }

    @After fun tearDown() = databases.keys.forEach { it.close() }

    // The adapters run in full. Only their HTTP requests are simulated.
    private inner class Cloud(provider: SyncProvider = SyncProvider.WEBDAV) : SyncHttp {
        val files = linkedMapOf<String,String>()
        val snapshots get() = files.filterKeys(SnapshotKey::allows)
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val timeouts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        var receiptTimeout: String? = null
        var permanentTimeout: String? = null
        var forbidLegacy = false
        var loseReceipt = false
        var afterPut: (() -> Unit)? = null
        var afterGet: ((String) -> Unit)? = null
        var afterGetSuspending: (suspend (String) -> Unit)? = null
        var failBeforePut = false
        var failRetire = false
        var hide: String? = null
        var corruptRead = false
        var transientLegacyName: String? = null
        var hasChild = false
        private val config = SyncConfig(provider, when(provider) {
            SyncProvider.YANDEX -> "disk:/test"
            SyncProvider.MAIL -> "test"
            else -> "https://dav.example.org/test/"
        }, "tester", "test-value")

        private fun root(): ImmutableObjectStore = if (config.provider == SyncProvider.YANDEX)
            YandexDiskObjectStore(config.folder, config.password, this)
        else WebDavObjectStore(config.provider.folderUrl(config.folder), config.username, config.password, this)

        fun snapshotSessionForProof(db: ReminderDatabase) =
            SnapshotSession(db,root(),snapshotDirectory(config,this),databases.getValue(db),false,{})
        fun session(db: ReminderDatabase, migrate: Boolean = false, legacy: Boolean = false): BoundReminderSyncSession {
            val root = root()
            return BoundReminderSyncSession(db, root, snapshots = if (legacy) null else
                SnapshotSession(db, root, snapshotDirectory(config, this), databases.getValue(db), migrate, {}))
        }

        fun automaticClient(db: ReminderDatabase): ReminderCloudSync =
            ReminderCloudSync(app,db,configSource=object: SyncConfigSource {
                override fun load()=config
                override fun save(config: SyncConfig) {}
                override fun clear() {}
            },snapshotFactory={ snapshotDirectory(it,this) },storeFactory={ root() })

        suspend fun migrateWithProductionRetries(db: ReminderDatabase) =
            ReminderCloudSync(app, db, snapshotFactory = { snapshotDirectory(it, this) },
                storeFactory = { root() }).synchronize(config, migrate = true)

        fun oldSpace(marker: Boolean = true, duplicate: SyncEnvelope? = null): List<String> {
            if (marker) files[SyncSpaceIdentity.OBJECT_NAME] = legacyIdentity.encode()
            return (1..505).map { number ->
                val row = if (number == 505 && duplicate != null) duplicate else
                    SyncEnvelope(ReminderSyncCollections.REMINDERS,
                        SyncChange(item.id, SyncRevision(number.toLong(), "old"),
                            ReminderSyncCodec.encode(item.copy(title = "Книга $number"))))
                SyncWire.name(row.revision).also { files[it] = SyncWire.encode(row) }
            }
        }

        fun interruptEvery101(names: List<String>) {
            calls.clear()
            names.forEachIndexed { index, name -> if ((index + 1) % 101 == 0) timeouts.add(name) }
        }

        fun assertSinglePass(names: List<String>, verified: String? = null) {
            val reads = calls.groupingBy { it }.eachCount()
            assertTrue(timeouts.isEmpty())
            names.forEachIndexed { index, name ->
                val inventoryReads = if ((index + 1) % 101 == 0) 2 else 1
                val receiptReads = if (name == verified) 2 else 0
                assertEquals("GET #${index + 1}", inventoryReads + receiptReads, reads["GET $name"])
            }
            assertFalse(calls.any { "ph1-" in it && !it.startsWith("GET ") })
        }

        suspend fun connect(db: ReminderDatabase, legacy: Boolean = false) {
            val client = session(db, legacy = legacy)
            val preview = client.prepareFirstSync()
            assertTrue(preview.merge.conflicts.isEmpty())
            assertTrue(client.confirmFirstSync(preview).complete)
        }

        override suspend fun request(method: String, url: HttpUrl, authorization: String?,
            headers: Map<String, String>, body: String?, contentType: String): SyncHttpResponse {
            val path = (url.queryParameter("path") ?: url.encodedPath).removeSuffix("/")
            val name = path.substringAfterLast('/')
            val child = path.endsWith("reminders-v2")
            val folder = child || name == "test"
            val yandex = url.host == "cloud-api.yandex.net"
            calls.add("$method $name")
            if (forbidLegacy && SyncWire.isChangeName(name)) error("v1 access after cutover")
            if (url.host == "mock.yandex.net") assertNull(authorization)
            if (yandex && !folder && method == "GET") {
                val verb = if (url.encodedPath.endsWith("upload")) "PUT" else "GET"
                if (verb == "PUT") assertEquals("false", url.queryParameter("overwrite"))
                return SyncHttpResponse(200, """{"method":"$verb","templated":false,"href":"https://mock.yandex.net/$name"}""")
            }
            if (folder) {
                if (method == "MKCOL" || method == "PUT") {
                    require(child)
                    hasChild = true
                    return SyncHttpResponse(201,"")
                }
                if (child && !hasChild) return SyncHttpResponse(404,"")
                val names = files.keys.filter { SnapshotKey.allows(it) == child && it != hide }
                if (yandex) {
                    val data = JSONArray()
                    names.forEach { data.put(JSONObject().put("name",it).put("type","file")) }
                    return SyncHttpResponse(200, """{"type":"dir","_embedded":{"offset":0,"total":${names.size},"items":$data}}""")
                }
                require(method == "PROPFIND")
                fun entry(key: String, kind: String = "") =
                    """<d:response><d:href>$path/$key</d:href><d:propstat><d:prop><d:resourcetype>$kind</d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
                val rows = entry("","<d:collection/>") + names.joinToString("") { entry(it) }
                return SyncHttpResponse(207, """<d:multistatus xmlns:d="DAV:">$rows</d:multistatus>""")
            }
            return when (method) {
                "PUT" -> {
                    if (failBeforePut) throw IOException("timeout")
                    if (url.host != "mock.yandex.net") assertEquals("*", headers["If-None-Match"])
                    require(files.putIfAbsent(name,requireNotNull(body)) == null)
                    afterPut?.also { afterPut = null }?.invoke()
                    if (loseReceipt) throw IOException("after commit")
                    SyncHttpResponse(201,"")
                }
                "GET" -> {
                    if (name == permanentTimeout || timeouts.remove(name))
                        throw java.net.SocketTimeoutException("Cloud request timed out")
                    if (name == receiptTimeout && headers["Cache-Control"] == "no-cache") {
                        receiptTimeout = null
                        throw java.net.SocketTimeoutException("Receipt timed out")
                    }
                    if (name == transientLegacyName) {
                        transientLegacyName = null
                        throw java.net.SocketTimeoutException("Cloud request timed out")
                    }
                    SyncHttpResponse(200, files.getValue(name) +
                        if (corruptRead && SnapshotKey.allows(name)) "x" else "").also { afterGet?.invoke(name); afterGetSuspending?.invoke(name) }
                }
                "DELETE" -> {
                    require(SnapshotKey.allows(name))
                    if (failRetire) throw IOException("cleanup")
                    files.remove(name)
                    SyncHttpResponse(204,"")
                }
                else -> error(method)
            }
        }
    }

    // A synthetic representation of the old terminal queue left by schedule
    // edits/compaction. Two peer heads and the local authored snapshot are real
    // v2 objects, not mocked journal receipts. No user data is used.
    private data class RetireFixture(val root: ReminderEntity,
        val later: dev.mishakov.pockethub.data.ReminderOccurrenceEntity,
        val covered: SyncEnvelope, val missingHead: String?)

    private fun oldSkip(root: ReminderEntity, day: java.time.LocalDateTime) =
        dev.mishakov.pockethub.data.ReminderOccurrenceEntity(
            id = dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(root.id, day),
            seriesId = root.id, originalSlot = ReminderDates.formatStorage(day), state = "skipped")

    private suspend fun seedRetirement(
        cloud: Cloud, db: ReminderDatabase, incompleteLater: Boolean = false, withBase: Boolean = false
    ): RetireFixture {
        val anchor = java.time.LocalDate.now().minusDays(10).atTime(8,0)
        val root = item.copy(dueLocal = ReminderDates.formatStorage(anchor))
        val later = oldSkip(root,anchor.plusDays(8)).let {
            if (withBase) it.copy(baseCounter=17L,baseDevice="origin",changedLocal=ReminderDates.formatStorage(anchor.plusDays(8).plusHours(2))) else it
        }
        val rootEnvelope = SyncEnvelope(ReminderSyncCollections.REMINDERS,
            SyncChange(root.id,SyncRevision(10,"peer-a"),ReminderSyncCodec.encode(root)))
        val covered = SyncEnvelope(ReminderSyncCollections.OCCURRENCES,
            SyncChange(later.id,SyncRevision(50,"peer-b"),ReminderOccurrenceCodec.encode(later)))
        val space = legacyIdentity.id
        cloud.files[SyncSpaceIdentity.OBJECT_NAME] = legacyIdentity.encode()
        var missing: String? = null
        for (writer in listOf("peer-a","peer-b")) {
            val rows = if (incompleteLater && writer == "peer-b") listOf(rootEnvelope) else listOf(rootEnvelope,covered)
            val snap = ReminderSnapshot(space,writer,1,rows,mapOf("peer-a" to 10L,"peer-b" to 50L))
            val raw = snap.encode()
            val name = snap.key(raw).name
            cloud.files[name] = raw
            if (writer == "peer-b") missing = name
        }
        cloud.hasChild = true
        cloud.connect(db)
        assertEquals(root,db.reminderDao().getById(root.id))
        assertEquals(0L,db.syncDao().outboxSize())
        return RetireFixture(root,later,covered,missing)
    }

    private suspend fun queueOrphan(db: ReminderDatabase, item: dev.mishakov.pockethub.data.ReminderOccurrenceEntity): SyncOutboxEntity {
        val change = SyncJournal(db).recordLocal(ReminderSyncCollections.OCCURRENCES,item.id) {
            ReminderOccurrenceCodec.encode(item)
        }
        return db.syncDao().pending(Int.MAX_VALUE).single { it.counter == change.revision.counter }
    }

    private data class DeletedQueueFixture(
        val root: ReminderEntity, val tombstone: SyncRecordEntity, val stale: List<SyncOutboxEntity>,
        val peerHead: String
    )

    // Recreate a residue left by previous compaction, not a live user database:
    // real accepted root deletion plus old exact outbox rows/baselines that
    // should already have been retired. Both devices exchange through the
    // production snapshot adapter and database transactions.
    private suspend fun seedDeletedQueue(cloud: Cloud, db: ReminderDatabase, peer: ReminderDatabase,
        modern: Boolean = false): DeletedQueueFixture {
        db.syncDao().saveClock(SyncClockEntity(deviceId="70100000-0000-4000-8000-000000000001",counter=0))
        peer.syncDao().saveClock(SyncClockEntity(deviceId="70100000-0000-4000-8000-000000000002",counter=0))
        cloud.files[SyncSpaceIdentity.OBJECT_NAME]=legacyIdentity.encode()
        cloud.connect(db); cloud.connect(peer)
        if (modern) activatePair(cloud,db,peer)
        val anchor=java.time.LocalDateTime.parse("2026-12-01T09:00:00")
        val epoch=if(modern) "70100000-0000-4000-8000-000000000003" else null
        val root=item.copy(id="sync-deleted-residue",dueLocal=ReminderDates.formatStorage(anchor),scheduleEpoch=epoch)
        ReminderRepository(db).save(root)
        assertTrue(cloud.session(db).synchronize().complete)
        assertTrue(cloud.session(peer).synchronize().complete)
        val actions=(0..1).map { offset ->
            val original=anchor.plusDays(offset.toLong())
            oldSkip(root,original).copy(
                id=dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(root.id,original,epoch),
                scheduleEpoch=epoch,state=if(offset==0) "skipped" else "completed",
                effectiveLocal=if(offset==0) null else ReminderDates.formatStorage(original))
        }
        val stale=actions.map { queueOrphan(db,it) }
        ReminderRepository(db).delete(root.id)
        // No explicit child tombstone exists because these were historical
        // orphan rows, not projected occurrences. Upload the deletion first;
        // the partial result must schedule an ordinary retry, then next
        // verified inventory proves the two exact queued terminal writes.
        if (!modern) {
            val prefs=SyncHealth.prefs(app)
            prefs.edit().clear().putBoolean(SyncHealth.AUTO,true).commit()
            try {
                val automatic=cloud.automaticClient(db)
                assertTrue("Job requests automatic retry for remaining terminal rows",
                    ReminderSyncJob.runPass(app,ReminderSyncJob.PENDING,automatic))
                assertEquals(stale,db.syncDao().pending(Int.MAX_VALUE))
                assertFalse("Next job settles them without user intervention",
                    ReminderSyncJob.runPass(app,ReminderSyncJob.PENDING,automatic))
            } finally { prefs.edit().clear().commit() }
        } else {
            val first=cloud.session(db).synchronize()
            assertTrue(first.morePending)
            assertEquals(1,first.uploaded)
            assertEquals(stale,db.syncDao().pending(Int.MAX_VALUE))
            assertTrue(cloud.session(db).synchronize().complete)
        }
        assertTrue(cloud.session(peer).synchronize().complete)
        val tombstone=requireNotNull(db.syncDao().record(ReminderSyncCollections.REMINDERS,root.id))
        assertNull(tombstone.payload)
        assertTrue(stale.all { it.counter<tombstone.counter && it.deviceId==tombstone.deviceId })
        assertEquals(0L,db.syncDao().outboxSize())
        assertNull(peer.reminderDao().getById(root.id))
        assertTrue(peer.occurrenceDao().getForSeries(root.id).isEmpty())
        for(row in stale) {
            db.syncDao().enqueue(row)
            db.syncDao().saveRecord(SyncRecordEntity(row.collection,row.recordId,row.counter,row.deviceId,row.payload,row.schemaVersion))
        }
        val peerHead=cloud.snapshots.entries.single { (name,raw) ->
            ReminderSnapshot.decode(legacyIdentity.id,name,raw).writer=="70100000-0000-4000-8000-000000000002"
        }.key
        return DeletedQueueFixture(root,tombstone,stale,peerHead)
    }

    private fun exportDeletedQueueFixture(fixture: DeletedQueueFixture, modern: Boolean) {
        // Real Android wire bytes from the accepted deletion and two exact
        // prior actions; Windows consumes these in its native repository test.
        val output=File(System.getenv("GITHUB_WORKSPACE") ?: ".",
            "build/deleted-queue-interop/android-deleted"+(if(modern) "-active" else "")+".jsonl")
        requireNotNull(output.parentFile).mkdirs()
        val tomb=fixture.tombstone
        val records=fixture.stale.map { it.toEnvelope() }+SyncEnvelope(tomb.collection,
            SyncChange(tomb.recordId,SyncRevision(tomb.counter,tomb.deviceId),null,tomb.schemaVersion))
        output.writeText(records.sortedBy { it.revision }.joinToString("\n",postfix="\n",transform=SyncWire::encode),Charsets.UTF_8)
    }

    @Test fun acceptedSameWriterRootDeletionRetiresOnlyExactOldTerminalQueueAcrossProviders() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV,SyncProvider.MAIL,SyncProvider.YANDEX)) for (modern in listOf(false,true)) {
            val cloud=Cloud(provider);val db=database();val peer=database()
            val fixture=seedDeletedQueue(cloud,db,peer,modern)
            val unrelated=item.copy(id="unrelated-deletion-residue",title="Независимое дело")
            ReminderRepository(db).save(unrelated)
            val beforeBinding=db.syncDao().connection()
            val beforeCount=requireNotNull(db.syncDao().clock()).counter
            cloud.calls.clear()
            val pass=cloud.session(db).synchronize()
            assertTrue("$provider modern=$modern",pass.complete)
            assertEquals("Only independent outgoing receipt",1,pass.uploaded)
            assertEquals(0L,db.syncDao().outboxSize())
            assertEquals(fixture.tombstone,db.syncDao().record(fixture.tombstone.collection,fixture.root.id))
            for(row in fixture.stale) {
                assertNull(db.syncDao().record(row.collection,row.recordId))
                assertNull(db.occurrenceDao().getById(row.recordId))
            }
            assertEquals(beforeBinding,db.syncDao().connection())
            assertEquals(beforeCount,db.syncDao().clock()?.counter)
            assertNull(db.reminderDao().getById(fixture.root.id))
            assertEquals(unrelated,db.reminderDao().getById(unrelated.id))
            val records=cloud.snapshots.flatMap { (name,raw)->ReminderSnapshot.decode(legacyIdentity.id,name,raw).records }
            assertFalse(records.any { e -> fixture.stale.any { it.recordId==e.change.recordId } && !e.change.isDeletion })
            assertTrue(cloud.session(peer).synchronize().complete)
            assertNull(peer.reminderDao().getById(fixture.root.id))
            assertEquals(unrelated,peer.reminderDao().getById(unrelated.id))
            repeat(2) { assertTrue(cloud.session(db).synchronize().complete); assertTrue(cloud.session(peer).synchronize().complete) }
            assertEquals(0L,db.syncDao().outboxSize())
            if(provider==SyncProvider.WEBDAV) exportDeletedQueueFixture(fixture,modern)
        }
    }

    @Test fun deletedRootQueueWithoutExactCausalProofStaysPendingAndIndependentRowPublishes() = runBlocking<Unit> {
        for(kind in listOf("newer","open","peer-slot","foreign-base","mixed","explicit-decision","generation","unknown-root")) {
            val cloud=Cloud();val db=database();val peer=database()
            val fixture=seedDeletedQueue(cloud,db,peer,kind=="generation")
            val dao=db.syncDao()
            val row=fixture.stale.first()
            val decoded=ReminderOccurrenceCodec.decode(row.recordId,requireNotNull(row.payload),row.schemaVersion)
            val changed=when(kind) {
                "newer" -> row.copy(counter=fixture.tombstone.counter+10)
                "open" -> row.copy(payload=ReminderOccurrenceCodec.encode(decoded.copy(state="moved",
                    effectiveLocal=ReminderDates.formatStorage(decoded.originalDateTime()!!.plusHours(2)))))
                "generation" -> {
                    val old=decoded.copy(scheduleEpoch=null,id=dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(decoded.seriesId,decoded.originalDateTime()!!))
                    row.copy(recordId=old.id,payload=ReminderOccurrenceCodec.encode(old),schemaVersion=1)
                }
                "unknown-root" -> {
                    val old=decoded.copy(seriesId="unconfirmed-parent",
                        id=dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id("unconfirmed-parent",decoded.originalDateTime()!!))
                    row.copy(recordId=old.id,payload=ReminderOccurrenceCodec.encode(old))
                }
                else -> row
            }
            if(changed!=row) {
                assertEquals(1,dao.acknowledge(row.deviceId,row.counter))
                dao.deleteRecord(row.collection,row.recordId)
                dao.enqueue(changed)
                dao.saveRecord(SyncRecordEntity(changed.collection,changed.recordId,changed.counter,changed.deviceId,changed.payload,changed.schemaVersion))
                val clock=requireNotNull(dao.clock())
                dao.saveClock(clock.copy(counter=maxOf(clock.counter,changed.counter)))
            }
            when(kind) {
                "peer-slot","generation" -> {
                    val prior=ReminderSnapshot.decode(legacyIdentity.id,fixture.peerHead,cloud.files.getValue(fixture.peerHead))
                    val revision=SyncRevision(if(kind=="generation") fixture.tombstone.counter-1 else fixture.tombstone.counter+2,prior.writer)
                    val other=if(kind=="generation") SyncEnvelope(ReminderSyncCollections.REMINDERS,
                        SeriesFieldMerge.stamp(SyncChange(fixture.root.id,revision,ReminderSyncCodec.encode(fixture.root),2),null))
                    else SyncEnvelope(row.collection,SyncChange(row.recordId,revision,row.payload,row.schemaVersion))
                    val next=prior.copy(seq=prior.seq+1,records=(prior.records+other).distinctBy { it.revision }.sortedBy { it.revision },
                        seen=prior.seen+(prior.writer to maxOf(prior.seen[prior.writer]?:0L,revision.counter)))
                    val raw=next.encode();cloud.files.remove(fixture.peerHead);cloud.files[next.key(raw).name]=raw
                }
                "foreign-base" -> dao.saveRecord(SyncRecordEntity(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,row.recordId,1,"other-author",null,row.schemaVersion))
                "mixed" -> {
                    val next=queueOrphan(db,decoded.copy(state="completed",effectiveLocal=decoded.originalSlot))
                    assertTrue(next.counter>fixture.tombstone.counter)
                }
                "explicit-decision" -> dao.saveRecord(SyncRecordEntity(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,row.deliveryKey(),row.counter,row.deviceId,"scope:revision:QUEUED",1))
            }
            val kept=dao.pending(Int.MAX_VALUE).filter { it.recordId==changed.recordId }
            val baseline=dao.record(changed.collection,changed.recordId)
            val unrelated=item.copy(id="independent-$kind",title="Другое дело")
            ReminderRepository(db).save(unrelated)
            val result=cloud.session(db).synchronize()
            assertFalse(kind,result.complete)
            assertEquals(kind,1,result.uploaded)
            assertEquals(kind,kept,dao.pending(Int.MAX_VALUE))
            assertEquals(kind,baseline,dao.record(changed.collection,changed.recordId))
            assertNull(db.reminderDao().getById(fixture.root.id))
            assertTrue(db.occurrenceDao().getForSeries(fixture.root.id).isEmpty())
            assertEquals(unrelated,db.reminderDao().getById(unrelated.id))
            val next=cloud.session(db).synchronize()
            assertFalse(kind,next.complete);assertEquals(kind,0,next.uploaded)
            assertEquals(kind,kept,dao.pending(Int.MAX_VALUE))
            assertEquals(kind,baseline,dao.record(changed.collection,changed.recordId))
        }
    }

    @Test fun differentWriterDeletionWithHigherCounterIsNotCausalProof() = runBlocking<Unit> {
        val cloud=Cloud();val local=database();val peer=database()
        local.syncDao().saveClock(SyncClockEntity(deviceId="local-old",counter=0))
        peer.syncDao().saveClock(SyncClockEntity(deviceId="peer-delete",counter=0))
        val root=item.copy(id="foreign-deletion-proof")
        ReminderRepository(peer).save(root)
        cloud.connect(peer);cloud.connect(local)
        ReminderRepository(peer).delete(root.id)
        assertTrue(cloud.session(peer).synchronize().complete)
        assertTrue(cloud.session(local).synchronize().complete)
        val dao=local.syncDao()
        val tomb=requireNotNull(dao.record(ReminderSyncCollections.REMINDERS,root.id))
        assertNull(tomb.payload)
        assertTrue(tomb.counter>1L)
        val action=oldSkip(root,java.time.LocalDateTime.parse("2032-04-10T09:00:00"))
        val row=SyncOutboxEntity("local-old",1L,ReminderSyncCollections.OCCURRENCES,action.id,ReminderOccurrenceCodec.encode(action),1)
        val prior=SyncRecordEntity(row.collection,row.recordId,row.counter,row.deviceId,row.payload,row.schemaVersion)
        dao.enqueue(row);dao.saveRecord(prior)
        repeat(2) {
            val pass=cloud.session(local).synchronize()
            assertFalse(pass.complete);assertEquals(0,pass.uploaded)
            assertEquals(listOf(row),dao.pending(Int.MAX_VALUE))
            assertEquals(prior,dao.record(row.collection,row.recordId))
            assertNull(local.reminderDao().getById(root.id))
            assertNull(local.occurrenceDao().getById(action.id))
        }
    }

    @Test fun unconfirmedClosedOrphanIsRetainedUntilItsRealParentArrives() = runBlocking<Unit> {
        val cloud=Cloud(); val db=database();val peer=database()
        cloud.connect(db);cloud.connect(peer)
        val root=item.copy(id="late-confirmed-real-parent",dueLocal="2035-03-01T09:00:00")
        val terminal=oldSkip(root,java.time.LocalDateTime.parse(root.dueLocal))
        val row=queueOrphan(db,terminal)
        val before=cloud.session(db).synchronize()
        assertFalse(before.complete);assertEquals(0,before.uploaded)
        assertEquals(listOf(row),db.syncDao().pending(Int.MAX_VALUE))
        ReminderRepository(peer).save(root)
        assertTrue(cloud.session(peer).synchronize().complete)
        val next=cloud.session(db).synchronize()
        assertTrue(next.complete);assertEquals(1,next.uploaded)
        assertEquals(root,db.reminderDao().getById(root.id))
        assertTrue(cloud.session(peer).synchronize().complete)
        assertEquals("skipped",peer.occurrenceDao().getById(terminal.id)?.state)
        assertEquals(0L,db.syncDao().outboxSize())
    }

    // Exact native AppShelf wire data, generated by its paired fixture CI.
    // Seed installed snapshot binding exactly as after a verified receipt;
    // exercise the real Android read, proof, merge, upload and repeat paths.
    @Test fun actualWindowsAcceptedDeletionFixtureRetiresOnlyMatchingAndroidQueue() = runBlocking<Unit> {
        for(modern in listOf(false,true)) {
            val name=if(modern) "windows-deleted-active.jsonl" else "windows-deleted-legacy.jsonl"
            val lines=requireNotNull(javaClass.getResourceAsStream("/tests/fixtures/"+name))
                .bufferedReader(Charsets.UTF_8).use { it.readLines().filter(String::isNotBlank) }
            val envelopes=lines.map { line->
                val raw=JSONObject(line)
                val revision=SyncRevision(raw.getLong("counter"),raw.getString("deviceId"))
                SyncWire.decode(SyncWire.name(revision),line,allowSchema2=modern)
            }
            val root=envelopes.single { it.collection==ReminderSyncCollections.REMINDERS && it.change.isDeletion }
            val writer=root.revision.deviceId
            val children=envelopes.filter { it.collection==ReminderSyncCollections.OCCURRENCES && it.change.payload!=null }
            val (retired,uncertain)=children.partition { e->
                ReminderOccurrenceCodec.decode(e.change.recordId,requireNotNull(e.change.payload),e.change.schemaVersion).seriesId==root.change.recordId
            }
            assertEquals(2,retired.size)
            assertTrue(retired.all { it.revision.deviceId==writer && it.revision.counter<root.revision.counter })
            assertEquals(setOf("completed","skipped"),retired.map { ReminderOccurrenceCodec.decode(it.change.recordId,requireNotNull(it.change.payload),it.change.schemaVersion).state }.toSet())
            val db=database();val peer=database();val cloud=Cloud()
            db.syncDao().saveClock(SyncClockEntity(deviceId=writer,counter=0))
            peer.syncDao().saveClock(SyncClockEntity(deviceId="synthetic-import-peer",counter=0))
            cloud.files[SyncSpaceIdentity.OBJECT_NAME]=legacyIdentity.encode()
            cloud.connect(db);cloud.connect(peer)
            if(modern) activatePair(cloud,db,peer)
            val dao=db.syncDao()
            val own=cloud.snapshots.entries.single { (key,bytes)->ReminderSnapshot.decode(legacyIdentity.id,key,bytes).writer==writer }
            val old=ReminderSnapshot.decode(legacyIdentity.id,own.key,own.value)
            val accepted=old.copy(seq=old.seq+1,records=listOf(root),
                seen=old.seen+(writer to maxOf(root.revision.counter,old.seen[writer]?:0L)))
            val content=accepted.encode()
            val head=accepted.key(content).name
            cloud.files.remove(own.key);cloud.files[head]=content
            val pin=requireNotNull(dao.record(SnapshotSession.LOCAL,legacyIdentity.id))
            val pins=JSONArray(requireNotNull(pin.payload))
            val replaced=List(pins.length()) { pins.getString(it) }.map { if(it==own.key) head else it }
            assertTrue(head in replaced)
            dao.saveRecord(pin.copy(payload=JSONArray(replaced).toString()))
            val tomb=SyncRecordEntity(root.collection,root.change.recordId,root.revision.counter,writer,null,root.change.schemaVersion)
            dao.saveRecord(tomb)
            val rows=children.map { e ->
                SyncOutboxEntity(e.revision.deviceId,e.revision.counter,e.collection,e.change.recordId,e.change.payload,e.change.schemaVersion).also {
                    dao.enqueue(it);dao.saveRecord(SyncRecordEntity(it.collection,it.recordId,it.counter,it.deviceId,it.payload,it.schemaVersion))
                }
            }
            val clock=requireNotNull(dao.clock())
            dao.saveClock(clock.copy(counter=maxOf(clock.counter,envelopes.maxOf { it.revision.counter })))
            val untouched=uncertain.map { e -> rows.single { it.deviceId==e.revision.deviceId && it.counter==e.revision.counter } }
            repeat(2) {
                val pass=cloud.session(db).synchronize()
                assertEquals(modern.toString(),untouched.isEmpty(),pass.complete)
                assertEquals(0,pass.uploaded)
                assertEquals(untouched.sortedBy { it.counter },dao.pending(Int.MAX_VALUE))
                assertEquals(tomb,dao.record(tomb.collection,tomb.recordId))
                for(e in retired) assertNull(dao.record(e.collection,e.change.recordId))
                for(row in untouched) assertEquals(row.payload,dao.record(row.collection,row.recordId)?.payload)
                assertNull(db.reminderDao().getById(tomb.recordId))
                assertTrue(db.occurrenceDao().getForSeries(tomb.recordId).isEmpty())
            }
            assertTrue(cloud.session(peer).synchronize().complete)
            assertNull(peer.reminderDao().getById(tomb.recordId))
            assertTrue(peer.occurrenceDao().getForSeries(tomb.recordId).isEmpty())
        }
    }

    @Test fun changedVerifiedDeletionHeadCannotRetireAnyOldQueueUntilFreshPass() = runBlocking<Unit> {
        val cloud=Cloud(); val db=database();val peer=database()
        val fixture=seedDeletedQueue(cloud,db,peer)
        val prior=ReminderSnapshot.decode(legacyIdentity.id,fixture.peerHead,cloud.files.getValue(fixture.peerHead))
        cloud.afterGet={ name ->
            if(name==fixture.peerHead) {
                cloud.afterGet=null
                val next=prior.copy(seq=prior.seq+1)
                val raw=next.encode();cloud.files.remove(name);cloud.files[next.key(raw).name]=raw
            }
        }
        val failure=runCatching { cloud.session(db).synchronize() }.exceptionOrNull()
        assertTrue(failure.toString(),failure is SnapshotPending)
        assertEquals(fixture.stale,db.syncDao().pending(Int.MAX_VALUE))
        assertNull(db.reminderDao().getById(fixture.root.id))
        assertTrue(cloud.session(db).synchronize().complete)
        assertEquals(0L,db.syncDao().outboxSize())
    }

    @Test fun excludedTerminalMultiRivalReviewPreservesScheduleAndSettlesAfterRepeat() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV,SyncProvider.MAIL,SyncProvider.YANDEX)) for (chooseOpen in listOf(false,true)) {
            val cloud=Cloud(provider)
            val db=database()
            val today=java.time.LocalDate.now()
            val root=item.copy(id="excluded-review-series",title="Синтетическая серия",dueLocal=ReminderDates.formatStorage(today.plusDays(2).atTime(9,0)))
            val slot=oldSkip(root,today.minusDays(3).atTime(9,0))
            val terminal=slot.copy(baseCounter=23,baseDevice="missing-hop")
            fun row(action: dev.mishakov.pockethub.data.ReminderOccurrenceEntity,counter:Long,author:String)=
                SyncEnvelope(ReminderSyncCollections.OCCURRENCES,SyncChange(action.id,SyncRevision(counter,author),ReminderOccurrenceCodec.encode(action)))
            val accepted=row(terminal,50,"peer-b")
            val move=row(slot.copy(state="moved",effectiveLocal=ReminderDates.formatStorage(slot.originalDateTime()!!.plusHours(2))),20,"peer-a")
            val snooze=row(slot.copy(state="snoozed",effectiveLocal=ReminderDates.formatStorage(slot.originalDateTime()!!.plusMinutes(30))),21,"peer-c")
            val rootRow=SyncEnvelope(ReminderSyncCollections.REMINDERS,SyncChange(root.id,SyncRevision(10,"peer-a"),ReminderSyncCodec.encode(root)))
            cloud.files[SyncSpaceIdentity.OBJECT_NAME]=legacyIdentity.encode()
            fun head(writer:String,seq:Long,rows:List<SyncEnvelope>) {
                val prior=cloud.snapshots.filter { (name,raw) -> ReminderSnapshot.decode(legacyIdentity.id,name,raw).writer==writer }.keys
                prior.forEach { cloud.files.remove(it) }
                val seen=rows.groupBy { it.revision.deviceId }.mapValues { it.value.maxOf { e->e.revision.counter } }
                val snap=ReminderSnapshot(legacyIdentity.id,writer,seq,rows,seen)
                val raw=snap.encode(); cloud.files[snap.key(raw).name]=raw
            }
            head("peer-a",1,listOf(rootRow,accepted)); head("peer-b",1,listOf(rootRow,accepted)); cloud.hasChild=true
            cloud.connect(db)
            assertEquals(root,db.reminderDao().getById(root.id))
            head("peer-a",2,listOf(rootRow,accepted,move));head("peer-b",2,listOf(rootRow,accepted,snooze))
            val independent=item.copy(id="independent-excluded",title="Независимая правка")
            ReminderRepository(db).save(independent)
            val before=cloud.session(db).synchronize()
            assertFalse("Unproved earlier open branches require an explicit review",before.complete)
            assertTrue("Independent queue publishes",before.uploaded>0)
            val view=loadSyncConflictViews(db).single()
            assertEquals(root.title,view.title)
            assertEquals(setOf("moved","snoozed"),requireNotNull(view.historicalActions).mapNotNull { it.second?.state }.toSet())
            assertEquals(root,db.reminderDao().getById(root.id))
            assertTrue(db.occurrenceDao().getById(slot.id)?.stateValue()?.isDeliverable != true)
            val choice=if(chooseOpen) view.historicalActions!!.first { it.second?.state=="moved" }.first else null
            val scope=ConflictDeliveryScope(requireNotNull(db.syncDao().connection()).spaceId,UUID.randomUUID().toString())
            val expectation=requireNotNull(view.snapshot).expectation.copy(historicalChoice=choice?.let { SyncRevision(it.counter,it.device) })
            val checked=cloud.session(db).resolveConflict(slot.id,!chooseOpen,expectation,scope,{}, { true })
            assertEquals(ConflictOutcome.RESOLVED,checked.outcome)
            val queued=db.syncDao().pending(Int.MAX_VALUE).filter { it.recordId==slot.id }
            assertEquals(setOf(20L,21L),queued.mapNotNull { it.payload?.let { raw->ReminderOccurrenceCodec.decode(slot.id,raw).baseCounter } }.toSet())
            assertTrue(cloud.session(db).synchronize().complete)
            assertTrue(cloud.session(db).synchronize().complete)
            assertTrue(loadSyncConflictViews(db).isEmpty())
            assertEquals(0L,db.syncDao().outboxSize())
            assertEquals(root,db.reminderDao().getById(root.id))
            assertEquals(independent.title,db.reminderDao().getById(independent.id)?.title)
            val successor=db.reminderDao().getAllForBackup().filter { it.id.startsWith("restore-slot-") }
            assertEquals(if(chooseOpen) 1 else 0,successor.size)
            if(chooseOpen) assertEquals(ReminderOccurrenceCodec.decode(slot.id,requireNotNull(move.change.payload)).effectiveLocal,successor.single().dueLocal)
            val inventory=cloud.snapshots.flatMap { (name,raw)->ReminderSnapshot.decode(legacyIdentity.id,name,raw).records }.distinctBy { it.revision }
            val rows=inventory.filter { it.collection==ReminderSyncCollections.OCCURRENCES && it.change.recordId==slot.id }
            val winner=rows.maxBy { it.revision }
            assertTrue(terminalBranchCovered(move,winner,rows))
            assertTrue(terminalBranchCovered(snooze,winner,rows))
        }
    }

    @Test fun verifiedSparseHeadAndExactLegacyClosedFactDoNotCreateFalseReview() = runBlocking<Unit> {
        val cloud=Cloud(); val db=database()
        val today=java.time.LocalDate.now()
        val root=item.copy(id="excluded-legacy-sparse",dueLocal=ReminderDates.formatStorage(today.plusDays(2).atTime(10,0)))
        val old=oldSkip(root,today.minusDays(3).atTime(10,0))
        val terminal=SyncEnvelope(ReminderSyncCollections.OCCURRENCES,SyncChange(old.id,SyncRevision(40,"peer-a"),ReminderOccurrenceCodec.encode(old)))
        val rootRow=SyncEnvelope(ReminderSyncCollections.REMINDERS,SyncChange(root.id,SyncRevision(10,"peer-a"),ReminderSyncCodec.encode(root)))
        cloud.files[SyncSpaceIdentity.OBJECT_NAME]=legacyIdentity.encode()
        for(writer in listOf("peer-a","peer-b")) {
            val rows=if(writer=="peer-a") listOf(rootRow,terminal) else listOf(rootRow)
            val snap=ReminderSnapshot(legacyIdentity.id,writer,1,rows,mapOf("peer-a" to if(writer=="peer-a") 40L else 10L))
            val raw=snap.encode();cloud.files[snap.key(raw).name]=raw
        }
        cloud.hasChild=true;cloud.connect(db)
        val before=cloud.snapshots.toMap()
        cloud.calls.clear()
        assertTrue(cloud.session(db).synchronize().complete)
        assertTrue(cloud.session(db).synchronize().complete)
        assertTrue(loadSyncConflictViews(db).isEmpty())
        assertEquals(root,db.reminderDao().getById(root.id))
        assertEquals(0L,db.syncDao().outboxSize())
        assertFalse(cloud.calls.any { it.startsWith("PUT ") || it.startsWith("DELETE ") })
        assertEquals(before,cloud.snapshots)
    }

    @Test fun terminalBranchProofRequiresStrictActualChainAndCompactionKeepsWitnesses() {
        val today=java.time.LocalDate.of(2035,2,10)
        val old=oldSkip(item,today.minusDays(3).atTime(10,0))
        fun row(action:dev.mishakov.pockethub.data.ReminderOccurrenceEntity,n:Long,a:String)=SyncEnvelope(
            ReminderSyncCollections.OCCURRENCES,SyncChange(action.id,SyncRevision(n,a),ReminderOccurrenceCodec.encode(action)))
        val first=row(old.copy(state="moved",effectiveLocal=ReminderDates.formatStorage(old.originalDateTime()!!.plusHours(1))),10,"a")
        val second=row(old.copy(state="snoozed",effectiveLocal=ReminderDates.formatStorage(old.originalDateTime()!!.plusMinutes(30))),11,"b")
        val intermediate=row(old.copy(baseCounter=10,baseDevice="a"),12,"review")
        val firstWitness=row(old.copy(baseCounter=12,baseDevice="c"),15,"review")
        val winner=row(old.copy(baseCounter=11,baseDevice="b"),16,"review")
        val all=listOf(first,second,intermediate,firstWitness,winner)
        assertTrue(terminalBranchCovered(first,winner,all))
        assertTrue(terminalBranchCovered(second,winner,all))
        assertFalse(terminalBranchCovered(first,winner,all.filter { it!=intermediate && it!=firstWitness }))
        assertFalse(terminalBranchCovered(first,winner,listOf(first,second,row(old.copy(baseCounter=10,baseDevice="a"),10,"z"),winner)))
        val compacted=compactReminderRecords(all,today,setOf(old.id))
        assertTrue(compacted.containsAll(listOf(first,second,intermediate,winner)))
        assertFalse("Redundant witness path is not retained", firstWitness in compacted)
        assertTrue(terminalBranchCovered(first,winner,compacted))
        assertTrue(terminalBranchCovered(second,winner,compacted))
    }

    @Test fun acknowledgedPastTerminalRevisionOfDifferentAuthorCanAdvanceWithExactBase() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV,SyncProvider.MAIL,SyncProvider.YANDEX)) {
            val cloud=Cloud(provider)
            val db=database()
            val fixture=seedRetirement(cloud,db,withBase=true)
            val stale=fixture.later.copy(changedLocal=ReminderDates.formatStorage(fixture.later.originalDateTime()!!.plusMinutes(20)))
            val dao=db.syncDao()
            val old=SyncRecordEntity(ReminderSyncCollections.OCCURRENCES,stale.id,40,"synthetic-prior-author",
                ReminderOccurrenceCodec.encode(stale),1)
            dao.saveRecord(old)
            db.occurrenceDao().save(stale)
            val before=cloud.snapshots.toMap()
            cloud.calls.clear()
            assertEquals(0L,dao.outboxSize())
            val pass=cloud.session(db).synchronize()
            assertTrue(pass.complete)
            assertEquals(0,pass.uploaded)
            assertEquals(0L,dao.outboxSize())
            val actual=requireNotNull(dao.record(old.collection,old.recordId))
            assertEquals(fixture.covered.revision.counter,actual.counter)
            assertEquals(fixture.covered.revision.deviceId,actual.deviceId)
            assertEquals(fixture.covered.change.payload,actual.payload)
            assertTrue(dao.conflicts().isEmpty())
            assertFalse(cloud.calls.any { it.startsWith("PUT ") || it.startsWith("DELETE ") })
            assertEquals(before,cloud.snapshots)
        }
    }

    @Test fun acknowledgedPastTerminalRevisionWithDifferentBaseIsNotCoverage() = runBlocking<Unit> {
        val cloud=Cloud()
        val db=database()
        val fixture=seedRetirement(cloud,db,withBase=true)
        val stale=fixture.later.copy(baseCounter=16L,baseDevice="different-origin")
        val dao=db.syncDao()
        val old=SyncRecordEntity(ReminderSyncCollections.OCCURRENCES,stale.id,40,"synthetic-prior-author",
            ReminderOccurrenceCodec.encode(stale),1)
        dao.saveRecord(old)
        db.occurrenceDao().save(stale)
        val before=cloud.snapshots.toMap()
        cloud.calls.clear()
        val result=runCatching { cloud.session(db).synchronize() }
        assertTrue("Different base cannot cover acknowledged history",result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Cloud history is incomplete"))
        assertEquals(old,dao.record(old.collection,old.recordId))
        assertEquals(stale,db.occurrenceDao().getById(stale.id))
        assertEquals(0L,dao.outboxSize())
        assertFalse(cloud.calls.any { it.startsWith("PUT ") || it.startsWith("DELETE ") })
        assertEquals(before,cloud.snapshots)
    }

    @Test fun compactionPreservesOnlyNecessaryPerAuthorWitnessesForLatestClosedSlot() {
        val day=java.time.LocalDate.of(2032,4,10)
        val anchor=day.minusDays(10).atTime(8,0)
        val root=item.copy(dueLocal=ReminderDates.formatStorage(anchor))
        val rootEnvelope=SyncEnvelope(ReminderSyncCollections.REMINDERS,
            SyncChange(root.id,SyncRevision(10,"root"),ReminderSyncCodec.encode(root)))
        val prior=oldSkip(root,anchor.plusDays(7))
        val latest=oldSkip(root,anchor.plusDays(8)).copy(baseCounter=17L,baseDevice="origin")
        fun row(action: dev.mishakov.pockethub.data.ReminderOccurrenceEntity,counter: Long,writer: String) =
            SyncEnvelope(ReminderSyncCollections.OCCURRENCES,SyncChange(action.id,SyncRevision(counter,writer),
                ReminderOccurrenceCodec.encode(action)))
        val older=row(prior,20,"old")
        val different=row(latest.copy(state="completed",effectiveLocal=latest.originalSlot),40,"a")
        val equivalent=row(latest,45,"b")
        val winner=row(latest.copy(changedLocal=ReminderDates.formatStorage(anchor.plusDays(8).plusHours(1))),50,"c")
        val compacted=compactReminderRecords(listOf(rootEnvelope,older,different,equivalent,winner),day)
        assertTrue("Compaction may not drop a different terminal decision without proof",different in compacted)
        assertTrue(winner in compacted)
        assertFalse(equivalent in compacted)
        assertFalse(older in compacted)
        val tie=row(latest,50,"d")
        val tied=compactReminderRecords(listOf(rootEnvelope,different,equivalent,winner,tie),day)
        assertTrue(tie in tied && winner in tied && different in tied)
        assertFalse(equivalent in tied)
        val incompatibleTie=row(latest.copy(baseCounter=18L),50,"e")
        val fork=compactReminderRecords(listOf(rootEnvelope,different,equivalent,winner,incompatibleTie),day)
        assertTrue(fork.containsAll(listOf(different,equivalent,winner,incompatibleTie)))
    }

    @Test fun oldTerminalOrphansAndAlreadyCoveredRetryAreRetiredWithoutAnUploadOnEveryProvider() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV,SyncProvider.MAIL,SyncProvider.YANDEX)) {
            val cloud = Cloud(provider)
            val db = database()
            val fixture = seedRetirement(cloud,db)
            val dao = db.syncDao()
            val anchor = requireNotNull(ReminderDates.parseStorage(fixture.root.dueLocal))
            val orphanRows = (1L..3L).map { day -> queueOrphan(db,oldSkip(fixture.root,anchor.minusDays(day))) }
            // A compacted terminal action is already covered by every head,
            // but the local queue retained a prior semantically equal action.
            db.occurrenceDao().delete(fixture.later.id)
            val localWriter = requireNotNull(dao.clock()).deviceId
            val retry = SyncOutboxEntity(localWriter,40,ReminderSyncCollections.OCCURRENCES,fixture.later.id,
                ReminderOccurrenceCodec.encode(fixture.later.copy(changedLocal = ReminderDates.formatStorage(anchor))),1)
            dao.enqueue(retry)
            assertEquals(4L,dao.outboxSize())
            val before = cloud.snapshots.toMap()
            cloud.calls.clear()
            val pass = cloud.session(db).synchronize()
            assertTrue(pass.complete)
            assertEquals(0,pass.uploaded)
            assertEquals(0L,dao.outboxSize())
            assertFalse(cloud.calls.toString(), cloud.calls.any { it.startsWith("PUT ") || it.startsWith("DELETE ") })
            assertEquals(before,cloud.snapshots)
            assertEquals(fixture.root,db.reminderDao().getById(fixture.root.id))
            assertTrue(orphanRows.all { dao.record(it.collection,it.recordId) == null })
            val actual = requireNotNull(dao.record(retry.collection,retry.recordId))
            assertEquals(fixture.covered.revision.counter,actual.counter)
            assertEquals(fixture.covered.revision.deviceId,actual.deviceId)
            assertEquals(fixture.covered.change.payload,actual.payload)
            assertNull(db.occurrenceDao().getById(retry.recordId))
            val ready = cloud.session(db).inboxCommand(InboxCommand.CHECK)
            assertEquals(0,ready.pending)
            assertEquals("prepared", cloud.session(db).inboxCommand(InboxCommand.PREPARE).phase)
        }
    }

    @Test fun retirementNeverTreatsOneHeadAsProofOrIgnoresMissingKnownSnapshot() = runBlocking<Unit> {
        for (incompleteLater in listOf(true,false)) {
            val cloud = Cloud()
            val db = database()
            val fixture = seedRetirement(cloud,db,incompleteLater)
            val day = requireNotNull(ReminderDates.parseStorage(fixture.root.dueLocal)).minusDays(2)
            val row = queueOrphan(db,oldSkip(fixture.root,day))
            val journal = db.syncDao().record(row.collection,row.recordId)
            if (incompleteLater) {
                // A missing terminal witness is not a receipt: partial pass,
                // exact old queue intact, and no outgoing obsolete revision.
                val pass = cloud.session(db).synchronize()
                assertFalse(pass.complete)
                assertEquals(0,pass.uploaded)
            } else {
                cloud.hide = fixture.missingHead
                assertTrue(runCatching { cloud.session(db).synchronize() }.isFailure)
            }
            assertTrue(row in db.syncDao().pending(Int.MAX_VALUE))
            assertEquals(journal,db.syncDao().record(row.collection,row.recordId))
            assertEquals(fixture.root,db.reminderDao().getById(fixture.root.id))
        }
    }

    @Test fun noRetirementOfCurrentFutureOrOpenActionsOrAmbiguousChain() = runBlocking<Unit> {
        for (kind in listOf("current","future","open","chain","local-slot","root-edit","local-delivery")) {
            val cloud = Cloud()
            val db = database()
            val fixture = seedRetirement(cloud,db)
            val anchor = requireNotNull(ReminderDates.parseStorage(fixture.root.dueLocal))
            val old = oldSkip(fixture.root,anchor.minusDays(2))
            val action = when (kind) {
                "current" -> oldSkip(fixture.root,java.time.LocalDate.now().atTime(8,0))
                "future" -> oldSkip(fixture.root,java.time.LocalDate.now().plusDays(1).atTime(8,0))
                "open" -> old.copy(state="moved",effectiveLocal=ReminderDates.formatStorage(java.time.LocalDate.now().plusDays(2).atTime(12,0)))
                else -> old
            }
            val row = queueOrphan(db,action)
            when (kind) {
                "chain" -> queueOrphan(db,action.copy(changedLocal=ReminderDates.formatStorage(anchor)))
                "local-slot" -> db.occurrenceDao().save(action)
                "root-edit" -> ReminderRepository(db).save(fixture.root.copy(title="Тест изменения"))
                "local-delivery" -> db.syncDao().saveRecord(SyncRecordEntity(
                    ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,row.deliveryKey(),row.counter,row.deviceId,
                    "test:test:QUEUED",1))
            }
            cloud.failBeforePut = true
            val before = db.syncDao().pending(Int.MAX_VALUE)
            val attempt = runCatching { cloud.session(db).synchronize() }
            assertTrue(attempt.isFailure || attempt.getOrThrow().morePending)
            assertTrue("$kind lost queue",db.syncDao().pending(Int.MAX_VALUE).containsAll(before))
            assertEquals("$kind lost journal",action.id,
                db.syncDao().record(row.collection,row.recordId)?.recordId)
        }
    }

    @Test fun legacyQueueReconciliationAlsoWorksAfterCompletedActivationWithoutRetiringExplicitEpoch() = runBlocking<Unit> {
        val cloud = Cloud()
        val db = database()
        val anchor = java.time.LocalDate.now().minusDays(10).atTime(8,0)
        val root = item.copy(dueLocal=ReminderDates.formatStorage(anchor))
        ReminderRepository(db).save(root)
        cloud.connect(db)
        val later = oldSkip(root,anchor.plusDays(8))
        queueOrphan(db,later)
        assertTrue(cloud.session(db).synchronize().complete)
        cloud.session(db).inboxCommand(InboxCommand.PREPARE)
        cloud.session(db).inboxCommand(InboxCommand.READY)
        assertEquals("active",cloud.session(db).inboxCommand(InboxCommand.ACTIVATE).phase)
        val old = queueOrphan(db,oldSkip(root,anchor.minusDays(2)))
        val before = cloud.snapshots.toMap()
        val pass = cloud.session(db).synchronize()
        assertTrue(pass.complete)
        assertEquals(0,pass.uploaded)
        assertEquals(0L,db.syncDao().outboxSize())
        assertNull(db.syncDao().record(old.collection,old.recordId))
        assertEquals(before,cloud.snapshots)
        val epoch = UUID.randomUUID().toString()
        val day = anchor.minusDays(3)
        val stale = oldSkip(root,day).copy(scheduleEpoch=epoch,
            id=dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(root.id,day,epoch))
        val pending = queueOrphan(db,stale)
        cloud.failBeforePut = true
        assertTrue(runCatching { cloud.session(db).synchronize() }.isFailure)
        assertTrue(pending in db.syncDao().pending(Int.MAX_VALUE))
    }

    @Test fun changedHeadDuringRetirementProofLeavesExactPendingUntouched() = runBlocking<Unit> {
        val cloud = Cloud()
        val db = database()
        val fixture = seedRetirement(cloud,db)
        val anchor = requireNotNull(ReminderDates.parseStorage(fixture.root.dueLocal))
        val row = queueOrphan(db,oldSkip(fixture.root,anchor.minusDays(2)))
        val head = requireNotNull(fixture.missingHead)
        val current = ReminderSnapshot.decode(legacyIdentity.id,head,cloud.files.getValue(head))
        cloud.afterGet = { name -> if (name == head) {
            cloud.afterGet = null
            val next = current.copy(seq = current.seq+1)
            val raw = next.encode()
            cloud.files.remove(name)
            cloud.files[next.key(raw).name] = raw
        } }
        val failure = runCatching { cloud.session(db).synchronize() }.exceptionOrNull()
        assertTrue(failure.toString(),failure is SnapshotPending)
        assertTrue(row in db.syncDao().pending(Int.MAX_VALUE))
        assertEquals(row.payload,db.syncDao().record(row.collection,row.recordId)?.payload)
        assertTrue(cloud.session(db).synchronize().complete)
        assertEquals(0L,db.syncDao().outboxSize())
    }

    @Test fun unprovenLegacyTerminalIsHeldWhileLaterLegitimateEditPublishesAndRestartDoesNotInventReceipt() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV,SyncProvider.MAIL,SyncProvider.YANDEX)) {
            val cloud = Cloud(provider)
            val file = "terminal-queue-reopen-" + UUID.randomUUID()
            val db = database(file)
            val fixture = seedRetirement(cloud,db,incompleteLater = true)
            val anchor = requireNotNull(ReminderDates.parseStorage(fixture.root.dueLocal))
            val row = queueOrphan(db,oldSkip(fixture.root,anchor.minusDays(2)))
            val exact = db.syncDao().record(row.collection,row.recordId)
            val valid = fixture.root.copy(id="new-scheduled",title="Новое обычное напоминание",
                dueLocal=ReminderDates.formatStorage(java.time.LocalDate.now().plusDays(1).atTime(9,0)))
            ReminderRepository(db).save(valid)
            val pass = cloud.session(db).synchronize()
            assertFalse(pass.complete)
            assertTrue(pass.morePending)
            assertEquals(1,pass.uploaded)
            assertEquals(listOf(row),db.syncDao().pending(Int.MAX_VALUE))
            assertEquals(exact,db.syncDao().record(row.collection,row.recordId))
            assertNull(db.occurrenceDao().getById(row.recordId))
            val all = cloud.snapshots.map { (name,raw) -> ReminderSnapshot.decode(legacyIdentity.id,name,raw) }
                .flatMap { it.records }
            assertFalse(all.any { it.change.recordId == row.recordId })
            assertTrue(all.any { it.collection == ReminderSyncCollections.REMINDERS && it.change.recordId == valid.id })
            assertEquals(1,cloud.session(db).inboxCommand(InboxCommand.CHECK).pending)
            assertTrue(runCatching { cloud.session(db).inboxCommand(InboxCommand.PREPARE) }.isFailure)
            databases.remove(db)
            db.close()
            val reopened = database(file)
            val after = cloud.snapshots.toMap()
            cloud.calls.clear()
            val retry = cloud.session(reopened).synchronize()
            assertFalse(retry.complete)
            assertEquals(0,retry.uploaded)
            assertEquals(listOf(row),reopened.syncDao().pending(Int.MAX_VALUE))
            assertEquals(exact,reopened.syncDao().record(row.collection,row.recordId))
            assertEquals(valid,reopened.reminderDao().getById(valid.id))
            assertNull(reopened.occurrenceDao().getById(row.recordId))
            assertEquals(after,cloud.snapshots)
            assertFalse(cloud.calls.any { it.startsWith("PUT ") || it.startsWith("DELETE ") })
        }
    }

    @Test fun realAdapterCountsWithoutEtagsAndThirdDevice() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV, SyncProvider.MAIL, SyncProvider.YANDEX)) {
            val cloud = Cloud(provider)
            val a = database()
            val b = database()
            cloud.connect(a)
            cloud.connect(b)
            val yandex = provider == SyncProvider.YANDEX
            cloud.session(a).synchronize()
            cloud.calls.clear()
            assertTrue(cloud.session(a).synchronize().complete)
            assertEquals(cloud.calls.toString(), if (yandex) 7 else 4, cloud.calls.size)
            repeat(4) { ReminderRepository(a).save(item.copy(id = "series$it")) }
            cloud.calls.clear()
            assertEquals(4, cloud.session(a).synchronize().uploaded)
            // Four complete inventory proofs bracket the one PUT and one
            // predecessor retirement. A read-only pass is unchanged.
            val readPass = if (yandex) 7 else 4
            val previousWriteBudget = if (yandex) 12 else 7
            assertEquals(cloud.calls.toString(), previousWriteBudget + 4 * readPass, cloud.calls.size)
            assertEquals(1, cloud.calls.count { it.startsWith("PUT ") })
            assertEquals(1, cloud.calls.count { it.startsWith("DELETE ") })
            cloud.calls.clear()
            assertEquals(4, cloud.session(b).synchronize().applied)
            assertEquals(cloud.calls.toString(), if (yandex) 7 else 4, cloud.calls.size)
            assertEquals(2, cloud.snapshots.size)
            val c = database()
            cloud.connect(c)
            assertEquals(4, c.reminderDao().getAllForBackup().size)
            assertEquals(3,cloud.snapshots.size)
        }
    }

    @Test fun inboxActivationHoldsLocalDataAndRejectsLateOldHeadOnAllProviders() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV, SyncProvider.MAIL, SyncProvider.YANDEX)) {
            val cloud = Cloud(provider)
            val a = database()
            val b = database()
            ReminderRepository(a).createInbox("Локальное дело", "inbox-a")
            val queued = a.syncDao().pending(Int.MAX_VALUE)
            assertEquals(1, queued.size)
            assertEquals(2, queued.single().schemaVersion)
            cloud.connect(a)
            val space = requireNotNull(a.syncDao().connection()).spaceId
            assertTrue(a.syncDao().pending(Int.MAX_VALUE).containsAll(queued))
            assertFalse(inboxMutationAllowed(a))
            cloud.connect(b)
            assertNull(b.reminderDao().getById("inbox-a"))

            cloud.session(a).inboxCommand(InboxCommand.PREPARE)
            cloud.session(b).inboxCommand(InboxCommand.CHECK)
            assertFalse(inboxMutationAllowed(b))
            cloud.session(b).inboxCommand(InboxCommand.READY)
            assertFalse(reminderMutationAllowed(b))
            cloud.session(a).inboxCommand(InboxCommand.READY)
            assertTrue(cloud.session(a).inboxCommand(InboxCommand.CHECK).allReady)
            val active = cloud.session(a).inboxCommand(InboxCommand.ACTIVATE)
            assertEquals("active", active.phase)
            assertTrue(inboxMutationAllowed(a))
            cloud.session(b).synchronize()
            assertTrue(inboxMutationAllowed(b))
            assertEquals("Локальное дело", b.reminderDao().getById("inbox-a")?.title)
            assertTrue(a.syncDao().pending(Int.MAX_VALUE).isEmpty())
            val controls = cloud.snapshots.filter { (key, raw) ->
                ReminderSnapshot.decode(space, key, raw).writer == InboxGate.controlWriter(space)
            }
            assertEquals(2, controls.size)

            ReminderRepository(b).renameInbox(requireNotNull(b.reminderDao().getById("inbox-a")), "Новое название")
            val pending = b.syncDao().pending(Int.MAX_VALUE)
            val before = b.reminderDao().getAllForBackup()
            val old = ReminderSnapshot(space, "late-legacy", 1L, emptyList(), emptyMap())
            val raw = old.encode()
            cloud.files[old.key(raw).name] = raw
            val cloudBefore = cloud.files.toMap()
            val result = runCatching { cloud.session(b).synchronize() }
            assertTrue(provider.name, result.exceptionOrNull() is InboxOldClient)
            assertEquals(cloudBefore, cloud.files)
            assertEquals(pending, b.syncDao().pending(Int.MAX_VALUE))
            assertEquals(before, b.reminderDao().getAllForBackup())
            assertFalse(inboxMutationAllowed(b))
            assertFalse(reminderMutationAllowed(b))
            for ((name, bytes) in controls) assertEquals(bytes, cloud.files[name])

            // Simulated old device reappears after the new writer's PUT.
            // The exact new receipt may exist but cannot be acknowledged or
            // permitted to retire the predecessor in a compromised inventory.
            cloud.files.remove(old.key(raw).name)
            assertTrue(runCatching { cloud.session(b).synchronize() }.exceptionOrNull() is InboxOldClient)
            cloud.session(b).inboxCommand(InboxCommand.RECOVER)
            assertTrue(inboxMutationAllowed(b))
            ReminderRepository(b).renameInbox(requireNotNull(b.reminderDao().getById("inbox-a")), "Ещё одна правка")
            val pendingRace = b.syncDao().pending(Int.MAX_VALUE)
            val localRace = b.reminderDao().getAllForBackup()
            val beforeRace = cloud.files.toMap()
            cloud.calls.clear()
            cloud.afterPut = { cloud.files[old.key(raw).name] = raw }
            assertTrue(runCatching { cloud.session(b).synchronize() }.exceptionOrNull() is InboxOldClient)
            assertEquals(pendingRace, b.syncDao().pending(Int.MAX_VALUE))
            assertEquals(localRace, b.reminderDao().getAllForBackup())
            assertFalse(cloud.calls.any { it.startsWith("DELETE ") })
            assertTrue(beforeRace.all { (name, bytes) -> cloud.files[name] == bytes })
            assertFalse(inboxMutationAllowed(b))
        }
    }

    private suspend fun activatePair(cloud: Cloud, a: ReminderDatabase, b: ReminderDatabase) {
        cloud.session(a).inboxCommand(InboxCommand.PREPARE)
        cloud.session(b).inboxCommand(InboxCommand.CHECK)
        cloud.session(b).inboxCommand(InboxCommand.READY)
        cloud.session(a).inboxCommand(InboxCommand.READY)
        assertTrue(cloud.session(a).inboxCommand(InboxCommand.CHECK).allReady)
        assertEquals("active",cloud.session(a).inboxCommand(InboxCommand.ACTIVATE).phase)
        assertTrue(cloud.session(b).synchronize().complete)
        assertTrue(inboxMutationAllowed(a) && inboxMutationAllowed(b))
    }

    @Test fun inboxEpochRoundTripWithHistoricalTerminalAndCurrentMovedSlotDoesNotProduceTombstoneConflicts() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV, SyncProvider.MAIL, SyncProvider.YANDEX)) {
            val cloud = Cloud(provider)
            val a = database()
            val b = database()
            val today = java.time.LocalDate.now()
            val due = today.plusDays(2).atTime(12,25)
            val root = item.copy(id = "old-history", repeat = "once", dueLocal = ReminderDates.formatStorage(due))
            ReminderRepository(b).save(root)
            cloud.connect(b)
            cloud.connect(a)
            activatePair(cloud,a,b)
            // A migrated once-only root shares its identity with past schedules.
            val historical = (1L..5L).map { oldSkip(root,today.minusDays(it).atTime(12,25)) }
            val journalB = SyncJournal(b)
            for (slot in historical) journalB.recordLocal(ReminderSyncCollections.OCCURRENCES,slot.id) {
                b.occurrenceDao().save(slot); ReminderOccurrenceCodec.encode(slot)
            }
            assertTrue(cloud.session(b).synchronize().complete)
            assertTrue(cloud.session(a).synchronize().complete)
            assertEquals(5,a.occurrenceDao().getForSeries(root.id).size)
            // A concrete still-open moved occurrence is known to both sides.
            val dueText = ReminderDates.formatStorage(due)
            val actions = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(b)
            assertTrue(actions.move(root.id,listOf(dueText),dueText,due.plusHours(1)).applied)
            assertTrue(cloud.session(b).synchronize().complete)
            assertTrue(cloud.session(a).synchronize().complete)
            val stale = historical.first()
            val origin = requireNotNull(b.syncDao().record(ReminderSyncCollections.OCCURRENCES,stale.id))
            // A newer terminal from a formerly scheduled slot, not observed by A
            // before the local conversion; preserve its genuine history.
            val terminal = stale.copy(state = "completed", effectiveLocal = stale.originalSlot,
                baseCounter = origin.counter, baseDevice = origin.deviceId)
            journalB.recordLocal(ReminderSyncCollections.OCCURRENCES,terminal.id) {
                b.occurrenceDao().save(terminal); ReminderOccurrenceCodec.encode(terminal)
            }
            assertTrue(cloud.session(b).synchronize().complete)
            val expected = requireNotNull(a.reminderDao().getById(root.id))
            ReminderRepository(a).returnToInbox(expected)
            assertTrue(a.occurrenceDao().getForSeries(root.id).isEmpty())
            val pending = a.syncDao().pending(Int.MAX_VALUE)
            assertEquals("Only a new generation root, not historical tombstones",1,pending.size)
            assertEquals(ReminderSyncCollections.REMINDERS,pending.single().collection)
            assertEquals(2,pending.single().schemaVersion)
            assertTrue(cloud.session(a).synchronize().complete)
            assertTrue(cloud.session(b).synchronize().complete)
            assertEquals("inbox", b.reminderDao().getById(root.id)?.kind)
            assertTrue(b.occurrenceDao().getForSeries(root.id).isEmpty())
            assertEquals(0L,b.syncDao().outboxSize())
            val accepted = requireNotNull(a.syncDao().record(ReminderSyncCollections.OCCURRENCES,terminal.id))
            assertEquals("completed",ReminderOccurrenceCodec.decode(terminal.id,requireNotNull(accepted.payload)).state)
            // A delayed compatible peer may still publish an exact old
            // generation action. It must neither revive an alarm nor cause
            // new child tombstones/conflicts after the epoch has changed.
            val oldCurrent = requireNotNull(b.syncDao().record(ReminderSyncCollections.OCCURRENCES,
                dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(root.id,due)))
            val delayed = ReminderOccurrenceCodec.decode(oldCurrent.recordId,requireNotNull(oldCurrent.payload))
                .copy(effectiveLocal = ReminderDates.formatStorage(due.plusHours(3)),
                    baseCounter = oldCurrent.counter, baseDevice = oldCurrent.deviceId)
            journalB.recordLocal(ReminderSyncCollections.OCCURRENCES,delayed.id) {
                ReminderOccurrenceCodec.encode(delayed)
            }
            assertTrue(cloud.session(b).synchronize().complete)
            assertTrue(cloud.session(a).synchronize().complete)
            assertTrue(a.occurrenceDao().getForSeries(root.id).isEmpty())
            assertEquals(0L,a.syncDao().outboxSize())
            assertEquals(delayed.effectiveLocal,ReminderOccurrenceCodec.decode(delayed.id,
                requireNotNull(a.syncDao().record(ReminderSyncCollections.OCCURRENCES,delayed.id)?.payload)).effectiveLocal)
            val firstEpoch = requireNotNull(b.reminderDao().getById(root.id)).scheduleEpoch
            ReminderRepository(b).scheduleInbox(requireNotNull(b.reminderDao().getById(root.id)),due.plusDays(1))
            assertTrue(cloud.session(b).synchronize().complete)
            assertTrue(cloud.session(a).synchronize().complete)
            val next = requireNotNull(a.reminderDao().getById(root.id))
            assertEquals("scheduled",next.kind)
            assertNotEquals(firstEpoch,next.scheduleEpoch)
            assertTrue(a.occurrenceDao().getForSeries(root.id).isEmpty())
            assertTrue(b.occurrenceDao().getForSeries(root.id).isEmpty())
            ReminderRepository(b).returnToInbox(requireNotNull(b.reminderDao().getById(root.id)))
            assertTrue(cloud.session(b).synchronize().complete)
            assertTrue(cloud.session(a).synchronize().complete)
            assertEquals("inbox",a.reminderDao().getById(root.id)?.kind)
            assertEquals(0L,a.syncDao().outboxSize())
        }
    }

    @Test fun recurringSeriesInboxConversionSettlesOfflineOldEpochAcrossProvidersAndRestart() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV, SyncProvider.MAIL, SyncProvider.YANDEX)) for (missIntermediate in listOf(false,true)) {
            val cloud = Cloud(provider)
            val a = database()
            val phoneFile = "series-inbox-${provider.name}-$missIntermediate.db"
            var b = database(phoneFile)
            cloud.connect(a); cloud.connect(b)
            activatePair(cloud,a,b)
            val today = java.time.LocalDate.now()
            val due = today.plusDays(2).atTime(10,0)
            val oldEpoch = "00000000-0000-4000-8000-000000000031"
            val root = item.copy(id = "series-inbox-pair", title = "Зарядка", repeat = "daily",
                dueLocal = ReminderDates.formatStorage(due), scheduleEpoch = oldEpoch)
            val control = root.copy(id = "series-inbox-control", repeat = "once", scheduleEpoch = null)
            ReminderRepository(a).save(root); ReminderRepository(a).save(control)
            val moveSlot = due.plusDays(1)
            val moved = dev.mishakov.pockethub.data.ReminderOccurrenceEntity(
                dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(root.id, moveSlot, oldEpoch),
                root.id, ReminderDates.formatStorage(moveSlot), "moved", ReminderDates.formatStorage(moveSlot.plusHours(4)), scheduleEpoch = oldEpoch)
            val snoozed = dev.mishakov.pockethub.data.ReminderOccurrenceEntity(
                dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(root.id, due, oldEpoch),
                root.id, ReminderDates.formatStorage(due), "snoozed", ReminderDates.formatStorage(due.plusMinutes(30)), scheduleEpoch = oldEpoch)
            val journalA = SyncJournal(a)
            for (row in listOf(moved,snoozed)) journalA.recordLocal(ReminderSyncCollections.OCCURRENCES,row.id) {
                a.occurrenceDao().save(row); ReminderOccurrenceCodec.encode(row)
            }
            assertTrue(cloud.session(a).synchronize().complete)
            assertTrue(cloud.session(b).synchronize().complete)
            val beforeB = requireNotNull(b.reminderDao().getById(root.id))
            val beforeMoved = requireNotNull(b.occurrenceDao().getById(moved.id))
            val repoB = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(b)
            val plan = requireNotNull(repoB.plan(dev.mishakov.pockethub.data.OccurrenceTarget(
                root.id,listOf(moved.originalSlot),beforeMoved.effectiveLocal,root.title,
                expectedSeries=beforeB,expectedException=beforeMoved)))
            // B has no network during this real occurrence edit.
            assertTrue(repoB.move(root.id,listOf(moved.originalSlot),beforeMoved.effectiveLocal,moveSlot.plusHours(5),expected=plan,confirmed=true).applied)
            assertEquals(1L,b.syncDao().outboxSize())
            val beforeA = requireNotNull(a.reminderDao().getById(root.id))
            val confirmed = a.occurrenceDao().getForSeries(root.id)
            assertEquals(2,confirmed.size)
            ReminderRepository(a).returnToInbox(beforeA,confirmed)
            val inboxA = requireNotNull(a.reminderDao().getById(root.id))
            assertNotEquals(oldEpoch,inboxA.scheduleEpoch); assertNull(inboxA.dueLocal); assertEquals("once",inboxA.repeat)
            assertTrue(a.occurrenceDao().getForSeries(root.id).isEmpty())
            assertEquals(listOf(ReminderSyncCollections.REMINDERS),a.syncDao().pending(Int.MAX_VALUE).map { it.collection })
            if (missIntermediate) {
                // The converter assigns a new deadline before any sync; B never sees the Inbox root.
                val newDue = due.plusDays(4)
                ReminderRepository(a).scheduleInbox(inboxA,newDue)
                val onceA=requireNotNull(a.reminderDao().getById(root.id))
                assertNotEquals(oldEpoch,onceA.scheduleEpoch); assertNotEquals(inboxA.scheduleEpoch,onceA.scheduleEpoch)
                assertTrue(cloud.session(a).synchronize().complete)
                assertTrue(cloud.session(b).synchronize().complete)
                assertTrue(cloud.session(a).synchronize().complete)
                val onceB=requireNotNull(b.reminderDao().getById(root.id))
                assertEquals("scheduled",onceB.kind); assertEquals("once",onceB.repeat)
                assertEquals(onceA.scheduleEpoch,onceB.scheduleEpoch); assertEquals(ReminderDates.formatStorage(newDue),onceB.dueLocal)
                assertTrue(a.occurrenceDao().getForSeries(root.id).isEmpty() && b.occurrenceDao().getForSeries(root.id).isEmpty())
                assertEquals(2,a.reminderDao().getAllForBackup().size); assertEquals(2,b.reminderDao().getAllForBackup().size)
                assertEquals("scheduled",b.reminderDao().getById(control.id)?.kind)
                assertTrue(a.syncDao().conflicts().isEmpty() && b.syncDao().conflicts().isEmpty())
                assertTrue(a.syncDao().seriesConflicts().isEmpty() && b.syncDao().seriesConflicts().isEmpty())
                assertEquals(0L,a.syncDao().outboxSize()); assertEquals(0L,b.syncDao().outboxSize())
                databases.remove(b); b.close(); b=database(phoneFile)
                assertTrue(cloud.session(b).synchronize().complete)
                assertEquals(onceA.scheduleEpoch,b.reminderDao().getById(root.id)?.scheduleEpoch)
                assertTrue(b.occurrenceDao().getForSeries(root.id).isEmpty())
                continue
            }
            assertTrue(cloud.session(a).synchronize().complete)
            assertTrue(cloud.session(b).synchronize().complete)
            assertTrue(cloud.session(a).synchronize().complete)
            val inboxB = requireNotNull(b.reminderDao().getById(root.id))
            assertEquals(inboxA.scheduleEpoch,inboxB.scheduleEpoch); assertEquals("inbox",inboxB.kind)
            assertTrue(a.occurrenceDao().getForSeries(root.id).isEmpty())
            assertTrue(b.occurrenceDao().getForSeries(root.id).isEmpty())
            assertEquals(0L,a.syncDao().outboxSize()); assertEquals(0L,b.syncDao().outboxSize())
            assertTrue(a.syncDao().seriesConflicts().isEmpty() && b.syncDao().seriesConflicts().isEmpty())
            assertTrue(a.syncDao().conflicts().isEmpty() && b.syncDao().conflicts().isEmpty())
            assertEquals(2,b.reminderDao().getAllForBackup().size)
            assertEquals(control.title,b.reminderDao().getById(control.id)?.title)
            assertEquals("scheduled",b.reminderDao().getById(control.id)?.kind)
            assertTrue(b.reminderDao().getActive().none { it.id == root.id })
            // Reopen the persistent peer and replay cloud inventory again.
            databases.remove(b); b.close(); b = database(phoneFile)
            assertTrue(cloud.session(b).synchronize().complete)
            assertTrue(cloud.session(a).synchronize().complete)
            assertEquals(inboxA.scheduleEpoch,b.reminderDao().getById(root.id)?.scheduleEpoch)
            assertTrue(b.occurrenceDao().getForSeries(root.id).isEmpty())
            val newDue = due.plusDays(4)
            ReminderRepository(b).scheduleInbox(requireNotNull(b.reminderDao().getById(root.id)),newDue)
            assertTrue(cloud.session(b).synchronize().complete); assertTrue(cloud.session(a).synchronize().complete)
            val next = requireNotNull(a.reminderDao().getById(root.id))
            assertEquals("scheduled",next.kind); assertEquals("once",next.repeat)
            assertNotEquals(oldEpoch,next.scheduleEpoch); assertNotEquals(inboxA.scheduleEpoch,next.scheduleEpoch)
            assertEquals(ReminderDates.formatStorage(newDue),next.dueLocal)
            assertTrue(a.occurrenceDao().getForSeries(root.id).isEmpty() && b.occurrenceDao().getForSeries(root.id).isEmpty())
            val stale = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(a).skip(root.id,listOf(moved.originalSlot),moved.effectiveLocal,expectedEpoch=oldEpoch)
            assertTrue(stale.stale)
            repeat(2) {
                assertTrue(cloud.session(a).synchronize().complete); assertTrue(cloud.session(b).synchronize().complete)
                assertEquals(2,a.reminderDao().getAllForBackup().size); assertEquals(2,b.reminderDao().getAllForBackup().size)
            }
            assertEquals(0L,a.syncDao().outboxSize()); assertEquals(0L,b.syncDao().outboxSize())
        }
    }

    @Test fun equalNumericCrossAuthorScheduleStampCannotProveWholeSeriesConversionEvenWithExactObservedRoot() = runBlocking<Unit> {
        for (advance in listOf(0L,1L)) {
            val cloud=Cloud()
            val a=database(); val b=database()
            cloud.connect(a); cloud.connect(b); activatePair(cloud,a,b)
            val due=java.time.LocalDate.now().plusDays(4).atTime(10,0)
            val root=item.copy(id="equal-counter-series",title="Серия",repeat="daily",
                dueLocal=ReminderDates.formatStorage(due),scheduleEpoch="00000000-0000-4000-8000-000000000031")
            ReminderRepository(a).save(root)
            assertTrue(cloud.session(a).synchronize().complete); assertTrue(cloud.session(b).synchronize().complete)
            val local=requireNotNull(b.reminderDao().getById(root.id))
            val row=requireNotNull(b.syncDao().record(ReminderSyncCollections.REMINDERS,root.id))
            val previous=SyncChange(row.recordId,SyncRevision(row.counter,row.deviceId),row.payload,row.schemaVersion)
            val from=SeriesFieldMerge.revisions(previous)[1]
            val author="zz-equal-counter-proof-author"
            val to=SyncRevision(from.counter+advance,author)
            assertTrue("Author order alone also selects the equal-counter candidate",to>from)
            val inbox=local.copy(kind="inbox",dueLocal=null,repeat="once",scheduleEpoch="00000000-0000-4000-8000-000000000032",inboxRank=1024L,lastHandledLocal=null)
            val incoming=SeriesFieldMerge.stamp(SyncChange(root.id,to,ReminderSyncCodec.encode(inbox,2),2),previous)
            assertEquals(to,SeriesFieldMerge.revisions(incoming)[1])
            val space=requireNotNull(b.syncDao().connection()).spaceId
            val active=cloud.snapshots.map { (name,raw) -> ReminderSnapshot.decode(space,name,raw) }
                .single { it.writer==InboxGate.controlWriter(space) && it.gate?.phase=="active" }
            val records=listOf(SyncEnvelope(ReminderSyncCollections.REMINDERS,previous),
                SyncEnvelope(ReminderSyncCollections.REMINDERS,incoming))
            val seen=records.groupBy { it.revision.deviceId }.mapValues { it.value.maxOf { row -> row.revision.counter } }
            val observed=ReminderSnapshot(space,author,1,records,seen,requireNotNull(active.gate).peer(false))
            val bytes=observed.encode(); cloud.files[observed.key(bytes).name]=bytes
            // Use a real fresh verified inventory so the old schedule and the
            // new schedule are both present in the converting author's head.
            val proof=cloud.snapshotSessionForProof(b)
            proof.read(space,false)
            assertEquals("Equal numeric counter is concurrent, even with exact cross-author observation; counter+1 proves causality",
                advance>0,proof.canAcceptObservedScheduleAdvance(local,previous,incoming))
        }
    }

    @Test fun concurrentExplicitSeriesScheduleEditStillRequiresNormalConflictChoice() = runBlocking<Unit> {
        val cloud=Cloud()
        val a=database(); val b=database()
        cloud.connect(a); cloud.connect(b); activatePair(cloud,a,b)
        val due=java.time.LocalDate.now().plusDays(4).atTime(9,0)
        val epoch="00000000-0000-4000-8000-000000000031"
        val root=item.copy(id="series-conflict-inbox",title="Серия",repeat="daily",scheduleEpoch=epoch,dueLocal=ReminderDates.formatStorage(due))
        ReminderRepository(a).save(root)
        assertTrue(cloud.session(a).synchronize().complete); assertTrue(cloud.session(b).synchronize().complete)
        val currentA=requireNotNull(a.reminderDao().getById(root.id))
        val currentB=requireNotNull(b.reminderDao().getById(root.id))
        ReminderRepository(b).saveEdit(currentB.copy(dueLocal=ReminderDates.formatStorage(due.plusDays(1))),false,currentB)
        val queued=b.syncDao().pending(Int.MAX_VALUE)
        ReminderRepository(a).returnToInbox(currentA,a.occurrenceDao().getForSeries(root.id))
        assertTrue(cloud.session(a).synchronize().complete)
        val held=cloud.session(b).synchronize()
        assertFalse("Competing explicit schedule must not be silently discarded",held.complete)
        assertTrue(b.syncDao().seriesConflicts().any { it.recordId==root.id })
        assertTrue(b.syncDao().pending(Int.MAX_VALUE).containsAll(queued))
        val displayed=loadSyncConflictViews(b).single { it.kind==ConflictKind.SERIES }
        val scope=ConflictDeliveryScope(requireNotNull(b.syncDao().connection()).spaceId,UUID.randomUUID().toString())
        assertEquals(ConflictOutcome.RESOLVED,cloud.session(b).resolveSeriesConflict(root.id,false,
            requireNotNull(displayed.series),scope,{}, { true }).outcome)
        assertTrue(cloud.session(b).synchronize().complete); assertTrue(cloud.session(a).synchronize().complete)
        assertEquals("inbox",b.reminderDao().getById(root.id)?.kind)
        assertEquals("inbox",a.reminderDao().getById(root.id)?.kind)
        assertTrue(a.occurrenceDao().getForSeries(root.id).isEmpty() && b.occurrenceDao().getForSeries(root.id).isEmpty())
    }

    @Test fun unacceptedLegacyRecurringTerminalRequiresExplicitConfirmationAndConverges() = runBlocking<Unit> {
        for(provider in listOf(SyncProvider.WEBDAV,SyncProvider.MAIL,SyncProvider.YANDEX)) {
            val cloud=Cloud(provider)
            val file="confirmed-legacy-${provider.name}-${UUID.randomUUID()}.db"
            var db=database(file)
            val peer=database()
            val today=java.time.LocalDate.now()
            val root=item.copy(id="confirmed-legacy-series",title="Синтетическое дело",
                dueLocal=ReminderDates.formatStorage(today.plusDays(3).atTime(9,0)))
            val old=oldSkip(root,today.minusDays(4).atTime(9,0))
            val rootRow=SyncEnvelope(ReminderSyncCollections.REMINDERS,SyncChange(root.id,SyncRevision(10,"peer-a"),ReminderSyncCodec.encode(root)))
            val fact=SyncEnvelope(ReminderSyncCollections.OCCURRENCES,SyncChange(old.id,SyncRevision(200,"peer-a"),ReminderOccurrenceCodec.encode(old)))
            fun head(seq:Long,rows:List<SyncEnvelope>) {
                cloud.snapshots.filter { (name,raw)->ReminderSnapshot.decode(legacyIdentity.id,name,raw).writer=="peer-a" }.keys
                    .forEach { cloud.files.remove(it) }
                val seen=rows.groupBy { it.revision.deviceId }.mapValues { it.value.maxOf { e->e.revision.counter } }
                val snap=ReminderSnapshot(legacyIdentity.id,"peer-a",seq,rows,seen)
                val raw=snap.encode();cloud.files[snap.key(raw).name]=raw
            }
            cloud.files[SyncSpaceIdentity.OBJECT_NAME]=legacyIdentity.encode();cloud.hasChild=true
            head(1,listOf(rootRow));cloud.connect(db);cloud.connect(peer)
            assertNull(db.syncDao().record(ReminderSyncCollections.OCCURRENCES,old.id))
            head(2,listOf(rootRow,fact))
            repeat(2) {
                assertFalse("No accepted baseline must await an explicit decision",cloud.session(db).synchronize().complete)
                val shown=loadSyncConflictViews(db).single()
                assertTrue(requireNotNull(shown.snapshot).unacceptedHistorical)
                assertEquals(emptyList<HistoricalOccurrenceVariant>(),shown.snapshot.historicalVariants)
                assertEquals("skipped",shown.localAction?.state)
                assertNull(db.syncDao().record(ReminderSyncCollections.OCCURRENCES,old.id))
                assertNull(db.occurrenceDao().getById(old.id))
                assertEquals(0L,db.syncDao().outboxSize())
            }
            val shown=loadSyncConflictViews(db).single()
            val scope=ConflictDeliveryScope(requireNotNull(db.syncDao().connection()).spaceId,UUID.randomUUID().toString())
            val expectation=requireNotNull(shown.snapshot).expectation
            assertEquals(ConflictOutcome.RESOLVED,cloud.session(db).resolveConflict(old.id,true,expectation,scope,{}, { true }).outcome)
            val queued=db.syncDao().pending(Int.MAX_VALUE).single { it.recordId==old.id }
            val witness=ReminderOccurrenceCodec.decode(old.id,requireNotNull(queued.payload))
            assertEquals(200L,witness.baseCounter);assertEquals("peer-a",witness.baseDevice)
            assertEquals("skipped",witness.state);assertNull(witness.effectiveLocal)
            assertTrue(queued.counter>200)
            assertTrue(cloud.session(db).synchronize().complete)
            assertTrue(cloud.session(peer).synchronize().complete)
            assertTrue(loadSyncConflictViews(peer).isEmpty())
            assertEquals(root,peer.reminderDao().getById(root.id))
            assertTrue(peer.occurrenceDao().getById(old.id)?.stateValue()?.isDeliverable != true)
            // A later ordinary closed slot and a separate change cause
            // re-compaction. The actual reviewed fact and witness persist.
            val later=oldSkip(root,today.minusDays(2).atTime(9,0))
            SyncJournal(db).recordLocal(ReminderSyncCollections.OCCURRENCES,later.id) {
                db.occurrenceDao().save(later); ReminderOccurrenceCodec.encode(later)
            }
            ReminderRepository(db).save(item.copy(id="confirmed-independent",title="Независимое дело"))
            assertTrue(cloud.session(db).synchronize().complete)
            // New peers need not confirm again after the explicit proof is present.
            val newDb=database();cloud.connect(newDb)
            assertTrue(cloud.session(newDb).synchronize().complete)
            assertTrue(loadSyncConflictViews(newDb).isEmpty())
            assertTrue(newDb.occurrenceDao().getById(old.id)?.stateValue()?.isDeliverable!=true)
            assertEquals(root,newDb.reminderDao().getById(root.id))
            val all=cloud.snapshots.flatMap { (name,raw)->ReminderSnapshot.decode(legacyIdentity.id,name,raw).records }.distinctBy { it.revision }
            val rows=all.filter { it.collection==ReminderSyncCollections.OCCURRENCES && it.change.recordId==old.id }
            assertTrue(fact in rows)
            val confirmed=rows.maxBy { it.revision }
            assertNotNull(confirmedLegacyTerminalPair(confirmed,rows))
            db.close();db=database(file)
            repeat(2) { assertTrue(cloud.session(db).synchronize().complete) }
            assertTrue(loadSyncConflictViews(db).isEmpty())
            assertEquals(0L,db.syncDao().outboxSize())
            assertEquals(root,db.reminderDao().getById(root.id))
            assertTrue(db.occurrenceDao().getForSeries(root.id).none { it.stateValue()?.isDeliverable == true })
            assertFalse(db.reminderDao().getAllForBackup().any { it.id.startsWith("restore-slot-") })
        }
    }

    @Test fun unacceptedLegacyReviewRejectsStaleRivalAndSchedule() = runBlocking<Unit> {
        for(changeRoot in listOf(false,true)) {
            val cloud=Cloud();val db=database()
            val today=java.time.LocalDate.now()
            val root=item.copy(id="confirmed-stale",dueLocal=ReminderDates.formatStorage(today.plusDays(3).atTime(9,0)))
            val old=oldSkip(root,today.minusDays(4).atTime(9,0))
            val rootRow=SyncEnvelope(ReminderSyncCollections.REMINDERS,SyncChange(root.id,SyncRevision(10,"peer-a"),ReminderSyncCodec.encode(root)))
            val fact=SyncEnvelope(ReminderSyncCollections.OCCURRENCES,SyncChange(old.id,SyncRevision(200,"peer-a"),ReminderOccurrenceCodec.encode(old)))
            fun head(writer:String,seq:Long,rows:List<SyncEnvelope>) {
                cloud.snapshots.filter { (name,raw)->ReminderSnapshot.decode(legacyIdentity.id,name,raw).writer==writer }.keys
                    .forEach { cloud.files.remove(it) }
                val seen=rows.groupBy { it.revision.deviceId }.mapValues { it.value.maxOf { e->e.revision.counter } }
                val snap=ReminderSnapshot(legacyIdentity.id,writer,seq,rows,seen)
                val raw=snap.encode();cloud.files[snap.key(raw).name]=raw
            }
            cloud.files[SyncSpaceIdentity.OBJECT_NAME]=legacyIdentity.encode();cloud.hasChild=true
            head("peer-a",1,listOf(rootRow));cloud.connect(db)
            head("peer-a",2,listOf(rootRow,fact))
            assertFalse(cloud.session(db).synchronize().complete)
            val shown=loadSyncConflictViews(db).single()
            val expected=requireNotNull(shown.snapshot).expectation
            val scope=ConflictDeliveryScope(requireNotNull(db.syncDao().connection()).spaceId,UUID.randomUUID().toString())
            if(changeRoot) {
                // Local editing of that series is correctly guarded while
                // a review exists; an already-connected remote owner can
                // still change its schedule while this dialog is open.
                val next=root.copy(dueLocal=ReminderDates.formatStorage(today.plusDays(5).atTime(9,0)))
                val nextRoot=SyncEnvelope(ReminderSyncCollections.REMINDERS,
                    SyncChange(root.id,SyncRevision(201,"peer-a"),ReminderSyncCodec.encode(next)))
                head("peer-a",3,listOf(nextRoot,fact))
            } else {
                val open=old.copy(state="moved",effectiveLocal=ReminderDates.formatStorage(old.originalDateTime()!!.plusHours(2)))
                val rival=SyncEnvelope(ReminderSyncCollections.OCCURRENCES,SyncChange(old.id,SyncRevision(201,"peer-b"),ReminderOccurrenceCodec.encode(open)))
                head("peer-b",1,listOf(rootRow,rival))
            }
            assertEquals(ConflictOutcome.STALE,cloud.session(db).resolveConflict(old.id,true,expected,scope,{}, { true }).outcome)
            // The conflict refresh may record the exact immutable cloud
            // fact as the pre-existing multi-variant review baseline, but
            // a stale click must never create a newer local decision.
            val recorded=db.syncDao().record(ReminderSyncCollections.OCCURRENCES,old.id)
            if(recorded!=null) {
                assertEquals(fact.revision.counter,recorded.counter)
                assertEquals(fact.revision.deviceId,recorded.deviceId)
                assertEquals(fact.change.payload,recorded.payload)
            }
            assertTrue(db.syncDao().pending(Int.MAX_VALUE).none { it.recordId==old.id })
            assertTrue(db.occurrenceDao().getById(old.id)?.stateValue()?.isDeliverable != true)
            if(!changeRoot) {
                assertFalse(cloud.session(db).synchronize().complete)
                val reloaded=loadSyncConflictViews(db).single()
                assertTrue(reloaded.historicalActions?.any { it.second?.state=="moved" } == true)
                assertEquals("skipped",reloaded.localAction?.state)
                assertEquals(root,db.reminderDao().getById(root.id))
            } else {
                assertEquals(ReminderDates.formatStorage(today.plusDays(5).atTime(9,0)),db.reminderDao().getById(root.id)?.dueLocal)
            }
        }
    }

    @Test fun confirmedLegacyTerminalProofSurvivesLaterCompactionButNotInvalidOrigins() {
        val day=java.time.LocalDate.of(2035,2,10)
        val root=item.copy(dueLocal=ReminderDates.formatStorage(day.plusDays(4).atTime(9,0)))
        val old=oldSkip(root,day.minusDays(4).atTime(9,0))
        val later=oldSkip(root,day.minusDays(2).atTime(9,0))
        fun row(action:dev.mishakov.pockethub.data.ReminderOccurrenceEntity,n:Long,a:String)=SyncEnvelope(
            ReminderSyncCollections.OCCURRENCES,SyncChange(action.id,SyncRevision(n,a),ReminderOccurrenceCodec.encode(action)))
        val rootEnvelope=SyncEnvelope(ReminderSyncCollections.REMINDERS,SyncChange(root.id,SyncRevision(10,"a"),ReminderSyncCodec.encode(root)))
        val fact=row(old,20,"a")
        val witness=row(old.copy(baseCounter=20,baseDevice="a"),21,"a")
        val latest=row(later,30,"b")
        assertEquals(listOf(witness,fact),confirmedLegacyTerminalPair(witness,listOf(witness,fact)))
        assertNull(confirmedLegacyTerminalPair(witness,listOf(witness)))
        assertNull(confirmedLegacyTerminalPair(row(old.copy(baseCounter=20,baseDevice="a"),20,"z"),listOf(fact)))
        assertNull(confirmedLegacyTerminalPair(witness,listOf(row(old.copy(state="completed",effectiveLocal=old.originalSlot),20,"a"))))
        val sameLater=row(old,25,"a")
        assertEquals(listOf(witness,fact),confirmedLegacyTerminalHistory(sameLater,listOf(fact,witness,sameLater)))
        assertTrue(compactReminderRecords(listOf(rootEnvelope,fact,witness,sameLater,latest),day).containsAll(listOf(fact,witness,sameLater,latest)))
        val rows=listOf(rootEnvelope,fact,witness,latest)
        val compacted=compactReminderRecords(rows,day)
        assertTrue(compacted.containsAll(listOf(fact,witness,latest)))
        assertTrue(compactReminderRecords(compacted,day.plusDays(1)).containsAll(listOf(fact,witness,latest)))
        assertFalse(compactReminderRecords(listOf(rootEnvelope,fact,latest),day).contains(fact))
        val deleted=SyncEnvelope(ReminderSyncCollections.REMINDERS,SyncChange(root.id,SyncRevision(50,"a"),null))
        assertTrue(compactReminderRecords(rows+deleted,day).none { it.collection==ReminderSyncCollections.OCCURRENCES })
    }

    /** CI pair harness adds @Test to this native Room entry point. */
    fun historicalConfirmedLegacyNativeWindowsStages() = runBlocking<Unit> {
        val folder=File(requireNotNull(System.getenv("HISTORICAL_OCCURRENCE_PAIR")))
        val entries=requireNotNull(File(folder,"unresolved").listFiles()).filter { it.isFile }.associate { it.name to it.readText(Charsets.UTF_8) }
        require(entries.keys.all { it==SyncSpaceIdentity.OBJECT_NAME || SnapshotKey.allows(it) })
        val space=SyncSpaceIdentity.decode(requireNotNull(entries[SyncSpaceIdentity.OBJECT_NAME])).id
        val heads=entries.filterKeys(SnapshotKey::allows).map { (key,raw)->SnapshotKey.parse(key) to ReminderSnapshot.decode(space,key,raw) }
        assertTrue(validateInboxInventory(space,heads).activePhase)
        val rootId="historical-confirm-series"
        val controlId="historical-confirm-control"
        val all=heads.flatMap { it.second.records }.distinctBy { it.revision }
        val closed=all.single { it.collection==ReminderSyncCollections.OCCURRENCES && occurrenceOf(it)?.seriesId==rootId }
        assertTrue(terminalOccurrence(closed));assertEquals(1,closed.change.schemaVersion)
        assertNull(occurrenceOf(closed)?.baseCounter);assertEquals("skipped",occurrenceOf(closed)?.state)
        val cloud=Cloud();cloud.files.putAll(entries);cloud.hasChild=true
        val file="historical-confirm-pair-${UUID.randomUUID()}.db"
        var db=database(file);cloud.connect(db)
        // Model an established installation without an accepted local
        // journal for this known old fact, as in the Windows fixture.
        db.syncDao().deleteRecord(ReminderSyncCollections.OCCURRENCES,closed.change.recordId)
        db.occurrenceDao().delete(closed.change.recordId)
        val roots=setOf(rootId,controlId).associateWith { requireNotNull(db.reminderDao().getById(it)) }
        repeat(2) {
            assertFalse(cloud.session(db).synchronize().complete)
            val review=loadSyncConflictViews(db).single()
            assertEquals(closed.change.recordId,review.recordId);assertTrue(requireNotNull(review.snapshot).unacceptedHistorical)
            assertTrue(requireNotNull(review.historicalActions).isEmpty())
            assertNull(db.syncDao().record(ReminderSyncCollections.OCCURRENCES,review.recordId))
        }
        val review=loadSyncConflictViews(db).single()
        val scope=ConflictDeliveryScope(space,UUID.randomUUID().toString())
        assertEquals(ConflictOutcome.RESOLVED,cloud.session(db).resolveConflict(review.recordId,true,requireNotNull(review.snapshot).expectation,scope,{}, { true }).outcome)
        val independent=item.copy(id="historical-confirm-android-independent",title="Независимое дело Android")
        ReminderRepository(db).save(independent)
        assertTrue(cloud.session(db).synchronize().complete)
        db.close();db=database(file)
        repeat(2) { assertTrue(cloud.session(db).synchronize().complete) }
        assertTrue(loadSyncConflictViews(db).isEmpty());assertEquals(0L,db.syncDao().outboxSize())
        for((id,root) in roots) assertEquals(root,db.reminderDao().getById(id))
        assertTrue(db.occurrenceDao().getForSeries(rootId).none { it.stateValue()?.isDeliverable==true })
        assertEquals(independent.title,db.reminderDao().getById(independent.id)?.title)
        val rows=cloud.snapshots.flatMap { (name,raw)->ReminderSnapshot.decode(space,name,raw).records }.distinctBy { it.revision }
            .filter { it.change.recordId==closed.change.recordId && it.collection==ReminderSyncCollections.OCCURRENCES }
        assertTrue(closed in rows)
        assertNotNull(confirmedLegacyTerminalPair(rows.maxBy { it.revision },rows))
        val fresh=database();cloud.connect(fresh)
        assertTrue(cloud.session(fresh).synchronize().complete)
        assertTrue(loadSyncConflictViews(fresh).isEmpty())
        assertTrue(fresh.occurrenceDao().getForSeries(rootId).none { it.stateValue()?.isDeliverable==true })
        for((id,root) in roots) assertEquals(root,fresh.reminderDao().getById(id))
        val reply=File(folder,"resolved");check(reply.isDirectory || reply.mkdirs())
        cloud.files.filterKeys { it==SyncSpaceIdentity.OBJECT_NAME || SnapshotKey.allows(it) }
            .forEach { (key,raw)->File(reply,key).writeText(raw,Charsets.UTF_8) }
        println("PASS native Android Room: one known legacy terminal exact no-baseline review, explicit actual witness, restart, new installation, unchanged schedules and independent upload")
    }

    /** CI pair harness adds @Test to this exact native Room entry point. */
    fun historicalExcludedNativeWindowsStages() = runBlocking<Unit> {
        val folder=File(requireNotNull(System.getenv("HISTORICAL_OCCURRENCE_PAIR")))
        val entries=requireNotNull(File(folder,"unresolved").listFiles()).filter { it.isFile }
            .associate { it.name to it.readText(Charsets.UTF_8) }
        require(entries.keys.all { it==SyncSpaceIdentity.OBJECT_NAME || SnapshotKey.allows(it) })
        val space=SyncSpaceIdentity.decode(requireNotNull(entries[SyncSpaceIdentity.OBJECT_NAME])).id
        val heads=entries.filterKeys(SnapshotKey::allows).map { (key,raw)->SnapshotKey.parse(key) to ReminderSnapshot.decode(space,key,raw) }
        assertTrue(validateInboxInventory(space,heads).activePhase)
        val all=heads.flatMap { it.second.records }.distinctBy { it.revision }
        val rootIds=setOf("historical-pair-a","historical-pair-b")
        val controlId="historical-pair-control"
        val closed=all.filter { it.collection==ReminderSyncCollections.OCCURRENCES &&
            occurrenceOf(it)?.seriesId in rootIds && terminalOccurrence(it) }.groupBy { it.change.recordId }.values.map { it.maxBy { row->row.revision } }
        assertEquals("exact ten synthetic past excluded terminal baselines",10,closed.size)
        val cloud=Cloud()
        cloud.files.putAll(entries);cloud.hasChild=true
        val file="historical-pair-"+UUID.randomUUID()+".db"
        var db=database(file)
        cloud.connect(db)
        // Simulate pre-existing accepted terminal journal as on the Windows
        // installation. These are exact exported verified envelopes, not
        // guessed closure or a modified user database.
        for (row in closed) {
            val r=row.change
            db.syncDao().saveRecord(SyncRecordEntity(row.collection,r.recordId,r.revision.counter,r.revision.deviceId,r.payload,r.schemaVersion))
            db.occurrenceDao().delete(r.recordId)
        }
        val roots=(rootIds+controlId).associateWith { requireNotNull(db.reminderDao().getById(it)) }
        assertTrue(rootIds.all { roots.getValue(it).repeat=="daily" })
        val independent=item.copy(id="historical-pair-android-independent",title="Независимое дело Android")
        ReminderRepository(db).save(independent)
        val pass=cloud.session(db).synchronize()
        assertFalse(pass.complete)
        assertTrue("Independent current edit must publish despite unresolved old branches",pass.uploaded>0)
        val views=loadSyncConflictViews(db)
        assertEquals("nine genuine reviews, one exact terminal consensus",9,views.size)
        assertTrue(views.all { it.historicalActions?.isNotEmpty()==true && it.invalidOccurrence })
        val skippedBaseline=closed.single { e->views.none { it.recordId==e.change.recordId } }
        assertNull(occurrenceOf(skippedBaseline)?.baseCounter)
        assertEquals(0L,db.syncDao().outboxSize())
        repeat(9) { step ->
            val review=loadSyncConflictViews(db).sortedBy { it.recordId }.first()
            val scope=ConflictDeliveryScope(space,UUID.randomUUID().toString())
            val answer=cloud.session(db).resolveConflict(review.recordId,true,requireNotNull(review.snapshot).expectation,scope,{}, { true })
            assertEquals("actual review ${step+1}",ConflictOutcome.RESOLVED,answer.outcome)
            val after=cloud.session(db).synchronize()
            assertEquals("remaining reviews after exact closure",8-step,loadSyncConflictViews(db).size)
            if(step==8) assertTrue(after.complete)
        }
        assertTrue(cloud.session(db).synchronize().complete)
        db.close(); db=database(file)
        assertTrue(cloud.session(db).synchronize().complete)
        assertTrue(cloud.session(db).synchronize().complete)
        assertTrue(loadSyncConflictViews(db).isEmpty())
        assertEquals(0L,db.syncDao().outboxSize())
        for((id,root) in roots) assertEquals("original schedule $id",root,db.reminderDao().getById(id))
        assertEquals(independent.title,db.reminderDao().getById(independent.id)?.title)
        assertTrue(rootIds.all { id->db.occurrenceDao().getForSeries(id).none { it.stateValue()?.isDeliverable==true && it.originalDateTime()?.toLocalDate()?.let { d->d<java.time.LocalDate.now() }==true } })
        val reply=File(folder,"resolved");check(reply.isDirectory || reply.mkdirs())
        cloud.files.filterKeys { it==SyncSpaceIdentity.OBJECT_NAME || SnapshotKey.allows(it) }
            .forEach { (key,raw)->File(reply,key).writeText(raw,Charsets.UTF_8) }
        println("PASS native Android Room: ten exact historical terminal baselines, nine explicit reviews, one legacy consensus, unaffected upload, zero repeat/restart partial, exported actual resolved snapshots")
    }

    /** External pair harness adds @Test only to this fixture method; no local data.
     * It exercises real Windows snapshots through the native Android Room session. */
    fun seriesInboxNativeWindowsStages() = runBlocking<Unit> {
        val folder = File(requireNotNull(System.getenv("SERIES_INBOX_PAIR")))
        val expectedRoot = "series-inbox-pair"
        val controlId = "series-inbox-control"
        val oldEpoch = "00000000-0000-4000-8000-000000000031"
        val inboxEpoch = "00000000-0000-4000-8000-000000000032"
        val nextEpoch = "00000000-0000-4000-8000-000000000033"
        val nextDue = java.time.LocalDateTime.parse("2035-02-12T09:00:00")
        fun stage(cloud: Cloud,name: String,previous: Set<String> = emptySet()): Set<String> {
            val entries = requireNotNull(File(folder,name).listFiles()).filter { it.isFile }
                .associate { it.name to it.readText(Charsets.UTF_8) }
            require(entries.keys.all { it == SyncSpaceIdentity.OBJECT_NAME || SnapshotKey.allows(it) })
            val marker = requireNotNull(entries[SyncSpaceIdentity.OBJECT_NAME])
            val space = SyncSpaceIdentity.decode(marker).id
            val heads=entries.filterKeys(SnapshotKey::allows).map { (key,raw) -> SnapshotKey.parse(key) to ReminderSnapshot.decode(space,key,raw) }
            assertTrue("Windows exported active v3 inventory",validateInboxInventory(space,heads).activePhase)
            previous.forEach { cloud.files.remove(it) }
            cloud.files.putAll(entries); cloud.hasChild=true
            return entries.keys
        }
        suspend fun checkRoot(db: ReminderDatabase,kind: String,epoch: String,deadline: String?) {
            val row = requireNotNull(db.reminderDao().getById(expectedRoot))
            assertEquals("pair root title","Зарядка",row.title); assertEquals("pair root kind",kind,row.kind)
            assertEquals("pair root epoch",epoch,row.scheduleEpoch); assertEquals("pair root deadline",deadline,row.dueLocal)
            assertEquals("same-title control present","Зарядка",db.reminderDao().getById(controlId)?.title)
            assertEquals("same-title control remains scheduled","scheduled",db.reminderDao().getById(controlId)?.kind)
            assertEquals("pair fixture contains exactly two root IDs",setOf(expectedRoot,controlId),db.reminderDao().getAllForBackup().map{it.id}.toSet())
            if (kind == "inbox") assertTrue(db.reminderDao().getActive().none { it.id==expectedRoot })
        }
        val incoming = Cloud()
        val db = database()
        var prev = stage(incoming,"scheduled")
        incoming.connect(db)
        checkRoot(db,"scheduled",oldEpoch,"2035-02-08T10:00:00")
        val scheduled = requireNotNull(db.reminderDao().getById(expectedRoot))
        assertEquals("scheduled fixture recurrence","daily",scheduled.repeat)
        assertEquals("scheduled fixture exact old slot states",setOf("moved","snoozed"),db.occurrenceDao().getForSeries(expectedRoot).map { it.state }.toSet())
        prev=stage(incoming,"converted",prev)
        assertTrue(incoming.session(db).synchronize().complete)
        checkRoot(db,"inbox",inboxEpoch,null)
        assertTrue(db.occurrenceDao().getForSeries(expectedRoot).isEmpty())
        assertTrue(incoming.session(db).synchronize().complete)
        stage(incoming,"rescheduled",prev)
        assertTrue(incoming.session(db).synchronize().complete)
        checkRoot(db,"scheduled",nextEpoch,ReminderDates.formatStorage(nextDue))
        assertEquals("once",db.reminderDao().getById(expectedRoot)?.repeat)
        assertTrue(db.occurrenceDao().getForSeries(expectedRoot).isEmpty())
        assertTrue(incoming.session(db).synchronize().complete)
        assertEquals(0L,db.syncDao().outboxSize())
        assertTrue(db.syncDao().conflicts().isEmpty() && db.syncDao().seriesConflicts().isEmpty())

        // A separate native Android installation performs the actual local
        // conversion using the Windows scheduled state, exports the resulting
        // snapshots after assigning a one-off deadline, and returns to Windows.
        val outgoing=Cloud()
        val phone=database()
        stage(outgoing,"scheduled"); outgoing.connect(phone)
        val before=requireNotNull(phone.reminderDao().getById(expectedRoot))
        val repository=ReminderRepository(phone)
        repository.returnToInbox(before,phone.occurrenceDao().getForSeries(expectedRoot))
        val inbox=requireNotNull(phone.reminderDao().getById(expectedRoot))
        assertEquals("inbox",inbox.kind); assertNotEquals(oldEpoch,inbox.scheduleEpoch)
        assertTrue(outgoing.session(phone).synchronize().complete)
        fun exportReply(name: String) {
            val reply=File(folder,name); check(reply.isDirectory || reply.mkdirs())
            outgoing.files.filterKeys { it == SyncSpaceIdentity.OBJECT_NAME || SnapshotKey.allows(it) }
                .forEach { (key,raw) -> File(reply,key).writeText(raw,Charsets.UTF_8) }
        }
        exportReply("reply-inbox")
        repository.scheduleInbox(inbox,nextDue)
        val actual=requireNotNull(phone.reminderDao().getById(expectedRoot))
        assertEquals("once",actual.repeat); assertNotEquals(inbox.scheduleEpoch,actual.scheduleEpoch)
        assertNotEquals(oldEpoch,actual.scheduleEpoch); assertEquals(ReminderDates.formatStorage(nextDue),actual.dueLocal)
        assertTrue(outgoing.session(phone).synchronize().complete)
        assertTrue(phone.occurrenceDao().getForSeries(expectedRoot).isEmpty())
        assertEquals(0L,phone.syncDao().outboxSize())
        exportReply("reply")
        println("PASS native Android Room imported exact Windows scheduled / Inbox / one-off stages and exported actual fresh-epoch Android conversion")
    }

    @Test fun deliveredUnclosedPreviousOnceRequiresExplicitFutureDeadlineChoiceAndProtectsConcurrentAction() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV, SyncProvider.MAIL, SyncProvider.YANDEX)) {
            val cloud = Cloud(provider)
            val pc = database()
            val phone = database()
            val date = java.time.LocalDate.now()
            val previous = date.minusDays(12).atTime(12,25)
            val future = date.plusDays(1).atTime(12,25)
            val root = item.copy(id = "legacy-once",repeat = "once",dueLocal = ReminderDates.formatStorage(previous))
            ReminderRepository(pc).save(root)
            cloud.connect(pc)
            cloud.connect(phone)
            activatePair(cloud,pc,phone)
            // Exact legacy local delivery marker (never sent to cloud).
            assertEquals(1,phone.reminderDao().markHandled(root.id,requireNotNull(root.dueLocal),requireNotNull(root.dueLocal)))
            assertFalse(requireNotNull(phone.reminderDao().getById(root.id)).active)
            val old = requireNotNull(pc.reminderDao().getById(root.id))
            ReminderRepository(pc).saveEdit(old.copy(dueLocal = ReminderDates.formatStorage(future)),false,old)
            assertTrue(cloud.session(pc).synchronize().complete)
            // This is the exact persistent conflict shape produced by beta.1:
            // the user already chose “resolve later”, with both revisions saved.
            val localRevision = requireNotNull(phone.syncDao().record(ReminderSyncCollections.REMINDERS,root.id))
            val remoteRevision = requireNotNull(pc.syncDao().record(ReminderSyncCollections.REMINDERS,root.id))
            val localProjection = requireNotNull(phone.reminderDao().getById(root.id))
            val persisted = SeriesConflictSnapshot(root.id,SeriesConflictCodec.SCHEDULE,
                ReminderSyncCodec.encode(localProjection),remoteRevision.payload,
                remoteRevision.counter,remoteRevision.deviceId,localRevision.counter,localRevision.deviceId,
                System.currentTimeMillis(), historyDigest(""))
            phone.syncDao().saveRecord(SyncRecordEntity(ReminderSyncCollections.LOCAL_SERIES_CONFLICT,root.id,
                remoteRevision.counter,remoteRevision.deviceId,SeriesConflictCodec.encode(persisted),1))
            assertEquals(1,phone.syncDao().seriesConflicts().size)
            // A delivered notification alone does not prove completion; a
            // retry must preserve that choice instead of deciding for the user.
            assertFalse(cloud.session(phone).synchronize().complete)
            val shown = loadSyncConflictViews(phone).single()
            assertFalse("Safe explicit future replan should be offered",shown.deletionBlocked)
            assertEquals(root.dueLocal,phone.reminderDao().getById(root.id)?.dueLocal)
            val scope = ConflictDeliveryScope(requireNotNull(phone.syncDao().connection()).spaceId,UUID.randomUUID().toString())
            val chosen = cloud.session(phone).resolveSeriesConflict(root.id,false,requireNotNull(shown.series),scope,{}, { true })
            assertEquals(ConflictOutcome.RESOLVED,chosen.outcome)
            assertTrue("Explicit future replan must be delivered",cloud.session(phone).synchronize().complete)
            assertTrue(cloud.session(pc).synchronize().complete)
            val replanned = requireNotNull(phone.reminderDao().getById(root.id))
            assertEquals(ReminderDates.formatStorage(future),replanned.dueLocal)
            assertNull(replanned.lastHandledLocal)
            assertTrue(replanned.active)
            assertEquals(0L,phone.syncDao().outboxSize())
            assertTrue(phone.syncDao().seriesConflicts().isEmpty())

            // A genuinely unobserved concurrent action on the current slot
            // is not swept away by a remote schedule edit.
            val slot = requireNotNull(replanned.dueLocal)
            val actions = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(phone)
            assertTrue(actions.move(root.id,listOf(slot),slot,future.plusHours(2)).applied)
            val movedId = dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(root.id,future)
            assertEquals(1,phone.occurrenceDao().markDelivered(movedId,ReminderDates.formatStorage(future.plusHours(2))))
            val queued = phone.syncDao().pending(Int.MAX_VALUE)
            val pcCurrent = requireNotNull(pc.reminderDao().getById(root.id))
            ReminderRepository(pc).saveEdit(pcCurrent.copy(dueLocal = ReminderDates.formatStorage(future.plusDays(1))),false,pcCurrent)
            assertTrue(cloud.session(pc).synchronize().complete)
            val held = cloud.session(phone).synchronize()
            assertFalse(held.complete)
            assertTrue(phone.syncDao().seriesConflicts().isNotEmpty())
            assertTrue(phone.syncDao().pending(Int.MAX_VALUE).containsAll(queued))
            assertEquals(replanned.dueLocal,phone.reminderDao().getById(root.id)?.dueLocal)
            val displayed = loadSyncConflictViews(phone).single { it.kind == ConflictKind.SERIES }
            assertFalse("A conscious choice is allowed; automatic merge was held",displayed.deletionBlocked)
            val explicitScope = ConflictDeliveryScope(requireNotNull(phone.syncDao().connection()).spaceId,UUID.randomUUID().toString())
            assertEquals(ConflictOutcome.RESOLVED,cloud.session(phone).resolveSeriesConflict(root.id,false,
                requireNotNull(displayed.series),explicitScope,{}, { true }).outcome)
            assertEquals(ReminderDates.formatStorage(future.plusDays(1)),phone.reminderDao().getById(root.id)?.dueLocal)
            assertEquals("skipped",phone.occurrenceDao().getById(movedId)?.state)
            assertTrue(phone.syncDao().pending(Int.MAX_VALUE).none { it in queued })
            assertTrue(cloud.session(phone).synchronize().complete)
            assertTrue(cloud.session(pc).synchronize().complete)
            assertTrue(phone.syncDao().seriesConflicts().isEmpty())
        }
    }

    @Test fun manualScheduleChoiceClosesOnlyIncompatibleOpenSlotAndPreservesIndependentQueue() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV,SyncProvider.MAIL,SyncProvider.YANDEX)) {
            for (keep in listOf(false,true)) {
                val cloud = Cloud(provider)
                val pc = database(); val phone = database()
                val today = java.time.LocalDate.now()
                val oldDue = today.minusDays(4).atTime(10,0)
                val slot = today.atTime(10,0)
                val effective = today.atTime(11,14)
                val nextDay = today.plusDays((java.time.DayOfWeek.SATURDAY.value - today.dayOfWeek.value + 6L) % 7L + 1L)
                val newDue = nextDay.atTime(20,0)
                val root = item.copy(id = "manual-live",dueLocal = ReminderDates.formatStorage(oldDue))
                val other = item.copy(id = "unrelated",title = "Независимая запись")
                ReminderRepository(pc).save(root); ReminderRepository(pc).save(other)
                cloud.connect(pc); cloud.connect(phone); activatePair(cloud,pc,phone)
                val oid = dev.mishakov.pockethub.model.ReminderOccurrenceIdentity.id(root.id,slot)
                val action = dev.mishakov.pockethub.data.ReminderOccurrenceEntity(oid,root.id,
                    ReminderDates.formatStorage(slot),"snoozed",ReminderDates.formatStorage(effective))
                val old = SyncJournal(pc).recordLocal(ReminderSyncCollections.OCCURRENCES,oid) {
                    pc.occurrenceDao().save(action); ReminderOccurrenceCodec.encode(action)
                }
                assertTrue(cloud.session(pc).synchronize().complete)
                assertTrue(cloud.session(phone).synchronize().complete)
                assertEquals(1,phone.occurrenceDao().markDelivered(oid,action.effectiveLocal!!))
                val revised = root.copy(dueLocal = ReminderDates.formatStorage(newDue),repeat = "custom_weekdays",
                    repeatWeekdays = 2 or 8 or 32)
                SyncJournal(pc).recordLocal(ReminderSyncCollections.REMINDERS,root.id,stampFields = true) {
                    pc.reminderDao().save(revised); ReminderSyncCodec.encode(revised)
                }
                assertTrue(cloud.session(pc).synchronize().complete)
                // A desktop has a current-day terminal after replan that was
                // not yet delivered to the verified cloud head.
                val pcSkip = action.copy(state = "skipped",effectiveLocal = null,baseCounter = old.revision.counter,
                    baseDevice = old.revision.deviceId)
                SyncJournal(pc).recordLocal(ReminderSyncCollections.OCCURRENCES,oid) {
                    pc.occurrenceDao().delete(oid); ReminderOccurrenceCodec.encode(pcSkip)
                }
                assertFalse(cloud.session(phone).synchronize().complete)
                val displayed = loadSyncConflictViews(phone).single { it.kind == ConflictKind.SERIES }
                assertFalse(displayed.deletionBlocked)
                // Independent edit is made after the displayed conflict;
                // it must not be removed by the explicit decision.
                val originalOther = requireNotNull(phone.reminderDao().getById(other.id))
                ReminderRepository(phone).saveEdit(originalOther.copy(title = "Не потерять"),false,originalOther)
                val unrelated = phone.syncDao().pending(Int.MAX_VALUE).single { it.recordId == other.id }
                val scope = ConflictDeliveryScope(requireNotNull(phone.syncDao().connection()).spaceId,UUID.randomUUID().toString())
                val before = phone.reminderDao().getById(root.id)
                val hidden = cloud.snapshots.keys.first()
                cloud.hide = hidden
                assertTrue(runCatching { cloud.session(phone).resolveSeriesConflict(root.id,keep,requireNotNull(displayed.series),scope,{}, { true }) }.isFailure)
                cloud.hide = null
                assertEquals(before,phone.reminderDao().getById(root.id))
                val resolved = cloud.session(phone).resolveSeriesConflict(root.id,keep,requireNotNull(displayed.series),scope,{}, { true })
                assertEquals(ConflictOutcome.RESOLVED,resolved.outcome)
                assertTrue(phone.syncDao().pending(Int.MAX_VALUE).contains(unrelated))
                val selected = if (keep) root else revised
                assertEquals(selected.dueLocal,phone.reminderDao().getById(root.id)?.dueLocal)
                if (!keep) assertEquals("skipped",phone.occurrenceDao().getById(oid)?.state)
                else assertEquals("snoozed",phone.occurrenceDao().getById(oid)?.state)
                repeat(3) { cloud.session(phone).synchronize(); cloud.session(pc).synchronize() }
                assertEquals(selected.dueLocal,pc.reminderDao().getById(root.id)?.dueLocal)
                assertEquals(selected.dueLocal,phone.reminderDao().getById(root.id)?.dueLocal)
                assertEquals("Не потерять",pc.reminderDao().getById(other.id)?.title)
                assertTrue(phone.syncDao().seriesConflicts().isEmpty())
                assertTrue(pc.syncDao().seriesConflicts().isEmpty())
                assertEquals(0L,phone.syncDao().outboxSize())
                assertEquals(0L,pc.syncDao().outboxSize())
                assertFalse(phone.occurrenceDao().getForSeries(root.id).any { it.id == oid && it.stateValue()?.isDeliverable == true })
            }
        }
    }

    @Test fun explicitlyClosedPastOnceAutomaticallyAcceptsOnlyVerifiedCausalFutureReplan() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV, SyncProvider.MAIL, SyncProvider.YANDEX)) {
            val cloud = Cloud(provider)
            val pc = database()
            val phone = database()
            val date = java.time.LocalDate.now()
            val previous = date.minusDays(12).atTime(12,25)
            val future = date.plusDays(1).atTime(12,25)
            val root = item.copy(id = "closed-legacy-once",repeat = "once",dueLocal = ReminderDates.formatStorage(previous))
            ReminderRepository(pc).save(root)
            cloud.connect(pc); cloud.connect(phone); activatePair(cloud,pc,phone)
            val closed = oldSkip(root,previous)
            SyncJournal(phone).recordLocal(ReminderSyncCollections.OCCURRENCES,closed.id) {
                phone.occurrenceDao().save(closed)
                phone.reminderDao().closeOnce(root.id,closed.originalSlot)
                ReminderOccurrenceCodec.encode(closed)
            }
            assertTrue(cloud.session(phone).synchronize().complete)
            assertTrue(cloud.session(pc).synchronize().complete)
            assertTrue(cloud.session(phone).synchronize().complete)
            val accepted = requireNotNull(phone.syncDao().record(ReminderSyncCollections.OCCURRENCES,closed.id))
            // Simulate a newer authoritative desktop schedule on the very same
            // ID, after it observed the exact old terminal closure.
            SyncJournal(pc).recordLocal(ReminderSyncCollections.REMINDERS,root.id,stampFields = true) {
                val newSchedule = root.copy(dueLocal = ReminderDates.formatStorage(future),active = true,lastHandledLocal = null)
                pc.reminderDao().save(newSchedule)
                ReminderSyncCodec.encode(newSchedule)
            }
            assertTrue(cloud.session(pc).synchronize().complete)
            assertTrue(cloud.session(phone).synchronize().complete)
            val replanned = requireNotNull(phone.reminderDao().getById(root.id))
            assertEquals(ReminderDates.formatStorage(future),replanned.dueLocal)
            assertNull(replanned.lastHandledLocal)
            assertTrue(replanned.active)
            assertEquals(accepted,phone.syncDao().record(ReminderSyncCollections.OCCURRENCES,closed.id))
            assertTrue(phone.syncDao().seriesConflicts().isEmpty())
            assertEquals(0L,phone.syncDao().outboxSize())
        }
    }

    @Test fun successiveIndependentEditsRemainLocalWhileCloudReadIsInFlightAndStaleDraftIsRejected() = runBlocking<Unit> {
        val cloud = Cloud()
        val phone = database()
        val pc = database()
        val repo = ReminderRepository(phone)
        val one = item.copy(id = "first")
        val two = item.copy(id = "second")
        repo.save(one); repo.save(two)
        cloud.connect(phone); cloud.connect(pc)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        cloud.afterGetSuspending = { name ->
            if (SnapshotKey.allows(name) && !entered.isCompleted) {
                entered.complete(Unit)
                release.await()
            }
        }
        val syncing = async(Dispatchers.IO) { cloud.session(phone).synchronize() }
        try {
            withTimeout(10000) { entered.await() }
            // Network I/O must not hold the local reminder mutation lock.
            withTimeout(10000) {
                repo.saveEdit(one.copy(title = "First local edit"),false,one)
                repo.saveEdit(two.copy(title = "Second local edit"),false,two)
            }
            assertEquals("First local edit",phone.reminderDao().getById(one.id)?.title)
            assertEquals("Second local edit",phone.reminderDao().getById(two.id)?.title)
            assertEquals(2L,phone.syncDao().outboxSize())
        } finally { release.complete(Unit) }
        syncing.await()
        cloud.afterGetSuspending = null
        assertTrue(cloud.session(phone).synchronize().complete)
        assertTrue(cloud.session(pc).synchronize().complete)
        assertEquals("Second local edit",pc.reminderDao().getById(two.id)?.title)
        val staleDraft = requireNotNull(phone.reminderDao().getById(one.id))
        val pcBase = requireNotNull(pc.reminderDao().getById(one.id))
        ReminderRepository(pc).saveEdit(pcBase.copy(title = "New remote title"),false,pcBase)
        assertTrue(cloud.session(pc).synchronize().complete)
        assertTrue(cloud.session(phone).synchronize().complete)
        val rejection = runCatching { repo.saveEdit(staleDraft.copy(title = "Unsaved draft"),false,staleDraft) }
        assertTrue(rejection.exceptionOrNull() is dev.mishakov.pockethub.data.ReminderChangeBlocked)
        assertEquals("New remote title",phone.reminderDao().getById(one.id)?.title)
        assertEquals(0L,phone.syncDao().outboxSize())
    }

    @Test fun disappearingLateV2WithUnrepresentedRevisionCannotClearStickyBlocker() = runBlocking<Unit> {
        val cloud = Cloud()
        val db = database()
        cloud.connect(db)
        cloud.session(db).inboxCommand(InboxCommand.PREPARE)
        cloud.session(db).inboxCommand(InboxCommand.READY)
        cloud.session(db).inboxCommand(InboxCommand.ACTIVATE)
        val space = requireNotNull(db.syncDao().connection()).spaceId
        val writer = "old-disconnected-device"
        val legacy = SyncEnvelope(ReminderSyncCollections.REMINDERS,
            SyncChange(item.id, SyncRevision(1, writer), ReminderSyncCodec.encode(item)))
        val old = ReminderSnapshot(space, writer, 1, listOf(legacy), mapOf(writer to 1L))
        val raw = old.encode()
        val key = old.key(raw)
        cloud.files[key.name] = raw
        assertTrue(runCatching { cloud.session(db).synchronize() }.exceptionOrNull() is InboxOldClient)
        assertTrue(key.name in db.syncDao().inboxLocalState(space).stale)
        cloud.files.remove(key.name)
        val savedCloud = cloud.files.toMap()
        assertTrue(runCatching { cloud.session(db).synchronize() }.exceptionOrNull() is InboxOldClient)
        assertTrue(runCatching { cloud.session(db).inboxCommand(InboxCommand.RECOVER) }.exceptionOrNull() is InboxOldClient)
        assertEquals(savedCloud, cloud.files)
        assertNull(db.reminderDao().getById(item.id))
        assertFalse(inboxMutationAllowed(db))
        assertTrue(key.name in db.syncDao().inboxLocalState(space).stale)
    }

    @Test fun timeoutOrLostResponseCannotAcknowledgeOrLosePrevious() = runBlocking<Unit> {
        val a = database()
        val cloud = Cloud()
        cloud.connect(a)
        val first = cloud.snapshots.keys.single()
        ReminderRepository(a).save(item)
        cloud.failBeforePut = true
        assertTrue(runCatching { cloud.session(a).synchronize() }.isFailure)
        assertEquals(setOf(first),cloud.snapshots.keys)
        cloud.failBeforePut = false
        cloud.loseReceipt = true
        assertTrue(runCatching { cloud.session(a).synchronize() }.isFailure)
        assertEquals(2,cloud.snapshots.size)
        assertTrue(first in cloud.files)
        assertEquals(1L,a.syncDao().outboxSize())
        cloud.loseReceipt = false
        cloud.corruptRead = true
        assertTrue(runCatching { cloud.session(a).synchronize() }.isFailure)
        assertEquals(1L,a.syncDao().outboxSize())
        cloud.corruptRead = false
        cloud.failRetire = true
        assertTrue(runCatching { cloud.session(a).synchronize() }.isFailure)
        assertEquals(0L,a.syncDao().outboxSize())
        assertEquals(2,cloud.snapshots.size)
        cloud.failRetire = false
        assertTrue(cloud.session(a).synchronize().complete)
        assertEquals(1,cloud.snapshots.size)
        assertFalse(first in cloud.files)
    }

    @Test fun migrationPreservesLocalAndCloud() = runBlocking<Unit> {
        val db = database("migration.db")
        val cloud = Cloud()
        ReminderRepository(db).save(item)
        cloud.connect(db, legacy = true)
        val legacy = cloud.files.toMap()
        ReminderRepository(db).save(item.copy(title = "Офлайн"))
        val queue = db.syncDao().pending(10)
        assertTrue(runCatching { cloud.session(db).synchronize() }.exceptionOrNull() is SnapshotMigrationRequired)
        assertEquals(queue,db.syncDao().pending(10))
        assertEquals(legacy, cloud.files)
        protectBeforeMigration(app,db)
        val backup = File(app.noBackupFilesDir, requireNotNull(SyncHealth.prefs(app).getString("before_reminders_v2", null)))
        assertTrue(backup.isFile)
        val oldName = legacy.keys.single { SyncWire.isChangeName(it) }
        cloud.transientLegacyName = oldName
        cloud.calls.clear()
        assertTrue(cloud.session(db,migrate = true).synchronize().complete)
        assertEquals(2, cloud.calls.count { it == "GET $oldName" })
        assertEquals(legacy,cloud.files.filterKeys { !SnapshotKey.allows(it) })
        assertEquals(1,cloud.snapshots.size)
        cloud.calls.clear()
        assertTrue(cloud.session(db).synchronize().complete)
        assertEquals(3,cloud.calls.size)
        val fresh = database()
        cloud.connect(fresh)
        assertEquals("Офлайн",fresh.reminderDao().getById(item.id)?.title)
        assertTrue(cloud.calls.none { "ph1-" in it })
    }

    @Test fun missingPeerCorruptionAndStaleDeviceNeverRecreateDeletion() = runBlocking<Unit> {
        val cloud = Cloud()
        val a = database()
        val b = database()
        ReminderRepository(a).save(item)
        cloud.connect(a)
        val first = cloud.snapshots.keys.single()
        cloud.connect(b)
        ReminderRepository(b).save(item.copy(title = "Устаревшая правка"))
        cloud.hide = first
        assertTrue(runCatching { cloud.session(b).synchronize() }.isFailure)
        assertEquals(1L,b.syncDao().outboxSize())
        cloud.hide = null
        ReminderRepository(a).deleteConfirmed(item)
        assertTrue(cloud.session(a).synchronize().complete)
        cloud.corruptRead = true
        assertTrue(runCatching { cloud.session(b).synchronize() }.isFailure)
        assertEquals(1L,b.syncDao().outboxSize())
        cloud.corruptRead = false
        assertEquals(1,cloud.session(b).synchronize().conflicts)
        val fresh = database()
        cloud.connect(fresh)
        assertNull(fresh.reminderDao().getById(item.id))
        assertEquals(1L,b.syncDao().outboxSize())
    }

    @Test fun corruptSameNameAfterWarmReadIsNeverAccepted() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV, SyncProvider.MAIL, SyncProvider.YANDEX)) {
            val cloud = Cloud(provider)
            val a = database()
            val b = database()
            ReminderRepository(a).save(item)
            cloud.connect(a)
            cloud.connect(b)
            assertTrue(cloud.session(b).synchronize().complete)
            val name = cloud.snapshots.keys.first()
            cloud.files[name] = cloud.files.getValue(name) + "x"
            ReminderRepository(b).setFavorite(item.id, true)
            val queue = b.syncDao().pending(10)
            assertTrue(queue.isNotEmpty())
            val before = b.reminderDao().getAllForBackup()
            val records = b.syncDao().records()
            val heads = cloud.files.toMap()
            cloud.calls.clear()
            assertTrue(runCatching { cloud.session(b).synchronize() }.isFailure)
            assertTrue(cloud.calls.any { it == "GET $name" })
            assertEquals(heads,cloud.files)
            assertEquals(before,b.reminderDao().getAllForBackup())
            assertEquals(records,b.syncDao().records())
            assertEquals(queue, b.syncDao().pending(10))
            cloud.files[name] = cloud.files.getValue(name).dropLast(1)
            assertTrue(cloud.session(b).synchronize().complete)
            assertTrue(b.syncDao().pending(10).isEmpty())
        }
    }

    @Test fun simultaneousTitlesRequireFreshExplicitChoice() = runBlocking<Unit> {
        val cloud = Cloud()
        val a = database()
        val b = database()
        ReminderRepository(a).save(item)
        cloud.connect(a)
        cloud.connect(b)
        ReminderRepository(b).save(item.copy(title = "Телефон"))
        ReminderRepository(b).setFavorite(item.id, true)
        ReminderRepository(a).save(item.copy(title = "ПК"))
        assertTrue(cloud.session(a).synchronize().complete)
        assertEquals(1,cloud.session(b).synchronize().conflicts)
        assertEquals("Телефон", b.reminderDao().getById(item.id)?.title)
        assertEquals(2L,b.syncDao().outboxSize())
        val snapshot = requireNotNull(loadSyncConflictViews(b).single().series)
        assertEquals(SeriesConflictCodec.FIELDS,snapshot.kind)
        val scope = ConflictDeliveryScope(requireNotNull(b.syncDao().connection()).spaceId,UUID.randomUUID().toString())
        val answer = cloud.session(b).resolveSeriesConflict(item.id, false, snapshot, scope, {}, { true })
        assertEquals(ConflictOutcome.RESOLVED,answer.outcome)
        assertTrue(cloud.session(b).synchronize().complete)
        assertTrue(cloud.session(a).synchronize().complete)
        val expected = item.copy(title = "ПК", favorite = true)
        assertEquals(expected, a.reminderDao().getById(item.id))
        assertEquals(expected, b.reminderDao().getById(item.id))
    }

    @Test fun offlineRenameAndSnoozeSurviveThenConfirmedDeletionRemovesClosedSlot() = runBlocking<Unit> {
        val cloud = Cloud()
        val a = database()
        val b = database()
        ReminderRepository(a).save(item)
        cloud.connect(a)
        cloud.connect(b)
        val day = java.time.LocalDateTime.parse(requireNotNull(item.dueLocal))
        val clock = java.time.Clock.fixed(day.plusMinutes(1).atZone(java.time.ZoneId.systemDefault()).toInstant(),
            java.time.ZoneId.systemDefault())
        val actions = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(b, clock)
        assertTrue(actions.snooze(item.id, listOf(requireNotNull(item.dueLocal)), requireNotNull(item.dueLocal), 15).applied)
        val slot = b.occurrenceDao().getAll().single()
        ReminderRepository(a).save(item.copy(title = "Название"))
        assertTrue(cloud.session(a).synchronize().complete)
        assertTrue(cloud.session(b).synchronize().complete)
        assertTrue(cloud.session(a).synchronize().complete)
        assertEquals("Название", b.reminderDao().getById(item.id)?.title)
        assertEquals(slot, a.occurrenceDao().getAll().single())
        // B publishes two consecutive revisions while A is offline. The
        // closing action references a move absent from the final snapshot.
        assertTrue(actions.move(item.id, listOf(requireNotNull(item.dueLocal)), slot.effectiveLocal, day.plusHours(2)).applied)
        assertTrue(cloud.session(b).synchronize().complete)
        val moved = b.occurrenceDao().getAll().single()
        assertTrue(actions.skip(item.id, listOf(requireNotNull(item.dueLocal)), moved.effectiveLocal).applied)
        assertTrue(cloud.session(b).synchronize().complete)
        assertEquals("snoozed",a.occurrenceDao().getAll().single().state)
        assertTrue(cloud.session(a).synchronize().complete)
        assertEquals("skipped",a.occurrenceDao().getAll().single().state)
        ReminderRepository(a).deleteConfirmed(requireNotNull(a.reminderDao().getById(item.id)))
        assertTrue(cloud.session(a).synchronize().complete)
        assertTrue(cloud.session(b).synchronize().complete)
        assertNull(b.reminderDao().getById(item.id))
        assertTrue(b.occurrenceDao().getAll().isEmpty())
        assertTrue(cloud.session(a).synchronize().complete)
        assertTrue(cloud.session(b).synchronize().complete)
        assertEquals(2,cloud.snapshots.size)
    }

    @Test fun tenThousandOutboxRowsInOneVerifiedSnapshot() = runBlocking<Unit> {
        val cloud = Cloud()
        val db = database()
        cloud.connect(db)
        val dao = db.syncDao()
        val clock = requireNotNull(dao.clock())
        db.withTransaction {
            for (n in 1L..10000L) {
                val row = item.copy(title = "Книга $n")
                val raw = ReminderSyncCodec.encode(row)
                dao.enqueue(SyncOutboxEntity(clock.deviceId,n,ReminderSyncCollections.REMINDERS,row.id,raw,1))
                if (n == 10000L) {
                    dao.saveClock(clock.copy(counter = n))
                    dao.saveRecord(SyncRecordEntity(ReminderSyncCollections.REMINDERS,row.id,n,clock.deviceId,raw,1))
                    db.reminderDao().save(row)
                }
            }
        }
        cloud.calls.clear()
        assertEquals(10000,cloud.session(db).synchronize().uploaded)
        assertEquals(0L,dao.outboxSize())
        assertEquals(6 + 4 * 3, cloud.calls.size)
        assertEquals(1, cloud.calls.count { it.startsWith("PUT ") })
        assertEquals(1, cloud.calls.count { it.startsWith("DELETE ") })
        val (key,raw) = cloud.snapshots.entries.single()
        val snap = ReminderSnapshot.decode(requireNotNull(dao.connection()).spaceId,key,raw)
        assertEquals(10000L,snap.records.single().revision.counter)
        cloud.calls.clear()
        assertTrue(cloud.session(db).synchronize().complete)
        assertEquals(3,cloud.calls.size)
        val peer = database()
        cloud.connect(peer)
        assertEquals("Книга 10000", peer.reminderDao().getById(item.id)?.title)
    }

    @Test fun windowsFileToRoomAndBack() = runBlocking<Unit> {
        val source = System.getenv("REMINDER_V2_INTEROP")?.let(::File) ?: return@runBlocking
        val input = requireNotNull(source.listFiles()).single {
            SnapshotKey.allows(it.name) && JSONObject(it.readText()).getString("writer") == "pc"
        }
        val cloud = Cloud()
        val db = database()
        db.syncDao().saveClock(SyncClockEntity(deviceId = "484d1d5a-f960-4081-99e4-fbef04c037ec", counter = 0))
        val raw = input.readText()
        val space = SyncSpaceIdentity(JSONObject(raw).getString("space"))
        cloud.files[SyncSpaceIdentity.OBJECT_NAME] = space.encode()
        cloud.files[input.name] = raw
        cloud.hasChild = true
        cloud.connect(db)
        val id = "as048-pair"
        val imported = requireNotNull(db.reminderDao().getById(id))
        assertEquals("Audit as048-pair", imported.title)
        val slots = db.occurrenceDao().getForSeries(id)
        assertEquals(listOf("moved", "snoozed", "skipped"), slots.map { it.state })
        assertEquals("2032-04-11T20:00:00",slots.first().effectiveLocal)
        val editor = EditorDraft(
            "Обмен PocketHub", requireNotNull(ReminderDates.parseStorage(imported.dueLocal)),
            RepeatRule.fromKey(imported.repeat), imported.explicitlyActive, imported.hourInterval,
            imported.repeatWeekdays ?: 0, imported.quietStartHour, imported.quietEndHour
        )
        val renamed = editor.item(id, imported)
        assertNull(editor.problem(renamed, imported, false, false, java.time.LocalDateTime.now()))
        assertTrue(renamed.hasSameSchedule(imported))
        val repository = ReminderRepository(db)
        repository.saveEdit(renamed, activeChanged = false, expected = imported)
        assertEquals(imported.copy(title = "Обмен PocketHub"), db.reminderDao().getById(id))
        assertEquals(slots, db.occurrenceDao().getForSeries(id))
        repository.setFavorite(id, true)
        val todayPair = System.getenv("REMINDER_TODAY_PAIR") == "1"
        if (todayPair) {
            val anchor = java.time.LocalDateTime.parse("2032-04-10T11:00:00")
            val daily = dev.mishakov.pockethub.data.ReminderEntity(
                "today-25", "25 переносов", ReminderDates.formatStorage(anchor), "daily", true, null, null
            )
            repository.save(daily)
            val actions = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(db)
            for (day in 1L..25L) {
                val original = anchor.plusDays(day)
                val stamp = ReminderDates.formatStorage(original)
                assertTrue(actions.move(daily.id, listOf(stamp), stamp, original.plusHours(3)).applied)
                assertEquals(day.toInt(), db.occurrenceDao().getForSeries(daily.id).size)
            }
        }
        assertEquals(if (todayPair) 28 else 2,cloud.session(db).synchronize().uploaded)
        assertEquals(2,cloud.snapshots.size)
        assertEquals(raw,cloud.files[input.name])
        val (name,body) = cloud.snapshots.entries.single { it.key != input.name }
        val returned = ReminderSnapshot.decode(space.id,name,body)
        assertEquals(2L,returned.seq)
        val output = File(source, "reply")
        require(output.isDirectory || output.mkdirs())
        File(output,name).writeText(body)
    }

    @Test fun newSequenceAtSameWriterRejectsForkAndRollback() = runBlocking<Unit> {
        val cloud = Cloud()
        val a = database()
        val b = database()
        ReminderRepository(a).save(item)
        cloud.connect(a)
        val (oldName,oldRaw) = cloud.snapshots.entries.single()
        cloud.connect(b)
        ReminderRepository(a).save(item.copy(title = "Вторая"))
        cloud.session(a).synchronize()
        cloud.session(b).synchronize()
        val (key,raw) = cloud.snapshots.entries.single {
            SnapshotKey.parse(it.key).owner == SnapshotKey.parse(oldName).owner
        }
        val space = requireNotNull(a.syncDao().connection()).spaceId
        val duplicate = ReminderSnapshot.decode(space,key,raw).key(raw + " ").name
        cloud.files[duplicate] = raw + " "
        assertTrue(runCatching { cloud.session(b).synchronize() }.isFailure)
        cloud.files.remove(duplicate)
        cloud.files.remove(key)
        cloud.files[oldName] = oldRaw
        assertTrue(runCatching { cloud.session(b).synchronize() }.isFailure)
        assertEquals("Вторая",b.reminderDao().getById(item.id)?.title)
    }

    @Test fun unrelatedClockAdvanceCannotAuthorizeDeleteOverConcurrentRename() = runBlocking<Unit> {
        val a = database()
        val b = database()
        val cloud = Cloud()
        ReminderRepository(a).save(item)
        cloud.connect(a)
        cloud.connect(b)
        repeat(3) { ReminderRepository(b).save(item.copy(id = "unrelated$it")) }
        ReminderRepository(b).deleteConfirmed(item)
        ReminderRepository(a).save(item.copy(title = "Новая версия"))
        cloud.session(a).synchronize()
        val result = cloud.session(b).synchronize()
        assertEquals(1,result.conflicts)
        assertEquals(1L,b.syncDao().outboxSize())
        assertEquals(SeriesConflictCodec.QUEUED_DELETE, loadSyncConflictViews(b).single().series?.kind)
        val third = database()
        cloud.connect(third)
        assertEquals("Новая версия",third.reminderDao().getById(item.id)?.title)
    }

    @Test fun directReadBeforeRetryOfCleanupProtectsPreviousVerifiedFile() = runBlocking<Unit> {
        val db = database()
        val cloud = Cloud()
        cloud.connect(db)
        val previous = cloud.snapshots.keys.single()
        ReminderRepository(db).save(item)
        cloud.failRetire = true
        assertTrue(runCatching { cloud.session(db).synchronize() }.isFailure)
        cloud.failRetire = false
        cloud.corruptRead = true
        assertTrue(runCatching { cloud.session(db).synchronize() }.isFailure)
        assertTrue(previous in cloud.files)
        assertEquals(2, cloud.snapshots.size)
        cloud.corruptRead = false
        assertTrue(cloud.session(db).synchronize().complete)
        assertEquals(1,cloud.snapshots.size)
        assertFalse(previous in cloud.files)
    }

    @Test fun afterLostReceiptFinishOriginalPayloadBeforeNewLocalWork() = runBlocking<Unit> {
        val db = database()
        val cloud = Cloud()
        cloud.connect(db)
        val space = requireNotNull(db.syncDao().connection()).spaceId
        ReminderRepository(db).save(item)
        cloud.loseReceipt = true
        assertTrue(runCatching { cloud.session(db).synchronize() }.isFailure)
        assertTrue(SnapshotSession.unfinished(db.syncDao(), space))
        val config = SyncConfig(SyncProvider.WEBDAV,"https://dav.example.org/test/","tester","test")
        val client = ReminderCloudSync(app,db,object : SyncConfigSource {
            override fun load() = config
            override fun save(config: SyncConfig) = Unit
            override fun clear() = error("No disconnect before receipt")
        })
        assertFalse(client.disconnect(space))
        ReminderRepository(db).save(item.copy(title = "Вторая"))
        cloud.loseReceipt = false
        assertEquals(2,cloud.session(db).synchronize().uploaded)
        assertFalse(SnapshotSession.unfinished(db.syncDao(),space))
        assertEquals(1,cloud.snapshots.size)
        val peer = database()
        cloud.connect(peer)
        assertEquals("Вторая",peer.reminderDao().getById(item.id)?.title)
    }

    @Test fun missingMarkerCannotCreateANewIdentityOverExistingSnapshots() = runBlocking<Unit> {
        val cloud = Cloud()
        cloud.connect(database())
        cloud.files.remove(SyncSpaceIdentity.OBJECT_NAME)
        cloud.oldSpace(marker = false)
        cloud.calls.clear()
        val original = cloud.files.toMap()
        val newcomer = database()
        assertTrue(runCatching { cloud.connect(newcomer) }.isFailure)
        assertTrue(cloud.calls.none { "ph1-" in it })
        assertNull(newcomer.syncDao().connection())
        assertEquals(original,cloud.files)
    }

    @Test fun mailPreviewAndConfirmationRetryOnlyFailedObjects() = runBlocking<Unit> {
        for (marker in listOf(true, false)) {
            val cloud = Cloud(SyncProvider.MAIL)
            val names = cloud.oldSpace(marker)
            val original = cloud.files.toMap()
            val db = database()
            val client = cloud.session(db)
            cloud.interruptEvery101(names)
            val preview = client.prepareFirstSync()
            cloud.assertSinglePass(names)
            assertTrue(preview.importingLegacy)
            assertEquals(1, preview.merge.remindersToDownload)
            assertTrue(preview.merge.conflicts.isEmpty())
            assertEquals(original, cloud.files)
            assertNull(db.syncDao().connection())
            assertTrue(db.reminderDao().getAllForBackup().isEmpty())
            // Confirmation is an independent read because there are no ETags.
            cloud.interruptEvery101(names)
            assertTrue(client.confirmFirstSync(preview).complete)
            cloud.assertSinglePass(names)
            assertEquals("Книга 505", db.reminderDao().getById(item.id)?.title)
            assertEquals(1, cloud.snapshots.size)
            assertEquals(original, cloud.files.filterKeys { it in original })
            cloud.forbidLegacy = true
            cloud.calls.clear()
            assertTrue(cloud.session(db).synchronize().complete)
            assertTrue(cloud.calls.none { "ph1-" in it || it == "PROPFIND test" })
        }
    }

    @Test fun mailMigrationRechecksPendingReceiptWithoutRestarting505Reads() = runBlocking<Unit> {
        val cloud = Cloud(SyncProvider.MAIL)
        val db = database()
        db.syncDao().bindConnection(SyncConnectionEntity(spaceId = legacyIdentity.id))
        val local = item.copy(id = "offline")
        ReminderRepository(db).save(local)
        val pending = db.syncDao().pending(10).single().toEnvelope()
        val names = cloud.oldSpace(duplicate = pending)
        val original = cloud.files.toMap()
        cloud.interruptEvery101(names)
        cloud.receiptTimeout = names.last()
        val result = cloud.session(db, migrate = true).synchronize()
        assertTrue(result.complete)
        assertEquals(1, result.uploaded)
        assertNull(cloud.receiptTimeout)
        cloud.assertSinglePass(names, names.last())
        assertEquals(local, db.reminderDao().getById(local.id))
        assertEquals("Книга 504", db.reminderDao().getById(item.id)?.title)
        assertTrue(db.syncDao().pending(10).isEmpty())
        assertEquals(original,cloud.files.filterKeys { it in original })
        val (name, body) = cloud.snapshots.entries.single()
        val snapshot = ReminderSnapshot.decode(legacyIdentity.id, name, body)
        assertEquals(2,snapshot.records.size)
        assertTrue(pending in snapshot.records)
        cloud.forbidLegacy = true
        cloud.calls.clear()
        val stale = runCatching { cloud.session(db, legacy = true).synchronize() }.exceptionOrNull()
        assertTrue(stale is IllegalStateException)
        assertTrue(cloud.calls.isEmpty())
        assertTrue(cloud.session(db).synchronize().complete)
        val third = database()
        cloud.connect(third)
        assertEquals("Книга 504", third.reminderDao().getById(item.id)?.title)
        assertEquals(local, third.reminderDao().getById(local.id))
        assertTrue(cloud.calls.none { "ph1-" in it })
    }

    @Test fun permanentTimeoutStopsAtThreeAttempts() = runBlocking<Unit> {
        val cloud = Cloud(SyncProvider.MAIL)
        val names = cloud.oldSpace()
        val original = cloud.files.toMap()
        val db = database("offline.db")
        val dao = db.syncDao()
        val binding = SyncConnectionEntity(spaceId = legacyIdentity.id)
        dao.bindConnection(binding)
        val local = item.copy(id = "local")
        ReminderRepository(db).save(local)
        val queue = dao.pending(10)
        val records = dao.records()
        val clock = dao.clock()
        cloud.permanentTimeout = names.last()
        val failure = runCatching { cloud.migrateWithProductionRetries(db) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is LegacyReadFailure)
        assertTrue(failure?.cause is java.net.SocketTimeoutException)
        assertEquals(3,cloud.calls.count { it == "GET ${names.last()}" })
        val reads = cloud.calls.groupingBy { it }.eachCount()
        for (name in names.dropLast(1)) assertEquals(1,reads["GET $name"])
        assertEquals(original,cloud.files)
        assertFalse(cloud.hasChild)
        assertEquals(binding,dao.connection())
        assertEquals(clock,dao.clock())
        assertEquals(records,dao.records())
        assertEquals(queue,dao.pending(10))
        assertEquals(listOf(local),db.reminderDao().getAllForBackup())
        assertFalse(SnapshotSession.prepared(dao,legacyIdentity.id))
        assertFalse(SnapshotSession.initialized(dao,legacyIdentity.id))
        cloud.permanentTimeout = null
        assertTrue(cloud.session(db,migrate = true).synchronize().complete)
        assertTrue(dao.pending(10).isEmpty())
        assertEquals("Книга 505",db.reminderDao().getById(item.id)?.title)
    }

    @Test fun deletedSeriesStaysDeletedAfterRestoringDatabaseAndManualBackup() = runBlocking<Unit> {
        val cloud = Cloud(SyncProvider.MAIL)
        val names = cloud.oldSpace()
        val original = cloud.files.toMap()
        val a = database()
        val b = database("before.db")
        cloud.connect(a)
        cloud.forbidLegacy = true
        cloud.connect(b)
        val archive = PocketHubBackup(app,b).export().inputStream().use { PocketHubBackup.read(it) }
        protectBeforeMigration(app,b)
        val copy = File(app.noBackupFilesDir,requireNotNull(SyncHealth.prefs(app).getString("before_reminders_v2", null)))
        ReminderRepository(a).deleteConfirmed(requireNotNull(a.reminderDao().getById(item.id)))
        assertTrue(cloud.session(a).synchronize().complete)
        b.close()
        copy.copyTo(app.getDatabasePath("restored.db"))
        val restored = database("restored.db")
        assertEquals("Книга 505",restored.reminderDao().getById(item.id)?.title)
        assertTrue(cloud.session(restored).synchronize().complete)
        assertNull(restored.reminderDao().getById(item.id))
        val tombstone = restored.syncDao().record(ReminderSyncCollections.REMINDERS,item.id)
        assertNotNull(tombstone)
        assertNull(tombstone?.payload)
        assertTrue(runCatching { PocketHubBackup(app,restored).restore(archive) }.exceptionOrNull() is BackupConflict)
        val fresh = database()
        PocketHubBackup(app,fresh).restore(archive)
        val session = cloud.session(fresh)
        val preview = session.prepareFirstSync()
        assertTrue(preview.merge.conflicts.contains(ReminderSyncCollections.REMINDERS to item.id))
        assertTrue(runCatching { session.confirmFirstSync(preview) }.isFailure)
        assertNull(fresh.syncDao().connection())
        assertTrue(item.id in fresh.syncDao().unverifiedRestores())
        assertTrue(cloud.session(a).synchronize().complete)
        assertNull(a.reminderDao().getById(item.id))
        for (name in names) assertEquals(original[name],cloud.files[name])
    }

    @Test fun lostMigrationReceiptResumesV2WithoutDependingOnV1() = runBlocking<Unit> {
        val db = database()
        val cloud = Cloud(SyncProvider.MAIL)
        cloud.oldSpace()
        db.syncDao().bindConnection(SyncConnectionEntity(spaceId = legacyIdentity.id))
        val local = item.copy(id = "pending")
        ReminderRepository(db).save(local)
        val queue = db.syncDao().pending(10)
        cloud.loseReceipt = true
        assertTrue(runCatching { cloud.session(db, migrate = true).synchronize() }.isFailure)
        assertTrue(SnapshotSession.unfinished(db.syncDao(),legacyIdentity.id))
        assertEquals(queue,db.syncDao().pending(10))
        val name = cloud.snapshots.keys.single()
        cloud.loseReceipt = false
        cloud.forbidLegacy = true
        cloud.calls.clear()
        assertTrue(runCatching { cloud.session(db, legacy = true).synchronize() }.isFailure)
        assertTrue(cloud.calls.isEmpty())
        assertEquals(queue, db.syncDao().pending(10))
        assertTrue(cloud.session(db).synchronize().complete)
        assertTrue(cloud.calls.none { "ph1-" in it || it == "PROPFIND test" || it.startsWith("PUT ") })
        assertTrue(cloud.calls.any { it == "GET $name" })
        assertTrue(db.syncDao().pending(10).isEmpty())
        assertEquals(name,cloud.snapshots.keys.single())
        assertEquals("Книга 505",db.reminderDao().getById(item.id)?.title)
        assertEquals(local,db.reminderDao().getById(local.id))
    }

    @Test fun explicitReviewedDeletionConvergesOnSnapshotPeersWithClosedHistory() = runBlocking<Unit> {
        for (provider in listOf(SyncProvider.WEBDAV,SyncProvider.MAIL,SyncProvider.YANDEX)) {
            for (activeV3 in listOf(false,true)) {
                val cloud = Cloud(provider)
                val pc = database(); val phone = database()
                val now = java.time.LocalDate.now().atTime(10,0)
                val root = item.copy(id = "delete-review",dueLocal = ReminderDates.formatStorage(now),repeat = "once")
                ReminderRepository(pc).save(root)
                cloud.connect(pc); cloud.connect(phone)
                if (activeV3) activatePair(cloud,pc,phone)
                // Unverified old queued delete on phone; desktop completes
                // this occurrence before receiving the deletion.
                ReminderRepository(phone).delete(root.id)
                for (row in phone.syncDao().pending(Int.MAX_VALUE).filter { it.payload == null }) {
                    val proof = row.deletionOrigin()
                    phone.syncDao().deleteRecord(proof.collection,proof.recordId)
                }
                val closed = oldSkip(root,now).copy(state = "completed",effectiveLocal = ReminderDates.formatStorage(now))
                SyncJournal(pc).recordLocal(ReminderSyncCollections.OCCURRENCES,closed.id) {
                    pc.occurrenceDao().save(closed)
                    pc.reminderDao().closeOnce(root.id,closed.originalSlot)
                    ReminderOccurrenceCodec.encode(closed)
                }
                assertTrue(cloud.session(pc).synchronize().complete)
                assertFalse(cloud.session(phone).synchronize().complete)
                val shown = loadSyncConflictViews(phone).single { it.kind == ConflictKind.SERIES }
                assertEquals(SeriesConflictCodec.QUEUED_DELETE,shown.series?.kind)
                val scope = ConflictDeliveryScope(requireNotNull(phone.syncDao().connection()).spaceId,UUID.randomUUID().toString())
                assertEquals(ConflictOutcome.RESOLVED,cloud.session(phone).resolveSeriesConflict(root.id,true,
                    requireNotNull(shown.series),scope,{}, { true }).outcome)
                repeat(3) { cloud.session(phone).synchronize(); cloud.session(pc).synchronize() }
                assertNull(phone.reminderDao().getById(root.id))
                assertNull(pc.reminderDao().getById(root.id))
                assertTrue(phone.occurrenceDao().getForSeries(root.id).isEmpty())
                assertTrue(pc.occurrenceDao().getForSeries(root.id).isEmpty())
                assertTrue(phone.syncDao().seriesConflicts().isEmpty())
                assertTrue(pc.syncDao().seriesConflicts().isEmpty())
                assertEquals(0L,phone.syncDao().outboxSize())
                assertEquals(0L,pc.syncDao().outboxSize())
                assertNull(requireNotNull(pc.syncDao().record(ReminderSyncCollections.REMINDERS,root.id)).payload)
            }
        }
    }

}

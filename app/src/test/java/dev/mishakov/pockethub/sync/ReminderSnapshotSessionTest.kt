package dev.mishakov.pockethub.sync

import androidx.room.Room
import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.sync.transport.*
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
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
        val calls = mutableListOf<String>()
        var loseReceipt = false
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

        fun session(db: ReminderDatabase, migrate: Boolean = false, legacy: Boolean = false): BoundReminderSyncSession {
            val root = if (config.provider == SyncProvider.YANDEX)
                YandexDiskObjectStore(config.folder, config.password, this)
            else WebDavObjectStore(config.provider.folderUrl(config.folder), config.username, config.password, this)
            return BoundReminderSyncSession(db, root, snapshots = if (legacy) null else
                SnapshotSession(db, root, snapshotDirectory(config, this), databases.getValue(db), migrate, {}))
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
                    if (loseReceipt) throw IOException("after commit")
                    SyncHttpResponse(201,"")
                }
                "GET" -> {
                    if (name == transientLegacyName) {
                        transientLegacyName = null
                        throw java.net.SocketTimeoutException("Cloud request timed out")
                    }
                    SyncHttpResponse(200, files.getValue(name) +
                        if (corruptRead && SnapshotKey.allows(name)) "x" else "")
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
            assertEquals(cloud.calls.toString(), if (yandex) 12 else 7, cloud.calls.size)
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
            assertTrue(runCatching { cloud.session(b).synchronize() }.isFailure)
            assertEquals(queue, b.syncDao().pending(10))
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
        val day = java.time.LocalDateTime.parse(item.dueLocal)
        val clock = java.time.Clock.fixed(day.plusMinutes(1).atZone(java.time.ZoneId.systemDefault()).toInstant(),
            java.time.ZoneId.systemDefault())
        val actions = dev.mishakov.pockethub.data.ReminderOccurrenceRepository(b, clock)
        assertTrue(actions.snooze(item.id, listOf(item.dueLocal), item.dueLocal, 15).applied)
        val slot = b.occurrenceDao().getAll().single()
        ReminderRepository(a).save(item.copy(title = "Название"))
        assertTrue(cloud.session(a).synchronize().complete)
        assertTrue(cloud.session(b).synchronize().complete)
        assertTrue(cloud.session(a).synchronize().complete)
        assertEquals("Название", b.reminderDao().getById(item.id)?.title)
        assertEquals(slot, a.occurrenceDao().getAll().single())
        // B publishes two consecutive revisions while A is offline. The
        // closing action references a move absent from the final snapshot.
        assertTrue(actions.move(item.id, listOf(item.dueLocal), slot.effectiveLocal, day.plusHours(2)).applied)
        assertTrue(cloud.session(b).synchronize().complete)
        val moved = b.occurrenceDao().getAll().single()
        assertTrue(actions.skip(item.id, listOf(item.dueLocal), moved.effectiveLocal).applied)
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
        assertEquals(6,cloud.calls.size)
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
        ReminderRepository(db).save(imported.copy(title = "Обмен PocketHub"))
        ReminderRepository(db).setFavorite(id, true)
        assertEquals(2,cloud.session(db).synchronize().uploaded)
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
        val original = cloud.files.toMap()
        val newcomer = database()
        assertTrue(runCatching { cloud.connect(newcomer) }.isFailure)
        assertNull(newcomer.syncDao().connection())
        assertEquals(original,cloud.files)
    }
}

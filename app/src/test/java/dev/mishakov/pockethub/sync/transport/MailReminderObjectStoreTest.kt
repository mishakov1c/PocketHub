package dev.mishakov.pockethub.sync.transport

import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.sync.BoundReminderSyncSession
import dev.mishakov.pockethub.sync.SyncRevision
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.defaultReminderObjectStore
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import dev.mishakov.pockethub.data.remainingToday
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.sync.SyncClockEntity
import dev.mishakov.pockethub.sync.ReminderOccurrenceCodec
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import java.io.IOException
import java.io.File
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Base64
import org.json.JSONObject
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MailReminderObjectStoreTest {
    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), ReminderDatabase::class.java
    ).build()

    private val reminder = ReminderEntity(
        "local", "Fixture", "2027-02-28T09:00:00", "daily", true, null, null
    )
    private val root = "https://webdav.cloud.mail.ru/isolated/"
    private val marker = SyncSpaceIdentity("12345678-1234-4123-8123-123456789abc")
    private val name = SyncWire.name(SyncRevision(1, "test"))
    private val markerPath = "/isolated/" + SyncSpaceIdentity.OBJECT_NAME
    private val eventPath = "/isolated/" + name

    private class Dav : SyncHttp {
        val files = mutableMapOf<String, String>()
        val requests = mutableListOf<Pair<String, String>>()
        var breakMove = false
        var loseReply = false
        var noOpPut = false
        var foreignPut = false
        var afterPut: () -> Unit = {}
        var interceptMove: (String) -> Int? = { null }
        private var hasStage = false

        private fun inventory(path: String): String {
            val prefix = path.trimEnd('/') + "/"
            val names = files.keys.filter { it.startsWith(prefix) && !it.removePrefix(prefix).contains("/") }
            fun item(href: String, folder: Boolean) = "<d:response><d:href>" + href +
                "</d:href><d:propstat><d:prop><d:resourcetype>" +
                (if (folder) "<d:collection/>" else "") +
                "</d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
            return "<d:multistatus xmlns:d=\"DAV:\">" + item(prefix, true) +
                (if (hasStage) item(prefix + "reminder-stage-v1/", true) else "") +
                names.joinToString("") { item(it, false) } + "</d:multistatus>"
        }

        override suspend fun request(
            method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
            body: String?, contentType: String
        ): SyncHttpResponse {
            val path = url.encodedPath
            requests += method to path
            fun response(status: Int, value: String = "") = SyncHttpResponse(status, value)
            return when (method) {
                // This fake intentionally ignores conditional PUT.
                "PUT" -> {
                    if (!noOpPut) files[path] = if (foreignPut) "foreign" else requireNotNull(body)
                    afterPut()
                    response(201)
                }
                "MKCOL" -> { hasStage = true; response(201) }
                "PROPFIND" -> response(207, inventory(path))
                "GET" -> files[path]?.let { response(200, it) } ?: response(404)
                "DELETE" -> { files.remove(path); response(204) }
                "MOVE" -> {
                    assertEquals("F", headers["Overwrite"])
                    val target = requireNotNull(headers["Destination"]).toHttpUrl().encodedPath
                    interceptMove(target)?.let { return response(it) }
                    if (!breakMove && target in files) return response(412)
                    files[target] = requireNotNull(files.remove(path))
                    if (loseReply && target.endsWith(".json")) throw IOException("Synthetic lost reply")
                    response(201)
                }
                else -> error(method)
            }
        }
    }

    @Test fun firstMarkerAndEventNeverUsePutAtDestination(): Unit = runBlocking {
        val dav = Dav()
        val store = MailReminderObjectStore(root, "fixture", "secret", {}, dav)
        assertTrue(dav.requests.isEmpty())
        store.createIfAbsent(SyncSpaceIdentity.OBJECT_NAME, marker.encode())
        assertEquals(marker.encode(), dav.files[markerPath])
        store.bindForWrite(marker)
        dav.loseReply = true
        store.createIfAbsent(name, "old immutable body")
        store.createIfAbsent(name, "different payload")
        assertEquals("old immutable body", store.read(name))
        assertFalse(dav.requests.any { (method, path) ->
            method in listOf("PUT", "DELETE") && path in listOf(eventPath, markerPath)
        })
    }

    @Test fun brokenMoveOrChangedSpaceCannotTouchExistingEvent(): Unit = runBlocking {
        val dav = Dav()
        val store = MailReminderObjectStore(root, "fixture", "secret", {}, dav)
        store.bindForWrite(marker)
        dav.files[markerPath] = marker.encode()
        dav.breakMove = true
        assertTrue(runCatching { store.createIfAbsent(name, "bad") }.isFailure)
        assertFalse(eventPath in dav.files)
        dav.breakMove = false
        dav.files[markerPath] = marker.encode().replace("12345678", "87654321")
        assertTrue(runCatching { store.createIfAbsent(name, "bad") }.isFailure)
        assertFalse(eventPath in dav.files)
    }
    @Test fun legacyWebDavRoutingCannotDowngradeMailProtection(): Unit = runBlocking {
        // A rehydrated pre-MAIL settings record uses an absolute WebDAV URL.
        val config = SyncConfig(SyncProvider.WEBDAV, root.removeSuffix("/"), "old-account", "secret")
        val legacy = defaultReminderObjectStore(config) { error("Saved account or host changed") }
        assertTrue(legacy is MailReminderObjectStore)
        assertEquals("Saved account or host changed",
            runCatching { legacy.read(SyncSpaceIdentity.OBJECT_NAME) }.exceptionOrNull()?.message)
        val invalid = listOf(
            "http://webdav.cloud.mail.ru/isolated/",
            "https://webdav.cloud.mail.ru:8443/isolated/",
            "https://webdav.cloud.mail.ru./isolated/",
            "https://bad@webdav.cloud.mail.ru/isolated/",
            "https://webdav.cloud.mail.ru/isolated/?alias=yes"
        )
        for (url in invalid) assertTrue(url,
            runCatching { defaultReminderObjectStore(config.copy(folder = url)) }.isFailure)
        assertTrue(defaultReminderObjectStore(config.copy(folder = "https://dav.example.test/other/"))
            is WebDavObjectStore)
    }

    @Test fun ambiguousStageAndChangedGenerationNeverDelete(): Unit = runBlocking {
        for (mode in listOf("no-op", "foreign", "switch")) {
            val dav = Dav()
            var current = true
            dav.noOpPut = mode == "no-op"
            dav.foreignPut = mode == "foreign"
            if (mode == "switch") dav.afterPut = { current = false }
            val store = MailReminderObjectStore(root, "fixture", "secret", { check(current) }, dav)
            assertTrue(runCatching {
                store.createIfAbsent(SyncSpaceIdentity.OBJECT_NAME, marker.encode())
            }.isFailure)
            assertFalse(dav.requests.any { it.first == "DELETE" || it.first == "MOVE" })
            assertFalse(markerPath in dav.files)
        }
    }

    @Test fun qualificationCacheExpiresAndNeverReusesOnBindingChange(): Unit = runBlocking {
        var now = 0L
        var probes = 0
        val cache = MailReminderProofCache<String> { now }
        suspend fun pass(key: String) = cache.requireQualified(key) { probes++ }
        pass("rootA:revA:spaceA")
        repeat(20) { pass("rootA:revA:spaceA") }
        assertEquals(1, probes)
        pass("rootA:revB:spaceA")
        pass("rootB:revB:spaceA")
        pass("rootB:revB:spaceB")
        assertEquals(4, probes)
        cache.invalidate("rootA:revA:spaceA")
        assertTrue(runCatching { pass("rootA:revA:spaceA") }.isFailure)
        now += MailReminderProofCache.RETRY_MS
        pass("rootA:revA:spaceA")
        assertEquals(5, probes)
        now += MailReminderProofCache.SUCCESS_MS
        pass("rootA:revA:spaceA")
        assertEquals(6, probes)
    }

    @Test fun noOpAndConcurrentMarkerCannotCommitFirstBinding(): Unit = runBlocking {
        val db = database()
        try {
            ReminderRepository(db).save(reminder)
            val dav = Dav()
            fun session() = BoundReminderSyncSession(db, MailReminderObjectStore(root, "test", "secret", {}, dav))
            val one = session()
            val pre = one.prepareFirstSync()
            assertFalse(dav.requests.any { it.first in listOf("PUT", "MOVE", "MKCOL") })
            dav.interceptMove = { if (it == markerPath) 201 else null }
            assertTrue(runCatching { one.confirmFirstSync(pre) }.isFailure)
            assertNull(db.syncDao().connection())
            assertFalse(markerPath in dav.files)
            assertFalse(dav.files.keys.any { it.startsWith("/isolated/ph1-") })

            val two = session()
            val race = two.prepareFirstSync()
            dav.interceptMove = {
                if (it == markerPath) { dav.files[markerPath] = marker.encode(); 412 } else null
            }
            assertTrue(runCatching { two.confirmFirstSync(race) }.isFailure)
            assertNull(db.syncDao().connection())
            assertEquals(marker, SyncSpaceIdentity.decode(dav.files.getValue(markerPath)))
            assertFalse(dav.files.keys.any { it.startsWith("/isolated/ph1-") })
            assertEquals(listOf(reminder), db.reminderDao().getAllForBackup())
        } finally { db.close() }
    }

    @Test fun ph1NoOpAndLostRepliesRespectOutboxThenReplay(): Unit = runBlocking {
        val db = database()
        try {
            ReminderRepository(db).save(reminder)
            val dav = Dav()
            fun session() = BoundReminderSyncSession(db, MailReminderObjectStore(root, "test", "secret", {}, dav))
            fun committed() = dav.files.filterKeys { it.startsWith("/isolated/ph1-") }
            fun isEvent(path: String) = path.startsWith("/isolated/ph1-")

            val first = session()
            val preview = first.prepareFirstSync()
            dav.interceptMove = { if (isEvent(it)) 201 else null }
            assertTrue(runCatching { first.confirmFirstSync(preview) }.isFailure)
            val bound = requireNotNull(db.syncDao().connection())
            assertEquals(bound.spaceId, SyncSpaceIdentity.decode(dav.files.getValue(markerPath)).id)
            val pending = db.syncDao().pending(10)
            assertEquals(1, pending.size)
            assertTrue(committed().isEmpty())

            dav.interceptMove = { if (isEvent(it)) throw IOException("lost before commit") else null }
            assertTrue(runCatching { session().synchronize() }.isFailure)
            assertEquals(pending, db.syncDao().pending(10))
            assertTrue(committed().isEmpty())

            dav.interceptMove = { null }
            dav.loseReply = true
            assertEquals(1, session().synchronize().uploaded)
            assertTrue(db.syncDao().pending(10).isEmpty())
            val immutable = committed()
            assertEquals(1, immutable.size)
            val count = dav.requests.count { it.first in listOf("PUT", "MOVE", "MKCOL") }
            assertEquals(0, session().synchronize().uploaded)
            assertEquals(count, dav.requests.count { it.first in listOf("PUT", "MOVE", "MKCOL") })
            assertEquals(immutable, committed())
            assertEquals(listOf(reminder), db.reminderDao().getAllForBackup())
        } finally { db.close() }
    }

    @Test fun sameEscapedNamedRootUsesSameAddressForReadsAndMarker(): Unit = runBlocking {
        for (url in listOf(
            "https://webdav.cloud.mail.ru/Family%2050%25/",
            "https://webdav.cloud.mail.ru/%D0%A1%D0%B5%D0%BC%D1%8C%D1%8F%20A/"
        )) {
            val dav = Dav()
            val store = MailReminderObjectStore(url, "fixture", "secret", {}, dav)
            val markerPath = url.toHttpUrl().encodedPath + SyncSpaceIdentity.OBJECT_NAME
            assertNull(SyncSpaceIdentityStore(store).inspect())
            val created = SyncSpaceIdentityStore(store).confirm(null)
            assertEquals(created, SyncSpaceIdentityStore(store).inspect())
            assertEquals(created, SyncSpaceIdentity.decode(dav.files.getValue(markerPath)))
            assertTrue(dav.requests.all { it.second.startsWith(url.toHttpUrl().encodedPath) })
        }
    }

    @Test fun previouslyReadableAmbiguousMailRootsNeverBindOrWrite(): Unit = runBlocking {
        for (url in listOf(
            "https://webdav.cloud.mail.ru/",
            "https://webdav.cloud.mail.ru/Family%2520/",
            "https://webdav.cloud.mail.ru/Family%2FWork/",
            "https://webdav.cloud.mail.ru/First/%2e%2e/Family/",
            "https://webdav.cloud.mail.ru/%d0%a1/"
        )) {
            val db = database()
            try {
                val dav = Dav()
                dav.files[url.toHttpUrl().encodedPath + SyncSpaceIdentity.OBJECT_NAME] = marker.encode()
                val store = MailReminderObjectStore(url, "fixture", "secret", {}, dav)
                assertEquals(marker, SyncSpaceIdentityStore(store).inspect())
                val session = BoundReminderSyncSession(db, store)
                val preview = session.prepareFirstSync()
                val failure = runCatching { session.confirmFirstSync(preview) }.exceptionOrNull()
                assertTrue(url, failure is IOException && failure.message!!.contains("read-only"))
                assertTrue(runCatching { store.createIfAbsent(name, "never") }.isFailure)
                assertNull(db.syncDao().connection())
                assertTrue(dav.requests.all { it.first == "PROPFIND" || it.first == "GET" })
            } finally { db.close() }
        }
    }

    @Test fun mailStoreRejectsUnsafeOriginsBeforeAnyRequest(): Unit = runBlocking {
        for (url in listOf(
            "http://webdav.cloud.mail.ru/Fam/",
            "https://webdav.cloud.mail.ru:8443/Fam/",
            "https://webdav.cloud.mail.ru./Fam/",
            "https://webdav.cloud.mail.ru.evil.test/Fam/",
            "https://who@webdav.cloud.mail.ru/Fam/",
            "https://@webdav.cloud.mail.ru/Fam/"
        )) {
            val dav = Dav()
            assertTrue(url,
                runCatching { MailReminderObjectStore(url, "fixture", "secret", {}, dav).listNames() }.isFailure)
            assertTrue(dav.requests.isEmpty())
        }
    }

    private val pairedSeries = ReminderEntity(
        "series-7", "Book 10 min", "2027-02-27T08:00:00", "daily", true, null, null
    )
    private val pairedMove = LocalDateTime.parse("2027-02-28T16:11:00")
    private val pairedId = ReminderOccurrenceIdentity.id(pairedSeries.id, LocalDateTime.parse(pairedSeries.dueLocal))
    private val pairedClock = Clock.fixed(Instant.parse("2027-02-27T08:01:00Z"), ZoneOffset.UTC)

    private suspend fun authorPairedMove(db: ReminderDatabase, dav: Dav): BoundReminderSyncSession {
        dav.files[markerPath] = marker.encode()
        db.syncDao().saveClock(SyncClockEntity(deviceId = "android-mail-pair", counter = 0))
        ReminderRepository(db).save(pairedSeries)
        val active = BoundReminderSyncSession(db, MailReminderObjectStore(root, "fixture", "synthetic", {}, dav))
        active.confirmFirstSync(active.prepareFirstSync())
        val result = ReminderOccurrenceRepository(db, pairedClock)
            .move(pairedSeries.id, listOf(pairedSeries.dueLocal), pairedSeries.dueLocal, pairedMove)
        assertTrue(result.applied)
        assertEquals(1, active.synchronize().uploaded)
        assertTrue(db.syncDao().pending(10).isEmpty())
        val installed = requireNotNull(db.occurrenceDao().getById(pairedId))
        assertEquals(pairedSeries.dueLocal, installed.originalSlot)
        assertEquals("moved", installed.state)
        assertEquals("2027-02-28T16:11:00", installed.effectiveLocal)
        assertPairedSchedule(db, "2027-02-28T16:11:00")
        return active
    }

    private suspend fun assertPairedSchedule(db: ReminderDatabase, adjusted: String) {
        val saved = requireNotNull(db.reminderDao().getById(pairedSeries.id))
        assertEquals(pairedSeries.dueLocal, saved.dueLocal)
        val day = LocalDateTime.parse("2027-02-28T07:00:00").atZone(ZoneOffset.UTC)
        val rows = saved.remainingToday(day, db.occurrenceDao().getForSeries(pairedSeries.id))
        assertEquals(setOf(
            pairedSeries.dueLocal to adjusted,
            "2027-02-28T08:00:00" to "2027-02-28T08:00:00"
        ), rows.map { ReminderDates.formatStorage(it.originalSlot) to ReminderDates.formatStorage(it.effectiveLocal) }.toSet())
        assertEquals(2, rows.map { it.occurrenceId }.distinct().size)
    }

    private fun portable(dav: Dav): Map<String, String> = dav.files
        .mapKeys { it.key.substringAfterLast('/') }
        .filterKeys { it == SyncSpaceIdentity.OBJECT_NAME || SyncWire.isChangeName(it) }.toSortedMap()

    @Test fun androidEmitsActualPortableReminderFixture(): Unit = runBlocking {
        val db = database()
        try {
            val dav = Dav()
            authorPairedMove(db, dav)
            val files = portable(dav)
            assertEquals(3, files.size)
            val envelopes = files.filterKeys(SyncWire::isChangeName).map { (name, bytes) -> SyncWire.decode(name, bytes) }
            assertEquals(setOf(ReminderSyncCollections.REMINDERS, ReminderSyncCollections.OCCURRENCES),
                envelopes.map { it.collection }.toSet())
            val change = envelopes.single { it.collection == ReminderSyncCollections.OCCURRENCES }.change
            assertEquals("android-mail-pair", change.revision.deviceId)
            assertEquals(pairedId, change.recordId)
            assertEquals("2027-02-28T16:11:00", ReminderOccurrenceCodec.decode(pairedId, change.payload!!).effectiveLocal)
            val fileMap = JSONObject()
            for ((name, payload) in files)
                fileMap.put(name, Base64.getEncoder().encodeToString(payload.toByteArray(Charsets.UTF_8)))
            val json = JSONObject().put("schema", 1).put("files", fileMap).toString()
            System.getenv("POCKETHUB_MAIL_PAIR_OUTPUT")?.takeIf { it.isNotBlank() }?.let { path ->
                File(path).also { it.parentFile.mkdirs(); it.writeText(json + "\n", Charsets.UTF_8) }
            }
        } finally { db.close() }
    }

    @Test fun androidAcceptsActualWindowsAuthoredReplyOnlyOnce(): Unit = runBlocking {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/mail-reminder-pair/windows-to-android.json")) {
            "The exact Windows ephemeral test output is required for the round trip"
        }.use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals("1ea78395e67f72fc123151833107c2b37db7591c74f6687170e4a4fc0eeb9959", digest)
        val returned = JSONObject(bytes.toString(Charsets.UTF_8))
        assertEquals(setOf("schema", "files"), returned.keys().asSequence().toSet())
        assertEquals(1, returned.getInt("schema"))
        val encoded = returned.getJSONObject("files")
        val files = encoded.keys().asSequence().associateWith { name ->
            require(name == SyncSpaceIdentity.OBJECT_NAME || SyncWire.isChangeName(name))
            Base64.getDecoder().decode(encoded.getString(name)).toString(Charsets.UTF_8)
        }
        val db = database()
        try {
            val dav = Dav()
            val active = authorPairedMove(db, dav)
            val authored = portable(dav)
            assertEquals(3, authored.size)
            for ((name, body) in authored) assertEquals(name, body, files[name])
            val added = (files.keys - authored.keys).single()
            val ownHead = authored.filterKeys(SyncWire::isChangeName)
                .map { (name, body) -> SyncWire.decode(name, body) }
                .single { it.collection == ReminderSyncCollections.OCCURRENCES }
            val reply = SyncWire.decode(added, files.getValue(added))
            assertEquals(ReminderSyncCollections.OCCURRENCES, reply.collection)
            assertEquals(pairedId, reply.change.recordId)
            assertNotEquals(ownHead.revision.deviceId, reply.revision.deviceId)
            assertTrue(reply.revision.counter > ownHead.revision.counter)
            val snoozed = ReminderOccurrenceCodec.decode(pairedId, reply.change.payload!!)
            assertEquals("snoozed", snoozed.state)
            assertEquals(pairedSeries.dueLocal, snoozed.originalSlot)
            assertEquals("2027-02-28T16:21:00", snoozed.effectiveLocal)
            assertEquals(ownHead.revision.counter, snoozed.baseCounter)
            assertEquals(ownHead.revision.deviceId, snoozed.baseDevice)

            dav.files["/isolated/" + added] = files.getValue(added)
            val writeCount = dav.requests.count { it.first in listOf("PUT", "MOVE", "MKCOL", "DELETE") }
            val pass = active.synchronize()
            assertEquals(0, pass.conflicts)
            assertEquals(0, pass.uploaded)
            assertEquals(1, pass.applied)
            assertPairedSchedule(db, "2027-02-28T16:21:00")
            assertEquals(reply.revision.counter,
                db.syncDao().record(ReminderSyncCollections.OCCURRENCES, pairedId)?.counter)
            val replay = active.synchronize()
            assertEquals(0, replay.applied)
            assertEquals(0, replay.uploaded)
            assertEquals(writeCount, dav.requests.count { it.first in listOf("PUT", "MOVE", "MKCOL", "DELETE") })
            assertEquals(files, portable(dav))
            assertTrue(db.syncDao().pending(10).isEmpty())
            assertFalse(dav.files.keys.any { "occurrence-audit-v1" in it })
        } finally { db.close() }
    }
}

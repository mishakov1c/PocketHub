package dev.mishakov.pockethub.shopping

import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncConfigSource
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.transport.SyncHttp
import dev.mishakov.pockethub.sync.transport.SyncHttpResponse
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Test

class MailPairCheckTest {
    private val code = "012345678901"
    private val root = "https://webdav.cloud.mail.ru/AS-Test-$code/"
    private val ready = "AS-TEST-1 $code ready"

    private class Account(name: String) : SyncConfigSource {
        var config = SyncConfig(SyncProvider.MAIL, "private", name, "test")
        var revision = "1"
        override fun credentialRevision(create: Boolean) = revision
        override fun load() = config
        override fun save(config: SyncConfig) = error("Must never save settings")
        override fun clear() = error("Must never clear settings")
    }

    private inner class Dav : SyncHttp {
        val files = mutableMapOf<String, String>()
        val commands = mutableListOf<String>()
        var allow = true
        var writable = true
        var overwrite = false
        var damage = false
        var race: String? = null
        var redirect = false
        var onRequest: () -> Unit = {}
        override suspend fun request(
            method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
            body: String?, contentType: String
        ): SyncHttpResponse {
            val name = url.pathSegments.last()
            assertEquals(root + name, url.toString())
            assertTrue(authorization?.startsWith("Basic ") == true)
            assertEquals("no-cache", headers["Cache-Control"])
            commands += "$method $name"
            onRequest()
            fun response(code: Int) = SyncHttpResponse(code, "")
            if (redirect) return response(302)
            if (!allow || (!writable && method != "GET")) return response(403)
            return when (method) {
                "GET" -> files[name]?.let { SyncHttpResponse(200, it) } ?: response(404)
                "PUT" -> {
                    assertTrue(name.matches(Regex("s-[a-f0-9]{32}[.]txt")))
                    assertEquals("*", headers["If-None-Match"])
                    assertTrue(requireNotNull(body) in listOf("ready", "probe", "egg", "bread", "milk").map {
                        "AS-TEST-1 $code $it"
                    })
                    assertNull(files.put(name, requireNotNull(body)))
                    response(201)
                }
                "MOVE" -> {
                    assertEquals("F", headers["Overwrite"])
                    val destination = requireNotNull(headers["Destination"])
                    val target = destination.removePrefix(root)
                    assertEquals(root + target, destination)
                    if (target.startsWith("c-")) {
                        assertTrue(target.matches(Regex("c-[a-f0-9]{32}[.]txt")))
                        assertTrue(name.startsWith("s-"))
                    } else {
                        assertTrue(name.startsWith("c-"))
                        assertTrue(target in listOf("pair-v1.txt", "egg.txt", "milk.txt", "bread.txt"))
                        race?.let { files[target] = it }
                    }
                    if (target in files) {
                        if (damage) files[target] = "changed"
                        if (!overwrite) return response(412)
                    }
                    files[target] = requireNotNull(files.remove(name))
                    response(201)
                }
                else -> error("Unexpected method")
            }
        }
    }

    private suspend fun refused(expected: PairProblem, action: suspend () -> Unit) {
        try { action(); fail("accepted") }
        catch (fault: PairFailure) { assertEquals(expected, fault.problem) }
    }

    @Test fun twoAccountsRefreshMarkAndLoseAccessWithoutWritingPersonalObjects() = runBlocking {
        val dav = Dav()
        val owner = MailPairCheck(code, Account("owner"), dav) { true }
        val guest = MailPairCheck(code, Account("guest"), dav) { true }
        refused(PairProblem.MISSING) { guest.run() }
        refused(PairProblem.UNEXPECTED) { guest.run(mark = PairProduct.MILK) }
        assertEquals(listOf("GET pair-v1.txt"), dav.commands)
        assertTrue(owner.run(start = true).isEmpty())
        assertEquals(ready, dav.files["pair-v1.txt"])
        assertEquals(2, dav.commands.count { it.startsWith("PUT ") })
        assertEquals(3, dav.commands.count { it.startsWith("MOVE ") })
        assertEquals(setOf(PairProduct.EGG), owner.run(mark = PairProduct.EGG))
        dav.commands.clear()
        assertEquals(setOf(PairProduct.EGG), guest.run())
        assertEquals(listOf("pair-v1", "egg", "milk", "bread", "pair-v1").map { "GET $it.txt" }, dav.commands)
        assertEquals(setOf(PairProduct.EGG, PairProduct.MILK), guest.run(mark = PairProduct.MILK))
        assertEquals("AS-TEST-1 $code milk", dav.files["milk.txt"])
        assertEquals(setOf(PairProduct.EGG, PairProduct.MILK), owner.run())
        val saved = dav.files.toMap()
        dav.writable = false
        refused(PairProblem.ACCESS) { guest.run(mark = PairProduct.BREAD) }
        assertEquals(2, guest.run().size)
        dav.allow = false
        refused(PairProblem.ACCESS) { guest.run(mark = PairProduct.BREAD) }
        refused(PairProblem.ACCESS) { guest.run() }
        assertEquals(saved, dav.files)
    }

    @Test fun markerMissingAfterReadAndDamagedGoodsAreNeverDisplayed() = runBlocking {
        val dav = Dav()
        val session = MailPairCheck(code, Account("demo"), dav) { true }
        dav.files["pair-v1.txt"] = ready
        dav.onRequest = { if (dav.commands.size == 3) dav.files.clear() }
        refused(PairProblem.MISSING) { session.run() }
        dav.files["pair-v1.txt"] = "$ready\n"
        refused(PairProblem.UNEXPECTED) { session.run(start = true) }
        dav.files["pair-v1.txt"] = ready
        dav.files["milk.txt"] = "AS-TEST-1 $code egg"
        refused(PairProblem.UNEXPECTED) { session.run() }
        dav.redirect = true
        refused(PairProblem.UNEXPECTED) { session.run(start = true) }
        assertTrue(dav.commands.all { it.startsWith("GET ") })
    }

    @Test fun rejectsUnsafeMoveAndChecksExactConcurrentDestination() = runBlocking {
        for (overwrite in listOf(false, true)) {
            val dav = Dav()
            dav.overwrite = overwrite
            dav.damage = !overwrite
            refused(PairProblem.UNSAFE) { MailPairCheck(code, Account("a"), dav) { true }.run(start = true) }
            assertFalse("pair-v1.txt" in dav.files)
        }
        for (content in listOf(ready, "other")) {
            val dav = Dav()
            dav.race = content
            val client = MailPairCheck(code, Account("guest"), dav) { true }
            if (content == ready) assertTrue(client.run(start = true).isEmpty())
            else refused(PairProblem.UNEXPECTED) { client.run(start = true) }
            assertEquals(content, dav.files["pair-v1.txt"])
        }
    }

    @Test fun rejectsNonMailAndPersonalFoldersAndStopsOnAccountChange() = runBlocking {
        val dav = Dav()
        val account = Account("guest")
        for (bad in listOf("../outside", "１２３４５６７８９０１２", "012345678901/", "1")) {
            assertThrows(IllegalArgumentException::class.java) { MailPairCheck(bad, account, dav) { true } }
        }
        val session = MailPairCheck(code, account, dav) { true }
        account.config = account.config.copy(provider = SyncProvider.YANDEX)
        refused(PairProblem.CONNECT) { session.run() }
        for (folder in listOf("AS-Test-$code", "/as-test-$code/child", "/AS-Test-$code/", "x/../AS-Test-$code")) {
            account.config = account.config.copy(provider = SyncProvider.MAIL, folder = folder)
            refused(PairProblem.OVERLAP) { session.run(start = true) }
        }
        assertTrue(dav.commands.isEmpty())
        account.config = account.config.copy(folder = "personal")
        dav.onRequest = { account.revision = "2" }
        refused(PairProblem.CHANGED) { session.run(start = true) }
        refused(PairProblem.CHANGED) { session.run() }
        assertEquals(listOf("GET pair-v1.txt"), dav.commands)
    }
}

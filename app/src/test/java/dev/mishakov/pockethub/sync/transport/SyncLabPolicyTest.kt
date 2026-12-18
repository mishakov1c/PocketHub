package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertThrows
import org.junit.Test

class SyncLabPolicyTest {
    @Test fun fixtureEndpointsOnly() {
        val fixture = SyncConfig(SyncProvider.WEBDAV, SyncLabPolicy.ROOT, "sync-lab", "synthetic-fixture-only")
        SyncLabPolicy.requireConfig(fixture)
        val objectUrl = (fixture.folder + "reminders/object.json").toHttpUrl()
        SyncLabPolicy.requireRequest(objectUrl, null, mapOf("Destination" to fixture.folder + "target"))
        for (bad in listOf(
            "http://10.0.2.2:8443/sync-lab/", "https://10.0.2.2/sync-lab/",
            "https://10.0.2.2:8443/elsewhere/", "https://192.168.1.1:8443/sync-lab/",
            "https://webdav.cloud.mail.ru/sync-lab/", "https://10.0.2.2:8443/sync-lab/a%2Fb",
            "https://10.0.2.2:8443/sync-lab/a%252Fb", "https://10.0.2.2:8443/sync-lab/?x=1"
        )) assertThrows(IllegalArgumentException::class.java) {
            SyncLabPolicy.requireRequest(bad.toHttpUrl(), null, emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SyncLabPolicy.requireRequest(objectUrl, null, mapOf("dEsTiNaTiOn" to "https://github.com/"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SyncLabPolicy.requireConfig(fixture.copy(password = "not-the-fixture"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SyncLabPolicy.requireConfig(fixture.copy(provider = SyncProvider.MAIL))
        }
    }
}

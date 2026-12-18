package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.BuildConfig
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class SyncLabPolicyTest {
    @Test fun fixtureEndpointsOnly() {
        for (windows in listOf(false, true)) {
            val endpoint = SyncLabEndpoint(windows)
            val allowed = if (windows) "127.0.0.1" else "10.0.2.2"
            val other = if (windows) "10.0.2.2" else "127.0.0.1"
            val root = "https://$allowed:8443/sync-lab/"
            assertEquals(root, endpoint.rootAddress)
            val fixture = SyncConfig(SyncProvider.WEBDAV, root, "sync-lab", "synthetic-fixture-only")
            endpoint.requireConfig(fixture)
            val objectUrl = (root + "reminders/object.json").toHttpUrl()
            endpoint.requireRequest(objectUrl, null, mapOf("Destination" to root + "target"))
            for (bad in listOf(
                "http://$allowed:8443/sync-lab/", "https://$allowed/sync-lab/",
                "https://$allowed:8443/elsewhere/", "https://192.168.1.1:8443/sync-lab/",
                "https://$other:8443/sync-lab/", "https://localhost:8443/sync-lab/",
                "https://webdav.cloud.mail.ru/sync-lab/", root + "a%2Fb", root + "a%252Fb", root + "?x=1"
            )) assertThrows(IllegalArgumentException::class.java) {
                endpoint.requireRequest(bad.toHttpUrl(), null, emptyMap())
            }
            assertThrows(IllegalArgumentException::class.java) {
                endpoint.requireRequest(objectUrl, null, mapOf("Destination" to "https://$other:8443/sync-lab/target"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                endpoint.requireConfig(fixture.copy(folder = "https://$other:8443/sync-lab/"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                endpoint.requireConfig(fixture.copy(password = "not-the-fixture"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                endpoint.requireConfig(fixture.copy(provider = SyncProvider.MAIL))
            }
        }
    }

    @Test fun nonLabBuildNeverUsesWindowsLoopbackProperty() {
        if (!BuildConfig.SYNC_LAB) assertFalse(BuildConfig.SYNC_LAB_WINDOWS_LOOPBACK)
        assertEquals(SyncLabEndpoint(BuildConfig.SYNC_LAB && BuildConfig.SYNC_LAB_WINDOWS_LOOPBACK).rootAddress,
            SyncLabPolicy.ROOT)
    }
}

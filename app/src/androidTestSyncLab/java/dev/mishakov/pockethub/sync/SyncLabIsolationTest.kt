package dev.mishakov.pockethub.sync

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.BuildConfig
import dev.mishakov.pockethub.notifications.ReminderAlarmReceiver
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncLabIsolationTest {
    @Suppress("DEPRECATION")
    @Test fun packageAuthoritiesAndReminderDeliveryTargetsAreIsolated() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = context.packageManager
        val pkg = "dev.mishakov.pockethub.release.synclab"
        assertTrue(BuildConfig.SYNC_LAB)
        assertEquals(pkg, context.packageName)
        val app = pm.getApplicationInfo(pkg, 0)
        assertEquals(0, app.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        assertTrue(context.applicationInfo.dataDir.endsWith("/" + pkg))
        for (suffix in listOf(".updates", ".diagnostics")) {
            val provider = requireNotNull(pm.resolveContentProvider(pkg + suffix, 0))
            assertEquals(pkg, provider.packageName)
            assertFalse(provider.exported)
        }
        assertEquals(android.content.pm.PackageManager.PERMISSION_DENIED,
            pm.checkPermission("android.permission.REQUEST_INSTALL_PACKAGES", pkg))
        val sync = pm.getServiceInfo(ComponentName(context, ReminderSyncJob::class.java), 0)
        assertEquals(pkg, sync.packageName)
        assertEquals("android.permission.BIND_JOB_SERVICE", sync.permission)
        val receiver = pm.getReceiverInfo(ComponentName(context, ReminderAlarmReceiver::class.java), 0)
        assertEquals(pkg, receiver.packageName)
        assertFalse(receiver.exported)
        val alarm = PendingIntent.getBroadcast(context, 91234, Intent(context, ReminderAlarmReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        assertEquals(pkg, alarm.creatorPackage)
        assertEquals(app.uid, alarm.creatorUid)
        alarm.cancel()

        val restore = kotlinx.coroutines.runBlocking {
            runCatching {
                val db = dev.mishakov.pockethub.data.ReminderDatabase.getInstance(context)
                val backup = dev.mishakov.pockethub.data.BackupContents(emptyList(), emptyList(), null, emptyMap())
                dev.mishakov.pockethub.data.PocketHubBackup(context, db).restore(backup)
            }
        }
        assertEquals("Backup import is disabled in Sync Lab", restore.exceptionOrNull()?.message)
        var releaseFeedCalled = false
        val feed = kotlinx.coroutines.runBlocking {
            dev.mishakov.pockethub.update.UpdateClient { releaseFeedCalled = true; error("Unexpected release feed") }
                .check(context, force = true)
        }
        assertTrue(feed.releases.isEmpty())
        assertFalse(releaseFeedCalled)

        val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
        try {
            ReminderSyncJob.schedulePeriodic(context)
            assertEquals(pkg, scheduler.getPendingJob(ReminderSyncJob.PERIODIC)?.service?.packageName)
        } finally {
            scheduler.cancel(ReminderSyncJob.PERIODIC)
        }

        // Lab storage is UID-private; never inspect or launch the production app.
        context.getSharedPreferences("sync_lab_isolation_probe", Context.MODE_PRIVATE).edit()
            .putBoolean("lab-only", true).apply()
        assertTrue(context.getSharedPreferences("sync_lab_isolation_probe", Context.MODE_PRIVATE)
            .getBoolean("lab-only", false))
    }

    @Test fun realWebDavFixtureIsCreateOnlyOverScopedTls() = kotlinx.coroutines.runBlocking {
        val root = dev.mishakov.pockethub.sync.transport.SyncLabPolicy.ROOT
        val localTls = java.net.URL(root).openConnection(java.net.Proxy.NO_PROXY)
            as javax.net.ssl.HttpsURLConnection
        try {
            localTls.connectTimeout = 5_000
            localTls.readTimeout = 5_000
            localTls.instanceFollowRedirects = false
            // A credential-free 401 proves the app can reach and validate the disposable fixture.
            assertEquals(401, localTls.responseCode)
        } catch (error: java.io.IOException) {
            val kinds = generateSequence<Throwable>(error) { it.cause }
                .map { it.javaClass.simpleName }.take(6).toList()
            val reason = when {
                error.message.orEmpty().contains("Trust anchor", ignoreCase = true) -> "trust-anchor"
                error.message.orEmpty().contains("hostname", ignoreCase = true) -> "hostname"
                else -> "unspecified"
            }
            throw AssertionError("Local fixture TLS preflight: $reason; $kinds")
        } finally {
            localTls.disconnect()
        }
        val sync = dev.mishakov.pockethub.sync.transport.WebDavObjectStore(root, "sync-lab", "synthetic-fixture-only")
        val name = dev.mishakov.pockethub.sync.transport.SyncSpaceIdentity.OBJECT_NAME
        val payload = """{"fixture":"PocketHub-emulator-only"}"""
        assertTrue(sync.listNames().isEmpty())
        assertTrue(sync.putNew(name, payload))
        assertFalse(sync.putNew(name, """{"fixture":"must not replace"}"""))
        assertEquals(listOf(name), sync.listNames())
        assertEquals(payload, sync.read(name))
    }

}

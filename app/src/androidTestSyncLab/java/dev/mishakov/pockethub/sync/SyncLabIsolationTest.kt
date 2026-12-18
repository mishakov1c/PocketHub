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

        // Lab storage is UID-private; never inspect or launch the production app.
        context.getSharedPreferences("sync_lab_isolation_probe", Context.MODE_PRIVATE).edit()
            .putBoolean("lab-only", true).apply()
        assertTrue(context.getSharedPreferences("sync_lab_isolation_probe", Context.MODE_PRIVATE)
            .getBoolean("lab-only", false))
    }
}

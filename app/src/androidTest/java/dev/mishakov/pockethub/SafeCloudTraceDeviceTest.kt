package dev.mishakov.pockethub

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.notifications.SafeCloudTrace
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SafeCloudTraceDeviceTest {
    @Test fun separateExportRejectsRawFieldsAndStopsCollecting() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val secret = "https://example.invalid/private?token=test-secret"
        SafeCloudTrace.setEnabled(c, false)
        SafeCloudTrace.setEnabled(c, true)
        try {
            SafeCloudTrace.observe(c, "SYNC_START source=manual")
            SafeCloudTrace.observe(c, "SYNC_OK source=manual applied=2 uploaded=3 info=$secret")
            SafeCloudTrace.observe(c, "SYNC_FAILURE $secret")
            SafeCloudTrace.observe(c, "ALARM_SET id=name-of-test-document")
            SafeCloudTrace.observe(c, "UNRECOGNIZED data=$secret")
            SafeCloudTrace.setEnabled(c, false)
            SafeCloudTrace.observe(c, "NOTIFY_RETURNED")
            val content = requireNotNull(c.contentResolver.openInputStream(SafeCloudTrace.export(c)))
                .bufferedReader().use { it.readText() }
            assertTrue(content.contains("SYNC_FAILURE"))
            assertTrue(content.contains("count=2 uploaded=3 source=MANUAL"))
            assertTrue(content.contains("ALARM_SET"))
            assertFalse(content.contains(secret))
            assertFalse(content.contains("name-of-test-document"))
            assertFalse(content.contains("UNRECOGNIZED"))
            assertFalse(content.contains("NOTIFY_RETURNED"))
        } finally {
            SafeCloudTrace.setEnabled(c, false)
            c.noBackupFilesDir.resolve("reminder-safe-cloud-trace.txt").delete()
        }
    }
}

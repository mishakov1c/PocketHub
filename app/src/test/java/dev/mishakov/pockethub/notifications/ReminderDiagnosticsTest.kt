package dev.mishakov.pockethub.notifications

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderDiagnosticsTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test fun journalIsStoredInPrivateFilesAndReadableFromAnotherContext() {
        ReminderDiagnostics.record(app, "FIRST_EVENT")
        ReminderDiagnostics.record(app, "SECOND_EVENT")
        val file = File(app.filesDir, "reminder-diagnostics.log")
        assertTrue(file.exists())
        val snapshot = ReminderDiagnostics.read(ContextWrapper(app))
        val persisted = file.readText()
        assertTrue(persisted.indexOf("FIRST_EVENT") < persisted.indexOf("SECOND_EVENT"))
        assertTrue(snapshot.contains("elapsed="))
        assertTrue(snapshot.contains("pid="))
    }

    @Test fun oldEventsAreRotatedWithoutUnboundedFileGrowth() {
        repeat(350) { index ->
            ReminderDiagnostics.record(app, "entry=$index " + "x".repeat(1800))
        }
        val file = File(app.filesDir, "reminder-diagnostics.log")
        assertTrue(file.length() <= 128 * 1024)
        val snapshot = ReminderDiagnostics.read(app)
        assertTrue(snapshot.contains("entry=349 "))
        assertFalse(snapshot.contains("entry=0 "))
    }

    @Test fun multilineErrorsCannotForgeExtraJournalEvents() {
        ReminderDiagnostics.record(app, "TEST\nFAKE", IllegalStateException("broken\r\nline"))
        val lines = File(app.filesDir, "reminder-diagnostics.log").readLines()
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("TEST FAKE"))
        assertTrue(lines.single().contains("IllegalStateException: broken  line"))
    }

    @Test fun journalFailureDoesNotBreakTheCaller() {
        val blocker = File(app.cacheDir, "not-a-directory").apply { writeText("unchanged") }
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = File(blocker, "child")
        }
        ReminderDiagnostics.record(context, "UNWRITABLE")
        assertEquals("unchanged", blocker.readText())
        assertTrue(ReminderDiagnostics.snapshot(context).summary.contains("ОШИБКА"))
    }

    @Test fun stateSnapshotIncludesAlarmAndBackgroundPermissionInformation() {
        ReminderDiagnostics.recordState(app, "STATE_TEST")
        val snapshot = ReminderDiagnostics.read(app)
        assertTrue(snapshot.contains("STATE_TEST exact="))
        assertTrue(snapshot.contains("notify="))
        assertTrue(snapshot.contains("backgroundRestricted="))
        assertTrue(snapshot.contains("batteryExempt="))
    }

    @Test fun recentCopyContainsTheNewestCompleteEventsWithinASmallTextBudget() {
        repeat(120) { index ->
            ReminderDiagnostics.record(app, "event=$index " + "x".repeat(500))
        }
        val snapshot = ReminderDiagnostics.snapshot(app)
        assertTrue(snapshot.recentText.length < 6500)
        assertTrue(snapshot.recentText.contains("event=119 "))
        assertFalse(snapshot.recentText.contains("event=0 "))
        assertTrue(snapshot.recentText.endsWith("===\n"))
        assertTrue(snapshot.summary.contains("Проверка записи: успешно"))
        assertTrue(snapshot.summary.contains("event=119 "))
    }

    @Test fun fileExportContainsTheEntireSnapshotBeyondTextMessageLimits() {
        repeat(100) { index ->
            ReminderDiagnostics.record(app, "event=$index " + "x".repeat(600))
        }
        val snapshot = ReminderDiagnostics.snapshot(app)
        assertTrue(snapshot.fullText.length > 32_000)
        // Exercise the actual file bytes on all hosts. AndroidX FileProvider's
        // URI containment checks assume "/" and cannot run on Windows paths.
        val file = ReminderDiagnostics.exportFile(app, snapshot)
        val exported = file.readText(Charsets.UTF_8)
        assertEquals(snapshot.fullText, exported)
        assertTrue(exported.contains("event=0 "))
        assertTrue(exported.contains("event=99 "))
    }

    @Test fun exportProviderIsPrivateAndOnlyConfiguredForTheExportCacheDirectory() {
        val info = requireNotNull(app.packageManager.resolveContentProvider(
            "${app.packageName}.diagnostics", PackageManager.GET_META_DATA
        ))
        assertFalse(info.exported)
        assertTrue(info.grantUriPermissions)
        assertEquals(ReminderDiagnosticFileProvider::class.java.name, info.name)
        val parser = requireNotNull(info.loadXmlMetaData(app.packageManager, "android.support.FILE_PROVIDER_PATHS"))
        val roots = mutableListOf<Pair<String, String?>>()
        try {
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name != "paths") {
                    roots.add(parser.name to parser.getAttributeValue(null, "path"))
                }
            }
        } finally {
            parser.close()
        }
        assertEquals(listOf("cache-path" to "diagnostics/"), roots)
    }

    @Test fun clearingTheJournalPreservesOtherAppFilesAndFutureLogging() {
        val unrelated = File(app.filesDir, "keep-this").apply { writeText("unchanged") }
        ReminderDiagnostics.record(app, "OLD_EVENT")
        ReminderDiagnostics.clear(app)
        ReminderDiagnostics.record(app, "NEW_EVENT")
        val snapshot = ReminderDiagnostics.snapshot(app)
        assertFalse(snapshot.fullText.contains("OLD_EVENT"))
        assertTrue(snapshot.fullText.contains("JOURNAL_CLEARED"))
        assertTrue(snapshot.fullText.contains("NEW_EVENT"))
        assertEquals("unchanged", unrelated.readText())
    }
}

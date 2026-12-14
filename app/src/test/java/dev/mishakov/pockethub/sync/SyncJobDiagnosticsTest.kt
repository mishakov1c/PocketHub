package dev.mishakov.pockethub.sync

import android.app.job.JobScheduler
import org.junit.Assert.*
import org.junit.Test

class SyncJobDiagnosticsTest {
    private val unavailable = "private URL and token must not be logged"

    @Test fun olderAndroidNeverCallsNewApis() {
        for (sdk in listOf(26, 31, 33)) {
            val value = SyncJobDiagnostics.reasons(sdk, { throw AssertionError() },
                { throw AssertionError() }, { throw AssertionError() })
            assertEquals("unavailable", value)
        }
    }

    @Test fun android14And15OnlyReadOneReason() {
        for (sdk in 34..35) {
            val value = SyncJobDiagnostics.reasons(sdk,
                { JobScheduler.PENDING_JOB_REASON_DEVICE_STATE },
                { throw AssertionError() }, { throw AssertionError() })
            assertEquals("now=device-state", value)
            assertFalse(value.contains("doze", ignoreCase = true))
        }
    }

    @Test fun android16KeepsBoundedHistoryEvenIfCurrentJobIsRunning() {
        val value = SyncJobDiagnostics.reasons(36, { throw AssertionError() },
            { intArrayOf(JobScheduler.PENDING_JOB_REASON_EXECUTING) },
            { (1L..8L).map { it to intArrayOf(JobScheduler.PENDING_JOB_REASON_QUOTA,
                JobScheduler.PENDING_JOB_REASON_CONSTRAINT_CONNECTIVITY) } })
        assertTrue(value.startsWith("now=executing history=4:quota,connectivity;"))
        assertTrue(value.endsWith("8:quota,connectivity"))
        assertEquals(4, value.count { it == ';' })
    }

    @Test fun unavailablePlatformDetailsAreIndependentAndRedacted() {
        val partial = SyncJobDiagnostics.reasons(36, { throw AssertionError() },
            { throw SecurityException(unavailable) },
            { listOf(42L to intArrayOf(JobScheduler.PENDING_JOB_REASON_DEVICE_STATE)) })
        assertEquals("now=unavailable history=42:device-state", partial)
        val missing = SyncJobDiagnostics.reasons(37, { throw AssertionError() },
            { intArrayOf(12345) }, { throw NoSuchMethodError(unavailable) })
        assertEquals("now=code-12345 history=unavailable", missing)
        assertEquals("now=unavailable", SyncJobDiagnostics.reasons(35,
            { error(unavailable) }, { throw AssertionError() }, { throw AssertionError() }))
    }
}

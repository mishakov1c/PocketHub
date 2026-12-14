package dev.mishakov.pockethub

import dev.mishakov.pockethub.ui.home.syncConflictLabel
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeSyncConflictLabelTest {
    @Test
    fun russianCountIncludesTeensAndCompoundNumbers() {
        for (count in listOf(1, 21, 101)) {
            assertEquals("$count конфликт синхронизации", syncConflictLabel(count))
        }
        for (count in listOf(2, 4, 23, 104)) {
            assertEquals("$count конфликта синхронизации", syncConflictLabel(count))
        }
        for (count in listOf(5, 10, 11, 12, 14, 20, 111)) {
            assertEquals("$count конфликтов синхронизации", syncConflictLabel(count))
        }
    }
}

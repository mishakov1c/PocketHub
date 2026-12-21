package dev.mishakov.pockethub

import androidx.compose.ui.graphics.Color
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.ui.home.HomeSlot
import dev.mishakov.pockethub.ui.home.overdueColor
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeReminderColorTest {
    private val now = ZonedDateTime.parse("2026-12-20T10:30:00+07:00")
    private val due = now.toLocalDateTime()
    private val item = ReminderEntity("daily", "Дело", "2026-12-20T10:30:00", "daily", true, null, null)

    @Test fun highlightsAtDueTimeAndKeepsContrastInBothThemes() {
        val row = HomeSlot(item, due, due)
        assertNull(row.overdueColor(now.minusSeconds(1), dark = true))
        assertEquals(Color(0xFFFF7580), row.overdueColor(now, dark = true))
        assertEquals(Color(0xFFB32737), row.overdueColor(now.plusMinutes(5), dark = false))
    }

    @Test fun usesEffectiveTimeForDeferredAndMovedSlots() {
        val deferred = HomeSlot(item, due, due.plusMinutes(10))
        assertNull(deferred.overdueColor(now, dark = true))
        assertEquals(Color(0xFFFF7580), deferred.overdueColor(now.plusMinutes(10), dark = true))
        assertNull(HomeSlot(item, due, due.plusDays(1)).overdueColor(now, dark = false))
        assertEquals(Color(0xFFFF7580), HomeSlot(item, due.minusDays(1), due).overdueColor(now, dark = true))
    }
}

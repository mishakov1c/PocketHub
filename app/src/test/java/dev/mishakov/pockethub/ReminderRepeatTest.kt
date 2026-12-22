package dev.mishakov.pockethub

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.ui.repeatLabel
import dev.mishakov.pockethub.ui.scheduleSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReminderRepeatTest {
    private val once = ReminderEntity("item", "Пример", "2026-12-14T09:00:00", "once", true, null, null)

    @Test
    fun onlyARecurringSeriesHasAMarkerRegardlessOfActivity() {
        assertNull(once.repeatLabel())
        assertNull(once.copy(repeat = "unknown").repeatLabel())
        assertEquals("Без повтора", once.scheduleSummary())
        for (rule in RepeatRule.entries.filterNot { it == RepeatRule.ONCE }) {
            val item = once.copy(repeat = rule.key, active = false, explicitlyActive = false)
            assertEquals(rule.title, item.repeatLabel()?.short)
            assertEquals("Повтор: ${rule.title}", item.scheduleSummary())
        }
    }

    @Test
    fun shortHomeLabelAndFullSpokenOrMenuRuleUseTheSameSeries() {
        val weekdays = once.copy(repeat = "custom_weekdays", repeatWeekdays = 0b1000101)
        assertEquals("Пн, Ср, Вс", weekdays.repeatLabel()?.short)
        assertEquals("Повтор: Пн, Ср, Вс", weekdays.scheduleSummary())
        val hourly = once.copy(repeat = "hourly", hourInterval = 2, quietStartHour = 22, quietEndHour = 7)
        assertEquals("Каждые 2 ч", hourly.repeatLabel()?.short)
        assertEquals("Каждые 2 ч · Тихие часы 22:00–07:00", hourly.repeatLabel()?.full)
        assertEquals("Повтор: Каждые 2 ч · Тихие часы 22:00–07:00", hourly.scheduleSummary())
    }
}

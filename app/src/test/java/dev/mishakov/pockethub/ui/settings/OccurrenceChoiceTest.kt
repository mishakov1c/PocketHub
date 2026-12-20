package dev.mishakov.pockethub.ui.settings

import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class OccurrenceChoiceTest {
    private val now = ZonedDateTime.parse("2026-12-20T21:35:30+07:00")
    private val snooze = ReminderOccurrenceEntity(
        "id", "series", "2026-12-20T08:00:00", "snoozed", "2026-12-20T22:35:00"
    )

    @Test fun comparesBothDeadlinesAtDecisionTimeWithoutRestartingTheSnooze() {
        val older = snooze.copy(effectiveLocal = "2026-12-20T20:04:00")
        assertEquals(OccurrenceChoice("Оставить отсрочку на час", "до 22:35"), occurrenceChoice(snooze, "", now))
        assertEquals(OccurrenceChoice("Вернуть в просроченные", "срок прошёл в 20:04", true),
            occurrenceChoice(older, "", now))
        assertEquals(OccurrenceChoice("Оставить отсрочку на 40 мин", "до 22:35"),
            occurrenceChoice(snooze, "", now.plusMinutes(20)))
        assertEquals(OccurrenceChoice("Вернуть в просроченные", "срок прошёл в 22:35", true),
            occurrenceChoice(snooze, "", now.plusHours(1).withSecond(0)))
    }

    @Test fun keepsTheDayVisibleAcrossMidnightAndDistinguishesMoves() {
        val tomorrow = snooze.copy(state = "moved", effectiveLocal = "2026-12-21T08:00:00")
        assertEquals(OccurrenceChoice("Сохранить перенос", "на 21 декабря 2026, 08:00"),
            occurrenceChoice(tomorrow, "", now))
        assertEquals(OccurrenceChoice("Вернуть в просроченные", "срок прошёл · 20 декабря 2026, 22:35", true),
            occurrenceChoice(snooze, "", now.plusDays(1)))
    }

    @Test fun closedAndCancelledActionsAreNeverOverdue() {
        assertEquals(OccurrenceChoice("Отметить выполненным"),
            occurrenceChoice(snooze.copy(state = "completed"), "", now.plusDays(1)))
        assertEquals(OccurrenceChoice("Пропустить это напоминание"),
            occurrenceChoice(snooze.copy(state = "skipped", effectiveLocal = null), "", now))
        assertEquals(OccurrenceChoice("Действие отменено"), occurrenceChoice(null, "действие отменено", now))
    }
}

package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import org.junit.Assert.*
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderSyncCodecTest {
    private val item = ReminderEntity("r1", "Оплатить интернет", "2026-12-10T09:00:00", "hourly", true, null, null, 2, "2026-12-10T09:00:00")

    @Test fun roundTripExcludesLocalDelivery() {
        val payload = ReminderSyncCodec.encode(item)
        assertFalse(payload.contains("lastHandledLocal"))
        assertEquals(item.copy(lastHandledLocal = null), ReminderSyncCodec.decode(item.id, payload))
    }

    @Test fun nullableFieldsAndInactiveStateSurvive() {
        val inactive = item.copy(active = false, explicitlyActive = false, repeat = "daily", hourInterval = null, lastHandledLocal = null)
        assertEquals(inactive, ReminderSyncCodec.decode(inactive.id, ReminderSyncCodec.encode(inactive)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun mismatchedIdentityRejected() {
        ReminderSyncCodec.decode("r2", ReminderSyncCodec.encode(item))
    }

    @Test(expected = org.json.JSONException::class)
    fun missingRequiredFieldsRejected() {
        ReminderSyncCodec.decode("r1", "{\"id\":\"r1\"}")
    }
    @Test(expected = IllegalArgumentException::class)
    fun invalidIntervalRejected() {
        ReminderSyncCodec.decode(item.id, ReminderSyncCodec.encode(item.copy(hourInterval = 0)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidDateRejected() {
        ReminderSyncCodec.decode(item.id, ReminderSyncCodec.encode(item.copy(dueLocal = "invalid")))
    }

    @Test fun oldPayloadWithoutScheduleFieldsStillDecodes() {
        val payload = """{"id":"r1","title":"Old hourly","dueLocal":"2026-12-10T09:00:00","repeat":"hourly","active":true,"repeatDay":null,"repeatMonth":null,"hourInterval":2}"""
        assertEquals(item.copy(title = "Old hourly", lastHandledLocal = null), ReminderSyncCodec.decode(item.id, payload))
    }

    @Test fun extendedSchedulesRoundTrip() {
        val quiet = item.copy(quietStartHour = 22, quietEndHour = 9)
        val custom = item.copy(repeat = "custom_weekdays", hourInterval = null, repeatWeekdays = 65)
        for (schedule in listOf(quiet, custom)) {
            assertEquals(
                schedule.copy(lastHandledLocal = null),
                ReminderSyncCodec.decode(schedule.id, ReminderSyncCodec.encode(schedule))
            )
        }
    }

    @Test fun importedClampedSchedulesRetainCalendarMetadata() {
        val monthly = item.copy(repeat = "monthly", dueLocal = "2027-02-28T09:00:00",
            repeatDay = 31, hourInterval = null, lastHandledLocal = null)
        val yearly = monthly.copy(repeat = "yearly", repeatDay = 29, repeatMonth = 2)
        for (schedule in listOf(monthly, yearly)) {
            assertEquals(schedule, ReminderSyncCodec.decode(schedule.id, ReminderSyncCodec.encode(schedule)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReminderSyncCodec.decode(yearly.id, ReminderSyncCodec.encode(yearly.copy(repeatDay = 31)))
        }
    }

    @Test fun windowsWireFixturePreservesDisabledClampedMonthlySeries() {
        val payload = """{"active":false,"dueLocal":"2027-02-28T09:00:00","hourInterval":null,"id":"windows-123","quietEndHour":null,"quietStartHour":null,"repeat":"monthly","repeatDay":31,"repeatMonth":null,"repeatWeekdays":null,"title":"Напоминание"}"""
        val record = ReminderSyncCodec.decode("windows-123", payload)
        assertEquals(31, record.repeatDay)
        assertEquals("Напоминание", record.title)
        assertFalse(record.explicitlyActive)
        assertEquals(record, ReminderSyncCodec.decode(record.id, ReminderSyncCodec.encode(record)))
        for (bad in listOf(
            payload.replace("\"active\":false", "\"active\":false,\"active\":true"),
            payload.replace("\"active\":false", "\"active\":false,\"unknown\":null"),
            payload.replace("09:00:00", "09:00:01"),
            payload.replace("\"hourInterval\":null", "\"hourInterval\":2")
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                ReminderSyncCodec.decode("windows-123", bad)
            }
        }
    }

    @Test fun malformedExtendedSchedulesAreRejected() {
        val custom = item.copy(repeat = "custom_weekdays", hourInterval = null)
        val invalid = listOf(
            custom, custom.copy(repeatWeekdays = 0), custom.copy(repeatWeekdays = 128),
            item.copy(repeatWeekdays = 1), item.copy(quietStartHour = 22),
            item.copy(quietStartHour = 22, quietEndHour = 22),
            item.copy(quietStartHour = -1, quietEndHour = 9),
            item.copy(hourInterval = 24, quietStartHour = 8, quietEndHour = 10),
            custom.copy(repeatWeekdays = 1, quietStartHour = 22, quietEndHour = 9)
        )
        invalid.forEach { schedule ->
            assertThrows(IllegalArgumentException::class.java) {
                ReminderSyncCodec.decode(schedule.id, ReminderSyncCodec.encode(schedule))
            }
        }
        val nonInteger = JSONObject(ReminderSyncCodec.encode(custom)).put("repeatWeekdays", "1")
        assertThrows(ClassCastException::class.java) { ReminderSyncCodec.decode(custom.id, nonInteger.toString()) }
    }
}

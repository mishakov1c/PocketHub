package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import org.junit.Assert.*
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
}

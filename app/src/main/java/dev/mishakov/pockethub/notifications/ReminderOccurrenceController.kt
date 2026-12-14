package dev.mishakov.pockethub.notifications

import android.content.Context
import android.util.Log
import dev.mishakov.pockethub.data.OccurrenceActionResult
import dev.mishakov.pockethub.data.OccurrenceTarget
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import java.time.LocalDateTime
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException

/**
 * UI and notification entry point for single-occurrence actions. Both paths
 * share validation, journaling, stale-notification cancellation and re-arming.
 */
class ReminderOccurrenceController(
    context: Context,
    private val database: ReminderDatabase
) {
    private val appContext = context.applicationContext
    private val repository = ReminderOccurrenceRepository(database)

    suspend fun pending(seriesId: String): List<ReminderOccurrenceEntity> =
        repository.pending(seriesId)

    fun observeAll() = repository.observeAll()

    suspend fun nextTarget(seriesId: String): OccurrenceTarget? =
        repository.nextTarget(seriesId)

    suspend fun allowedSnoozeMinutes(
        seriesId: String,
        slots: List<String>,
        intervals: Iterable<Int>
    ): List<Int> = repository.allowedSnoozeMinutes(seriesId, slots, intervals)

    suspend fun hasOtherRemainingToday(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?
    ): Boolean = repository.hasOtherRemainingToday(seriesId, slots, expectedEffective)

    suspend fun snooze(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?,
        minutes: Int
    ): OccurrenceActionResult = apply(seriesId) {
        repository.snooze(seriesId, slots, expectedEffective, minutes)
    }

    suspend fun move(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?,
        target: LocalDateTime
    ): OccurrenceActionResult = apply(seriesId) {
        repository.move(seriesId, slots, expectedEffective, target)
    }

    suspend fun restore(expected: ReminderOccurrenceEntity): OccurrenceActionResult =
        apply(expected.seriesId) { repository.restore(expected) }

    suspend fun complete(
        seriesId: String,
        slots: List<String>,
        expected: String,
        acceptSnapshot: ((ReminderEntity, List<ReminderOccurrenceEntity>, ZonedDateTime) -> Boolean)? = null
    ): OccurrenceActionResult = apply(seriesId, cancelOnStale = acceptSnapshot == null) {
        repository.complete(seriesId, slots, expected, acceptSnapshot)
    }

    suspend fun skip(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?
    ): OccurrenceActionResult = apply(seriesId) {
        repository.skip(seriesId, slots, expectedEffective)
    }

    suspend fun skipRemainingToday(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?
    ): OccurrenceActionResult = apply(seriesId) {
        repository.skipRemainingToday(seriesId, slots, expectedEffective)
    }

    private suspend fun apply(
        seriesId: String,
        cancelOnStale: Boolean = true,
        action: suspend () -> OccurrenceActionResult
    ): OccurrenceActionResult {
        if (seriesId.isBlank()) return OccurrenceActionResult.stale()
        val result = try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e("PocketHubReminder", "Unable to apply occurrence action", error)
            return OccurrenceActionResult.rejected("Не удалось сохранить изменение. Попробуйте ещё раз.")
        }
        if (result.applied || (cancelOnStale && result.stale)) {
            ReminderNotifications.cancelSeries(appContext, seriesId)
        }
        if (result.applied) {
            try {
                ReminderScheduler(
                    appContext, database.reminderDao(), database.occurrenceDao()
                ).reconcile("occurrence-action")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("PocketHubReminder", "Unable to re-arm reminders after occurrence action", error)
            }
        }
        return result
    }
}

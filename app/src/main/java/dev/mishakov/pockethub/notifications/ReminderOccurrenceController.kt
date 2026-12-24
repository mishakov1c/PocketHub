package dev.mishakov.pockethub.notifications

import android.content.Context
import android.util.Log
import dev.mishakov.pockethub.data.OccurrenceActionResult
import dev.mishakov.pockethub.data.OccurrenceTarget
import dev.mishakov.pockethub.data.OccurrencePlan
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import java.time.LocalDateTime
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

    fun observeCurrent(day: java.time.LocalDate = java.time.LocalDate.now()) = repository.observeCurrent(day)

    internal suspend fun plan(target: OccurrenceTarget) = repository.plan(target)

    suspend fun nextTarget(seriesId: String): OccurrenceTarget? =
        repository.nextTarget(seriesId)

    suspend fun allowedSnoozeMinutes(
        seriesId: String,
        slots: List<String>,
        intervals: Iterable<Int>,
        expectedEffective: String?
    ): List<Int> = repository.allowedSnoozeMinutes(seriesId, slots, intervals, expectedEffective)

    suspend fun hasOtherRemainingToday(
        seriesId: String,
        slots: List<String>,
        expectedEffective: String?,
        allScheduledToday: Boolean = false
    ): Boolean = repository.hasOtherRemainingToday(seriesId, slots, expectedEffective, allScheduledToday)

    internal suspend fun snooze(plan: OccurrencePlan, minutes: Int, preview: LocalDateTime) =
        with(plan.target) { apply(seriesId) {
            repository.snooze(seriesId, slots, expectedEffective, minutes, plan, preview)
        } }

    internal suspend fun move(plan: OccurrencePlan, time: LocalDateTime, confirmed: Boolean) =
        with(plan.target) { apply(seriesId) {
            repository.move(seriesId, slots, expectedEffective, time, plan, confirmed)
        } }

    internal suspend fun complete(plan: OccurrencePlan) = with(plan.target) {
        apply(seriesId) { repository.complete(seriesId, slots, requireNotNull(expectedEffective), plan) }
    }

    internal suspend fun skip(plan: OccurrencePlan) = with(plan.target) {
        apply(seriesId) { repository.skip(seriesId, slots, expectedEffective, plan) }
    }

    suspend fun skip(seriesId: String, slots: List<String>, expectedEffective: String?, expectedEpoch: String? = null) = apply(seriesId) {
        repository.skip(seriesId, slots, expectedEffective, expectedEpoch = expectedEpoch)
    }

    internal suspend fun skipRemainingToday(plan: OccurrencePlan) = with(plan.target) {
        apply(seriesId) { repository.skipRemainingToday(seriesId, slots, expectedEffective, expected = plan) }
    }

    private suspend fun apply(
        seriesId: String,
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
        if (result.applied) {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    ReminderScheduler(
                        appContext, database.reminderDao(), database.occurrenceDao()
                    ).reconcile("occurrence-action")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("PocketHubReminder", "Unable to re-arm reminders after occurrence action", error)
                return result.copy(message = "Изменение сохранено. Повторно синхронизируем уведомления.")
            }
        }
        return result
    }
}

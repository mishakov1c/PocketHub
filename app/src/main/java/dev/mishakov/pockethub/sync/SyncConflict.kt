package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.model.ReminderDates
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject

/**
 * A concurrent occurrence action that was kept on both sides. The record is
 * local metadata only; it never enters the outbox or the cloud history.
 */
internal data class SyncConflictSnapshot(
    val recordId: String,
    val localPayload: String,
    val localCounter: Long,
    val localDevice: String,
    val remotePayload: String?,
    val remoteCounter: Long,
    val remoteDevice: String,
    val detectedAt: Long
) {
    val expectation: SyncConflictExpectation
        get() = SyncConflictExpectation(
            localPayload, localCounter, localDevice, remotePayload, remoteCounter, remoteDevice
        )
}

/** Values captured when the user opened the conflict; a mismatch means "show again". */
internal data class SyncConflictExpectation(
    val localPayload: String,
    val localCounter: Long,
    val localDevice: String,
    val remotePayload: String?,
    val remoteCounter: Long,
    val remoteDevice: String
)

internal object SyncConflictCodec {
    fun encode(value: SyncConflictSnapshot): String = JSONObject()
        .put("localPayload", value.localPayload)
        .put("localCounter", value.localCounter)
        .put("localDevice", value.localDevice)
        .put("remotePayload", value.remotePayload ?: JSONObject.NULL)
        .put("remoteCounter", value.remoteCounter)
        .put("remoteDevice", value.remoteDevice)
        .put("detectedAt", value.detectedAt)
        .toString()

    fun decode(recordId: String, payload: String): SyncConflictSnapshot {
        val json = JSONObject(payload)
        require(json.length() == 7) { "Unexpected conflict record" }
        val localPayload = json.get("localPayload") as String
        val localDevice = json.get("localDevice") as String
        val remoteDevice = json.get("remoteDevice") as String
        val rawRemote = json.get("remotePayload")
        return SyncConflictSnapshot(
            recordId = recordId,
            localPayload = localPayload,
            localCounter = json.getLong("localCounter"),
            localDevice = localDevice,
            remotePayload = rawRemote.takeUnless { it == JSONObject.NULL } as String?,
            remoteCounter = json.getLong("remoteCounter"),
            remoteDevice = remoteDevice,
            detectedAt = json.getLong("detectedAt")
        ).also {
            require(localPayload.isNotBlank() && localDevice.isNotBlank() &&
                remoteDevice.isNotBlank() && it.localCounter > 0 && it.remoteCounter > 0 &&
                (it.remotePayload == null || it.remotePayload.isNotBlank())) {
                "Invalid conflict record"
            }
        }
    }
}

/** One conflict as the user sees it. */
internal data class SyncConflictView(
    val snapshot: SyncConflictSnapshot,
    val title: String,
    val original: String,
    val local: String,
    val remote: String,
    val device: String,
    val detected: String
)

private val slotDisplay = DateTimeFormatter.ofPattern("d MMMM, HH:mm", Locale.forLanguageTag("ru-RU"))
private val detectedDisplay = DateTimeFormatter.ofPattern("d MMMM, HH:mm", Locale.forLanguageTag("ru-RU"))

internal fun describeOccurrenceAction(payload: String?, recordId: String): String {
    if (payload == null) return "действие отменено"
    val item = runCatching { ReminderOccurrenceCodec.decode(recordId, payload) }.getOrNull()
        ?: return "действие недоступно"
    val due = item.effectiveLocal?.let(ReminderDates::parseStorage)
    return when (item.stateValue()?.key) {
        "snoozed" -> "отложено" + (due?.let { " до " + it.format(slotDisplay) } ?: "")
        "moved" -> "перенесено" + (due?.let { " на " + it.format(slotDisplay) } ?: "")
        "completed" -> "выполнено"
        "skipped" -> "пропущено"
        else -> "действие недоступно"
    }
}

internal fun shortDevice(device: String): String =
    if (device.length <= 8) device else device.take(8) + "…"

internal suspend fun loadSyncConflictViews(database: ReminderDatabase): List<SyncConflictView> {
    val dao = database.syncDao()
    val reminders = database.reminderDao()
    return dao.conflicts().mapNotNull { row ->
        val snapshot = runCatching { SyncConflictCodec.decode(row.recordId, row.payload.orEmpty()) }
            .getOrNull() ?: return@mapNotNull null
        val original = runCatching {
            ReminderOccurrenceCodec.decode(snapshot.recordId, snapshot.localPayload)
        }.getOrNull()
        val detected = runCatching {
            LocalDateTime.ofInstant(Instant.ofEpochMilli(snapshot.detectedAt), ZoneId.systemDefault())
                .format(detectedDisplay)
        }.getOrElse { "неизвестно" }
        SyncConflictView(
            snapshot = snapshot,
            title = original?.let { reminders.getById(it.seriesId)?.title } ?: "Напоминание",
            original = original?.originalSlot?.let(ReminderDates::formatDisplay) ?: "срабатывание",
            local = describeOccurrenceAction(snapshot.localPayload, snapshot.recordId),
            remote = describeOccurrenceAction(snapshot.remotePayload, snapshot.recordId),
            device = shortDevice(snapshot.remoteDevice),
            detected = detected
        )
    }
}

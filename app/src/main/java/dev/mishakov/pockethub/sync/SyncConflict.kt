package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.ReminderDates
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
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
    val detectedAt: Long,
    val localChanged: String? = null,
    val remoteChanged: String? = null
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
        .apply {
            value.localChanged?.let { put("localChanged", it) }
            value.remoteChanged?.let { put("remoteChanged", it) }
        }
        .toString()

    fun decode(recordId: String, payload: String): SyncConflictSnapshot {
        val json = JSONObject(payload)
        require(json.length() in setOf(7, 8, 9)) { "Unexpected conflict record" }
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
            detectedAt = json.getLong("detectedAt"),
            localChanged = if (json.has("localChanged")) json.get("localChanged") as String else null,
            remoteChanged = if (json.has("remoteChanged")) json.get("remoteChanged") as String else null
        ).also {
            require(localPayload.isNotBlank() && localDevice.isNotBlank() &&
                remoteDevice.isNotBlank() && it.localCounter > 0 && it.remoteCounter > 0 &&
                (it.remotePayload == null || it.remotePayload.isNotBlank())) {
                "Invalid conflict record"
            }
        }
    }
}

internal enum class ConflictKind { OCCURRENCE, SERIES }

/** One conflict as the user sees it. */
internal data class SyncConflictView(
    val kind: ConflictKind,
    val recordId: String,
    val snapshot: SyncConflictSnapshot?,
    val series: SeriesConflictSnapshot?,
    val title: String,
    val original: String,
    val local: String,
    val remote: String,
    val localChanged: String,
    val remoteChanged: String,
    val device: String,
    val detected: String,
    val consequence: String,
    val localAction: ReminderOccurrenceEntity? = null,
    val remoteAction: ReminderOccurrenceEntity? = null,
    val deletionBlocked: Boolean = false,
    val cloudUnavailableReason: String? = null
)

private val slotDisplay = DateTimeFormatter.ofPattern("d MMMM, HH:mm", Locale.forLanguageTag("ru-RU"))
private val detectedDisplay = DateTimeFormatter.ofPattern("d MMMM, HH:mm", Locale.forLanguageTag("ru-RU"))

private fun describeOccurrenceAction(item: ReminderOccurrenceEntity?): String {
    if (item == null) return "действие недоступно"
    val due = item.effectiveDateTime()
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

internal fun describeChanged(value: String?): String {
    val parsed = value?.let(ReminderDates::parseStorage) ?: return "время не указано"
    return parsed.format(detectedDisplay)
}

// Observe the same decodable records the chooser can actually display. Unrelated
// changes to the journal should not cause lookups of every reminder and its history.
internal fun observeSyncConflictViews(database: ReminderDatabase) =
    database.syncDao().observeConflicts().distinctUntilChanged().map { rows ->
        val (actions, series) = rows.partition { it.collection == ReminderSyncCollections.LOCAL_CONFLICT }
        conflictViews(database, actions, series)
    }.flowOn(Dispatchers.Default)

internal suspend fun loadSyncConflictViews(database: ReminderDatabase): List<SyncConflictView> {
    val dao = database.syncDao()
    return conflictViews(database, dao.conflicts(), dao.seriesConflicts())
}

private suspend fun conflictViews(
    database: ReminderDatabase,
    actions: List<SyncRecordEntity>,
    series: List<SyncRecordEntity>
): List<SyncConflictView> {
    val reminders = database.reminderDao()
    val occurrences = database.occurrenceDao()
    val occurrenceViews = actions.mapNotNull { row ->
        val snapshot = runCatching { SyncConflictCodec.decode(row.recordId, row.payload.orEmpty()) }
            .getOrNull() ?: return@mapNotNull null
        fun decode(payload: String) = runCatching {
            ReminderOccurrenceCodec.decode(snapshot.recordId, payload)
        }.getOrNull()
        val original = decode(snapshot.localPayload)
        val remote = snapshot.remotePayload?.let(::decode)
        SyncConflictView(
            kind = ConflictKind.OCCURRENCE,
            recordId = snapshot.recordId,
            snapshot = snapshot,
            series = null,
            title = original?.let { reminders.getById(it.seriesId)?.title } ?: "Напоминание",
            original = original?.originalSlot?.let(ReminderDates::formatDisplay) ?: "срабатывание",
            local = describeOccurrenceAction(original),
            remote = if (snapshot.remotePayload == null) "действие отменено" else describeOccurrenceAction(remote),
            localAction = original,
            remoteAction = remote,
            localChanged = describeChanged(snapshot.localChanged),
            remoteChanged = describeChanged(snapshot.remoteChanged),
            device = shortDevice(snapshot.remoteDevice),
            detected = describeDetected(snapshot.detectedAt),
            consequence = "Решение отправится всем устройствам. Расписание серии, история и сами напоминания не удаляются."
        )
    }
    val seriesViews = series.mapNotNull { row ->
        val snapshot = runCatching { SeriesConflictCodec.decode(row.recordId, row.payload.orEmpty()) }
            .getOrNull() ?: return@mapNotNull null
        val local = snapshot.localPayload?.let {
            runCatching { ReminderSyncCodec.decode(snapshot.recordId, it) }.getOrNull()
        }
        val remote = snapshot.remotePayload?.let {
            runCatching { ReminderSyncCodec.decode(snapshot.recordId, it) }.getOrNull()
        }
        val rows = occurrences.getForSeries(snapshot.recordId)
        val open = rows.count { it.stateValue()?.isDeliverable == true }
        val queuedDeletion = snapshot.kind == SeriesConflictCodec.QUEUED_DELETE
        val deletion = snapshot.kind == SeriesConflictCodec.DELETE
        val fields = snapshot.kind == SeriesConflictCodec.FIELDS
        fun description(item: dev.mishakov.pockethub.data.ReminderEntity?): String =
            if (item == null) "нет данных" else listOf(item.title, scheduleText(item),
                if (item.explicitlyActive) "включено" else "выключено").joinToString(", ")
        val current = reminders.getById(row.recordId)
        val scheduleBlocked = snapshot.kind == SeriesConflictCodec.SCHEDULE && current?.scheduleEpoch == remote?.scheduleEpoch &&
            (current?.lastHandledLocal != null || rows.any { it.scheduleEpoch == current?.scheduleEpoch && it.deliveredLocal != null }) &&
            !canExplicitlyAcceptPastDeliveryReplan(database,current,remote)
        val localText = if (fields) description(local) else if (queuedDeletion) "удаление приостановлено"
        else if (deletion)
            "напоминание${occurrenceSuffix(open)}"
        else
            "расписание ${scheduleText(local)}${occurrenceSuffix(open)}"
        SyncConflictView(
            kind = ConflictKind.SERIES,
            recordId = snapshot.recordId,
            snapshot = null,
            series = snapshot,
            title = local?.title ?: remote?.title ?: "Напоминание",
            original = if (fields) "Одновременные правки" else if (queuedDeletion) "Неотправленное удаление"
                else if (deletion) "Удаление напоминания" else "Изменение расписания",
            local = localText,
            remote = if (fields) description(remote) else if (deletion) "удалено на другом устройстве" else "расписание ${scheduleText(remote)}",
            localChanged = describeChanged(null),
            remoteChanged = describeChanged(null),
            device = shortDevice(snapshot.remoteDevice),
            detected = describeDetected(snapshot.detectedAt),
            deletionBlocked = scheduleBlocked,
            cloudUnavailableReason = if (!scheduleBlocked) null else when {
                rows.any { it.scheduleEpoch == current?.scheduleEpoch && it.deliveredLocal != null &&
                    it.stateValue()?.isDeliverable == true } ->
                    "Напоминание уже появлялось на этом устройстве, и это срабатывание ещё открыто. Замена срока может его потерять. Оставьте местный вариант или решите позже."
                current != null && current.repeat == "once" && current.lastHandledLocal != null &&
                    rows.none { it.scheduleEpoch == current.scheduleEpoch && it.originalSlot == current.dueLocal &&
                        it.stateValue()?.isDeliverable == false } ->
                    "Напоминание уже сработало на этом устройстве. Сейчас нельзя безопасно заменить его срок. Оставьте местный вариант или решите позже и проверьте обмен."
                else ->
                    "Срок уже связан с обработанным срабатыванием. Приложение пока не может безопасно заменить его. Оставьте местный вариант или решите позже и проверьте обмен."
            },
            consequence = if (fields)
                "Выберите вариант для совпадающих полей. Независимые правки сохранятся."
            else if (queuedDeletion)
                "Удаление приостановлено из-за расхождения версий. Можно отменить его и восстановить напоминание со срабатываниями из облака."
            else if (scheduleBlocked)
                "Нельзя заменить расписание с отметкой доставки. Можно оставить местное расписание."
            else if (deletion)
                "При принятии удаления напоминание будет удалено на всех устройствах. " +
                    "Оставить здесь: напоминание останется только на этом устройстве и перестанет синхронизироваться."
            else
                "Принять облачное расписание: незавершённые срабатывания вне нового расписания будут отменены, " +
                    "местное расписание будет заменено. Если оставить местное расписание, оно появится на других устройствах."
        )
    }
    return occurrenceViews + seriesViews
}

/**
 * An explicit choice of a future deadline may replace a consumed old
 * one-off delivery even when a causal auto-merge proof is unavailable.
 * No current/unsent action, local-only record, or restore guard is waived.
 * The resolution backend rechecks the same predicate on the verified
 * inventory inside its existing mutation transaction.
 */
internal suspend fun canExplicitlyAcceptPastDeliveryReplan(
    database: ReminderDatabase, local: dev.mishakov.pockethub.data.ReminderEntity?,
    remote: dev.mishakov.pockethub.data.ReminderEntity?
): Boolean {
    if (local == null || remote == null || local.id != remote.id || local.syncLocalOnly ||
        local.kind != "scheduled" || remote.kind != "scheduled" ||
        local.scheduleEpoch != null || remote.scheduleEpoch != null ||
        local.repeat != "once" || remote.repeat != "once" ||
        local.active || !remote.explicitlyActive) return false
    val oldDue = ReminderDates.parseStorage(local.dueLocal) ?: return false
    val nextDue = ReminderDates.parseStorage(remote.dueLocal) ?: return false
    val handled = local.lastHandledLocal?.let(ReminderDates::parseStorage) ?: return false
    val now = LocalDateTime.now()
    if (handled != oldDue || oldDue.toLocalDate() >= now.toLocalDate() || nextDue <= now) return false
    val dao = database.syncDao()
    val binding = dao.connection() ?: return false
    if (!SnapshotSession.initialized(dao,binding.spaceId)) return false
    val rows = database.occurrenceDao().getForSeries(local.id)
    if (rows.any { it.scheduleEpoch == local.scheduleEpoch && it.stateValue()?.isDeliverable == true } ||
        dao.record(ReminderSyncCollections.LOCAL_RESTORE_HOLD,local.id) != null) return false
    val ids = rows.mapTo(hashSetOf()) { it.id }
    // Include journal-only actions whose old projections were pruned. A
    // tombstone whose parent cannot be identified remains a blocker.
    for (row in dao.records()) if (row.collection == ReminderSyncCollections.OCCURRENCES && row.payload != null) {
        val decoded = runCatching { ReminderOccurrenceCodec.decode(row.recordId,row.payload,row.schemaVersion) }.getOrNull() ?: return false
        if (decoded.seriesId == local.id) ids.add(row.recordId)
    }
    if (dao.conflicts().any { it.recordId in ids }) return false
    return dao.pending(Int.MAX_VALUE).none { row ->
        row.collection == ReminderSyncCollections.REMINDERS && row.recordId == local.id ||
        row.collection == ReminderSyncCollections.OCCURRENCES &&
            (row.recordId in ids || row.payload == null ||
                runCatching { ReminderOccurrenceCodec.decode(row.recordId,row.payload,row.schemaVersion).seriesId == local.id }.getOrDefault(true))
    }
}

private fun occurrenceSuffix(open: Int): String {
    if (open == 0) return ""
    return ", открытых срабатываний $open"
}

private fun scheduleText(item: dev.mishakov.pockethub.data.ReminderEntity?): String {
    if (item?.kind == "inbox") return "Без срока"
    if (item == null) return "нет данных"
    val repeat = when (item.repeat) {
        "daily" -> "ежедневно"
        "weekly" -> "еженедельно"
        "monthly" -> "ежемесячно"
        "yearly" -> "ежегодно"
        "hourly" -> "каждый час"
        "custom_weekdays" -> "по дням недели"
        else -> "один раз"
    }
    return "${ReminderDates.formatDisplay(item.dueLocal)}, $repeat"
}

private fun describeDetected(value: Long): String {
    if (value <= 0) return "неизвестно"
    return runCatching {
        LocalDateTime.ofInstant(Instant.ofEpochMilli(value), ZoneId.systemDefault()).format(detectedDisplay)
    }.getOrElse { "неизвестно" }
}

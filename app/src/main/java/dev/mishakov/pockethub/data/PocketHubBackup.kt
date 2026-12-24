package dev.mishakov.pockethub.data

import android.content.Context
import android.content.SharedPreferences
import androidx.room.withTransaction
import dev.mishakov.pockethub.data.timer.ExerciseNameSize
import dev.mishakov.pockethub.data.timer.PomodoroSettingsEntity
import dev.mishakov.pockethub.data.timer.TabataPresetEntity
import dev.mishakov.pockethub.data.timer.TimerKeepOnStore
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.sync.SyncJournal
import dev.mishakov.pockethub.sync.holdRestoredReminder
import dev.mishakov.pockethub.sync.ReminderOccurrenceCodec
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerConfigCodec
import dev.mishakov.pockethub.notifications.ReminderDeliveryMechanism
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal class PocketHubBackup(context: Context, private val database: ReminderDatabase) {
    private val app = context.applicationContext

    suspend fun export(): ByteArray = withContext(Dispatchers.IO) {
        database.withTransaction {
            val timers = database.timerDao()
            val reminderRows = database.reminderDao().getAllForBackup()
            val occurrenceRows = database.occurrenceDao().currentSlots(LocalDate.now().toString())
            val presets = timers.getTabataPresetsForBackup()
            val preferenceJson = JSONObject()
            preferenceKeys.forEach { (file, keys) ->
                val values = preferences(file).all.filterKeys { it in keys }
                preferenceJson.put(file, JSONObject(values))
            }
            JSONObject()
                .put("format", format)
                .put("version", if (reminderRows.any { it.scheduleEpoch != null }) 2 else 1)
                .put("reminders", JSONArray(reminderRows.map { it.toJson() }))
                .put("reminder_occurrences", JSONArray(occurrenceRows.map { it.toJson() }))
                .put("tabata_presets", JSONArray(presets.map { it.toJson() }))
                .put("pomodoro_settings", timers.getPomodoroSettings()?.toJson() ?: JSONObject.NULL)
                .put("preferences", preferenceJson)
                .toString()
                .toByteArray(Charsets.UTF_8)
                .also { require(it.size <= maxBytes) }
        }
    }

    suspend fun restore(backup: BackupContents): Unit = withContext(Dispatchers.IO + NonCancellable) {
        ReminderRepository.mutationLock.withLock {
            require(dev.mishakov.pockethub.sync.reminderMutationAllowed(database)) { "Завершите синхронизацию устройств" }
            if (backup.reminders.any { it.scheduleEpoch != null }) require(dev.mishakov.pockethub.sync.inboxMutationAllowed(database))
            backup.reminders.forEach(::validateReminder)
            backup.occurrences.forEach(::validateOccurrence)
            val undoPreferences = mutableListOf<Pair<SharedPreferences, Map<String, Any?>>>()
            try {
                database.withTransaction {
                    val reminderDao = database.reminderDao()
                    val occurrenceDao = database.occurrenceDao()
                    val timerDao = database.timerDao()
                    if (timerDao.getSessions().isNotEmpty()) throw BackupConflict()
                    val journal = SyncJournal(database)
                    backup.reminders.forEach {
                        val existing = reminderDao.getById(it.id)
                        if (existing != null && existing != it) throw BackupConflict()
                        if (existing == null) {
                            // A stale manual backup must not resurrect a synchronized deletion.
                            if (database.syncDao().record(ReminderSyncCollections.REMINDERS, it.id) != null) throw BackupConflict()
                            database.syncDao().holdRestoredReminder(it.id)
                            if (it.syncLocalOnly) {
                                reminderDao.save(it)
                            } else {
                                journal.recordLocal(ReminderSyncCollections.REMINDERS, it.id, stampFields = true) {
                                    reminderDao.save(it)
                                    ReminderSyncCodec.encode(it)
                                }
                            }
                        }
                    }
                    backup.occurrences.forEach {
                        val existing = occurrenceDao.getById(it.id)?.copy(localAudit = null)
                        if (existing != null && existing != it) throw BackupConflict()
                        if (existing == null) {
                            if (database.syncDao().record(ReminderSyncCollections.OCCURRENCES, it.id) != null) {
                                throw BackupConflict()
                            }
                            val series = reminderDao.getById(it.seriesId) ?: throw BackupConflict()
                            if (!series.isScheduled || series.scheduleEpoch != it.scheduleEpoch) throw BackupConflict()
                            val original = it.originalDateTime() ?: throw BackupConflict()
                            // Closed facts can refer to a previous schedule. Only
                            // an open delivery needs a slot on the current one.
                            if (!series.isScheduledSlot(original) && it.stateValue()?.isDeliverable != false) {
                                throw BackupConflict()
                            }
                            database.syncDao().holdRestoredReminder(it.seriesId)
                            if (series.syncLocalOnly) {
                                occurrenceDao.save(it)
                            } else {
                                journal.recordLocal(ReminderSyncCollections.OCCURRENCES, it.id) {
                                    occurrenceDao.save(it)
                                    ReminderOccurrenceCodec.encode(it)
                                }
                            }
                        }
                    }
                    backup.presets.forEach {
                        val existing = timerDao.getTabataPreset(it.id)
                        if (existing != null && existing != it) throw BackupConflict()
                        timerDao.saveTabataPreset(it)
                    }
                    backup.pomodoro?.let {
                        val existing = timerDao.getPomodoroSettings()
                        if (existing != null && existing != it) throw BackupConflict()
                        timerDao.savePomodoroSettings(it)
                    }
                    backup.preferences.forEach { (file, incoming) ->
                        val target = preferences(file)
                        val old = target.all
                        if (incoming.any { (key, value) -> key in old && old[key] != value }) {
                            throw BackupConflict()
                        }
                        undoPreferences += target to incoming.keys.associateWith { old[it] }
                        check(target.write(incoming))
                    }
                }
            } catch (failure: Exception) {
                undoPreferences.asReversed().forEach { (target, values) ->
                    if (!target.write(values)) failure.addSuppressed(IllegalStateException("Preference rollback failed"))
                }
                throw failure
            }
        }
        TimerSignalStore.get(app).reload()
        TimerKeepOnStore.get(app).reload()
    }

    private fun preferences(file: String): SharedPreferences = app.getSharedPreferences(file, Context.MODE_PRIVATE)

    companion object {
        private const val format = "pockethub-backup"
        private const val maxBytes = 8 * 1024 * 1024
        private val preferenceKeys = mapOf(
            "tabata_settings" to setOf("config", "preset", "exercise_name_size"),
            "pockethub-modules" to setOf("enabled-timers"),
            "pockethub-timer-signals" to setOf(
                "tabata-sound", "tabata-vibration", "pomodoro-sound", "pomodoro-vibration"
            ),
            "pockethub-timer-keep-on" to setOf("tabata", "pomodoro"),
            "pockethub-diagnostic" to setOf("delivery-mechanism")
        )

        fun read(input: InputStream): BackupContents {
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(bytes.size() + count <= maxBytes)
                bytes.write(buffer, 0, count)
            }
            val root = JSONObject(bytes.toString(Charsets.UTF_8.name()))
            require(root.string("format") == format && root.integer("version") in 1..2)
            val reminders = root.getJSONArray("reminders").mapObjects { readReminder(it) }
            val occurrences = root.optJSONArray("reminder_occurrences")
                ?.mapObjects { readOccurrence(it) }
                .orEmpty()
            if (root.integer("version") == 1) require(reminders.none { it.scheduleEpoch != null } && occurrences.none { it.scheduleEpoch != null })
            val byId = reminders.associateBy { it.id }
            require(occurrences.none { byId[it.seriesId]?.isInbox == true || (byId[it.seriesId] != null && it.scheduleEpoch != byId[it.seriesId]?.scheduleEpoch) })
            val presets = root.getJSONArray("tabata_presets").mapObjects { readPreset(it) }
            require(reminders.map { it.id }.toSet().size == reminders.size)
            require(occurrences.map { it.id }.toSet().size == occurrences.size)
            require(presets.map { it.id }.toSet().size == presets.size)
            val pomodoro = root.get("pomodoro_settings").takeUnless { it == JSONObject.NULL }
                ?.let { readPomodoro(it as JSONObject) }
            val preferences = root.getJSONObject("preferences")
            val settings = preferences.keys().asSequence().associateWith { file ->
                val entries = preferences.getJSONObject(file)
                val keys = requireNotNull(preferenceKeys[file])
                entries.keys().asSequence().associateWith { key ->
                    require(key in keys)
                    entries.get(key).also { validatePreference(key, it) }
                }
            }
            return BackupContents(reminders, presets, pomodoro, settings, currentSlots(reminders, occurrences))
        }

        // Closed slots still suppress duplicate notifications. Keep every
        // active exception and current/future closure, but only the latest
        // past closure for each repeat schedule, matching snapshot retention.
        private fun currentSlots(
            reminders: List<ReminderEntity>, rows: List<ReminderOccurrenceEntity>
        ): List<ReminderOccurrenceEntity> {
            val today = LocalDate.now()
            val repeats = reminders.filter { it.repeat != "once" }.mapTo(hashSetOf()) { it.id }
            val closed = rows.filter {
                it.seriesId in repeats && it.stateValue()?.isDeliverable == false &&
                    it.originalDateTime()?.toLocalDate()?.isBefore(today) == true &&
                    (it.effectiveDateTime()?.toLocalDate() ?: LocalDate.MIN) < today
            }
            val last = closed.groupBy { it.seriesId }.mapValues { (_, slots) -> slots.maxOf { it.originalSlot } }
            val redundant = closed.filter { it.originalSlot != last[it.seriesId] }.mapTo(hashSetOf()) { it.id }
            return rows.filterNot { it.id in redundant }
        }

        private fun readReminder(row: JSONObject) = ReminderEntity(
            id = row.string("id"),
            title = row.string("title"),
            dueLocal = row.get("dueLocal").takeUnless { it == JSONObject.NULL } as String?,
            repeat = row.string("repeat"),
            active = row.get("active") as Boolean,
            repeatDay = row.optionalInt("repeatDay"),
            repeatMonth = row.optionalInt("repeatMonth"),
            hourInterval = row.optionalInt("hourInterval"),
            lastHandledLocal = row.get("lastHandledLocal").takeUnless { it == JSONObject.NULL } as String?,
            favorite = if (row.has("favorite")) row.get("favorite") as Boolean else false,
            explicitlyActive = if (row.has("explicitlyActive")) row.get("explicitlyActive") as Boolean else row.get("active") as Boolean,
            repeatWeekdays = row.optionalInt("repeatWeekdays", required = false),
            quietStartHour = row.optionalInt("quietStartHour", required = false),
            quietEndHour = row.optionalInt("quietEndHour", required = false),
            syncLocalOnly = if (row.has("syncLocalOnly")) row.get("syncLocalOnly") as Boolean else false,
            kind = if (row.has("kind")) row.string("kind") else "scheduled",
            inboxRank = if (row.has("inboxRank") && !row.isNull("inboxRank")) row.long("inboxRank") else null,
            scheduleEpoch = if (row.has("scheduleEpoch") && !row.isNull("scheduleEpoch")) row.string("scheduleEpoch") else null
        ).also(::validateReminder)

        private fun validateReminder(item: ReminderEntity) {
            require(item.id.isNotBlank() && item.title.isNotBlank())
            require(item.lastHandledLocal == null || ReminderDates.parseStorage(item.lastHandledLocal) != null)
            require(item.scheduleIssue() == null) { "Invalid reminder schedule" }
        }

        private fun readOccurrence(row: JSONObject) = ReminderOccurrenceEntity(
            id = row.string("id"),
            seriesId = row.string("seriesId"),
            originalSlot = row.string("originalSlot"),
            state = row.string("state"),
            effectiveLocal = row.get("effectiveLocal").takeUnless { it == JSONObject.NULL } as String?,
            deliveredLocal = row.get("deliveredLocal").takeUnless { it == JSONObject.NULL } as String?,
            baseCounter = if (row.has("baseCounter")) (row.get("baseCounter") as Number).toLong() else null,
            baseDevice = if (row.has("baseDevice")) row.get("baseDevice") as String else null,
            changedLocal = if (row.has("changedLocal")) row.get("changedLocal") as String else null,
            scheduleEpoch = if (row.has("scheduleEpoch") && !row.isNull("scheduleEpoch")) row.string("scheduleEpoch") else null
        ).also(::validateOccurrence)

        private fun validateOccurrence(item: ReminderOccurrenceEntity) {
            require(item.occurrenceIssue() == null) { "Invalid occurrence exception" }
        }

        private fun readPreset(row: JSONObject) = TabataPresetEntity(
            row.string("id"), row.string("name"), row.string("config"), row.long("createdAtMs")
        ).also { require(it.id.isNotBlank() && it.name.isNotBlank() && TimerConfigCodec.decode(it.config) is TimerConfig.Tabata) }

        private fun readPomodoro(row: JSONObject) = PomodoroSettingsEntity(
            row.integer("id"), row.integer("workMinutes"), row.integer("shortMinutes"),
            row.integer("longMinutes"), row.integer("intervalsBeforeLong")
        ).also {
            require(it.id == 1 && PomodoroConfig(it.workMinutes, it.shortMinutes, it.longMinutes, it.intervalsBeforeLong).isValid)
        }

        private fun validatePreference(key: String, value: Any) {
            val valid = when (key) {
                "config" -> value is String && TimerConfigCodec.decode(value) is TimerConfig.Tabata
                "preset" -> value is String && value.isNotBlank()
                "exercise_name_size" -> ExerciseNameSize.entries.any { it.key == value }
                "delivery-mechanism" -> ReminderDeliveryMechanism.entries.any { it.key == value }
                else -> value is Boolean
            }
            require(valid)
        }

        private fun JSONObject.string(key: String): String = get(key) as String
        private fun JSONObject.integer(key: String): Int = get(key) as Int
        private fun JSONObject.optionalInt(key: String, required: Boolean = true): Int? =
            if (!required && !has(key)) null else get(key).takeUnless { it == JSONObject.NULL } as Int?
        private fun JSONObject.long(key: String): Long = when (val number = get(key)) {
            is Int -> number.toLong()
            is Long -> number
            else -> error("Expected an integer")
        }

        private fun <T> JSONArray.mapObjects(read: (JSONObject) -> T): List<T> =
            List(length()) { index -> read(getJSONObject(index)) }

        private fun SharedPreferences.write(values: Map<String, Any?>): Boolean {
            val editor = edit()
            values.forEach { (key, value) ->
                when (value) {
                    null -> editor.remove(key)
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    else -> error("Unsupported preference")
                }
            }
            return editor.commit()
        }

        private fun ReminderEntity.toJson() = JSONObject()
            .put("id", id).put("title", title).put("dueLocal", dueLocal ?: JSONObject.NULL).put("repeat", repeat).put("active", active)
            .put("repeatDay", repeatDay ?: JSONObject.NULL).put("repeatMonth", repeatMonth ?: JSONObject.NULL)
            .put("hourInterval", hourInterval ?: JSONObject.NULL).put("lastHandledLocal", lastHandledLocal ?: JSONObject.NULL)
            .put("explicitlyActive", explicitlyActive)
            .put("favorite", favorite)
            .put("repeatWeekdays", repeatWeekdays)
            .put("quietStartHour", quietStartHour)
            .put("quietEndHour", quietEndHour)
            .put("syncLocalOnly", syncLocalOnly)
            .apply { if (scheduleEpoch != null) {
                put("kind", kind); put("inboxRank", inboxRank ?: JSONObject.NULL); put("scheduleEpoch", scheduleEpoch)
            } }

        private fun ReminderOccurrenceEntity.toJson() = JSONObject()
            .put("id", id).put("seriesId", seriesId).put("originalSlot", originalSlot)
            .put("state", state).put("effectiveLocal", effectiveLocal ?: JSONObject.NULL)
            .put("deliveredLocal", deliveredLocal ?: JSONObject.NULL)
            .apply {
                if (baseCounter != null && baseDevice != null) {
                    put("baseCounter", baseCounter)
                    put("baseDevice", baseDevice)
                }
            }
            .apply {
                changedLocal?.let { put("changedLocal", it) }
                scheduleEpoch?.let { put("scheduleEpoch", it) }
            }

        private fun TabataPresetEntity.toJson() = JSONObject()
            .put("id", id).put("name", name).put("config", config).put("createdAtMs", createdAtMs)

        private fun PomodoroSettingsEntity.toJson() = JSONObject()
            .put("id", id).put("workMinutes", workMinutes).put("shortMinutes", shortMinutes)
            .put("longMinutes", longMinutes).put("intervalsBeforeLong", intervalsBeforeLong)
    }
}

internal data class BackupContents(
    val reminders: List<ReminderEntity>,
    val presets: List<TabataPresetEntity>,
    val pomodoro: PomodoroSettingsEntity?,
    val preferences: Map<String, Map<String, Any>>,
    val occurrences: List<ReminderOccurrenceEntity> = emptyList()
)

internal class BackupConflict : IllegalStateException()

package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.notifications.DeliveryStage
import dev.mishakov.pockethub.notifications.DeliveryTrace
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import dev.mishakov.pockethub.notifications.ExchangeReason
import dev.mishakov.pockethub.notifications.ExchangeSummary
import dev.mishakov.pockethub.sync.transport.ReminderTransferObserver
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import dev.mishakov.pockethub.notifications.DeliveryJournal
import dev.mishakov.pockethub.notifications.DeliverySource
import dev.mishakov.pockethub.notifications.DeliveryStep
import android.content.Context
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import android.net.ConnectivityManager
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Per-pass context follows IO switches. A waiting/joined job cannot inherit another pass's stage.
internal class ExchangeProgress(private val context: Context, private val origin: DeliverySource) :
    AbstractCoroutineContextElement(Key) {
    val trace = DeliveryTrace.current()
    val started = System.currentTimeMillis()
    private val startNanos = System.nanoTime()
    var retries = 0
    var sent = 0
    var applied = 0
    var conflicts: Int? = null
    private val metrics = mutableMapOf<String, Int>()
    val observer = ReminderTransferObserver { key, delta ->
        if (key == "verify") stage = DeliveryStage.VERIFY
        else synchronized(metrics) { metrics[key] = (metrics[key] ?: 0) + delta }
    }

    suspend fun finish(reason: ExchangeReason, db: ReminderDatabase?, error: Exception? = null): ExchangeSummary {
        val duration = (System.nanoTime() - startNanos) / 1_000_000
        val dao = db?.syncDao()
        val pending = runCatching { dao?.outboxSize() }.getOrNull()
        val count = conflicts ?: runCatching {
            dao?.let { it.conflicts().size + it.seriesConflicts().size }
        }.getOrNull()
        val code = error?.let { Regex("HTTP ([1-5][0-9]{2})").find(it.message.orEmpty())?.groupValues?.get(1)?.toInt() }
        return synchronized(metrics) {
            ExchangeSummary(reason, started, duration, metrics["found"] ?: 0, metrics["downloaded"] ?: 0,
                metrics["cached"] ?: 0, applied, sent, pending, count, metrics["requests"] ?: 0,
                retries + (metrics["legacyRetries"] ?: 0), code)
        }
    }
    // One entry per phase, not two entries for every item in a large upload.
    private val seen = mutableSetOf<DeliveryStage>()
    companion object Key : CoroutineContext.Key<ExchangeProgress>
    var stage = DeliveryStage.CONNECTION
        set(value) {
            field = value
            if (seen.add(value)) DeliveryJournal.record(context, origin, DeliveryStep.STAGE, stage = value, trace = trace)
        }
}

/** Local-only telemetry. No provider text, identifiers, URLs or reminder content. */
internal object SyncHealth {
    const val AUTO = "auto"
    const val LAST = "last" // Full, no conflicts or remaining local changes
    const val ATTEMPT = "attempt"
    const val CLOUD = "cloud"
    const val ERROR_AT = "error_at"
    const val ERROR_STAGE = "error_stage"
    const val CLOUD_KIND = "cloud_kind"
    const val LAST_ERROR = "last_error"
    const val ERROR_CODE = "error_code"
    const val LAST_RESULT = "last_result"
    const val FAILURE_COUNT = "failure_count"
    const val RETRY_AT = "retry_at"
    const val LAST_SOURCE = "last_source"
    const val ERRORS = "errors"
    const val STATUS = "status"
    const val BACKGROUND = "background"
    const val BACKGROUND_OK = "background_ok"
    private data class Target(val database: ReminderDatabase, val space: String, val config: SyncConfig) {
        override fun toString() = "Automatic sync target"
    }
    private val gate = AutomaticSyncGate<Target>()
    @Volatile var running = false
        private set

    fun prefs(context: Context) = context.applicationContext.getSharedPreferences(
        "sync_health", Context.MODE_PRIVATE
    )

    fun currentStatus(values: Map<String, *>, pending: Long, conflicts: Int): String {
        val state = values[LAST_RESULT]
        val current = (values[STATUS] as? String).orEmpty()
        val auto = values[AUTO] != false
        val label = when {
            state == "running" || current == "Обмен…" ->
                if (running) "Синхронизация выполняется" else "Обмен прерван"
            state == "error" || state == "cancel" -> current
            conflicts > 0 -> "Обнаружены конфликты · $conflicts"
            !auto -> "Автосинхронизация приостановлена"
            state == DeliveryStep.PARTIAL.name || state == DeliveryStep.CONFLICT.name -> "Обмен завершён частично"
            pending > 0 -> "Ожидается отправка изменений · $pending"
            state == DeliveryStep.OK.name || current == "Успешно" -> "Обмен с облаком завершён"
            else -> current.ifBlank { "Обмен ещё не выполнялся" }
        }
        return if (pending > 0 && !label.startsWith("Ожидается")) "$label\nВ очереди · $pending" else label
    }

    fun cloudDetails(values: Map<String, *>): String {
        val stamp = (values[CLOUD] ?: values[LAST]) as? Long ?: 0L
        val kind = if (values[CLOUD_KIND] == "partial") "частичный" else "полный"
        val heading = "Последний успешный обмен с облаком"
        return if (stamp == 0L) "$heading · ещё не было" else "$heading ($kind)\n${time(stamp)}"
    }

    fun attemptLabel(values: Map<String, *>) =
        if (running && values[LAST_RESULT] == "running") "Начало текущей попытки" else "Последняя попытка"

    fun errorHeading(values: Map<String, *>) = when (values[ERROR_STAGE]) {
        DeliveryStage.DOWNLOAD.name -> "Ошибка чтения облака"
        DeliveryStage.UPLOAD.name -> "Ошибка отправки"
        DeliveryStage.VERIFY.name -> "Ошибка проверки записи"
        DeliveryStage.MERGE.name -> "Ошибка применения изменений"
        DeliveryStage.NOTIFICATION.name -> "Ошибка обновления уведомлений"
        else -> "Ошибка синхронизации"
    }

    fun failureDescription(values: Map<String, *>) = safeFailure(values[LAST_ERROR])

    fun timeDetails(values: Map<String, *>): String = buildString {
        fun stamp(key: String) = time(values[key] as? Long ?: 0L)
        append("${attemptLabel(values)} · ${stamp(ATTEMPT)}")
        append("\nПолный обмен без очереди и конфликтов · ${stamp(LAST)}")
        append("\nПоследняя ошибка · ${stamp(ERROR_AT)}")
        if (values[ERROR_AT] != null) append(" · ${safeFailure(values[LAST_ERROR])}")
    }

    private fun safeFailure(raw: Any?): String = when (val text = raw as? String) {
        "Нет сети", "Сетевая ошибка или сервер недоступен", "Превышено время ожидания",
        "Проверьте настройки или формат данных облака", "Ошибка синхронизации", HISTORY_INCOMPLETE_MESSAGE -> text
        else -> Regex("\\(HTTP ([1-5][0-9]{2})\\)$").find(text.orEmpty())?.value ?: "Ошибка синхронизации"
    }

    fun enabled(context: Context) = prefs(context).getBoolean(AUTO, true)
    fun time(value: Long) = if (value == 0L) "ещё не было"
        else SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date(value))

    suspend fun <T> exclusive(block: suspend () -> T): T = gate.exclusive(block)

    @Synchronized fun failed(context: Context, error: Exception, stage: DeliveryStage = DeliveryStage.CONNECTION,
        now: Long = System.currentTimeMillis()) {
        val prefs = prefs(context)
        val offline = error is IOException && runCatching {
            context.getSystemService(ConnectivityManager::class.java).activeNetwork == null
        }.getOrDefault(false)
        val message = if (offline && error !is java.net.SocketTimeoutException && !error.message.orEmpty().contains("HTTP "))
            "Нет сети" else syncErrorMessage(error)
        val entry = time(now) + " · " + message
        val history = (listOf(entry) + prefs.getString(ERRORS, "").orEmpty()
            .lines().filter { it.isNotBlank() }).take(5)
        val failures = (prefs.getInt(FAILURE_COUNT, 0) + 1).coerceIn(1, 5)
        val backoff = if (retryable(error)) now + (60_000L shl (failures - 1)).coerceAtMost(900_000L) else 0L
        prefs.edit().putString(ERRORS, history.joinToString("\n")).putLong(ERROR_AT, now)
            .putLong(ATTEMPT, now).putString(ERROR_STAGE, stage.name).putString(LAST_ERROR, message).putString(ERROR_CODE, if (error is IncompleteCloudHistory) HISTORY_INCOMPLETE_CODE else null).putInt(FAILURE_COUNT, failures).putLong(RETRY_AT, backoff)
            .putString(STATUS, "Ошибка синхронизации · $message").putString(LAST_RESULT, "error").apply()
        ReminderDiagnostics.record(context, if (error is IncompleteCloudHistory) "SYNC_FAILURE $HISTORY_INCOMPLETE_CODE $message" else "SYNC_FAILURE $message")
    }

    suspend fun exchange(context: Context, source: String, database: ReminderDatabase? = null, block: suspend () -> SyncPassResult): SyncPassResult =
        exclusive {
            if (source != "first" && source != "manual" && !enabled(context))
                return@exclusive SyncPassResult(0, 0, false)
            track(context, source, database, block = block)
        }

    suspend fun automatic(
        context: Context,
        database: ReminderDatabase,
        configSource: SyncConfigSource,
        jobId: Int?,
        opportunity: Boolean = false,
        reason: ExchangeReason? = null,
        block: suspend (SyncConfig, () -> Unit) -> SyncPassResult
    ): SyncPassResult {
        fun phase(name: String) {
            val event = when {
                jobId == null -> "SYNC_FOREGROUND_$name"
                else -> "SYNC_JOB_$name id=$jobId"
            }
            ReminderDiagnostics.record(context, event)
            val source = jobId?.let { DeliverySource.reminderJob(it) } ?: DeliverySource.FOREGROUND
            when (name) {
                "JOINED" -> DeliveryJournal.record(context, source, DeliveryStep.JOINED)
                "WINDOW_FRESH" -> DeliveryJournal.record(context, source, DeliveryStep.FRESH)
            }
        }
        val dao = database.syncDao()
        return gate.automatic(
            target = {
                val health = prefs(context)
                val now = System.currentTimeMillis()
                val age = now - health.getLong(LAST, 0L)
                val normal = health.getString(LAST_RESULT, "") == DeliveryStep.OK.name
                val previous = health.getString(LAST_SOURCE, "")
                val manual = previous == "manual"
                val redundant = normal && previous != "first" && age in 0 until 10_000L &&
                    (manual || jobId == ReminderSyncJob.PENDING || jobId == null) &&
                    reason != ExchangeReason.NETWORK
                val retryDelay = health.getLong(RETRY_AT, 0L) - now
                if (!enabled(context)) null
                // JobScheduler owns network-constrained retries. Throttle the
                // parallel foreground poll only; a net change can still wake a job.
                else if (jobId == null && retryDelay in 1L..900_000L) null
                else if ((redundant || opportunity && ReminderSyncJob.recentlySynced(context)) &&
                    dao.pending(1).isEmpty()) {
                    // A normal exchange won the race while this extra job was queued.
                    // Never suppress a new outbox row, manual command or an ordinary retry.
                    phase("WINDOW_FRESH")
                    null
                } else dao.connection()?.let {
                    val config = configSource.load()
                    if (config == null) {
                        track(context, jobId?.let { "job-$it" } ?: "foreground", database,
                            reason ?: ExchangeReason.BACKGROUND) { throw IOException("Cloud configuration unavailable") }
                    }
                    val checked = requireNotNull(config)
                    Target(database, it.spaceId, checked)
                }
            },
            pending = { dao.pending(1).isNotEmpty() },
            onWait = { phase("WAIT") },
            onJoined = { phase("JOINED") }
        ) { target, beforeInventory ->
            phase("REAL")
            track(context, jobId?.let { "job-$it" } ?: "foreground", database,
                reason ?: if (opportunity) ExchangeReason.WINDOW else ExchangeReason.BACKGROUND) {
                block(target.config, beforeInventory)
            }
        }
    }

    internal suspend fun track(
        context: Context, source: String, database: ReminderDatabase?, reason: ExchangeReason =
            if (source == "first") ExchangeReason.FIRST else ExchangeReason.MANUAL,
        block: suspend () -> SyncPassResult
    ): SyncPassResult {
        val prefs = prefs(context)
        val origin = when (source) {
            "foreground" -> DeliverySource.FOREGROUND
            "manual", "first" -> DeliverySource.MANUAL
            else -> DeliverySource.reminderJob(source.removePrefix("job-").toIntOrNull() ?: -1)
        }
        val progress = ExchangeProgress(context, origin)
        DeliveryJournal.record(context, origin, DeliveryStep.EXCHANGE, stage = progress.stage, trace = progress.trace)
        running = true
        try {
            prefs.edit().putLong(ATTEMPT, progress.started).putString(STATUS, "Обмен…").putString(LAST_RESULT, "running").apply()
            ReminderDiagnostics.record(context, "SYNC_START source=$source")
            // A warm inventory can decode thousands of envelopes without a
            // network suspension. Never run that CPU work on the UI dispatcher.
            val result = withContext(Dispatchers.Default + progress + progress.observer +
                DeliveryTrace.context(progress.trace)) { block() }
            currentCoroutineContext().ensureActive()
            progress.applied = maxOf(progress.applied, result.applied)
            progress.sent = maxOf(progress.sent, result.uploaded)
            progress.conflicts = result.conflicts
            val summary = progress.finish(reason, database)
            currentCoroutineContext().ensureActive()
            val completedAt = System.currentTimeMillis()
            // An unavailable count cannot confirm a full pass. It is not
            // evidence for retrying a restricted grant or an empty outbox.
            val needsSend = (summary.pending ?: 0) > 0
            val partial = result.morePending || needsSend || (database != null && summary.pending == null)
            val outcome = when {
                result.conflicts > 0 -> DeliveryStep.CONFLICT
                partial -> DeliveryStep.PARTIAL
                else -> DeliveryStep.OK
            }
            val status = when (outcome) {
                DeliveryStep.CONFLICT -> "Обнаружены конфликты · ${result.conflicts}"
                DeliveryStep.PARTIAL -> "Обмен завершён частично"
                else -> "Обмен с облаком завершён"
            }
            val update = prefs.edit().putString(STATUS, status).putLong(CLOUD, completedAt).putLong(ATTEMPT, completedAt)
                .putString(CLOUD_KIND, if (outcome == DeliveryStep.OK) "full" else "partial")
                .putString(LAST_RESULT, outcome.name).remove(RETRY_AT).remove(FAILURE_COUNT)
            if (outcome == DeliveryStep.OK) {
                update.putString(LAST_SOURCE, source)
                update.putLong(LAST, completedAt)
                if (source.startsWith("job-")) update.putLong(BACKGROUND_OK, completedAt)
            }
            update.apply()
            DeliveryJournal.record(context, origin, outcome, count = result.applied, stage = progress.stage,
                trace = progress.trace, exchange = summary, now = completedAt)
            ReminderDiagnostics.record(context, "SYNC_${outcome.name} source=$source applied=${result.applied} uploaded=${result.uploaded} pending=${result.morePending}")
            // A row may commit after the engine checked the queue. Keep
            // the wake for regular exchanges without expanding a user grant.
            return if (needsSend && result.complete && reason != ExchangeReason.CHOICE)
                result.copy(morePending = true) else result
        } catch (cancelled: CancellationException) {
            val summary = withContext(NonCancellable) { progress.finish(reason, database) }
            val completedAt = System.currentTimeMillis()
            DeliveryJournal.record(context, origin, DeliveryStep.CANCEL, stage = progress.stage, trace = progress.trace,
                exchange = summary, now = completedAt)
            prefs.edit().putLong(ATTEMPT, completedAt).putString(STATUS, "Обмен прерван").putString(LAST_RESULT, "cancel").apply()
            ReminderDiagnostics.record(context, "SYNC_CANCEL source=$source")
            throw cancelled
        } catch (error: Exception) {
            val summary = progress.finish(reason, database, error)
            val completedAt = System.currentTimeMillis()
            DeliveryJournal.record(context, origin, DeliveryStep.failure(error), stage = progress.stage, trace = progress.trace,
                exchange = summary, now = completedAt)
            failed(context, error, progress.stage, completedAt)
            throw error
        } finally { running = false }
    }

    fun retryable(error: Exception): Boolean {
        if (error !is IOException) return false
        val code = Regex("HTTP (\\d{3})").find(error.message.orEmpty())?.groupValues?.get(1)?.toInt()
        return code == null || code == 408 || code == 429 || code in 500..599
    }
}

package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.notifications.DeliveryStage
import dev.mishakov.pockethub.notifications.DeliveryTrace
import kotlinx.coroutines.withContext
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
    const val LAST = "last"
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

    fun enabled(context: Context) = prefs(context).getBoolean(AUTO, true)
    fun time(value: Long) = if (value == 0L) "ещё не было"
        else SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date(value))

    suspend fun <T> exclusive(block: suspend () -> T): T = gate.exclusive(block)

    @Synchronized fun failed(context: Context, error: Exception) {
        val prefs = prefs(context)
        val offline = error is IOException && runCatching {
            context.getSystemService(ConnectivityManager::class.java).activeNetwork == null
        }.getOrDefault(false)
        val message = if (offline) "Нет сети" else syncErrorMessage(error)
        val entry = time(System.currentTimeMillis()) + " · " + message
        val history = (listOf(entry) + prefs.getString(ERRORS, "").orEmpty()
            .lines().filter { it.isNotBlank() }).take(5)
        prefs.edit().putString(ERRORS, history.joinToString("\n")).putString(STATUS, message).apply()
        ReminderDiagnostics.record(context, "SYNC_FAILURE $message")
    }

    suspend fun exchange(context: Context, source: String, block: suspend () -> SyncPassResult): SyncPassResult =
        exclusive {
            if (source != "first" && source != "manual" && !enabled(context))
                return@exclusive SyncPassResult(0, 0, false)
            track(context, source, block)
        }

    suspend fun automatic(
        context: Context,
        database: ReminderDatabase,
        configSource: SyncConfigSource,
        jobId: Int?,
        opportunity: Boolean = false,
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
                if (!enabled(context)) null
                else if (opportunity && ReminderSyncJob.recentlySynced(context) && dao.pending(1).isEmpty()) {
                    // A normal exchange won the race while this extra job was queued.
                    // Never suppress a new outbox row, manual command or an ordinary retry.
                    phase("WINDOW_FRESH")
                    null
                } else dao.connection()?.let {
                    val config = configSource.load() ?: throw IOException("Cloud configuration unavailable")
                    Target(database, it.spaceId, config)
                }
            },
            pending = { dao.pending(1).isNotEmpty() },
            onWait = { phase("WAIT") },
            onJoined = { phase("JOINED") }
        ) { target, beforeInventory ->
            phase("REAL")
            track(context, jobId?.let { "job-$it" } ?: "foreground") {
                block(target.config, beforeInventory)
            }
        }
    }

    private suspend fun track(context: Context, source: String, block: suspend () -> SyncPassResult): SyncPassResult {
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
            prefs.edit().putString(STATUS, "Обмен…").apply()
            ReminderDiagnostics.record(context, "SYNC_START source=$source")
            val result = withContext(progress + DeliveryTrace.context(progress.trace)) { block() }
            currentCoroutineContext().ensureActive()
            val status = if (result.conflicts > 0) "Конфликт действий: ${result.conflicts}. Местные изменения сохранены."
                else if (result.morePending) "Остались неотправленные изменения" else "Успешно"
            val update = prefs.edit().putString(STATUS, status)
            if (result.complete) {
                val completedAt = System.currentTimeMillis()
                update.putLong(LAST, completedAt)
                if (source.startsWith("job-")) update.putLong(BACKGROUND_OK, completedAt)
            }
            update.apply()
            val outcome = when {
                result.conflicts > 0 -> DeliveryStep.CONFLICT
                result.morePending -> DeliveryStep.PARTIAL
                else -> DeliveryStep.OK
            }
            DeliveryJournal.record(context, origin, outcome, count = result.applied, trace = progress.trace)
            ReminderDiagnostics.record(context, "SYNC_${outcome.name} source=$source applied=${result.applied} uploaded=${result.uploaded} pending=${result.morePending}")
            return result
        } catch (cancelled: CancellationException) {
            DeliveryJournal.record(context, origin, DeliveryStep.CANCEL, stage = progress.stage, trace = progress.trace)
            prefs.edit().putString(STATUS, "Обмен прерван").apply()
            ReminderDiagnostics.record(context, "SYNC_CANCEL source=$source")
            throw cancelled
        } catch (error: Exception) {
            DeliveryJournal.record(context, origin, DeliveryStep.failure(error), stage = progress.stage, trace = progress.trace)
            failed(context, error)
            throw error
        } finally { running = false }
    }

    fun retryable(error: Exception): Boolean {
        if (error !is IOException) return false
        val code = Regex("HTTP (\\d{3})").find(error.message.orEmpty())?.groupValues?.get(1)?.toInt()
        return code == null || code == 408 || code == 429 || code in 500..599
    }
}

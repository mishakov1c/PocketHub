package dev.mishakov.pockethub.sync

import android.content.Context
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import android.net.ConnectivityManager
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Local-only telemetry. No provider text, identifiers, URLs or reminder content. */
internal object SyncHealth {
    const val AUTO = "auto"
    const val LAST = "last"
    const val ERRORS = "errors"
    const val STATUS = "status"
    const val BACKGROUND = "background"
    const val BACKGROUND_OK = "background_ok"
    private val lock = Mutex()
    @Volatile var running = false
        private set

    fun prefs(context: Context) = context.applicationContext.getSharedPreferences(
        "sync_health", Context.MODE_PRIVATE
    )

    fun enabled(context: Context) = prefs(context).getBoolean(AUTO, true)
    fun time(value: Long) = if (value == 0L) "ещё не было"
        else SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date(value))

    suspend fun <T> exclusive(block: suspend () -> T): T = lock.withLock { block() }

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
        lock.withLock {
            if (source != "first" && source != "manual" && !enabled(context))
                return@withLock SyncPassResult(0, 0, false)
            val prefs = prefs(context)
            running = true
            try {
                prefs.edit().putString(STATUS, "Обмен…").apply()
                ReminderDiagnostics.record(context, "SYNC_START source=$source")
                val result = block()
                val status = if (result.conflicts > 0) "Конфликт действий: ${result.conflicts}. Местные изменения сохранены."
                    else if (result.morePending) "Остались неотправленные изменения" else "Успешно"
                val update = prefs.edit().putString(STATUS, status)
                if (!result.morePending && result.conflicts == 0) {
                    val completedAt = System.currentTimeMillis()
                    update.putLong(LAST, completedAt)
                    if (source.startsWith("job-")) update.putLong(BACKGROUND_OK, completedAt)
                }
                update.apply()
                ReminderDiagnostics.record(context, "SYNC_OK source=$source applied=${result.applied} uploaded=${result.uploaded} pending=${result.morePending}")
                result
            } catch (cancelled: CancellationException) {
                prefs.edit().putString(STATUS, "Обмен прерван").apply()
                ReminderDiagnostics.record(context, "SYNC_CANCEL source=$source")
                throw cancelled
            } catch (error: Exception) {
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

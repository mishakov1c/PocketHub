package dev.mishakov.pockethub.notifications

import android.app.ActivityManager
import android.app.AlarmManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.time.ZonedDateTime

/**
 * A bounded, app-private journal. Write the receiver entry synchronously, before
 * launching IO work, so a delayed coroutine is distinguishable from no broadcast.
 * No reminder titles are recorded. Diagnostics must never break alarm processing.
 */
object ReminderDiagnostics {
    private const val FILE_NAME = "reminder-diagnostics.log"
    private const val MAX_BYTES = 128 * 1024
    private const val KEEP_BYTES = 64 * 1024
    private var lastWriteFailure: String? = null

    data class Snapshot(val fullText: String, val recentText: String, val summary: String)

    @Synchronized
    fun record(context: Context, event: String, error: Throwable? = null) {
        try {
            val failure = error?.let {
                " error=${it.javaClass.simpleName}: ${it.message.orEmpty().take(400)}"
            }.orEmpty()
            val detail = (event + failure).replace('\n', ' ').replace('\r', ' ').take(1200)
            val line = "${ZonedDateTime.now()} elapsed=${SystemClock.elapsedRealtime()} " +
                "pid=${Process.myPid()} thread=${Thread.currentThread().name} $detail\n"
            val bytes = line.toByteArray(Charsets.UTF_8)
            val file = journal(context)
            if (file.exists() && file.length() + bytes.size > MAX_BYTES) {
                val old = file.readBytes()
                var start = (old.size - KEEP_BYTES).coerceAtLeast(0)
                while (start < old.size && old[start] != '\n'.code.toByte()) start++
                file.writeBytes(old.copyOfRange((start + 1).coerceAtMost(old.size), old.size))
            }
            file.appendBytes(bytes)
            lastWriteFailure = null
        } catch (failure: Exception) {
            lastWriteFailure = "${failure.javaClass.simpleName}: ${failure.message}"
            Log.w("PocketHubDiagnostic", "Unable to persist diagnostic event", failure)
        }
    }

    fun recordState(context: Context, event: String) {
        try {
            val power = context.getSystemService(PowerManager::class.java)
            val alarms = context.getSystemService(AlarmManager::class.java)
            val restricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
            } else false
            record(
                context,
                "$event exact=${Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()} " +
                    "notify=${ReminderNotifications.isAllowed(context)} " +
                    "interactive=${power.isInteractive} idle=${power.isDeviceIdleMode} " +
                    "powerSave=${power.isPowerSaveMode} backgroundRestricted=$restricted " +
                    "batteryExempt=${power.isIgnoringBatteryOptimizations(context.packageName)}"
            )
        } catch (failure: Exception) {
            record(context, "$event STATE_READ_FAILED", failure)
        }
    }

    fun read(context: Context): String = snapshot(context).fullText

    @Synchronized
    fun snapshot(context: Context): Snapshot {
        return try {
            val file = journal(context)
            val previous = if (file.exists()) file.readText(Charsets.UTF_8) else ""
            val previousLast = previous.lineSequence().lastOrNull {
                it.isNotBlank() && !it.contains(" DIAGNOSTICS_PROBE token=")
            }.orEmpty()
            val probe = "DIAGNOSTICS_PROBE token=${SystemClock.elapsedRealtime()}"
            record(context, probe)
            val body = if (file.exists()) file.readText(Charsets.UTF_8) else ""
            val events = body.lines().filter { it.isNotBlank() }
            val probeStored = events.lastOrNull()?.contains(probe) == true
            val summary = "Строк в файле: ${events.size}; байт: ${file.length()}.\n" +
                "Проверка записи: ${if (probeStored) "успешно" else "ОШИБКА"}.\n" +
                "Последнее событие до проверки: ${previousLast.take(300).ifBlank { "нет" }}\n" +
                "Ошибка записи: ${lastWriteFailure?.take(300) ?: "нет"}"
            val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
            val header = "PocketHub $version\n" +
                "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT}\n" +
                "Снимок журнала: ${ZonedDateTime.now()}\n" +
                "$summary\n" +
                "Время включает часовой пояс; elapsed — миллисекунды после загрузки телефона.\n" +
                "ALARM_SET = вызов Android принят, не подтверждение доставки.\n" +
                "RECEIVER_ENTER = получен broadcast; NOTIFY_RETURNED = вызов отправки завершён.\n\n"
            val end = "\n=== КОНЕЦ ЖУРНАЛА; строк=${events.size} ===\n"
            // Keep the copied tail short enough for messengers that truncate long
            // text. Always retain the newest complete entries, not the oldest.
            val recent = mutableListOf<String>()
            var characters = 0
            for (entry in events.asReversed()) {
                if (entry.contains(" DIAGNOSTICS_PROBE token=")) continue
                if (characters + entry.length + 1 > 4000) break
                recent.add(entry)
                characters += entry.length + 1
            }
            Snapshot(
                fullText = header + body + end,
                recentText = header + "ПОСЛЕДНИЕ СОБЫТИЯ (${recent.size} из ${events.size}):\n" +
                    recent.asReversed().joinToString("\n") + end,
                summary = summary
            )
        } catch (failure: Exception) {
            val error = "Не удалось прочитать журнал: ${failure.javaClass.simpleName}: ${failure.message}"
            Snapshot(error, error, error)
        }
    }

    fun export(context: Context, snapshot: Snapshot): Uri {
        return FileProvider.getUriForFile(
            context, "${context.packageName}.diagnostics", exportFile(context, snapshot)
        )
    }

    private fun exports(context: Context) = File(context.cacheDir, "diagnostics").listFiles().orEmpty()
        .filter { it.isFile && it.name.startsWith("pockethub-diagnostics-") && it.extension == "txt" }

    @Synchronized
    internal fun expireExports(context: Context) {
        val cutoff = System.currentTimeMillis() - DeliveryJournal.RETENTION_MS
        exports(context).filter { it.lastModified() < cutoff }.forEach { it.delete() }
    }

    @Synchronized
    internal fun exportFile(context: Context, snapshot: Snapshot): File {
        expireExports(context)
        val directory = File(context.cacheDir, "diagnostics")
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create diagnostics export directory" }
        val file = File.createTempFile("pockethub-diagnostics-", ".txt", directory)
        file.writeText(snapshot.fullText, Charsets.UTF_8)
        // Leave the most recent shares available for asynchronous Android receivers.
        exports(context).filter { it != file }.sortedByDescending { it.lastModified() }.drop(3).forEach { it.delete() }
        return file
    }

    @Synchronized
    fun clear(context: Context) {
        exports(context).forEach { check(it.delete() || !it.exists()) }
        journal(context).writeText("", Charsets.UTF_8)
        lastWriteFailure = null
        record(context, "JOURNAL_CLEARED")
    }

    private fun journal(context: Context) = File(context.applicationContext.filesDir, FILE_NAME)
}

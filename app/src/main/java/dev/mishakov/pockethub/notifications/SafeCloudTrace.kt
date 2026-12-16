package dev.mishakov.pockethub.notifications

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.FileProvider
import java.io.File
import java.time.Instant

internal object SafeCloudTrace {
    enum class Stage {
        START, SYNC_START, SYNC_OK, SYNC_CANCEL, SYNC_FAILURE, SYNC_COMMIT, FETCH_START, FETCH_COUNT,
        SYNC_JOB_SCHEDULED, SYNC_JOB_START, SYNC_JOB_STOP, SYNC_JOB_UNBOUND, SYNC_JOB_CONFIG_UNAVAILABLE,
        SYNC_JOB_REJECTED, SYNC_JOB_WAIT, SYNC_JOB_JOINED, SYNC_JOB_REAL,
        SYNC_FOREGROUND_WAIT, SYNC_FOREGROUND_JOINED, SYNC_FOREGROUND_REAL, SYNC_WINDOW_REQUEST,
        RECONCILE_REQUEST, RECONCILE_IO_START, RECONCILE_LOCKED, RECONCILE_END, RECONCILE_CANCELLED, RECONCILE_ERROR,
        ALARM_SET_REQUEST, ALARM_SET, ALARM_EXACT_REVOKED, RECEIVER_ENTER, NOTIFY_REQUEST, NOTIFY_RETURNED, NOTIFY_BLOCKED, NOTIFY_ALREADY_VISIBLE, RECEIVER_IO_START, RECEIVER_ERROR, RECEIVER_FINISHED
    }
    enum class Source { MANUAL, FOREGROUND, JOB }
    private const val NAME = "reminder-safe-cloud-trace"
    private const val MAX = 64 * 1024
    private val stages = Stage.entries.associateBy { it.name }
    private val integers = Regex("""(?:^| )(applied|uploaded|id|reason|count)=(\d{1,6})(?= |$)""")
    private fun prefs(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    private fun file(c: Context) = File(c.noBackupFilesDir, "$NAME.txt")
    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)

    @Synchronized fun setEnabled(c: Context, collect: Boolean) {
        if (collect && !enabled(c) && file(c).exists() && !file(c).delete()) return
        prefs(c).edit().putBoolean("enabled", collect).apply()
        if (collect) write(c, Stage.START)
    }

    fun observe(c: Context, event: String) {
        try {
            if (!enabled(c)) return
            val stage = stages[event.substringBefore(' ')] ?: return
            val numbers = integers.findAll(event).associate { it.groupValues[1] to it.groupValues[2].toInt() }
            val source = when {
                Regex(""" source=manual(?: |$)""").containsMatchIn(event) -> Source.MANUAL
                Regex(""" source=foreground(?: |$)""").containsMatchIn(event) -> Source.FOREGROUND
                Regex(""" source=job-\d{1,6}(?: |$)""").containsMatchIn(event) -> Source.JOB
                else -> null
            }
            when (stage) {
                Stage.SYNC_OK, Stage.SYNC_COMMIT -> write(c, stage, numbers["applied"], numbers["uploaded"], source = source)
                Stage.FETCH_COUNT -> write(c, stage, numbers["count"])
                Stage.SYNC_START, Stage.SYNC_CANCEL -> write(c, stage, source = source)
                Stage.SYNC_JOB_START, Stage.SYNC_JOB_STOP, Stage.SYNC_JOB_SCHEDULED ->
                    write(c, stage, job = numbers["id"], reason = numbers["reason"])
                else -> write(c, stage)
            }
        } catch (_: Exception) { /* Never interfere with sync or alarms. */ }
    }

    @Synchronized private fun write(c: Context, stage: Stage, count: Int? = null, uploaded: Int? = null,
                                     job: Int? = null, reason: Int? = null, source: Source? = null) {
        try {
            if (!enabled(c)) return
            val power = c.getSystemService(PowerManager::class.java)
            val restricted = Build.VERSION.SDK_INT >= 28 && c.getSystemService(ActivityManager::class.java).isBackgroundRestricted
            val line = buildString {
                append("${Instant.now()} elapsed=${SystemClock.elapsedRealtime()} ${stage.name}")
                append(" screen=${power.isInteractive} idle=${power.isDeviceIdleMode} restricted=$restricted")
                append(" exempt=${power.isIgnoringBatteryOptimizations(c.packageName)} saving=${power.isPowerSaveMode}")
                count?.let { append(" count=$it") }
                uploaded?.let { append(" uploaded=$it") }
                job?.takeIf { it in 8400..8499 }?.let { append(" job=$it") }
                reason?.takeIf { it in 0..99 }?.let { append(" reason=$it") }
                source?.let { append(" source=${it.name}") }
                append('\n')
            }
            val f = file(c)
            if (f.length() + line.length > MAX) {
                if (f.length() > MAX) f.writeText("")
                else f.writeText(f.readText().takeLast(MAX / 2).substringAfter('\n', ""))
            }
            f.appendText(line)
        } catch (_: Exception) { /* Best effort. */ }
    }

    @Synchronized fun export(c: Context): Uri {
        val dir = File(c.cacheDir, "diagnostics")
        check(dir.isDirectory || dir.mkdirs())
        val out = File.createTempFile("pockethub-safe-cloud-", ".txt", dir)
        val f = file(c)
        out.writeText("PocketHub safe cloud trace (UTC), API ${Build.VERSION.SDK_INT}\n" +
            (if (f.isFile && f.length() <= MAX) f.readText() else ""))
        return FileProvider.getUriForFile(c, "${c.packageName}.diagnostics", out)
    }
}

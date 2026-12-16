package dev.mishakov.pockethub.sync

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore

/** Erase only app-private experimental wake data. No distributor/cloud calls. */
internal object RetiredReminderWake {
    internal const val ALIAS = "pockethub-reminder-wake-v1"
    internal const val FILE = "reminder-wake-v1.bin"

    @Synchronized fun remove(context: Context) {
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS) }
        runCatching { AtomicFile(File(context.noBackupFilesDir, FILE)).delete() }
        runCatching { File(context.noBackupFilesDir, "$FILE.bak").delete() }
        runCatching { File(context.noBackupFilesDir, "$FILE.new").delete() }
        // The connector's documented private prefs and database belong only to this app.
        runCatching { context.deleteSharedPreferences("unifiedpush.connector") }
        runCatching { context.deleteDatabase("unifiedpush-connector") }
    }
}

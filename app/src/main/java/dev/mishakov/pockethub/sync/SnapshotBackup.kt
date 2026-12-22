package dev.mishakov.pockethub.sync

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// Keep an original private database including the exact outbox, identity and
// pending choices. A manual JSON export does not contain these technical rows.
// Room's writer transaction excludes all writes, including edits from receivers.
// No checkpoint or recovery is performed on the source.
internal suspend fun protectBeforeMigration(context: Context, database: ReminderDatabase) =
    withContext(Dispatchers.IO) {
        ReminderRepository.mutationLock.withLock {
            database.withTransaction {
                val source = database.openHelper.writableDatabase
                val file = File(requireNotNull(source.path))
                require(file.isFile)
                val target = File(context.noBackupFilesDir, "v2-${UUID.randomUUID().toString().take(12)}.db")
                check(target.createNewFile())
                for (suffix in listOf("", "-wal")) {
                    val input = File(file.path + suffix)
                    if (suffix.isNotEmpty() && !input.exists()) continue
                    val output = File(target.path + suffix)
                    FileOutputStream(output).use { stream ->
                        input.inputStream().use { it.copyTo(stream) }
                        stream.fd.sync()
                    }
                    check(input.length() == output.length())
                }
                SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { copy ->
                    check(copy.isDatabaseIntegrityOk && copy.version == source.version)
                    for (table in listOf("reminders", "reminder_occurrences", "sync_records",
                        "sync_clock", "sync_connection", "sync_outbox")) {
                        val sql = "SELECT COUNT(*) FROM $table"
                        val before = source.query(sql).use { check(it.moveToFirst()); it.getLong(0) }
                        val saved = copy.rawQuery(sql, null).use { check(it.moveToFirst()); it.getLong(0) }
                        check(saved == before)
                    }
                    copy.disableWriteAheadLogging()
                }
                check(SyncHealth.prefs(context).edit()
                    .putString("before_reminders_v2", target.name).commit())
            }
        }
    }

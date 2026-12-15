package dev.mishakov.pockethub.sync

import android.content.Context
import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.notifications.ReminderNotifications
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.WebDavObjectStore
import dev.mishakov.pockethub.sync.transport.YandexDiskObjectStore
import java.io.IOException
import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Product-level orchestration for one confirmed user-owned cloud space.
 * The UI must pass the same preview object to [confirmFirstSync]; no cloud
 * writes or local merges happen before that explicit confirmation.
 */
internal class ReminderCloudSync(
    private val context: Context,
    private val database: ReminderDatabase,
    private val configSource: SyncConfigSource = AndroidSyncConfigSource(context),
    private val storeFactory: (SyncConfig) -> ImmutableObjectStore = ::defaultStore
) {
    private val firstSyncLock = Mutex()
    private var pendingSession: BoundReminderSyncSession? = null

    fun configured(): Boolean = configSource.load() != null

    suspend fun connected(): Boolean = database.syncDao().connection() != null

    suspend fun connectionId(): String? = database.syncDao().connection()?.spaceId

    // Serialize with exchanges, edits and delivery. Never move a previous
    // account's outbox, tombstones or device identity to a new provider.
    suspend fun disconnect(expected: String): Boolean = SyncHealth.exclusive {
        ReminderRepository.mutationLock.withLock {
            withContext(NonCancellable) {
                val cleared = database.withTransaction {
                    val dao = database.syncDao()
                    if (dao.pending(1).isNotEmpty()) return@withTransaction false
                    check(dao.unbind(expected) == 1)
                    dao.forgetRecords()
                    dao.forgetClock()
                    configSource.clear()
                    true
                }
                if (cleared) {
                    ReminderSyncJob.setEnabled(context, false)
                    SyncHealth.prefs(context).edit().clear().apply()
                }
                cleared
            }
        }
    }

    // A verified, private, non-cloud backup before upgrading a connected
    // profile or confirming a new one. Do not copy the WebDAV/OAuth settings.
    private suspend fun protectActions() = withContext(kotlinx.coroutines.Dispatchers.IO) {
        ReminderRepository.mutationLock.withLock {
            val prefs = SyncHealth.prefs(context)
            val folder = context.noBackupFilesDir
            val key = "before_actions_v1"
            val previous = prefs.getString(key, null)
            if (previous != null && java.io.File(folder, previous).isFile) return@withLock
            val bytes = dev.mishakov.pockethub.data.PocketHubBackup(context, database).export()
            val target = java.io.File(folder, "before-actions-${java.util.UUID.randomUUID()}.json")
            try {
                java.io.FileOutputStream(target).use { it.write(bytes); it.fd.sync() }
                check(target.readBytes().contentEquals(bytes))
                target.inputStream().use { dev.mishakov.pockethub.data.PocketHubBackup.read(it) }
                check(prefs.edit().putString(key, target.name).commit())
            } catch (error: Exception) {
                target.delete()
                throw error
            }
        }
    }

    private fun config(): SyncConfig = requireNotNull(configSource.load()) {
        "Cloud synchronization is not configured"
    }

    private fun session(config: SyncConfig, beforeInventory: () -> Unit = {}): BoundReminderSyncSession =
        BoundReminderSyncSession(database, storeFactory(config), beforeInventory, ::afterRemoteCommit)

    /** Validates provider/URL/credentials without persisting them. */
    fun validate(config: SyncConfig) {
        storeFactory(config)
    }

    private suspend fun afterRemoteCommit(batch: SyncAppliedBatch) {
        if (batch.unknownSeries) {
            ReminderNotifications.cancelAll(context)
        } else {
            for (series in batch.affectedSeries) ReminderNotifications.cancelSeries(context, series)
        }
        dev.mishakov.pockethub.notifications.ReminderDiagnostics.record(context, "SYNC_COMMIT applied=${batch.count}")
        ReminderScheduler(
            context, database.reminderDao(), database.occurrenceDao(), Clock.systemUTC()
        ).reconcile("cloud-sync")
    }

    suspend fun prepareFirstSync(): BoundReminderSyncSession.Preview =
        prepareFirstSync(config())

    suspend fun prepareFirstSync(config: SyncConfig): BoundReminderSyncSession.Preview = firstSyncLock.withLock {
        require(database.syncDao().connection() == null) { "Database already connected" }
        val active = session(config)
        val preview = active.prepareFirstSync()
        pendingSession = active
        preview
    }

    suspend fun confirmFirstSync(preview: BoundReminderSyncSession.Preview) =
        firstSyncLock.withLock {
            val active = requireNotNull(pendingSession) { "Prepare the first sync first" }
            try {
                SyncHealth.exchange(context, "first") {
                    protectActions()
                    active.confirmFirstSync(preview)
                }
            } finally {
                pendingSession = null
            }
        }

    suspend fun synchronize(retries: Int = 3): SyncPassResult = synchronize(config(), retries)

    suspend fun synchronize(config: SyncConfig, retries: Int = 3): SyncPassResult =
        SyncHealth.exchange(context, "manual") { exchange(config, retries) }

    suspend fun synchronizeAutomatically(jobId: Int? = null, opportunity: Boolean = false): SyncPassResult =
        SyncHealth.automatic(context, database, configSource, jobId, opportunity) { current, beforeInventory ->
            exchange(current, if (jobId == null) 3 else 1, beforeInventory)
        }

    /**
     * Resolves one occurrence conflict. Requires a reachable cloud: the cloud
     * revision is verified immediately before the decision is committed.
     */
    suspend fun resolveConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SyncConflictExpectation
    ): ConflictResolutionResult = SyncHealth.exclusive {
        require(database.syncDao().connection() != null) { "Confirm first sync before exchange" }
        val active = session(config())
        protectActions()
        active.resolveConflict(recordId, keepLocal, expected)
    }

    suspend fun resolveSeriesConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SeriesConflictSnapshot
    ): ConflictResolutionResult = SyncHealth.exclusive {
        require(database.syncDao().connection() != null) { "Confirm first sync before exchange" }
        val active = session(config())
        protectActions()
        active.resolveSeriesConflict(recordId, keepLocal, expected)
    }

    private suspend fun exchange(config: SyncConfig, retries: Int, beforeInventory: () -> Unit = {}): SyncPassResult {
        require(database.syncDao().connection() != null) { "Confirm first sync before exchange" }
        val active = session(config, beforeInventory)
        protectActions()
        var attempt = 0
        while (true) {
            attempt++
            try {
                return active.synchronize()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                if (attempt >= retries || !SyncHealth.retryable(error)) throw error
                // Visible only through the caller's status; never log credentials.
                delay(2_000L * attempt)
            }
        }
    }

    /** Startup/resume best effort: offline use must remain completely local. */
    suspend fun synchronizeQuietly() {
        if (!SyncHealth.enabled(context)) return
        try {
            if (!configured() || database.syncDao().connection() == null) return
            ReminderSyncJob.schedulePeriodic(context)
            if (synchronizeAutomatically().morePending) ReminderSyncJob.schedulePending(context)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Offline or unavailable: next scheduled pass retries. */ }
    }
}

private fun defaultStore(config: SyncConfig): ImmutableObjectStore =
    when (config.provider) {
        SyncProvider.WEBDAV, SyncProvider.MAIL, SyncProvider.NEXTCLOUD -> WebDavObjectStore(
            config.provider.folderUrl(config.folder), config.username, config.password
        )
        SyncProvider.YANDEX -> YandexDiskObjectStore(config.folder, config.password)
    }

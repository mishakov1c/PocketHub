package dev.mishakov.pockethub.sync

import android.content.Context
import androidx.room.withTransaction
import dev.mishakov.pockethub.data.ReminderRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.ReminderNotifications
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.MailReminderObjectStore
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
    private val scheduleDelivery: (Context) -> Boolean = ReminderSyncJob::scheduleConflictDelivery,
    private val optionalAudit: OccurrenceAuditCoordinatorV1? = null,
    private val storeFactory: ((SyncConfig) -> ImmutableObjectStore)? = null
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
                    if (optionalAudit != null && dao.connection()?.spaceId == expected)
                        optionalAudit.cancel(expected)
                    check(dao.unbind(expected) == 1)
                    dao.forgetRecords()
                    dao.forgetClock()
                    configSource.clear()
                    true
                }
                if (cleared) {
                    ReminderSyncJob.setEnabled(context, false)
                    ReminderSyncJob.cancelConflictDelivery(context)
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

    private fun session(
        config: SyncConfig,
        beforeInventory: () -> Unit = {},
        validateCredentials: () -> Unit = {},
        preview: Boolean = false
    ): BoundReminderSyncSession {
        val objects = storeFactory?.invoke(config) ?: run {
            val mail = isMailReminderConfig(config)
            val saved = if (mail) configSource.load() else null
            val revision = if (mail) configSource.credentialRevision(create = !preview && saved == config) else null
            defaultReminderObjectStore(config, credentialRevision = revision.takeIf { !preview && saved == config }) {
                if (mail) {
                    validateCredentials()
                    check(configSource.credentialRevision() == revision && configSource.load() == saved) {
                        "Reminder cloud settings changed"
                    }
                }
            }
        }
        return BoundReminderSyncSession(database, objects, beforeInventory, validateCredentials,
            ::afterRemoteCommit, optionalAudit)
    }

    /** Validates provider/URL/credentials without persisting them. */
    fun validate(config: SyncConfig) {
        if (storeFactory != null) storeFactory.invoke(config) else defaultReminderObjectStore(config)
    }

    private suspend fun afterRemoteCommit(batch: SyncAppliedBatch) {
        if (batch.unknownSeries) {
            ReminderNotifications.cancelAll(context)
        } else {
            for (series in batch.affectedSeries) ReminderNotifications.cancelSeries(context, series)
        }
        ReminderDiagnostics.record(context, "SYNC_COMMIT applied=${batch.count}")
        ReminderScheduler(
            context, database.reminderDao(), database.occurrenceDao(), Clock.systemUTC()
        ).reconcile("cloud-sync")
    }

    suspend fun prepareFirstSync(): BoundReminderSyncSession.Preview =
        prepareFirstSync(config())

    suspend fun prepareFirstSync(config: SyncConfig): BoundReminderSyncSession.Preview = firstSyncLock.withLock {
        require(database.syncDao().connection() == null) { "Database already connected" }
        val active = session(config, preview = true)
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

    suspend fun synchronize(config: SyncConfig, retries: Int = 3, rememberBinding: Boolean = false): SyncPassResult =
        SyncHealth.exchange(context, "manual") {
            val result = exchange(config, retries)
            if (rememberBinding) configSource.save(config)
            result
        }

    suspend fun synchronizeAutomatically(jobId: Int? = null, opportunity: Boolean = false): SyncPassResult =
        SyncHealth.automatic(context, database, configSource, jobId, opportunity) { current, beforeInventory ->
            exchange(current, if (jobId == null) 3 else 1, beforeInventory)
        }

    /** Verify the cloud revision now; commit and reconcile locally before returning. */
    suspend fun resolveConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SyncConflictExpectation,
        phase: (ConflictProgress) -> Unit = {}
    ): ConflictResolutionResult = resolve(phase) { active, delivery, progress, handoff ->
        active.resolveConflict(recordId, keepLocal, expected, delivery, progress, handoff)
    }

    suspend fun resolveSeriesConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SeriesConflictSnapshot,
        phase: (ConflictProgress) -> Unit = {}
    ): ConflictResolutionResult = resolve(phase) { active, delivery, progress, handoff ->
        active.resolveSeriesConflict(recordId, keepLocal, expected, delivery, progress, handoff)
    }

    private suspend fun resolve(
        phase: (ConflictProgress) -> Unit,
        block: suspend (BoundReminderSyncSession, ConflictDeliveryScope, (ConflictProgress) -> Unit,
            (List<String>) -> Boolean) -> ConflictResolutionResult
    ): ConflictResolutionResult {
        phase(ConflictProgress.WAITING)
        ReminderDiagnostics.record(context, "CONFLICT_WAIT")
        return SyncHealth.exclusive {
            val id = requireNotNull(connectionId()) { "Confirm first sync before exchange" }
            val revision = requireNotNull(configSource.credentialRevision(create = true)) { "Cloud binding unavailable" }
            val delivery = ConflictDeliveryScope(id, revision)
            val active = session(config(), validateCredentials = { verifyCredentials(delivery) })
            phase(ConflictProgress.CHECKING)
            protectActions()
            block(active, delivery, { step ->
                verifyCredentials(delivery)
                phase(step)
                ReminderDiagnostics.record(context, "CONFLICT_${step.name}")
            }) {
                ReminderDiagnostics.record(context, "CONFLICT_LOCAL_COMMITTED")
                scheduleDelivery(context)
            }
        }
    }

    private fun verifyCredentials(delivery: ConflictDeliveryScope) {
        require(configSource.credentialRevision() == delivery.credentialRevision) { "Cloud binding changed" }
    }

    private suspend fun currentDeliveryScope(): ConflictDeliveryScope? {
        val id = connectionId() ?: return null
        val revision = configSource.credentialRevision() ?: return null
        return ConflictDeliveryScope(id, revision)
    }

    /** Called only on process/boot recovery, not as another recurring poll. */
    suspend fun restoreConflictDelivery(): Unit = SyncHealth.exclusive {
        val scope = currentDeliveryScope() ?: return@exclusive
        val dao = database.syncDao()
        val pending = dao.pending(Int.MAX_VALUE).mapTo(hashSetOf()) { it.deliveryKey() }
        if (dao.conflictDeliveries().any {
                scope.matches(it) && it.deliveryState in setOf(ConflictDeliveryState.QUEUED, ConflictDeliveryState.RETRY) &&
                    it.recordId in pending
            }) scheduleDelivery(context)
        Unit
    }

    /**
     * One explicit choice can authorize only its atomically recorded outbox
     * revisions, even while periodic/automatic sync is paused. Re-read the
     * current journal and apply its existing conflict guards before upload.
     */
    suspend fun deliverConflictChoices(): Boolean = SyncHealth.exclusive {
        val scope = currentDeliveryScope() ?: return@exclusive false
        val dao = database.syncDao()
        suspend fun refreshRemaining(newState: ConflictDeliveryState?): List<SyncRecordEntity> = database.withTransaction {
            val pending = dao.pending(Int.MAX_VALUE).mapTo(hashSetOf()) { it.deliveryKey() }
            dao.conflictDeliveries().filter { row ->
                val active = row.deliveryState in setOf(ConflictDeliveryState.QUEUED, ConflictDeliveryState.RETRY)
                if (!active) return@filter false
                if (!scope.matches(row) || row.recordId !in pending) {
                    dao.setDeliveryState(row, if (row.recordId in pending) ConflictDeliveryState.MANUAL
                        else ConflictDeliveryState.REPLACED)
                    return@filter false
                }
                if (newState != null) dao.setDeliveryState(row, newState)
                true
            }
        }
        val accepted = refreshRemaining(null)
        if (accepted.isEmpty()) return@exclusive false
        try {
            // Temporary Keystore errors leave the grant pending. No provider
            // object store is built from stale captured credentials.
            val config = configSource.load() ?: throw IOException("Cloud configuration unavailable")
            verifyCredentials(scope)
            val active = session(config, validateCredentials = { verifyCredentials(scope) })
            val result = active.deliverConflictChoices(scope, accepted.mapTo(hashSetOf()) { it.deliveryRevision })
            // A newly conflicting item is never retried in a loop; its chosen
            // version remains local and the resolver is available again.
            refreshRemaining(if (result.morePending) null else ConflictDeliveryState.MANUAL)
            result.morePending
        } catch (cancelled: CancellationException) {
            throw cancelled // JobScheduler retries; the outbox was never acknowledged.
        } catch (error: Exception) {
            val retry = configSource.credentialRevision() == scope.credentialRevision && SyncHealth.retryable(error)
            refreshRemaining(if (retry) ConflictDeliveryState.RETRY else ConflictDeliveryState.MANUAL)
            ReminderDiagnostics.record(
                context, if (retry) "CONFLICT_SEND_RETRY" else "CONFLICT_SEND_BLOCKED"
            )
            retry
        }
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

internal fun isMailReminderConfig(config: SyncConfig): Boolean =
    config.provider == SyncProvider.MAIL || (config.provider != SyncProvider.YANDEX &&
        MailReminderObjectStore.isMailEndpoint(config.provider.folderUrl(config.folder)))

internal fun defaultReminderObjectStore(
    config: SyncConfig, credentialRevision: String? = null, requireCurrent: () -> Unit = {}
): ImmutableObjectStore {
    if (config.provider == SyncProvider.YANDEX) return YandexDiskObjectStore(config.folder, config.password)
    val url = config.provider.folderUrl(config.folder)
    return if (isMailReminderConfig(config))
        MailReminderObjectStore(url, config.username, config.password, requireCurrent, credentialRevision = credentialRevision)
    else WebDavObjectStore(url, config.username, config.password)
}

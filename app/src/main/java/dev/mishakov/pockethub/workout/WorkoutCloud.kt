package dev.mishakov.pockethub.workout

import android.content.Context
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.transport.WebDavObjectStore
import dev.mishakov.pockethub.sync.transport.YandexDiskObjectStore
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.SyncSpaceIdentity
import dev.mishakov.pockethub.sync.transport.WorkoutDirectory
import dev.mishakov.pockethub.sync.transport.workoutDirectory
import dev.mishakov.pockethub.sync.transport.exerciseAliasDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class WorkoutEndpoint(
    val binding: WorkoutBinding,
    val title: String,
    val parent: ImmutableObjectStore,
    val directory: WorkoutDirectory,
    val sameAccount: () -> Boolean = { true },
    val aliases: WorkoutDirectory? = null,
    val current: suspend () -> Boolean
)

internal class WorkoutDisconnected : IllegalStateException()

internal data class WorkoutReport(
    val received: Int, val sent: Int, val conflicts: List<WorkoutConflict>
)

internal class WorkoutPreview internal constructor(
    internal val owner: WorkoutCloud,
    internal val plan: WorkoutPlan,
    internal val inventory: Map<String, String>?,
    val provider: String
) {
    val local get() = plan.localCount
    val cloud get() = plan.remoteCount
    val conflicts get() = plan.conflicts.size
}

/** Independent foreground lifecycle. No reminder outbox, job, database write or network log. */
internal class WorkoutCloud(
    private val store: WorkoutStore,
    private val endpoint: suspend () -> WorkoutEndpoint?
) {
    companion object {
        private val serial = Mutex()
    }

    private suspend fun <T> serialized(operation: suspend () -> T): T =
        withContext(Dispatchers.IO) { serial.withLock { operation() } }

    suspend fun status(): WorkoutSyncStatus = withContext(Dispatchers.IO) {
        val root = JSONObject(store.snapshot())
        if (root.optJSONObject(SYNC_STATE)?.has("active") != true) WorkoutSyncStatus(false)
        else root.syncStatus(endpoint()?.binding)
    }

    suspend fun disable() = serialized {
        val original = store.snapshot()
        val root = JSONObject(original)
        root.disableWorkoutSync()
        if (original != root.toString()) store.commit(original, root)
    }

    private suspend fun WorkoutEndpoint.verify() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw WorkoutDisconnected()
        val marker = SyncSpaceIdentity.decode(parent.read(SyncSpaceIdentity.OBJECT_NAME))
        if (marker.id != binding.space || !current() || !sameAccount()) throw WorkoutDisconnected()
    }

    private suspend fun WorkoutEndpoint.inventory(preview: Boolean): List<WorkoutEvent>? {
        verify()
        val names = if (preview) directory.listIfPresent() else directory.listNames()
        if (names == null) {
            verify()
            return null
        }
        require(names.size <= EVENT_LIMIT && names.distinct().size == names.size && names.all(::isWorkoutFile))
        var bytes = 0L
        val events = names.sorted().map { name ->
            if (!current()) throw WorkoutDisconnected()
            val body = directory.read(name)
            bytes += body.encodeToByteArray().size
            require(bytes <= BYTE_LIMIT)
            WorkoutEvent.decode(binding.space, name, body)
        }
        if (directory.listNames().sorted() != names.sorted()) throw IncompleteWorkoutHistory()
        verify()
        return events
    }

    suspend fun reviewExerciseAliases(localOnly: Boolean): WorkoutAliasReview = serialized {
        val target = if (localOnly) null else endpoint()
        val scope = if (target == null) AliasScope.local
            else AliasScope.bound(target.binding)
        val aliasStore = ExerciseAliasStore(store, scope)
        val current = aliasStore.snapshot()
        val editable = target == null || (target.current() && target.sameAccount() &&
            JSONObject(current.journal).syncStatus(target.binding).enabled)
        WorkoutAliasReview(scope, current, aliasStore.graphOf(current), target?.title, editable)
    }

    suspend fun confirmExerciseAlias(review: WorkoutAliasReview, source: String, targetId: String?): Boolean = serialized {
        require(review.editable)
        if (review.scope != AliasScope.local) {
            val target = endpoint() ?: throw WorkoutDisconnected()
            if (review.scope != AliasScope.bound(target.binding) || !target.current() || !target.sameAccount() ||
                !JSONObject(store.snapshot()).syncStatus(target.binding).enabled) throw WorkoutDisconnected()
        }
        val aliasStore = ExerciseAliasStore(store, review.scope)
        aliasStore.recordUserChoice(source, targetId, review.graph.heads(source).map { it.id }, review.profile.journal)
    }

    /** Explicitly requested from the diary, never from reminders, timers or push callbacks. */
    suspend fun synchronizeExerciseAliases(scope: AliasScope): Int = serialized {
        val target = endpoint() ?: throw WorkoutDisconnected()
        if (scope != AliasScope.bound(target.binding)) throw WorkoutDisconnected()
        val sibling = target.aliases ?: throw WorkoutDisconnected()
        val aliasStore = ExerciseAliasStore(store, scope)
        val before = aliasStore.snapshot()
        val exchange = ExerciseAliasTransfer(target.binding.space, sibling) {
            target.verify()
            if (!JSONObject(store.snapshot()).syncStatus(target.binding).enabled) throw WorkoutDisconnected()
        }
        val next = exchange.exchange(before.entries)
        target.verify()
        if (!JSONObject(store.snapshot()).syncStatus(target.binding).enabled) throw WorkoutDisconnected()
        aliasStore.applyRemote(before, next)
        next.size
    }

    /** Preview issues only GET/PROPFIND, including when the child directory does not yet exist. */
    suspend fun preview(): WorkoutPreview = serialized {
        val target = endpoint() ?: throw WorkoutDisconnected()
        val original = store.snapshot()
        val events = target.inventory(preview = true)
        if (events == null && JSONObject(original).optJSONObject(SYNC_STATE)
                ?.getJSONObject("spaces")?.has(target.binding.scope) == true) throw IncompleteWorkoutHistory()
        val plan = WorkoutPlan(original, target.binding, events.orEmpty())
        WorkoutPreview(this, plan, events?.associate { it.id to it.fingerprint() }, target.title)
    }

    suspend fun confirm(preview: WorkoutPreview): WorkoutReport = serialized {
        val target = endpoint() ?: throw WorkoutDisconnected()
        val plan = preview.plan
        if (preview.owner !== this || plan.binding != target.binding || store.snapshot() != plan.before)
            throw WorkoutChanged()
        val events = target.inventory(preview = true)
        if (events?.associate { it.id to it.fingerprint() } != preview.inventory) throw WorkoutChanged()
        if (events == null) {
            target.verify()
            target.directory.createFolder()
            if (target.directory.listNames().isNotEmpty()) throw WorkoutChanged()
        }
        target.applyPlan(plan, protect = true)
    }

    suspend fun synchronize(choice: WorkoutChoice? = null): WorkoutReport = serialized {
        val original = store.snapshot()
        val target = endpoint() ?: throw WorkoutDisconnected()
        if (!JSONObject(original).syncStatus(target.binding).enabled) throw WorkoutDisconnected()
        val events = requireNotNull(target.inventory(preview = false))
        target.applyPlan(WorkoutPlan(original, target.binding, events, choice), protect = false)
    }

    private suspend fun WorkoutEndpoint.applyPlan(plan: WorkoutPlan, protect: Boolean): WorkoutReport {
        verify()
        val staged = plan.root.toString()
        if (staged != plan.before) store.commit(plan.before, plan.root, protect)
        for (event in plan.uploads) {
            verify()
            directory.createIfAbsent(event.name, event.json().toString())
            require(WorkoutEvent.decode(binding.space, event.name, directory.read(event.name)) == event)
        }
        if (plan.uploads.isNotEmpty()) {
            verify()
            plan.acknowledge()
            // If another local save won, retain its state and replay the exact IDs on the next pass.
            store.commit(staged, plan.root)
        }
        return WorkoutReport(plan.received, plan.uploads.size, plan.conflicts)
    }
}

internal object WorkoutCloudTestHooks {
    @Volatile var factory: ((Context) -> WorkoutCloud)? = null
}

// Do not queue a deletion for the old vault after a reconnect or a credential recovery.
// A normal reminder exchange advances the counter and may re-encrypt the same credential.
internal suspend fun workoutGeneration(context: Context): String? = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    val dao = ReminderDatabase.getInstance(app).syncDao()
    if (dao.connection() == null) return@withContext null
    val device = dao.clock()?.deviceId ?: return@withContext null
    val config = AndroidSyncConfigSource(app).load() ?: return@withContext null
    WorkoutConsent.epoch(device, config.password)
}

private fun markerReader(config: SyncConfig): ImmutableObjectStore = when (config.provider) {
    SyncProvider.YANDEX -> YandexDiskObjectStore(config.folder, config.password)
    else -> WebDavObjectStore(config.provider.folderUrl(config.folder), config.username, config.password)
}

internal fun workoutCloud(context: Context): WorkoutCloud {
    val app = context.applicationContext
    WorkoutCloudTestHooks.factory?.let { return it(app) }
    val source = AndroidSyncConfigSource(app)
    return WorkoutCloud(WorkoutStore(app)) resolve@{
        val dao = ReminderDatabase.getInstance(app).syncDao()
        val space = dao.connection()?.spaceId ?: return@resolve null
        val device = dao.clock()?.deviceId ?: return@resolve null
        val config = source.load() ?: return@resolve null
        val generation = WorkoutConsent.epoch(device, config.password)
        val scope = digest(listOf(space, config.provider.id, config.folder, config.username)
            .joinToString("") { it.length.toString() + ":" + it })
        WorkoutEndpoint(WorkoutBinding(space, scope, generation), config.provider.title,
            markerReader(config), workoutDirectory(config), sameAccount = {
                source.load() == config && WorkoutConsent.epoch(device, config.password) == generation
            }, aliases = exerciseAliasDirectory(config)) {
            PocketHubModule.isEnabled(app, PocketHubModule.WORKOUT) &&
                source.savedProvider() == config.provider &&
                dao.connection()?.spaceId == space && device == dao.clock()?.deviceId
        }
    }
}

package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.ImmutableObjectTransport
import dev.mishakov.pockethub.sync.transport.SyncSpaceIdentity
import dev.mishakov.pockethub.sync.transport.SyncSpaceIdentityStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The only intended entry for a future confirmed-account UI. */
internal class BoundReminderSyncSession(
    private val database: ReminderDatabase,
    objects: ImmutableObjectStore,
    private val beforeInventory: () -> Unit = {},
    onCommitted: suspend (SyncAppliedBatch) -> Unit = {}
) {
    private val identityStore = SyncSpaceIdentityStore(objects)
    private val transport = ImmutableObjectTransport(objects)
    private val lock = Mutex()
    private var active: SyncSpaceIdentity? = null

    private val guardedTransport = object : SyncTransport {
        override suspend fun readAll(): List<SyncEnvelope> {
            active?.let { identityStore.requireBound(it) }
            beforeInventory()
            return transport.readAll()
        }

        override suspend fun putImmutable(envelope: SyncEnvelope) {
            val identity = requireNotNull(active) { "Cloud connection not confirmed" }
            identityStore.requireBound(identity)
            transport.putImmutable(envelope)
        }
    }

    private val engine = ReminderSyncEngine(database, guardedTransport, onCommitted = onCommitted)

    internal class Preview internal constructor(
        internal val owner: BoundReminderSyncSession,
        internal val observedSpace: SyncSpaceIdentity?,
        val merge: FirstSyncPreview
    ) {
        internal var confirmedSpaceId: String? = null
            private set
        internal fun confirmed(identity: SyncSpaceIdentity) { confirmedSpaceId = identity.id }
    }

    suspend fun prepareFirstSync(): Preview = lock.withLock {
        require(database.syncDao().connection() == null) { "Database already connected" }
        val before = identityStore.inspect()
        val merge = engine.prepareFirstSync()
        require(identityStore.inspect() == before) { "Cloud space changed; preview again" }
        Preview(this, before, merge)
    }

    suspend fun confirmFirstSync(preview: Preview): SyncPassResult = lock.withLock {
        require(preview.owner === this && preview.merge.conflicts.isEmpty()) { "First sync requires an unambiguous preview" }
        require(database.syncDao().connection() == null) { "Database already connected" }
        val identity = identityStore.confirm(preview.observedSpace)
        preview.confirmed(identity)
        active = identity
        try {
            // The local binding commits with the merge, before any upload.
            // Lost upload receipts can be retried against the same space.
            engine.confirmFirstSync(preview.merge, identity.id)
        } finally {
            active = null
        }
    }

    suspend fun synchronize(): SyncPassResult = lock.withLock {
        val connection = requireNotNull(database.syncDao().connection()) { "Confirm first sync before exchange" }
        val identity = SyncSpaceIdentity(connection.spaceId)
        identityStore.requireBound(identity)
        active = identity
        try {
            engine.synchronize(identity.id)
        } finally {
            active = null
        }
    }

    suspend fun resolveConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SyncConflictExpectation
    ): ConflictResolutionResult = lock.withLock {
        val connection = requireNotNull(database.syncDao().connection()) { "Confirm first sync before exchange" }
        val identity = SyncSpaceIdentity(connection.spaceId)
        identityStore.requireBound(identity)
        active = identity
        try {
            engine.resolveConflict(recordId, keepLocal, expected, identity.id)
        } finally {
            active = null
        }
    }

    suspend fun resolveSeriesConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SeriesConflictSnapshot
    ): ConflictResolutionResult = lock.withLock {
        val connection = requireNotNull(database.syncDao().connection()) { "Confirm first sync before exchange" }
        val identity = SyncSpaceIdentity(connection.spaceId)
        identityStore.requireBound(identity)
        active = identity
        try {
            engine.resolveSeriesConflict(recordId, keepLocal, expected, identity.id)
        } finally {
            active = null
        }
    }
}

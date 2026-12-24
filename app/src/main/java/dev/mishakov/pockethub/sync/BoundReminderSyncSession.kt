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
    private val validateCredentials: () -> Unit = {},
    cacheDirectory: java.io.File? = null,
    private val snapshots: SnapshotSession? = null,
    onCommitted: suspend (SyncAppliedBatch) -> Unit = {}
) {
    val usesSnapshots get() = snapshots != null
    private val identityStore = SyncSpaceIdentityStore(objects)
    private val transport = ImmutableObjectTransport(objects, cacheDirectory)
    private val reusableListing = objects is dev.mishakov.pockethub.sync.transport.ValidatedInventoryStore
    private val lock = Mutex()
    private var active: SyncSpaceIdentity? = null
    private var useVerifiedListing = false

    private suspend fun requireLegacyAllowed(space: String) {
        if (snapshots != null) return
        val dao = database.syncDao()
        check(!SnapshotSession.initialized(dao, space) && !SnapshotSession.prepared(dao, space) &&
            !SnapshotSession.unfinished(dao, space)) { "Legacy reminder exchange disabled for this binding" }
    }

    private val guardedTransport = object : SyncTransport {
        override suspend fun readAll(): List<SyncEnvelope> {
            validateCredentials()
            val identity = active
            if (snapshots != null) {
                beforeInventory()
                if (identity == null) {
                    require(database.syncDao().connection() == null)
                    return snapshots.previewUnbound()
                }
                return snapshots.read(identity.id, database.syncDao().connection() == null)
            }
            identity?.let { requireLegacyAllowed(it.id) }
            if (useVerifiedListing) {
                beforeInventory()
                val listing = identityStore.listBound(requireNotNull(identity))
                return transport.readListed(listing, identity.id).also { validateCredentials() }
            }
            identity?.let { identityStore.requireBound(it) }
            beforeInventory()
            return transport.readAll().also { validateCredentials() }
        }

        override suspend fun putImmutable(envelope: SyncEnvelope) {
            val identity = requireNotNull(active) { "Cloud connection not confirmed" }
            validateCredentials()
            identityStore.requireBound(identity)
            validateCredentials()
            transport.putImmutable(envelope)
        }

        override suspend fun verifyExisting(envelope: SyncEnvelope) {
            if (snapshots != null) return snapshots.verify(envelope)
            val identity = requireNotNull(active) { "Cloud connection not confirmed" }
            validateCredentials()
            identityStore.requireBound(identity)
            validateCredentials()
            transport.verifyExisting(envelope)
            validateCredentials()
        }
    }

    private val engine = ReminderSyncEngine(database, guardedTransport, snapshots = snapshots, onCommitted = onCommitted)

    internal class Preview internal constructor(
        internal val owner: BoundReminderSyncSession,
        internal val observedSpace: SyncSpaceIdentity?,
        val merge: FirstSyncPreview
    ) {
        val importingLegacy = owner.snapshots?.importingLegacy == true
        internal var confirmedSpaceId: String? = null
            private set
        internal fun confirmed(identity: SyncSpaceIdentity) { confirmedSpaceId = identity.id }
    }

    suspend fun prepareFirstSync(): Preview = lock.withLock {
        require(database.syncDao().connection() == null) { "Database already connected" }
        val before = identityStore.inspect()
        // A preview can reuse validated history only when the real marker
        // already exists. Never invent an identity for an empty space.
        val merge = if (before == null || (!reusableListing && snapshots == null)) engine.prepareFirstSync() else {
            active = before
            useVerifiedListing = true
            try { engine.prepareFirstSync() } finally {
                active = null
                useVerifiedListing = false
            }
        }
        require(identityStore.inspect() == before) { "Cloud space changed; preview again" }
        Preview(this, before, merge)
    }

    suspend fun confirmFirstSync(preview: Preview): SyncPassResult = lock.withLock {
        require(preview.owner === this && preview.merge.conflicts.isEmpty()) { "First sync requires an unambiguous preview" }
        require(database.syncDao().connection() == null) { "Database already connected" }
        if (preview.observedSpace == null) snapshots?.requireUnboundEmpty()
        val identity = identityStore.confirm(preview.observedSpace)
        preview.confirmed(identity)
        active = identity
        useVerifiedListing = reusableListing
        try {
            // The local binding commits with the merge, before any upload.
            // Lost upload receipts can be retried against the same space.
            engine.confirmFirstSync(preview.merge, identity.id)
        } finally {
            useVerifiedListing = false
            active = null
        }
    }

    suspend fun synchronize(): SyncPassResult = lock.withLock {
        val connection = requireNotNull(database.syncDao().connection()) { "Confirm first sync before exchange" }
        val identity = SyncSpaceIdentity(connection.spaceId)
        if (!reusableListing && snapshots == null) {
            requireLegacyAllowed(identity.id)
            identityStore.requireBound(identity)
        }
        active = identity
        useVerifiedListing = reusableListing
        try {
            engine.synchronize(identity.id)
        } finally {
            useVerifiedListing = false
            active = null
        }
    }

    suspend fun inboxCommand(command: InboxCommand): InboxStatus = lock.withLock {
        val session = requireNotNull(snapshots) { "Inbox requires snapshot exchange" }
        val id = requireNotNull(database.syncDao().connection()).spaceId
        active = SyncSpaceIdentity(id)
        useVerifiedListing = true
        try {
            if (command == InboxCommand.RECOVER) session.allowInboxRecovery()
            val pass = engine.synchronize(id)
            if (command != InboxCommand.CHECK && command != InboxCommand.RECOVER) {
                require(pass.complete) { "Resolve pending changes and conflicts first" }
                when (command) {
                    InboxCommand.PREPARE -> session.prepareInbox()
                    InboxCommand.READY -> session.setInboxReady(true)
                    InboxCommand.WITHDRAW -> session.setInboxReady(false)
                    InboxCommand.ACTIVATE -> session.activateInbox()
                    InboxCommand.CHECK, InboxCommand.RECOVER -> Unit
                }
                engine.synchronize(id)
            }
            session.inboxStatus()
        } finally {
            active = null
            useVerifiedListing = false
        }
    }

    suspend fun resolveConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SyncConflictExpectation,
        delivery: ConflictDeliveryScope,
        phase: (ConflictProgress) -> Unit,
        handoff: (List<String>) -> Boolean
    ): ConflictResolutionResult = withActive(delivery) {
        engine.resolveConflict(recordId, keepLocal, expected, it.id, delivery, phase, handoff)
    }

    suspend fun resolveSeriesConflict(
        recordId: String,
        keepLocal: Boolean,
        expected: SeriesConflictSnapshot,
        delivery: ConflictDeliveryScope,
        phase: (ConflictProgress) -> Unit,
        handoff: (List<String>) -> Boolean
    ): ConflictResolutionResult = withActive(delivery) {
        engine.resolveSeriesConflict(recordId, keepLocal, expected, it.id, delivery, phase, handoff)
    }

    suspend fun deliverConflictChoices(
        delivery: ConflictDeliveryScope,
        revisions: Set<SyncRevision>
    ): SyncPassResult = withActive(delivery) { engine.deliver(it.id, revisions) }

    private suspend fun <T> withActive(
        delivery: ConflictDeliveryScope,
        block: suspend (SyncSpaceIdentity) -> T
    ): T = lock.withLock {
        validateCredentials()
        val connection = requireNotNull(database.syncDao().connection()) { "Confirm first sync before exchange" }
        require(connection.spaceId == delivery.space) { "Cloud space identity changed" }
        val identity = SyncSpaceIdentity(connection.spaceId)
        active = identity // readAll and each put verify the bound cloud marker.
        useVerifiedListing = true
        try {
            block(identity)
        } finally {
            useVerifiedListing = false
            active = null
        }
    }
}

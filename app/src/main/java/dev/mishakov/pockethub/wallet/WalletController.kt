package dev.mishakov.pockethub.wallet

import android.content.Context
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.transport.OkHttpSyncHttp
import dev.mishakov.pockethub.sync.transport.WalletPrivateDirectory
import dev.mishakov.pockethub.sync.transport.walletPin
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class WalletNotConnected : IllegalStateException()
internal class WalletAccountChanged : IllegalStateException()

internal class WalletConnection(val title: String, val remote: WalletPrivateSpace)
internal class WalletEnrollment(internal val owner: WalletController, val title: String, val client: WalletCloud, val preview: WalletPreview)
internal class WalletStatus(
    val active: Boolean, val pending: Int = 0, val conflicts: Map<UUID, List<WalletEvent>> = emptyMap(),
    val accountChanged: Boolean = false, val linked: Boolean = false
)

/** All consent and cloud transitions use the same local compare-and-set journal as ordinary edits. */
internal class WalletController(
    private val store: WalletStore,
    private val endpoint: suspend (Boolean) -> WalletConnection?,
    private val transition: (Boolean) -> Unit = {},
    private val success: () -> Unit = {}
) {
    companion object {
        private val gate = Mutex()
    }
    private val disk get() = store.privateJournal

    private suspend fun connect(before: WalletJournal, enrolling: Boolean = false): WalletConnection {
        val source = endpoint(enrolling && before.pin == null) ?: throw WalletNotConnected()
        if (before.pin != null && before.pin != source.remote.pin) throw WalletAccountChanged()
        return source
    }

    private suspend fun <T> serialized(block: suspend () -> T): T =
        withContext(Dispatchers.IO) { gate.withLock { block() } }

    suspend fun status(): WalletStatus = withContext(Dispatchers.IO) {
        if (!store.hasPrivateJournal()) return@withContext WalletStatus(false)
        val state = disk.snapshot()
        // A broken/disconnected profile must not hide the local off switch.
        val changed = state.active && try {
            endpoint(false)?.remote?.pin != state.pin
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) { true }
        WalletStatus(state.active, state.pending, state.history.conflicts, changed, state.pin != null)
    }

    suspend fun preview(privateFolderConfirmed: Boolean): WalletEnrollment = serialized {
        require(privateFolderConfirmed)
        val before = disk.snapshot()
        require(!before.active)
        val remote = connect(before, enrolling = true)
        val client = WalletCloud(disk, remote.remote)
        WalletEnrollment(this@WalletController, remote.title, client, client.preview())
    }

    suspend fun enable(enrollment: WalletEnrollment) = serialized {
        require(enrollment.owner === this@WalletController)
        try {
            enrollment.client.enable(enrollment.preview)
            success()
        } finally {
            // If a first PUT lost its acknowledgement, the persisted queue is already active.
            transition(store.hasPrivateJournal() && disk.snapshot().active)
        }
    }

    suspend fun disable() = withContext(Dispatchers.IO) {
        transition(false)
        val before = disk.snapshot()
        if (before.active) check(disk.commit(before, before.copy(active = false)))
    }

    suspend fun sync() = serialized {
        if (!store.hasPrivateJournal()) return@serialized
        val before = disk.snapshot()
        if (!before.active) return@serialized
        WalletCloud(disk, connect(before).remote).synchronize()
        success()
    }

    suspend fun choose(card: UUID, expected: List<UUID>, selected: UUID) = serialized {
        val previous = disk.snapshot()
        require(previous.active)
        val cloud = WalletCloud(disk, connect(previous).remote)
        val current = cloud.synchronize()
        val choice = current.resolve(card, expected, selected)
        check(disk.commit(current, choice))
        transition(true)
        cloud.synchronize()
        success()
    }
}

/** Read only the existing, confirmed cloud binding. No login or mutation of the reminder profile. */
internal fun walletController(context: Context, store: WalletStore): WalletController {
    val app = context.applicationContext
    return WalletController(store, endpoint = resolve@{ create ->
        if (!PocketHubModule.isEnabled(app, PocketHubModule.WALLET)) return@resolve null
        val dao = ReminderDatabase.getInstance(app).syncDao()
        val id = dao.connection()?.spaceId ?: return@resolve null
        val device = dao.clock()?.deviceId ?: return@resolve null
        val source = AndroidSyncConfigSource(app)
        val config = source.load() ?: return@resolve null
        val local = WalletDeviceKeys.identity(create) ?: return@resolve null
        val pin = walletPin(UUID.fromString(id), device, config, local)
        val directory = WalletPrivateDirectory(config, pin, OkHttpSyncHttp(strictUtf8 = true)) current@{
            if (!PocketHubModule.isEnabled(app, PocketHubModule.WALLET) ||
                dao.connection()?.spaceId != id || dao.clock()?.deviceId != device ||
                source.load() != config) return@current null
            val key = WalletDeviceKeys.identity(false) ?: return@current null
            walletPin(pin.space, device, config, key)
        }
        WalletConnection(config.provider.title, directory)
    }, transition = { active -> WalletTransferJob.consent(app, active) },
        success = { WalletTransferJob.completed(app) })
}

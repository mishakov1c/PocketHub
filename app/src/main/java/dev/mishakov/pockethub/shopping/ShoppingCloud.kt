package dev.mishakov.pockethub.shopping

import kotlinx.coroutines.currentCoroutineContext
import dev.mishakov.pockethub.notifications.DeliverySource
import dev.mishakov.pockethub.notifications.DeliveryStep
import dev.mishakov.pockethub.notifications.DeliveryStage
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.transport.OkHttpSyncHttp
import dev.mishakov.pockethub.sync.transport.ShoppingDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

internal interface ShoppingRemote {
    suspend fun list(): List<String>?
    suspend fun read(name: String): String
    suspend fun prove(create: Boolean)
    suspend fun upload(name: String, body: String)
}

internal data class ShoppingEndpoint(val space: String, val account: String, val remote: ShoppingRemote, val current: suspend () -> Boolean = { true })
internal class ShoppingNotConnected : IllegalStateException()
internal class ShoppingAccountChanged : IllegalStateException()
internal data class ShoppingPreview(
    val before: ShoppingLocalState,
    val endpoint: ShoppingEndpoint,
    val present: Boolean,
    val incoming: List<ShoppingOperation>,
    val staged: ShoppingLocalState
)

internal class ShoppingCloud(
    private val disk: ShoppingLocal,
    private val pending: () -> Unit = {},
    private val enrolled: () -> Unit = {},
    private val diagnostics: Context? = null,
    private val origin: DeliverySource = DeliverySource.LIST_UI,
    private val endpoint: suspend (Boolean) -> ShoppingEndpoint?
) {
    private companion object { val gate = Mutex() }

    private suspend fun connection(before: ShoppingLocalState, preview: Boolean = false): ShoppingEndpoint {
        val ep = endpoint(preview && before.history == null) ?: throw ShoppingNotConnected()
        before.history?.let {
            if (it.account != ep.account || it.spaceId != ep.space) throw ShoppingAccountChanged()
        }
        return ep
    }

    private suspend fun inventory(ep: ShoppingEndpoint, prior: ShoppingHistory?): Pair<Boolean, List<ShoppingOperation>> {
        val listed = ep.remote.list()
        if (listed == null) {
            require(prior?.confirmed.orEmpty().isEmpty())
            return false to emptyList()
        }
        require(listed.size <= SHOPPING_V2_LIMIT && listed.toSet().size == listed.size)
        var bytes = 0L
        val events = listed.sorted().map {
            val text = ep.remote.read(it)
            bytes += text.encodeToByteArray(throwOnInvalidSequence = true).size
            require(bytes <= SHOPPING_V2_BYTES)
            readShoppingOperation(it, text, ep.space)
        }
        check(ep.remote.list()?.sorted() == listed.sorted())
        ShoppingReplica(ep.space, events)
        val ids = events.map { it.id }.toSet()
        require(ids.containsAll(prior?.confirmed.orEmpty()))
        return true to events
    }

    private fun merge(before: ShoppingLocalState, history: ShoppingHistory, incoming: List<ShoppingOperation>): ShoppingLocalState {
        val canonical = ShoppingReplica(history.spaceId, history.records + incoming).ordered
        return projectShopping(before, history.copy(records = canonical, confirmed = incoming.map { it.id }.toSet()))
    }

    private suspend fun <T> locked(work: suspend () -> T): T = withContext(Dispatchers.IO) { gate.withLock { work() } }

    suspend fun preview(): ShoppingPreview = locked {
        val before = disk.read()
        require(before.history?.active != true)
        val ep = connection(before, preview = true)
        val (present, incoming) = inventory(ep, before.history)
        val h = before.history ?: buildShoppingHistory(
            ShoppingLocalState(), before, ShoppingHistory(ep.space, ep.account, false, emptyList(), emptySet()))
        ShoppingPreview(before, ep, present, incoming, merge(before, h.copy(active = true), incoming))
    }

    suspend fun enable(preview: ShoppingPreview): ShoppingLocalState = observed { attempt ->
        val before = disk.read()
        check(before == preview.before && before.history?.active != true)
        val ep = connection(before)
        check(ep.space == preview.endpoint.space && ep.account == preview.endpoint.account)
        check(inventory(ep, before.history) == (preview.present to preview.incoming))
        ep.remote.prove(create = before.history?.confirmed.orEmpty().isEmpty())
        if (!ep.current()) throw ShoppingAccountChanged()
        disk.compareAndSet(before, preview.staged)
        enrolled()
        pending()
        exchange(ep, attempt)
    }

    suspend fun disable(): ShoppingLocalState = withContext(Dispatchers.IO) {
        ShoppingLease.generation.incrementAndGet()
        disk.disableCloud()
    }

    private fun install(
        before: ShoppingLocalState, result: ShoppingLocalState, pass: ShoppingPass
    ): ShoppingLocalState {
        val saved = disk.compareAndSet(before, result)
        // merge() takes the union with all prior records, including our unacknowledged outbox.
        // A read-back of our own upload confirms a record but does not add one.
        val added = saved.history?.records.orEmpty().size - before.history?.records.orEmpty().size
        if (added > 0) pass.event(DeliveryStep.APPLIED, DeliveryStage.MERGE, added)
        return saved
    }

    private suspend fun observed(block: suspend (ShoppingPass) -> ShoppingLocalState): ShoppingLocalState {
        val job = currentCoroutineContext()[ShoppingPass]?.takeIf { it.source == origin }
        val pass = job ?: ShoppingPass(diagnostics, origin)
        // Background services own their final status, including failures outside this call.
        try {
            val result = locked {
                pass.event(DeliveryStep.EXCHANGE, DeliveryStage.CONNECTION)
                block(pass)
            }
            if (job == null) pass.finish(result, null)
            return result
        } catch (error: Exception) {
            if (job == null) pass.finish(null, error)
            throw error
        }
    }

    suspend fun sync(): ShoppingLocalState = observed { attempt ->
        val before = disk.read()
        if (before.history?.active != true) before else exchange(connection(before), attempt)
    }

    /** Reconcile the platform schedule without contacting any cloud endpoint. */
    suspend fun verifyPullBinding() {
        val before = disk.read()
        if (before.history?.active != true) throw ShoppingNotConnected()
        connection(before)
    }

    /** An incoming wake never sends the outgoing queue or runs a provider write probe. */
    suspend fun pull(): ShoppingLocalState = observed { attempt ->
        val before = disk.read()
        val history = before.history
        if (history?.active != true) return@observed before
        val ep = connection(before)
        attempt.event(DeliveryStep.STAGE, DeliveryStage.DOWNLOAD)
        val (_, incoming) = inventory(ep, history)
        attempt.event(DeliveryStep.STAGE, DeliveryStage.MERGE)
        val result = merge(before, history, incoming)
        if (!ep.current()) throw ShoppingAccountChanged()
        install(before, result, attempt)
    }

    suspend fun choose(entity: ShoppingEntity, heads: List<String>, field: ShoppingField, choice: String?, delete: Boolean? = null): ShoppingLocalState = observed { attempt ->
        val start = disk.read()
        require(start.history?.active == true)
        // The explicit choice applies locally even if the network is unavailable.
        // Any later unseen head stays independent and can conflict with this choice.
        val h = chooseShoppingConflict(requireNotNull(start.history), entity, heads, field, choice, delete)
        val saved = disk.compareAndSet(start, projectShopping(start, h))
        pending()
        exchange(connection(saved), attempt)
    }

    private suspend fun exchange(ep: ShoppingEndpoint, attempt: ShoppingPass): ShoppingLocalState {
        val before = disk.read()
        val h = requireNotNull(before.history)
        check(h.active && h.account == ep.account && h.spaceId == ep.space)
        attempt.event(DeliveryStep.STAGE, DeliveryStage.DOWNLOAD)
        val (_, incoming) = inventory(ep, h)
        attempt.event(DeliveryStep.STAGE, DeliveryStage.MERGE)
        val ready = merge(before, h, incoming)
        val journal = requireNotNull(ready.history)
        val pending = journal.records.filter { it.id !in journal.confirmed }
        if (!ep.current()) throw ShoppingAccountChanged()
        install(before, ready, attempt)
        if (pending.isEmpty()) return ready
        attempt.event(DeliveryStep.STAGE, DeliveryStage.UPLOAD)
        ep.remote.prove(create = false)
        for (event in pending) {
            if (!ep.current()) throw ShoppingAccountChanged()
            ep.remote.upload(event.filename, event.json())
        }
        attempt.event(DeliveryStep.STAGE, DeliveryStage.VERIFY)
        val (_, after) = inventory(ep, journal)
        val result = merge(ready, journal, after)
        check(requireNotNull(result.history).confirmed.containsAll(pending.map { it.id }))
        if (!ep.current()) throw ShoppingAccountChanged()
        return install(ready, result, attempt)
    }
}

private object ShoppingLease { val generation = AtomicLong() }

private object ShoppingIdentity {
    @Synchronized fun key(create: Boolean): SecretKey? {
        val provider = "AndroidKeyStore"
        val alias = "ph-shopping-consent-v2"
        val store = KeyStore.getInstance(provider).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, provider).apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).build())
        }.generateKey()
    }
}

private fun shoppingAccount(space: String, device: String, config: SyncConfig, epoch: String, key: SecretKey): String {
    val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
    for (part in listOf("shopping-consent/2", space, device, config.provider.id, config.folder, config.username, config.password, epoch)) {
        val bytes = part.encodeToByteArray(throwOnInvalidSequence = true)
        try {
            mac.update(bytes.size.toString().encodeToByteArray())
            mac.update(':'.code.toByte())
            mac.update(bytes)
        } finally { bytes.fill(0) }
    }
    return mac.doFinal().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

internal fun shoppingCloud(
    context: Context, disk: ShoppingLocal, origin: DeliverySource = DeliverySource.LIST_UI
): ShoppingCloud {
    val app = context.applicationContext
    return ShoppingCloud(
        disk,
        pending = { ShoppingSyncScheduler.request(app, pendingOnly = true) },
        diagnostics = app,
        origin = origin,
        enrolled = { ShoppingPullScheduler.ensure(app) }
    ) resolve@{ create ->
        if (!PocketHubModule.isEnabled(app, PocketHubModule.SHOPPING)) return@resolve null
        val dao = ReminderDatabase.getInstance(app).syncDao()
        val space = dao.connection()?.spaceId ?: return@resolve null
        val device = dao.clock()?.deviceId ?: return@resolve null
        val source = AndroidSyncConfigSource(app)
        val epoch = source.credentialRevision(create = create) ?: return@resolve null
        val config = source.load() ?: return@resolve null
        val generation = ShoppingLease.generation.get()
        val account = shoppingAccount(space, device, config, epoch, ShoppingIdentity.key(create) ?: return@resolve null)
        val current: suspend () -> Boolean = current@{
            if (generation != ShoppingLease.generation.get() || source.credentialRevision() != epoch ||
                !PocketHubModule.isEnabled(app, PocketHubModule.SHOPPING) ||
                dao.connection()?.spaceId != space || dao.clock()?.deviceId != device || source.load() != config) return@current false
            val key = ShoppingIdentity.key(false) ?: return@current false
            source.credentialRevision() == epoch && shoppingAccount(space, device, config, epoch, key) == account
        }
        if (!current()) return@resolve null
        val directory = ShoppingDirectory(config, OkHttpSyncHttp(strictUtf8 = true), space, SHOPPING_V2_NAMESPACE,
            SHOPPING_V2_PROBE, SHOPPING_V2_PROBE_BODY, SHOPPING_V2_PROBE_ATTEMPT, ::shoppingV2File, SHOPPING_V2_LIMIT, current)
        ShoppingEndpoint(space, account, object : ShoppingRemote {
            override suspend fun list() = directory.list()
            override suspend fun read(name: String) = directory.read(name)
            override suspend fun prove(create: Boolean) = directory.proveCreateOnly(create)
            override suspend fun upload(name: String, body: String) = directory.upload(name, body)
        }, current)
    }
}

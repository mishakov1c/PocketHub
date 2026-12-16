package dev.mishakov.pockethub.sync.push

import android.content.Context
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.sync.ReminderCloudSync
import dev.mishakov.pockethub.sync.ReminderSyncJob
import dev.mishakov.pockethub.sync.SyncHealth
import java.net.URI
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

internal object ReminderPushLink {
    private const val NTFY = "io.heckel.ntfy"
    private const val WORK_MS = 3500L
    private val approvedPath = Regex("/up[A-Za-z0-9]{12}")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null
    val changes = MutableStateFlow(0L)

    @Synchronized fun begin(context: Context, cloudSpace: String): Boolean {
        if (!SyncHealth.enabled(context) || cloudSpace.isBlank()) return false
        return try {
            if (NTFY !in UnifiedPush.getDistributors(context)) return false
            if (ReminderPushState.read(context) != null) return false
            val key = ByteArray(32).also(SecureRandom()::nextBytes)
            val instance = UUID.randomUUID().toString()
            val saved = ReminderPushState.update(context) {
                JSONObject().put("instance", instance).put("space", cloudSpace)
                    .put("wakeKey", key.joinToString("") { "%02x".format(it.toInt() and 255) })
            }
            key.fill(0)
            if (!saved) return false
            UnifiedPush.saveDistributor(context, NTFY)
            UnifiedPush.register(context, instance = instance, messageForDistributor = "PocketHub")
            changed()
            true
        } catch (_: Exception) { revoke(context); false }
    }

    @Synchronized fun revoke(context: Context) {
        val instance = ReminderPushState.read(context)?.optString("instance")
        ReminderPushState.revoke(context)
        work?.cancel()
        if (!instance.isNullOrBlank()) runCatching { UnifiedPush.unregister(context, instance) }
        changed()
    }

    @Synchronized fun cancelRunning() { work?.cancel() }

    @Synchronized fun changed() { changes.value++ }

    fun receivedEndpoint(context: Context, instance: String, endpoint: PushEndpoint) {
        if (endpoint.temporary) return
        val target = runCatching { URI(endpoint.url) }.getOrNull() ?: return
        val keys = endpoint.pubKeySet ?: return
        if (!target.scheme.equals("https", true) || !target.host.equals("ntfy.sh", true) ||
            target.port !in listOf(-1, 443) || target.userInfo != null || target.fragment != null ||
            target.rawQuery != "up=1" || !approvedPath.matches(target.rawPath.orEmpty()) ||
            !ReminderPushState.url64(keys.pubKey, 65) || !ReminderPushState.url64(keys.auth, 16)) return
        if (ReminderPushState.update(context) { old ->
            if (old == null || old.optString("instance") != instance) null
            else old.put("endpoint", endpoint.url).put("p256dh", keys.pubKey).put("auth", keys.auth)
        }) changed()
    }

    fun exportPair(context: Context): String? {
        val state = ReminderPushState.read(context) ?: return null
        if (state.optString("endpoint").isBlank()) return null
        return JSONObject().put("kind", "ph-sync-webpush-pair-v1").apply {
            for (key in listOf("endpoint", "p256dh", "auth", "wakeKey")) put(key, state.getString(key))
        }.toString()
    }

    fun disconnected(context: Context, instance: String) {
        if (ReminderPushState.update(context) { old ->
            if (old == null || old.optString("instance") != instance) null
            else old.apply { remove("endpoint"); remove("p256dh"); remove("auth") }
        }) changed()
    }

    @Synchronized fun receive(
        context: Context,
        instance: String,
        message: PushMessage,
        database: () -> ReminderDatabase = { ReminderDatabase.getInstance(context) },
        cloud: (ReminderDatabase) -> ReminderCloudSync = { ReminderCloudSync(context, it) },
        nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
        onTimeout: () -> Unit = { ReminderSyncJob.schedulePending(context) }
    ): Job? {
        if (!message.decrypted || message.content.size !in 110..121 ||
            !SyncHealth.enabled(context) || work?.isActive == true) return null
        val job = scope.launch {
            var accepted = false
            try {
                val completed = withTimeoutOrNull(WORK_MS) {
                    val db = database()
                    val space = db.syncDao().connection()?.spaceId ?: return@withTimeoutOrNull false
                    val now = nowSeconds()
                    accepted = ReminderPushState.update(context) { state ->
                        if (state == null || state.optString("space") != space || state.optString("instance") != instance ||
                            state.optString("endpoint").isBlank() || !SyncHealth.enabled(context)) return@update null
                        val key = ReminderPushSignal.parsePairKey(state.optString("wakeKey")) ?: return@update null
                        val valid = try { ReminderPushSignal.verify(message.content, key, now) }
                            finally { key.fill(0) } ?: return@update null
                        val used = state.optJSONObject("used") ?: JSONObject()
                        val saved = used.keys().asSequence().associateWith { used.getLong(it) }
                        val next = ReminderPushLedger(state.optLong("notBefore"), saved).admit(valid, now)
                            ?: return@update null
                        state.put("notBefore", next.notBeforeSecond).put("used", JSONObject(next.used))
                    }
                    if (!accepted) return@withTimeoutOrNull false
                    ReminderDiagnostics.recordState(context, "SYNC_PUSH_ACCEPTED")
                    cloud(db).synchronizeFromPush { candidate ->
                        val current = ReminderPushState.read(context)
                        candidate == space && current != null && current.optString("instance") == instance &&
                            current.optString("endpoint").isNotBlank()
                    }
                    true
                }
                if (accepted && completed == null) {
                    ReminderDiagnostics.recordState(context, "SYNC_PUSH_TIMEOUT")
                    onTimeout()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (accepted) ReminderDiagnostics.recordState(context, "SYNC_PUSH_FAILED")
            }
        }
        work = job
        return job
    }
}

class ReminderUnifiedPushService : PushService() {
    override fun onMessage(message: PushMessage, instance: String) {
        if (!PushDeviceTestHook.dispatch(applicationContext, instance, message)) {
            ReminderPushLink.receive(applicationContext, instance, message)
        }
    }

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        // Binder receipt must return promptly; no disk/Keystore on its callback thread.
        callbackScope.launch { ReminderPushLink.receivedEndpoint(applicationContext, instance, endpoint) }
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        callbackScope.launch { ReminderPushLink.disconnected(applicationContext, instance) }
    }

    override fun onUnregistered(instance: String) {
        callbackScope.launch { ReminderPushLink.disconnected(applicationContext, instance) }
    }

    private companion object { val callbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO) }
}

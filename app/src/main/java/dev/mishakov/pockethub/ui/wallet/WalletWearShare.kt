package dev.mishakov.pockethub.ui.wallet

import androidx.activity.compose.LocalActivity
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import dev.mishakov.pockethub.wallet.WalletStore
import dev.mishakov.pockethub.wallet.WalletWearProtocol.acknowledged
import dev.mishakov.pockethub.wallet.WalletWearProtocol.REPLACE
import dev.mishakov.pockethub.wallet.WalletWearProtocol.revision
import dev.mishakov.pockethub.wallet.WalletWearProtocol.STATE
import dev.mishakov.pockethub.wallet.WalletWearProtocol.TIMEOUT_MS
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout

/** The caller owns a single foreground request. No retry or background export. */
private suspend fun <T> Task<T>.wearResult(): T = suspendCancellableCoroutine { c ->
    addOnCompleteListener { result ->
        if (!c.isActive) return@addOnCompleteListener
        if (result.isSuccessful) c.resume(result.result)
        else c.resumeWithException(IllegalStateException("watch request failed"))
    }
}

@Composable
internal fun WalletWearShare(store: WalletStore, enabled: Boolean) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    val config = LocalConfiguration.current
    val locale = config.locales[0] ?: Locale.getDefault()
    val ru = locale.language == "ru"
    fun localized(russian: String, english: String) = if (ru) russian else english
    val scope = rememberCoroutineScope()
    var operation by remember { mutableStateOf<Job?>(null) }
    var pending by remember { mutableStateOf(false) }
    var peer by remember { mutableStateOf<Node?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    // Keep the prior policy for the watch confirmation and result dialogs.
    ProtectWalletWindow(peer != null || status != null)

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                operation?.cancel()
                pending = false
                peer = null
                status = null
            }
        }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            operation?.cancel()
        }
    }

    suspend fun foreground() {
        currentCoroutineContext().ensureActive()
        check(activity != null && !activity.isFinishing &&
            lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true)
    }

    fun run(failure: String, action: suspend () -> Unit) {
        if (pending) return
        pending = true
        operation = scope.launch {
            try {
                withTimeout(TIMEOUT_MS) { foreground(); action() }
            } catch (_: TimeoutCancellationException) {
                status = failure
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Never show Play services errors or log card data.
                status = failure
            } finally {
                pending = false
            }
        }
    }

    val unavailable = localized(
        "Откройте «Кошелёк» на часах и включите приём. Рядом должна быть одна пара часов.",
        "Open Wallet on your watch and enable reception. Exactly one watch must be nearby."
    )
    val unconfirmed = localized(
        "Часы не подтвердили приём. Проверьте список на часах перед повторной отправкой.",
        "The watch did not confirm receipt. Check its list before sending again."
    )
    TextButton({
        run(unavailable) {
            val nearby = Wearable.getNodeClient(context).connectedNodes.wearResult().filter { it.isNearby }
            foreground()
            peer = nearby.singleOrNull() ?: error("no unique peer")
        }
    }, enabled = enabled && !pending && lifecycle != null, modifier = Modifier.testTag("wallet-wear-send")) {
        Text(localized("На часы", "To watch"))
    }
    peer?.let { watch ->
        val label = watch.displayName.take(48).filterNot { it.isISOControl() }
        AlertDialog(
            onDismissRequest = { peer = null },
            title = { Text(localized("Отправить избранные карты?", "Send favorite cards?")) },
            text = {
                Text(localized(
                    "Часы: $label. Список на часах будет заменён избранными картами. Если их нет, список очистится. Сервисы Google могут передавать данные через интернет.",
                    "Watch: $label. Favorites replace the watch list. If there are none, the list clears. Google services may route the transfer over the internet."
                ))
            },
            confirmButton = {
                TextButton({
                    peer = null
                    run(unconfirmed) {
                        val nodes = Wearable.getNodeClient(context)
                        val messages = Wearable.getMessageClient(context)
                        suspend fun verifyPeer() {
                            foreground()
                            check(nodes.connectedNodes.wearResult().filter { it.isNearby }.singleOrNull()?.id == watch.id)
                            foreground()
                        }
                        verifyPeer()
                        val fromWatch = revision(messages.sendRequest(watch.id, STATE, byteArrayOf()).wearResult())
                            ?: error("watch not ready")
                        foreground()
                        val snapshot = store.favoriteSnapshot(locale, fromWatch)
                        verifyPeer()
                        val bytes = snapshot.bytes()
                        val task = try {
                            messages.sendRequest(watch.id, REPLACE, bytes)
                        } catch (failure: Exception) {
                            bytes.fill(0)
                            throw failure
                        }
                        // Keep the request bytes alive until Play services finishes with them.
                        task.addOnCompleteListener { bytes.fill(0) }
                        val response = task.wearResult()
                        foreground()
                        check(acknowledged(response, snapshot.revision))
                        status = localized("Часы подтвердили приём.", "The watch confirmed receipt.")
                    }
                }) { Text(localized("Отправить", "Send")) }
            },
            dismissButton = { TextButton({ peer = null }) { Text(localized("Отмена", "Cancel")) } }
        )
    }
    status?.let { message ->
        AlertDialog(
            onDismissRequest = { status = null },
            text = { Text(message) },
            confirmButton = { TextButton({ status = null }) { Text("OK") } }
        )
    }
}

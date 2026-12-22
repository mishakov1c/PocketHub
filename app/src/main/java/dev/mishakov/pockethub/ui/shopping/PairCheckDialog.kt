package dev.mishakov.pockethub.ui.shopping

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mishakov.pockethub.R
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.shopping.*
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.transport.OkHttpSyncHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

@Composable
internal fun PairCheckButton() {
    var show by remember { mutableStateOf(false) }
    Button(onClick = { show = true }, modifier = Modifier.padding(horizontal = 16.dp).testTag("pair-open")) {
        Text(stringResource(R.string.pair_title))
    }
    if (show) {
        val context = LocalContext.current.applicationContext
        val http = remember { OkHttpSyncHttp(strictUtf8 = true, maxResponseBytes = 16_384L) }
        PairCheckDialog(onClose = { show = false }) { code ->
            val source = AndroidSyncConfigSource(context)
            if (source.savedProvider() != SyncProvider.MAIL) throw PairFailure(PairProblem.CONNECT)
            MailPairCheck(code, source, http) { PocketHubModule.isEnabled(context, PocketHubModule.SHOPPING) }
        }
    }
}

@Composable
internal fun PairCheckDialog(onClose: () -> Unit, create: (String) -> MailPairCheck) {
    var code by remember { mutableStateOf("") }
    var check by remember { mutableStateOf<MailPairCheck?>(null) }
    var marks by remember { mutableStateOf<Set<PairProduct>?>(null) }
    var error by remember { mutableIntStateOf(0) }
    var job by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val busy = job != null
    fun reset(value: String) {
        code = value
        check = null
        marks = null
        error = 0
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                job?.cancel()
                reset(code)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun act(start: Boolean = false, mark: PairProduct? = null) {
        if (job != null || code.length != 12) return
        val current = check
        val input = code
        error = 0
        marks = null
        job = scope.launch {
            try {
                val (session, result) = withContext(Dispatchers.IO) {
                    val client = current ?: create(input)
                    client to client.run(start, mark)
                }
                check = session
                marks = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                error = when ((e as? PairFailure)?.problem) {
                    PairProblem.CONNECT -> R.string.pair_connect
                    PairProblem.CHANGED -> R.string.pair_changed
                    PairProblem.OVERLAP -> R.string.pair_overlap
                    PairProblem.MISSING -> R.string.pair_missing
                    PairProblem.ACCESS -> R.string.pair_access
                    PairProblem.UNSAFE -> R.string.pair_unsafe
                    else -> R.string.pair_failed
                }
            } finally { job = null }
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.pair_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.pair_help), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = code, onValueChange = { input ->
                        if (input.length <= 12 && input.all { it in '0'..'9' }) reset(input)
                    },
                    enabled = !busy, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text(stringResource(R.string.pair_code)) },
                    modifier = Modifier.fillMaxWidth().testTag("pair-code")
                )
                if (code.length == 12) SelectionContainer {
                    Text("AS-Test-$code", style = MaterialTheme.typography.titleSmall)
                }
                val snapshot = marks
                if (snapshot == null && !busy) {
                    TextButton(onClick = {
                        val random = SecureRandom()
                        reset(buildString { repeat(12) { append(random.nextInt(10)) } })
                    }, modifier = Modifier.testTag("pair-generate")) { Text(stringResource(R.string.pair_generate)) }
                    Text(stringResource(R.string.pair_owner), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { act(start = true) }, enabled = code.length == 12,
                        modifier = Modifier.fillMaxWidth().testTag("pair-start")) { Text(stringResource(R.string.pair_start)) }
                }
                Button(onClick = { act() }, enabled = code.length == 12 && !busy,
                    modifier = Modifier.fillMaxWidth().testTag("pair-refresh")) { Text(stringResource(R.string.pair_refresh)) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("pair-error"))
                if (snapshot != null) {
                    Text(stringResource(R.string.pair_once), style = MaterialTheme.typography.bodySmall)
                    for (product in PairProduct.entries) {
                        val title = stringResource(when (product) {
                            PairProduct.EGG -> R.string.pair_egg
                            PairProduct.MILK -> R.string.pair_milk
                            PairProduct.BREAD -> R.string.pair_bread
                        })
                        if (product in snapshot) {
                            Text(stringResource(R.string.pair_checked, title), Modifier.testTag("pair-done-" + product.token))
                        } else {
                            OutlinedButton(onClick = { act(mark = product) },
                                modifier = Modifier.fillMaxWidth().testTag("pair-mark-" + product.token)) {
                                Text(stringResource(R.string.pair_mark, title))
                            }
                        }
                    }
                }
                Text(stringResource(R.string.pair_limits), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = onClose) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}

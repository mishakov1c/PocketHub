package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.BoundReminderSyncSession
import dev.mishakov.pockethub.sync.ReminderCloudSync
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Test-only seam; production always builds the real provider store. */
internal object SyncPanelTestHooks {
    @Volatile internal var storeFactory: ((SyncConfig) -> ImmutableObjectStore)? = null
}

@Composable
internal fun SyncPanel() {
    val context = LocalContext.current
    val database = remember(context) { ReminderDatabase.getInstance(context) }
    val source = remember(context) { AndroidSyncConfigSource(context) }
    val existing = remember(source) { runCatching { source.load() }.getOrNull() }
    val testFactory = SyncPanelTestHooks.storeFactory
    val cloud = remember(context, database, source, testFactory) {
        if (testFactory != null) ReminderCloudSync(context, database, source, testFactory)
        else ReminderCloudSync(context, database, source)
    }
    val scope = rememberCoroutineScope()

    var connected by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var provider by remember { mutableStateOf(existing?.provider ?: SyncProvider.WEBDAV) }
    var folder by rememberSaveable { mutableStateOf(existing?.folder.orEmpty()) }
    var username by rememberSaveable { mutableStateOf(existing?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<BoundReminderSyncSession.Preview?>(null) }
    var previewConfig by remember { mutableStateOf<SyncConfig?>(null) }
    var providerDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { connected = runCatching { cloud.connected() }.getOrDefault(false) }

    fun configOrNull(): SyncConfig? = runCatching {
        val sameTarget = existing != null && existing.provider == provider &&
            existing.folder == folder.trim() &&
            existing.username == (if (provider == SyncProvider.YANDEX) "yandex" else username.trim())
        val value = password.ifBlank { if (sameTarget) existing!!.password else "" }
        require(value.isNotBlank()) { "Укажите пароль приложения или токен." }
        val result = SyncConfig(
            provider = provider,
            folder = folder.trim(),
            username = if (provider == SyncProvider.YANDEX) "yandex" else username.trim(),
            password = value
        )
        // Build the provider store once to validate URL/folder/token before saving.
        cloud.validate(result)
        result
    }.onFailure { message = it.message ?: "Проверьте параметры подключения." }.getOrNull()

    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(
            modifier = Modifier.padding(HubSpacing.card),
            verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
        ) {
            Text("Синхронизация напоминаний", style = MaterialTheme.typography.titleMedium)
            Text(
                "Личное облако без регистрации. Создайте папку в облаке и укажите её HTTPS-адрес WebDAV " +
                    "или папку Яндекс Диска. Пароль хранится в Android Keystore.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                if (connected) "Облако подключено. Изменения синхронизируются автоматически; доступен ручной обмен."
                else "Перед первым объединением будет показан предварительный просмотр без изменения данных.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            TextButton(
                onClick = { providerDialog = true },
                modifier = Modifier.testTag("sync-provider"),
                enabled = !connected && !busy
            ) {
                Text("Провайдер: ${provider.title}")
            }
            OutlinedTextField(
                value = folder,
                onValueChange = { folder = it },
                label = {
                    Text(
                        if (provider == SyncProvider.YANDEX) "Папка, например disk:/PocketHub"
                        else if (provider == SyncProvider.MAIL) "Имя папки в Облаке Mail.ru"
                        else "HTTPS-папка WebDAV"
                    )
                },
                singleLine = true,
                enabled = !connected && !busy,
                modifier = Modifier.fillMaxWidth().testTag("sync-folder")
            )
            if (provider != SyncProvider.YANDEX) {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Логин WebDAV") },
                    singleLine = true,
                    enabled = !connected && !busy,
                    modifier = Modifier.fillMaxWidth().testTag("sync-username")
                )
            }
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = {
                    Text(
                        if (provider == SyncProvider.YANDEX) "OAuth-токен"
                        else if (existing != null) "Пароль приложения (пусто — оставить прежний)"
                        else "Пароль приложения"
                    )
                },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                enabled = !connected && !busy,
                modifier = Modifier.fillMaxWidth().testTag("sync-password")
            )

            if (busy) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(HubSpacing.gap)
                ) {
                    CircularProgressIndicator(modifier = Modifier.padding(4.dp))
                    Text("Выполняется…", style = MaterialTheme.typography.bodySmall)
                }
            }
            message?.let {
                Text(it, modifier = Modifier.testTag("sync-message"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
                if (!connected) {
                    Button(
                        enabled = !busy,
                        modifier = Modifier.testTag("sync-preview"),
                        onClick = {
                            val config = configOrNull() ?: return@Button
                            busy = true
                            message = null
                            scope.launch {
                                try {
                                    val prepared = cloud.prepareFirstSync(config)
                                    preview = prepared
                                    previewConfig = config
                                    // Credentials are persisted only after the provider
                                    // completed a successful preview.
                                    source.save(config)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    message = "Не удалось проверить облако: ${dev.mishakov.pockethub.sync.syncErrorMessage(error)}"
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    ) { Text("Проверить и показать объединение") }
                } else {
                    Button(
                        enabled = !busy,
                        modifier = Modifier.testTag("sync-now"),
                        onClick = {
                            val config = configOrNull() ?: return@Button
                            busy = true
                            message = null
                            scope.launch {
                                try {
                                    val result = cloud.synchronize(config)
                                    source.save(config)
                                    message = "Синхронизировано. Получено: ${result.applied}, отправлено: ${result.uploaded}."
                                    if (result.morePending) message = (message ?: "") + " Остались неотправленные изменения."
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    message = "Синхронизация не выполнена: ${dev.mishakov.pockethub.sync.syncErrorMessage(error)}"
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    ) { Text("Синхронизировать сейчас") }
                }
            }
        }
    }

    if (providerDialog) {
        AlertDialog(
            onDismissRequest = { providerDialog = false },
            title = { Text("Облачный провайдер") },
            text = {
                Column(Modifier.selectableGroup()) {
                    SyncProvider.entries.forEach { option ->
                        Row(
                            Modifier.fillMaxWidth().selectable(
                                selected = provider == option,
                                onClick = {
                                    if (provider != option) folder = ""
                                    provider = option
                                    providerDialog = false
                                }
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            RadioButton(selected = provider == option, onClick = null)
                            Text(option.title)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { providerDialog = false }) { Text("Отмена") } }
        )
    }

    preview?.let { prepared ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text("Первая синхронизация") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Будет добавлено на этом устройстве: ${prepared.merge.remindersToDownload}")
                    Text("Будет отправлено в облако: ${prepared.merge.remindersToUpload}")
                    Text("Конфликтов: ${prepared.merge.conflicts.size}")
                    if (prepared.merge.conflicts.isNotEmpty()) {
                        Text("Объединение заблокировано. Разрешите конфликты вручную.")
                    }
                    if (prepared.merge.occurrencesToDownload + prepared.merge.occurrencesToUpload > 0) {
                        Text("Действия отдельных срабатываний не переносятся между приложениями.")
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = prepared.merge.conflicts.isEmpty(),
                    modifier = Modifier.testTag("sync-confirm"),
                    onClick = {
                        preview = null
                        busy = true
                        message = null
                        scope.launch {
                            try {
                                cloud.confirmFirstSync(prepared)
                                // The cloud connection is durable at this point.
                                // A later network failure must not return the panel
                                // to the unconfirmed first-sync state.
                                connected = true
                                if (SyncPanelTestHooks.storeFactory == null) {
                                    (context.applicationContext as? dev.mishakov.pockethub.HubApplication)?.startSyncObserver()
                                    dev.mishakov.pockethub.sync.ReminderSyncJob.schedulePeriodic(context)
                                }
                                val config = requireNotNull(previewConfig)
                                val result = cloud.synchronize(config)
                                source.save(config)
                                message = "Облако подключено. Получено: ${result.applied}, отправлено: ${result.uploaded}."
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                message = "Объединение не выполнено: ${dev.mishakov.pockethub.sync.syncErrorMessage(error)}"
                            } finally {
                                busy = false
                            }
                        }
                    }
                ) { Text("Подключить и объединить") }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.testTag("sync-cancel"),
                    onClick = { preview = null }
                ) { Text("Отмена") }
            }
        )
    }
}

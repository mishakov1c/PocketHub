package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.Switch
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import dev.mishakov.pockethub.sync.SyncHealth
import dev.mishakov.pockethub.sync.InboxCommand
import dev.mishakov.pockethub.sync.InboxStatus
import dev.mishakov.pockethub.sync.InboxLocalState
import dev.mishakov.pockethub.sync.ReminderSyncJob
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.BoundReminderSyncSession
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Test-only seam; production always builds the real provider store. */
internal object SyncPanelTestHooks {
    @Volatile internal var storeFactory: ((SyncConfig) -> ImmutableObjectStore)? = null
}

@Composable
internal fun SyncPanel(scheduler: dev.mishakov.pockethub.notifications.ReminderScheduler) {
    var showDelivery by remember { mutableStateOf(false) }
    if (showDelivery) dev.mishakov.pockethub.ui.ReminderDiagnosticsDialog(scheduler) { showDelivery = false }
    val context = LocalContext.current
    val database = remember(context) { ReminderDatabase.getInstance(context) }
    val source = remember(context) { AndroidSyncConfigSource(context) }
    var existing by remember(source) { mutableStateOf(runCatching { source.load() }.getOrNull()) }
    val cloud = rememberSyncCloud(database, source)
    val scope = rememberCoroutineScope()

    // Also used when credentials are repaired or the first upload failed after binding.
    fun activateBoundSync() {
        if (SyncPanelTestHooks.storeFactory != null) return
        (context.applicationContext as? dev.mishakov.pockethub.HubApplication)?.startSyncObserver()
        ReminderSyncJob.schedulePeriodic(context)
    }

    var connected by remember { mutableStateOf(false) }
    var connectionRead by remember { mutableStateOf(false) }
    val busyState = remember { mutableStateOf(false) }
    var busy by busyState
    var provider by remember { mutableStateOf(existing?.provider ?: SyncProvider.WEBDAV) }
    var folder by rememberSaveable { mutableStateOf(existing?.folder.orEmpty()) }
    var username by rememberSaveable { mutableStateOf(existing?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var messageAttempt by rememberSaveable { mutableStateOf<Long?>(null) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var success by rememberSaveable { mutableStateOf(false) }
    val health = remember(context) { SyncHealth.prefs(context) }
    var healthData by remember(health) { mutableStateOf(health.all.toMap()) }
    DisposableEffect(health) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ ->
            healthData = prefs.all.toMap()
        }
        health.registerOnSharedPreferenceChangeListener(listener)
        onDispose { health.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var preview by remember { mutableStateOf<BoundReminderSyncSession.Preview?>(null) }
    var previewConfig by remember { mutableStateOf<SyncConfig?>(null) }
    var migration by remember { mutableStateOf<SyncConfig?>(null) }
    var detachSpace by remember { mutableStateOf<String?>(null) }
    var providerDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        connected = runCatching { cloud.connected() }.getOrDefault(false)
        connectionRead = true
    }
    // Avoid flashing the saved username and folder before Room returns the binding.
    if (!connectionRead) {
        Text("Загружаем настройки…", modifier = Modifier.padding(horizontal = HubSpacing.page))
        return
    }

    fun configOrNull(): SyncConfig? = runCatching {
        val saved = existing
        val sameTarget = saved != null && saved.provider == provider &&
            saved.folder == folder.trim() &&
            saved.username == (if (provider == SyncProvider.YANDEX) "yandex" else username.trim())
        val value = password.ifBlank { if (sameTarget) saved!!.password else "" }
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
    }.onFailure { success = false; message = if (provider == SyncProvider.MAIL && folder.contains("://")) "Укажите только имя папки Mail.ru" else "Проверьте параметры подключения." }.getOrNull()

    fun synchronizeNow(config: SyncConfig, confirmed: Boolean = false) {
        busy = true
        success = false; message = null; messageAttempt = null
        scope.launch {
            try {
                if (!confirmed && cloud.requiresMigration(config)) {
                    migration = config
                    return@launch
                }
                val result = cloud.synchronize(config, rememberBinding = true, migrate = confirmed)
                activateBoundSync()
                existing = config
                password = ""
                if (result.morePending) ReminderSyncJob.schedulePending(context)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Exchange errors are already reflected above the button.
                if (health.getString(SyncHealth.LAST_RESULT, "") != "error")
                    message = dev.mishakov.pockethub.sync.syncErrorMessage(error)
            } finally {
                busy = false
            }
        }
    }

    migration?.let { config ->
        AlertDialog(
            onDismissRequest = { migration = null },
            title = { Text("Перейти на новый формат синхронизации?") },
            text = { Text("Сначала сохраните резервные копии на всех устройствах и остановите синхронизацию в старых версиях. " +
                "PocketHub прочитает прежние данные и создаст новую папку reminders-v2. Старые файлы останутся в облаке. " +
                "После перехода используйте только обновлённые версии AppShelf и PocketHub.") },
            confirmButton = { TextButton(onClick = {
                migration = null
                synchronizeNow(config, confirmed = true)
            }) { Text("Готово, перейти") } },
            dismissButton = { TextButton(onClick = { migration = null }) { Text("Отмена") } }
        )
    }

    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
            Text("Синхронизация напоминаний", style = MaterialTheme.typography.titleMedium)
            if (!connected) Text(
                "Перед первым объединением будет показан предварительный просмотр без изменения данных.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (connected) {
                val pending by remember(database) { database.syncDao().observeOutboxSize() }.collectAsState(0L)
                val conflicts by remember(database) { database.syncDao().observeConflicts() }.collectAsState(emptyList())
                SyncStatus(healthData, pending, conflicts.size)
                Button(
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("sync-now"),
                    onClick = {
                        val config = configOrNull() ?: return@Button
                        synchronizeNow(config)
                    }
                ) { Text("Синхронизировать сейчас") }
                if (messageAttempt == null || messageAttempt == (healthData[SyncHealth.ATTEMPT] ?: 0L)) {
                    SyncFeedback(busy, message, success)
                }
            }

            SyncConflictEntry(database, cloud, busyState, onResult = { ok, text ->
                success = ok
                messageAttempt = health.getLong(SyncHealth.ATTEMPT, 0L)
                message = text
            }) { count, historical, open ->
                Text(
                    if (historical > 0) "Прежние срабатывания требуют проверки: $historical." +
                        (if (count > historical) " Другие конфликты: ${count-historical}." else "")
                    else "Конфликты действий: $count. Напоминания не изменены.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("sync-conflict-count")
                )
                TextButton(
                    modifier = Modifier.testTag("sync-conflict-open"),
                    enabled = !busy,
                    onClick = open
                ) { Text(if (historical > 0) "Подробнее" else "Разрешить конфликты") }
            }

            if (connected) {
                val auto = healthData[SyncHealth.AUTO] as? Boolean ?: true
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Автосинхронизация", modifier = Modifier.weight(1f))
                    Switch(checked = auto, enabled = !busy,
                        modifier = Modifier.testTag("sync-auto").semantics { contentDescription = "Автосинхронизация" },
                        onCheckedChange = { ReminderSyncJob.setEnabled(context, it) })
                }
            }
        }
    }

    // Only collapse credentials after a durable binding exists. A device with
    // missing credentials must still be able to supply them and recover.
    SyncDetailsCard(
        title = if (connected) "Подключение" else "Подключить облако",
        subtitle = provider.title,
        tag = "sync-config-toggle",
        alwaysOpen = !connected || existing == null
    ) {
        if (!connected || existing == null) {
            Text(
                "Для WebDAV укажите HTTPS-адрес папки. Для Яндекс Диска и Облака Mail.ru укажите папку. " +
                    "Пароль хранится в Android Keystore.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        TextButton(
            onClick = { providerDialog = true },
            modifier = Modifier.testTag("sync-provider"),
            enabled = (!connected || existing == null) && !busy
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
            enabled = (!connected || existing == null) && !busy,
            modifier = Modifier.fillMaxWidth().testTag("sync-folder")
        )
        if (provider != SyncProvider.YANDEX) {
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("Логин WebDAV") },
                singleLine = true,
                enabled = (!connected || existing == null) && !busy,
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
            enabled = (!connected || existing == null) && !busy,
            modifier = Modifier.fillMaxWidth().testTag("sync-password")
        )

        if (connected) {
            TextButton(enabled = !busy, modifier = Modifier.testTag("sync-detach"), onClick = {
                scope.launch { detachSpace = cloud.connectionId() }
            }) { Text("Отключить или сменить облако") }
        } else {
            SyncFeedback(busy, message, success)
            Button(
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("sync-preview"),
                onClick = {
                    val config = configOrNull() ?: return@Button
                    busy = true
                    success = false; message = null; messageAttempt = null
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
        }
    }

    if (connected) {
        InboxTransitionPanel(database, cloud, busy)
    }

    if (connected) {
        val errors = (healthData[SyncHealth.ERRORS] as? String).orEmpty()
        SyncDetailsCard(
            title = "Диагностика",
            subtitle = if (healthData[SyncHealth.ERROR_AT] == null) "Журнал операций" else
                "Последняя ошибка · " + SyncHealth.time(healthData[SyncHealth.ERROR_AT] as? Long ?: 0L),
            tag = "sync-diagnostics-toggle"
        ) {
            SyncOperations(healthData, showDelivery)
            val background = SyncHealth.time(healthData[SyncHealth.BACKGROUND] as? Long ?: 0L)
            val backgroundOk = SyncHealth.time(healthData[SyncHealth.BACKGROUND_OK] as? Long ?: 0L)
            Text("Запуск задания Android: $background\nУспешный обмен заданием: $backgroundOk",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("sync-background-times"))
            TextButton(onClick = { showDelivery = true }, modifier = Modifier.testTag("sync-delivery-report")) {
                Text("Напоминания и списки · журнал")
            }
            if (errors.isNotBlank()) {
                Text("История ошибок", style = MaterialTheme.typography.titleSmall)
                Text(errors, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    detachSpace?.let { expected ->
        AlertDialog(
            onDismissRequest = { detachSpace = null },
            title = { Text("Отключить облако?") },
            text = { Text("Данные входа будут удалены с телефона. Напоминания и файлы в облаке сохранятся. Для смены папки потребуется новое объединение.") },
            dismissButton = { TextButton(onClick = { detachSpace = null }) { Text("Отмена") } },
            confirmButton = {
                TextButton(modifier = Modifier.testTag("sync-detach-confirm"), onClick = {
                    detachSpace = null
                    busy = true
                    success = false
                    scope.launch {
                        try {
                            if (!cloud.disconnect(expected)) {
                                message = "Сначала отправьте накопленные изменения."
                            } else {
                                connected = false
                                existing = null
                                previewConfig = null
                                preview = null
                                password = ""
                                folder = ""
                                username = ""
                                success = true
                                message = "Облако отключено. Напоминания сохранены."
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { message = "Не удалось отключить облако. Проверьте подключение." }
                        finally { busy = false }
                    }
                }) { Text("Отключить") }
            }
        )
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
            onDismissRequest = { preview = null; previewConfig = null },
            title = { Text("Первая синхронизация") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Будет добавлено на этом устройстве: ${prepared.merge.remindersToDownload}")
                    Text("Будет отправлено в облако: ${prepared.merge.remindersToUpload}")
                    Text("Конфликтов: ${prepared.merge.conflicts.size}")
                    if (prepared.importingLegacy) {
                        Text("В облаке есть данные прежней версии. Перед объединением сохраните копии на всех устройствах " +
                            "и остановите обмен в старых версиях. Прежние файлы останутся в облаке.")
                    }
                    if (prepared.merge.heldDeletionCount > 0) {
                        Text("Приостановлено удалений: ${prepared.merge.heldDeletionCount}. Они останутся на телефоне для проверки.")
                    }
                    if (prepared.merge.conflicts.isNotEmpty()) {
                        Text("Объединение заблокировано. Разрешите конфликты вручную.")
                    }
                    if (prepared.merge.occurrencesToDownload + prepared.merge.occurrencesToUpload > 0) {
                        Text("Переносы, пропуски и отметки о выполнении: " +
                            "получить — ${prepared.merge.occurrencesToDownload}, отправить — ${prepared.merge.occurrencesToUpload}.")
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
                        success = false; message = null; messageAttempt = null
                        scope.launch {
                            try {
                                val initial = cloud.confirmFirstSync(prepared)
                                // The cloud connection is durable at this point.
                                // A later network failure must not return the panel
                                // to the unconfirmed first-sync state.
                                connected = true
                                val config = requireNotNull(previewConfig)
                                source.save(config)
                                existing = config
                                password = ""
                                activateBoundSync()
                                if (initial.morePending) ReminderSyncJob.schedulePending(context)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                val binding = database.syncDao().connection()
                                connected = binding != null
                                if (binding != null && existing == null && prepared.confirmedSpaceId == binding.spaceId) {
                                    previewConfig?.let { config ->
                                        runCatching { source.save(config) }.onSuccess {
                                            existing = config
                                            password = ""
                                            activateBoundSync()
                                            if (SyncPanelTestHooks.storeFactory == null)
                                                ReminderSyncJob.schedulePending(context)
                                        }
                                    }
                                }
                                val reason = dev.mishakov.pockethub.sync.syncErrorMessage(error)
                                messageAttempt = if (connected) health.getLong(SyncHealth.ATTEMPT, 0L) else null
                                message = if (connected) "Облако подключено, обмен не завершён: $reason"
                                    else "Объединение не выполнено: $reason"
                            } finally {
                                previewConfig = null
                                busy = false
                            }
                        }
                    }
                ) { Text("Подключить и объединить") }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.testTag("sync-cancel"),
                    onClick = { preview = null; previewConfig = null }
                ) { Text("Отмена") }
            }
        )
    }
}

@Composable
private fun SyncFeedback(busy: Boolean, message: String?, success: Boolean) {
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
            style = MaterialTheme.typography.bodySmall, color = if (success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun SyncDetailsCard(
    title: String,
    subtitle: String,
    tag: String,
    alwaysOpen: Boolean = false,
    content: @Composable () -> Unit
) {
    var expanded by rememberSaveable(alwaysOpen) { mutableStateOf(false) }
    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
            if (alwaysOpen) {
                Text(title, style = MaterialTheme.typography.titleMedium)
            } else {
                Row(
                    Modifier.fillMaxWidth().testTag(tag)
                        .semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
                        .clickable(role = Role.Button, onClickLabel = if (expanded) "Свернуть" else "Развернуть") {
                            expanded = !expanded
                        }.heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.titleMedium)
                        Text(subtitle, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlineIcon(if (expanded) HubIcon.UP else HubIcon.DOWN, color = MaterialTheme.colorScheme.primary)
                }
            }
            if (alwaysOpen || expanded) content()
        }
    }
}

@Composable
private fun InboxTransitionPanel(database: ReminderDatabase,
    cloud: dev.mishakov.pockethub.sync.ReminderCloudSync, parentBusy: Boolean) {
    val scope = rememberCoroutineScope()
    val state by database.syncDao().observeInboxBindingGate().collectAsState(initial = null)
    val local = InboxLocalState.decode(state?.payload)
    var status by remember { mutableStateOf<InboxStatus?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<InboxCommand?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val enabled = !busy && !parentBusy
    fun run(command: InboxCommand) {
        busy = true
        message = null
        scope.launch {
            try { status = cloud.inboxCommand(command) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { message = dev.mishakov.pockethub.sync.syncErrorMessage(error) }
            finally { busy = false }
        }
    }
    InboxTransitionCard(local, status, enabled, message, ::run) { confirm = it }
    confirm?.let { command ->
        AlertDialog(onDismissRequest = { confirm = null },
            title = { Text("Переход формата напоминаний") },
            text = { Text(when (command) {
                InboxCommand.PREPARE -> "Подтвердите, что резервные копии созданы, все установки (включая офлайн-устройства) обновлены и старые версии больше не работают. После подготовки старые версии не смогут безопасно обмениваться данными. Их локальные уведомления невозможно отменить удалённо."
                InboxCommand.READY -> "Убедитесь, что очередь отправлена и конфликты разрешены. Изменения будут временно заблокированы до активации или отзыва готовности."
                InboxCommand.RECOVER -> "После обновления всех устройств проверим, сохранились ли точные изменения старой версии в актуальном облачном формате. Без подтверждения обмен не возобновится. Ничего не удаляем и не перезаписываем автоматически."
                else -> "Подтвердите, что все установки обновлены и готовы, старые версии больше не используются. После активации возврат к старому формату облачного обмена невозможен."
            }) },
            confirmButton = { TextButton(onClick = { confirm = null; run(command) }) { Text("Подтвердить") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Отмена") } })
    }
}

@Composable
internal fun InboxTransitionCard(local: InboxLocalState, status: InboxStatus?, enabled: Boolean,
    message: String?, run: (InboxCommand) -> Unit, confirm: (InboxCommand) -> Unit) {
    val healthyActive = local.active != null && !local.blocked && !local.withdrawing && local.stale.isEmpty()
    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(Modifier.fillMaxWidth().testTag("inbox-compatibility-card").padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
            Text("Совместимость напоминаний без срока", style = MaterialTheme.typography.titleSmall)
            Text(when {
                local.stale.isNotEmpty() -> "Обнаружено устройство со старой версией. Обновите его. Обмен временно приостановлен, данные и очередь сохранены."
                local.blocked -> "Обнаружено несовместимое состояние. Обмен приостановлен; данные и очередь сохранены."
                local.withdrawing -> "Проверяем отзыв готовности. Дождитесь завершения обмена."
                local.active != null -> "Новый формат активирован."
                local.prepared != null -> "Подготовка устройств. После готовности изменения временно недоступны."
                else -> "Для облачных напоминаний без срока требуется согласованный переход всех устройств."
            }, style = MaterialTheme.typography.bodySmall)
            if (!healthyActive) status?.let {
                Text("Устройств: ${it.devices}; готовы: ${it.readyDevices}; локально ожидают: ${it.held}",
                    style = MaterialTheme.typography.bodySmall)
                for (device in it.known) Text("${device.label}: ${device.state}",
                    style = MaterialTheme.typography.bodySmall)
                Text("Очередь: ${it.pending}; конфликты: ${it.conflicts}" +
                    if (it.unfinished) "; есть незавершённая отправка" else "",
                    style = MaterialTheme.typography.bodySmall)
                if (it.backupVerified) Text("Проверенная резервная копия сохранена.",
                    style = MaterialTheme.typography.bodySmall)
            }
            if (!healthyActive) TextButton(enabled = enabled, onClick = { run(InboxCommand.CHECK) }) {
                Text(if (local.active != null) "Проверить совместимость" else "Проверить готовность")
            }
            if (local.stale.isNotEmpty()) TextButton(enabled = enabled, onClick = { confirm(InboxCommand.RECOVER) }) {
                Text("Проверить восстановление")
            }
            if (local.active == null && local.prepared == null && !local.blocked) {
                TextButton(enabled = enabled, onClick = { confirm(InboxCommand.PREPARE) }) { Text("Начать подготовку") }
            } else if (local.active == null && !local.blocked) {
                if (local.readyIntent) TextButton(enabled = enabled, onClick = { run(InboxCommand.WITHDRAW) }) { Text("Отозвать готовность") }
                else TextButton(enabled = enabled, onClick = { confirm(InboxCommand.READY) }) { Text("Подтвердить готовность") }
                if (status?.leader == true && status?.allReady == true)
                    TextButton(enabled = enabled, onClick = { confirm(InboxCommand.ACTIVATE) }) { Text("Активировать новый формат") }
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

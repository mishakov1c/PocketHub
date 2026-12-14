package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.Switch
import androidx.compose.runtime.DisposableEffect
import dev.mishakov.pockethub.sync.SyncHealth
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.BoundReminderSyncSession
import dev.mishakov.pockethub.sync.ConflictKind
import dev.mishakov.pockethub.sync.ConflictOutcome
import dev.mishakov.pockethub.sync.ReminderCloudSync
import dev.mishakov.pockethub.sync.SeriesConflictCodec
import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncConflictView
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.sync.loadSyncConflictViews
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
    var existing by remember(source) { mutableStateOf(runCatching { source.load() }.getOrNull()) }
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
    var success by rememberSaveable { mutableStateOf(false) }
    val health = remember(context) { SyncHealth.prefs(context) }
    var healthData by remember(health) { mutableStateOf(health.all.toMap()) }
    var showErrors by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(health) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ ->
            healthData = prefs.all.toMap()
        }
        health.registerOnSharedPreferenceChangeListener(listener)
        onDispose { health.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var preview by remember { mutableStateOf<BoundReminderSyncSession.Preview?>(null) }
    var previewConfig by remember { mutableStateOf<SyncConfig?>(null) }
    var detachSpace by remember { mutableStateOf<String?>(null) }
    var providerDialog by remember { mutableStateOf(false) }
    var conflicts by remember { mutableStateOf<List<SyncConflictView>>(emptyList()) }
    var showConflictList by remember { mutableStateOf(false) }
    var activeConflict by remember { mutableStateOf<SyncConflictView?>(null) }

    fun reloadConflicts() { scope.launch { conflicts = runCatching { loadSyncConflictViews(database) }.getOrDefault(emptyList()) } }

    LaunchedEffect(Unit) { conflicts = runCatching { loadSyncConflictViews(database) }.getOrDefault(emptyList()) }

    LaunchedEffect(Unit) { connected = runCatching { cloud.connected() }.getOrDefault(false) }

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

    fun resolveConflict(keepLocal: Boolean) {
        val conflict = activeConflict ?: return
        busy = true; success = false; message = null
        scope.launch {
            try {
                val result = if (conflict.kind == ConflictKind.SERIES) {
                    cloud.resolveSeriesConflict(
                        conflict.recordId, keepLocal, requireNotNull(conflict.series)
                    )
                } else {
                    cloud.resolveConflict(
                        conflict.recordId, keepLocal, requireNotNull(conflict.snapshot).expectation
                    )
                }
                val refreshed = runCatching { loadSyncConflictViews(database) }.getOrDefault(emptyList())
                conflicts = refreshed
                when (result.outcome) {
                    ConflictOutcome.RESOLVED -> {
                        success = result.pass?.conflicts == 0
                        message = when {
                            keepLocal && conflict.series?.kind == SeriesConflictCodec.DELETE ->
                                "Напоминание сохранено только на этом устройстве. "
                            keepLocal -> "Ваш вариант сохранён. "
                            else -> "Принят облачный вариант. "
                        } +
                            "Получено: ${result.pass?.applied ?: 0}, отправлено: ${result.pass?.uploaded ?: 0}."
                        activeConflict = null
                    }
                    ConflictOutcome.STALE, ConflictOutcome.MISSING -> {
                        success = false
                        message = "Запись изменилась. Показан актуальный конфликт."
                        activeConflict = refreshed.firstOrNull {
                            it.kind == conflict.kind && it.recordId == conflict.recordId
                        }
                    }
                    ConflictOutcome.UNSUPPORTED -> {
                        success = false
                        message = "Срабатывание больше не входит в расписание. Примите облачный вариант."
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                success = false
                message = "Не удалось разрешить конфликт: ${dev.mishakov.pockethub.sync.syncErrorMessage(error)}"
                conflicts = runCatching { loadSyncConflictViews(database) }.getOrDefault(emptyList())
            } finally {
                busy = false
            }
        }
    }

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
                if (connected) "Облако подключено. Ручной обмен доступен всегда."
                else "Перед первым объединением будет показан предварительный просмотр без изменения данных.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (conflicts.isNotEmpty()) {
                Text(
                    "Конфликты действий: ${conflicts.size}. Напоминания не изменены.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("sync-conflict-count")
                )
                TextButton(
                    modifier = Modifier.testTag("sync-conflict-open"),
                    enabled = !busy,
                    onClick = {
                        if (conflicts.size == 1) activeConflict = conflicts.single()
                        else showConflictList = true
                    }
                ) { Text("Разрешить конфликты") }
            }

            if (connected) {
                TextButton(enabled = !busy, modifier = Modifier.testTag("sync-detach"), onClick = {
                    scope.launch { detachSpace = cloud.connectionId() }
                }) { Text("Отключить или сменить облако") }
                val auto = healthData[SyncHealth.AUTO] as? Boolean ?: true
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Автосинхронизация", modifier = Modifier.weight(1f))
                    Switch(checked = auto, enabled = !busy, modifier = Modifier.testTag("sync-auto"),
                        onCheckedChange = { ReminderSyncJob.setEnabled(context, it) })
                }
                val last = SyncHealth.time(healthData[SyncHealth.LAST] as? Long ?: 0L)
                val background = SyncHealth.time(healthData[SyncHealth.BACKGROUND] as? Long ?: 0L)
                val backgroundOk = SyncHealth.time(healthData[SyncHealth.BACKGROUND_OK] as? Long ?: 0L)
                val status = (healthData[SyncHealth.STATUS] as? String).orEmpty().let {
                    if (it == "Обмен…" && !SyncHealth.running) "Обмен прерван" else it
                }
                Text("Последний успешный обмен: $last\nПоследний запуск в фоне: $background\nПоследний успех в фоне: $backgroundOk",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("sync-times"))
                if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall)
                val errors = (healthData[SyncHealth.ERRORS] as? String).orEmpty()
                if (errors.isNotBlank()) {
                    TextButton(onClick = { showErrors = !showErrors }) {
                        Text(if (showErrors) "Скрыть ошибки" else "Последние ошибки")
                    }
                    if (showErrors) Text(errors, style = MaterialTheme.typography.bodySmall)
                }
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

            Row(horizontalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
                if (!connected) {
                    Button(
                        enabled = !busy,
                        modifier = Modifier.testTag("sync-preview"),
                        onClick = {
                            val config = configOrNull() ?: return@Button
                            busy = true
                            success = false; message = null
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
                            success = false; message = null
                            scope.launch {
                                try {
                                    val result = cloud.synchronize(config)
                                    source.save(config)
                                    existing = config
                                    password = ""
                                    success = result.conflicts == 0
                                    message = if (!success) "Конфликт действий: ${result.conflicts}. Изменения на телефоне сохранены, но не отправлены."
                                        else "Синхронизировано. Получено: ${result.applied}, отправлено: ${result.uploaded}."
                                    if (result.morePending) message = (message ?: "") + " Остались неотправленные изменения."
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    message = "Синхронизация не выполнена: ${dev.mishakov.pockethub.sync.syncErrorMessage(error)}"
                                } finally {
                                    busy = false
                                    reloadConflicts()
                                }
                            }
                        }
                    ) { Text("Синхронизировать сейчас") }
                }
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
                        finally { busy = false; reloadConflicts() }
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
                        success = false; message = null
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
                                if (SyncPanelTestHooks.storeFactory == null) {
                                    (context.applicationContext as? dev.mishakov.pockethub.HubApplication)?.startSyncObserver()
                                    dev.mishakov.pockethub.sync.ReminderSyncJob.schedulePeriodic(context)
                                }
                                val followUp = cloud.synchronize(config)
                                success = followUp.conflicts == 0
                                message = if (!success) "Облако подключено. Конфликт действий: ${followUp.conflicts}. Местные изменения сохранены."
                                    else "Облако подключено. Получено: ${initial.applied + followUp.applied}, отправлено: ${initial.uploaded + followUp.uploaded}." +
                                    if (followUp.morePending) " Остались неотправленные изменения." else ""
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                val binding = database.syncDao().connection()
                                connected = binding != null
                                if (binding != null && existing == null && prepared.confirmedSpaceId == binding.spaceId) {
                                    previewConfig?.let { config ->
                                        runCatching { source.save(config) }.onSuccess { existing = config; password = "" }
                                    }
                                }
                                val reason = dev.mishakov.pockethub.sync.syncErrorMessage(error)
                                message = if (connected) "Облако подключено, обмен не завершён: $reason"
                                    else "Объединение не выполнено: $reason"
                            } finally {
                                previewConfig = null
                                busy = false
                                reloadConflicts()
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
    if (showConflictList) {
        AlertDialog(
            onDismissRequest = { showConflictList = false },
            title = { Text("Выберите конфликт") },
            text = {
                LazyColumn(Modifier.fillMaxWidth()) {
                    items(conflicts, key = { "${it.kind}:${it.recordId}" }) { item ->
                        TextButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                activeConflict = item
                                showConflictList = false
                            }
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(item.title, style = MaterialTheme.typography.titleSmall)
                                Text(item.original, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showConflictList = false }) { Text("Закрыть") }
            }
        )
    }
    activeConflict?.let { conflict ->
        val deletion = conflict.series?.kind == SeriesConflictCodec.DELETE
        AlertDialog(
            onDismissRequest = { if (!busy) activeConflict = null },
            title = { Text(if (conflict.kind == ConflictKind.SERIES) "Конфликт напоминания" else "Конфликт действий") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(conflict.title, style = MaterialTheme.typography.titleSmall)
                    Text(conflict.original)
                    Text("На этом устройстве: ${conflict.local} · изменено ${conflict.localChanged}")
                    Text("В облаке: ${conflict.remote} · изменено ${conflict.remoteChanged}")
                    Text("Другое устройство: ${conflict.device}")
                    Text("Обнаружено: ${conflict.detected}", style = MaterialTheme.typography.bodySmall)
                    Text(conflict.consequence, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    modifier = Modifier.testTag("sync-conflict-keep"),
                    onClick = { resolveConflict(keepLocal = true) }
                ) { Text(if (deletion) "Оставить здесь" else "Оставить мой вариант") }
            },
            dismissButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(
                        enabled = !busy,
                        modifier = Modifier.testTag("sync-conflict-accept"),
                        onClick = { resolveConflict(keepLocal = false) }
                    ) { Text(if (deletion) "Принять удаление" else "Принять облачный вариант") }
                    TextButton(enabled = !busy, onClick = { activeConflict = null }) {
                        Text("Решить позже")
                    }
                }
            }
        )
    }
}

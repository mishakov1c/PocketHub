package dev.mishakov.pockethub.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mishakov.pockethub.R
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.observeSyncConflictViews
import dev.mishakov.pockethub.ui.home.syncConflictLabel
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubDivider
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubIconTile
import dev.mishakov.pockethub.ui.theme.HubPreferenceRow
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import dev.mishakov.pockethub.update.UpdateController
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.data.timer.TimerVolumeChannel
import dev.mishakov.pockethub.timers.TimerAudio
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private enum class SettingsSection(val tag: String, val title: String, val subtitle: String, val icon: HubIcon) {
    REMINDERS("reminders", "Напоминания", "Уведомления и откладывание", HubIcon.BELL),
    SYNC("sync", "Синхронизация", "Облако и конфликты", HubIcon.REPEAT),
    TIMERS("timers", "Таймеры", "Включение и звук", HubIcon.TIMER),
    WORKOUT("workout", "Дневник тренировок", "Включение и хранение записей", HubIcon.DUMBBELL),
    WALLET("wallet", "Кошелёк", "Карты со штрихкодами и QR", HubIcon.WALLET),
    SHOPPING("shopping", "Списки", "Личные списки", HubIcon.BASKET),
    MEDIA_PC("media-pc", "Медиа ПК", "Управление проигрывателем с часов", HubIcon.PLAY),
    ABOUT("about", "О приложении", "Обновления и перенос данных", HubIcon.INFO)
}

@Composable
internal fun SettingsScreen(
    onBack: () -> Unit,
    scheduler: ReminderScheduler,
    versionName: String,
    updates: UpdateController?,
    permissionRevision: Int,
    timersEnabled: Boolean,
    activeTimerCount: Int,
    onTimersEnabledChange: (Boolean) -> Unit,
    onDataRestored: () -> Unit,
    openSync: Boolean = false
) {
    var section by rememberSaveable(openSync) { mutableStateOf<SettingsSection?>(if (openSync) SettingsSection.SYNC else null) }
    val menuScroll = rememberScrollState()
    fun back() {
        if (section == null) onBack() else section = null
    }
    BackHandler(enabled = section != null) { back() }

    Scaffold { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            val heading = if (section == SettingsSection.SHOPPING) stringResource(R.string.shopping_title)
                else section?.title ?: "Настройки"
            HubHeader(heading, onBack = ::back)
            // Keep the header accessible and avoid inheriting another section's scroll position.
            key(section) {
                val scroll = if (section == null) menuScroll else rememberScrollState()
                Column(
                    Modifier.fillMaxWidth().verticalScroll(scroll).padding(top = HubSpacing.gap, bottom = HubSpacing.page),
                    verticalArrangement = Arrangement.spacedBy(HubSpacing.card)
                ) {
                    when (section) {
                        null -> SettingsMenu { section = it }
                        SettingsSection.REMINDERS -> ReminderSettingsPanel(scheduler, permissionRevision)
                        SettingsSection.SYNC -> SyncPanel(scheduler)
                        SettingsSection.TIMERS -> TimerSettings(timersEnabled, activeTimerCount, onTimersEnabledChange)
                        SettingsSection.WORKOUT -> WorkoutSettings()
                        SettingsSection.WALLET -> WalletSettings()
                        SettingsSection.SHOPPING -> ShoppingSettings()
                        SettingsSection.MEDIA_PC -> dev.mishakov.pockethub.mediapc.MediaPcSettings()
                        SettingsSection.ABOUT -> {
                            UpdatePanel(updates, versionName, permissionRevision)
                            BackupPanel(onDataRestored)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsMenu(onOpen: (SettingsSection) -> Unit) {
    val context = LocalContext.current
    val database = remember(context) { ReminderDatabase.getInstance(context) }
    val conflicts by remember(database) { observeSyncConflictViews(database).map { it.size } }
        .collectAsStateWithLifecycle(initialValue = 0)
    val provider by produceState<String?>(null, database, context) {
        // A successful preview can save credentials even if the user cancels the merge.
        // Only a confirmed binding identifies the active provider.
        if (database.syncDao().connection() != null) {
            value = runCatching { AndroidSyncConfigSource(context).savedProvider()?.title }.getOrNull()
        }
    }
    val syncSubtitle = when {
        conflicts > 0 -> listOfNotNull(provider, syncConflictLabel(conflicts, compact = true)).joinToString(" · ")
        else -> provider ?: SettingsSection.SYNC.subtitle
    }

    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page).testTag("settings-menu")) {
        Column {
            SettingsSection.entries.forEachIndexed { index, item ->
                if (index > 0) HubDivider()
                Row(
                    Modifier.fillMaxWidth().testTag("settings-${item.tag}")
                        .clickable(role = Role.Button) { onOpen(item) }
                        .heightIn(min = 72.dp).padding(horizontal = HubSpacing.card, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HubIconTile(item.icon)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val shopping = item == SettingsSection.SHOPPING
                        Text(if (shopping) stringResource(R.string.shopping_title) else item.title,
                            style = MaterialTheme.typography.titleMedium)
                        val sync = item == SettingsSection.SYNC
                        Text(
                            if (sync) syncSubtitle else if (shopping) stringResource(R.string.shopping_subtitle) else item.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (sync && conflicts > 0) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlineIcon(HubIcon.CHEVRON, size = 20.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun WorkoutSettings() {
    val context = LocalContext.current
    val module = PocketHubModule.WORKOUT
    var enabled by remember(context) { mutableStateOf(PocketHubModule.isEnabled(context, module)) }
    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
            Row(
                Modifier.fillMaxWidth().testTag("settings-workout-enabled")
                    .toggleable(value = enabled, role = Role.Switch) { value ->
                        PocketHubModule.setEnabled(context, module, value)
                        enabled = PocketHubModule.isEnabled(context, module)
                    }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Показывать на главной", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = enabled, onCheckedChange = null)
            }
            Text("При отключении дневника записи сохранятся.", style = MaterialTheme.typography.bodyMedium)
            Text(
                "По умолчанию записи остаются на телефоне. Для синхронизации нажмите значок облака в дневнике и выберите «Настройки облака». В резервную копию напоминаний тренировки не входят.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ShoppingSettings() {
    val context = LocalContext.current
    val module = PocketHubModule.SHOPPING
    var enabled by remember(context) { mutableStateOf(PocketHubModule.isEnabled(context, module)) }
    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
            Row(
                Modifier.fillMaxWidth().testTag("settings-shopping-enabled")
                    .toggleable(value = enabled, role = Role.Switch) { value ->
                        PocketHubModule.setEnabled(context, module, value)
                        enabled = PocketHubModule.isEnabled(context, module)
                    }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.shopping_enable), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = enabled, onCheckedChange = null)
            }
            Text(stringResource(R.string.shopping_private), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun WalletSettings() {
    val context = LocalContext.current
    val module = PocketHubModule.WALLET
    var enabled by remember(context) { mutableStateOf(PocketHubModule.isEnabled(context, module)) }
    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
            Row(
                Modifier.fillMaxWidth().testTag("settings-wallet-enabled")
                    .toggleable(value = enabled, role = Role.Switch) { value ->
                        PocketHubModule.setEnabled(context, module, value)
                        enabled = PocketHubModule.isEnabled(context, module)
                    }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Показывать на главной", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = enabled, onCheckedChange = null)
            }
            Text("При отключении кошелька карты сохранятся.", style = MaterialTheme.typography.bodyMedium)
            Text(
                "По умолчанию карты остаются на телефоне. Обмен включается отдельно: «Кошелёк» → «Синхронизация». " +
                    "В резервную копию напоминаний карты не входят.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TimerSettings(
    timersEnabled: Boolean,
    activeTimerCount: Int,
    onTimersEnabledChange: (Boolean) -> Unit
) {
    var confirmDisable by rememberSaveable { mutableStateOf(false) }
    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Включить таймеры", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (activeTimerCount > 0) "Активных таймеров: $activeTimerCount" else "Помодоро и Табата",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = timersEnabled,
                    modifier = Modifier.testTag("settings-timers-enabled")
                        .semantics { contentDescription = "Включить таймеры" },
                    onCheckedChange = { checked ->
                        if (!checked && activeTimerCount > 0) confirmDisable = true
                        else onTimersEnabledChange(checked)
                    }
                )
            }
            Text(
                "При отключении таймеры остановятся. Пресеты и настройки сохранятся.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    TimerVolumePreference()
    TabataVoicePreference()

    if (confirmDisable) {
        AlertDialog(
            onDismissRequest = { confirmDisable = false },
            title = { Text("Отключить таймеры?") },
            text = {
                Text(
                    "Активные таймеры будут остановлены, уведомления и будильники отменены. " +
                        "Пресеты и настройки сохранятся."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDisable = false
                    onTimersEnabledChange(false)
                }) { Text("Отключить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisable = false }) { Text("Отмена") }
            }
        )
    }
}

@Composable
private fun TimerVolumePreference() {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { TimerSignalStore.get(app) }
    val scope = rememberCoroutineScope()
    var channel by remember(store) { mutableStateOf(store.volumeChannel()) }
    var open by remember { mutableStateOf(false) }

    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        HubPreferenceRow(HubIcon.VOLUME, "Канал громкости таймеров", channel.title, { open = true },
            modifier = Modifier.testTag("timer-volume-channel"))
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Канал громкости таймеров") },
        text = {
            Column(Modifier.selectableGroup()) {
                TimerVolumeChannel.entries.forEach { option ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                            selected = channel == option, role = Role.RadioButton
                        ) {
                            store.setVolumeChannel(option)
                            channel = option
                            open = false
                            scope.launch(Dispatchers.IO) { runCatching { TimerAudio.preload(app) } }
                        },
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = channel == option, onClick = null)
                        Text(option.title)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Отмена") } }
    )
}


@Composable
private fun TabataVoicePreference() {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { TimerSignalStore.get(app) }
    var voice by remember(store) { mutableStateOf(store.tabataVoiceEnabled()) }
    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Row(Modifier.fillMaxWidth().padding(HubSpacing.card), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Голос Табаты: Дмитрий", style = MaterialTheme.typography.titleMedium)
                Text("По-русски говорит «Работа» или «Отдых» вместо сигнала. Действует только со звуком.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = voice, onCheckedChange = { store.setTabataVoiceEnabled(it); voice = it },
                modifier = Modifier.testTag("settings-tabata-voice")
                    .semantics { contentDescription = "Голос Табаты: Дмитрий" })
        }
    }
}

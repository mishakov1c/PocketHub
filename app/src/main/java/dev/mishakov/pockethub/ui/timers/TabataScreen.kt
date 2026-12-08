package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.timer.TabataPreset
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubDivider
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import kotlinx.coroutines.launch

private const val STANDARD_ID = "@standard"
private const val STANDARD_NAME = "Стандартная табата"
private const val NAME_LIMIT = 60

private enum class TabataField { PREPARE, WORK, REST, CYCLE_REST, ROUNDS, CYCLES, NAMES }

@Composable
fun TabataScreen(
    session: TimerSession?,
    presets: List<TabataPreset>,
    clock: LongState,
    onSavePreset: suspend (id: String?, name: String, config: TabataConfig) -> String?,
    onDeletePreset: suspend (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedId by remember { mutableStateOf(STANDARD_ID) }
    val selectedPreset = presets.firstOrNull { it.id == selectedId }
    var draft by remember(selectedId) { mutableStateOf(selectedPreset?.config ?: TabataConfig()) }
    var editing by remember { mutableStateOf<TabataField?>(null) }
    var presetDialogOpen by remember { mutableStateOf(false) }
    var saveAsOpen by remember { mutableStateOf(false) }
    var saveName by remember { mutableStateOf("") }
    var saveError by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<TabataPreset?>(null) }

    val activeConfig = (session?.config as? TimerConfig.Tabata)?.values
    val shown = activeConfig ?: draft
    val rounds = shown.rounds.coerceAtLeast(1)
    val cycles = shown.cycles.coerceAtLeast(1)
    val shownRound = (session?.round ?: 1).coerceIn(1, rounds)
    val shownCycle = (session?.cycle ?: 1).coerceIn(1, cycles)

    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
        verticalArrangement = Arrangement.spacedBy(HubSpacing.card)
    ) {
        TimerRing(
            kind = TimerKind.TABATA,
            session = session,
            clock = clock,
            idleRemainingMs = (if (draft.prepareSeconds > 0) draft.prepareSeconds else draft.workSeconds) * 1000L,
            idleTitle = if (draft.prepareSeconds > 0) "Подготовка" else "Работа",
            detail = "Раунд $shownRound/$rounds · Цикл $shownCycle/$cycles"
        )

        ExerciseLine(session, draft)

        TimerControls(
            kind = TimerKind.TABATA,
            session = session,
            onStart = {
                if (draft.isValid) TimerService.start(context, TimerConfig.Tabata(draft))
            },
            onToggle = { session?.let { toggleTimer(context, it) } },
            onReset = { session?.let { TimerService.reset(context, it.kind) } }
        )

        TimerSettingsCard {
            TimerSettingRow(
                icon = HubIcon.TIMER,
                title = "Работа",
                value = "${draft.workSeconds} с",
                onClick = { editing = TabataField.WORK }
            )
            HubDivider()
            TimerSettingRow(
                icon = HubIcon.COFFEE,
                title = "Отдых",
                value = "${draft.restSeconds} с",
                onClick = { editing = TabataField.REST }
            )
            HubDivider()
            TimerSettingRow(
                icon = HubIcon.REPEAT,
                title = "Раунды",
                value = draft.rounds.toString(),
                onClick = { editing = TabataField.ROUNDS }
            )
            HubDivider()
            TimerSettingRow(
                icon = HubIcon.REPEAT,
                title = "Циклы",
                value = draft.cycles.toString(),
                onClick = { editing = TabataField.CYCLES }
            )
            HubDivider()
            TimerSettingRow(
                icon = HubIcon.HOURGLASS,
                title = "Подготовка",
                value = "${draft.prepareSeconds} с",
                onClick = { editing = TabataField.PREPARE }
            )
            HubDivider()
            TimerSettingRow(
                icon = HubIcon.COFFEE,
                title = "Между циклами",
                value = "${draft.cycleRestSeconds} с",
                onClick = { editing = TabataField.CYCLE_REST }
            )
            HubDivider()
            TimerSettingRow(
                icon = HubIcon.BOOKMARK,
                title = "Пресет",
                value = selectedPreset?.name ?: STANDARD_NAME,
                onClick = { presetDialogOpen = true }
            )
            HubDivider()
            TimerSettingRow(
                icon = HubIcon.LIST,
                title = "Упражнения",
                value = namesSummary(draft.roundNames),
                onClick = { editing = TabataField.NAMES }
            )
            val changed = selectedPreset != null && selectedPreset.config != draft
            if (changed || selectedPreset == null) {
                OutlinedButton(
                    onClick = {
                        if (selectedPreset == null) {
                            saveName = ""
                            saveError = null
                            saveAsOpen = true
                        } else {
                            scope.launch {
                                onSavePreset(selectedPreset.id, selectedPreset.name, draft)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = HubSpacing.card, vertical = 4.dp)
                        .heightIn(min = 44.dp)
                ) {
                    Text(if (selectedPreset == null) "Сохранить как пресет…" else "Сохранить изменения в пресет")
                }
            }
            Text(
                if (session?.isActive == true) "Изменения применятся к следующему запуску" else "Параметры следующей тренировки",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = HubSpacing.card, vertical = 2.dp)
            )
        }
    }

    when (editing) {
        TabataField.PREPARE -> NumberSettingDialog(
            "Подготовка", draft.prepareSeconds, 0..3599, "с",
            onDismiss = { editing = null },
            onConfirm = { draft = draft.copy(prepareSeconds = it); editing = null }
        )
        TabataField.WORK -> NumberSettingDialog(
            "Работа", draft.workSeconds, 1..3599, "с",
            onDismiss = { editing = null },
            onConfirm = { draft = draft.copy(workSeconds = it); editing = null }
        )
        TabataField.REST -> NumberSettingDialog(
            "Отдых", draft.restSeconds, 1..3599, "с",
            onDismiss = { editing = null },
            onConfirm = { draft = draft.copy(restSeconds = it); editing = null }
        )
        TabataField.CYCLE_REST -> NumberSettingDialog(
            "Отдых между циклами", draft.cycleRestSeconds, 1..3599, "с",
            onDismiss = { editing = null },
            onConfirm = { draft = draft.copy(cycleRestSeconds = it); editing = null }
        )
        TabataField.ROUNDS -> NumberSettingDialog(
            "Раунды", draft.rounds, 1..64, "раундов",
            onDismiss = { editing = null },
            onConfirm = { draft = draft.copy(rounds = it); editing = null }
        )
        TabataField.CYCLES -> NumberSettingDialog(
            "Циклы", draft.cycles, 1..32, "циклов",
            onDismiss = { editing = null },
            onConfirm = { draft = draft.copy(cycles = it); editing = null }
        )
        TabataField.NAMES -> NamesSettingDialog(
            initial = draft.roundNames,
            onDismiss = { editing = null },
            onConfirm = { draft = draft.copy(roundNames = it); editing = null }
        )
        null -> Unit
    }

    if (presetDialogOpen) {
        AlertDialog(
            onDismissRequest = { presetDialogOpen = false },
            title = { Text("Пресет") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    PresetChoice(
                        name = STANDARD_NAME,
                        selected = selectedId == STANDARD_ID,
                        onClick = {
                            selectedId = STANDARD_ID
                            draft = TabataConfig()
                            presetDialogOpen = false
                        }
                    )
                    presets.forEach { preset ->
                        PresetChoice(
                            name = preset.name,
                            selected = selectedId == preset.id,
                            onClick = {
                                selectedId = preset.id
                                draft = preset.config
                                presetDialogOpen = false
                            }
                        )
                    }
                    if (selectedPreset != null) {
                        TextButton(
                            onClick = {
                                presetDialogOpen = false
                                deleting = selectedPreset
                            },
                            modifier = Modifier.padding(top = 4.dp)
                        ) {
                            OutlineIcon(HubIcon.DELETE, size = 18.dp, color = MaterialTheme.colorScheme.error)
                            Text(
                                "Удалить пресет",
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    presetDialogOpen = false
                    saveName = ""
                    saveError = null
                    saveAsOpen = true
                }) { Text("Сохранить как…") }
            },
            dismissButton = {
                TextButton(onClick = { presetDialogOpen = false }) { Text("Закрыть") }
            }
        )
    }

    if (saveAsOpen) {
        AlertDialog(
            onDismissRequest = { saveAsOpen = false },
            title = { Text("Новый пресет") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
                    OutlinedTextField(
                        value = saveName,
                        onValueChange = {
                            if (it.length <= NAME_LIMIT) saveName = it
                            saveError = null
                        },
                        label = { Text("Название") },
                        singleLine = true,
                        isError = saveError != null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (saveError != null) {
                        Text(saveError.orEmpty(), color = MaterialTheme.colorScheme.error)
                    } else {
                        Text(
                            "До $NAME_LIMIT символов. Настройки берутся из текущих значений.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val name = saveName.trim()
                    when {
                        name.isEmpty() -> saveError = "Введите название"
                        !draft.isValid -> saveError = "Проверьте интервалы и названия упражнений"
                        name.equals("@standard", ignoreCase = true) ||
                            name.equals(STANDARD_NAME, ignoreCase = true) -> saveError = "Это имя зарезервировано"
                        else -> {
                            saveAsOpen = false
                            scope.launch {
                                onSavePreset(null, name, draft)?.let { selectedId = it }
                            }
                        }
                    }
                }) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { saveAsOpen = false }) { Text("Отмена") } }
        )
    }

    deleting?.let { preset ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Удалить пресет?") },
            text = { Text("«${preset.name}» будет удалён. Запущенный таймер не изменится.") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    if (selectedId == preset.id) {
                        selectedId = STANDARD_ID
                        draft = TabataConfig()
                    }
                    scope.launch { onDeletePreset(preset.id) }
                }) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } }
        )
    }
}

@Composable
private fun ExerciseLine(session: TimerSession?, draft: TabataConfig) {
    val current = session?.currentLabel()
    val next = session?.nextLabel() ?: when {
        session == null -> draft.nameForWorkRound(1)
        session.phase == TimerPhase.WORK && session.round < draft.rounds -> draft.nameForWorkRound(session.round + 1)
        session.phase == TimerPhase.WORK && session.cycle < draft.cycles -> draft.nameForWorkRound(1)
        else -> null
    }
    if (current == null && next == null) return
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        current?.let {
            Text(
                it,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        next?.let {
            Text(
                "Далее: $it",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PresetChoice(name: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OutlineIcon(
            if (selected) HubIcon.CHECK else HubIcon.BOOKMARK,
            size = 20.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            name,
            modifier = Modifier.weight(1f).padding(start = 10.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun namesSummary(names: List<String>?): String = when {
    names.isNullOrEmpty() -> "Нет"
    names.size == 1 -> "1 название"
    names.size in 2..4 -> "${names.size} названия"
    else -> "${names.size} названий"
}

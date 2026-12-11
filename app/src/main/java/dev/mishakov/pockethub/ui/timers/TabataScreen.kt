package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mishakov.pockethub.data.timer.ExerciseNameSize
import dev.mishakov.pockethub.data.timer.STANDARD_TABATA_ID
import dev.mishakov.pockethub.data.timer.TabataPreset
import dev.mishakov.pockethub.data.timer.TabataSettings
import dev.mishakov.pockethub.data.timer.TabataSettingsStore
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubDivider
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import kotlinx.coroutines.launch

private const val STANDARD_NAME = "Стандартная табата"
private const val NAME_LIMIT = 60

private enum class TabataField { PREPARE, WORK, REST, CYCLE_REST, ROUNDS, CYCLES }

@Composable
internal fun TabataScreen(
    session: TimerSession?,
    presets: List<TabataPreset>,
    clock: LongState,
    scrollState: ScrollState,
    settings: TabataSettings,
    onSettingsChange: (TabataSettings) -> Unit,
    onOpenExercises: () -> Unit,
    onSavePreset: suspend (id: String?, name: String, config: TabataConfig) -> String?,
    onDeletePreset: suspend (String) -> Unit,
    wide: Boolean = false,
    landscape: Boolean = false
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val nameSizeStore = remember(context) { TabataSettingsStore(context) }
    var nameSize by remember(nameSizeStore) { mutableStateOf(nameSizeStore.nameSize()) }
    var choosingNameSize by rememberSaveable { mutableStateOf(false) }

    val selectedId = settings.presetId
    val selectedPreset = presets.firstOrNull { it.id == selectedId }
    val draft = settings.config
    val latestSettings by rememberUpdatedState(settings)
    fun updateDraft(config: TabataConfig) = onSettingsChange(settings.copy(config = config))
    var editing by remember { mutableStateOf<TabataField?>(null) }
    var pendingRoundCount by rememberSaveable { mutableStateOf<Int?>(null) }
    var presetDialogOpen by remember { mutableStateOf(false) }
    var saveAsOpen by remember { mutableStateOf(false) }
    var saveName by remember { mutableStateOf("") }
    var saveError by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<TabataPreset?>(null) }
    var settingsExpanded by rememberSaveable { mutableStateOf(true) }

    val activeConfig = (session?.config as? TimerConfig.Tabata)?.values
    val shown = activeConfig ?: draft
    val rounds = shown.rounds.coerceAtLeast(1)
    val cycles = shown.cycles.coerceAtLeast(1)
    val shownRound = (session?.round ?: 1).coerceIn(1, rounds)
    val shownCycle = (session?.cycle ?: 1).coerceIn(1, cycles)
    val nextExercise = session?.nextLabel()
    val active = session?.isActive == true
    LaunchedEffect(active, wide) { settingsExpanded = !active && !landscape }

    val ringBlock: @Composable () -> Unit = {
        TimerRing(
            kind = TimerKind.TABATA,
            session = session,
            clock = clock,
            idleRemainingMs = (if (draft.prepareSeconds > 0) draft.prepareSeconds else draft.workSeconds) * 1000L,
            idleTitle = if (draft.prepareSeconds > 0) "Подготовка" else "Работа",
            detail = "Раунд $shownRound/$rounds · Цикл $shownCycle/$cycles",
            exercise = if (wide) null else session?.currentLabel() ?: nextExercise,
            nextExercise = !wide && nextExercise != null,
            exerciseScale = nameSize.scale,
            wide = wide
        )
    }

    val controlsBlock: @Composable () -> Unit = {
        TimerControls(
            kind = TimerKind.TABATA,
            session = session,
            onStart = {
                if (draft.isValid) TimerService.start(context, TimerConfig.Tabata(draft))
            },
            onToggle = { session?.let { toggleTimer(context, it) } },
            onReset = { session?.let { TimerService.reset(context, it.kind) } },
            compact = landscape
        )
    }

    val settingsBlock: @Composable () -> Unit = {
        TabataSettingsBlock(
            draft = draft,
            selectedPreset = selectedPreset,
            active = active,
            onEdit = { editing = it },
            onOpenPreset = { presetDialogOpen = true },
            onOpenExercises = onOpenExercises,
            nameSize = nameSize,
            onChooseNameSize = { choosingNameSize = true },
            onSaveChanges = {
                selectedPreset?.let { preset ->
                    scope.launch { onSavePreset(preset.id, preset.name, draft) }
                }
            },
            onSaveAs = {
                saveName = ""
                saveError = null
                saveAsOpen = true
            },
            wrapInCard = !wide
        )
    }

    if (landscape) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = HubSpacing.page)) {
            val compact = maxHeight < 300.dp
            val nameHeight = (maxHeight * 0.34f).coerceIn(44.dp, 140.dp)
            Row(
                Modifier.fillMaxSize().testTag("tabata-landscape"),
                horizontalArrangement = Arrangement.spacedBy(HubSpacing.card),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.weight(0.46f).fillMaxHeight().testTag("timer-landscape-ring-panel").padding(vertical = 8.dp), contentAlignment = Alignment.Center) { ringBlock() }
                Column(
                    Modifier.weight(0.54f).verticalScroll(rememberScrollState()).testTag("timer-side-panel"),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else HubSpacing.gap)
                ) {
                    session?.let { WideExercisePanel(it, nameSize, nameHeight, compact, showUnnamed = true) }
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        controlsBlock()
                        CollapsibleSettingsCard(settingsExpanded, { settingsExpanded = it }) { settingsBlock() }
                    }
                }
            }
        }
    } else if (wide) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
            horizontalArrangement = Arrangement.spacedBy(HubSpacing.card)
        ) {
            Column(Modifier.weight(1f)) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { ringBlock() }
                controlsBlock()
            }
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState())
                    .testTag("timer-side-panel"),
                verticalArrangement = Arrangement.spacedBy(HubSpacing.card)
            ) {
                if (active) session.let { session -> WideExercisePanel(session, nameSize) }
                if (active) {
                    CollapsibleSettingsCard(settingsExpanded, { settingsExpanded = it }) { settingsBlock() }
                } else {
                    settingsBlock()
                }
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(scrollState)
                .padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
            verticalArrangement = Arrangement.spacedBy(HubSpacing.card)
        ) {
            ringBlock()
            controlsBlock()
            session?.followingWorkLabel()?.let { following ->
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val base = (maxWidth.value * 0.09f).coerceIn(18f, 39f)
                    ExerciseCard("Далее", following, (base * nameSize.scale).sp, "tabata-portrait-next")
                }
            }
            settingsBlock()
        }
    }

    if (choosingNameSize) {
        AlertDialog(
            onDismissRequest = { choosingNameSize = false },
            title = { Text("Размер названий упражнений") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ExerciseNameSize.entries.forEach { size ->
                        PresetChoice(
                            size.title,
                            selected = nameSize == size,
                            modifier = Modifier.testTag("exercise-size-${size.key}")
                        ) {
                            nameSizeStore.saveNameSize(size)
                            nameSize = size
                            choosingNameSize = false
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosingNameSize = false }) { Text("Закрыть") } }
        )
    }

    when (editing) {
        TabataField.PREPARE -> DurationPickerDialog(
            "Подготовка", draft.prepareSeconds, 0..3599,
            quickValues = listOf(0, 5, 10, 15, 30),
            onDismiss = { editing = null },
            onConfirm = { updateDraft(draft.copy(prepareSeconds = it)); editing = null }
        )
        TabataField.WORK -> DurationPickerDialog(
            "Работа", draft.workSeconds, 1..3599,
            quickValues = listOf(15, 20, 30, 45, 60),
            onDismiss = { editing = null },
            onConfirm = { updateDraft(draft.copy(workSeconds = it)); editing = null }
        )
        TabataField.REST -> DurationPickerDialog(
            "Отдых", draft.restSeconds, 1..3599,
            quickValues = listOf(10, 15, 20, 30),
            onDismiss = { editing = null },
            onConfirm = { updateDraft(draft.copy(restSeconds = it)); editing = null }
        )
        TabataField.CYCLE_REST -> DurationPickerDialog(
            "Отдых между циклами", draft.cycleRestSeconds, 1..3599,
            quickValues = listOf(30, 60, 90, 120),
            onDismiss = { editing = null },
            onConfirm = { updateDraft(draft.copy(cycleRestSeconds = it)); editing = null }
        )
        TabataField.ROUNDS -> ValuePickerDialog(
            "Раунды", draft.rounds, 1..64, "раундов",
            onDismiss = { editing = null },
            onConfirm = {
                editing = null
                if (draft.namesLostByReducingRounds(it) > 0) pendingRoundCount = it
                else updateDraft(draft.withRoundCount(it))
            }
        )
        TabataField.CYCLES -> ValuePickerDialog(
            "Циклы", draft.cycles, 1..32, "циклов",
            onDismiss = { editing = null },
            onConfirm = { updateDraft(draft.copy(cycles = it)); editing = null }
        )
        null -> Unit
    }

    pendingRoundCount?.let { count ->
        AlertDialog(
            onDismissRequest = { pendingRoundCount = null },
            title = { Text("Уменьшить число раундов?") },
            text = { Text("Названия после раунда $count будут удалены из текущих настроек.") },
            confirmButton = {
                TextButton(onClick = {
                    updateDraft(draft.withRoundCount(count))
                    pendingRoundCount = null
                }) { Text("Уменьшить") }
            },
            dismissButton = { TextButton(onClick = { pendingRoundCount = null }) { Text("Отмена") } }
        )
    }

    if (presetDialogOpen) {
        AlertDialog(
            onDismissRequest = { presetDialogOpen = false },
            title = { Text("Пресет") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    PresetChoice(
                        name = STANDARD_NAME,
                        selected = selectedId == STANDARD_TABATA_ID,
                        onClick = {
                            onSettingsChange(TabataSettings())
                            presetDialogOpen = false
                        }
                    )
                    presets.forEach { preset ->
                        PresetChoice(
                            name = preset.name,
                            selected = selectedId == preset.id,
                            onClick = {
                                onSettingsChange(TabataSettings(preset.id, preset.config))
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
                                onSavePreset(null, name, draft)?.let { id ->
                                    if (latestSettings == settings) onSettingsChange(TabataSettings(id, draft))
                                }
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
                        onSettingsChange(TabataSettings())
                    }
                    scope.launch { onDeletePreset(preset.id) }
                }) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } }
        )
    }
}

@Composable
private fun TabataSettingsBlock(
    draft: TabataConfig,
    selectedPreset: TabataPreset?,
    active: Boolean,
    onEdit: (TabataField) -> Unit,
    onOpenPreset: () -> Unit,
    onOpenExercises: () -> Unit,
    nameSize: ExerciseNameSize,
    onChooseNameSize: () -> Unit,
    onSaveChanges: () -> Unit,
    onSaveAs: () -> Unit,
    wrapInCard: Boolean = true
) {
    val rows: @Composable () -> Unit = {
        TimerSettingRow(
            icon = HubIcon.TIMER,
            title = "Работа",
            value = "${draft.workSeconds} с",
            onClick = { onEdit(TabataField.WORK) }
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.COFFEE,
            title = "Отдых",
            value = "${draft.restSeconds} с",
            onClick = { onEdit(TabataField.REST) }
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.REPEAT,
            title = "Раунды",
            value = draft.rounds.toString(),
            onClick = { onEdit(TabataField.ROUNDS) }
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.REPEAT,
            title = "Циклы",
            value = draft.cycles.toString(),
            onClick = { onEdit(TabataField.CYCLES) }
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.HOURGLASS,
            title = "Подготовка",
            value = "${draft.prepareSeconds} с",
            onClick = { onEdit(TabataField.PREPARE) }
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.COFFEE,
            title = "Между циклами",
            value = "${draft.cycleRestSeconds} с",
            onClick = { onEdit(TabataField.CYCLE_REST) }
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.BOOKMARK,
            title = "Пресет",
            value = selectedPreset?.name ?: STANDARD_NAME,
            onClick = onOpenPreset
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.LIST,
            title = "Упражнения",
            value = namesSummary(draft.roundNames.orEmpty().take(draft.rounds).count(String::isNotBlank)),
            onClick = onOpenExercises
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.SLIDERS,
            title = "Размер названий упражнений",
            value = nameSize.title,
            onClick = onChooseNameSize
        )
        val changed = selectedPreset != null && selectedPreset.config != draft
        if (changed || selectedPreset == null) {
            OutlinedButton(
                onClick = if (selectedPreset == null) onSaveAs else onSaveChanges,
                modifier = Modifier.fillMaxWidth().padding(horizontal = HubSpacing.card, vertical = 4.dp)
                    .heightIn(min = 44.dp)
            ) {
                Text(if (selectedPreset == null) "Сохранить как пресет…" else "Сохранить изменения в пресет")
            }
        }
        Text(
            if (active) "Изменения применятся к следующему запуску" else "Параметры следующей тренировки",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = HubSpacing.card, vertical = 2.dp)
        )
    }
    if (wrapInCard) {
        TimerSettingsCard(rows)
    } else {
        Column(Modifier.fillMaxWidth()) { rows() }
    }
}

@Composable
private fun PresetChoice(name: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp),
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

private fun namesSummary(count: Int): String = when (count) {
    0 -> "Нет"
    1 -> "1 название"
    in 2..4 -> "$count названия"
    else -> "$count названий"
}

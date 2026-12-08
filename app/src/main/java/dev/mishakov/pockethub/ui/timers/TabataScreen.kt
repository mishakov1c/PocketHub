package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.timer.TabataPreset
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.theme.HubSpacing
import kotlinx.coroutines.launch

private const val STANDARD_ID = "@standard"
private const val NAME_LIMIT = 60

@Composable
fun TabataScreen(
    session: TimerSession?,
    presets: List<TabataPreset>,
    nowElapsedMs: Long,
    onSavePreset: suspend (id: String?, name: String, config: TabataConfig) -> String?,
    onDeletePreset: suspend (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedId by remember { mutableStateOf(STANDARD_ID) }
    val selectedPreset = presets.firstOrNull { it.id == selectedId }
    val selectedConfig = selectedPreset?.config ?: TabataConfig()

    var prepare by remember(selectedId, selectedConfig) { mutableStateOf(selectedConfig.prepareSeconds.toString()) }
    var work by remember(selectedId, selectedConfig) { mutableStateOf(selectedConfig.workSeconds.toString()) }
    var rest by remember(selectedId, selectedConfig) { mutableStateOf(selectedConfig.restSeconds.toString()) }
    var rounds by remember(selectedId, selectedConfig) { mutableStateOf(selectedConfig.rounds.toString()) }
    var cycles by remember(selectedId, selectedConfig) { mutableStateOf(selectedConfig.cycles.toString()) }
    var cycleRest by remember(selectedId, selectedConfig) { mutableStateOf(selectedConfig.cycleRestSeconds.toString()) }
    var namesText by remember(selectedId, selectedConfig) {
        mutableStateOf(selectedConfig.roundNames?.joinToString("\n").orEmpty())
    }
    var error by remember { mutableStateOf<String?>(null) }
    var presetsOpen by remember { mutableStateOf(false) }
    var saveDialogOpen by remember { mutableStateOf(false) }
    var saveName by remember { mutableStateOf("") }
    var saveError by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<TabataPreset?>(null) }

    fun parsedConfig(): TabataConfig? {
        val names = namesText.lines().map(String::trim).filter(String::isNotEmpty)
        val config = TabataConfig(
            prepareSeconds = prepare.toIntOrNull() ?: return null,
            workSeconds = work.toIntOrNull() ?: return null,
            restSeconds = rest.toIntOrNull() ?: return null,
            rounds = rounds.toIntOrNull() ?: return null,
            cycles = cycles.toIntOrNull() ?: return null,
            cycleRestSeconds = cycleRest.toIntOrNull() ?: return null,
            roundNames = names.takeIf { it.isNotEmpty() }
        )
        return config.takeIf { it.isValid }
    }

    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(HubSpacing.page),
        verticalArrangement = Arrangement.spacedBy(HubSpacing.card)
    ) {
        TimerCard {
            val preview = parsedConfig() ?: selectedConfig
            val currentConfig = (session?.config as? TimerConfig.Tabata)?.values ?: preview
            val prepares = preview.prepareSeconds > 0
            TimerFace(
                session, nowElapsedMs,
                (if (prepares) preview.prepareSeconds else preview.workSeconds) * 1000L,
                if (prepares) TimerPhase.PREPARE else TimerPhase.WORK,
                if (prepares) "Подготовка" else "Работа"
            ) {
                Text(
                    "Раунд ${session?.round ?: 1}/${currentConfig.rounds} · Цикл ${session?.cycle ?: 1}/${currentConfig.cycles}",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                session?.currentLabel()?.let {
                    Text(it, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
                }
                val next = session?.nextLabel() ?: when {
                    session == null -> currentConfig.nameForWorkRound(1)
                    session.phase == TimerPhase.WORK && session.round < currentConfig.rounds ->
                        currentConfig.nameForWorkRound(session.round + 1)
                    session.phase == TimerPhase.WORK && session.cycle < currentConfig.cycles ->
                        currentConfig.nameForWorkRound(1)
                    else -> null
                }
                next?.let {
                    Text("Далее: $it", color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
            }

            TimerControls(
                session,
                onStart = {
                    val config = parsedConfig()
                    if (config == null) {
                        error = "Подготовка: 0–3599 с; работа и отдых: 1–3599 с; раунды: 1–64; циклы: 1–32; названия до 60 символов"
                    } else {
                        error = null
                        TimerService.start(context, TimerConfig.Tabata(config))
                    }
                },
                onToggle = { session?.let { toggleTimer(context, it) } },
                onReset = { session?.let { TimerService.reset(context, it.kind) } }
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }

        TimerCard {
            Text("Пресет", style = MaterialTheme.typography.titleMedium)
            Box {
                OutlinedButton(onClick = { presetsOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(selectedPreset?.name ?: "Стандартная табата", textAlign = TextAlign.Center)
                }
                DropdownMenu(expanded = presetsOpen, onDismissRequest = { presetsOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Стандартная табата") },
                        onClick = { selectedId = STANDARD_ID; presetsOpen = false }
                    )
                    presets.forEach { preset ->
                        DropdownMenuItem(
                            text = { Text(preset.name) },
                            onClick = { selectedId = preset.id; presetsOpen = false }
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        saveName = selectedPreset?.name.orEmpty()
                        saveError = null
                        saveDialogOpen = true
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Сохранить как…") }
                OutlinedButton(
                    onClick = { selectedPreset?.let { deleting = it } },
                    enabled = selectedPreset != null,
                    modifier = Modifier.weight(1f)
                ) { Text("Удалить") }
            }
        }

        TimerCard {
            Text("Следующий запуск", style = MaterialTheme.typography.titleMedium)
            IntervalFields(
                { NumberField("Подготовка, с", prepare, onValueChange = { prepare = it; error = null }, modifier = it) },
                { NumberField("Работа, с", work, onValueChange = { work = it; error = null }, modifier = it) }
            )
            IntervalFields(
                { NumberField("Отдых, с", rest, onValueChange = { rest = it; error = null }, modifier = it) },
                { NumberField("Между циклами, с", cycleRest, onValueChange = { cycleRest = it; error = null }, modifier = it) }
            )
            IntervalFields(
                { NumberField("Раунды", rounds, onValueChange = { rounds = it; error = null }, modifier = it) },
                { NumberField("Циклы", cycles, onValueChange = { cycles = it; error = null }, modifier = it) }
            )
            OutlinedTextField(
                value = namesText,
                onValueChange = { namesText = it; error = null },
                label = { Text("Упражнения (по одному в строке)") },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(
                onClick = {
                    val config = parsedConfig()
                    if (config == null) {
                        error = "Проверьте интервалы и названия"
                    } else {
                        error = null
                        selectedPreset?.let { preset ->
                            scope.launch { onSavePreset(preset.id, preset.name, config) }
                        }
                    }
                },
                enabled = selectedPreset != null,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Перезаписать выбранный пресет") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }

    if (saveDialogOpen) {
        AlertDialog(
            onDismissRequest = { saveDialogOpen = false },
            title = { Text("Сохранить пресет") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = saveName,
                        onValueChange = {
                            if (it.length <= NAME_LIMIT) saveName = it
                            saveError = null
                        },
                        label = { Text("Название пресета") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val name = saveName.trim()
                        val config = parsedConfig()
                        when {
                            name.isEmpty() || name.length > NAME_LIMIT -> saveError = "Введите название пресета"
                            name.equals("@standard", ignoreCase = true) || name.equals("Табата", ignoreCase = true) ->
                                saveError = "Это имя зарезервировано"
                            config == null -> saveError = "Проверьте интервалы и названия"
                            else -> {
                                saveDialogOpen = false
                                error = null
                                val targetId = presets.firstOrNull { it.name.equals(name, ignoreCase = true) }?.id
                                    ?: selectedPreset?.id
                                scope.launch { onSavePreset(targetId, name, config)?.let { selectedId = it } }
                            }
                        }
                    }
                ) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { saveDialogOpen = false }) { Text("Отмена") } }
        )
    }

    deleting?.let { preset ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Удалить пресет?") },
            text = { Text("«${preset.name}» будет удалён. Запущенный таймер не изменится.") },
            confirmButton = {
                TextButton(onClick = {
                    val id = preset.id
                    deleting = null
                    if (selectedId == id) selectedId = STANDARD_ID
                    scope.launch { onDeletePreset(id) }
                }) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } }
        )
    }
}

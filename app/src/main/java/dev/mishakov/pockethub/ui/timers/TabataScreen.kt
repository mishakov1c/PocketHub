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
import androidx.compose.material3.Button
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
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.timer.TabataPreset
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.model.timers.TimerStatus
import dev.mishakov.pockethub.timers.TimerService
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

    var prepare by remember(selectedId) { mutableStateOf(selectedConfig.prepareSeconds.toString()) }
    var work by remember(selectedId) { mutableStateOf(selectedConfig.workSeconds.toString()) }
    var rest by remember(selectedId) { mutableStateOf(selectedConfig.restSeconds.toString()) }
    var rounds by remember(selectedId) { mutableStateOf(selectedConfig.rounds.toString()) }
    var cycles by remember(selectedId) { mutableStateOf(selectedConfig.cycles.toString()) }
    var cycleRest by remember(selectedId) { mutableStateOf(selectedConfig.cycleRestSeconds.toString()) }
    var namesText by remember(selectedId) {
        mutableStateOf(selectedConfig.roundNames?.joinToString("\n").orEmpty())
    }
    var error by remember { mutableStateOf<String?>(null) }
    var presetsOpen by remember { mutableStateOf(false) }
    var saveDialogOpen by remember { mutableStateOf(false) }
    var saveName by remember { mutableStateOf("") }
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
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TimerCard {
            Text("Табата", style = MaterialTheme.typography.titleLarge)
            if (session == null || session.status == TimerStatus.FINISHED) {
                BigTimerText(formatRemaining(
                    if (selectedConfig.prepareSeconds > 0) selectedConfig.prepareSeconds * 1000L
                    else selectedConfig.workSeconds * 1000L
                ))
                Text(
                    if (selectedConfig.prepareSeconds > 0) "Подготовка · далее работа"
                    else "Работа · раунд 1 из ${selectedConfig.rounds}",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    "Проверьте интервалы и нажмите «Старт».",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val tabata = (session.config as? TimerConfig.Tabata)?.values
                BigTimerText(formatRemaining(session.remainingMs(nowElapsedMs)))
                PhaseProgress(session.progress(nowElapsedMs))
                Text(session.phaseTitle(), style = MaterialTheme.typography.titleMedium)
                RowLabeled("Раунд", session.round.toString() + " из " + (tabata?.rounds ?: 0))
                RowLabeled("Цикл", session.cycle.toString() + " из " + (tabata?.cycles ?: 0))
                session.currentLabel()?.let { Text("Упражнение: $it", style = MaterialTheme.typography.bodyMedium) }
                session.nextLabel()?.let { Text("Далее: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (session.status == TimerStatus.PAUSED) {
                    Text("Пауза", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (session == null) {
                    Button(
                        onClick = {
                            val config = parsedConfig()
                            if (config == null) {
                                error = "Проверьте интервалы: подготовка 0–3599 с, работа/отдых/циклы 1–3599 с, раунды 1–64, циклы 1–32, названия до 60 символов"
                            } else {
                                error = null
                                TimerService.start(context, TimerConfig.Tabata(config))
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("Старт") }
                } else {
                    OutlinedButton(
                        onClick = {
                            when (session.status) {
                                TimerStatus.RUNNING -> TimerService.pause(context, session.kind)
                                TimerStatus.PAUSED -> TimerService.resume(context, session.kind)
                                else -> Unit
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text(if (session.status == TimerStatus.PAUSED) "Продолжить" else "Пауза") }
                    OutlinedButton(
                        onClick = { TimerService.reset(context, session.kind) },
                        modifier = Modifier.weight(1f)
                    ) { Text("Сброс") }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }

        TimerCard {
            Text("Пресеты", style = MaterialTheme.typography.titleMedium)
            Box {
                OutlinedButton(onClick = { presetsOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Пресет: " + (selectedPreset?.name ?: "Стандартная табата"))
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
                        saveName = if (selectedPreset != null) selectedPreset.name else ""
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
            Text(
                "«Стандартная табата» защищена. Пользовательский пресет можно перезаписать: выберите его и сохраните под тем же именем.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        TimerCard {
            Text("Интервалы следующего запуска", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("Подготовка, с", prepare, onValueChange = { prepare = it; error = null }, modifier = Modifier.weight(1f))
                NumberField("Работа, с", work, onValueChange = { work = it; error = null }, modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("Отдых, с", rest, onValueChange = { rest = it; error = null }, modifier = Modifier.weight(1f))
                NumberField("Отдых между циклами, с", cycleRest, onValueChange = { cycleRest = it; error = null }, modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("Раунды", rounds, onValueChange = { rounds = it; error = null }, modifier = Modifier.weight(1f))
                NumberField("Циклы", cycles, onValueChange = { cycles = it; error = null }, modifier = Modifier.weight(1f))
            }
            OutlinedTextField(
                value = namesText,
                onValueChange = { namesText = it; error = null },
                label = { Text("Названия упражнений (по одному в строке, необязательно)") },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                "Названия повторяются в каждом цикле; во время работы показывается текущее, во время отдыха — следующее. Без названий табата работает как обычно.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = {
                    val config = parsedConfig()
                    if (config == null) {
                        error = "Проверьте интервалы и названия"
                    } else {
                        error = null
                        scope.launch { onSavePreset(selectedPreset?.id, saveNameFor(selectedPreset), config)?.let { selectedId = it } }
                    }
                },
                enabled = selectedPreset != null,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Перезаписать выбранный пресет") }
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
                        onValueChange = { if (it.length <= NAME_LIMIT) saveName = it },
                        label = { Text("Название пресета") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "Название до $NAME_LIMIT символов, не «@standard» и не «Табата».",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val name = saveName.trim()
                        val config = parsedConfig()
                        when {
                            name.isEmpty() || name.length > NAME_LIMIT -> error = "Введите название пресета"
                            name.equals("@standard", ignoreCase = true) || name.equals("Табата", ignoreCase = true) ->
                                error = "Это имя зарезервировано"
                            config == null -> error = "Проверьте интервалы"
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

private fun saveNameFor(preset: TabataPreset?): String = preset?.name ?: ""

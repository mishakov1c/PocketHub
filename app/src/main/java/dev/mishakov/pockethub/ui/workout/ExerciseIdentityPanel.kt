// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.ui.workout

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.workout.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun standardName(exercise: StandardExercise): String = when (exercise) {
    StandardExercise.PUSH_UP -> "Отжимания"
    StandardExercise.PULL_UP -> "Подтягивания"
    StandardExercise.SQUAT -> "Приседания"
}

@Composable
internal fun ExerciseIdentityPanel(cloud: WorkoutCloud) {
    val coroutine = rememberCoroutineScope()
    var localOnly by rememberSaveable { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    var state by remember { mutableStateOf<WorkoutAliasReview?>(null) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var choice by remember { mutableStateOf<NamedExerciseIdentity?>(null) }
    var unlink by remember { mutableStateOf(false) }

    LaunchedEffect(localOnly, reload) {
        state = null
        try {
            state = cloud.reviewExerciseAliases(localOnly)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message = "Не удалось прочитать связи. История тренировок не изменена."
        }
    }

    val review = state
    val sources = review?.profile?.catalog.orEmpty()
    val standard = StandardExercise.entries.map { NamedExerciseIdentity(it.id, standardName(it)) }
    val known = sources.mapTo(hashSetOf()) { it.id }
    val labels = (sources + standard).associate { it.id to it.label }
    val selectedItem = sources.firstOrNull { it.id == selected }
    fun action(task: suspend () -> String) {
        if (working) return
        working = true
        message = null
        coroutine.launch {
            try {
                message = task()
                reload++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = "Не удалось применить связи. Проверьте подключение и повторите."
                reload++
            } finally {
                working = false
            }
        }
    }
    val headers = if (selectedItem != null) "К чему привязать «" + selectedItem.label + "»?" else "Упражнения из дневника"
    val available = if (selectedItem == null)
        sources.filter { it.id !in StandardExercise.ids }
    else (standard + sources.filter { it.id != selectedItem.id && it.id !in StandardExercise.ids }).distinctBy { it.id }
    LazyColumn(
        Modifier.fillMaxSize().testTag("workout-exercise-identity-panel"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
    ) {
        item {
            Text(
                review?.provider?.let { "Связи в облаке дневника: " + it } ?: "Только на этом устройстве",
                style = MaterialTheme.typography.titleMedium
            )
            Text("История, названия в тренировках и подходы сохранятся. Одинаковые названия автоматически не объединяются.")
            TextButton(
                enabled = !working,
                onClick = { localOnly = !localOnly; selected = null; message = null },
                modifier = Modifier.testTag("workout-exercise-identity-scope")
            ) { Text(if (localOnly) "Показать связи облака дневника" else "Показать локальные связи") }
            if (review != null && review.provider != null) {
                Text(if (review.editable) "В облако уйдут только выбранные связи между ID упражнений."
                    else "Обмен дневника выключен. Сохранённые связи доступны для чтения.")
                TextButton(
                    enabled = review.editable && !working,
                    onClick = { action { cloud.synchronizeExerciseAliases(review.scope); "Связи синхронизированы." } },
                    modifier = Modifier.testTag("workout-exercise-identity-sync")
                ) { Text("Синхронизировать связи") }
            }
            message?.let { Text(it, Modifier.testTag("workout-exercise-identity-message")) }
            if (selectedItem != null) {
                TextButton(onClick = { selected = null }, enabled = !working) { Text("К упражнениям") }
                if (review?.graph?.heads(selectedItem.id).orEmpty().isNotEmpty()) {
                    TextButton(onClick = { unlink = true }, enabled = !working && review?.editable == true,
                        modifier = Modifier.testTag("workout-exercise-identity-unlink")) {
                        Text("Оставить отдельным")
                    }
                }
            }
            Text(headers, style = MaterialTheme.typography.titleSmall)
            if (review != null && available.isEmpty()) Text("Нет упражнений для связывания.")
        }
        items(available, key = { it.id }) { candidate ->
            val effective = if (selectedItem == null) review?.graph?.resolve(candidate.id, known) else null
            val status = when (effective?.reason) {
                AliasResolution.LINKED -> "→ " + requireNotNull(effective).id.let { labels[it] ?: it.takeLast(8) }
                AliasResolution.CONFLICT -> "Нужно выбрать: на устройствах указаны разные связи"
                AliasResolution.CYCLE, AliasResolution.UNKNOWN_TARGET -> "Связь не применяется"
                else -> ""
            }
            TextButton(
                enabled = !working && (selectedItem == null || review?.editable == true),
                onClick = { if (selectedItem == null) selected = candidate.id else choice = candidate },
                modifier = Modifier.fillMaxWidth().testTag("workout-exercise-identity-" + candidate.id)
            ) { Text(listOf(candidate.label, candidate.id.takeLast(8), status).filter { it.isNotEmpty() }.joinToString(" · ")) }
        }
    }
    if ((choice != null || unlink) && review != null && selectedItem != null) {
        val picked = choice
        AlertDialog(
            onDismissRequest = { choice = null; unlink = false },
            title = { Text(if (unlink) "Оставить упражнение отдельным?" else "Связать упражнения?") },
            text = {
                Text((if (picked == null) selectedItem.label + " · " + selectedItem.id else selectedItem.label + " · " + selectedItem.id + "\n→ " + picked.label + " · " + picked.id) + "\n" +
                    if (review.provider == null) "Только на этом устройстве." else
                        "Связь передастся при синхронизации дневника. Исходные тренировки не изменятся.")
            },
            confirmButton = {
                TextButton(onClick = {
                    choice = null
                    unlink = false
                    action {
                        cloud.confirmExerciseAlias(review, selectedItem.id, picked?.id)
                        selected = null
                        "Связь сохранена."
                    }
                }, enabled = review.editable && !working,
                    modifier = Modifier.testTag("workout-exercise-identity-confirm")) {
                    Text("Подтвердить")
                }
            },
            dismissButton = { TextButton(onClick = { choice = null; unlink = false }) { Text("Отмена") } }
        )
    }
}

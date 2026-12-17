package dev.mishakov.pockethub.ui.workout

import android.app.DatePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import dev.mishakov.pockethub.workout.MAX_EXERCISE_NAME
import dev.mishakov.pockethub.workout.MAX_WORKOUT_ROWS
import dev.mishakov.pockethub.workout.MAX_WORKOUT_SETS
import dev.mishakov.pockethub.workout.Workout
import dev.mishakov.pockethub.workout.WorkoutDraft
import dev.mishakov.pockethub.workout.WorkoutRow
import dev.mishakov.pockethub.workout.StandardExercise
import androidx.compose.foundation.layout.Box
import dev.mishakov.pockethub.workout.loadGrams
import dev.mishakov.pockethub.workout.repCount
import dev.mishakov.pockethub.workout.validExerciseName
import java.time.LocalDate

// A tap, never a set count: restoring, copying or loading a draft must not summon the keyboard.
private class AddedSetFocus(val rowKey: Any, val position: Int) {
    val requester = FocusRequester()
    val reveal = BringIntoViewRequester()
    var placed by mutableStateOf(false)
}

@Composable
internal fun WorkoutEditor(
    draft: WorkoutDraft,
    previous: Workout?,
    busy: Boolean,
    error: String?,
    onBack: () -> Unit,
    onChange: (WorkoutDraft) -> Unit,
    onSave: () -> Unit
) {
    var dateOpen by remember { mutableStateOf(false) }
    var checkFields by rememberSaveable { mutableStateOf(false) }
    // Row names may repeat and change. Keep keys local to this editor, not in the stored workout.
    var rowKeys by remember(draft.id) { mutableStateOf(draft.rows.map { Any() }) }
    var pending by remember(draft.id) { mutableStateOf<AddedSetFocus?>(null) }
    val target = pending
    if (target != null) {
        val valid = !busy && draft.rows.getOrNull(rowKeys.indexOf(target.rowKey))
            ?.repetitions?.lastIndex == target.position
        if (!valid || target.placed) {
            LaunchedEffect(target, valid) {
                try {
                    if (valid && pending === target && target.requester.requestFocus()) {
                        target.reveal.bringIntoView()
                    }
                } finally {
                    if (pending === target) pending = null
                }
            }
        }
    }
    val scroll = rememberScrollState()
    var scrollToNew by remember { mutableStateOf(false) }
    LaunchedEffect(scrollToNew, scroll.maxValue) {
        if (scrollToNew && scroll.maxValue != Int.MAX_VALUE) {
            scroll.scrollTo(scroll.maxValue)
            scrollToNew = false
        }
    }
    Scaffold { insets ->
        Column(Modifier.fillMaxSize().padding(insets).imePadding()) {
            HubHeader(if (draft.originalStamp == null) "Новая запись" else "Изменить", onBack = onBack) {
                TextButton(
                    enabled = !busy, modifier = Modifier.testTag("workout-save"),
                    onClick = { if (draft.valid) onSave() else checkFields = true }
                ) { Text(if (busy) "Сохраняем…" else "Сохранить") }
            }
            if (error != null || (checkFields && !draft.valid)) {
                Text(
                    error ?: "Проверьте название, повторы и вес в отмеченных полях.",
                    modifier = Modifier.padding(horizontal = HubSpacing.page).testTag("workout-error"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                )
            }
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
                verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
            ) {
                TextButton(onClick = { dateOpen = true }, enabled = !busy, modifier = Modifier.testTag("workout-date")) {
                    OutlineIcon(HubIcon.CALENDAR)
                    Text(workoutDate.format(draft.localDate), Modifier.padding(start = 8.dp))
                }
                // Never replace a draft with the previous exercise list after the user has started typing.
                if (previous != null && previous.entries.size <= MAX_WORKOUT_ROWS &&
                    draft.originalStamp == null) {
                    OutlinedButton(
                        onClick = {
                            val rows = previous.repeatRows()
                            rowKeys = rows.map { Any() }
                            onChange(draft.copy(rows = rows))
                        },
                        enabled = !busy && draft.rows == listOf(WorkoutRow()),
                        modifier = Modifier.fillMaxWidth().testTag("workout-repeat")
                    ) { Text("Повторить прошлую") }
                    OutlinedButton(
                        onClick = {
                            val rows = previous.emptyRows()
                            rowKeys = rows.map { Any() }
                            onChange(draft.copy(rows = rows))
                        },
                        enabled = !busy && draft.rows == listOf(WorkoutRow()),
                        modifier = Modifier.fillMaxWidth().testTag("workout-copy")
                    ) { Text("Названия из прошлой тренировки") }
                }
                draft.rows.forEachIndexed { index, row ->
                    val rowKey = rowKeys[index]
                    key(rowKey) {
                        WorkoutRowEditor(row, index, draft.rows.size > 1, checkFields, busy,
                            focus = target?.takeIf { it.rowKey === rowKey },
                            onAddSet = { pending = AddedSetFocus(rowKey, row.repetitions.size) },
                            onChange = { replacement ->
                                onChange(draft.copy(rows = draft.rows.toMutableList().apply { set(index, replacement) }))
                            },
                            onRemove = {
                                rowKeys = rowKeys - rowKey
                                onChange(draft.copy(rows = draft.rows.toMutableList().apply { removeAt(index) }))
                            })
                    }
                }
                if (draft.rows.size < MAX_WORKOUT_ROWS) {
                    OutlinedButton(onClick = {
                        rowKeys = rowKeys + Any()
                        onChange(draft.copy(rows = draft.rows + WorkoutRow()))
                        scrollToNew = true
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("workout-add-row")) {
                        Text("Добавить упражнение")
                    }
                }
            }
        }
    }
    if (dateOpen) {
        val context = LocalContext.current
        DisposableEffect(context) {
            val date = draft.localDate
            val dialog = DatePickerDialog(
                context, { _, year, month, day -> onChange(draft.copy(localDate = LocalDate.of(year, month + 1, day))) },
                date.year, date.monthValue - 1, date.dayOfMonth
            )
            dialog.setOnDismissListener { dateOpen = false }
            dialog.show()
            onDispose {
                dialog.setOnDismissListener(null)
                dialog.dismiss()
            }
        }
    }
}

@Composable
private fun WorkoutRowEditor(
    row: WorkoutRow,
    index: Int,
    removable: Boolean,
    checkFields: Boolean,
    busy: Boolean,
    focus: AddedSetFocus?,
    onAddSet: () -> Unit,
    onChange: (WorkoutRow) -> Unit,
    onRemove: () -> Unit
) {
    var removeMenu by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    HubCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = row.name, onValueChange = { if (it.length <= MAX_EXERCISE_NAME) onChange(row.copy(name = it, standard = null, copiedExerciseId = null)) },
                    label = { Text("Упражнение " + (index + 1)) },
                    enabled = !busy, singleLine = true,
                    isError = checkFields && !validExerciseName(row.name),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier.weight(1f).testTag("workout-name-$index")
                )
                if (removable) IconButton(onClick = onRemove, enabled = !busy,
                    modifier = Modifier.testTag("workout-remove-row-$index")) {
                    OutlineIcon(HubIcon.CLOSE, "Убрать упражнение " + (index + 1))
                }
            }
            if (row.originalIndex == null) {
                var showNames by remember { mutableStateOf(false) }
                Box {
                    TextButton(
                        onClick = { showNames = true }, enabled = !busy,
                        modifier = Modifier.testTag("workout-standard-$index")
                    ) { Text(row.standard?.let(::standardName) ?: "Стандартное упражнение") }
                    DropdownMenu(expanded = showNames, onDismissRequest = { showNames = false }) {
                        StandardExercise.entries.forEach { exercise ->
                            DropdownMenuItem(
                                text = { Text(standardName(exercise)) },
                                modifier = Modifier.testTag("workout-standard-" + exercise.wireKey),
                                onClick = {
                                    showNames = false
                                    onChange(row.copy(name = standardName(exercise), standard = exercise, copiedExerciseId = null))
                                }
                            )
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("№", Modifier.width(26.dp), style = MaterialTheme.typography.labelMedium)
                Text("Повторы", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                Text("Вес, кг", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            }
            row.repetitions.forEachIndexed { position, value ->
                key(position, row.setOrigins.getOrNull(position)) {
                    val target = focus?.takeIf { it.position == position }
                    val focusModifier = if (target == null) Modifier else Modifier
                        .focusRequester(target.requester)
                        .bringIntoViewRequester(target.reveal)
                        .onGloballyPositioned { target.placed = true }
                    val weight = row.weightAt(position)
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text((position + 1).toString().padStart(2, '0'), Modifier.width(26.dp),
                            style = MaterialTheme.typography.labelMedium)
                        OutlinedTextField(
                            value = value, onValueChange = { next ->
                                if (next.length <= 12) onChange(row.copy(repetitions = row.repetitions.toMutableList().apply {
                                    set(position, next)
                                }))
                            },
                            label = { Text("Повторы ${position + 1}") },
                            singleLine = true, enabled = !busy,
                            isError = (checkFields || value.isNotEmpty()) && repCount(value) == null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f).then(focusModifier).testTag("workout-reps-$index-$position")
                        )
                        OutlinedTextField(
                            value = weight,
                            onValueChange = { next ->
                                if (next.length <= 16) {
                                    val weights = row.repetitions.indices.map(row::weightAt).toMutableList()
                                    weights[position] = next
                                    onChange(row.copy(weightsBySet = weights))
                                }
                            },
                            label = { Text("Вес ${position + 1}") }, placeholder = { Text("Необязательно") },
                            singleLine = true, enabled = !busy,
                            isError = weight.isNotBlank() && loadGrams(weight) == null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f).testTag("workout-weight-$index-$position")
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = {
                        if (!busy && row.repetitions.size < MAX_WORKOUT_SETS) {
                            onAddSet()
                            onChange(row.appendSet())
                        }
                    },
                    enabled = !busy && row.repetitions.size < MAX_WORKOUT_SETS,
                    modifier = Modifier.testTag("workout-add-set-$index")
                ) {
                    OutlineIcon(HubIcon.ADD)
                    Text("Подход")
                }
                if (row.repetitions.size > 1 || row.repetitions.any(String::isNotBlank) || row.weightAt(0).isNotBlank()) {
                    androidx.compose.foundation.layout.Box {
                        TextButton(onClick = { removeMenu = true }, enabled = !busy,
                            modifier = Modifier.testTag("workout-remove-set-$index")) {
                            OutlineIcon(HubIcon.MINUS, "Убрать подход")
                            Text("Убрать")
                        }
                        DropdownMenu(expanded = removeMenu && !busy, onDismissRequest = { removeMenu = false }) {
                            row.repetitions.forEachIndexed { position, value ->
                                val count = value.takeIf(String::isNotBlank)?.let { " · $it повт." }.orEmpty()
                                DropdownMenuItem(
                                    text = { Text("Убрать подход № ${position + 1}$count") },
                                    onClick = {
                                        removeMenu = false
                                        focusManager.clearFocus()
                                        if (row.repetitions.size == 1 && removable) onRemove()
                                        else onChange(row.removeSet(position))
                                    },
                                    modifier = Modifier.testTag("workout-remove-set-$index-$position")
                                )
                            }
                        }
                    }
                }
            }

        }
    }
}

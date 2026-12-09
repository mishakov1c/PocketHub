package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A tap steps once; holding repeats. No keyboard is involved. */
@Composable
private fun HoldStepButton(
    icon: HubIcon,
    description: String,
    onStep: () -> Unit,
    modifier: Modifier = Modifier
) {
    val latestStep by rememberUpdatedState(onStep)
    Box(
        modifier
            .size(52.dp)
            .semantics {
                role = Role.Button
                contentDescription = description
                onClick { latestStep(); true }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        latestStep()
                        coroutineScope {
                            val repeatJob = launch {
                                delay(400)
                                while (true) {
                                    latestStep()
                                    delay(70)
                                }
                            }
                            try {
                                tryAwaitRelease()
                            } finally {
                                repeatJob.cancel()
                            }
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        OutlineIcon(icon, size = 24.dp, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** Big tappable number: tap once to switch to a manual numeric field. */
@Composable
private fun TapNumber(
    tag: String,
    text: String,
    fontSize: TextUnit,
    editing: Boolean,
    onEditRequest: () -> Unit,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit
) {
    if (editing) {
        val requester = remember { FocusRequester() }
        OutlinedTextField(
            value = text,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.headlineMedium.copy(
                fontSize = fontSize,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                fontFeatureSettings = "tnum"
            ),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            modifier = Modifier.width(112.dp).focusRequester(requester).testTag(tag)
        )
        LaunchedEffect(requester) { requester.requestFocus() }
    } else {
        Box(
            Modifier.testTag(tag).heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onEditRequest),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text,
                fontSize = fontSize,
                lineHeight = fontSize * 1.1f,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum")
            )
        }
    }
}

@Composable
private fun QuickValues(
    values: List<Int>,
    label: (Int) -> String,
    selected: (Int) -> Boolean,
    onPick: (Int) -> Unit
) {
    if (values.isEmpty()) return
    FlowRow(
        Modifier.fillMaxWidth().padding(top = HubSpacing.gap),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
    ) {
        values.forEach { value ->
            val active = selected(value)
            OutlinedButton(
                onClick = { onPick(value) },
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (active) MaterialTheme.colorScheme.secondary.copy(alpha = 0.15f)
                    else MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.heightIn(min = 36.dp).testTag("quick-$value")
            ) {
                Text(label(value), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun DialogFooter(
    valid: Boolean,
    range: IntRange,
    unit: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(top = HubSpacing.gap),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onDismiss) { Text("Отмена") }
        Column(horizontalAlignment = Alignment.End) {
            TextButton(enabled = valid, onClick = onConfirm) { Text("Сохранить") }
            Text(
                "Допустимо: ${range.first}–${range.last} $unit",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** One value with −/+ hold buttons, quick chips and tap-to-type manual entry. */
@Composable
internal fun ValuePickerDialog(
    title: String,
    initial: Int,
    range: IntRange,
    unit: String,
    quickValues: List<Int> = emptyList(),
    quickLabel: (Int) -> String = { "$it" },
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit
) {
    var text by remember { mutableStateOf(initial.coerceIn(range).toString()) }
    var editing by remember { mutableStateOf(false) }
    val value = text.toIntOrNull()
    fun step(delta: Int) {
        text = ((text.toIntOrNull() ?: initial) + delta).coerceIn(range).toString()
        editing = false
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HoldStepButton(HubIcon.MINUS, "Уменьшить", { step(-1) })
                    TapNumber(
                        tag = "value-number",
                        text = text,
                        fontSize = 44.sp,
                        editing = editing,
                        onEditRequest = { editing = true },
                        onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) text = it },
                        onDone = { if (value in range) editing = false }
                    )
                    HoldStepButton(HubIcon.ADD, "Увеличить", { step(1) })
                }
                QuickValues(
                    values = quickValues.filter { it in range },
                    label = quickLabel,
                    selected = { it == value },
                    onPick = { text = it.toString(); editing = false }
                )
            }
        },
        confirmButton = {
            DialogFooter(value in range, range, unit, onDismiss, { value?.let(onConfirm) })
        }
    )
}

/** Tabata durations: minutes and seconds columns with arrows, quick values and manual entry. */
@Composable
internal fun DurationPickerDialog(
    title: String,
    initialSeconds: Int,
    range: IntRange,
    quickValues: List<Int> = emptyList(),
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit
) {
    var editingColumn by remember { mutableStateOf<Int?>(null) }
    var minuteText by remember { mutableStateOf((initialSeconds / 60).toString()) }
    var secondText by remember { mutableStateOf((initialSeconds % 60).toString().padStart(2, '0')) }
    val minutes = minuteText.toIntOrNull()
    val seconds = secondText.toIntOrNull()
    val maxMinutes = range.last / 60
    val total = if (minutes != null && seconds != null && seconds in 0..59) minutes * 60 + seconds else null
    fun stepMinutes(delta: Int) {
        minuteText = ((minuteText.toIntOrNull() ?: 0) + delta).coerceIn(0, maxMinutes).toString()
        if (editingColumn == 0) editingColumn = null
    }
    fun stepSeconds(delta: Int) {
        secondText = ((secondText.toIntOrNull() ?: 0) + delta).coerceIn(0, 59).toString().padStart(2, '0')
        if (editingColumn == 1) editingColumn = null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(HubSpacing.card, Alignment.CenterHorizontally)
                ) {
                    DurationColumn(
                        tag = "duration-minutes",
                        label = "минуты",
                        display = minuteText,
                        editing = editingColumn == 0,
                        onEditRequest = { editingColumn = 0 },
                        onValueChange = { if (it.length <= 2 && it.all(Char::isDigit)) minuteText = it },
                        onDone = { if (minutes in 0..maxMinutes) editingColumn = null },
                        onStepUp = { stepMinutes(1) },
                        onStepDown = { stepMinutes(-1) },
                        modifier = Modifier.weight(1f)
                    )
                    DurationColumn(
                        tag = "duration-seconds",
                        label = "секунды",
                        display = secondText,
                        editing = editingColumn == 1,
                        onEditRequest = { editingColumn = 1 },
                        onValueChange = { if (it.length <= 2 && it.all(Char::isDigit)) secondText = it },
                        onDone = { if (seconds in 0..59) editingColumn = null },
                        onStepUp = { stepSeconds(1) },
                        onStepDown = { stepSeconds(-1) },
                        modifier = Modifier.weight(1f)
                    )
                }
                QuickValues(
                    values = quickValues.filter { it in range },
                    label = { formatSeconds(it.toLong()) },
                    selected = { it == total },
                    onPick = {
                        minuteText = (it / 60).toString()
                        secondText = (it % 60).toString().padStart(2, '0')
                        editingColumn = null
                    }
                )
            }
        },
        confirmButton = {
            DialogFooter(total in range, range, "с", onDismiss, { total?.let(onConfirm) })
        }
    )
}

@Composable
private fun DurationColumn(
    tag: String,
    label: String,
    display: String,
    editing: Boolean,
    onEditRequest: () -> Unit,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit,
    onStepUp: () -> Unit,
    onStepDown: () -> Unit,
    modifier: Modifier
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        HoldStepButton(HubIcon.UP, "$label: больше", onStepUp)
        TapNumber(
            tag = tag,
            text = display,
            fontSize = 44.sp,
            editing = editing,
            onEditRequest = onEditRequest,
            onValueChange = onValueChange,
            onDone = onDone
        )
        HoldStepButton(HubIcon.DOWN, "$label: меньше", onStepDown)
        Surface(shape = MaterialTheme.shapes.small, color = colors.surface) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
            )
        }
    }
}

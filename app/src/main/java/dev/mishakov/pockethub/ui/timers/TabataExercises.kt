package dev.mishakov.pockethub.ui.timers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.repeatExerciseSequence
import dev.mishakov.pockethub.model.timers.withoutTrailingEmptyRounds
import dev.mishakov.pockethub.ui.theme.HubActionButton
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import kotlin.math.abs

@Composable
internal fun TabataExerciseEditor(config: TabataConfig, onBack: () -> Unit, onSave: (List<String>?) -> Unit) {
    val original = remember(config) { List(config.rounds) { config.roundNames?.getOrNull(it).orEmpty() } }
    val overflow = config.roundNames.orEmpty().drop(config.rounds)
    var names by rememberSaveable { mutableStateOf(ArrayList(original)) }
    var keepOverflow by rememberSaveable { mutableStateOf(true) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    var confirmExit by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val dirty = names != original || (!keepOverflow && overflow.isNotEmpty())
    val close = { if (dirty) confirmExit = true else onBack() }
    BackHandler(onBack = close)

    val scroll = rememberScrollState()
    val centers = remember(config.rounds) { FloatArray(config.rounds) }
    var listTop by remember { mutableFloatStateOf(0f) }
    var listHeight by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableIntStateOf(-1) }
    var dragDelta by remember { mutableFloatStateOf(0f) }
    var startScroll by remember { mutableIntStateOf(0) }
    var touchStartY by remember { mutableFloatStateOf(0f) }
    val edge = with(LocalDensity.current) { 40.dp.toPx() }

    fun move(from: Int, to: Int) {
        if (from != to) {
            focus.clearFocus()
            names = ArrayList(names).apply { add(to, removeAt(from)) }
        }
    }

    LaunchedEffect(dragging, edge) {
        if (dragging < 0) return@LaunchedEffect
        var lastFrame = withFrameNanos { it }
        while (true) {
            val frame = withFrameNanos { it }
            val y = touchStartY + dragDelta - listTop
            val band = minOf(edge, listHeight / 3f)
            if (band > 0f) {
                val velocity = when {
                    y < band -> ((y - band) / band).coerceAtLeast(-1f)
                    y > listHeight - band -> ((y - listHeight + band) / band).coerceAtMost(1f)
                    else -> 0f
                }
                if (velocity != 0f) scroll.dispatchRawDelta(velocity * edge * 12 * ((frame - lastFrame) / 1e9f))
            }
            lastFrame = frame
        }
    }

    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        HubHeader("Упражнения", onBack = close)
        Column(
            Modifier.weight(1f).onGloballyPositioned {
                listTop = it.positionInRoot().y
                listHeight = it.size.height
            }.verticalScroll(scroll).padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
            verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
        ) {
            Text(
                "Названия необязательны. Порядок повторяется в каждом цикле. Потяните за значок слева, чтобы изменить порядок.",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant
            )
            if (keepOverflow && overflow.isNotEmpty()) {
                Text(
                    "В пресете есть названия за пределами текущих раундов. Увеличьте число раундов, чтобы увидеть их.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    modifier = Modifier.weight(1f),
                    enabled = names.any(String::isNotBlank) && names.any(String::isBlank),
                    onClick = {
                        focus.clearFocus()
                        names = ArrayList(names.repeatExerciseSequence())
                    }
                ) { Text("Повторить последовательность") }
                TextButton(
                    enabled = names.any(String::isNotBlank) || (keepOverflow && overflow.isNotEmpty()),
                    onClick = { confirmClear = true }
                ) { Text("Очистить все") }
            }
            names.forEachIndexed { index, name ->
                val lifted = dragging == index
                val currentMove by rememberUpdatedState(::move)
                Box(
                    Modifier.fillMaxWidth().zIndex(if (lifted) 1f else 0f).onGloballyPositioned {
                        centers[index] = it.positionInRoot().y + it.size.height / 2f + scroll.value
                    }
                ) {
                    ExerciseField(
                        round = index + 1,
                        name = name,
                        modifier = Modifier.fillMaxWidth().graphicsLayer {
                            translationY = if (lifted) dragDelta + scroll.value - startScroll else 0f
                        }.background(if (lifted) colors.surfaceVariant else colors.background, MaterialTheme.shapes.medium),
                        handleModifier = Modifier.pointerInput(index, config.rounds) {
                            detectVerticalDragGestures(
                                onDragStart = {
                                    startScroll = scroll.value
                                    touchStartY = centers[index] - startScroll
                                    dragDelta = 0f
                                    dragging = index
                                },
                                onVerticalDrag = { _, amount -> dragDelta += amount },
                                onDragCancel = { dragging = -1 },
                                onDragEnd = {
                                    val target = centers[index] + dragDelta + scroll.value - startScroll
                                    val to = centers.indices.minBy { abs(centers[it] - target) }
                                    dragging = -1
                                    currentMove(index, to)
                                }
                            )
                        },
                        moveUp = if (index > 0) ({ move(index, index - 1) }) else null,
                        moveDown = if (index < names.lastIndex) ({ move(index, index + 1) }) else null,
                        onNameChange = { names = ArrayList(names).apply { set(index, it) } }
                    )
                }
            }
        }
        HubActionButton(
            label = "Сохранить",
            onClick = {
                focus.clearFocus()
                val remaining = if (keepOverflow) overflow else emptyList()
                onSave((names.map(String::trim) + remaining).withoutTrailingEmptyRounds())
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap)
        )
    }

    if (confirmClear || confirmExit) {
        val clearing = confirmClear
        fun dismiss() {
            confirmClear = false
            confirmExit = false
        }
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Text(if (clearing) "Очистить все названия?" else "Выйти без сохранения?") },
            text = {
                Text(
                    when {
                        !clearing -> "Изменения упражнений не будут сохранены."
                        keepOverflow && overflow.isNotEmpty() ->
                            "Будут очищены и названия, сохранённые за пределами текущих раундов."
                        else -> "Названия будут удалены после сохранения."
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    dismiss()
                    if (clearing) {
                        names = ArrayList(List(config.rounds) { "" })
                        keepOverflow = false
                    } else {
                        onBack()
                    }
                }) { Text(if (clearing) "Очистить" else "Выйти") }
            },
            dismissButton = { TextButton(onClick = ::dismiss) { Text("Отмена") } }
        )
    }
}

@Composable
private fun ExerciseField(
    round: Int,
    name: String,
    modifier: Modifier,
    handleModifier: Modifier,
    moveUp: (() -> Unit)?,
    moveDown: (() -> Unit)?,
    onNameChange: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(48.dp).testTag("tabata-drag-$round")
                .semantics {
                    customActions = buildList {
                        moveUp?.let { move ->
                            add(CustomAccessibilityAction("Переместить выше") { move(); true })
                        }
                        moveDown?.let { move ->
                            add(CustomAccessibilityAction("Переместить ниже") { move(); true })
                        }
                    }
                }.then(handleModifier),
            contentAlignment = Alignment.Center
        ) {
            OutlineIcon(HubIcon.DRAG, "Порядок: раунд $round", color = colors.onSurfaceVariant)
        }
        OutlinedTextField(
            value = name,
            onValueChange = { text ->
                val input = text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
                if (input.length <= TabataConfig.MAX_ROUND_NAME_LENGTH && input.none(Char::isISOControl)) {
                    onNameChange(input)
                }
            },
            label = { Text("Раунд $round") },
            singleLine = true,
            trailingIcon = if (name.isEmpty()) null else {
                {
                    IconButton(onClick = { onNameChange("") }) {
                        OutlineIcon(HubIcon.CLOSE, "Очистить раунд $round", size = 20.dp)
                    }
                }
            },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            shape = MaterialTheme.shapes.medium,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = colors.surface,
                unfocusedContainerColor = colors.surface,
                unfocusedBorderColor = colors.outlineVariant
            ),
            modifier = Modifier.weight(1f).testTag("tabata-exercise-$round")
        )
    }
}

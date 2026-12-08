package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.ui.theme.HubActionButton
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubSpacing

@Composable
internal fun TabataExerciseEditor(
    initial: List<String>?,
    onDismiss: () -> Unit,
    onConfirm: (List<String>?) -> Unit
) {
    var text by rememberSaveable { mutableStateOf(initial.orEmpty().joinToString("\n")) }
    val names = remember(text) { text.lineSequence().map(String::trim).filter(String::isNotEmpty).toList() }
    val maxCount = TabataConfig.MAX_ROUND_NAMES
    val maxLength = TabataConfig.MAX_ROUND_NAME_LENGTH
    val error = when {
        names.size > maxCount -> "Введите не более $maxCount упражнений"
        names.any { it.length > maxLength } -> "Сократите длинные названия до $maxLength символов"
        names.any { it.any(Char::isISOControl) } -> "Удалите табуляцию и управляющие символы из названий"
        else -> null
    }
    val colors = MaterialTheme.colorScheme
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        val focus = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        Column(
            Modifier.fillMaxSize().background(colors.background).safeDrawingPadding().imePadding()
        ) {
            HubHeader("Упражнения", onBack = onDismiss)
            Column(
                Modifier.fillMaxWidth().weight(1f).padding(horizontal = HubSpacing.page).padding(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
            ) {
                Text("По одному упражнению в строке", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    textStyle = MaterialTheme.typography.headlineSmall,
                    placeholder = {
                        Text("Приседания\nПланка", style = MaterialTheme.typography.headlineSmall)
                    },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    isError = error != null,
                    shape = MaterialTheme.shapes.medium,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = colors.surface,
                        unfocusedContainerColor = colors.surface,
                        unfocusedBorderColor = colors.outlineVariant
                    ),
                    modifier = Modifier.fillMaxWidth().weight(1f).focusRequester(focus).testTag("tabata-exercise-names")
                )
                error?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodyMedium) }
                HubActionButton(
                    label = "Сохранить",
                    onClick = { keyboard?.hide(); onConfirm(names.ifEmpty { null }) },
                    enabled = error == null,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        LaunchedEffect(Unit) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
}

@Composable
internal fun TabataExerciseNames(session: TimerSession?, config: TabataConfig) {
    val current = session?.currentLabel()
    val next = session?.nextLabel() ?: when {
        session == null -> config.nameForWorkRound(1)
        session.phase == TimerPhase.WORK && session.round < config.rounds -> config.nameForWorkRound(session.round + 1)
        session.phase == TimerPhase.WORK && session.cycle < config.cycles -> config.nameForWorkRound(1)
        else -> null
    }
    if (current == null && next == null) return
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        current?.let {
            Text(
                it,
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                textAlign = TextAlign.Center
            )
        }
        next?.let {
            Text("Далее", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                it,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
        }
    }
}

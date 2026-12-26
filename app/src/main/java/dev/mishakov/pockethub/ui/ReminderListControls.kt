package dev.mishakov.pockethub.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.OutlineIcon

@Composable
internal fun ReminderListHeader(
    searching: Boolean,
    query: String,
    selected: ReminderTab,
    counts: Map<ReminderTab, Int>,
    onSearch: () -> Unit,
    onQuery: (String) -> Unit,
    onSelect: (ReminderTab) -> Unit,
    onBack: () -> Unit,
    onDiagnostics: () -> Unit,
    onAdd: () -> Unit,
    weekMode: Boolean = false,
    onMode: (Boolean) -> Unit = {},
    inboxMode: Boolean = false, inboxCount: Int = 0, onInbox: () -> Unit = {}
) {
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    Column {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 370.dp || LocalDensity.current.fontScale > 1.15f
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    OutlineIcon(HubIcon.BACK, if (searching) "Закрыть поиск" else "Назад")
                }
                Text("Напоминания", modifier = Modifier.weight(1f),
                    style = if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleLarge)
                if (!weekMode && !inboxMode) IconButton(onClick = if (searching) onBack else onSearch) {
                    OutlineIcon(if (searching) HubIcon.CLOSE else HubIcon.SEARCH,
                        if (searching) "Скрыть поиск" else "Поиск", size = 21.dp)
                }
                IconButton(onClick = onDiagnostics) {
                    OutlineIcon(HubIcon.INFO, "Диагностика уведомлений", color = colors.onSurfaceVariant, size = 20.dp)
                }
                if (!inboxMode) IconButton(onClick = onAdd) { OutlineIcon(HubIcon.ADD, "Добавить напоминание") }
            }
        }
        if (searching) {
            val requester = remember { FocusRequester() }
            OutlinedTextField(
                value = query, onValueChange = onQuery,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp)
                    .focusRequester(requester).testTag("reminder-search"),
                singleLine = true, placeholder = { Text("Поиск по названию") },
                leadingIcon = { OutlineIcon(HubIcon.SEARCH, size = 20.dp) },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton(onClick = { onQuery(""); requester.requestFocus() }) {
                        OutlineIcon(HubIcon.CLOSE, "Очистить поиск", size = 18.dp)
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                shape = MaterialTheme.shapes.medium
            )
            LaunchedEffect(Unit) { requester.requestFocus() }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Список", "Неделя", "Inbox $inboxCount").forEachIndexed { index, label ->
                androidx.compose.material3.FilterChip(
                    selected = if (index == 2) inboxMode else !inboxMode && weekMode == (index == 1),
                    onClick = { if (index == 2) onInbox() else onMode(index == 1) }, label = { Text(label) },
                    modifier = Modifier.weight(1f).testTag("reminder-mode-$index"))
            }
        }
        if (!weekMode && !inboxMode) Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            ReminderTab.visible.forEach { tab ->
                val chosen = selected == tab
                Box(
                    Modifier.testTag("reminder-tab-${tab.name}").selectable(chosen, role = Role.Tab) {
                        focus.clearFocus()
                        onSelect(tab)
                    }.heightIn(min = 48.dp).widthIn(min = 48.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(buildAnnotatedString {
                        append(tab.label)
                        withStyle(SpanStyle(color = colors.onSurfaceVariant, fontWeight = FontWeight.Normal)) {
                            append(" " + counts.getValue(tab))
                        }
                    }, Modifier.padding(horizontal = 7.dp), maxLines = 1, style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (chosen) colors.primary else colors.onSurfaceVariant)
                    if (chosen) HorizontalDivider(Modifier.align(Alignment.BottomCenter).widthIn(max = 44.dp),
                        thickness = 2.dp, color = colors.primary)
                }
            }
        }
    }
}

@Composable
internal fun ReminderListEmpty(tab: ReminderTab, hasTerm: Boolean) {
    val colors = MaterialTheme.colorScheme
    val icon = when {
        hasTerm -> HubIcon.SEARCH
        tab == ReminderTab.DISABLED -> HubIcon.PAUSE
        else -> HubIcon.BELL
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlineIcon(icon, color = colors.outline, size = 32.dp)
        Text(when {
            hasTerm -> "Ничего не найдено"
            tab == ReminderTab.DISABLED -> "Нет выключенных напоминаний"
            else -> "Нет напоминаний"
        }, style = MaterialTheme.typography.titleMedium)
        if (!hasTerm && tab != ReminderTab.DISABLED) {
            Text("Нажмите +, чтобы создать первое напоминание.",
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ReminderListMenu(
    disabled: Boolean,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onToggle: () -> Unit,
    onDelete: () -> Unit, onInbox: (() -> Unit)? = null, inboxLabel: String = "В Inbox"
) {
    DropdownMenu(expanded = true, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("Редактировать") }, leadingIcon = { OutlineIcon(HubIcon.EDIT, size = 20.dp) },
            onClick = { onDismiss(); onEdit() }
        )
        DropdownMenuItem(
            text = { Text(if (disabled) "Включить" else "Выключить") },
            leadingIcon = { OutlineIcon(if (disabled) HubIcon.PLAY else HubIcon.PAUSE, size = 20.dp) },
            onClick = { onDismiss(); onToggle() }
        )
        if (onInbox != null) DropdownMenuItem(text = { Text(inboxLabel) }, onClick = { onDismiss(); onInbox() })
        HorizontalDivider()
        DropdownMenuItem(
            text = { Text("Удалить", color = MaterialTheme.colorScheme.error) },
            leadingIcon = { OutlineIcon(HubIcon.DELETE, color = MaterialTheme.colorScheme.error, size = 20.dp) },
            onClick = { onDismiss(); onDelete() }
        )
    }
}

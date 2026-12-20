package dev.mishakov.pockethub.ui.shopping

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.R

internal enum class SharedListsConnection { UNAVAILABLE, DISCONNECTED, VERIFIED }

internal data class SharedListsPreferences(
    val enabled: Boolean = true,
    val added: Boolean = true,
    val edited: Boolean = false,
    val completed: Boolean = false,
    val removed: Boolean = false,
    val names: Boolean = true,
)

internal data class SharedListsItemUi(val id: String, val title: String, val quantity: String?, val done: Boolean, val new: Boolean = false)
internal data class SharedListsRowUi(
    val id: String,
    val title: String,
    val unseenCursor: String? = null,
    val items: List<SharedListsItemUi> = emptyList(),
    val muted: Boolean = false,
)

/** Callback contract; this presentation layer never persists, uploads, or grants permissions. */
internal data class SharedListsUi(
    val connection: SharedListsConnection = SharedListsConnection.UNAVAILABLE,
    val provider: String? = null,
    val folder: String? = null,
    val participants: String? = null,
    val rows: List<SharedListsRowUi> = emptyList(),
    val preferences: SharedListsPreferences? = null,
    val chooseFolder: (() -> Unit)? = null,
    val manageAccess: (() -> Unit)? = null,
    val savePreferences: ((SharedListsPreferences) -> Unit)? = null,
    val openList: ((String, String?) -> Unit)? = null,
    val create: (() -> Unit)? = null,
    val copyToPersonal: ((String) -> Unit)? = null,
    val setMuted: ((String, Boolean) -> Unit)? = null,
    val edit: ((String) -> Unit)? = null,
    val makeShared: ((String) -> Unit)? = null,
    val copyPersonal: ((String) -> Unit)? = null,
) {
    val verified: Boolean get() = connection == SharedListsConnection.VERIFIED
}

@Composable
private fun SharedUnreadDot() {
    Surface(modifier = Modifier.size(7.dp), shape = CircleShape, color = MaterialTheme.colorScheme.primary) {}
}

@Composable
private fun SharedUnreadLabel(label: String, unread: Boolean) {
    val unreadText = stringResource(R.string.shopping_share_unread)
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = if (unread) Modifier.semantics { stateDescription = unreadText } else Modifier) {
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (unread) SharedUnreadDot()
    }
}

@Composable
internal fun SharedListsSelector(shared: Boolean, unseen: Boolean, select: (Boolean) -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(Modifier.padding(horizontal = 3.dp).selectableGroup()) {
            listOf(false, true).forEach { isShared ->
                val selected = shared == isShared
                Surface(
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        .selectable(selected = selected, role = Role.Tab, onClick = { select(isShared) })
                        .testTag(if (isShared) "shopping-shared-segment" else "shopping-personal-segment")
                        .padding(vertical = 3.dp),
                    shape = RoundedCornerShape(9.dp),
                    color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                ) {
                    Box(Modifier.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                        SharedUnreadLabel(stringResource(if (isShared) R.string.shopping_share_shared
                            else R.string.shopping_share_personal), isShared && unseen)
                    }
                }
            }
        }
    }
}

@Composable
internal fun SharedListsPane(state: SharedListsUi, modifier: Modifier = Modifier) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var connection by remember { mutableStateOf(false) }
    var preferences by remember { mutableStateOf(false) }
    var actions by remember { mutableStateOf(false) }
    val list = state.rows.firstOrNull { it.id == selected }.takeIf { state.verified }

    Column(modifier.fillMaxWidth().testTag("shopping-shared-pane")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { connection = true }, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.shopping_share_sync), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (state.preferences != null && state.savePreferences != null)
                TextButton(onClick = { preferences = true }) { Text(stringResource(R.string.shopping_share_notifs)) }
        }
        if (!state.verified) {
            Text(stringResource(if (state.connection == SharedListsConnection.UNAVAILABLE)
                R.string.shopping_share_unavailable else R.string.shopping_share_disconnected),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("shopping-shared-disconnected"),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (state.connection == SharedListsConnection.UNAVAILABLE) PairCheckButton()
            state.chooseFolder?.let { choose ->
                Button(choose, Modifier.padding(horizontal = 16.dp)) { Text(stringResource(R.string.shopping_share_select)) }
            }
        } else {
            LazyRow(contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(state.rows, key = { it.id }) { row ->
                    FilterChip(selected == row.id, {
                        selected = row.id
                        // Mark only indicated cursor as seen; do not clear another concurrent change.
                        state.openList?.invoke(row.id, row.unseenCursor)
                    }, { SharedUnreadLabel(row.title, row.unseenCursor != null) },
                        modifier = Modifier.widthIn(max = 210.dp).testTag("shopping-shared-list-" + row.id))
                }
                state.create?.let { action ->
                    item { TextButton(action) { Text(stringResource(R.string.shopping_share_create)) } }
                }
            }
            if (list == null) Text(stringResource(R.string.shopping_share_select_list), Modifier.padding(16.dp))
            else {
                Box(Modifier.padding(horizontal = 12.dp)) {
                    TextButton(onClick = { actions = true }) { Text(stringResource(R.string.shopping_manage_list)) }
                    DropdownMenu(expanded = actions, onDismissRequest = { actions = false }) {
                        state.edit?.let { edit ->
                            DropdownMenuItem(text = { Text(stringResource(R.string.shopping_share_edit_list)) },
                                onClick = { actions = false; edit(list.id) })
                        }
                        state.copyToPersonal?.let { copy ->
                            DropdownMenuItem(text = { Text(stringResource(R.string.shopping_share_personal_copy)) },
                                onClick = { actions = false; copy(list.id) })
                        }
                        state.setMuted?.let { mute ->
                            DropdownMenuItem(text = { Text(stringResource(if (list.muted)
                                R.string.shopping_share_unmute else R.string.shopping_share_mute)) },
                                onClick = { actions = false; mute(list.id, !list.muted) })
                        }
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(list.items, key = { it.id }) { row ->
                        Surface(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 1.dp),
                            color = if (row.new) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
                            contentColor = if (row.new) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = row.done, onCheckedChange = null, enabled = false,
                                    modifier = Modifier.padding(end = 4.dp))
                                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(row.title, Modifier.weight(1f, fill = false), maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        textDecoration = if (row.done) TextDecoration.LineThrough else TextDecoration.None)
                                    if (row.new) SharedUnreadDot()
                                }
                                row.quantity?.takeIf { it.isNotBlank() }?.let {
                                    Text(it, Modifier.widthIn(max = 88.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        if (!row.new) ShoppingRowDivider()
                    }
                }
            }
        }
    }

    val close = stringResource(android.R.string.cancel)
    if (connection) AlertDialog(onDismissRequest = { connection = false },
        title = { Text(stringResource(R.string.shopping_share_sync)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.shopping_share_provider, state.provider ?: "—"))
            Text(stringResource(R.string.shopping_share_folder, state.folder ?: "—"))
            if (state.verified && state.participants != null)
                Text(stringResource(R.string.shopping_share_participants, state.participants))
            if (!state.verified) Text(stringResource(R.string.shopping_share_unavailable))
            state.chooseFolder?.let { choose ->
                TextButton(onClick = { connection = false; choose() }) { Text(stringResource(R.string.shopping_share_select)) }
            }
            if (state.verified) state.manageAccess?.let { manage ->
                TextButton(onClick = { connection = false; manage() }) { Text(stringResource(R.string.shopping_share_manage_access)) }
            }
        } },
        confirmButton = { TextButton(onClick = { connection = false }) { Text(close) } })
    val prefs = state.preferences
    val save = state.savePreferences
    if (preferences && prefs != null && save != null) {
        AlertDialog(onDismissRequest = { preferences = false },
            title = { Text(stringResource(R.string.shopping_share_notifs)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                SharedSwitch(R.string.shopping_share_notify_enabled, prefs.enabled) { save(prefs.copy(enabled = it)) }
                SharedSwitch(R.string.shopping_share_notify_added, prefs.added, prefs.enabled) { save(prefs.copy(added = it)) }
                SharedSwitch(R.string.shopping_share_notify_edited, prefs.edited, prefs.enabled) { save(prefs.copy(edited = it)) }
                SharedSwitch(R.string.shopping_share_notify_completed, prefs.completed, prefs.enabled) { save(prefs.copy(completed = it)) }
                SharedSwitch(R.string.shopping_share_notify_removed, prefs.removed, prefs.enabled) { save(prefs.copy(removed = it)) }
                SharedSwitch(R.string.shopping_share_notify_names, prefs.names, prefs.enabled) { save(prefs.copy(names = it)) }
            } },
            confirmButton = { TextButton(onClick = { preferences = false }) { Text(close) } })
    }
}

@Composable
private fun SharedSwitch(label: Int, checked: Boolean, enabled: Boolean = true, toggle: (Boolean) -> Unit) {
    val text = stringResource(label)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
        value = checked, enabled = enabled, role = Role.Switch, onValueChange = toggle),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

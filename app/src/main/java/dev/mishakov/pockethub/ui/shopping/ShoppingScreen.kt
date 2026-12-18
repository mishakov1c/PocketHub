package dev.mishakov.pockethub.ui.shopping

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.R
import dev.mishakov.pockethub.shopping.*
import dev.mishakov.pockethub.sync.transport.ShoppingCreateOnlyUnverified
import dev.mishakov.pockethub.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext

private class ShoppingDraftChanged : IllegalStateException()

private data class ShoppingEditor(val listId: String?, val itemId: String? = null, val lists: Boolean = false, val draftTitle: String = "")
private data class ShoppingConfirm(val listId: String, val itemId: String? = null, val clear: Boolean = false)

private fun <T> List<T>.shift(index: Int, by: Int): List<T> {
    if (index !in indices) return this
    val destination = (index + by).coerceIn(indices)
    if (destination == index) return this
    return toMutableList().apply { add(destination, removeAt(index)) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ShoppingScreen(onBack: () -> Unit, local: ShoppingLocal? = null, transfer: ShoppingCloud? = null,
    onOpenCloudSettings: (() -> Unit)? = null, sharedUi: SharedListsUi = SharedListsUi()) {
    var showShared by rememberSaveable { mutableStateOf(false) }
    var sharedConsent by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current.applicationContext
    val disk = remember(context, local) { local ?: ShoppingLocal(context) }
    val cloud = remember(disk, transfer) { transfer ?: shoppingCloud(context, disk) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var state by remember { mutableStateOf<ShoppingLocalState?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<ShoppingEditor?>(null) }
    var confirmation by remember { mutableStateOf<ShoppingConfirm?>(null) }
    var menu by remember { mutableStateOf<String?>(null) }
    var details by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<ShoppingPreview?>(null) }
    var privateConfirmed by remember { mutableStateOf(false) }
    var cloudBusy by remember { mutableStateOf(false) }
    var lastSuccess by rememberSaveable { mutableStateOf<Long?>(null) }
    var cloudMessage by remember { mutableIntStateOf(0) }
    fun cloudError(e: Exception): Int = when (e) {
        is ShoppingNotConnected, is ShoppingAccountChanged -> R.string.shopping_unavailable
        is ShoppingIncompleteV2 -> R.string.shopping_incomplete
        is ShoppingCreateOnlyUnverified -> R.string.shopping_unsafe_provider
        else -> R.string.shopping_sync_failed
    }
    fun cloudAction(action: suspend () -> Unit) {
        if (cloudBusy) return
        cloudBusy = true
        cloudMessage = 0
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                cloudMessage = cloudError(e)
                try { state = withContext(Dispatchers.IO) { disk.read() } }
                catch (readError: CancellationException) { throw readError }
                catch (_: Exception) { failed = true }
            } finally { cloudBusy = false }
        }
    }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(disk, retry) {
        try {
            state = withContext(Dispatchers.IO) { disk.read() }
            failed = false
            if (transfer == null) withContext(Dispatchers.IO) { ShoppingSyncScheduler.request(context) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    LaunchedEffect(disk) {
        disk.changes.collect {
            try { state = withContext(Dispatchers.IO) { disk.read() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
        }
    }
    fun change(moved: ShoppingEntity? = null, after: (suspend (ShoppingLocalState) -> Unit)? = null, f: (ShoppingLocalState) -> ShoppingLocalState) {
        if (busy || state == null) return
        busy = true
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    disk.mutate(moved, f).also { saved ->
                        if (transfer == null && saved.history?.active == true && saved.history.pending > 0) {
                            ShoppingSyncScheduler.request(context, pendingOnly = true)
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val message = if (e is ShoppingDraftChanged) R.string.shopping_changed else R.string.shopping_save_failed
                scope.launch { snackbar.showSnackbar(context.getString(message)) }
                null
            } finally { busy = false }
            if (result != null) {
                state = result

                after?.invoke(result)
            }
        }
    }
    val providerName by produceState<String?>(null, context, details) {
        if (details && transfer == null) value = withContext(Dispatchers.IO) {
            runCatching { AndroidSyncConfigSource(context).load()?.provider?.title }.getOrNull()
        }
    }
    val snapshot = state
    val history = snapshot?.history
    val conflicts = remember(history) {
        history?.takeIf { it.active }?.replica()?.projection?.values.orEmpty()
            .filter { it.conflicts.isNotEmpty() || it.deleteVsEdit.isNotEmpty() }
    }
    val synced = history?.active == true && lastSuccess != null &&
        history.pending == 0 && conflicts.isEmpty()
    val list = snapshot?.lists?.firstOrNull { it.id == snapshot?.selectedListId } ?: snapshot?.lists?.firstOrNull()
    fun moveList(id: String, step: Int) = change(moved = ShoppingEntity(id, null)) { s ->
        s.copy(lists = s.lists.shift(s.lists.indexOfFirst { it.id == id }, step))
    }
    fun moveItem(id: String, step: Int) {
        val target = list ?: return
        change(moved = ShoppingEntity(target.id, id)) { s -> s.copy(lists = s.lists.map { l ->
            if (l.id != target.id) l else {
                val item = l.items.firstOrNull { it.id == id } ?: return@map l
                val peers = l.items.filter { it.purchased == item.purchased }
                val moved = peers.shift(peers.indexOfFirst { it.id == id }, step).iterator()
                l.copy(items = l.items.map { if (it.purchased == item.purchased) moved.next() else it })
            }
        }) }
    }
    fun mark(item: ShoppingLocalItem, checked: Boolean) {
        val id = list?.id ?: return
        change(after = { next ->
            val changed = next.lists.firstOrNull { it.id == id }?.items?.firstOrNull { it.id == item.id }
            if (changed != null && changed.revision != item.revision && changed.purchased == checked) {
                if (snackbar.showSnackbar(context.getString(if (checked) R.string.shopping_checked else R.string.shopping_needed),
                    context.getString(R.string.shopping_undo)) == SnackbarResult.ActionPerformed) {
                    change { it.undoItem(id, changed.revision, item) }
                }
            }
        }) { s -> s.copy(lists = s.lists.map { l ->
            if (l.id != id) l else l.copy(items = l.items.map { current ->
                if (current.id == item.id && current.revision == item.revision)
                    current.copy(purchased = checked) else current
            })
        }) }
    }

    var quickTitle by rememberSaveable(list?.id) { mutableStateOf("") }
    var quickQuantity by rememberSaveable(list?.id) { mutableStateOf("") }
    val normalizedQuantity = quickQuantity.trim()
    val validQuantity = normalizedQuantity.length <= 40 && normalizedQuantity.none(Char::isISOControl)
    val quickFocus = remember(list?.id) { FocusRequester() }
    val normalizedQuickTitle = quickTitle.trim()
    val validQuickTitle = normalizedQuickTitle.isNotEmpty() && normalizedQuickTitle.length <= 100 &&
        normalizedQuickTitle.none(Char::isISOControl)

    fun addQuickItem() {
        val target = list ?: return
        if (!validQuickTitle || !validQuantity || busy) return
        val item = ShoppingLocalItem(title = normalizedQuickTitle, quantity = normalizedQuantity.ifBlank { null })
        change(after = { quickTitle = ""; quickQuantity = ""; quickFocus.requestFocus() }) { current ->
            if (current.lists.none { it.id == target.id }) throw ShoppingDraftChanged()
            current.copy(lists = current.lists.map { row ->
                if (row.id == target.id) row.copy(items = row.items + item) else row
            })
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, bottomBar = {
        if (!showShared && snapshot != null) Surface(
            modifier = Modifier.imePadding().navigationBarsPadding(),
            color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp
        ) {
            if (list == null) {
                Button(onClick = { editor = ShoppingEditor(null, lists = true) },
                    enabled = !busy, modifier = Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 48.dp).testTag("shopping-add")) {
                    OutlineIcon(HubIcon.ADD)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.shopping_new_list))
                }
            } else {
                Column {
                    ShoppingRowDivider()
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedTextField(value = quickTitle, onValueChange = { quickTitle = it },
                            enabled = !busy, singleLine = true,
                            placeholder = { Text(stringResource(R.string.shopping_add_hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            isError = quickTitle.isNotBlank() && !validQuickTitle,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { addQuickItem() }),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).focusRequester(quickFocus).testTag("shopping-quick-name"))
                        OutlinedTextField(quickQuantity, { quickQuantity = it }, enabled = !busy,
                            singleLine = true, placeholder = { Text(stringResource(R.string.shopping_quantity_short),
                                maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            isError = !validQuantity, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { addQuickItem() }),
                            modifier = Modifier.width(76.dp).testTag("shopping-composer-quantity"))
                        FilledIconButton(onClick = { addQuickItem() },
                            enabled = !busy && validQuickTitle && validQuantity,
                            modifier = Modifier.size(48.dp).testTag("shopping-quick-add")) {
                            OutlineIcon(HubIcon.ADD, stringResource(R.string.shopping_add))
                        }
                    }
                }
            }
        }
    }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).testTag("shopping-list")) {
            HubHeader(stringResource(R.string.shopping_title), onBack = onBack) {
                if (showShared) return@HubHeader
                val active = history?.active == true
                val (icon, label) = when {
                    cloudBusy -> HubIcon.REPEAT to R.string.shopping_sync_running
                    cloudMessage != 0 -> HubIcon.CLOUD_ALERT to R.string.shopping_sync_failed
                    conflicts.isNotEmpty() -> HubIcon.CLOUD_ALERT to R.string.shopping_conflicts
                    synced -> HubIcon.CLOUD_CHECK to R.string.shopping_sync_complete
                    active -> HubIcon.REPEAT to R.string.shopping_sync_on
                    else -> HubIcon.CLOUD_OFF to R.string.shopping_local_status
                }
                Box {
                    IconButton(onClick = { details = true }, modifier = Modifier.testTag("shopping-cloud")) {
                        if (cloudBusy) CircularProgressIndicator(Modifier.size(21.dp).semantics {
                            contentDescription = context.getString(R.string.shopping_sync_running)
                        }, strokeWidth = 2.dp)
                        else OutlineIcon(icon,
                            if (label == R.string.shopping_conflicts) stringResource(label, conflicts.size)
                            else if (cloudMessage != 0) stringResource(cloudMessage) else stringResource(label),
                            color = if (cloudMessage != 0 || conflicts.isNotEmpty()) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (list != null) Box {
                    IconButton(onClick = { menu = list.id }, modifier = Modifier.testTag("shopping-list-menu")) {
                        OutlineIcon(HubIcon.MORE_VERTICAL, stringResource(R.string.shopping_manage_list))
                    }
                    DropdownMenu(expanded = menu != null, onDismissRequest = { menu = null }) {
                        val id = menu ?: list.id
                        Text(snapshot?.lists?.firstOrNull { it.id == id }?.title ?: list.title,
                            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        ShoppingRowDivider()
                        DropdownMenuItem(text = { Text(stringResource(R.string.shopping_add)) },
                            onClick = { menu = null; editor = ShoppingEditor(list.id, draftTitle = quickTitle) },
                            modifier = Modifier.testTag("shopping-add-advanced"))
                        DropdownMenuItem(text = { Text(stringResource(R.string.shopping_rename_list)) },
                            leadingIcon = { OutlineIcon(HubIcon.EDIT) },
                            onClick = { menu = null; editor = ShoppingEditor(id, lists = true) })
                        sharedUi.copyPersonal?.let { copy ->
                            DropdownMenuItem(text = { Text(stringResource(R.string.shopping_share_copy)) },
                                onClick = { menu = null; copy(id) })
                        }
                        DropdownMenuItem(text = { Text(stringResource(R.string.shopping_share_make_common)) },
                            enabled = sharedUi.verified && sharedUi.makeShared != null && !busy,
                            onClick = { menu = null; sharedConsent = id },
                            modifier = Modifier.testTag("shopping-make-shared"))
                        if (snapshot?.lists?.firstOrNull { it.id == id }?.items?.any { it.purchased } == true) DropdownMenuItem(
                            text = { Text(stringResource(R.string.shopping_clear_confirm).removeSuffix("?"),
                                color = MaterialTheme.colorScheme.error) },
                            onClick = { menu = null; confirmation = ShoppingConfirm(id, clear = true) },
                            modifier = Modifier.testTag("shopping-clear-completed"))
                        ShoppingRowDivider()
                        DropdownMenuItem(text = { Text(stringResource(R.string.shopping_delete_list).removeSuffix("?"),
                            color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { OutlineIcon(HubIcon.DELETE, color = MaterialTheme.colorScheme.error) },
                            onClick = { menu = null; confirmation = ShoppingConfirm(id) })
                    }
                }
            }
            SharedListsSelector(showShared, sharedUi.verified && sharedUi.rows.any { it.unseenCursor != null }) {
                if (showShared != it) menu = null
                showShared = it
            }
            if (showShared) {
                SharedListsPane(sharedUi, Modifier.weight(1f))
                return@Column
            }
            if (snapshot == null) {
                if (failed) TextButton(onClick = { retry++ }) { Text(stringResource(R.string.shopping_load_failed)) }
                else CircularProgressIndicator(Modifier.padding(16.dp))
                return@Column
            }
            val editLabel = stringResource(R.string.shopping_manage_list)
            val earlier = stringResource(R.string.shopping_earlier)
            val later = stringResource(R.string.shopping_later)
            if (list == null) {
                Text(stringResource(R.string.shopping_no_lists), Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            val tabs = rememberLazyListState()
            LazyRow(state = tabs, contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().testTag("shopping-tabs")) {
                items(snapshot.lists, key = { it.id }) { tab ->
                    val select = { change { it.copy(selectedListId = tab.id) } }
                    FilterChip(selected = list?.id == tab.id, onClick = select,
                        label = { Text(tab.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.widthIn(max = 170.dp)
                            .reorderGesture(tab.id, horizontal = true, onMove = { moveList(tab.id, it) },
                                resolveMove = { distance ->
                                    val visible = tabs.layoutInfo.visibleItemsInfo.filter { it.key is String }
                                    val source = visible.firstOrNull { it.key == tab.id }
                                    if (source == null) 0 else {
                                        val target = source.offset + source.size / 2f + distance
                                        val closest = visible.minByOrNull { kotlin.math.abs(it.offset + it.size / 2f - target) }
                                        (closest?.index ?: source.index) - source.index
                                    }
                                })
                            .semantics {
                                customActions = listOf(
                                    CustomAccessibilityAction(editLabel) { menu = tab.id; true },
                                    CustomAccessibilityAction(earlier) { moveList(tab.id, -1); true },
                                    CustomAccessibilityAction(later) { moveList(tab.id, 1); true })
                            }.testTag("shopping-tab"))
                }
                item {
                    IconButton(onClick = { editor = ShoppingEditor(null, lists = true) }, enabled = !busy, modifier = Modifier.testTag("shopping-new-list")) {
                        OutlineIcon(HubIcon.ADD, stringResource(R.string.shopping_new_list))
                    }
                }

            }
            val purchased = list.items.filter { it.purchased }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                .testTag("shopping-progress"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.shopping_count, purchased.size, list.items.size),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LinearProgressIndicator(progress = { if (list.items.isEmpty()) 0f else
                    purchased.size.toFloat() / list.items.size },
                    modifier = Modifier.fillMaxWidth().height(3.dp))
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("shopping-rows")) {
                if (list.items.isEmpty()) item {
                    Text(stringResource(R.string.shopping_empty), Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(list.items.filterNot { it.purchased }, key = { it.id }) { item ->
                    ShoppingProductRow(item, !busy, { mark(item, it) },
                        { editor = ShoppingEditor(list.id, item.id) },
                        { confirmation = ShoppingConfirm(list.id, item.id) }, { moveItem(item.id, it) })
                }
                if (purchased.isNotEmpty()) {
                    stickyHeader(key = "purchased") {
                        Surface {
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { change { s -> s.copy(lists = s.lists.map {
                                    if (it.id == list.id) it.copy(purchasedCollapsed = !it.purchasedCollapsed) else it
                                }) } }, modifier = Modifier.weight(1f).testTag("shopping-purchased")) {
                                    Text(stringResource(R.string.shopping_purchased_count, purchased.size))
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (list.purchasedCollapsed) "▸" else "▾")
                                }
                            }
                        }
                    }
                    if (!list.purchasedCollapsed) items(purchased, key = { it.id }) { item ->
                        ShoppingProductRow(item, !busy, { mark(item, it) },
                            { editor = ShoppingEditor(list.id, item.id) },
                            { confirmation = ShoppingConfirm(list.id, item.id) }, { moveItem(item.id, it) })
                    }
                }
            }
        }
    }

    sharedConsent?.let { id ->
        val selectedForSharing = snapshot?.lists?.firstOrNull { it.id == id }
        if (selectedForSharing != null && sharedUi.verified && sharedUi.makeShared != null) {
            AlertDialog(onDismissRequest = { sharedConsent = null },
                title = { Text(stringResource(R.string.shopping_share_make_common)) },
                text = { Text(stringResource(R.string.shopping_share_consent, selectedForSharing.title)) },
                confirmButton = { TextButton(onClick = {
                    sharedConsent = null
                    sharedUi.makeShared.invoke(id)
                }) { Text(stringResource(R.string.shopping_share_make_common)) } },
                dismissButton = { TextButton(onClick = { sharedConsent = null }) { Text(stringResource(android.R.string.cancel)) } })
        }
    }

    if (details) {
        AlertDialog(onDismissRequest = { if (!cloudBusy) { details = false; preview = null } },
            title = { Text(stringResource(R.string.shopping_cloud)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()).testTag("shopping-cloud-status"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    providerName?.let { Text(stringResource(R.string.shopping_provider, it)) }
                    if (onOpenCloudSettings != null && !cloudBusy) TextButton(onClick = {
                        details = false
                        preview = null
                        onOpenCloudSettings()
                    }, modifier = Modifier.testTag("shopping-cloud-settings")) {
                        Text(stringResource(R.string.shopping_cloud_settings))
                    }
                    val enrollment = preview
                    when {
                        cloudBusy -> Text(stringResource(R.string.shopping_sync_running))
                        enrollment != null -> {
                            val staged = enrollment.staged.history
                            val count = staged?.replica()?.projection?.values.orEmpty()
                                .count { it.conflicts.isNotEmpty() || it.deleteVsEdit.isNotEmpty() }
                            Text(stringResource(R.string.shopping_preview,
                                enrollment.before.lists.sumOf { it.items.size },
                                enrollment.incoming.mapNotNull { it.entity.itemId }.distinct().size, count))
                            TextButton(onClick = { cloudAction { preview = null; state = cloud.enable(enrollment); lastSuccess = System.currentTimeMillis() } },
                                modifier = Modifier.testTag("shopping-enable-cloud")) {
                                Text(stringResource(R.string.shopping_confirm))
                            }
                        }
                        history?.active == true -> {
                            if (conflicts.isEmpty())
                                Text(stringResource(if (synced) R.string.shopping_sync_complete else R.string.shopping_sync_on))
                            lastSuccess?.let { time ->
                                val formatted = android.text.format.DateFormat.getDateFormat(context).format(time) + " " +
                                    android.text.format.DateFormat.getTimeFormat(context).format(time)
                                Text(stringResource(R.string.shopping_last_sync, formatted))
                            }
                            if (history.pending > 0) Text(stringResource(R.string.shopping_pending, history.pending))
                            TextButton(onClick = { cloudAction { state = cloud.sync(); lastSuccess = System.currentTimeMillis() } },
                                modifier = Modifier.testTag("shopping-sync-now")) {
                                Text(stringResource(R.string.shopping_sync_now))
                            }
                            TextButton(onClick = { cloudAction { state = cloud.disable(); lastSuccess = null
                                if (transfer == null) {
                                    ShoppingSyncScheduler.cancel(context)
                                    ShoppingPullScheduler.cancel(context)
                                } } },
                                modifier = Modifier.testTag("shopping-disable-cloud")) {
                                Text(stringResource(R.string.shopping_pause))
                            }
                            if (conflicts.isNotEmpty()) Text(stringResource(R.string.shopping_conflicts, conflicts.size))
                            conflicts.forEach { entry ->
                                Text(entry.title, style = MaterialTheme.typography.titleSmall)
                                if (entry.deleteVsEdit.isNotEmpty() || ShoppingField.DELETED in entry.conflicts) {
                                    TextButton(onClick = { cloudAction {
                                        state = cloud.choose(entry.entity, entry.heads, ShoppingField.DELETED, null, false)
                                    } }) { Text(stringResource(R.string.shopping_keep)) }
                                    TextButton(onClick = { cloudAction {
                                        state = cloud.choose(entry.entity, entry.heads, ShoppingField.DELETED, null, true)
                                    } }) { Text(stringResource(R.string.shopping_removed)) }
                                }
                                entry.conflicts.filterKeys { it != ShoppingField.DELETED }.forEach { (field, choices) ->
                                    choices.distinctBy { it.value }.forEach { candidate ->
                                        val label = when (val value = candidate.value) {
                                            is Boolean -> stringResource(if (value) R.string.shopping_checked else R.string.shopping_needed)
                                            is ShoppingPlace -> {
                                                val graph = history.replica().projection
                                                fun title(id: String?): String = id?.let { graph[ShoppingEntity(
                                                    if (entry.entity.itemId == null) it else entry.entity.listId,
                                                    if (entry.entity.itemId == null) null else it)]?.title }.orEmpty()
                                                val left = title(value.left)
                                                val right = title(value.right)
                                                when {
                                                    left.isNotBlank() -> stringResource(R.string.shopping_position_after, left)
                                                    right.isNotBlank() -> stringResource(R.string.shopping_position_before, right)
                                                    else -> stringResource(R.string.shopping_position_end)
                                                }
                                            }
                                            else -> value.toString().ifBlank { stringResource(R.string.shopping_no_quantity) }
                                        }
                                        TextButton(onClick = { cloudAction {
                                            state = cloud.choose(entry.entity, entry.heads, field, candidate.eventId)
                                        } }) { Text(label) }
                                    }
                                }
                            }
                        }
                        else -> {
                            Text(stringResource(R.string.shopping_sync_prompt))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val label = stringResource(R.string.shopping_private_confirm)
                                Checkbox(checked = privateConfirmed, onCheckedChange = { privateConfirmed = it },
                                    modifier = Modifier.testTag("shopping-confirm-private").semantics { contentDescription = label })
                                Text(label)
                            }
                            TextButton(enabled = privateConfirmed, onClick = { cloudAction { preview = cloud.preview() } },
                                modifier = Modifier.testTag("shopping-preview-cloud")) {
                                Text(stringResource(R.string.shopping_inspect))
                            }
                        }
                    }
                    if (cloudMessage != 0)
                        Text(stringResource(cloudMessage), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = { TextButton(enabled = !cloudBusy, onClick = { details = false; preview = null }) {
                Text(stringResource(R.string.shopping_close))
            } })
    }
    editor?.let { target -> key(target) {
        val editingList = snapshot?.lists?.firstOrNull { it.id == target.listId }
        val item = editingList?.items?.firstOrNull { it.id == target.itemId }
        val startingTitle = remember { editingList?.title }
        val startingRevision = remember { item?.revision }
        var name by remember { mutableStateOf(if (target.lists) startingTitle.orEmpty() else item?.title ?: target.draftTitle) }
        var quantity by remember { mutableStateOf(item?.quantity ?: if (!target.lists && target.itemId == null) quickQuantity else "") }
        val valid = name.isNotBlank() && name.trim().length <= 100 && quantity.trim().length <= 40 &&
            name.trim().none(Char::isISOControl) && quantity.trim().none(Char::isISOControl)
        val focus = androidx.compose.ui.focus.FocusRequester()
        val nameFocus = remember { focus }
        LaunchedEffect(Unit) { nameFocus.requestFocus() }
        fun save() {
            if (!valid || busy) return
            val id = java.util.UUID.randomUUID().toString()
            val text = name.trim()
            val amount = quantity.trim().ifBlank { null }
            change(after = {
                if (!target.lists && target.itemId == null) { quickTitle = ""; quickQuantity = "" }
                editor = null
            }) { s ->
                if (target.listId != null) {
                    val latest = s.lists.firstOrNull { it.id == target.listId } ?: throw ShoppingDraftChanged()
                    if (target.lists && latest.title != startingTitle) throw ShoppingDraftChanged()
                    if (target.itemId != null && (startingRevision == null ||
                        latest.items.firstOrNull { it.id == target.itemId }?.revision != startingRevision))
                        throw ShoppingDraftChanged()
                }
                if (target.lists && target.listId == null) s.copy(
                    lists = s.lists + ShoppingLocalList(id, text, emptyList(), false), selectedListId = id)
                else s.copy(lists = s.lists.map { current ->
                    if (current.id != target.listId) current
                    else if (target.lists) current.copy(title = text)
                    else if (target.itemId == null) current.copy(items = current.items +
                        ShoppingLocalItem(id, text, amount, false, java.util.UUID.randomUUID().toString()))
                    else current.copy(items = current.items.map { row ->
                        if (row.id == target.itemId)
                            row.copy(title = text, quantity = amount, revision = java.util.UUID.randomUUID().toString()) else row
                    })
                })
            }
        }
        AlertDialog(onDismissRequest = { if (!busy) editor = null },
            title = { Text(stringResource(if (target.lists) R.string.shopping_list_name else R.string.shopping_name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, singleLine = true, label = {
                        Text(stringResource(if (target.lists) R.string.shopping_list_name else R.string.shopping_name))
                    }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { save() }), modifier = Modifier.focusRequester(nameFocus).testTag("shopping-name"))
                    if (target.itemId != null && target.listId != null) TextButton(onClick = {
                        editor = null
                        confirmation = ShoppingConfirm(target.listId, target.itemId)
                    }) { Text(stringResource(R.string.shopping_delete)) }
                    if (!target.lists) OutlinedTextField(quantity, { quantity = it }, singleLine = true,
                        label = { Text(stringResource(R.string.shopping_quantity)) }, modifier = Modifier.testTag("shopping-quantity"))
                }
            }, confirmButton = { TextButton(onClick = ::save, enabled = valid && !busy, modifier = Modifier.testTag("shopping-save")) {
                Text(stringResource(R.string.shopping_save))
            } }, dismissButton = { TextButton(onClick = { editor = null }, enabled = !busy) { Text(stringResource(R.string.shopping_cancel)) } })
    } }
    confirmation?.let { action ->
        val title = if (action.clear) R.string.shopping_clear_confirm else if (action.itemId == null)
            R.string.shopping_delete_list else R.string.shopping_confirm_delete
        val startingList = remember(action) { snapshot?.lists?.firstOrNull { it.id == action.listId } }
        val observed = remember(action) {
            startingList?.items?.filter { it.purchased || it.id == action.itemId }.orEmpty()
                .associate { it.id to it.revision }
        }
        AlertDialog(onDismissRequest = { confirmation = null }, title = { Text(stringResource(title)) },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                change(after = { confirmation = null }) { s ->
                    val latest = s.lists.firstOrNull { it.id == action.listId } ?: throw ShoppingDraftChanged()
                    if (action.itemId != null && (observed[action.itemId] == null ||
                        latest.items.firstOrNull { it.id == action.itemId }?.revision != observed[action.itemId]))
                        throw ShoppingDraftChanged()
                    if (action.itemId == null && !action.clear) {
                        if (latest.copy(purchasedCollapsed = false) != startingList?.copy(purchasedCollapsed = false))
                            throw ShoppingDraftChanged()
                        val remaining = s.lists.filterNot { it.id == action.listId }
                        s.copy(lists = remaining,
                            selectedListId = s.selectedListId.takeIf { it != action.listId } ?: remaining.firstOrNull()?.id)
                    } else s.copy(lists = s.lists.map { l ->
                        if (l.id != action.listId) l else l.copy(items = l.items.filterNot {
                            observed[it.id] == it.revision && (it.id == action.itemId || (action.clear && it.purchased))
                        })
                    })
                }
            }, modifier = Modifier.testTag("shopping-confirm-delete")) { Text(stringResource(R.string.shopping_delete)) } },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text(stringResource(R.string.shopping_cancel)) } })
    }
}

@Composable
private fun Modifier.reorderGesture(key: String, horizontal: Boolean, onMove: (Int) -> Unit, resolveMove: ((Float) -> Int)? = null): Modifier {
    val move by rememberUpdatedState(onMove)
    val resolver by rememberUpdatedState(resolveMove)
    var displacement by remember(key) { mutableFloatStateOf(0f) }
    var held by remember(key) { mutableStateOf(false) }
    return zIndex(if (held) 1f else 0f).graphicsLayer {
        if (horizontal) translationX = displacement else translationY = displacement
        if (held) alpha = .9f
    }.pointerInput(key, horizontal) {
        var sum = 0f
        detectDragGesturesAfterLongPress(onDragStart = { sum = 0f; held = true },
            onDragCancel = { held = false; displacement = 0f }, onDragEnd = {
            held = false
            displacement = 0f
            val threshold = if (horizontal) 80.dp.toPx() else 50.dp.toPx()
            val steps = resolver?.invoke(sum) ?: kotlin.math.round(sum / threshold).toInt()
            if (steps != 0) move(steps)
        }) { change, drag ->
            change.consume()
            sum += if (horizontal) drag.x else drag.y
            displacement = sum
        }
    }
}

@Composable
private fun ShoppingProductRow(item: ShoppingLocalItem, enabled: Boolean, check: (Boolean) -> Unit,
    edit: () -> Unit, remove: () -> Unit, move: (Int) -> Unit) {
    var revealed by remember(item.id) { mutableStateOf(false) }
    val editLabel = stringResource(R.string.shopping_edit)
    val removeLabel = stringResource(R.string.shopping_delete)
    val earlier = stringResource(R.string.shopping_earlier)
    val later = stringResource(R.string.shopping_later)
    Box(Modifier.fillMaxWidth().heightIn(min = 50.dp)
        .reorderGesture(item.id, false, move)
        .pointerInput(item.id, enabled) {
            if (!enabled) return@pointerInput
            var sum = 0f
            detectHorizontalDragGestures(onDragStart = { sum = 0f }, onDragEnd = {
                if (sum < -32.dp.toPx()) revealed = true
                if (sum > 32.dp.toPx()) revealed = false
            }) { change, drag -> change.consume(); sum += drag }
        }.testTag("shopping-row"), contentAlignment = Alignment.CenterStart) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val label = stringResource(R.string.shopping_check_label, item.title)
            Box(Modifier.size(48.dp).testTag("shopping-check")
                .toggleable(item.purchased, enabled = enabled, role = Role.Checkbox, onValueChange = check)
                .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                if (item.purchased) OutlineIcon(HubIcon.CHECK, color = MaterialTheme.colorScheme.primary, size = 22.dp)
                else Surface(Modifier.size(19.dp), shape = androidx.compose.foundation.shape.CircleShape,
                    color = androidx.compose.ui.graphics.Color.Transparent,
                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {}
            }
            Row(Modifier.weight(1f).heightIn(min = 48.dp)
                .clickable(enabled = enabled, onClick = edit)
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction(editLabel) { edit(); true },
                        CustomAccessibilityAction(removeLabel) { remove(); true },
                        CustomAccessibilityAction(earlier) { move(-1); true },
                        CustomAccessibilityAction(later) { move(1); true })
                }.padding(end = 12.dp).testTag("shopping-edit"), verticalAlignment = Alignment.CenterVertically) {
                Text(item.title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = if (item.purchased) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    textDecoration = if (item.purchased) TextDecoration.LineThrough else TextDecoration.None)
                item.quantity?.takeIf(String::isNotBlank)?.let {
                    Text(it, Modifier.padding(start = 8.dp).widthIn(max = 88.dp), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        // matchParentSize children do not affect the measured Box dimensions.
        if (revealed) Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { revealed = false; edit() }, enabled = enabled,
                        modifier = Modifier.size(48.dp).testTag("shopping-swipe-edit")) {
                        OutlineIcon(HubIcon.EDIT, editLabel)
                    }
                    IconButton(onClick = { revealed = false; remove() }, enabled = enabled,
                        modifier = Modifier.size(48.dp).testTag("shopping-swipe-delete")) {
                        OutlineIcon(HubIcon.DELETE, removeLabel, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
    ShoppingRowDivider()
}

@Composable
internal fun ShoppingRowDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
}

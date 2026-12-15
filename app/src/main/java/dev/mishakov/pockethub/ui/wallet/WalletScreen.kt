package dev.mishakov.pockethub.ui.wallet

import android.Manifest
import android.content.ContentResolver
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubIconTile
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import dev.mishakov.pockethub.wallet.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val UNSUPPORTED_CODE = "Код не подходит. Выберите постоянный код карты, не платёжный или одноразовый."
private const val NO_CODE = "Код не распознан. Выберите чёткое изображение с одним кодом."
private const val DENIED = "Нет доступа к камере. Можно выбрать изображение без разрешения на съёмку."

@Composable
internal fun WalletScreen(
    onBack: () -> Unit,
    readPhoto: (ContentResolver, Uri) -> WalletCode? = ::readWalletPhoto,
    readIcon: (ContentResolver, Uri) -> WalletThumbnail = ::readWalletIcon,
    local: WalletStore? = null,
    transfer: WalletController? = null
) {
    val context = LocalContext.current
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val added = window != null && window.attributes.flags and flag == 0
        if (added) window?.addFlags(flag)
        onDispose { if (added) window?.clearFlags(flag) }
    }
    val store = remember(context, local) { local ?: WalletStore(context.applicationContext) }
    val controller = remember(store, transfer) { transfer ?: walletController(context, store) }
    val revision by WalletStore.changes.collectAsState()
    val ru = LocalConfiguration.current.locales[0].language == "ru"
    var cloud by rememberSaveable { mutableStateOf(false) }
    var syncState by remember { mutableStateOf<WalletStatus?>(null) }
    var attention by remember { mutableStateOf(false) }
    LaunchedEffect(controller) {
        if (transfer == null) WalletTransferJob.restore(context.applicationContext)
    }
    val scope = rememberCoroutineScope()
    var cards by remember { mutableStateOf<List<WalletCard>?>(null) }
    // Never put names, image URIs or payloads into saved instance state.
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    val editing = cards?.firstOrNull { it.id.toString() == editingId }
    var removing by remember { mutableStateOf<WalletCard?>(null) }
    var imported by remember { mutableStateOf<WalletCode?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var camera by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun closeEditor() {
        adding = false
        editingId = null
        imported = null
        removing = null
        error = null
    }
    fun change(action: suspend () -> List<WalletCard>) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                cards = action()
                closeEditor()
            } catch (e: CancellationException) {
                throw e
            } catch (_: CardChanged) {
                closeEditor()
                cards = null
                error = "Карта уже изменена. Откройте список заново."
            } catch (_: Exception) {
                removing = null
                error = if (cards == null) "Не удалось открыть кошелёк. Данные не перезаписаны."
                    else "Не удалось сохранить изменения. Повторите попытку."
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(controller, revision, cloud, editingId, adding, removing) {
        // A system picker result can arrive during Activity recreation. Never clear that draft.
        // Sync must never silently replace an editor's expected revision.
        if (cloud || (cards != null && (adding || editingId != null || removing != null))) return@LaunchedEffect
        try {
            cards = store.load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "Не удалось открыть кошелёк. Данные не перезаписаны."
        }
        try {
            syncState = controller.status()
            attention = transfer == null && WalletTransferJob.attention(context.applicationContext)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            syncState = null
            attention = true
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (adding) {
            camera = allowed
            error = if (allowed) null else DENIED
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null && !busy && adding) {
            busy = true
            error = null
            scope.launch {
                try {
                    val code = withContext(Dispatchers.IO) { readPhoto(context.contentResolver, uri) }
                    if (code == null) error = NO_CODE else imported = code
                } catch (e: CancellationException) {
                    throw e
                } catch (_: UnsupportedCode) {
                    error = UNSUPPORTED_CODE
                } catch (_: Exception) {
                    error = "Не удалось прочитать изображение. Выберите другое, до 16 МБ."
                } finally {
                    busy = false
                }
            }
        }
    }

    val shown = cards?.firstOrNull { it.id.toString() == selected }
    fun back() {
        when {
            busy -> Unit
            camera -> camera = false
            adding || editing != null -> closeEditor()
            shown != null -> selected = null
            else -> onBack()
        }
    }
    if (cloud) {
        WalletCloudPanel(controller, ru, attention) { cloud = false }
        return
    }
    BackHandler { back() }
    if (shown != null) {
        WalletDisplay(shown, ::back)
        return
    }
    val title = when {
        camera -> "Сканирование"
        editing != null -> "Изменить карту"
        adding -> "Новая карта"
        else -> "Кошелёк"
    }
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            HubHeader(title, onBack = ::back) {
                if (!adding && editing == null && cards != null && !camera) {
                    WalletWearShare(store, enabled = !busy)
                    IconButton(onClick = { error = null; adding = true }, enabled = !busy,
                        modifier = Modifier.testTag("wallet-add")) {
                        OutlineIcon(HubIcon.ADD, "Добавить карту", MaterialTheme.colorScheme.primary)
                    }
                }
            }
            if (!adding && editing == null && cards != null && !camera) {
                TextButton(onClick = { cloud = true; error = null }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("wallet-cloud")) {
                    val label = if (ru) "Синхронизация" else "Cloud sync"
                    val conflicts = syncState?.conflicts?.size ?: 0
                    val pending = syncState?.pending ?: 0
                    val hint = when {
                        conflicts > 0 -> if (ru) "Конфликты: $conflicts" else "Conflicts: $conflicts"
                        attention || syncState?.accountChanged == true -> if (ru) "Проверить" else "Check"
                        syncState?.active == true && pending > 0 -> if (ru) "В очереди: $pending" else "Pending: $pending"
                        syncState?.active == true -> if (ru) "Вкл." else "On"
                        else -> ""
                    }
                    Text(if (hint.isEmpty()) label else "$label · $hint")
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = HubSpacing.page, vertical = 6.dp)
                        .testTag("wallet-error"))
            }
            val draft = imported
            val old = editing
            val list = cards
            when {
                camera -> {
                    Text("Поместите в кадр один код целиком", Modifier.padding(HubSpacing.page))
                    WalletCamera(Modifier.fillMaxWidth().weight(1f).background(Color.Black),
                        onCode = { camera = false; imported = it },
                        onError = { camera = false; error = it })
                    TextButton(onClick = { camera = false }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                        Text("Другой способ")
                    }
                }
                old != null || draft != null -> WalletEditor(old, draft, busy, store, readIcon) { name, code, favorite, icon ->
                    change {
                        if (old == null) store.add(name, code, favorite, icon)
                        else store.edit(old, name, favorite, icon)
                    }
                }
                adding -> WalletImport(busy, onScan = {
                    error = null
                    // AndroidX returns synchronously if permission was already granted.
                    permission.launch(Manifest.permission.CAMERA)
                }, onPick = {
                    error = null
                    try {
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    } catch (_: Exception) {
                        error = "Не удалось открыть выбор изображений."
                    }
                })
                list == null && error == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                list == null -> if (!busy) TextButton(
                    onClick = { change { store.load() } }, modifier = Modifier.padding(HubSpacing.page)
                ) { Text("Повторить") }
                list.isEmpty() -> Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(HubSpacing.page)
                        .testTag("wallet-empty"), verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    HubIconTile(HubIcon.WALLET)
                    Text("Первая карта", style = MaterialTheme.typography.titleLarge)
                    Text("Добавьте постоянный штрихкод или QR-код, чтобы показывать его без интернета.")
                    Button(onClick = { adding = true }) { Text("Добавить карту") }
                }
                else -> WalletList(list, busy, store, onShow = { selected = it.id.toString() },
                    onFavorite = { card, favorite -> change { store.edit(card, card.name, favorite) } },
                    onEdit = { error = null; editingId = it.id.toString() }, onRemove = { removing = it })
            }
        }
    }
    removing?.let { card ->
        AlertDialog(
            onDismissRequest = { if (!busy) removing = null },
            title = { Text("Удалить карту?") },
            text = { Text("«" + card.name + "» будет удалена с телефона. " +
                if (syncState?.linked == true || attention) "При следующем обмене удаление получат другие устройства."
                else "Отменить это действие нельзя.") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { change { store.delete(card) } },
                    modifier = Modifier.testTag("wallet-confirm-delete")) {
                    Text("Удалить", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { removing = null },
                    modifier = Modifier.testTag("wallet-cancel-delete")) { Text("Отмена") }
            }
        )
    }
}

@Composable
private fun WalletImport(busy: Boolean, onScan: () -> Unit, onPick: () -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(HubSpacing.page),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Только постоянные карты", style = MaterialTheme.typography.titleMedium)
        Text("Подойдут карты магазинов и клубов. Не добавляйте платёжные, одноразовые и меняющиеся коды.")
        Button(onClick = onScan, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .testTag("wallet-camera")) {
            OutlineIcon(HubIcon.SCAN)
            Spacer(Modifier.width(10.dp))
            Text("Сканировать камерой")
        }
        OutlinedButton(onClick = onPick, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .testTag("wallet-photo")) {
            OutlineIcon(HubIcon.GALLERY)
            Spacer(Modifier.width(10.dp))
            Text("Выбрать изображение")
        }
        Text("QR, EAN-13, EAN-8, UPC-A и Code 128. Распознавание на телефоне. Фото не сохраняется.",
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun WalletAvatar(
    store: WalletStore, name: String, card: WalletCard?, tag: String,
    change: WalletIconChange = WalletIconChange.Keep
) {
    val id = card?.iconId
    key(id, change) {
        val image by produceState<android.graphics.Bitmap?>(null, store, id, change) {
            value = when (change) {
                WalletIconChange.Keep -> id?.let { store.thumbnail(it) }
                WalletIconChange.Remove -> null
                is WalletIconChange.Replace -> withContext(Dispatchers.IO) { change.image.preview() }
            }
        }
        val bitmap = image
        Surface(
            modifier = Modifier.size(42.dp).testTag(tag + if (bitmap == null) "-letter" else "-image"),
            shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer
        ) {
            Box(contentAlignment = Alignment.Center) {
                val label = name.trimStart()
                when {
                    bitmap != null -> Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize())
                    label.isNotEmpty() -> Text(
                        label.substring(0, Character.charCount(label.codePointAt(0))).uppercase(),
                        style = MaterialTheme.typography.titleMedium, maxLines = 1,
                        modifier = Modifier.clearAndSetSemantics { }
                    )
                    else -> OutlineIcon(HubIcon.WALLET)
                }
            }
        }
    }
}

@Composable
private fun FavoriteStar(
    checked: Boolean, enabled: Boolean, name: String, tag: String, onChange: (Boolean) -> Unit
) {
    val action = if (checked) "Убрать из избранного" else "Добавить в избранное"
    IconToggleButton(
        checked = checked, onCheckedChange = onChange, enabled = enabled,
        modifier = Modifier.testTag(tag).semantics {
            contentDescription = if (name.isBlank()) action else "$action: $name"
        }
    ) {
        if (checked) {
            Canvas(Modifier.size(24.dp)) {
                scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
                    drawPath(HubIcon.STAR.path, Color(0xFFE9A425))
                }
            }
        } else OutlineIcon(HubIcon.STAR, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun WalletEditor(
    old: WalletCard?, draft: WalletCode?, busy: Boolean, store: WalletStore,
    readIcon: (ContentResolver, Uri) -> WalletThumbnail,
    onSave: (String, WalletCode, Boolean, WalletIconChange) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember(old, draft) { mutableStateOf(old?.name.orEmpty()) }
    var code by remember(old, draft) { mutableStateOf(old?.code ?: requireNotNull(draft)) }
    var favorite by remember(old, draft) { mutableStateOf(old?.favorite == true) }
    var icon by remember(old, draft) { mutableStateOf<WalletIconChange>(WalletIconChange.Keep) }
    var reading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    // A separate picker, scoped to this editor. An icon is never scanned as a card code.
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null && !reading && !busy) {
            reading = true
            problem = null
            scope.launch {
                try {
                    val thumbnail = withContext(Dispatchers.IO) { readIcon(context.contentResolver, uri) }
                    icon = WalletIconChange.Replace(thumbnail)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    problem = "Не удалось открыть значок. Выберите изображение до 8 МБ, 32 Мп и 8192 пикселей по стороне."
                } finally { reading = false }
            }
        }
    }
    val enabled = !busy && !reading
    val hasIcon = icon is WalletIconChange.Replace || (icon == WalletIconChange.Keep && old?.iconId != null)
    Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(HubSpacing.page),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(code.format.title, style = MaterialTheme.typography.titleMedium)
        if (old == null) code.alternate()?.let { alternate ->
            Text("Одинаковые полосы читаются как UPC-A или EAN-13. Выберите формат по числу цифр на карте.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { code = alternate }, enabled = enabled) {
                Text("Использовать " + alternate.format.title + " (" + alternate.payload.length + " цифр)")
            }
        }
        OutlinedTextField(value = name, onValueChange = { if (it.length <= 60) name = it }, singleLine = true,
            label = { Text("Название карты") }, placeholder = { Text("Например, книжный магазин") },
            enabled = enabled, modifier = Modifier.fillMaxWidth().testTag("wallet-name"))
        Row(verticalAlignment = Alignment.CenterVertically) {
            FavoriteStar(favorite, enabled, name, "wallet-editor-favorite") { favorite = it }
            Text("Избранное", style = MaterialTheme.typography.bodyLarge)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            WalletAvatar(store, name, old, "wallet-preview", icon)
            Column(Modifier.weight(1f)) {
                OutlinedButton(onClick = {
                    problem = null
                    try { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                    catch (_: Exception) { problem = "Не удалось открыть выбор изображений." }
                }, enabled = enabled, modifier = Modifier.testTag("wallet-icon-pick")) {
                    Text(if (hasIcon) "Заменить значок" else "Выбрать значок")
                }
                if (hasIcon) TextButton(onClick = { icon = WalletIconChange.Remove; problem = null },
                    enabled = enabled, modifier = Modifier.testTag("wallet-icon-remove")) {
                    Text("Убрать значок")
                }
            }
        }
        if (reading) LinearProgressIndicator(Modifier.fillMaxWidth())
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("wallet-icon-error")) }
        Text("Сохранится только миниатюра на этом телефоне. Без значка будет первая буква названия.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = { onSave(name, code, favorite, icon) }, enabled = enabled && validCardName(name),
            modifier = Modifier.fillMaxWidth().testTag("wallet-save")) {
            Text("Сохранить")
        }
    }
}

@Composable
private fun WalletList(
    cards: List<WalletCard>, busy: Boolean, store: WalletStore, onShow: (WalletCard) -> Unit,
    onFavorite: (WalletCard, Boolean) -> Unit, onEdit: (WalletCard) -> Unit, onRemove: (WalletCard) -> Unit
) {
    val config = LocalConfiguration.current
    val locale = config.locales[0] ?: java.util.Locale.getDefault()
    val ordered = remember(cards, locale) { cards.walletOrder(locale) }
    val narrow = config.screenWidthDp < 390 || config.fontScale > 1.15f
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(HubSpacing.page),
        verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
        itemsIndexed(ordered, key = { _, card -> card.id.toString() }) { i, card ->
            HubCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).testTag("wallet-open-" + i)
                        .clickable(enabled = !busy, role = Role.Button) { onShow(card) }
                        .heightIn(min = 72.dp).padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        WalletAvatar(store, card.name, card, "wallet-avatar-" + i)
                        Column(Modifier.weight(1f)) {
                            Text(card.name, style = MaterialTheme.typography.titleMedium,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(card.code.format.title, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    FavoriteStar(card.favorite, !busy, card.name, "wallet-favorite-" + i) { onFavorite(card, it) }
                    val actions: @Composable () -> Unit = {
                        IconButton(onClick = { onEdit(card) }, enabled = !busy,
                            modifier = Modifier.testTag("wallet-edit-" + i)) {
                            OutlineIcon(HubIcon.EDIT, "Изменить карту " + card.name)
                        }
                        IconButton(onClick = { onRemove(card) }, enabled = !busy,
                            modifier = Modifier.testTag("wallet-delete-" + i)) {
                            OutlineIcon(HubIcon.DELETE, "Удалить карту " + card.name)
                        }
                    }
                    if (narrow) Column { actions() } else actions()
                }
            }
        }
    }
}

@Composable
private fun WalletDisplay(card: WalletCard, onBack: () -> Unit) {
    val matrix = remember(card) { runCatching { card.code.modules() }.getOrNull() }
    Surface(Modifier.fillMaxSize().testTag("wallet-viewer"), color = Color.White, contentColor = Color.Black) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            HubHeader(card.name, onBack = onBack)
            Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                if (matrix != null) {
                    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (matrix.width > maxOf(constraints.maxWidth, constraints.maxHeight) ||
                            matrix.height > minOf(constraints.maxWidth, constraints.maxHeight)) {
                            Text("Недостаточно места. Разверните окно на весь экран.")
                        } else {
                            Canvas(Modifier.fillMaxSize().testTag("wallet-symbol").semantics {
                                contentDescription = "Код карты, " + card.code.format.title
                            }) {
                                forEachInk(matrix, size.width.toInt(), size.height.toInt()) { x, y, w, h ->
                                    drawRect(Color.Black, Offset(x.toFloat(), y.toFloat()), Size(w.toFloat(), h.toFloat()))
                                }
                            }
                        }
                    }
                } else Text("Не удалось показать код.")
            }
            Text(card.code.format.title, modifier = Modifier.align(Alignment.CenterHorizontally).padding(14.dp),
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}

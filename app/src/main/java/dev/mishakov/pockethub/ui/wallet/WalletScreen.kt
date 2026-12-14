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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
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
    readPhoto: (ContentResolver, Uri) -> WalletCode? = ::readWalletPhoto
) {
    val context = LocalContext.current
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val added = window != null && window.attributes.flags and flag == 0
        if (added) window?.addFlags(flag)
        onDispose { if (added) window?.clearFlags(flag) }
    }
    val store = remember(context) { WalletStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var cards by remember { mutableStateOf<List<WalletCard>?>(null) }
    // Never put names, image URIs or payloads into saved instance state.
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<WalletCard?>(null) }
    var removing by remember { mutableStateOf<WalletCard?>(null) }
    var imported by remember { mutableStateOf<WalletCode?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var camera by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun closeEditor() {
        adding = false
        editing = null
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
    LaunchedEffect(store) {
        // A system picker result can arrive during Activity recreation. Never clear that draft.
        try {
            cards = store.load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "Не удалось открыть кошелёк. Данные не перезаписаны."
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
    BackHandler { back() }
    if (shown != null) {
        WalletDisplay(shown, ::back)
        return
    }
    val title = when {
        camera -> "Сканирование"
        editing != null -> "Название карты"
        adding -> "Новая карта"
        else -> "Кошелёк"
    }
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            HubHeader(title, onBack = ::back) {
                if (!adding && editing == null && cards != null && !camera) {
                    IconButton(onClick = { error = null; adding = true }, enabled = !busy,
                        modifier = Modifier.testTag("wallet-add")) {
                        OutlineIcon(HubIcon.ADD, "Добавить карту", MaterialTheme.colorScheme.primary)
                    }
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
                old != null || draft != null -> WalletEditor(old, draft, busy) { name, code ->
                    change { if (old == null) store.add(name, code) else store.rename(old, name) }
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
                else -> WalletList(list, busy, onShow = { selected = it.id.toString() },
                    onRename = { error = null; editing = it }, onRemove = { removing = it })
            }
        }
    }
    removing?.let { card ->
        AlertDialog(
            onDismissRequest = { if (!busy) removing = null },
            title = { Text("Удалить карту?") },
            text = { Text("«" + card.name + "» будет удалена с телефона. Отменить это действие нельзя.") },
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
private fun WalletEditor(
    old: WalletCard?, draft: WalletCode?, busy: Boolean, onSave: (String, WalletCode) -> Unit
) {
    var name by remember(old, draft) { mutableStateOf(old?.name.orEmpty()) }
    var code by remember(old, draft) { mutableStateOf(old?.code ?: requireNotNull(draft)) }
    Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(HubSpacing.page),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(code.format.title, style = MaterialTheme.typography.titleMedium)
        if (old == null) code.alternate()?.let { alternate ->
            Text("Одинаковые полосы читаются как UPC-A или EAN-13. Выберите формат по числу цифр на карте.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { code = alternate }, enabled = !busy) {
                Text("Использовать " + alternate.format.title + " (" + alternate.payload.length + " цифр)")
            }
        }
        OutlinedTextField(value = name, onValueChange = { if (it.length <= 60) name = it }, singleLine = true,
            label = { Text("Название карты") }, placeholder = { Text("Например, книжный магазин") },
            enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("wallet-name"))
        Button(onClick = { onSave(name, code) }, enabled = !busy && validCardName(name),
            modifier = Modifier.fillMaxWidth().testTag("wallet-save")) {
            Text("Сохранить")
        }
    }
}

@Composable
private fun WalletList(
    cards: List<WalletCard>, busy: Boolean, onShow: (WalletCard) -> Unit,
    onRename: (WalletCard) -> Unit, onRemove: (WalletCard) -> Unit
) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(HubSpacing.page),
        verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
        itemsIndexed(cards, key = { _, card -> card.id.toString() }) { i, card ->
            HubCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).testTag("wallet-open-" + i)
                        .clickable(enabled = !busy, role = Role.Button) { onShow(card) }
                        .heightIn(min = 72.dp).padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlineIcon(HubIcon.SCAN, color = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text(card.name, style = MaterialTheme.typography.titleMedium,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(card.code.format.title, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    IconButton(onClick = { onRename(card) }, enabled = !busy,
                        modifier = Modifier.testTag("wallet-edit-" + i)) {
                        OutlineIcon(HubIcon.EDIT, "Переименовать карту " + card.name)
                    }
                    IconButton(onClick = { onRemove(card) }, enabled = !busy,
                        modifier = Modifier.testTag("wallet-delete-" + i)) {
                        OutlineIcon(HubIcon.DELETE, "Удалить карту " + card.name)
                    }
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

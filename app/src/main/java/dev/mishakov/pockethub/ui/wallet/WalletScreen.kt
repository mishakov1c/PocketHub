package dev.mishakov.pockethub.ui.wallet

import android.Manifest
import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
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
    var draftPhoto by remember { mutableStateOf<WalletLocalPhoto?>(null) }
    var keepSource by remember { mutableStateOf(false) }
    var showingPhoto by remember { mutableStateOf(false) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val walletUi = remember(context.applicationContext) {
        context.applicationContext.getSharedPreferences("wallet-display-ui", 0)
    }
    var bright by remember(walletUi) { mutableStateOf(walletUi.getBoolean("fullscreen-bright", true)) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var camera by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun closeEditor() {
        adding = false
        manual = false
        editingId = null
        imported = null
        draftPhoto = null
        keepSource = false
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
                    if (keepSource) {
                        val result = withContext(Dispatchers.IO) {
                            readWalletPhotoWithCopy(context.contentResolver, uri, scan = true)
                        }
                        draftPhoto = result.image
                        if (result.code != null) imported = result.code
                        else error = if (result.unsupported) UNSUPPORTED_CODE else NO_CODE
                    } else {
                        val code = withContext(Dispatchers.IO) { readPhoto(context.contentResolver, uri) }
                        if (code == null) error = NO_CODE else imported = code
                    }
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
    val setWindowBrightness = WalletFullscreenBrightness(bright && shown != null && !showingPhoto)
    // Screenshots are intentional for the list, displayed code and cloud status/preview.
    // An editor, import/camera or destructive action still holds its own protection.
    ProtectWalletWindow(!cloud && (adding || camera || editingId != null || removing != null || showingPhoto))
    fun back() {
        when {
            busy -> Unit
            camera -> camera = false
            manual -> { manual = false; error = null }
            adding || editing != null -> closeEditor()
            showingPhoto -> showingPhoto = false
            shown != null -> {
                setWindowBrightness(false)
                selected = null
            }
            else -> onBack()
        }
    }
    if (cloud) {
        WalletCloudPanel(controller, ru, attention) { cloud = false }
        return
    }
    BackHandler { back() }
    if (shown != null) {
        val photo = shown.localPhotoId
        if (showingPhoto && photo != null) WalletPhotoDisplay(store, photo, ru, ::back)
        else WalletDisplay(shown, bright, {
            setWindowBrightness(it)
            bright = it
            walletUi.edit().putBoolean("fullscreen-bright", it).apply()
        }, if (photo != null) ({
            setWindowBrightness(false)
            showingPhoto = true
        }) else null, ::back)
        return
    }
    LaunchedEffect(shown) { showingPhoto = false }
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
                        retainFrame = keepSource, onCode = { code, photo ->
                            camera = false
                            imported = code
                            draftPhoto = photo
                            if (keepSource && photo == null)
                                error = if (ru) "Код найден, но фото кадра недоступно. Его можно добавить отдельно." else
                                    "The code was found, but the frame could not be saved. You can add a photo separately."
                        },
                        onError = { camera = false; error = it })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        TextButton(onClick = { camera = false }) { Text("Другой способ") }
                        TextButton(onClick = { camera = false; manual = true; error = null }) {
                            Text(if (ru) "Ввести вручную" else "Enter manually")
                        }
                    }
                }
                old != null || draft != null || manual -> WalletEditor(old, draft, draftPhoto, manual, ru, busy,
                    store, readIcon) { name, code, favorite, icon, photo ->
                    change {
                        if (old == null) store.add(name, code, favorite, icon, photo)
                        else store.edit(old, name, favorite, icon, photo)
                    }
                }
                adding -> WalletImport(busy, ru, keepSource, { keepSource = it; if (!it) draftPhoto = null }, onManual = { manual = true; error = null }, onScan = {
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
                    Text(if (ru) "Всего карт: 0" else "Total cards: 0",
                        modifier = Modifier.testTag("wallet-count"), style = MaterialTheme.typography.bodySmall)
                    Text("Добавьте постоянный штрихкод или QR-код, чтобы показывать его без интернета.")
                    Button(onClick = { adding = true }) { Text("Добавить карту") }
                }
                else -> {
                    val visible = remember(list, query, ru) { list.searchWallet(query, if (ru) java.util.Locale.forLanguageTag("ru") else java.util.Locale.ENGLISH) }
                    OutlinedTextField(query, { if (it.length <= 60) query = it }, singleLine = true,
                        label = { Text(if (ru) "Поиск по названию" else "Search by name") },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)
                            .testTag("wallet-search"))
                    Text(if (ru) "Всего карт: ${list.size}" else "Total cards: ${list.size}",
                        modifier = Modifier.padding(horizontal = HubSpacing.page, vertical = 4.dp).testTag("wallet-count"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (visible.isEmpty()) Text(if (ru) "Карты не найдены" else "No matching cards",
                        Modifier.padding(HubSpacing.page))
                    else WalletList(visible, busy, store, onShow = { selected = it.id.toString() },
                        onFavorite = { card, favorite -> change { store.edit(card, card.name, favorite) } },
                        onEdit = { error = null; editingId = it.id.toString() }, onRemove = { removing = it })
                }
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
private fun WalletImport(busy: Boolean, ru: Boolean, keepSource: Boolean, onRetain: (Boolean) -> Unit,
    onManual: () -> Unit, onScan: () -> Unit, onPick: () -> Unit) {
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
        OutlinedButton(onClick = onManual, enabled = !busy, modifier = Modifier.fillMaxWidth()
            .heightIn(min = 48.dp).testTag("wallet-manual")) {
            Text(if (ru) "Ввести вручную" else "Enter manually")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(keepSource, onRetain, enabled = !busy, modifier = Modifier.testTag("wallet-retain-photo"))
            Text(if (ru) "Сохранить копию фото на телефоне" else "Keep a photo copy on this phone")
        }
        Text(if (ru) "QR, EAN-13, EAN-8, UPC-A и Code 128. Фото по умолчанию не сохраняется и никуда не отправляется."
            else "QR, EAN-13, EAN-8, UPC-A and Code 128. Photos are off by default and never uploaded.",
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
    old: WalletCard?, draft: WalletCode?, draftPhoto: WalletLocalPhoto?, manual: Boolean, ru: Boolean,
    busy: Boolean, store: WalletStore,
    readIcon: (ContentResolver, Uri) -> WalletThumbnail,
    onSave: (String, WalletCode, Boolean, WalletIconChange, WalletPhotoChange) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember(old, draft) { mutableStateOf(old?.name.orEmpty()) }
    var scanned by remember(old, draft) { mutableStateOf(old?.code ?: draft) }
    var format by remember { mutableStateOf(CardFormat.EAN13) }
    var payload by remember { mutableStateOf("") }
    var formats by remember { mutableStateOf(false) }
    val code = if (manual) remember(format, payload) { manualWalletCode(format, payload) } else scanned
    var favorite by remember(old, draft) { mutableStateOf(old?.favorite == true) }
    var icon by remember(old, draft) { mutableStateOf<WalletIconChange>(WalletIconChange.Keep) }
    var photo by remember(old, draftPhoto) {
        mutableStateOf<WalletPhotoChange>(draftPhoto?.let { WalletPhotoChange.Replace(it) } ?: WalletPhotoChange.Keep)
    }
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
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null && !reading && !busy) {
            reading = true
            problem = null
            scope.launch {
                try {
                    photo = WalletPhotoChange.Replace(withContext(Dispatchers.IO) {
                        readWalletPhotoWithCopy(context.contentResolver, uri, scan = false).image
                    })
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    problem = if (ru) "Фото не прочитано. Выберите другое изображение до 16 МБ."
                        else "Could not read this photo. Choose another image under 16 MB."
                } finally { reading = false }
            }
        }
    }
    val enabled = !busy && !reading
    val hasPhoto = photo is WalletPhotoChange.Replace || (photo == WalletPhotoChange.Keep && old?.localPhotoId != null)
    val hasIcon = icon is WalletIconChange.Replace || (icon == WalletIconChange.Keep && old?.iconId != null)
    Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(HubSpacing.page),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (manual) {
            Box {
                OutlinedButton(onClick = { formats = true }, enabled = enabled,
                    modifier = Modifier.testTag("wallet-manual-format")) {
                    Text((if (ru) "Формат: " else "Format: ") + format.title)
                }
                DropdownMenu(expanded = formats, onDismissRequest = { formats = false }) {
                    CardFormat.entries.forEach { choice ->
                        DropdownMenuItem(text = { Text(choice.title) }, onClick = { format = choice; formats = false },
                            modifier = Modifier.testTag("wallet-format-" + choice.name))
                    }
                }
            }
            val numeric = format in setOf(CardFormat.EAN8, CardFormat.EAN13, CardFormat.UPCA)
            OutlinedTextField(payload, { if (it.length <= 2048) payload = it }, enabled = enabled,
                singleLine = format != CardFormat.QR, minLines = 1, maxLines = if (format == CardFormat.QR) 4 else 1,
                label = { Text(if (ru) "Номер или данные кода" else "Number or code contents") },
                isError = payload.isNotEmpty() && code == null,
                supportingText = { Text(manualFormatHint(format, ru)) },
                keyboardOptions = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text),
                modifier = Modifier.fillMaxWidth().testTag("wallet-manual-payload"))
        } else Text(code?.format?.title.orEmpty(), style = MaterialTheme.typography.titleMedium)
        if (!manual && old == null) code?.alternate()?.let { alternate ->
            Text("Одинаковые полосы читаются как UPC-A или EAN-13. Выберите формат по числу цифр на карте.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { scanned = alternate }, enabled = enabled) {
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
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                problem = null
                try { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                catch (_: Exception) { problem = if (ru) "Не удалось открыть выбор фото." else "Could not open photo picker." }
            }, enabled = enabled, modifier = Modifier.testTag("wallet-local-photo-pick")) {
                Text(if (ru) { if (hasPhoto) "Заменить фото" else "Добавить фото" }
                    else if (hasPhoto) "Replace photo" else "Add photo")
            }
            if (hasPhoto) TextButton(onClick = { photo = WalletPhotoChange.Remove }, enabled = enabled,
                modifier = Modifier.testTag("wallet-local-photo-remove")) { Text(if (ru) "Убрать фото" else "Remove photo") }
        }
        if (hasPhoto) Text(if (ru) "Копия фото хранится только на этом телефоне."
            else "This photo copy stays on this phone.", style = MaterialTheme.typography.bodySmall)
        if (reading) LinearProgressIndicator(Modifier.fillMaxWidth())
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("wallet-icon-error")) }
        Text(if (ru) "Для значка сохраняется миниатюра, которая может входить в обмен Кошелька. Без значка будет первая буква."
            else "The icon is saved as a thumbnail and may be synced with the Wallet. Cards without an icon show the first letter.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = { code?.let { onSave(name, it, favorite, icon, photo) } },
            enabled = enabled && code != null && validCardName(name),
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
private fun WalletDisplay(card: WalletCard, bright: Boolean, onBright: (Boolean) -> Unit,
    onPhoto: (() -> Unit)?, onBack: () -> Unit) {
    val ru = LocalConfiguration.current.locales[0].language == "ru"
    val matrix = remember(card) { runCatching { card.code.modules() }.getOrNull() }
    Surface(Modifier.fillMaxSize().testTag("wallet-viewer"), color = Color.White, contentColor = Color.Black) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            HubHeader(card.name, onBack = onBack) {
                val brightness = if (ru) "Повышенная яркость" else "Boost brightness"
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Switch(checked = bright, onCheckedChange = onBright,
                        modifier = Modifier.testTag("wallet-brightness").semantics { contentDescription = brightness })
                    Text(if (ru) "Яркость" else "Brightness", style = MaterialTheme.typography.labelSmall)
                }
            }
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
            if (onPhoto != null) TextButton(onClick = onPhoto, modifier = Modifier.align(Alignment.CenterHorizontally)
                .testTag("wallet-view-local-photo")) { Text(if (ru) "Фото карты" else "Card photo") }
        }
    }
}

@Composable
private fun WalletPhotoDisplay(store: WalletStore, id: java.util.UUID, ru: Boolean, onBack: () -> Unit) {
    val loaded by produceState<Pair<Boolean, android.graphics.Bitmap?>>(false to null, store, id) {
        value = true to store.localPhoto(id)
    }
    Surface(Modifier.fillMaxSize().testTag("wallet-local-photo")) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            HubHeader(if (ru) "Фото карты" else "Card photo", onBack = onBack)
            Box(Modifier.fillMaxSize().padding(HubSpacing.page), contentAlignment = Alignment.Center) {
                if (!loaded.first) CircularProgressIndicator()
                else loaded.second?.let {
                    Image(it.asImageBitmap(), if (ru) "Фото карты" else "Card photo", Modifier.fillMaxSize(),
                        contentScale = androidx.compose.ui.layout.ContentScale.Fit)
                } ?: Text(if (ru) "Фото отсутствует или не читается." else "Photo is missing or unreadable.")
            }
        }
    }
}

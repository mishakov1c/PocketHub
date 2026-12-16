package dev.mishakov.pockethub.ui.wallet

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.wallet.*
import java.io.IOException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private class WalletDecision(val card: UUID, val heads: List<WalletEvent>, val selected: WalletEvent)

internal fun walletEnableProblemText(failure: WalletEnableFailed, ru: Boolean): String {
    fun t(r: String, e: String) = if (ru) r else e
    val stage = when (failure.step) {
        WalletEnableStep.RECHECK -> t("повторная сверка", "rechecking the preview")
        WalletEnableStep.FOLDERS -> t("подготовка папок", "preparing folders")
        WalletEnableStep.CONDITIONAL_WRITE -> t("проверка записи без перезаписи", "checking that writes cannot replace files")
        WalletEnableStep.KEYS -> t("проверка ключей", "checking cloud keys")
        WalletEnableStep.CONSENT -> t("сохранение настроек обмена", "saving sync settings")
        WalletEnableStep.FIRST_EXCHANGE -> t("первый обмен", "first sync")
    }
    val detail = when (failure.problem) {
        WalletEnableProblem.CHANGED -> t("Данные изменились. Посмотрите новый предпросмотр.",
            "The data changed. Check a new preview.")
        WalletEnableProblem.CREATE_ONLY_UNVERIFIED -> t("Облако не подтвердило запрет перезаписи. Обмен не включён.",
            "The cloud did not prove that existing files are protected from overwrites. Sync remains off.")
        WalletEnableProblem.ACCESS -> t("Облако не дало доступ к чтению или записи.",
            "The cloud denied read or write access.")
        WalletEnableProblem.MISSING -> t("Облачная папка или служебный файл недоступны.",
            "A cloud folder or service file is unavailable.")
        WalletEnableProblem.LIMIT -> t("Облако отклонило запрос из-за лимита.",
            "The cloud rejected this request because of a limit.")
        WalletEnableProblem.NETWORK -> t("Не удалось получить ответ от облака. Можно повторить позже.",
            "Could not get a cloud response. Try again later.")
        WalletEnableProblem.UNVERIFIED -> if (failure.step == WalletEnableStep.FIRST_EXCHANGE)
            t("Не удалось подтвердить отправку. Проверьте облако и очередь.",
                "Could not confirm the upload. Check your cloud and the pending queue.")
        else t("Не удалось подтвердить данные. Проверьте облако и повторите предпросмотр.",
            "Could not verify the data. Check your cloud and try the preview again.")
    }
    return t("Обмен остановлен: $stage. $detail", "Sync stopped while $stage. $detail")
}

/** No card or authorization material enters saved state. Status and preview can be captured: they show neither login credentials nor key material. */
@Composable
internal fun WalletCloudPanel(
    controller: WalletController, ru: Boolean, attention: Boolean, onBack: () -> Unit
) {
    fun t(r: String, e: String) = if (ru) r else e
    val scope = rememberCoroutineScope()
    var status by remember(controller) { mutableStateOf<WalletStatus?>(null) }
    var busy by remember(controller) { mutableStateOf(true) }
    var confirmed by remember { mutableStateOf(false) }
    var enrollment by remember { mutableStateOf<WalletEnrollment?>(null) }
    var decision by remember { mutableStateOf<WalletDecision?>(null) }
    var warning by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    suspend fun reload() {
        try {
            status = controller.status()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            status = null
            warning = t("Не удалось открыть защищённый журнал. Обмен остановлен. Локальные карты доступны.",
                "Cannot open the protected journal. Sync stopped. Your local cards are still available.")
        }
    }
    LaunchedEffect(controller) {
        reload()
        if (status?.active == true && attention) warning = t(
            "Проверьте облако. Последняя фоновая попытка не завершилась.",
            "Check your cloud. The last background attempt did not finish.")
        busy = false
    }

    fun perform(result: String? = null, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        warning = null
        message = null
        decision = null
        enrollment = null
        scope.launch {
            try {
                action()
                message = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warning = when (e) {
                    is WalletNotConnected -> t("Подключите личное облако в «Настройки» → «Синхронизация».",
                        "Connect a personal account in Settings → Sync first.")
                    is WalletAccountChanged -> t("Привязка изменилась. Вернитесь к прежнему подключению. Очередь не перенесена.",
                        "Account or credentials changed. Restore the previous connection. The queue has not moved.")
                    is WalletEnableFailed -> walletEnableProblemText(e, ru)
                    is IOException -> t("Нет связи с облаком. Локальные изменения сохранены. Повторите позже.",
                        "Cloud unreachable. Local edits are safe. Try again later.")
                    else -> t("Обмен прерван. Проверьте подключение, обе папки и ключи. Если данные изменились, повторите проверку.",
                        "Sync stopped. Check the connection, both folders and keys. If data changed, check again.")
                }
            } finally {
                reload()
                busy = false
                list.scrollToItem(0)
            }
        }
    }
    fun back() {
        if (busy) return
        when {
            decision != null -> decision = null
            enrollment != null -> enrollment = null
            else -> onBack()
        }
    }
    BackHandler { back() }
    val state = status
    val plan = enrollment
    val title = t("Облако карт", "Wallet sync")
    Scaffold { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            HubHeader(title, onBack = ::back)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("wallet-cloud-busy"))
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth().weight(1f).testTag("wallet-cloud-list"),
                contentPadding = PaddingValues(horizontal = HubSpacing.page, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Text(when {
                        busy -> t("Проверяем данные…", "Checking data…")
                        state == null -> t("Обмен недоступен", "Sync unavailable")
                        state.accountChanged -> t("Обмен приостановлен", "Sync paused")
                        state.active -> t("Синхронизация включена", "Sync enabled")
                        plan != null -> t("Перед включением", "Before enabling")
                        else -> t("Синхронизация выключена", "Sync is off")
                    }, style = MaterialTheme.typography.titleMedium)
                    warning?.let { Text(it, color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("wallet-cloud-error")) }
                    message?.let { Text(it, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("wallet-cloud-result")) }
                }
                if (state != null && !state.active && plan == null) item {
                    Text(t("Данные шифруются на телефоне. Ключи лежат отдельно в том же облаке. Провайдер и любой, кто имеет доступ к обеим папкам, могут прочитать карты. На новом телефоне подключите то же облако. Дополнительного кода нет. Без ключей восстановление невозможно.",
                        "Encrypted on this phone. Keys are stored separately in the same cloud. The provider and anyone with access to both folders can read the cards. To restore on a new phone, connect to the same cloud. No extra code. Lost cloud keys cannot be replaced."),
                        style = MaterialTheme.typography.bodyMedium)
                }
                if (state == null) {
                    item {
                        if (!busy) OutlinedButton(onClick = { perform {} }) {
                            Text(t("Проверить снова", "Check again"))
                        }
                    }
                } else if (state.active) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (state.accountChanged) Text(t(
                                "Нет прежней привязки. Очередь останется здесь, карты не уйдут в другой аккаунт.",
                                "Previous connection unavailable. Your queue stays here. No cards will transfer to another account."))
                            Text(t("В очереди: ", "Pending: ") + state.pending +
                                t(" · Конфликты: ", " · Conflicts: ") + state.conflicts.size,
                                Modifier.testTag("wallet-cloud-status"))
                            Button(onClick = { perform(t("Обмен завершён", "Sync complete")) { controller.sync() } },
                                enabled = !busy && !state.accountChanged,
                                modifier = Modifier.fillMaxWidth().testTag("wallet-cloud-sync")) {
                                Text(t("Синхронизировать", "Sync now"))
                            }
                            OutlinedButton(onClick = {
                                confirmed = false
                                perform(t("Обмен выключен. Карты сохранены.", "Sync off. Cards kept.")) { controller.disable() }
                            }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("wallet-cloud-disable")) {
                                Text(t("Отключить", "Turn off"))
                            }
                            Text(t("Отключение не удалит карты и историю. После повторного включения уйдут и накопленные удаления.",
                                "Turning off keeps cards and history. Pending deletions will sync when you enable it again."),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (!state.accountChanged) {
                        items(state.conflicts.entries.toList(), key = { it.key.toString() }) { (card, variants) ->
                            HubCard(Modifier.fillMaxWidth(), bordered = true) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(t("Выберите версию", "Choose a version"), style = MaterialTheme.typography.titleMedium)
                                    variants.forEachIndexed { index, row ->
                                        OutlinedButton(onClick = { decision = WalletDecision(card, variants, row) },
                                            enabled = !busy, modifier = Modifier.fillMaxWidth()
                                                .testTag("wallet-cloud-variant-$index")) {
                                            Text(cloudChoice(row, ru))
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (plan != null) {
                    item {
                        val summary = plan.preview
                        HubCard(Modifier.fillMaxWidth().testTag("wallet-cloud-previewed"), bordered = true) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(plan.title, style = MaterialTheme.typography.titleMedium)
                                Text(t("На телефоне: ", "On phone: ") + summary.local +
                                    t(" · В облаке: ", " · In cloud: ") + summary.incoming)
                                Text(t("На телефоне изменятся: ", "Changed on phone: ") + summary.changed +
                                    t(" · Скроются: ", " · Removed from view: ") + summary.hidden)
                                Text(t("В очередь на отправку: ", "Queued changes: ") + summary.outgoing +
                                    t(" · Конфликты: ", " · Conflicts: ") + summary.conflicts)
                                Text(if (summary.createsKey) t("В личном облаке будет создан ключ.", "A new key will be saved in your private cloud.")
                                    else t("Используем ключи из этого облака.", "Existing cloud keys will be used."))
                                Text(t("Конфликты решаете вы. При удалении спорная карта скроется до выбора версии.",
                                    "You resolve conflicts. Disputed deletions hide the card until you choose a version."))
                            }
                        }
                    }
                    item {
                        Button(onClick = { perform(t("Обмен включён", "Sync enabled")) { controller.enable(plan) } },
                            enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("wallet-cloud-enable")) {
                            Text(t("Включить обмен", "Enable sync"))
                        }
                    }
                } else {
                    item {
                        Text(t("Карты, избранное и значки будут обновляться автоматически. Исходные фото не отправляются. Удаление карты синхронизируется. История остаётся в облаке.",
                            "Cards, favorites and icons sync automatically. Original photos stay off the cloud. Deletions sync; history remains in the cloud."))
                    }
                    item {
                        Row(Modifier.fillMaxWidth().testTag("wallet-cloud-check")
                            .toggleable(confirmed, enabled = !busy, role = Role.Checkbox) { confirmed = it },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = confirmed, onCheckedChange = null, modifier = Modifier.padding(10.dp))
                            Text(t("Это моё личное облако. Обе папки закрыты для других.",
                                "This is my private cloud. Neither folder is shared."))
                        }
                    }
                    item {
                        Button(onClick = { perform { enrollment = controller.preview(confirmed) } },
                            enabled = confirmed && !busy, modifier = Modifier.fillMaxWidth().testTag("wallet-cloud-preview")) {
                            Text(t("Предпросмотр", "Preview"))
                        }
                    }
                }
            }
        }
    }
    decision?.let { choice ->
        val deleted = choice.selected.value == null
        val recovered = !deleted && choice.heads.any { it.value == null }
        AlertDialog(onDismissRequest = { decision = null }, title = { Text(
            if (deleted) t("Подтвердить удаление?", "Confirm deletion?")
            else if (recovered) t("Сохранить новой картой?", "Recover as a new card?")
            else t("Оставить эту версию?", "Keep this version?")
        ) }, text = {
            Text(cloudChoice(choice.selected, ru), Modifier.verticalScroll(rememberScrollState()))
        }, confirmButton = {
            TextButton(enabled = !busy, onClick = {
                perform(t("Выбор сохранён", "Choice saved")) {
                    controller.choose(choice.card, choice.heads.map { it.id }, choice.selected.id)
                }
            }, modifier = Modifier.testTag("wallet-cloud-confirm")) { Text(t("Подтвердить", "Confirm")) }
        }, dismissButton = {
            TextButton(onClick = { decision = null }) { Text(t("Отмена", "Cancel")) }
        })
    }
}

private fun cloudChoice(row: WalletEvent, ru: Boolean): String {
    val value = row.value ?: return if (ru) "Удалить карту" else "Delete card"
    val date = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault()).format(value.updated)
    return value.name + (if (value.favorite) " ★" else "") + "\n" + value.format.name + " · " + date
}

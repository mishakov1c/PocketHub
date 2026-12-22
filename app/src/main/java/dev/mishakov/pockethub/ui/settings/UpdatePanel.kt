package dev.mishakov.pockethub.ui.settings

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import dev.mishakov.pockethub.R
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.update.ApkInstaller
import dev.mishakov.pockethub.update.UpdateController
import dev.mishakov.pockethub.update.UpdateState
import kotlinx.coroutines.launch

@Composable
internal fun UpdatePanel(controller: UpdateController?, versionName: String, permissionRevision: Int) {
    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
            Text("PocketHub", style = MaterialTheme.typography.titleMedium)
            Text("Текущая версия: $versionName", modifier = Modifier.testTag("settings-version"))
            if (controller != null) {
                UpdateControls(controller, permissionRevision)
            } else {
                Text("Напоминания и таймеры на этом устройстве.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun UpdateControls(controller: UpdateController, permissionRevision: Int) {
    val context = LocalContext.current
    val activity = LocalActivity.current as? ComponentActivity
    val scope = rememberCoroutineScope()
    val state by controller.state.collectAsState()
    var automatic by remember(controller) { mutableStateOf(controller.preferences.automaticCheck) }
    var launchMessage by remember { mutableStateOf<String?>(null) }
    val allowedToInstall = remember(context, permissionRevision) { ApkInstaller.canInstall(context) }
    val current = state
    val busy = current is UpdateState.Checking || current is UpdateState.Downloading ||
        current is UpdateState.PreparingInstallation
    val release = when (current) {
        is UpdateState.Available -> current.release
        is UpdateState.Downloading -> current.release
        is UpdateState.Ready -> current.release
        is UpdateState.PreparingInstallation -> current.release
        is UpdateState.Failed -> current.release
        else -> null
    }
    val cached = when (current) {
        is UpdateState.Current -> current.cached
        is UpdateState.Available -> current.cached
        is UpdateState.Ready -> current.cached
        is UpdateState.Failed -> current.cached
        else -> false
    }

    TextButton(enabled = !busy, modifier = Modifier.testTag("update-check"), onClick = {
        launchMessage = null
        controller.requestCheck()
    }) { Text("Проверить обновления") }

    UpdateSwitch("Проверять обновления при запуске", automatic) {
        automatic = it
        controller.preferences.automaticCheck = it
    }
    UpdateSwitch("Получать бета-версии", controller.preferences.includeBeta, enabled = !busy) {
        launchMessage = null
        controller.requestChannel(it)
    }

    if (cached) Text("Сохранённые данные. Актуальность не подтверждена.")
    if (release != null) {
        Text("Доступная версия: ${release.tag.removePrefix("v")}", style = MaterialTheme.typography.titleSmall)
        if (release.notes.isNotBlank()) {
            // About is Russian even when Android is not. A translated About can
            // override this resource alongside its labels; Android resolves it
            // using the app locale first, then the system locale and default.
            val language = stringResource(R.string.about_release_notes_language)
            val notes = remember(release.notes, language) { releaseNotesForLanguage(release.notes, language) }
            if (notes != null) ReleaseNotes(notes)
            else Text(
                stringResource(R.string.about_release_notes_unavailable),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    when (current) {
        UpdateState.Idle -> Unit
        UpdateState.Checking -> Text("Проверяем обновления…")
        is UpdateState.Current -> Text(if (cached) "В каталоге из кеша нет подходящего обновления."
            else "Установлена актуальная версия для выбранного канала.")
        is UpdateState.Available -> TextButton(onClick = controller::requestDownload) { Text("Скачать APK") }
        is UpdateState.Downloading -> {
            val fraction = (current.bytes.toFloat() / current.release.size).coerceIn(0f, 1f)
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            Text("Загрузка: ${(fraction * 100).toInt()}%")
            TextButton(onClick = controller::cancelDownload) { Text("Отменить загрузку") }
        }
        is UpdateState.Ready -> {
            if (!allowedToInstall) Text("Для установки разрешите PocketHub устанавливать приложения из этого источника.")
            TextButton(onClick = {
                launchMessage = null
                scope.launch {
                    val host = activity ?: return@launch
                    val intent = controller.installationIntent() ?: return@launch
                    if (host.lifecycle.currentState != Lifecycle.State.RESUMED) return@launch
                    try {
                        host.startActivity(ApkInstaller.systemInstallerIntent(context, intent))
                    } catch (_: RuntimeException) {
                        launchMessage = "Не удалось открыть системный экран установки."
                    }
                }
            }) { Text(if (allowedToInstall) "Установить" else "Открыть настройки разрешения") }
        }
        is UpdateState.PreparingInstallation -> Text("Проверяем скачанный APK…")
        is UpdateState.Failed -> {
            val message = when (current.operation) {
                UpdateState.Operation.CHECK -> "Не удалось проверить обновления. Проверьте подключение и повторите попытку."
                UpdateState.Operation.DOWNLOAD -> "Не удалось загрузить или проверить APK. Повторите загрузку."
                UpdateState.Operation.INSTALL -> "Не удалось подготовить APK к установке. Скачайте файл заново."
            }
            Text(message, color = MaterialTheme.colorScheme.error)
            if (release != null) TextButton(onClick = controller::requestDownload) { Text("Скачать заново") }
        }
    }
    launchMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
private fun UpdateSwitch(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

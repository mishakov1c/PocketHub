package dev.mishakov.pockethub.ui.workout

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import dev.mishakov.pockethub.workout.JournalFull
import dev.mishakov.pockethub.workout.UnsupportedJournal
import dev.mishakov.pockethub.workout.Workout
import dev.mishakov.pockethub.workout.WorkoutChanged
import dev.mishakov.pockethub.workout.WorkoutDraft
import dev.mishakov.pockethub.workout.workoutCloud
import dev.mishakov.pockethub.workout.WorkoutEntry
import dev.mishakov.pockethub.workout.WorkoutStore
import dev.mishakov.pockethub.workout.kgText
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal val workoutDate: DateTimeFormatter =
    DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("ru-RU"))

private fun journalError(error: Exception, loading: Boolean) = when (error) {
    is UnsupportedJournal -> "Другая версия дневника. Обновите приложение. Записи не изменены."
    is JournalFull -> "Дневник превышает 4 МиБ. Данные не перезаписаны."
    is WorkoutChanged -> "Запись уже изменилась. Откройте дневник заново."
    else -> if (loading) "Не удалось открыть дневник. Исходные данные сохранены."
        else "Не удалось сохранить изменения. Проверьте свободное место и повторите."
}

@Composable
internal fun WorkoutScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { WorkoutStore(context) }
    val scope = rememberCoroutineScope()
    var workouts by remember { mutableStateOf<List<Workout>?>(null) }
    var cloudSettings by rememberSaveable { mutableStateOf(false) }
    var exerciseIdentity by rememberSaveable { mutableStateOf(false) }
    val aliasCloud = remember(context) { workoutCloud(context) }
    var cloudRefresh by remember { mutableStateOf(0) }
    var loadAttempt by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by rememberSaveable { mutableStateOf<WorkoutDraft?>(null) }
    var dirty by rememberSaveable { mutableStateOf(false) }
    var discard by rememberSaveable { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Workout?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveStarted by rememberSaveable { mutableStateOf(false) }

    fun edit(next: WorkoutDraft?) {
        draft = next
        dirty = false
        discard = false
        error = null
    }

    LaunchedEffect(store, loadAttempt) {
        error = null
        try {
            val result = store.load()
            // A rotation can happen after the atomic rename and before the UI receives its result.
            val pending = draft
            if (saveStarted && pending != null && result.any {
                    it.id == pending.id && it.updatedAtUtc != pending.originalStamp
                }) edit(null)
            saveStarted = false
            workouts = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = journalError(failure, loading = true)
        }
    }

    fun save(operation: suspend () -> List<Workout>) {
        if (saving) return
        saving = true
        saveStarted = draft != null
        error = null
        scope.launch {
            try {
                workouts = operation()
                cloudRefresh++
                edit(null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = journalError(failure, loading = false)
            } finally {
                saving = false
                saveStarted = false
            }
        }
    }

    fun back() {
        if (saving) return
        when {
            exerciseIdentity -> exerciseIdentity = false
            cloudSettings -> { cloudSettings = false; workouts = null; loadAttempt++ }
            draft == null -> onBack()
            dirty -> discard = true
            else -> edit(null)
        }
    }
    BackHandler { back() }

    val current = draft
    val records = workouts
    if (exerciseIdentity) {
        Scaffold { insets ->
            Column(Modifier.fillMaxSize().padding(insets)) {
                HubHeader("Связи упражнений", onBack = ::back)
                ExerciseIdentityPanel(aliasCloud)
            }
        }
    } else if (cloudSettings) {
        Scaffold { insets ->
            Column(Modifier.fillMaxSize().padding(insets)) {
                HubHeader("Облако дневника", onBack = ::back)
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(HubSpacing.page)) {
                    HubCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(HubSpacing.card)) { WorkoutSyncPanel(moduleEnabled = true) }
                    }
                }
            }
        }
    } else if (current != null && records != null) {
        WorkoutEditor(
            current, records.maxWithOrNull(compareBy<Workout> { it.localDate }
                .thenBy { it.updatedAtUtc }.thenBy { it.id.toString() }), saving, error, ::back,
            onChange = { if (!saving) { draft = it; dirty = true; error = null } },
            onSave = { save { store.save(current) } }
        )
    } else {
        Scaffold { insets ->
            Column(Modifier.fillMaxSize().padding(insets)) {
                WorkoutHistoryHeader("Дневник тренировок", "Дневник", "Облако", !saving && records != null,
                    onBack = ::back, onCloud = { cloudSettings = true })
                error?.let {
                    Text(it, Modifier.padding(horizontal = HubSpacing.page), color = MaterialTheme.colorScheme.error)
                }
                if (records == null) {
                    if (error == null) Text("Открываем дневник…", Modifier.padding(HubSpacing.page))
                    else TextButton(onClick = { loadAttempt++ }) { Text("Повторить") }
                } else {
                    WorkoutSyncPanel(moduleEnabled = true, refresh = cloudRefresh) {
                        if (!saving) workouts = store.load()
                    }
                    TextButton(onClick = { exerciseIdentity = true }, enabled = !saving,
                        modifier = Modifier.testTag("workout-exercise-identity")) { Text("Связи упражнений") }
                    WorkoutHistory(records, saving, onNew = { edit(WorkoutDraft()) },
                        onOpen = { edit(it.edit()) }, onDelete = { deleting = it })
                }
            }
        }
    }
    deleting?.let { record ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Удалить тренировку?") },
            text = {
                Text(workoutDate.format(record.localDate) + " · " + record.entries.first().nameAtTime +
                    "\nУдаление нельзя отменить.")
            },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    save { store.delete(record) }
                }, modifier = Modifier.testTag("workout-confirm-delete")) {
                    Text("Удалить", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } }
        )
    }
    if (discard) {
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text("Выйти без сохранения?") },
            text = { Text("Введённые изменения пропадут.") },
            confirmButton = { TextButton(onClick = { edit(null) }) { Text("Выйти") } },
            dismissButton = { TextButton(onClick = { discard = false }) { Text("Остаться") } }
        )
    }
}

/** Keep the full accessible pane name while making room for the visible cloud action. */
@Composable
internal fun WorkoutHistoryHeader(
    title: String, compact: String, cloud: String, enabled: Boolean, onBack: () -> Unit, onCloud: () -> Unit
) {
    val measure = rememberTextMeasurer()
    val heading = MaterialTheme.typography.titleLarge
    val button = MaterialTheme.typography.labelLarge
    BoxWithConstraints(Modifier.fillMaxWidth().semantics { paneTitle = title }) {
        // Reserve the shared header paddings, back target and text button insets.
        val controls = with(LocalDensity.current) { 100.dp.roundToPx() }
        val full = measure.measure(AnnotatedString(title), style = heading, softWrap = false).size.width
        val label = measure.measure(AnnotatedString(cloud), style = button, softWrap = false).size.width
        HubHeader(if (full + label + controls <= constraints.maxWidth) title else compact, onBack = onBack) {
            TextButton(onClick = onCloud, enabled = enabled, modifier = Modifier.testTag("workout-cloud-settings")) {
                Text(cloud)
            }
        }
    }
}

internal fun WorkoutEntry.summary(): String {
    val weight = sets.first().weightGrams
    val details = if (sets.all { it.weightGrams == weight }) {
        sets.joinToString(" / ") { it.reps.toString() } + (weight?.let { " · " + kgText(it) + " кг" } ?: "")
    } else {
        sets.joinToString(" / ") { set ->
            set.reps.toString() + (set.weightGrams?.let { " × " + kgText(it) + " кг" } ?: "")
        }
    }
    return "$nameAtTime: $details"
}

@Composable
private fun WorkoutHistory(
    records: List<Workout>,
    busy: Boolean,
    onNew: () -> Unit,
    onOpen: (Workout) -> Unit,
    onDelete: (Workout) -> Unit
) {
    LazyColumn(
        Modifier.fillMaxSize().testTag("workout-history"),
        contentPadding = PaddingValues(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
        verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
    ) {
        item {
            Button(onClick = onNew, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("workout-new")) {
                Text("Записать тренировку")
            }
        }
        item {
            if (records.isEmpty()) {
                Text("Записей пока нет. Добавьте упражнение и укажите повторы в каждом подходе.",
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("workout-empty"))
            } else {
                Text("История", style = MaterialTheme.typography.titleMedium)
            }
        }
        itemsIndexed(records, key = { _, workout -> workout.id.toString() }) { index, workout ->
            val date = workoutDate.format(workout.localDate)
            HubCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.Top) {
                    Column(
                        Modifier.weight(1f).testTag("workout-open-$index")
                            .clickable(enabled = !busy, role = Role.Button, onClickLabel = "Изменить тренировку") {
                                onOpen(workout)
                            }.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(date, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                            OutlineIcon(HubIcon.EDIT, size = 18.dp, color = MaterialTheme.colorScheme.primary)
                        }
                        workout.entries.forEach { Text(it.summary(), style = MaterialTheme.typography.bodyMedium) }
                    }
                    IconButton(enabled = !busy, onClick = { onDelete(workout) },
                        modifier = Modifier.testTag("workout-delete-$index")) {
                        OutlineIcon(HubIcon.DELETE, "Удалить тренировку за $date")
                    }
                }
            }
        }
    }
}

package dev.mishakov.pockethub.ui.workout

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.workout.*
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val locale = Locale.forLanguageTag("ru")
private val statDate = DateTimeFormatter.ofPattern("d MMM yyyy", locale)
private val monthTitle = DateTimeFormatter.ofPattern("LLLL yyyy", locale)
private val pointDate = DateTimeFormatter.ofPattern("dd.MM", locale)

@Composable
internal fun WorkoutStatisticsScreen(records: List<Workout>) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("workout_statistics_ui", Context.MODE_PRIVATE) }
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            today = LocalDate.now()
            delay(30_000)
        }
    }
    var periodName by rememberSaveable { mutableStateOf(prefs.getString("period", null).orEmpty()) }
    var exercise by rememberSaveable { mutableStateOf(prefs.getString("exercise", null).orEmpty()) }
    val period = WorkoutStatPeriod.entries.firstOrNull { it.name == periodName } ?: WorkoutStatPeriod.MONTH
    var exercises by rememberSaveable { mutableStateOf(false) }
    var monthOffset by rememberSaveable { mutableIntStateOf(0) }
    var selectedDay by rememberSaveable { mutableStateOf<String?>(null) }
    val visible = remember(records, today, period) { period.filter(records, today) }
    val streaks = remember(records, today) { workoutStreaks(records, today) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!exercises, { exercises = false }, { Text("История") })
            FilterChip(exercises, { exercises = true }, { Text("Упражнения") })
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WorkoutStatPeriod.entries.zip(listOf("Неделя", "Месяц", "Год", "Всё")).forEach { (p, label) ->
                FilterChip(period == p, {
                    periodName = p.name
                    prefs.edit().putString("period", p.name).apply()
                }, { Text(label) })
            }
        }
        if (exercises) {
            ExerciseStatistics(records, visible, exercise) {
                exercise = it
                prefs.edit().putString("exercise", it).apply()
            }
        } else {
            Text("Тренировок за период: ${visible.size}", style = MaterialTheme.typography.titleMedium)
            Text("Текущая серия: ${streaks.current} дн. · Макс. серия: ${streaks.maximum} дн.")
            val month = YearMonth.from(today).plusMonths(monthOffset.toLong())
            val days = remember(records) { records.groupBy { it.localDate } }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton({ monthOffset-- }) { Text("‹", Modifier.semantics { contentDescription = "Предыдущий месяц" }) }
                Text(month.format(monthTitle), Modifier.padding(top = 12.dp))
                TextButton({ monthOffset++ }, enabled = monthOffset < 0) {
                    Text("›", Modifier.semantics { contentDescription = "Следующий месяц" })
                }
            }
            Row(Modifier.fillMaxWidth()) {
                listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс").forEach { Text(it, Modifier.weight(1f)) }
            }
            val first = month.atDay(1).dayOfWeek.value - 1
            repeat((first + month.lengthOfMonth() + 6) / 7) { week ->
                Row(Modifier.fillMaxWidth()) {
                    repeat(7) { weekday ->
                        val day = week * 7 + weekday - first + 1
                        if (day !in 1..month.lengthOfMonth()) Spacer(Modifier.weight(1f))
                        else {
                            val date = month.atDay(day)
                            val count = days[date].orEmpty().size
                            val selected = selectedDay == date.toString() || selectedDay == null && date == today
                            Column(Modifier.weight(1f).heightIn(min = 48.dp).clickable { selectedDay = date.toString() }
                                .semantics(mergeDescendants = true) {
                                    contentDescription = "${date.format(statDate)}, тренировок: $count" +
                                        if (selected) ", выбранный день" else ""
                                }) {
                                Text(day.toString(), color = if (selected || count > 0) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface)
                                if (count > 0) Text("•", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
            val date = selectedDay?.let(LocalDate::parse) ?: today
            Text(date.format(statDate), style = MaterialTheme.typography.titleMedium)
            val sessions = days[date].orEmpty().sortedBy { it.id.toString() }
            if (sessions.isEmpty()) Text("За этот день тренировок нет.")
            sessions.forEachIndexed { i, session ->
                if (sessions.size > 1) Text("Тренировка ${i + 1}", style = MaterialTheme.typography.titleSmall)
                session.entries.forEach { Text("${it.nameAtTime}: ${it.sets.size} подх. · ${it.sets.sumOf { s -> s.reps }} повт.") }
            }
        }
    }
}

@Composable
private fun ExerciseStatistics(all: List<Workout>, visible: List<Workout>, desired: String, change: (String) -> Unit) {
    val names = remember(all) {
        all.sortedWith(compareBy({ it.localDate }, { it.id.toString() })).flatMap { it.entries }
            .associate { exerciseStatsKey(it.nameAtTime) to it.nameAtTime }.toSortedMap()
    }
    val key = desired.takeIf { it in names } ?: names.keys.firstOrNull()
    if (key == null) {
        Text("Запишите тренировку, чтобы увидеть статистику упражнений.")
        return
    }
    var selector by remember { mutableStateOf(false) }
    var metricName by rememberSaveable(key) { mutableStateOf(WorkoutStatMetric.SESSION.name) }
    var selected by rememberSaveable(key) { mutableStateOf<String?>(null) }
    TextButton({ selector = true }) { Text("${names.getValue(key)} ▾") }
    DropdownMenu(selector, { selector = false }) { names.forEach { (id, title) ->
        DropdownMenuItem(text = { Text(title) }, onClick = { selector = false; change(id) })
    } }
    val allPoints = remember(all, key) { exerciseStatPoints(all, key) }
    val points = remember(visible, key) { exerciseStatPoints(visible, key) }
    val weighted = allPoints.any { it.maxWeight != null }
    val metric = WorkoutStatMetric.valueOf(metricName).takeUnless { it == WorkoutStatMetric.WEIGHT && !weighted }
        ?: WorkoutStatMetric.SESSION
    val metrics = WorkoutStatMetric.entries.filter { it != WorkoutStatMetric.WEIGHT || weighted }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        metrics.zip(listOf("Повторы", "За подход", "Вес")).forEach { (m, label) ->
            FilterChip(metric == m, { metricName = m.name }, { Text(label) })
        }
    }
    Text("За период: ${points.sumOf { it.sets.size }} подх. · ${points.sumOf { it.reps }} повт.")
    val chart = points.mapNotNull { point -> metric.value(point)?.let { point to it } }
    if (chart.isEmpty()) Text("Нет данных за выбранный период.")
    else {
        val ink = MaterialTheme.colorScheme.primary
        val max = chart.maxOf { it.second }.toFloat()
        val point = chart.firstOrNull { it.first.sessionId.toString() == selected }?.first ?: chart.last().first
        Canvas(Modifier.fillMaxWidth().height(118.dp).pointerInput(chart) {
            detectTapGestures { at ->
                val pad = 8.dp.toPx()
                val fraction = ((at.x - pad) / (size.width - 2 * pad).coerceAtLeast(1f)).coerceIn(0f, 1f)
                val index = (fraction * chart.lastIndex).roundToInt()
                selected = chart[index].first.sessionId.toString()
            }
        }.semantics {
            contentDescription = "График: ${chart.size} тренировок. Точки доступны ниже."
        }) {
            val pad = 8.dp.toPx()
            var previous: Offset? = null
            chart.forEachIndexed { i, (p, v) ->
                val x = if (chart.size == 1) size.width / 2 else pad + (size.width - 2 * pad) * i / (chart.size - 1)
                val at = Offset(x, size.height - pad - (size.height - 2 * pad) * v / max)
                previous?.let { drawLine(ink, it, at, strokeWidth = 2.dp.toPx()) }
                drawCircle(ink, (if (point.sessionId == p.sessionId) 5 else 3).dp.toPx(), at)
                previous = at
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            chart.forEach { (p, v) -> FilterChip(p.sessionId == point.sessionId, { selected = p.sessionId.toString() },
                { Text("${p.date.format(pointDate)} · ${if (metric == WorkoutStatMetric.WEIGHT) kgText(v) + " кг" else v}") }) }
        }
        Text("${point.date.format(statDate)} · ${point.sets.size} подх. · ${point.reps} повт.")
        visible.firstOrNull { it.id == point.sessionId }?.entries?.forEach { entry ->
            Text(entry.nameAtTime + ": " + entry.sets.joinToString("  ·  ") { set ->
                "${set.reps}" + (set.weightGrams?.let { " × ${kgText(it)} кг" } ?: "")
            })
        }
    }
    Text("Рекорды за всё время", style = MaterialTheme.typography.titleMedium)
    metrics.zip(listOf("За подход", "За тренировку", "Максимальный вес"))
        .map { (m, label) -> when (m) {
            WorkoutStatMetric.SESSION -> m to "За тренировку"
            WorkoutStatMetric.SET -> m to "За подход"
            WorkoutStatMetric.WEIGHT -> m to label
        } }.forEach { (m, label) ->
            exerciseStatRecord(allPoints, m)?.let {
                val value = if (m == WorkoutStatMetric.WEIGHT) "${kgText(it.value)} кг" else "${it.value} повт."
                Text("$label: $value · " + it.dates.joinToString(", ") { date -> date.format(statDate) })
            }
        }
}

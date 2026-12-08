package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Timers screen: navigation and interface skeleton only. No countdown runs here;
 * the real Pomodoro/Tabata logic is the next agreed stage. The screen must never
 * look like a working timer, so every control is disabled and marked as a draft.
 */
@Composable
fun TimersScreen(onBack: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    Scaffold { insets ->
        Column(modifier = Modifier.fillMaxSize().padding(insets)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) { Text("← Назад") }
                Text("Таймеры", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp))
            }
            PrimaryTabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Помодоро") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Табата") })
            }
            when (tab) {
                0 -> TimerSkeleton(
                    title = "Помодоро",
                    subtitle = "Работа и перерыв по кругу",
                    planned = listOf(
                        "Длительность работы и перерыва, длинный перерыв",
                        "Пресеты и сохранение настроек",
                        "Звук и вибрация на смене фазы",
                        "Фоновая работа с уведомлением"
                    )
                )
                else -> TimerSkeleton(
                    title = "Табата",
                    subtitle = "Подготовка · работа · отдых · круги · циклы",
                    planned = listOf(
                        "Интервалы: подготовка, работа, отдых, круги и циклы",
                        "Пресет по умолчанию и пользовательские пресеты",
                        "Звук и вибрация на смене интервала",
                        "Фоновая работа с уведомлением"
                    )
                )
            }
        }
    }
}

@Composable
private fun TimerSkeleton(title: String, subtitle: String, planned: List<String>) {
    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            "В разработке",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "Сейчас это каркас интерфейса. Таймер ещё не запускается — рабочая логика появится на следующем этапе.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        Text("Планируется", style = MaterialTheme.typography.titleSmall)
        planned.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
        Spacer(Modifier.weight(1f))
        Button(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
            Text("Старт (недоступно)")
        }
    }
}

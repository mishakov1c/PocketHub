package dev.mishakov.pockethub.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Main screen: one row of module tiles. Adding a built-in module means adding a
 * tile here and a destination to the navigation state; the layout stays intact.
 */
@Composable
fun HomeScreen(
    remindersEnabled: Boolean,
    timersEnabled: Boolean,
    timersSummary: String?,
    onOpenReminders: () -> Unit,
    onOpenTimers: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Scaffold { insets ->
        Column(
            modifier = Modifier.fillMaxSize().padding(insets).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("PocketHub", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        "Карманный помощник",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onOpenSettings) { Text("Настройки") }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (remindersEnabled) {
                    ModuleTile(
                        title = "Напоминания",
                        description = "Повторы, уведомления, журнал доставки",
                        modifier = Modifier.weight(1f),
                        onClick = onOpenReminders
                    )
                }
                if (timersEnabled) {
                    ModuleTile(
                        title = "Таймеры",
                        description = timersSummary ?: "Помодоро и табата",
                        modifier = Modifier.weight(1f),
                        onClick = onOpenTimers
                    )
                }
            }
        }
    }
}

@Composable
private fun ModuleTile(
    title: String,
    description: String,
    modifier: Modifier,
    onClick: () -> Unit
) {
    Card(modifier = modifier.height(168.dp).clickable(onClick = onClick)) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

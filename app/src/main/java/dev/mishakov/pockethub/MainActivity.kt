package dev.mishakov.pockethub

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.ui.RemindersScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repository = ReminderRepository(ReminderDatabase.getInstance(applicationContext).reminderDao())
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                RemindersScreen(repository)
            }
        }
    }
}

package dev.mishakov.pockethub

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.lifecycleScope
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.RemindersScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var scheduler: ReminderScheduler
    private val permissionRevision = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dao = ReminderDatabase.getInstance(applicationContext).reminderDao()
        scheduler = ReminderScheduler(applicationContext, dao)
        val repository = ReminderRepository(dao)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                RemindersScreen(repository, scheduler, permissionRevision.intValue)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        permissionRevision.intValue++
        // Also checks for late reminders after the phone was powered off or idle.
        lifecycleScope.launch { scheduler.reconcile() }
    }
}

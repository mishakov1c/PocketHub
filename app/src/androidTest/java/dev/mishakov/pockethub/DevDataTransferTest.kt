package dev.mishakov.pockethub

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.data.BackupConflict
import dev.mishakov.pockethub.data.PocketHubBackup
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.timer.TabataSettingsStore
import dev.mishakov.pockethub.data.timer.TimerKeepOnStore
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.notifications.ReminderDeliveryMechanism
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DevDataTransferTest {
    @Test
    fun importsAndReexportsDataFromTheOriginalCiApk() = runBlocking {
        val instrument = InstrumentationRegistry.getInstrumentation()
        assertEquals("Dedicated legacy fixture run required", "true", InstrumentationRegistry.getArguments().getString("legacyTransfer"))
        val context = instrument.targetContext
        val file = File(context.filesDir, "transfer-fixture.json")
        val contents = file.inputStream().use { PocketHubBackup.read(it) }
        val database = ReminderDatabase.getInstance(context)
        val backup = PocketHubBackup(context, database)
        backup.restore(contents)

        assertEquals(2, contents.reminders.size)
        assertEquals("daily", database.reminderDao().getById("legacy-daily")?.repeat)
        assertEquals("2099-01-02T07:30:00", database.reminderDao().getById("legacy-daily")?.lastHandledLocal)
        assertFalse(requireNotNull(database.reminderDao().getById("legacy-hourly")).active)
        assertEquals(41, TimerRepository(database.timerDao()).pomodoroSettingsNow().workMinutes)
        assertEquals("legacy-preset", TabataSettingsStore(context).load().presetId)
        assertEquals(listOf("Мост", "", "Планка"), TabataSettingsStore(context).load().config.roundNames)
        assertTrue(PocketHubModule.isEnabled(context, PocketHubModule.TIMERS))
        assertFalse(TimerSignalStore.get(context).settingsFor(TimerKind.TABATA).soundEnabled)
        assertTrue(TimerKeepOnStore.get(context).enabledFor(TimerKind.POMODORO))
        assertEquals(ReminderDeliveryMechanism.ALARM_CLOCK, ReminderDeliveryMechanism.current(context))

        backup.restore(contents)
        val replay = backup.export().inputStream().use { PocketHubBackup.read(it) }
        assertEquals(contents.copy(reminders = contents.reminders.sortedBy { it.id }),
            replay.copy(reminders = replay.reminders.sortedBy { it.id }))

        val newRow = contents.reminders.first().copy(id = "new-but-rolled-back")
        val conflict = contents.reminders.first().copy(title = "Конфликт")
        val outcome = runCatching { backup.restore(contents.copy(reminders = listOf(newRow, conflict))) }
        assertTrue(outcome.exceptionOrNull() is BackupConflict)
        assertEquals(null, database.reminderDao().getById(newRow.id))
    }
}

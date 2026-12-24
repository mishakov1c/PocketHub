package dev.mishakov.pockethub.notifications

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import androidx.room.Room
import dev.mishakov.pockethub.MainActivity
import dev.mishakov.pockethub.data.ReminderDao
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderSchedulerTest {
    private lateinit var app: Application
    private lateinit var database: ReminderDatabase
    private lateinit var dao: ReminderDao
    private lateinit var alarms: AlarmManager
    private lateinit var notifications: NotificationManager
    private lateinit var oldZone: TimeZone
    private val clock = MutableClock(Instant.parse("2026-11-16T13:42:00Z"))
    private val delivered = CopyOnWriteArrayList<LocalDateTime>()
    private val item = ReminderEntity(
        "test-id", "Test reminder", "2026-11-16T09:00:00", "hourly", true, null, null, 2
    )

    @Before fun setUp() {
        oldZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ReminderDeliveryMechanism.select(app, ReminderDeliveryMechanism.EXACT_ALLOW_WHILE_IDLE)
        database = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
        dao = database.reminderDao()
        alarms = app.getSystemService(AlarmManager::class.java)
        notifications = app.getSystemService(NotificationManager::class.java)
    }

    @After fun tearDown() {
        database.close()
        TimeZone.setDefault(oldZone)
    }

    private fun scheduler(
        source: ReminderDao = dao,
        post: (ReminderEntity, LocalDateTime) -> Unit = { _, slot -> delivered.add(slot) }
    ) = ReminderScheduler(app, source, clock, post)

    private fun nextAlarm() = shadowOf(alarms).scheduledAlarms.single()

    @Test fun diagnosticTraceSeparatesAlarmSchedulingFromDeliveryOnResume() = runBlocking {
        dao.save(item.copy(dueLocal = "2026-11-16T15:00:00", repeat = "once", hourInterval = null))
        val scheduler = ReminderScheduler(app, dao, clock = clock)
        scheduler.reconcile("ui-change")
        var journal = ReminderDiagnostics.read(app)
        assertTrue(journal.contains("RECONCILE_REQUEST source=ui-change"))
        assertTrue(journal.contains("ALARM_SET mode="))
        assertFalse(journal.contains("NOTIFY_REQUEST id=${item.id}"))
        clock.value = Instant.parse("2026-11-16T15:03:00Z")
        scheduler.reconcile("activity-resume")
        journal = ReminderDiagnostics.read(app)
        assertTrue(journal.contains("DELIVERY_CALL id=${item.id} slot=2026-11-16T15:00:00 source=activity-resume"))
        assertTrue(journal.contains("NOTIFY_RETURNED id=${item.id}"))
        assertTrue(journal.contains("DB_HANDLED id=${item.id} slot=2026-11-16T15:00:00 changed=1"))
        assertFalse(journal.contains(item.title))
    }

    @Test fun deliveryMechanismCanBeSwitchedWithoutRebuildAndIsRecordedInJournal() = runBlocking {
        dao.save(item.copy(dueLocal = "2026-11-16T15:00:00", repeat = "once", hourInterval = null))

        ReminderDeliveryMechanism.select(app, ReminderDeliveryMechanism.ALARM_CLOCK)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        scheduler().reconcile("mechanism-switch")
        var journal = ReminderDiagnostics.read(app)
        assertTrue(journal.contains("ALARM_SET_REQUEST mechanism=alarmClock"))
        assertTrue(journal.contains("ALARM_SET mode=alarmClock"))
        assertEquals(Instant.parse("2026-11-16T15:00:00Z").toEpochMilli(), nextAlarm().triggerAtMs)

        ReminderDeliveryMechanism.select(app, ReminderDeliveryMechanism.EXACT_ALLOW_WHILE_IDLE)
        scheduler().reconcile("mechanism-switch")
        journal = ReminderDiagnostics.read(app)
        assertTrue(journal.contains("ALARM_SET_REQUEST mechanism=exact"))
        assertTrue(journal.contains("ALARM_SET mode=exact"))
        assertEquals(ShadowAlarmManager.WINDOW_EXACT, nextAlarm().windowLengthMs)
    }

    @Test fun missedRepeatsCollapseAndConcurrentReconciliationDoesNotDuplicate() = runBlocking {
        dao.save(item)
        val scheduler = scheduler()
        listOf(async(Dispatchers.IO) { scheduler.reconcile() },
            async(Dispatchers.IO) { scheduler.reconcile() }).awaitAll()
        assertEquals(listOf(LocalDateTime.parse("2026-11-16T13:00:00")), delivered)
        assertEquals("2026-11-16T13:00:00", dao.getById(item.id)?.lastHandledLocal)
        assertEquals(Instant.parse("2026-11-16T15:00:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
    }

    @Test fun onceOnlyPostsAnOpenableNotificationAndKeepsTheInactiveRow() = runBlocking {
        dao.save(item.copy(repeat = "once", hourInterval = null))
        val scheduler = ReminderScheduler(app, dao, clock = clock)
        scheduler.reconcile()
        scheduler.reconcile()
        val remaining = requireNotNull(dao.getById(item.id))
        assertFalse(remaining.active)
        assertEquals(item.dueLocal!!, remaining.lastHandledLocal)
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
        val notification = notifications.activeNotifications.single().notification
        assertNotNull(notification.contentIntent)
        assertEquals(MainActivity::class.java.name,
            shadowOf(notification.contentIntent).savedIntent.component?.className)
    }

    @Test fun noNotificationPermissionDoesNotConsumeMissedOneTimeReminder() = runBlocking {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        dao.save(item.copy(repeat = "once", hourInterval = null))
        val scheduler = scheduler()
        scheduler.reconcile()
        assertTrue(delivered.isEmpty())
        assertEquals(null, dao.getById(item.id)?.lastHandledLocal)
        assertEquals(true, dao.getById(item.id)?.active)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        scheduler.reconcile()
        assertEquals(1, delivered.size)
        assertEquals(false, dao.getById(item.id)?.active)
    }

    @Test fun exactPermissionSelectsExactOrInexactWakeupAlarm() = runBlocking {
        dao.save(item.copy(dueLocal = "2026-11-16T15:00:00"))
        val scheduler = scheduler()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        scheduler.reconcile()
        assertFalse(scheduler.canScheduleExactly())
        assertEquals(AlarmManager.RTC_WAKEUP, nextAlarm().getType())
        assertEquals(ShadowAlarmManager.WINDOW_HEURISTIC, nextAlarm().windowLengthMs)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        scheduler.reconcile()
        assertEquals(ShadowAlarmManager.WINDOW_EXACT, nextAlarm().windowLengthMs)
    }

    @Test fun failureLeavesOneTimeReminderPendingAndArmsARetry() = runBlocking {
        dao.save(item.copy(repeat = "once", hourInterval = null))
        scheduler { _, _ -> throw SecurityException("Permission changed during delivery") }.reconcile()
        assertEquals(true, dao.getById(item.id)?.active)
        assertEquals(null, dao.getById(item.id)?.lastHandledLocal)
        assertEquals(clock.millis() + 60_000, nextAlarm().triggerAtMs)
        scheduler().reconcile()
        assertEquals(1, delivered.size)
    }

    @Test fun failedDatabaseAcknowledgementDoesNotRepostTheSameVisibleOccurrence() = runBlocking {
        dao.save(item.copy(repeat = "once", hourInterval = null))
        val failingDao = object : ReminderDao by dao {
            override suspend fun markHandled(id: String, dueLocal: String, slot: String): Int {
                throw IllegalStateException("SQLite write failed after notify")
            }
        }
        ReminderScheduler(app, failingDao, clock = clock).reconcile()
        val original = notifications.activeNotifications.single().notification
        assertEquals(null, dao.getById(item.id)?.lastHandledLocal)
        assertEquals(clock.millis() + 60_000, nextAlarm().triggerAtMs)
        ReminderScheduler(app, dao, clock = clock).reconcile()
        assertSame(original, notifications.activeNotifications.single().notification)
        assertEquals(false, dao.getById(item.id)?.active)
    }

    @Test fun cancellationIsNotSwallowedAndStillArmsARetry() = runBlocking {
        dao.save(item)
        try {
            scheduler { _, _ -> throw CancellationException("Cancelled during delivery") }.reconcile()
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertEquals(null, dao.getById(item.id)?.lastHandledLocal)
            assertEquals(clock.millis() + 60_000, nextAlarm().triggerAtMs)
        }
    }

    @Test fun anOccurrenceBecomingDueBetweenPassesIsNotSkipped() = runBlocking {
        clock.value = Instant.parse("2026-11-16T08:59:59Z")
        dao.save(item.copy(repeat = "once", hourInterval = null))
        var reads = 0
        val crossingDao = object : ReminderDao by dao {
            override suspend fun getActive(): List<ReminderEntity> {
                if (++reads == 2) clock.value = Instant.parse("2026-11-16T09:00:01Z")
                return dao.getActive()
            }
        }
        scheduler(crossingDao).reconcile()
        assertTrue(delivered.isEmpty())
        assertEquals(clock.millis() + 60_000, nextAlarm().triggerAtMs)
        scheduler().reconcile()
        assertEquals(1, delivered.size)
    }

    @Test fun disableDeleteAndEditCancelTheOldSchedule() = runBlocking {
        val future = item.copy(dueLocal = "2026-11-16T15:00:00")
        val repository = ReminderRepository(dao)
        val scheduler = scheduler()
        repository.save(future)
        scheduler.reconcile()
        repository.setActive(item.id, false)
        scheduler.reconcile()
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
        repository.setActive(item.id, true)
        repository.save(future.copy(dueLocal = "2026-11-16T17:00:00"))
        scheduler.reconcile()
        assertEquals(Instant.parse("2026-11-16T17:00:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
        repository.delete(item.id)
        scheduler.reconcile()
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
        assertTrue(delivered.isEmpty())
    }

    @Test fun deliveryAndConcurrentEditCannotOverwriteEachOther() = runBlocking {
        dao.save(item)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scheduler = scheduler { _, slot ->
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            delivered.add(slot)
        }
        val delivery = async(Dispatchers.IO) { scheduler.reconcile() }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val editorStarted = CountDownLatch(1)
            val edit = async(Dispatchers.IO) {
                editorStarted.countDown()
                ReminderRepository(dao).save(item.copy(title = "Edited"))
            }
            assertTrue(editorStarted.await(10, TimeUnit.SECONDS))
            assertFalse(edit.isCompleted)
            release.countDown()
            delivery.await()
            edit.await()
            scheduler().reconcile()
            assertEquals(1, delivered.size)
            assertEquals("Edited", dao.getById(item.id)?.title)
            assertEquals("2026-11-16T13:00:00", dao.getById(item.id)?.lastHandledLocal)
        } finally {
            release.countDown()
        }
    }

    @Test fun clockRollbackSkipsAlreadyHandledSlotsWithoutAnImmediateAlarmLoop() = runBlocking {
        clock.value = Instant.parse("2026-11-01T06:10:00Z")
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        dao.save(item.copy(
            dueLocal = "2026-10-31T01:30:00", repeat = "daily", hourInterval = null,
            lastHandledLocal = "2026-11-01T01:30:00"
        ))
        scheduler().reconcile()
        assertTrue(delivered.isEmpty())
        assertEquals(Instant.parse("2026-11-02T06:30:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
    }

    @Test fun timezoneChangeRebuildsAlarmUsingTheCurrentZone() = runBlocking {
        dao.save(item.copy(dueLocal = "2026-11-17T09:00:00", repeat = "daily", hourInterval = null))
        val scheduler = scheduler()
        scheduler.reconcile()
        assertEquals(Instant.parse("2026-11-17T09:00:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        scheduler.reconcile()
        assertEquals(Instant.parse("2026-11-17T00:00:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
    }

    @Test fun afterSleepQuietSlotsAreNotDeliveredAndARecreatedSchedulerUsesTheStoredMarker() = runBlocking {
        val hourly = item.copy(
            dueLocal = "2026-11-16T17:15:00", hourInterval = 5, quietStartHour = 22, quietEndHour = 8
        )
        dao.save(hourly)
        scheduler().reconcile("before-sleep")
        assertEquals(Instant.parse("2026-11-16T17:15:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
        clock.value = Instant.parse("2026-11-17T06:00:00Z")
        scheduler().reconcile("activity-resume")
        assertEquals(listOf(LocalDateTime.parse(hourly.dueLocal!!)), delivered)
        assertEquals(Instant.parse("2026-11-17T08:15:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
        scheduler().reconcile("after-restart")
        assertEquals(1, delivered.size)
        clock.value = Instant.parse("2026-11-17T08:15:00Z")
        scheduler().reconcile()
        assertEquals(LocalDateTime.parse("2026-11-17T08:15:00"), delivered.last())
        assertEquals(Instant.parse("2026-11-17T13:15:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
    }

    @Test fun editingWeekdayMaskReplacesTheOldAlarmAndTimezoneChangeKeepsTheSelectedDay() = runBlocking {
        clock.value = Instant.parse("2026-12-12T12:00:00Z")
        val monday = item.copy(
            dueLocal = "2026-12-12T09:00:00", repeat = "custom_weekdays", hourInterval = null, repeatWeekdays = 1
        )
        val repository = ReminderRepository(dao)
        repository.save(monday)
        scheduler().reconcile()
        assertTrue(delivered.isEmpty())
        assertEquals(Instant.parse("2026-12-14T09:00:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
        repository.save(monday.copy(repeatWeekdays = 64))
        scheduler().reconcile("ui-change")
        assertEquals(Instant.parse("2026-12-13T09:00:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        scheduler().reconcile("timezone-change")
        assertEquals(Instant.parse("2026-12-13T00:00:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
        clock.value = Instant.parse("2026-12-14T10:00:00Z")
        scheduler().reconcile("activity-resume")
        assertEquals(listOf(LocalDateTime.parse("2026-12-13T09:00:00")), delivered)
        assertEquals(Instant.parse("2026-12-20T00:00:00Z").toEpochMilli(), nextAlarm().triggerAtMs)
    }

    private class MutableClock(var value: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(value, zone)
        override fun instant(): Instant = value
    }
}

package dev.mishakov.pockethub.notifications

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceRepository
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.sync.ReminderOccurrenceCodec
import dev.mishakov.pockethub.sync.SyncChange
import dev.mishakov.pockethub.sync.SyncRevision
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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
class ReminderOccurrenceSchedulerTest {
    private lateinit var app: Application
    private lateinit var database: ReminderDatabase
    private lateinit var notifications: NotificationManager
    private lateinit var alarms: AlarmManager
    private lateinit var oldZone: TimeZone
    private val clock = MutableClock(Instant.parse("2026-12-11T10:00:00Z"))
    private val item = ReminderEntity(
        "s1", "Test", "2026-12-11T09:00:00", "hourly", true, null, null, 1,
        lastHandledLocal = "2026-12-11T09:00:00"
    )

    @Before fun setUp() {
        oldZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ReminderDeliveryMechanism.select(app, ReminderDeliveryMechanism.EXACT_ALLOW_WHILE_IDLE)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        database = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
        notifications = app.getSystemService(NotificationManager::class.java)
        alarms = app.getSystemService(AlarmManager::class.java)
    }

    @After fun tearDown() {
        database.close()
        TimeZone.setDefault(oldZone)
    }

    private fun scheduler() =
        ReminderScheduler(app, database.reminderDao(), database.occurrenceDao(), clock)

    private fun occurrence(
        slot: String = item.dueLocal!!,
        state: OccurrenceState = OccurrenceState.SNOOZED,
        effective: String? = "2026-12-11T10:10:00"
    ): ReminderOccurrenceEntity {
        val parsed = ReminderDates.parseStorage(slot)!!
        return ReminderOccurrenceEntity(
            id = ReminderOccurrenceIdentity.id(item.id, parsed),
            seriesId = item.id,
            originalSlot = slot,
            state = state.key,
            effectiveLocal = effective
        )
    }

    @Test fun snoozedOccurrenceIsDeliveredAtTheNewTimeAndNotAtTheOriginal() = runBlocking {
        database.reminderDao().save(item)
        database.occurrenceDao().save(occurrence(slot = "2026-12-11T10:00:00"))
        scheduler().reconcile("before")
        assertTrue(notifications.activeNotifications.isEmpty())
        assertEquals(Instant.parse("2026-12-11T10:10:00Z").toEpochMilli(),
            shadowOf(alarms).scheduledAlarms.single().triggerAtMs)

        clock.value = Instant.parse("2026-12-11T10:10:00Z")
        scheduler().reconcile("due")
        val notification = notifications.activeNotifications.single().notification
        assertEquals("2026-12-11T10:10:00",
            notification.extras.getString(ReminderNotifications.EXTRA_EFFECTIVE_SLOT))
        assertEquals(listOf("2026-12-11T10:00:00"),
            notification.extras.getStringArrayList(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS))
        assertNotNull(database.occurrenceDao().getForSeries(item.id).single().deliveredLocal)
        assertEquals("2026-12-11T09:00:00", database.reminderDao().getById(item.id)?.lastHandledLocal)
        scheduler().reconcile("restart")
        assertEquals(1, notifications.activeNotifications.size)
    }

    @Test fun sameTimeOccurrencesOfOneSeriesProduceOneNotification() = runBlocking {
        database.reminderDao().save(item)
        database.occurrenceDao().save(occurrence(
            slot = item.dueLocal!!, state = OccurrenceState.MOVED,
            effective = "2026-12-11T10:00:00"
        ))
        scheduler().reconcile("merged")
        val notification = notifications.activeNotifications.single().notification
        assertEquals(
            listOf("2026-12-11T09:00:00", "2026-12-11T10:00:00"),
            notification.extras.getStringArrayList(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS)
        )
        assertEquals("2026-12-11T10:00:00", notification.extras.getString(
            ReminderNotifications.EXTRA_EFFECTIVE_SLOT
        ))
        assertEquals(3, notification.actions.size)
        assertEquals("2026-12-11T10:00:00", database.reminderDao().getById(item.id)?.lastHandledLocal)
    }

    @Test fun futureActionAndStaleTapKeepPushAndPartialGroupRefreshIsSilent() = runBlocking {
        val time = "2026-12-11T10:00:00"
        val future = "2026-12-11T12:00:00"
        database.reminderDao().save(item)
        database.occurrenceDao().save(occurrence(item.dueLocal!!, OccurrenceState.MOVED, time))
        scheduler().reconcile("merged")
        val actions = ReminderOccurrenceRepository(database, clock)
        assertTrue(actions.complete(item.id, listOf(future), future).applied)
        scheduler().reconcile("future")
        assertTrue(ReminderOccurrenceController(app, database).skip(item.id, listOf(future), future).stale)
        fun visible() = notifications.activeNotifications.single().notification
        assertEquals(listOf(item.dueLocal!!, time), visible().extras.getStringArrayList(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS))
        assertTrue(actions.skip(item.id, listOf(item.dueLocal!!), time).applied)
        scheduler().reconcile("partial")
        assertEquals(listOf(time), visible().extras.getStringArrayList(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS))
        assertTrue(visible().flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertTrue(actions.complete(item.id, listOf(time), time).applied)
        scheduler().reconcile("closed")
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    @Test fun renamedNotificationRefreshesSameVisibleIdSilentlyWithoutResurrectingDismissed() = runBlocking {
        database.reminderDao().save(item)
        val explicit = occurrence(item.dueLocal!!, OccurrenceState.MOVED, "2026-12-11T10:00:00")
        database.occurrenceDao().save(explicit)
        val other = item.copy(id="other",title="Other")
        database.reminderDao().save(other)
        scheduler().reconcile("initial")
        fun notice(id: String) = notifications.activeNotifications.single { it.tag == ReminderNotifications.tag(id) }
        val before = notice(item.id)
        assertEquals(0,before.notification.flags and android.app.Notification.FLAG_AUTO_CANCEL)
        val untouched = notice(other.id)
        for (title in listOf("Переименовано", "Новое название")) {
            val current = requireNotNull(database.reminderDao().getById(item.id))
            database.reminderDao().save(current.copy(title=title))
            scheduler().reconcile("rename")
            val refreshed = notice(item.id)
            assertEquals(before.id,refreshed.id)
            assertEquals(before.tag,refreshed.tag)
            assertEquals(before.notification.`when`,refreshed.notification.`when`)
            assertEquals(title,refreshed.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
            assertTrue(refreshed.notification.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(before.notification.extras.getStringArrayList(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS),
                refreshed.notification.extras.getStringArrayList(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS))
            assertEquals(untouched.id,notice(other.id).id)
            assertEquals("Other",notice(other.id).notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
            assertEquals(2,notifications.activeNotifications.size)
        }
        // Closing the planned half leaves the moved sibling under the same ID
        // with its distinct, compact provenance rather than "По расписанию".
        assertTrue(ReminderOccurrenceRepository(database,clock).skip(item.id,
            listOf("2026-12-11T10:00:00"),"2026-12-11T10:00:00").applied)
        scheduler().reconcile("rename-partial")
        val reduced = notice(item.id)
        assertEquals(before.id,reduced.id)
        assertEquals("Перенесено с 09:00 · 10:00",
            reduced.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        assertTrue(reduced.notification.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
        notifications.cancel(before.tag,before.id)
        database.reminderDao().save(requireNotNull(database.reminderDao().getById(item.id)).copy(title="Смахнуто"))
        scheduler().reconcile("after-dismiss")
        assertEquals(1,notifications.activeNotifications.size)
        assertEquals(other.id,notifications.activeNotifications.single().notification.extras.getString(ReminderNotifications.EXTRA_SERIES_ID))
    }

    @Test fun laterSignalDoesNotReplaceEarlierOpenNotification() = runBlocking {
        database.reminderDao().save(item)
        scheduler().reconcile("first")
        clock.value = Instant.parse("2026-12-11T11:00:00Z")
        scheduler().reconcile("second")
        scheduler().reconcile("repeat")
        assertEquals(listOf("2026-12-11T10:00:00", "2026-12-11T11:00:00"),
            notifications.activeNotifications.mapNotNull {
                it.notification.extras.getString(ReminderNotifications.EXTRA_EFFECTIVE_SLOT)
            }.sorted())
        ReminderNotifications.cancelSeries(app, item.id)
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    @Test fun skippedOccurrenceIsNotDeliveredAndOriginalIsSuppressed() = runBlocking {
        database.reminderDao().save(item)
        database.occurrenceDao().save(occurrence(
            slot = "2026-12-11T10:00:00", state = OccurrenceState.SKIPPED, effective = null
        ))
        scheduler().reconcile("skip")
        assertTrue(notifications.activeNotifications.isEmpty())
        assertEquals("2026-12-11T09:00:00", database.reminderDao().getById(item.id)?.lastHandledLocal)
        assertEquals(Instant.parse("2026-12-11T11:00:00Z").toEpochMilli(),
            shadowOf(alarms).scheduledAlarms.single().triggerAtMs)
    }

    @Test fun entireSeriesToInboxInvalidatesOldAlarmAndNotificationAfterSchedulingBack() = runBlocking {
        val epoch = "00000000-0000-4000-8000-000000000031"
        val root = item.copy(scheduleEpoch = epoch)
        database.reminderDao().save(root)
        val slot = LocalDateTime.parse("2026-12-11T10:00:00")
        val oldEffective = LocalDateTime.parse("2026-12-11T10:10:00")
        val movedSlot = slot.plusHours(1)
        val snoozed = ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(root.id,slot,epoch),root.id,
            ReminderDates.formatStorage(slot),"snoozed",ReminderDates.formatStorage(oldEffective),scheduleEpoch=epoch)
        val moved = ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(root.id,movedSlot,epoch),root.id,
            ReminderDates.formatStorage(movedSlot),"moved",ReminderDates.formatStorage(movedSlot.plusMinutes(30)),scheduleEpoch=epoch)
        database.occurrenceDao().save(snoozed); database.occurrenceDao().save(moved)
        scheduler().reconcile("old-alarm")
        assertTrue(shadowOf(alarms).scheduledAlarms.isNotEmpty())
        clock.value = Instant.parse("2026-12-11T10:10:00Z")
        scheduler().reconcile("old-due")
        assertTrue(notifications.activeNotifications.isNotEmpty())
        val expected = requireNotNull(database.reminderDao().getById(root.id))
        val repository=dev.mishakov.pockethub.data.ReminderRepository(database,clock)
        repository.returnToInbox(expected,database.occurrenceDao().getForSeries(root.id))
        ReminderNotifications.cancelSeries(app,root.id)
        scheduler().reconcile("ui-change")
        val inbox=requireNotNull(database.reminderDao().getById(root.id))
        assertEquals("inbox",inbox.kind)
        assertTrue(notifications.activeNotifications.isEmpty())
        assertTrue(database.occurrenceDao().getForSeries(root.id).isEmpty())
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
        // An alarm callback queued before cancellation still only reconciles
        // the current root and cannot deliver the previous generation.
        clock.value = Instant.parse("2026-12-11T11:30:00Z")
        scheduler().reconcile("stale-alarm-callback")
        assertTrue(notifications.activeNotifications.isEmpty())
        assertTrue(ReminderOccurrenceRepository(database,clock).skip(root.id,listOf(snoozed.originalSlot),
            snoozed.effectiveLocal,expectedEpoch=epoch).stale)
        repository.scheduleInbox(inbox,LocalDateTime.parse("2026-12-11T14:00:00"))
        scheduler().reconcile("scheduled-once")
        val once=requireNotNull(database.reminderDao().getById(root.id))
        assertEquals("once",once.repeat); assertTrue(once.scheduleEpoch != epoch && once.scheduleEpoch != inbox.scheduleEpoch)
        scheduler().reconcile("stale-alarm-replay")
        assertTrue(notifications.activeNotifications.isEmpty())
        assertTrue(ReminderOccurrenceRepository(database,clock).skip(root.id,listOf(moved.originalSlot),
            moved.effectiveLocal,expectedEpoch=epoch).stale)
        clock.value = Instant.parse("2026-12-11T14:00:00Z")
        scheduler().reconcile("new-single-due")
        assertEquals(1,notifications.activeNotifications.size)
    }

    @Test fun staleNotificationActionCannotApplyTwice() = runBlocking {
        database.reminderDao().save(item)
        database.occurrenceDao().save(occurrence(
            slot = "2026-12-11T10:00:00", state = OccurrenceState.SNOOZED,
            effective = "2026-12-11T10:00:00"
        ))
        val controller = ReminderOccurrenceController(app, database)
        val first = controller.skip(item.id, listOf("2026-12-11T10:00:00"), "2026-12-11T10:00:00")
        assertTrue(first.applied)
        val second = controller.skip(item.id, listOf("2026-12-11T10:00:00"), "2026-12-11T10:00:00")
        assertFalse(second.applied)
        assertTrue(second.stale)
        assertEquals(1, database.occurrenceDao().getForSeries(item.id).size)
    }

    @Test fun remoteMoveCancelsTheVisibleNotificationAndRearmsDelivery() = runBlocking {
        database.reminderDao().save(item)
        scheduler().reconcile("initial")
        assertEquals(1, notifications.activeNotifications.size)

        val moved = occurrence(
            slot = "2026-12-11T10:00:00", state = OccurrenceState.MOVED,
            effective = "2026-12-11T10:30:00"
        )
        val change = SyncChange(
            moved.id, SyncRevision(100, "remote"), ReminderOccurrenceCodec.encode(moved)
        )
        ReminderSyncCoordinator(app, database, clock).applyRemote(change, occurrenceCollection = true)
        assertTrue(notifications.activeNotifications.isEmpty())
        assertEquals(Instant.parse("2026-12-11T10:30:00Z").toEpochMilli(),
            shadowOf(alarms).scheduledAlarms.last().triggerAtMs)

        clock.value = Instant.parse("2026-12-11T10:30:00Z")
        scheduler().reconcile("remote-due")
        assertEquals(1, notifications.activeNotifications.size)
        assertEquals("2026-12-11T10:30:00", notifications.activeNotifications.single()
            .notification.extras.getString(ReminderNotifications.EXTRA_EFFECTIVE_SLOT))
        // The original 10:00 occurrence was delivered once before the remote move.
        // Delivering the moved exception must not advance the planned marker.
        assertEquals("2026-12-11T10:00:00", database.reminderDao().getById(item.id)?.lastHandledLocal)
    }

    @Test fun reconcileUsesTheStoredDeliveredMarkerAfterRestart() = runBlocking {
        database.reminderDao().save(item)
        database.occurrenceDao().save(occurrence(slot = "2026-12-11T10:00:00"))
        clock.value = Instant.parse("2026-12-11T10:10:00Z")
        scheduler().reconcile("first")
        assertEquals(1, notifications.activeNotifications.size)
        scheduler().reconcile("second")
        assertEquals(1, notifications.activeNotifications.size)
        assertEquals(
            "2026-12-11T10:10:00",
            database.occurrenceDao().getForSeries(item.id).single().deliveredLocal
        )
    }

    private class MutableClock(var value: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(value, zone)
        override fun instant(): Instant = value
    }
}

package dev.mishakov.pockethub

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.*
import androidx.room.withTransaction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.data.SnoozeIntervalStore
import dev.mishakov.pockethub.model.ReminderOccurrenceIdentity
import dev.mishakov.pockethub.notifications.ReminderDelivery
import dev.mishakov.pockethub.notifications.ReminderNotifications
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import dev.mishakov.pockethub.sync.SnapshotSession
import dev.mishakov.pockethub.sync.heldInboxKey
import dev.mishakov.pockethub.sync.snapshotBaseId
import java.io.File
import java.time.LocalDateTime
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReminderNotificationTapTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val db get() = ReminderDatabase.getInstance(context)
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val fixtureIds = mutableListOf<String>()
    private var darkWas = false
    private fun stamp(time: LocalDateTime) = ReminderDates.formatStorage(time)
    private fun currentMinute() = LocalDateTime.now().withSecond(0).withNano(0)
    // A real notification tap can briefly leave no registered Compose root
    // during Activity recreation. Keep the same 15-second wait and assertion;
    // a permanently missing root or any other failure must still fail the case.
    private fun waitForComposeRootAndNode(condition: () -> Boolean) = compose.waitUntil(15000) {
        try {
            condition()
        } catch (notAttachedYet: IllegalStateException) {
            if (notAttachedYet.message?.startsWith("No compose hierarchies found in the app.") == true) false
            else throw notAttachedYet
        }
    }
    private fun awaitTag(tag: String) = waitForComposeRootAndNode {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }
    private fun awaitText(text: String) = waitForComposeRootAndNode {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }
    private fun tap(tag: String) { awaitTag(tag); compose.onNodeWithTag(tag).performClick() }
    private fun capture(name: String, waitForCompose: Boolean = true) {
        if (InstrumentationRegistry.getArguments().getString("captureScreenshots") != "true") return
        if (waitForCompose) compose.waitForIdle()
        val bmp = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val folder = InstrumentationRegistry.getArguments().getString("screenshotDirectory") ?: "screenshots"
            File(requireNotNull(context.getExternalFilesDir(folder)), "$name.png").outputStream().use {
                check(bmp.compress(Bitmap.CompressFormat.PNG,100,it))
            }
        } finally { bmp.recycle() }
    }
    private fun root(title: String, due: LocalDateTime, repeat: String,
        epoch: String? = null, handled: String? = null, hourInterval: Int? = null): ReminderEntity {
        val id = "notification-tap-" + UUID.randomUUID()
        val row = ReminderEntity(id,title,stamp(due),repeat,true,null,null,
            lastHandledLocal = handled, scheduleEpoch = epoch, hourInterval = hourInterval)
        fixtureIds += id
        runBlocking { db.reminderDao().save(row) }
        return row
    }
    private fun post(row: ReminderEntity, effective: LocalDateTime, original: LocalDateTime,
        exception: ReminderOccurrenceEntity? = null): PendingIntent {
        ReminderNotifications.show(context,row,ReminderDelivery(effective,listOf(original),
            if (exception == null) original else null,
            listOfNotNull(exception?.id), false, listOf(15,30),"instrumentation"))
        val notice = awaitNotice(row.id) { it.notification.extras.getString(ReminderNotifications.EXTRA_EFFECTIVE_SLOT) == stamp(effective) }
        assertEquals(listOf(stamp(original)),notice.notification.extras.getStringArrayList(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS))
        assertEquals(row.scheduleEpoch,notice.notification.extras.getString(ReminderNotifications.EXTRA_EPOCH))
        return requireNotNull(notice.notification.contentIntent)
    }
    private fun awaitNotice(id: String, predicate: (android.service.notification.StatusBarNotification) -> Boolean):
        android.service.notification.StatusBarNotification {
        val until = SystemClock.uptimeMillis() + 10000
        while (SystemClock.uptimeMillis() < until) {
            manager.activeNotifications.firstOrNull { it.tag == ReminderNotifications.tag(id) && predicate(it) }?.let { return it }
            SystemClock.sleep(100)
        }
        error("Expected actual Android notification was not posted")
    }
    private fun assertMenu() {
        awaitTag("notification-occurrence-menu")
        compose.onNodeWithTag("occurrence-move").assertIsDisplayed()
        compose.onNodeWithTag("reminder-title").assertDoesNotExist()
        compose.onNodeWithText("СРАБАТЫВАНИЕ").assertIsDisplayed()
    }
    private fun closeMenu() { compose.onNodeWithText("Закрыть").performClick(); compose.waitForIdle() }
    private fun awaitNotificationRequestConsumed() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        // The action transaction can commit before scheduler reconciliation and
        // onFinished clear the current request. Replaying an identical intent
        // during that in-flight interval is not a new notification tap.
        compose.waitUntil(15000) {
            var consumed = false
            instrumentation.runOnMainSync {
                val resumed = monitor.getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>()
                consumed = resumed.size == 1 && resumed.single().intent
                    ?.hasExtra(MainActivity.EXTRA_REMINDER_ACTION) == false
            }
            consumed && compose.onAllNodesWithTag("notification-occurrence-menu").fetchSemanticsNodes().isEmpty()
        }
    }
    private fun startWarm() {
        // External notification intents can create a new task/activity;
        // ActivityScenario tracks the original instance only. Use actual
        // instrumentation launch so teardown can close all task instances.
        instrumentation.startActivitySync(Intent(context,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        instrumentation.waitForIdleSync()
    }
    private fun closeAnyActivity() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        instrumentation.runOnMainSync {
            listOf(Stage.RESUMED,Stage.PAUSED,Stage.STARTED,Stage.STOPPED,Stage.CREATED)
                .flatMap { monitor.getActivitiesInStage(it) }.distinct()
                .filterIsInstance<MainActivity>().forEach {
                    if (!it.isFinishing && !it.isDestroyed) it.finishAndRemoveTask()
                }
        }
        instrumentation.waitForIdleSync()
        val until = SystemClock.uptimeMillis() + 10000
        var active = true
        while (active && SystemClock.uptimeMillis() < until) {
            instrumentation.runOnMainSync {
                active = listOf(Stage.RESUMED,Stage.PAUSED,Stage.STARTED,Stage.STOPPED,Stage.CREATED)
                    .flatMap { monitor.getActivitiesInStage(it) }.distinct()
                    .filterIsInstance<MainActivity>().any { !it.isFinishing && !it.isDestroyed }
            }
            if (active) SystemClock.sleep(100)
        }
        assertFalse("No live MainActivity before cold notification or after test",active)
    }
    /** Drive the actual OS notification row rather than constructing an app intent. */
    private fun tapShadeBody(title: String, frame: String? = null) {
        val automation = instrumentation.uiAutomation
        val initial = automation.serviceInfo
        val oldFlags = initial.flags
        // In Android 35 the notification shade may be a separate interactive
        // SystemUI window instead of rootInActiveWindow.
        initial.flags = oldFlags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = initial
        fun roots(): List<AccessibilityNodeInfo> = (
            listOfNotNull(automation.rootInActiveWindow) + automation.windows.mapNotNull { it.root }
        ).distinctBy { it.windowId }
        fun visit(root: AccessibilityNodeInfo, action: (AccessibilityNodeInfo) -> Unit) {
            val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var count = 0
            while (queue.isNotEmpty() && count++ < 1500) {
                val node = queue.removeFirst()
                action(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
        }
        fun dumpFailure() {
            val summary = StringBuilder()
            for (root in roots()) visit(root) { node ->
                val value = node.text?.toString().orEmpty()
                val description = node.contentDescription?.toString().orEmpty()
                if (value.isNotBlank() || description.isNotBlank() || node.isClickable) {
                    val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
                    if (summary.length < 12000) summary.append(node.packageName).append(" ")
                        .append(node.className).append(" ").append(bounds).append(" click=").append(node.isClickable)
                        .append(" text=").append(value.take(120)).append(" desc=").append(description.take(120)).append('\n')
                }
            }
            android.util.Log.e("NotificationTapTest","Shade hierarchy:\n$summary")
            val bmp = automation.takeScreenshot() ?: return
            try {
                File(requireNotNull(context.getExternalFilesDir("push-route-screenshots")),
                    "notification-shade-diagnostic.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG,100,it) }
            } finally { bmp.recycle() }
        }
        try {
            // Wait for the heads-up banner to settle before opening the shade.
            SystemClock.sleep(6500)
            automation.executeShellCommand("cmd statusbar collapse").close()
            SystemClock.sleep(400)
            if (!automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS))
                automation.executeShellCommand("cmd statusbar expand-notifications").close()
            val until = SystemClock.uptimeMillis() + 20000
            var clicked = false
            var scrolled = false
            while (!clicked && SystemClock.uptimeMillis() < until) {
                var matching: AccessibilityNodeInfo? = null
                var list: AccessibilityNodeInfo? = null
                for (root in roots()) {
                    visit(root) { node ->
                        if (node.packageName?.toString() == "com.android.systemui" && node.isVisibleToUser) {
                            // Prefer the title TextView itself over a group/header whose
                            // aggregated accessibility description also contains this title.
                            if (node.text?.toString() == title ||
                                (matching == null && node.contentDescription?.toString() == title)) matching = node
                            if (node.isScrollable) list = node
                        }
                    }
                }
                val matched = matching
                if (matched != null) {
                    // Tap the observed title bounds, not an invented screen
                    // coordinate or another row's expanding header.
                    val bounds = android.graphics.Rect().also(matched::getBoundsInScreen)
                    if (!bounds.isEmpty) {
                        if (frame != null) capture(frame, waitForCompose=false)
                        val x = bounds.exactCenterX(); val y = bounds.exactCenterY()
                        val at = SystemClock.uptimeMillis()
                        val down = android.view.MotionEvent.obtain(at,at,android.view.MotionEvent.ACTION_DOWN,x,y,0)
                        val up = android.view.MotionEvent.obtain(at,at+50,android.view.MotionEvent.ACTION_UP,x,y,0)
                        down.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                        up.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                        try { clicked = automation.injectInputEvent(down,true) && automation.injectInputEvent(up,true) }
                        finally { down.recycle(); up.recycle() }
                    }
                } else if (!scrolled && list != null) {
                    scrolled = list!!.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                }
                if (!clicked) SystemClock.sleep(200)
            }
            if (!clicked) dumpFailure()
            assertTrue("Actual exact notification title found and tapped in Android shade",clicked)
        } finally {
            val current = automation.serviceInfo
            current.flags = oldFlags
            automation.serviceInfo = current
        }
    }
    @Before fun setUp() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName,Manifest.permission.POST_NOTIFICATIONS)
        darkWas = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        instrumentation.uiAutomation.executeShellCommand("cmd uimode night yes").close()
        ReminderNotifications.createChannel(context)
    }
    @After fun tearDown() {
        instrumentation.uiAutomation.executeShellCommand("cmd statusbar collapse").close()
        closeAnyActivity()
        for (id in fixtureIds) ReminderNotifications.cancelSeries(context,id)
        // This is a disposable instrumentation fixture; remove only rows
        // belonging to our synthetic roots, including their authored queue.
        runBlocking { db.withTransaction {
            val dao = db.syncDao()
            for (rootId in fixtureIds) {
                val keys = db.occurrenceDao().getForSeries(rootId).map {
                    ReminderSyncCollections.OCCURRENCES to it.id
                } + (ReminderSyncCollections.REMINDERS to rootId)
                for ((collection,id) in keys) {
                    dao.deleteOutbox(collection,id)
                    dao.deleteRecord(collection,id)
                    dao.deleteRecord(ReminderSyncCollections.LOCAL_OCCURRENCE_BASE,id)
                    dao.deleteRecord(ReminderSyncCollections.LOCAL_CONFLICT,id)
                    dao.deleteRecord(ReminderSyncCollections.LOCAL_SERIES_CONFLICT,id)
                    dao.deleteRecord(SnapshotSession.LOCAL,snapshotBaseId(collection,id))
                    dao.deleteRecord(SnapshotSession.LOCAL,heldInboxKey(collection,id))
                }
                db.occurrenceDao().deleteForSeries(rootId)
                db.reminderDao().delete(rootId)
            }
        } }
        instrumentation.uiAutomation.executeShellCommand("cmd uimode night " + if (darkWas) "yes" else "no").close()
    }

    @Test fun warmActualContentIntentMovesConcreteRecurringSlotAndRejectsItsOldNotification() {
        val slot = currentMinute()
        val row = root("Тест пуша — ежедневное дело",slot,"daily",handled = stamp(slot))
        startWarm()
        val pending = post(row,slot,slot)
        pending.send() // exact immutable contentIntent of the posted OS notification
        assertMenu()
        capture("notification-occurrence-warm-recurring")
        tap("occurrence-move")
        awaitTag("move-save")
        compose.onNodeWithTag("reminder-title").assertDoesNotExist()
        compose.onNodeWithTag("date-tomorrow").performClick()
        tap("time-manual-toggle")
        compose.onNodeWithTag("manual-hour").performTextClearance()
        compose.onNodeWithTag("manual-hour").performTextInput("14")
        compose.onNodeWithTag("manual-minute").performTextClearance()
        compose.onNodeWithTag("manual-minute").performTextInput("20")
        tap("time-manual-toggle")
        capture("notification-occurrence-move")
        tap("move-save")
        // The existing transfer warning is shown only if another cycle is crossed.
        compose.waitUntil(15000) {
            compose.onAllNodesWithTag("move-confirm").fetchSemanticsNodes().isNotEmpty() ||
                runBlocking { db.occurrenceDao().getForSeries(row.id).isNotEmpty() }
        }
        if (compose.onAllNodesWithTag("move-confirm").fetchSemanticsNodes().isNotEmpty()) tap("move-confirm")
        compose.waitUntil(15000) { runBlocking { db.occurrenceDao().getForSeries(row.id).singleOrNull()?.state == "moved" } }
        val moved = runBlocking { db.occurrenceDao().getForSeries(row.id).single() }
        assertEquals(ReminderOccurrenceIdentity.id(row.id,slot),moved.id)
        assertEquals(stamp(slot),moved.originalSlot)
        assertEquals(stamp(slot.toLocalDate().plusDays(1).atTime(14,20)),moved.effectiveLocal)
        val same = runBlocking { requireNotNull(db.reminderDao().getById(row.id)) }
        assertEquals(row.dueLocal,same.dueLocal); assertEquals("daily",same.repeat)
        compose.waitUntil(15000) { compose.onAllNodesWithTag("move-save").fetchSemanticsNodes().isEmpty() }
        pending.send()
        awaitText("Срабатывание уже изменилось. Обновите список или разрешите конфликт синхронизации.")
        compose.onNodeWithTag("reminder-title").assertDoesNotExist()
        capture("notification-occurrence-stale")
        compose.onNodeWithText("Закрыть").performClick()
        assertEquals(moved,runBlocking { db.occurrenceDao().getForSeries(row.id).single() })
    }

    @Test fun coldActualShadeTapOpensMovedOneOffByOriginalEpochAndClosesOnlyThatSlot() {
        val effective = currentMinute()
        val original = effective.minusDays(1)
        val epoch = UUID.randomUUID().toString()
        val row = root("Тест пуша — перенесённое дело",original,"once",epoch)
        val id = ReminderOccurrenceIdentity.id(row.id,original,epoch)
        val action = ReminderOccurrenceEntity(id,row.id,stamp(original),"moved",stamp(effective),
            deliveredLocal = stamp(effective),scheduleEpoch = epoch)
        runBlocking { db.occurrenceDao().save(action) }
        // No activity is running and this is a genuine posted notification.
        closeAnyActivity()
        val pending = post(row,effective,original,action)
        tapShadeBody(row.title)
        assertMenu()
        compose.onNodeWithTag("notification-original-slot").assertTextContains("Исходный срок:",substring = true)
        capture("notification-occurrence-cold-moved")
        tap("occurrence-complete")
        compose.waitUntil(15000) { runBlocking { db.occurrenceDao().getById(id)?.state == "completed" } }
        val completed = runBlocking { requireNotNull(db.occurrenceDao().getById(id)) }
        assertEquals(epoch,completed.scheduleEpoch)
        assertEquals(stamp(original),completed.originalSlot)
        assertEquals(row.dueLocal,runBlocking { db.reminderDao().getById(row.id)?.dueLocal })
        // Wait for the first delivery to finish, not only the data transaction.
        awaitNotificationRequestConsumed()
        // The previously captured exact contentIntent cannot reopen a closed firing.
        pending.send()
        awaitText("Срабатывание уже изменилось. Обновите список или разрешите конфликт синхронизации.")
        compose.onNodeWithTag("reminder-title").assertDoesNotExist()
        compose.onNodeWithText("Закрыть").performClick()
        awaitNotificationRequestConsumed()
        // A new explicit epoch under the same root must not be mistaken for it.
        runBlocking { db.reminderDao().save(row.copy(scheduleEpoch = UUID.randomUUID().toString(),
            dueLocal = stamp(effective.plusDays(2)),lastHandledLocal = null)) }
        pending.send()
        awaitText("Срабатывание уже изменилось. Обновите список или разрешите конфликт синхронизации.")
        compose.onNodeWithTag("reminder-title").assertDoesNotExist()
        compose.onNodeWithText("Закрыть").performClick()
        assertEquals(completed,runBlocking { db.occurrenceDao().getById(id) })
    }

    @Test fun snoozedRecurringBodyKeepsOriginalSlotAndDoesNotTouchNextCycle() {
        val effective = currentMinute()
        val original = effective.minusMinutes(30)
        val epoch = UUID.randomUUID().toString()
        val row = root("Тест пуша — отложенное дело",original,"daily",epoch,stamp(original))
        val id = ReminderOccurrenceIdentity.id(row.id,original,epoch)
        val action = ReminderOccurrenceEntity(id,row.id,stamp(original),"snoozed",stamp(effective),
            deliveredLocal = stamp(effective),scheduleEpoch = epoch)
        runBlocking { db.occurrenceDao().save(action) }
        startWarm()
        post(row,effective,original,action).send()
        assertMenu()
        compose.onNodeWithTag("notification-original-slot").assertTextContains("Исходный срок:",substring = true)
        capture("notification-occurrence-deferred")
        tap("occurrence-skip")
        compose.waitUntil(15000) { runBlocking { db.occurrenceDao().getById(id)?.state == "skipped" } }
        val skipped = runBlocking { requireNotNull(db.occurrenceDao().getById(id)) }
        assertEquals(stamp(original),skipped.originalSlot); assertEquals(epoch,skipped.scheduleEpoch)
        val unchanged = runBlocking { requireNotNull(db.reminderDao().getById(row.id)) }
        assertEquals(row.dueLocal,unchanged.dueLocal); assertEquals(row.repeat,unchanged.repeat)
        assertNotNull(runBlocking { db.reminderDao().getById(row.id) })
    }

    private data class Coincidence(
        val root: ReminderEntity, val effective: LocalDateTime, val original: LocalDateTime,
        val moved: ReminderOccurrenceEntity, val notice: android.service.notification.StatusBarNotification
    )

    private fun coincidence(title: String): Coincidence {
        val effective = currentMinute()
        val original = effective.minusHours(2)
        val epoch = UUID.randomUUID().toString()
        val row = root(title, original.minusHours(2), "hourly", epoch, stamp(effective), hourInterval=2)
        val moved = ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(row.id,original,epoch),row.id,
            stamp(original),"moved",stamp(effective),deliveredLocal=stamp(effective),scheduleEpoch=epoch)
        runBlocking { db.occurrenceDao().save(moved) }
        ReminderNotifications.show(context,row,ReminderDelivery(effective,listOf(original,effective),effective,
            listOf(moved.id),false,listOf(5,10),"instrumentation", mapOf(original to OccurrenceState.MOVED)))
        val notice = awaitNotice(row.id) {
            it.notification.extras.getStringArrayList(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS) ==
                listOf(stamp(original), stamp(effective))
        }
        assertEquals(0, notice.notification.flags and Notification.FLAG_AUTO_CANCEL)
        return Coincidence(row,effective,original,moved,notice)
    }

    private fun Coincidence.action(label: String) =
        requireNotNull(notice.notification.actions.single { it.title.toString() == label }.actionIntent)

    private fun choose(index: Int, frame: String? = null) {
        awaitTag("notification-occurrence-choice")
        compose.onNodeWithTag("notification-original-choice-0").assertTextContains("Перенесено с",substring=true)
        compose.onNodeWithTag("notification-original-choice-1").assertTextContains("По расписанию:",substring=true)
        compose.onNodeWithTag("occurrence-complete").assertDoesNotExist()
        if (frame != null) capture(frame)
        tap("notification-original-choice-$index")
    }

    private fun checkSingle(f: Coincidence, index: Int, state: String): ReminderOccurrenceEntity {
        val slot = if (index == 0) f.original else f.effective
        val id = ReminderOccurrenceIdentity.id(f.root.id,slot,f.root.scheduleEpoch)
        compose.waitUntil(15000) { runBlocking { db.occurrenceDao().getById(id)?.state == state } }
        val changed = runBlocking { requireNotNull(db.occurrenceDao().getById(id)) }
        assertEquals(stamp(slot),changed.originalSlot)
        assertEquals(f.root.scheduleEpoch,changed.scheduleEpoch)
        val sibling = if (index == 0) f.effective else f.original
        val siblingRow = runBlocking { db.occurrenceDao().getById(ReminderOccurrenceIdentity.id(f.root.id,sibling,f.root.scheduleEpoch)) }
        assertEquals(if (index == 0) null else f.moved,siblingRow)
        val current = runBlocking { requireNotNull(db.reminderDao().getById(f.root.id)) }
        assertEquals(f.root.dueLocal,current.dueLocal)
        assertEquals(f.root.repeat,current.repeat)
        assertEquals(f.root.scheduleEpoch,current.scheduleEpoch)
        assertNull(runBlocking { db.occurrenceDao().getById(ReminderOccurrenceIdentity.id(f.root.id,f.effective.plusHours(2),f.root.scheduleEpoch)) })
        val remains = awaitNotice(f.root.id) {
            it.notification.extras.getStringArrayList(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS) == listOf(stamp(sibling))
        }
        assertEquals(f.notice.id,remains.id)
        assertTrue(remains.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(1, manager.activeNotifications.count { it.tag == ReminderNotifications.tag(f.root.id) })
        awaitNotificationRequestConsumed()
        return changed
    }

    @Test fun coincidentBodyTapChoosesMovedCycleAndStaleGroupCannotWriteAgain() {
        startWarm()
        val f = coincidence("Проверить почту — совпадение")
        tapShadeBody(f.root.title,"notification-collision-shade")
        choose(0,"notification-collision-chooser")
        assertMenu()
        capture("notification-collision-exact-menu")
        tap("occurrence-complete")
        val completed = checkSingle(f,0,"completed")
        // The old two-slot content intent is no longer a valid target.
        requireNotNull(f.notice.notification.contentIntent).send()
        awaitText("Срабатывание уже изменилось. Обновите список или разрешите конфликт синхронизации.")
        compose.onNodeWithText("Закрыть").performClick()
        awaitNotificationRequestConsumed()
        assertEquals(completed,runBlocking { db.occurrenceDao().getById(f.moved.id) })
        assertEquals(1,runBlocking { db.occurrenceDao().getForSeries(f.root.id).size })
    }

    @Test fun coincidentBodySkipKeepsMovedNeighbor() {
        startWarm()
        val f = coincidence("Проверить почту — один пропуск")
        requireNotNull(f.notice.notification.contentIntent).send()
        choose(1)
        assertMenu()
        tap("occurrence-skip")
        checkSingle(f,1,"skipped")
    }

    @Test fun coincidentQuickSkipRequiresExactChoiceEvenWithoutOtherScopeHint() {
        instrumentation.uiAutomation.executeShellCommand("cmd uimode night no").close()
        startWarm()
        val f = coincidence("Проверить почту — быстрый пропуск")
        f.action("Пропустить").send()
        choose(0,"notification-collision-quick-skip")
        awaitTag("skip-one")
        tap("skip-one")
        checkSingle(f,0,"skipped")
    }

    @Test fun coincidentQuickMoveUsesOnlySelectedOriginal() {
        startWarm()
        val f = coincidence("Проверить почту — быстрый перенос")
        f.action("Перенести").send()
        choose(1)
        awaitTag("move-save")
        tap("date-tomorrow")
        tap("time-manual-toggle")
        compose.onNodeWithTag("manual-hour").performTextClearance()
        compose.onNodeWithTag("manual-hour").performTextInput("14")
        compose.onNodeWithTag("manual-minute").performTextClearance()
        compose.onNodeWithTag("manual-minute").performTextInput("20")
        tap("time-manual-toggle")
        tap("move-save")
        val id = ReminderOccurrenceIdentity.id(f.root.id,f.effective,f.root.scheduleEpoch)
        compose.waitUntil(15000) {
            compose.onAllNodesWithTag("move-confirm").fetchSemanticsNodes().isNotEmpty() ||
                runBlocking { db.occurrenceDao().getById(id)?.state == "moved" }
        }
        if (compose.onAllNodesWithTag("move-confirm").fetchSemanticsNodes().isNotEmpty()) tap("move-confirm")
        val moved = checkSingle(f,1,"moved")
        assertEquals(stamp(f.effective.toLocalDate().plusDays(1).atTime(14,20)),moved.effectiveLocal)
    }

    @Test fun coincidentQuickSnoozeUsesOnlySelectedOriginal() {
        val store = SnoozeIntervalStore.get(context)
        val saved = store.intervals()
        try {
            assertTrue(store.save(listOf(5,10)))
            startWarm()
            val f = coincidence("Проверить почту — быстрая отсрочка")
            f.action("Отложить").send()
            choose(0)
            tap("snooze-choice-5")
            val snoozed = checkSingle(f,0,"snoozed")
            val deadline = requireNotNull(ReminderDates.parseStorage(snoozed.effectiveLocal))
            assertTrue(deadline >= f.effective.plusMinutes(5))
            assertTrue(deadline < f.effective.plusHours(2))
        } finally { store.save(saved) }
    }

    @Test fun coincidentExplicitDayScopeKeepsEarlierAndTomorrowCycles() {
        startWarm()
        val f = coincidence("Проверить почту — до конца дня")
        f.action("Пропустить").send()
        choose(1)
        awaitTag("skip-day")
        capture("notification-collision-day-scope")
        tap("skip-day")
        compose.waitUntil(15000) { runBlocking {
            db.occurrenceDao().getById(f.moved.id)?.state == "skipped" &&
                db.occurrenceDao().getById(ReminderOccurrenceIdentity.id(f.root.id,f.effective,f.root.scheduleEpoch))?.state == "skipped"
        } }
        awaitNotificationRequestConsumed()
        val rows = runBlocking { db.occurrenceDao().getForSeries(f.root.id) }
        assertTrue(rows.all { it.state == "skipped" })
        assertTrue(rows.any { it.id == f.moved.id })
        generateSequence(f.effective) { it.plusHours(2) }.takeWhile { it.toLocalDate()==f.effective.toLocalDate() }
            .forEach { slot -> assertTrue(rows.any { it.originalSlot == stamp(slot) }) }
        val earlier = f.original.minusHours(2)
        assertFalse(rows.any { it.originalSlot == stamp(earlier) })
        val tomorrow = generateSequence(f.effective) { it.plusHours(2) }.first { it.toLocalDate()>f.effective.toLocalDate() }
        assertFalse(rows.any { it.originalSlot == stamp(tomorrow) })
        compose.waitUntil(10000) { manager.activeNotifications.none { it.tag == ReminderNotifications.tag(f.root.id) } }
    }

    @Test fun twoRenamesRefreshExistingNotificationAndDoNotResurrectSwipedOne() {
        startWarm()
        val slot = currentMinute()
        val row = root("Сверить план",slot,"daily",handled=stamp(slot))
        val other = root("Другой сигнал",slot,"daily",handled=stamp(slot))
        post(row,slot,slot); post(other,slot,slot)
        val before = awaitNotice(row.id) { true }
        val unrelated = awaitNotice(other.id) { true }
        for (title in listOf("Сверить новый план","Сверить обновлённый план")) {
            runBlocking {
                db.reminderDao().save(row.copy(title=title))
                ReminderScheduler(context,db.reminderDao(),db.occurrenceDao()).reconcile("rename-test")
            }
            val refreshed = awaitNotice(row.id) { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()==title }
            assertEquals(before.id,refreshed.id)
            assertEquals(before.notification.`when`,refreshed.notification.`when`)
            assertTrue(refreshed.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(unrelated.id,awaitNotice(other.id) { true }.id)
            assertEquals("Другой сигнал",awaitNotice(other.id) { true }.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        }
        // The test explicitly dismisses the other already delivered signal.
        // Verify independence while both are visible first (above), then tap
        // the exact remaining row without Android auto-grouping ambiguity.
        manager.cancel(unrelated.tag,unrelated.id)
        compose.waitUntil(10000) { manager.activeNotifications.none { it.tag == unrelated.tag } }
        runBlocking {
            db.reminderDao().save(other.copy(title="Не воскрешать"))
            ReminderScheduler(context,db.reminderDao(),db.occurrenceDao()).reconcile("rename-dismissed")
        }
        assertFalse(manager.activeNotifications.any { it.tag == unrelated.tag })
        val stillVisible = awaitNotice(row.id) {
            it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()=="Сверить обновлённый план"
        }
        assertEquals(before.id,stillVisible.id)
        closeAnyActivity()
        tapShadeBody("Сверить обновлённый план","notification-renamed-shade")
        try {
            assertMenu()
            compose.onNodeWithTag("occurrence-menu-title").assertTextContains("Сверить обновлённый план",substring=true)
        } catch (t: Throwable) {
            capture("notification-renamed-route-failure",waitForCompose=false)
            throw t
        }
        capture("notification-renamed-exact-menu")
        closeMenu()
        awaitNotificationRequestConsumed()
    }

    @Test fun incompleteOldQuickIntentsNeverResolveCurrentMovedSlot() {
        startWarm()
        val effective = currentMinute()
        val original = effective.minusMinutes(30)
        val epoch = UUID.randomUUID().toString()
        val row = root("Старая команда без срока",original,"daily",epoch,stamp(original))
        val action = ReminderOccurrenceEntity(ReminderOccurrenceIdentity.id(row.id,original,epoch),row.id,
            stamp(original),"moved",stamp(effective),deliveredLocal=stamp(effective),scheduleEpoch=epoch)
        runBlocking { db.occurrenceDao().save(action) }
        for (missing in listOf<String?>(null,"invalid")) {
            val oldActivity = Intent(context,MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                data = android.net.Uri.parse("pockethub-reminder://old-quick/" + UUID.randomUUID())
                putExtra(MainActivity.EXTRA_OPEN_REMINDERS,true)
                putExtra(MainActivity.EXTRA_REMINDER_ACTION,ReminderNotifications.ACTION_SKIP)
                putExtra(MainActivity.EXTRA_REMINDER_SERIES_ID,row.id)
                putStringArrayListExtra(MainActivity.EXTRA_REMINDER_SLOTS,arrayListOf(stamp(original)))
                putExtra(ReminderNotifications.EXTRA_EPOCH,epoch)
                missing?.let { putExtra(MainActivity.EXTRA_REMINDER_EFFECTIVE,it) }
            }
            PendingIntent.getActivity(context,51,oldActivity,PendingIntent.FLAG_IMMUTABLE).send()
            awaitText("Это уведомление не содержит точного срока. Откройте нужное срабатывание в списке.")
            compose.onNodeWithText("Закрыть").performClick()
            awaitNotificationRequestConsumed()
            val oldBroadcast = Intent(context,dev.mishakov.pockethub.notifications.ReminderActionReceiver::class.java).apply {
                this.action = ReminderNotifications.ACTION_SKIP
                data = android.net.Uri.parse("pockethub-reminder://old-broadcast/" + UUID.randomUUID())
                putExtra(ReminderNotifications.EXTRA_SERIES_ID,row.id)
                putStringArrayListExtra(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS,arrayListOf(stamp(original)))
                putExtra(ReminderNotifications.EXTRA_EPOCH,epoch)
                missing?.let { putExtra(ReminderNotifications.EXTRA_EFFECTIVE_SLOT,it) }
            }
            val delivered = java.util.concurrent.CountDownLatch(1)
            PendingIntent.getBroadcast(context,52,oldBroadcast,PendingIntent.FLAG_IMMUTABLE)
                .send(0,{ _,_,_,_,_ -> delivered.countDown() },android.os.Handler(android.os.Looper.getMainLooper()))
            assertTrue("Broadcast completed",delivered.await(10,java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf(action),runBlocking { db.occurrenceDao().getForSeries(row.id) })
        }
    }

    @Test fun legacyVisibleNotificationIsRefreshedInPlaceAndOldSeriesOnlyIntentNeverEditsSeries() {
        val slot = currentMinute()
        val row = root("Тест пуша — старый формат",slot,"daily",handled = stamp(slot))
        val oldIntent = Intent(context,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_REMINDERS,true)
            .putExtra(MainActivity.EXTRA_REMINDER_ID,row.id)
        val old = PendingIntent.getActivity(context,row.id.hashCode(),oldIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = Notification.Builder(context,ReminderNotifications.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder).setContentTitle(row.title)
            .setContentIntent(old).addExtras(android.os.Bundle().apply {
                putString(ReminderNotifications.EXTRA_SERIES_ID,row.id)
                putString(ReminderNotifications.EXTRA_EFFECTIVE_SLOT,stamp(slot))
                putStringArrayList(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS,arrayListOf(stamp(slot)))
            }).build()
        manager.notify(ReminderNotifications.tag(row.id),19,notice)
        // Android enqueues notify() asynchronously; establish the test's
        // premise that the legacy notification is actually visible before
        // invoking the on-resume reconciliation which reads activeNotifications.
        val postedLegacy = awaitNotice(row.id) { it.id == 19 &&
            (it.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) == 0 }
        assertEquals(stamp(slot), postedLegacy.notification.extras.getString(ReminderNotifications.EXTRA_EFFECTIVE_SLOT))
        // This is exactly the scheduler's existing on-resume refresh path.
        runBlocking { ReminderScheduler(context,db.reminderDao(),db.occurrenceDao()).reconcile("tap-test-refresh") }
        val refreshed = awaitNotice(row.id) { (it.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0 }
        assertEquals(19,refreshed.id)
        assertTrue((refreshed.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
        startWarm()
        requireNotNull(refreshed.notification.contentIntent).send()
        assertMenu(); closeMenu()
        old.send()
        awaitText("Это уведомление не содержит точного срока. Откройте нужное срабатывание в списке.")
        compose.onNodeWithTag("reminder-title").assertDoesNotExist()
        compose.onNodeWithText("Закрыть").performClick()
        assertTrue(runBlocking { db.occurrenceDao().getForSeries(row.id).isEmpty() })
    }
}

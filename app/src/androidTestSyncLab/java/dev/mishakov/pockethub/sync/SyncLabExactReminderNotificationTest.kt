package dev.mishakov.pockethub.sync

import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import dev.mishakov.pockethub.MainActivity
import dev.mishakov.pockethub.notifications.ReminderNotifications
import org.junit.Rule
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobScheduler
import android.content.Intent
import android.os.BatteryManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.BuildConfig
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.notifications.ReminderAlarmReceiver
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.transport.SyncLabPolicy
import dev.mishakov.pockethub.sync.transport.SyncWire
import dev.mishakov.pockethub.sync.transport.WebDavObjectStore
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncLabExactReminderNotificationTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun naturallyDispatchedJobImportsAndPublishesExactNotification() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(BuildConfig.SYNC_LAB)
        assertEquals("dev.mishakov.pockethub.release.synclab", context.packageName)
        val database = ReminderDatabase.getInstance(context)
        val config = SyncConfig(SyncProvider.WEBDAV, SyncLabPolicy.ROOT, "sync-lab", "synthetic-fixture-only")
        val dav = WebDavObjectStore(config.folder, config.username, config.password)
        val cloud = ReminderCloudSync(context, database)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val prefs = SyncHealth.prefs(context)
        val id = ReminderSyncJob.PENDING
        val target = Intent(context, ReminderAlarmReceiver::class.java).setAction(ReminderScheduler.ACTION_ALARM)
        fun pendingAlarm(): PendingIntent? = PendingIntent.getBroadcast(context, 1, target,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)

        assertFalse("Fresh lab package must not have pre-granted notifications.",
            ReminderNotifications.isAllowed(context))
        val launch = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_REMINDERS, true)
        ActivityScenario.launch<MainActivity>(launch).use {
            compose.onNodeWithText("Разрешить уведомления").performClick()
            val automation = instrumentation.uiAutomation
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            val controllers = setOf("com.android.permissioncontroller", "com.google.android.permissioncontroller")
            val permissionDeadline = SystemClock.elapsedRealtime() + 15_000L
            var clicked = false
            while (!clicked && SystemClock.elapsedRealtime() < permissionDeadline) {
                val active = automation.rootInActiveWindow
                if (active != null && active.packageName?.toString().orEmpty() in controllers) {
                    clicked = controllers.asSequence().flatMap { controller ->
                        active.findAccessibilityNodeInfosByViewId("$controller:id/permission_allow_button").asSequence()
                    }.firstOrNull { it.isVisibleToUser && it.isEnabled }
                        ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                }
                if (!clicked) delay(250)
            }
            assertTrue("Normal Android notification permission dialog was not accepted.", clicked)
            val grantDeadline = SystemClock.elapsedRealtime() + 10_000L
            while (!ReminderNotifications.isAllowed(context) && SystemClock.elapsedRealtime() < grantDeadline) delay(250)
            assertTrue("Notification permission not granted to the lab package.", ReminderNotifications.isAllowed(context))
            assertFalse("Fresh lab package must start without special exact-alarm access.",
                alarmManager.canScheduleExactAlarms())
            compose.onNodeWithText("Разрешить точное расписание").performClick()
            val settingsPackages = setOf("com.android.settings", "com.google.android.settings")
            val exactDeadline = SystemClock.elapsedRealtime() + 15_000L
            var exactClicked = false
            var settingsSeen = false
            var appHeaderSeen = false
            var labelSeen = false
            var switchSeen = false
            fun hasLabel(node: AccessibilityNodeInfo, value: String) =
                node.isVisibleToUser && (node.text?.toString() == value || node.contentDescription?.toString() == value)
            fun descendants(node: AccessibilityNodeInfo, depth: Int): Sequence<AccessibilityNodeInfo> = sequence {
                yield(node)
                if (depth > 0) for (index in 0 until node.childCount) {
                    node.getChild(index)?.let { yieldAll(descendants(it, depth - 1)) }
                }
            }
            while (!exactClicked && SystemClock.elapsedRealtime() < exactDeadline) {
                val page = automation.rootInActiveWindow
                if (page != null && page.packageName?.toString().orEmpty() in settingsPackages) {
                    settingsSeen = true
                    val labHeader = descendants(page, 14).any { hasLabel(it, "PocketHub Sync Lab") }
                    val title = descendants(page, 14).filter {
                        hasLabel(it, "Allow setting alarms and reminders")
                    }.firstOrNull()
                    appHeaderSeen = appHeaderSeen || labHeader
                    labelSeen = labelSeen || title != null
                    // The read-only Android 35 audit found a single
                    // checkable android.view.View directly owning this label.
                    // Match that exact node and fail closed on any UI drift.
                    if (labHeader && title != null) {
                        val exactParent = title.parent
                        val uniqueSetting = descendants(page, 14).filter {
                            it.isVisibleToUser && it.isEnabled && it.isCheckable
                        }.toList().singleOrNull()
                        val verified = exactParent != null && exactParent == uniqueSetting &&
                            exactParent.className?.toString() == "android.view.View" &&
                            exactParent.isClickable && !exactParent.isChecked &&
                            exactParent.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                        switchSeen = switchSeen || verified
                        if (verified) exactClicked = exactParent!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                }
                if (!exactClicked) delay(250)
            }
            assertTrue("Package-specific exact UI: settings=$settingsSeen labHeader=$appHeaderSeen label=$labelSeen switch=$switchSeen", exactClicked)
            val exactGrantDeadline = SystemClock.elapsedRealtime() + 10_000L
            while (!alarmManager.canScheduleExactAlarms() && SystemClock.elapsedRealtime() < exactGrantDeadline) delay(250)
            assertTrue("Settings did not grant exact alarm access to the lab package.", alarmManager.canScheduleExactAlarms())
            assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))

        }
        // The Activity is actually finished before any sync binding or peer data.
        // Both package-specific permissions were accepted through supported Android UI.
        assertNull(cloud.connectionId())
        assertTrue(dav.listNames().isEmpty())
        assertTrue(database.reminderDao().getAllForBackup().isEmpty())
        // Only establish the empty binding here. Seed the peer revision after
        // first sync, so no foreground path can import the actual reminder.
        cloud.confirmFirstSync(cloud.prepareFirstSync(config))
        val time = LocalDateTime.now().plusMinutes(4).withSecond(0).withNano(0)
        val row = ReminderEntity("synthetic-natural-job", "Synthetic background check",
            ReminderDates.formatStorage(time), "once", true, null, null)
        val remote = SyncChange(row.id, SyncRevision(1, "synthetic-lab-peer"), ReminderSyncCodec.encode(row))
        assertTrue(dav.putNew(SyncWire.name(remote.revision), SyncWire.encode(
            SyncEnvelope(ReminderSyncCollections.REMINDERS, remote))))
        assertNull(database.reminderDao().getById(row.id))
        // Empty-profile reconciliation creates the PendingIntent token before
        // cancelling its AlarmManager entry. Token existence alone does not
        // mean there is an alarm; require the new ALARM_SET epoch below.
        AndroidSyncConfigSource(context).save(config)
        assertEquals(config, AndroidSyncConfigSource(context).load())
        ReminderDiagnostics.clear(context)
        val journal = File(context.filesDir, "reminder-diagnostics.log")
        val baseline = prefs.getLong(SyncHealth.BACKGROUND_OK, 0L)
        val allowed = listOf("SYNC_JOB_SCHEDULED id=$id", "SYNC_JOB_START id=$id",
            "SYNC_JOB_REAL id=$id", "SYNC_COMMIT applied=1", "ALARM_SET ",
            "SYNC_OK source=job-$id applied=1 uploaded=0 pending=false")
        fun stage(line: String): Int = allowed.indexOfFirst { line.contains(" $it") }
        fun events(): List<String> = journal.readLines(Charsets.UTF_8)
        fun evidence(value: String) {
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\n$value\n") })
        }
        val profile = InstrumentationRegistry.getArguments().getString("powerProfile")
        require(profile == "saver" || profile == "control")
        val saver = profile == "saver"
        val power = context.getSystemService(PowerManager::class.java)
        val battery = context.getSystemService(BatteryManager::class.java)
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).bufferedReader().use { it.readText().trim() }
        assertEquals("1", shell("getprop ro.kernel.qemu"))
        assertEquals(35, android.os.Build.VERSION.SDK_INT)
        assertFalse(power.isPowerSaveMode)
        fun matches() = !battery.isCharging && !power.isInteractive && power.isPowerSaveMode == saver
        fun sample(phase: String) {
            val valid = matches()
            if (!valid || phase != "waiting") {
                evidence("SYNC_LAB_POWER profile=$profile phase=$phase elapsed_ms=" + SystemClock.elapsedRealtime() +
                    " charging=" + battery.isCharging + " interactive=" + power.isInteractive +
                    " saver=" + power.isPowerSaveMode + " idle=" + power.isDeviceIdleMode +
                    " exempt=" + power.isIgnoringBatteryOptimizations(context.packageName))
            }
            assertTrue("Requested power profile not observed at $phase", valid)
        }
        try {
            // The battery service can report unplugged before the power service
            // has processed that change. Wait for both before requesting saver.
            shell("dumpsys battery set level 60")
            shell("dumpsys battery set status 3")
            shell("dumpsys battery unplug")
            fun unplugged(): Boolean {
                val state = shell("dumpsys power").lineSequence().map { it.trim() }
                return !battery.isCharging && state.any { it == "mIsPowered=false" } &&
                    state.none { it == "mIsPowered=true" } && state.any { it == "mBatteryLevel=60" }
            }
            val unplugDeadline = SystemClock.elapsedRealtime() + 20_000L
            while (!unplugged() && SystemClock.elapsedRealtime() < unplugDeadline) delay(500)
            assertTrue("Power service did not confirm unplugged battery at 60%", unplugged())
            evidence("SYNC_LAB_BATTERY profile=$profile powered=false level=60 elapsed_ms=" +
                SystemClock.elapsedRealtime())
            val modeDeadline = SystemClock.elapsedRealtime() + 15_000L
            while (power.isPowerSaveMode != saver && SystemClock.elapsedRealtime() < modeDeadline) {
                shell("cmd power set-mode " + if (saver) "1" else "0")
                delay(1000)
            }
            evidence("SYNC_LAB_MODE profile=$profile saver=" + power.isPowerSaveMode +
                " elapsed_ms=" + SystemClock.elapsedRealtime())
            assertEquals("Battery saver state before screen off", saver, power.isPowerSaveMode)
            shell("input keyevent KEYCODE_SLEEP")
            val settle = SystemClock.elapsedRealtime() + 15_000L
            while (!matches() && SystemClock.elapsedRealtime() < settle) delay(250)
            sample("before_enqueue")
            // Real enqueue only, not onStartJob(), runPass(), dispatch,
            // cmd jobscheduler run, foreground sync, or scheduler overrides.
            ReminderSyncJob.schedulePending(context)
            assertEquals(context.packageName, scheduler.getPendingJob(id)?.service?.packageName)
            val deadline = SystemClock.elapsedRealtime() + 150_000L
            while ((prefs.getLong(SyncHealth.BACKGROUND_OK, 0L) <= baseline || events().none { stage(it) == 5 }) &&
                SystemClock.elapsedRealtime() < deadline) {
                delay(500)
                sample("waiting")
            }
            sample("job_check")
            val trace = events()
            val found = trace.map(::stage).filter { it >= 0 }.distinct()
            val elapsed = Regex(" elapsed=([0-9]+) ")
            val times = trace.mapNotNull { line ->
                val index = stage(line)
                val millis = elapsed.find(line)?.groupValues?.get(1)?.toLongOrNull()
                if (index < 0 || millis == null) null else index to millis
            }.distinctBy { it.first }
            val scheduledAt = times.firstOrNull { it.first == 0 }?.second
            evidence("SYNC_LAB_NATURAL_JOB stages=" + times.joinToString(",") {
                allowed[it.first] + "+" + (scheduledAt?.let { baselineMs -> it.second - baselineMs } ?: -1L) + "ms"
            })
            if (prefs.getLong(SyncHealth.BACKGROUND_OK, 0L) <= baseline) {
                val scheduled = found.contains(0)
                val started = found.contains(1)
                val reason = if (android.os.Build.VERSION.SDK_INT >= 34)
                    scheduler.getPendingJobReason(id).toString() else "unavailable"
                val failed = trace.any { it.contains(" SYNC_FAILURE ") || it.contains(" SYNC_JOB_CONFIG_UNAVAILABLE ") }
                throw AssertionError(if (!scheduled) "Job 8411 not scheduled"
                    else if (!started) "Job 8411 scheduler deferral: pending reason code $reason after 150s"
                    else "Job 8411 dispatched but not complete: failure observed=$failed, pending reason code $reason")
            }
            assertEquals(allowed.indices.toList(), found)
            assertFalse(trace.any { it.contains(" SYNC_FOREGROUND_") || it.contains(" SYNC_START source=manual") })
            assertEquals(row.dueLocal, database.reminderDao().getById(row.id)?.dueLocal)
            assertTrue(database.syncDao().pending(1).isEmpty())
            val epoch = time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            assertTrue(trace.any { it.contains(" ALARM_SET mode=exact ") && it.endsWith("epochMs=$epoch") })
            assertEquals(context.packageName, pendingAlarm()?.creatorPackage)
            val exactAccess = alarmManager.canScheduleExactAlarms()
            assertTrue("Test requires exact alarm access granted through this package settings page.", exactAccess)
            evidence("SYNC_LAB_EXACT_NOTIFICATION_REGISTERED job=8411 exact_access=true mode=exact")
            val notifications = context.getSystemService(NotificationManager::class.java)
            val tag = ReminderNotifications.tag(row.id)
            val waitMs = (epoch - System.currentTimeMillis()).coerceAtLeast(0L) + 120_000L
            val notifyDeadline = SystemClock.elapsedRealtime() + waitMs
            fun current() = notifications.activeNotifications.singleOrNull {
                it.packageName == context.packageName && it.tag == tag && it.id == 0
            }
            while (current() == null && SystemClock.elapsedRealtime() < notifyDeadline) {
                delay(500)
                sample("waiting")
            }
            val published = current()
            val alarmReceived = events().any { it.contains(" RECEIVER_ENTER action=" + ReminderScheduler.ACTION_ALARM) }
            if (published == null) throw AssertionError(
                "Registered exact alarm; no matching OS notification within due time + 120s; receiver_seen=$alarmReceived")
            assertTrue("No real alarm broadcast was observed.", alarmReceived)
            assertEquals("pockethub_reminders_v1", published.notification.channelId)
            assertEquals(row.dueLocal, published.notification.extras.getString(ReminderNotifications.EXTRA_EFFECTIVE_SLOT))
            val traceDeadline = SystemClock.elapsedRealtime() + 5_000L
            fun postedTrace() = events().any { it.contains(" NOTIFY_RETURNED id=" + row.id + " slot=" + row.dueLocal) }
            while (!postedTrace() && SystemClock.elapsedRealtime() < traceDeadline) delay(100)
            assertTrue("No scoped app post receipt after actual receiver.", postedTrace())
            // Leave a short observation window for immediate double delivery.
            repeat(10) { delay(500); sample("waiting") }
            sample("published")
            assertEquals(1, database.reminderDao().getAllForBackup().size)
            assertEquals(1, notifications.activeNotifications.count { it.tag == tag })
            assertEquals(1, events().count { it.contains(" NOTIFY_RETURNED id=" + row.id + " slot=" + row.dueLocal) })
            assertFalse(events().any { it.contains(" SYNC_FOREGROUND_") || it.contains(" SYNC_START source=manual") })
            evidence("SYNC_LAB_SINGLE_POST rows=1 active=1 posts=1")
            evidence("SYNC_LAB_EXACT_NOTIFICATION_PASS job=8411 receiver=true os_active=true notification_id=0 delay_ms=" +
                (published.postTime - epoch))
            notifications.cancel(tag, 0)

        } finally {
            shell("cmd power set-mode 0")
            shell("dumpsys battery reset")
            shell("input keyevent KEYCODE_WAKEUP")
            scheduler.cancel(id)
            pendingAlarm()?.let { alarmManager.cancel(it); it.cancel() }
        }
    }
}

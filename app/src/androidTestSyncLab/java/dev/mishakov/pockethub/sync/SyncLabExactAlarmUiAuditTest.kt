package dev.mishakov.pockethub.sync

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlarmManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.BuildConfig
import dev.mishakov.pockethub.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Read-only structural audit of the one explicitly opened lab-app Settings page. */
@RunWith(AndroidJUnit4::class)
class SyncLabExactAlarmUiAuditTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun auditExactAlarmAccessibilityWithoutGrant() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(BuildConfig.SYNC_LAB)
        assertEquals("dev.mishakov.pockethub.release.synclab", context.packageName)
        val alarms = context.getSystemService(AlarmManager::class.java)
        assertFalse(alarms.canScheduleExactAlarms())
        val launch = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_REMINDERS, true)
        ActivityScenario.launch<MainActivity>(launch).use {
            compose.onNodeWithText("Разрешить точное расписание").performClick()
            val automation = instrumentation.uiAutomation
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            val controllers = setOf("com.android.settings", "com.google.android.settings")
            fun nodes(root: AccessibilityNodeInfo, depth: Int): Sequence<AccessibilityNodeInfo> = sequence {
                yield(root)
                if (depth > 0) for (index in 0 until root.childCount) {
                    root.getChild(index)?.let { yieldAll(nodes(it, depth - 1)) }
                }
            }
            fun label(node: AccessibilityNodeInfo, value: String) =
                node.isVisibleToUser && (node.text?.toString() == value || node.contentDescription?.toString() == value)
            fun safe(value: CharSequence?) = value?.toString()
                ?.takeIf { it.length <= 100 && it.matches(Regex("[A-Za-z0-9._:/-]+")) } ?: "-"
            fun shape(node: AccessibilityNodeInfo): String =
                "class=" + safe(node.className) + " id=" + safe(node.viewIdResourceName) +
                    " checkable=" + node.isCheckable + " checked=" + node.isChecked +
                    " clickable=" + node.isClickable + " visible=" + node.isVisibleToUser +
                    " enabled=" + node.isEnabled + " click_action=" +
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val deadline = SystemClock.elapsedRealtime() + 15_000L
            var proof: String? = null
            while (proof == null && SystemClock.elapsedRealtime() < deadline) {
                val page = automation.rootInActiveWindow
                if (page?.packageName?.toString().orEmpty() in controllers && page != null &&
                    nodes(page, 14).any { label(it, "PocketHub Sync Lab") }) {
                    val title = nodes(page, 14).firstOrNull { label(it, "Allow setting alarms and reminders") }
                    if (title != null) {
                        val path = generateSequence(title) { it.parent }.take(5).map(::shape).toList()
                        val candidates = nodes(page, 14).filter {
                            it.isVisibleToUser && (it.isCheckable ||
                                it.className?.toString()?.contains("Switch") == true ||
                                it.viewIdResourceName?.contains("switch", ignoreCase = true) == true)
                        }.take(8).map(::shape).toList()
                        proof = "SYNC_LAB_EXACT_UI_AUDIT label_ancestry=" + path.joinToString(" | ") +
                            " page_switch_roles=" + candidates.joinToString(" | ").ifEmpty { "none" }
                    }
                }
                if (proof == null) delay(250)
            }
            assertNotNull("Exact app header and supported permission label were not obtained; no Settings dump.", proof)
            assertFalse("Audit must not grant permission.", alarms.canScheduleExactAlarms())
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\n$proof\n") })
            assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        }
        assertFalse(alarms.canScheduleExactAlarms())
    }
}

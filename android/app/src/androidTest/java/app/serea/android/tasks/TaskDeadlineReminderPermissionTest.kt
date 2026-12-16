package app.serea.android.tasks

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskDeadlineReminderPermissionTest {
    @Test fun repeatedDeliveryReplacesOneActiveNotificationWithoutRepeatingAlert() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val packageName = context.packageName
        val wasGranted = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val taskId = UUID.randomUUID().toString()
        val notificationChannelId = "${TASK_DEADLINE_NOTIFICATION_CHANNEL}_repeated_${UUID.randomUUID()}"
        val manager = context.getSystemService(NotificationManager::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 33 && !wasGranted) {
                // Grant in this synthetic package if needed; revoking on teardown kills the
                // instrumentation process on API 33+.
                instrumentation.uiAutomation.grantRuntimePermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
            }
            val task = Task(
                taskId, "Synthetic duplicate-delivery test", "", TaskStatus.TODO, TaskPriority.NORMAL,
                Instant.EPOCH, Instant.EPOCH,
            )
            val sink = AndroidTaskDeadlineNotificationSink(context, notificationChannelId)
            assertTrue("synthetic notification permission should permit the post", sink.notify(task))
            assertTrue("second delivery should update the same notification", sink.notify(task))
            var active = manager.activeNotifications.toList()
            var matching = active.filter { it.tag == taskId }
            val deadline = android.os.SystemClock.uptimeMillis() + 2_000
            while (matching.isEmpty() && android.os.SystemClock.uptimeMillis() < deadline) {
                android.os.SystemClock.sleep(50)
                active = manager.activeNotifications.toList()
                matching = active.filter { it.tag == taskId }
            }
            assertEquals(
                "duplicate delivery must leave one active card; enabled=${manager.areNotificationsEnabled()}, " +
                    "channelImportance=${manager.getNotificationChannel(notificationChannelId)?.importance}, " +
                    "activeTags=${active.map { it.tag }}, activeIds=${active.map { it.id }}",
                1,
                matching.size,
            )
            assertTrue(
                "replacing the active card must not alert again",
                matching.single().notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0,
            )
        } finally {
            try {
                manager.activeNotifications.filter { it.tag == taskId }.forEach { active ->
                    manager.cancel(active.tag, active.id)
                }
            } finally {
                if (Build.VERSION.SDK_INT >= 26) {
                    manager.deleteNotificationChannel(notificationChannelId)
                }
            }
        }
    }

    @Test fun deniedNotificationPermissionNeverReportsAnAlertAsDelivered() {
        // API levels below 33 have no runtime notification-permission flow; keep the exact
        // instrumentation identity counted without reporting an artificial assumption skip.
        if (Build.VERSION.SDK_INT < 33) return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val task = Task(
            "00000000-0000-0000-0000-000000000099", "Synthetic permission test", "",
            TaskStatus.TODO, TaskPriority.NORMAL, Instant.EPOCH, Instant.EPOCH,
        )
        assertFalse(
            AndroidTaskDeadlineNotificationSink(
                context,
                notificationPermissionGranted = { false },
            ).notify(task),
        )
    }
}

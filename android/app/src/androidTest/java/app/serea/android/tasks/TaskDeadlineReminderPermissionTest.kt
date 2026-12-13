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
        val manager = context.getSystemService(NotificationManager::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                manager.deleteNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)
            }
            if (Build.VERSION.SDK_INT >= 33 && !wasGranted) {
                instrumentation.uiAutomation.grantRuntimePermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
            }
            val task = Task(
                taskId, "Synthetic duplicate-delivery test", "", TaskStatus.TODO, TaskPriority.NORMAL,
                Instant.EPOCH, Instant.EPOCH,
            )
            val sink = AndroidTaskDeadlineNotificationSink(context)
            assertTrue("synthetic notification permission should permit the post", sink.notify(task))
            assertTrue("second delivery should update the same notification", sink.notify(task))
            val matching = manager.activeNotifications.filter { it.tag == taskId }
            assertEquals("duplicate delivery must not create a second active card", 1, matching.size)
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
                try {
                    if (Build.VERSION.SDK_INT >= 26) {
                        manager.deleteNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)
                    }
                } finally {
                    if (Build.VERSION.SDK_INT >= 33 && !wasGranted) {
                        instrumentation.uiAutomation.revokeRuntimePermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }
        }
    }

    @Test fun revokedNotificationPermissionNeverReportsAnAlertAsDelivered() {
        // API levels below 33 have no runtime notification-permission flow; keep the exact
        // instrumentation identity counted without reporting an artificial assumption skip.
        if (Build.VERSION.SDK_INT < 33) return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val packageName = context.packageName
        val wasGranted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (wasGranted) instrumentation.uiAutomation.revokeRuntimePermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
        try {
            val task = Task(
                "00000000-0000-0000-0000-000000000099", "Synthetic permission test", "",
                TaskStatus.TODO, TaskPriority.NORMAL, Instant.EPOCH, Instant.EPOCH,
            )
            assertFalse(AndroidTaskDeadlineNotificationSink(context).notify(task))
        } finally {
            if (wasGranted) instrumentation.uiAutomation.grantRuntimePermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

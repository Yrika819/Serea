package app.serea.android.tasks

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskDeadlineReminderPersistenceTest {
    @Test fun reminderIndexIsEncryptedAndRoundTripsWithoutTaskText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("task_deadline_reminder_index", android.content.Context.MODE_PRIVATE)
        val index = AndroidTaskDeadlineReminderIndex(context, KeystoreTaskCipher())
        val previous = index.read()
        val firstId = "00000000-0000-0000-0000-000000000098"
        val secondId = "00000000-0000-0000-0000-000000000097"
        val plans = listOf(
            TaskDeadlineReminderPlan(firstId, 7, Instant.parse("2026-10-25T09:00:00Z").toEpochMilli()),
            TaskDeadlineReminderPlan(secondId, 3, Instant.parse("2026-10-26T16:30:00Z").toEpochMilli()),
        )
        val expected = previous + plans
        try {
            index.replace(expected)
            val storedCiphertext = requireNotNull(preferences.getString("plans", null))
            assertFalse("The persisted alarm index must not contain plaintext task IDs.", storedCiphertext.contains(firstId))
            assertFalse("The persisted alarm index must not contain plaintext task IDs.", storedCiphertext.contains(secondId))
            assertEquals(expected, index.read())
        } finally {
            index.replace(previous)
        }
    }

    @Test fun orphanCleanupCancelsOnlyIneligibleOwnedSystemNotifications() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val taskChannelBefore = manager.getNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)
        val createdTaskChannel = taskChannelBefore == null
        val controlChannelId = "task_cleanup_${UUID.randomUUID()}"
        val taskIds = List(3) { UUID.randomUUID().toString() }
        val openTaskId = taskIds[0]
        val completedTaskId = taskIds[1]
        val deletedTaskId = taskIds[2]
        val wrongChannelId = UUID.randomUUID().toString()
        val wrongNotificationId = UUID.randomUUID().toString()
        val baselineEligibleTaskIds = manager.activeNotifications.asSequence()
            .filter {
                it.packageName == context.packageName &&
                    it.notification.channelId == TASK_DEADLINE_NOTIFICATION_CHANNEL && it.id == 0
            }
            .mapNotNull { it.tag }
            .toSet()

        try {
            if (createdTaskChannel) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        TASK_DEADLINE_NOTIFICATION_CHANNEL,
                        "Synthetic task cleanup reminders",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                )
            }
            manager.createNotificationChannel(
                NotificationChannel(controlChannelId, "Synthetic non-task control", NotificationManager.IMPORTANCE_DEFAULT),
            )
            assertTrue("synthetic notification delivery must be enabled", manager.areNotificationsEnabled())
            assertNotEquals(
                "task reminder channel must be deliverable",
                NotificationManager.IMPORTANCE_NONE,
                manager.getNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)?.importance,
            )
            val taskNotification = Notification.Builder(context, TASK_DEADLINE_NOTIFICATION_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Synthetic task reminder")
                .setContentText("Synthetic reminder cleanup fixture")
                .build()
            val controlNotification = Notification.Builder(context, controlChannelId)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Synthetic control notification")
                .build()
            manager.notify(openTaskId, 0, taskNotification)
            manager.notify(completedTaskId, 0, taskNotification)
            manager.notify(deletedTaskId, 0, taskNotification)
            manager.notify(wrongChannelId, 0, controlNotification)
            manager.notify(wrongNotificationId, 1, taskNotification)

            val allFixtureIds = setOf(openTaskId, completedTaskId, deletedTaskId, wrongChannelId, wrongNotificationId)
            val postedDeadline = SystemClock.uptimeMillis() + 2_000
            fun activeFixtureIds(): Set<String> = manager.activeNotifications.asSequence()
                .mapNotNull { it.tag }
                .filter { it in allFixtureIds }
                .toSet()
            while (activeFixtureIds() != allFixtureIds && SystemClock.uptimeMillis() < postedDeadline) {
                SystemClock.sleep(50)
            }
            assertEquals("all synthetic notifications must be visible before cleanup", allFixtureIds, activeFixtureIds())

            AndroidTaskDeadlineReminderBackend(context).dismissOrphanedNotifications(
                baselineEligibleTaskIds + openTaskId,
            )

            val cleanupDeadline = SystemClock.uptimeMillis() + 2_000
            while (
                (completedTaskId in activeFixtureIds() || deletedTaskId in activeFixtureIds()) &&
                SystemClock.uptimeMillis() < cleanupDeadline
            ) {
                SystemClock.sleep(50)
            }
            val remaining = activeFixtureIds()
            assertEquals(setOf(openTaskId, wrongChannelId, wrongNotificationId), remaining)
        } finally {
            manager.cancel(openTaskId, 0)
            manager.cancel(completedTaskId, 0)
            manager.cancel(deletedTaskId, 0)
            manager.cancel(wrongChannelId, 0)
            manager.cancel(wrongNotificationId, 1)
            manager.deleteNotificationChannel(controlChannelId)
            if (createdTaskChannel) manager.deleteNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)
        }
    }

    @Test fun corruptReminderIndexIsRebuiltFromProvidedTasks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences(
            "task_deadline_reminder_index", android.content.Context.MODE_PRIVATE,
        )
        val previousCiphertext = preferences.getString("plans", null)
        val index = AndroidTaskDeadlineReminderIndex(context, KeystoreTaskCipher())
        val now = Instant.parse("2026-10-20T00:00:00Z")
        val task = Task(
            "00000000-0000-0000-0000-000000000096", "Synthetic reminder", "",
            TaskStatus.TODO, TaskPriority.NORMAL, now, now,
            LocalDate.parse("2026-10-25"), LocalTime.of(18, 0), "Asia/Tokyo",
        )
        val expected = TaskDeadlineReminderPlanner.plan(task, now)!!
        val scheduled = mutableListOf<TaskDeadlineReminderPlan>()
        val backend = object : TaskDeadlineReminderBackend {
            override fun schedule(plan: TaskDeadlineReminderPlan) { scheduled += plan }
            override fun cancel(taskId: String) = Unit
            override fun dismissNotification(taskId: String) = Unit
        }

        try {
            assertTrue(preferences.edit().putString("plans", "invalid-ciphertext").commit())
            TaskDeadlineReminderCoordinator(index, backend).reconcile(listOf(task), now)

            assertEquals(listOf(expected), scheduled)
            assertEquals(setOf(expected), index.read())
            assertFalse(requireNotNull(preferences.getString("plans", null)).contains(task.id))
        } finally {
            val editor = preferences.edit()
            if (previousCiphertext == null) editor.remove("plans") else editor.putString("plans", previousCiphertext)
            assertTrue(editor.commit())
        }
    }
}

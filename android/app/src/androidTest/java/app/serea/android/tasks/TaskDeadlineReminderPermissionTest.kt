package app.serea.android.tasks

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskDeadlineReminderPermissionTest {
    @Test fun revokedNotificationPermissionNeverReportsAnAlertAsDelivered() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val packageName = context.packageName
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val channelWasPresent = Build.VERSION.SDK_INT >= 26 &&
            notificationManager.getNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL) != null
        val permissionWasGranted = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val repository = EncryptedTaskRepository(TasksDatabase.open(context).taskDao(), KeystoreTaskCipher())
        var task: Task? = null
        var reminders: AndroidTaskDeadlineReminderService? = null
        try {
            if (Build.VERSION.SDK_INT >= 33 && !permissionWasGranted) {
                instrumentation.uiAutomation.grantRuntimePermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= 26 && !channelWasPresent) {
                notificationManager.createNotificationChannel(
                    NotificationChannel(
                        TASK_DEADLINE_NOTIFICATION_CHANNEL,
                        "Synthetic deadline test",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                )
            }
            assertTrue("CI emulator notifications must be enabled for this OS-delivery assertion.",
                notificationManager.areNotificationsEnabled())
            assertTrue("The task deadline notification channel is disabled.",
                Build.VERSION.SDK_INT < 26 || notificationManager.getNotificationChannel(
                    TASK_DEADLINE_NOTIFICATION_CHANNEL,
                )?.importance != NotificationManager.IMPORTANCE_NONE)

            val deadline = Instant.now().plusSeconds(30).truncatedTo(ChronoUnit.SECONDS)
            val utcDeadline = LocalDateTime.ofInstant(deadline, ZoneOffset.UTC)
            val createdTask = runBlocking {
                repository.create(
                    TaskDraft(
                        title = "Synthetic OS-delivered deadline",
                        dueDate = utcDeadline.toLocalDate(),
                        dueTime = utcDeadline.toLocalTime(),
                        timeZoneId = "Etc/UTC",
                    ),
                )
            }
            task = createdTask
            val reminderService = AndroidTaskDeadlineReminderService(context)
            reminders = reminderService
            // Exercise the real inexact AlarmManager projection and BroadcastReceiver in this
            // CI emulator. This bounded observation is not an exact-alarm delivery guarantee.
            reminderService.reconcile(runBlocking { repository.list() }, Instant.now())
            val waitUntil = SystemClock.elapsedRealtime() + 180_000L
            var delivered = false
            while (!delivered && SystemClock.elapsedRealtime() < waitUntil) {
                delivered = notificationManager.activeNotifications.any { it.tag == createdTask.id }
                if (!delivered) SystemClock.sleep(250L)
            }
            assertTrue("The inexact alarm was not observed through the OS receiver within the CI observation window.",
                delivered)

            if (Build.VERSION.SDK_INT >= 33) {
                instrumentation.uiAutomation.revokeRuntimePermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
                assertFalse(AndroidTaskDeadlineNotificationSink(context).notify(createdTask))
            }
        } finally {
            task?.let { notificationManager.cancel(it.id, 0) }
            try {
                task?.let { runBlocking { repository.delete(it.id, it.revision) } }
            } finally {
                try {
                    reminders?.reconcile(runBlocking { repository.list() }, Instant.now())
                } finally {
                    try {
                        if (Build.VERSION.SDK_INT >= 26 && !channelWasPresent) {
                            notificationManager.deleteNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)
                        }
                    } finally {
                        if (Build.VERSION.SDK_INT >= 33) {
                            val permissionIsGranted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                            if (permissionWasGranted && !permissionIsGranted) {
                                instrumentation.uiAutomation.grantRuntimePermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
                            } else if (!permissionWasGranted && permissionIsGranted) {
                                instrumentation.uiAutomation.revokeRuntimePermission(packageName, Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                    }
                }
            }
        }
    }
}

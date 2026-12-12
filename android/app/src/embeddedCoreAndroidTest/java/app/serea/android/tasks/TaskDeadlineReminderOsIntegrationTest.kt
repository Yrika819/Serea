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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskDeadlineReminderOsIntegrationTest {
    @Test fun inexactAlarmReachesTheOsReceiverAndPostsSyntheticNotification() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("This probe must run only in the disposable CI application namespace.",
            "app.serea.android.isolated", context.packageName)

        val notificationManager = context.getSystemService(NotificationManager::class.java)
        assertNull("The isolated package must not inherit task notification-channel state.",
            notificationManager.getNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL))
        val permissionWasGranted = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val repository = EncryptedTaskRepository(TasksDatabase.open(context).taskDao(), KeystoreTaskCipher())
        assertTrue("The disposable package must start with an empty synthetic task store.",
            runBlocking { repository.list() }.isEmpty())

        var task: Task? = null
        var reminders: AndroidTaskDeadlineReminderService? = null
        try {
            if (Build.VERSION.SDK_INT >= 33 && !permissionWasGranted) {
                instrumentation.uiAutomation.grantRuntimePermission(
                    context.packageName, Manifest.permission.POST_NOTIFICATIONS,
                )
            }
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    TASK_DEADLINE_NOTIFICATION_CHANNEL,
                    "Synthetic deadline integration test",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )

            val deadline = Instant.now().plusSeconds(30).truncatedTo(ChronoUnit.SECONDS)
            val localDeadline = LocalDateTime.ofInstant(deadline, ZoneOffset.UTC)
            val createdTask = runBlocking {
                repository.create(
                    TaskDraft(
                        title = "Synthetic OS-delivered deadline",
                        dueDate = localDeadline.toLocalDate(),
                        dueTime = localDeadline.toLocalTime(),
                        timeZoneId = "Etc/UTC",
                    ),
                )
            }
            task = createdTask
            val reminderService = AndroidTaskDeadlineReminderService(context)
            reminders = reminderService
            reminderService.reconcile(runBlocking { repository.list() }, Instant.now())

            // setAndAllowWhileIdle remains inexact. The wide observation window only checks
            // eventual delivery on this active CI emulator; it is not an exact-time promise.
            val waitUntil = SystemClock.elapsedRealtime() + 180_000L
            var delivered = false
            while (!delivered && SystemClock.elapsedRealtime() < waitUntil) {
                delivered = notificationManager.activeNotifications.any { it.tag == createdTask.id }
                if (!delivered) SystemClock.sleep(250L)
            }
            assertTrue("The inexact alarm did not reach the receiver during the CI observation window.",
                delivered)

            if (Build.VERSION.SDK_INT >= 33) {
                instrumentation.uiAutomation.revokeRuntimePermission(
                    context.packageName, Manifest.permission.POST_NOTIFICATIONS,
                )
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
                        notificationManager.deleteNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)
                    } finally {
                        if (Build.VERSION.SDK_INT >= 33) {
                            val permissionIsGranted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                            if (permissionWasGranted && !permissionIsGranted) {
                                instrumentation.uiAutomation.grantRuntimePermission(
                                    context.packageName, Manifest.permission.POST_NOTIFICATIONS,
                                )
                            } else if (!permissionWasGranted && permissionIsGranted) {
                                instrumentation.uiAutomation.revokeRuntimePermission(
                                    context.packageName, Manifest.permission.POST_NOTIFICATIONS,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

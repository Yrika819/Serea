package app.serea.android.tasks

import android.Manifest
import android.app.Instrumentation
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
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
        assertEquals(
            "This probe must run only in the disposable CI application namespace.",
            "app.serea.android.isolated",
            context.packageName,
        )

        val notificationManager = context.getSystemService(NotificationManager::class.java)
        assertNull(
            "The isolated package must not inherit task notification-channel state.",
            notificationManager.getNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL),
        )
        val permissionWasGranted = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val repository = EncryptedTaskRepository(TasksDatabase.open(context).taskDao(), KeystoreTaskCipher())
        assertTrue(
            "The disposable package must start with an empty synthetic task store.",
            runBlocking { repository.list() }.isEmpty(),
        )

        val tasks = mutableListOf<Task>()
        var reminders: AndroidTaskDeadlineReminderService? = null
        var notificationAppOpTouched = false
        try {
            if (Build.VERSION.SDK_INT >= 33 && !permissionWasGranted) {
                instrumentation.uiAutomation.grantRuntimePermission(
                    context.packageName,
                    Manifest.permission.POST_NOTIFICATIONS,
                )
            }
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    TASK_DEADLINE_NOTIFICATION_CHANNEL,
                    "Synthetic deadline integration test",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
            assertTrue(
                "The disposable CI app must be able to display its synthetic notification.",
                notificationManager.areNotificationsEnabled(),
            )
            assertTrue(
                "The isolated task-deadline channel must remain enabled.",
                notificationManager.getNotificationChannel(
                    TASK_DEADLINE_NOTIFICATION_CHANNEL,
                )?.importance != NotificationManager.IMPORTANCE_NONE,
            )

            val reminderService = AndroidTaskDeadlineReminderService(context)
            reminders = reminderService
            val deliveredTask = createTimedTask(repository, "Synthetic OS-delivered deadline")
            tasks += deliveredTask
            reminderService.reconcile(runBlocking { repository.list() }, Instant.now())

            // setAndAllowWhileIdle remains inexact. The wide observation window only checks
            // eventual delivery on this active CI emulator; it is not an exact-time promise.
            val delivered = waitUntil(180_000L) {
                notificationManager.activeNotifications.any { it.tag == deliveredTask.id }
            }
            assertTrue("The inexact alarm did not reach the receiver during the CI observation window.", delivered)
            notificationManager.cancel(deliveredTask.id, 0)
            runBlocking { repository.delete(deliveredTask.id, deliveredTask.revision) }
            tasks.remove(deliveredTask)
            reminderService.reconcile(runBlocking { repository.list() }, Instant.now())

            if (Build.VERSION.SDK_INT >= 33) {
                val deniedTask = createTimedTask(repository, "Synthetic denied OS deadline")
                tasks += deniedTask
                reminderService.reconcile(runBlocking { repository.list() }, Instant.now())
                assertTrue(
                    "The denied-case one-shot alarm must be registered before changing notification access.",
                    taskDeadlineAlarmPending(instrumentation),
                )

                // AppOps injection avoids revoking the test UID's runtime permission in-process.
                // It exercises Android's notification-denied state while retaining the live
                // AlarmManager and app lifecycle; it is not claimed as an actual PM permission revoke.
                notificationAppOpTouched = true
                assertTrue(
                    setPostNotificationAppOp(instrumentation, context.packageName, "ignore")
                        .contains("ignore", ignoreCase = true),
                )
                assertFalse(notificationManager.areNotificationsEnabled())

                val device = UiDevice.getInstance(instrumentation)
                val backgroundActivity = ActivityScenario.launch(TasksActivity::class.java)
                try {
                    assertTrue(
                        "TasksActivity must leave the foreground for the OS alarm attempt.",
                        device.pressHome(),
                    )

                    val consumed = waitUntil(180_000L) {
                        !taskDeadlineAlarmPending(instrumentation)
                    }
                    assertTrue(
                        "The inexact alarm remained pending throughout the denied-delivery observation window.",
                        consumed,
                    )
                    // AlarmManager removes a one-shot alarm when it dispatches the receiver.
                    // Give the goAsync delivery path time to finish before inspecting notifications.
                    SystemClock.sleep(2_000L)
                    assertFalse(
                        "Android must not post a task notification while POST_NOTIFICATION is ignored.",
                        notificationManager.activeNotifications.any { it.tag == deniedTask.id },
                    )
                } finally {
                    backgroundActivity.close()
                }

                val foregroundActivity = ActivityScenario.launch(TasksActivity::class.java)
                try {
                    val warning = "期限時刻の通知が無効です。許可すると、この端末でローカル通知を受け取れます。省電力中は遅れる場合があります。"
                    assertTrue(
                        "Foreground recovery must show the actionable warning for the still-pending task.",
                        device.wait(Until.hasObject(By.text(warning)), 10_000L),
                    )
                    assertFalse(notificationManager.areNotificationsEnabled())
                } finally {
                    foregroundActivity.close()
                }

                setPostNotificationAppOp(instrumentation, context.packageName, "default")
                notificationAppOpTouched = false
                assertTrue(notificationManager.areNotificationsEnabled())
            }
        } finally {
            try {
                if (notificationAppOpTouched) {
                    setPostNotificationAppOp(instrumentation, context.packageName, "default")
                }
            } finally {
                tasks.forEach { notificationManager.cancel(it.id, 0) }
                try {
                    tasks.forEach { task -> runBlocking { repository.delete(task.id, task.revision) } }
                } finally {
                    try {
                        reminders?.reconcile(runBlocking { repository.list() }, Instant.now())
                    } finally {
                        notificationManager.deleteNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)
                    }
                }
            }
        }
    }

    private fun createTimedTask(repository: EncryptedTaskRepository, title: String): Task {
        val deadline = Instant.now().plusSeconds(30).truncatedTo(ChronoUnit.SECONDS)
        val localDeadline = LocalDateTime.ofInstant(deadline, ZoneOffset.UTC)
        return runBlocking {
            repository.create(
                TaskDraft(
                    title = title,
                    dueDate = localDeadline.toLocalDate(),
                    dueTime = localDeadline.toLocalTime(),
                    timeZoneId = "Etc/UTC",
                ),
            )
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            SystemClock.sleep(2_000L)
        }
        return condition()
    }

    private fun taskDeadlineAlarmPending(instrumentation: Instrumentation): Boolean =
        executeShellCommand(instrumentation, "dumpsys alarm")
            .contains("app.serea.android.tasks.ACTION_TASK_DEADLINE")

    private fun setPostNotificationAppOp(
        instrumentation: Instrumentation,
        packageName: String,
        mode: String,
    ): String {
        executeShellCommand(instrumentation, "cmd appops set $packageName POST_NOTIFICATION $mode")
        return executeShellCommand(instrumentation, "cmd appops get $packageName POST_NOTIFICATION")
    }

    private fun executeShellCommand(instrumentation: Instrumentation, command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
        }
}

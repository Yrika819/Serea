package app.serea.android.tasks

import android.Manifest
import android.app.Instrumentation
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test fun inexactAlarmOnUserDisabledChannelDoesNotPostAndWarningReturnsOnResume() {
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
            assertTrue(notificationManager.areNotificationsEnabled())
            assertTrue(
                notificationManager.getNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)
                    ?.importance != NotificationManager.IMPORTANCE_NONE,
            )

            val reminderService = AndroidTaskDeadlineReminderService(context)
            reminders = reminderService
            // Keep this as a separate exact CI campaign: Android throttles setAndAllowWhileIdle
            // per application, so this disabled-channel alarm must not immediately follow the
            // successful-delivery alarm from the other test case.
            val task = createTimedTask(repository, "Synthetic channel-disabled deadline")
            tasks += task
            reminderService.reconcile(runBlocking { repository.list() }, Instant.now())
            assertFalse(
                "A fired alarm in Recent Wakeup History must not be mistaken for a pending alarm.",
                pendingAlarmSectionContainsAction(
                    "Pending alarms:\n  none\nRecent Wakeup History:\n  app.serea.android.tasks.ACTION_TASK_DEADLINE",
                    "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                ),
            )
            assertTrue(
                "An alarm listed in the Pending alarms section must be detected.",
                pendingAlarmSectionContainsAction(
                    "Pending alarms:\n    Alarm{app.serea.android.tasks.ACTION_TASK_DEADLINE}\nRecent Wakeup History:\n  none",
                    "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                ),
            )
            assertFalse(
                "A fired alarm in history must not be mistaken for one of Android 15's counted pending alarms.",
                pendingAlarmSectionContainsAction(
                    "51 pending alarms: \nRecent Wakeup History:\n  app.serea.android.tasks.ACTION_TASK_DEADLINE",
                    "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                ),
            )
            assertTrue(
                "An alarm in Android 15's count-prefixed pending list must be detected.",
                pendingAlarmSectionContainsAction(
                    "51 pending alarms: \n    Alarm{app.serea.android.tasks.ACTION_TASK_DEADLINE}\nRecent Wakeup History:\n  none",
                    "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                ),
            )
            assertTrue(
                "The pending alarm batches header variant remains supported.",
                pendingAlarmSectionContainsAction(
                    "Pending alarm batches: 1\n    Alarm{app.serea.android.tasks.ACTION_TASK_DEADLINE}\nRecent Wakeup History:\n  none",
                    "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                ),
            )
            assertFalse(
                "A delivered alarm in later blocked/summary/stat sections must not remain pending.",
                pendingAlarmSectionContainsAction(
                    "47 pending alarms:\n    Alarm{unrelated}\n" +
                        "Pending user blocked background alarms:\n    Alarm{app.serea.android.tasks.ACTION_TASK_DEADLINE}\n" +
                        "Pending alarms per uid: [1000:15]\n" +
                        "Alarm Stats:\n    *walarm*:app.serea.android.tasks.ACTION_TASK_DEADLINE",
                    "app.serea.android.tasks.ACTION_TASK_DEADLINE",
                ),
            )
            assertTrue(
                "The one-shot alarm must be pending before changing the channel settings.",
                taskDeadlineAlarmPending(instrumentation),
            )
            val blockedDeliveryCountBefore = taskDeadlinePermissionBlockedDeliveryCount(instrumentation)

            // Drive the user-controlled channel state through system Settings. Runtime
            // POST_NOTIFICATIONS revocation kills this instrumentation UID and requires a
            // separate host-coordinated process-death test; it is not simulated here.
            val device = UiDevice.getInstance(instrumentation)
            disableTaskDeadlineChannel(context, notificationManager, device)
            assertEquals(
                NotificationManager.IMPORTANCE_NONE,
                notificationManager.getNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)?.importance,
            )
            assertTrue(
                "Disabling one channel must not revoke the app-level notification permission.",
                notificationManager.areNotificationsEnabled(),
            )

            val dispatched = waitUntil(180_000L) {
                taskDeadlinePermissionBlockedDeliveryCount(instrumentation) > blockedDeliveryCountBefore
            }
            assertTrue(
                "AlarmManager did not dispatch the inexact alarm to the receiver during the CI observation window.",
                dispatched,
            )
            SystemClock.sleep(2_000L)
            assertFalse(
                "Android must not post a task notification on a disabled channel.",
                notificationManager.activeNotifications.any { it.tag == task.id },
            )

            val foregroundActivity = ActivityScenario.launch(TasksActivity::class.java)
            try {
                val warning = "期限時刻の通知が無効です。許可すると、この端末でローカル通知を受け取れます。省電力中は遅れる場合があります。"
                assertTrue(
                    "Foreground recovery must show the actionable warning for the still-pending task.",
                    device.wait(Until.hasObject(By.text(warning)), 10_000L),
                )
                assertEquals(
                    NotificationManager.IMPORTANCE_NONE,
                    notificationManager.getNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)?.importance,
                )
            } finally {
                foregroundActivity.close()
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

    @Test fun scheduleAlarmBeforeHostPermissionRevocation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals(
            "This probe must run only in the disposable CI application namespace.",
            "app.serea.android.isolated",
            context.packageName,
        )
        assertTrue("Runtime notification permission is available only on API 33+.", Build.VERSION.SDK_INT >= 33)
        assertEquals(
            PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS),
        )

        val notificationManager = context.getSystemService(NotificationManager::class.java)
        assertNull(notificationManager.getNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL))
        notificationManager.createNotificationChannel(
            NotificationChannel(
                TASK_DEADLINE_NOTIFICATION_CHANNEL,
                "Synthetic permission-revocation integration test",
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        assertTrue(notificationManager.areNotificationsEnabled())

        val repository = EncryptedTaskRepository(TasksDatabase.open(context).taskDao(), KeystoreTaskCipher())
        assertTrue(runBlocking { repository.list() }.isEmpty())
        val task = createTimedTask(repository, "Synthetic permission-revocation deadline", secondsFromNow = 90)
        AndroidTaskDeadlineReminderService(context).reconcile(runBlocking { repository.list() }, Instant.now())
        assertTrue(
            "The synthetic inexact alarm must be pending before the host revokes permission.",
            taskDeadlineAlarmPending(instrumentation),
        )
        val deadlineEpochMs = LocalDateTime.of(
            requireNotNull(task.dueDate),
            requireNotNull(task.dueTime),
        )
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()
        Log.i(HOST_PERMISSION_REVOKE_LOG_TAG, "TASK_PREPARED_ID=${task.id};DEADLINE_EPOCH_MS=$deadlineEpochMs")

        // The host starts the exported launcher after instrumentation exits: Android force-stops
        // the target package when the instrumentation runner finishes, so an in-test Activity
        // would not leave a live process for the later permission-revocation assertion.
    }

    private fun createTimedTask(
        repository: EncryptedTaskRepository,
        title: String,
        secondsFromNow: Long = 30,
    ): Task {
        val deadline = Instant.now().plusSeconds(secondsFromNow).truncatedTo(ChronoUnit.SECONDS)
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

    private fun taskDeadlineAlarmPending(instrumentation: Instrumentation): Boolean {
        val dump = executeShellCommand(instrumentation, "dumpsys alarm")
        return pendingAlarmSectionContainsAction(dump, "app.serea.android.tasks.ACTION_TASK_DEADLINE")
    }

    private fun taskDeadlinePermissionBlockedDeliveryCount(instrumentation: Instrumentation): Int {
        val log = executeShellCommand(instrumentation, "logcat -d -s SereaTaskReminder:I")
        val marker = "Local task deadline alarm received; notification delivery is currently unavailable."
        return log.lineSequence().count { marker in it }
    }

    private fun pendingAlarmSectionContainsAction(dump: String, action: String): Boolean {
        val lines = dump.lineSequence().toList()
        val pendingStart = lines.indexOfFirst { line ->
            val heading = line.trim().lowercase(Locale.ROOT)
            heading.startsWith("pending alarms:") ||
                heading.startsWith("pending alarm batches:") ||
                Regex("[\\d,]+\\s+pending alarms:\\s*").matches(heading)
        }
        check(pendingStart >= 0) {
            val candidates = lines.filter {
                "pending" in it.lowercase(Locale.ROOT) && "alarm" in it.lowercase(Locale.ROOT)
            }.take(10)
            "dumpsys alarm output is missing the pending-alarm section; candidates=$candidates"
        }
        val pendingSectionEnd = (pendingStart + 1 until lines.size).firstOrNull { index ->
            val heading = lines[index].trim().lowercase(Locale.ROOT)
            heading.startsWith("pending user blocked background alarms:") ||
                heading.startsWith("pending alarms per uid:") ||
                heading.startsWith("alarm stats:") ||
                (heading.startsWith("recent ") && ("history" in heading || "alarms" in heading))
        } ?: lines.size
        return lines.subList(pendingStart + 1, pendingSectionEnd).any { action in it }
    }

    private fun disableTaskDeadlineChannel(
        context: Context,
        notificationManager: NotificationManager,
        device: UiDevice,
    ) {
        val channelName = "Synthetic deadline integration test"
        context.startActivity(
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, TASK_DEADLINE_NOTIFICATION_CHANNEL)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val channelNameVisible = device.wait(Until.hasObject(By.text(channelName)), 10_000L)
        if (!channelNameVisible) {
            val hierarchyFile = File(context.cacheDir, "synthetic-channel-settings.xml")
            val hierarchy = try {
                device.dumpWindowHierarchy(hierarchyFile)
                hierarchyFile.readText()
            } catch (failure: Exception) {
                "<dump failed: ${failure::class.java.simpleName}: ${failure.message}>"
            } finally {
                hierarchyFile.delete()
            }
            hierarchy.chunked(3_000).forEachIndexed { index, chunk ->
                Log.e("SereaTaskReminder", "Synthetic channel settings hierarchy[$index]: $chunk")
            }
        }
        assertTrue(
            "The system channel settings page must identify the synthetic channel.",
            channelNameVisible,
        )
        val toggle = device.findObject(By.res("com.android.settings:id/switch_widget"))
            ?: device.findObject(By.res("android:id/switch_widget"))
            ?: device.findObject(By.clazz("android.widget.Switch"))
        assertNotNull("The channel settings UI must expose its notification switch.", toggle)
        assertTrue("The synthetic deadline channel must initially be enabled.", toggle!!.isChecked)
        toggle.click()
        assertTrue(
            "Android must persist the user-disabled channel before the alarm deadline.",
            waitUntil(10_000L) {
                notificationManager.getNotificationChannel(TASK_DEADLINE_NOTIFICATION_CHANNEL)
                    ?.importance == NotificationManager.IMPORTANCE_NONE
            },
        )
    }

    private fun executeShellCommand(instrumentation: Instrumentation, command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
        }

    private companion object {
        const val HOST_PERMISSION_REVOKE_LOG_TAG = "SereaTaskPermRevoke"
    }
}

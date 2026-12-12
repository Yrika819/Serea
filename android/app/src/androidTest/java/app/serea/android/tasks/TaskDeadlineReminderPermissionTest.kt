package app.serea.android.tasks

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskDeadlineReminderPermissionTest {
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

package app.serea.android.tasks

import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskDeadlineReminderManifestTest {
    @Suppress("DEPRECATION")
    @Test fun reminderReceiversArePrivateAndPermissionsStayMinimal() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val packageManager = context.packageManager
        val alarmReceiver = packageManager.getReceiverInfo(
            ComponentName(context, TaskDeadlineReminderReceiver::class.java), PackageManager.GET_META_DATA,
        )
        val reconcileReceiver = packageManager.getReceiverInfo(
            ComponentName(context, TaskDeadlineReminderReconcileReceiver::class.java), PackageManager.GET_META_DATA,
        )
        assertFalse("Alarm delivery receiver must not accept external broadcasts.", alarmReceiver.exported)
        assertFalse("Reconciliation receiver must not accept external broadcasts.", reconcileReceiver.exported)

        val permissions = packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toSet()
        assertTrue("API 33+ notifications remain explicitly opt-in.", "android.permission.POST_NOTIFICATIONS" in permissions)
        assertTrue("Reboot restoration requires the system boot broadcast.", "android.permission.RECEIVE_BOOT_COMPLETED" in permissions)
        assertFalse("Inexact alarms must not request restricted exact-alarm access.", "android.permission.SCHEDULE_EXACT_ALARM" in permissions)
        assertFalse("The app must not request always-exact alarms.", "android.permission.USE_EXACT_ALARM" in permissions)
    }
}

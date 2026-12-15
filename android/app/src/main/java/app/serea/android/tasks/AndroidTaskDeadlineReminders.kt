package app.serea.android.tasks

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import app.serea.android.BuildConfig
import androidx.core.content.ContextCompat
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal const val TASK_DEADLINE_NOTIFICATION_CHANNEL = "task_deadlines"

/** App-facing reminder projection. AlarmManager stores only opaque task ID/revision/deadline. */
internal class AndroidTaskDeadlineReminderService(context: Context) : TaskDeadlineReminderReconciler {
    private val coordinator = TaskDeadlineReminderCoordinator(
        AndroidTaskDeadlineReminderIndex(context.applicationContext, KeystoreTaskCipher()),
        AndroidTaskDeadlineReminderBackend(context.applicationContext),
    )

    override fun reconcile(tasks: List<Task>, now: Instant) = coordinator.reconcile(tasks, now)

    override fun reconcile(tasks: List<Task>, now: Instant, forceReschedule: Boolean) =
        coordinator.reconcile(tasks, now, forceReschedule)
}

internal class AndroidTaskDeadlineReminderIndex(context: Context, private val cipher: TaskCipher) : TaskDeadlineReminderIndex {
    private val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(): Set<TaskDeadlineReminderPlan> {
        val encrypted = try {
            preferences.getString(KEY_PLANS, null)
        } catch (error: ClassCastException) {
            throw invalidIndex(error)
        } ?: return emptySet()
        val plaintext = try {
            cipher.decrypt(CIPHER_RECORD_ID, encrypted)
        } catch (error: Exception) {
            throw invalidIndex(error)
        }
        val serialized = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(plaintext)).toString()
        } catch (error: java.nio.charset.CharacterCodingException) {
            throw invalidIndex(error)
        }
        if (serialized.isEmpty()) throw invalidIndex()
        val records = try {
            serialized.lineSequence().map(::decode).toList()
        } catch (error: TaskStorageUnavailableException) {
            throw invalidIndex(error)
        }
        if (records.map(TaskDeadlineReminderPlan::taskId).toSet().size != records.size) {
            throw invalidIndex()
        }
        return records.toSet()
    }

    override fun replace(plans: Set<TaskDeadlineReminderPlan>) {
        val editor = preferences.edit()
        if (plans.isEmpty()) {
            check(editor.remove(KEY_PLANS).commit()) { "Task reminder index could not be persisted." }
            return
        }
        val plaintext = plans.joinToString("\n") { "${it.taskId}|${it.taskRevision}|${it.triggerAtEpochMillis}" }
            .toByteArray(Charsets.UTF_8)
        val encrypted = cipher.encrypt(CIPHER_RECORD_ID, plaintext)
        check(editor.putString(KEY_PLANS, encrypted).commit()) { "Task reminder index could not be persisted." }
    }

    private fun decode(value: String): TaskDeadlineReminderPlan {
        val parts = value.split('|')
        if (parts.size != 3) throw TaskStorageUnavailableException("Saved task reminders contain an invalid record.")
        try { TaskValidation.validateId(parts[0]) } catch (_: InvalidTaskException) {
            throw TaskStorageUnavailableException("Saved task reminders contain an invalid record.")
        }
        val revision = parts[1].toLongOrNull()?.takeIf { it > 0 }
            ?: throw TaskStorageUnavailableException("Saved task reminders contain an invalid revision.")
        val triggerAt = parts[2].toLongOrNull()?.takeIf { it > 0 }
            ?: throw TaskStorageUnavailableException("Saved task reminders contain an invalid deadline.")
        return TaskDeadlineReminderPlan(parts[0], revision, triggerAt)
    }

    private fun invalidIndex(cause: Exception? = null) =
        TaskStorageUnavailableException("Saved task reminder index is invalid; rebuild it from current tasks.", cause)
            .also { Log.w("SereaTaskReminder", "Saved task reminder index is invalid; rebuilding from current tasks.") }

    private companion object {
        const val PREFS_NAME = "task_deadline_reminder_index"
        const val KEY_PLANS = "plans"
        const val CIPHER_RECORD_ID = "task-deadline-reminder-index-v1"
    }
}

internal fun orphanedTaskReminderNotificationTag(
    packageName: String,
    expectedPackageName: String,
    channelId: String?,
    expectedChannelId: String,
    notificationId: Int,
    expectedNotificationId: Int,
    tag: String?,
    eligibleTaskIds: Set<String>,
): String? {
    if (packageName != expectedPackageName || channelId != expectedChannelId ||
        notificationId != expectedNotificationId
    ) return null
    val taskId = tag ?: return null
    if (taskId in eligibleTaskIds) return null
    return try {
        TaskValidation.validateId(taskId)
        taskId
    } catch (_: InvalidTaskException) {
        null
    }
}

internal class AndroidTaskDeadlineReminderBackend(
    context: Context,
    private val taskReminderChannelId: String = TASK_DEADLINE_NOTIFICATION_CHANNEL,
) : TaskDeadlineReminderBackend {
    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(AlarmManager::class.java)
    private val notifications = appContext.getSystemService(NotificationManager::class.java)

    override fun schedule(plan: TaskDeadlineReminderPlan) {
        val pendingIntent = alarmPendingIntent(plan.taskId, plan.taskRevision, plan.triggerAtEpochMillis, create = true)
            ?: error("Unable to create task deadline alarm.")
        // Inexact idle-capable alarms avoid restricted exact-alarm access and may be delivered late.
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, plan.triggerAtEpochMillis, pendingIntent)
    }

    override fun cancel(taskId: String) {
        alarmPendingIntent(taskId, revision = 0, triggerAt = 0, create = false)?.let { pending ->
            alarmManager.cancel(pending)
            pending.cancel()
        }
    }

    override fun dismissNotification(taskId: String) {
        notifications.cancel(taskId, NOTIFICATION_ID)
    }

    override fun dismissOrphanedNotifications(eligibleTaskIds: Set<String>) {
        val orphanedTags = try {
            notifications.activeNotifications.mapNotNull { notification ->
                orphanedTaskReminderNotificationTag(
                    notification.packageName,
                    appContext.packageName,
                    notification.notification.channelId,
                    taskReminderChannelId,
                    notification.id,
                    NOTIFICATION_ID,
                    notification.tag,
                    eligibleTaskIds,
                )
            }.distinct()
        } catch (_: Exception) {
            Log.w(TAG, "Active task reminder state could not be reconciled after index recovery.")
            return
        }
        orphanedTags.forEach { taskId ->
            try {
                notifications.cancel(taskId, NOTIFICATION_ID)
            } catch (_: Exception) {
                Log.w(TAG, "An orphaned task reminder notification could not be cancelled after index recovery.")
            }
        }
    }

    private fun alarmPendingIntent(taskId: String, revision: Long, triggerAt: Long, create: Boolean): PendingIntent? {
        val intent = Intent(appContext, TaskDeadlineReminderReceiver::class.java)
            .setAction(ACTION_TASK_DEADLINE)
            .setData(Uri.Builder().scheme("serea").authority("task-deadline").appendPath(taskId).build())
            .putExtra(EXTRA_TASK_ID, taskId)
            .putExtra(EXTRA_TASK_REVISION, revision)
            .putExtra(EXTRA_TRIGGER_AT, triggerAt)
        val flags = if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE
        return PendingIntent.getBroadcast(appContext, 0, intent, flags or PendingIntent.FLAG_IMMUTABLE)
    }

    private companion object {
        const val ACTION_TASK_DEADLINE = "app.serea.android.tasks.ACTION_TASK_DEADLINE"
        const val EXTRA_TASK_ID = "task_id"
        const val EXTRA_TASK_REVISION = "task_revision"
        const val EXTRA_TRIGGER_AT = "trigger_at"
        const val NOTIFICATION_ID = 0
        const val TAG = "SereaTaskReminder"
    }
}

internal class AndroidTaskDeadlineNotificationSink(
    private val context: Context,
    private val channelId: String = TASK_DEADLINE_NOTIFICATION_CHANNEL,
    private val notificationPermissionGranted: (Context) -> Boolean = { permissionContext ->
        ContextCompat.checkSelfPermission(permissionContext, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    },
) : TaskDeadlineNotificationSink {
    override fun notify(task: Task): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 33 && !notificationPermissionGranted(context)) return false
        if (!manager.areNotificationsEnabled()) return false

        if (Build.VERSION.SDK_INT >= 26) {
            if (manager.getNotificationChannel(channelId) == null) {
                manager.createNotificationChannel(NotificationChannel(
                    channelId, "タスクの期限通知", NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
            }
            if (manager.getNotificationChannel(channelId)?.importance == NotificationManager.IMPORTANCE_NONE) {
                return false
            }
        }
        val openTasks = Intent(context, TasksActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .setData(Uri.Builder().scheme("serea").authority("task-notification").appendPath(task.id).build())
        val contentIntent = PendingIntent.getActivity(
            context, 0, openTasks, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val publicVersion = Notification.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("タスクの期限です")
            .setContentText("期限の時刻になりました。")
            .build()
        val notification = Notification.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("タスクの期限です")
            .setContentText(task.title)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        return try {
            // Stable task identity replaces duplicate deliveries in place; ONLY_ALERT_ONCE prevents
            // a repeated receiver invocation from producing a second alert while that card is active.
            manager.notify(task.id, NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private companion object {
        const val NOTIFICATION_ID = 0
    }
}

private object TaskDeadlineReceiverScope {
    val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}

/** One-shot alarm delivery re-reads the encrypted record and never trusts intent text. */
class TaskDeadlineReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_TASK_DEADLINE) return
        val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: return
        val revision = intent.getLongExtra(EXTRA_TASK_REVISION, -1)
        val triggerAt = intent.getLongExtra(EXTRA_TRIGGER_AT, -1)
        if (revision <= 0 || triggerAt < 0 || runCatching { TaskValidation.validateId(taskId) }.isFailure) return

        val pendingResult = goAsync()
        TaskDeadlineReceiverScope.io.launch {
            try {
                val repository = encryptedTaskRepository(context)
                val plan = TaskDeadlineReminderPlan(taskId, revision, triggerAt)
                val deliveryResult = TaskDeadlineReminderDelivery(
                    repository,
                    AndroidTaskDeadlineNotificationSink(context),
                ).deliver(plan, Instant.now())
                if (BuildConfig.DEBUG && deliveryResult == TaskDeadlineDeliveryResult.PERMISSION_BLOCKED) {
                    Log.i(TAG, "Local task deadline alarm received; notification delivery is currently unavailable.")
                }
                when (deliveryResult) {
                    TaskDeadlineDeliveryResult.NOT_YET_DUE -> AndroidTaskDeadlineReminderBackend(context)
                        .schedule(plan) // Wall clock/time changes may make an alarm early; preserve it.
                    TaskDeadlineDeliveryResult.DELIVERED,
                    TaskDeadlineDeliveryResult.STALE,
                    TaskDeadlineDeliveryResult.PERMISSION_BLOCKED -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e(TAG, "Local task deadline alarm could not be processed.", failure)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private companion object {
        const val TAG = "SereaTaskReminder"
        const val ACTION_TASK_DEADLINE = "app.serea.android.tasks.ACTION_TASK_DEADLINE"
        const val EXTRA_TASK_ID = "task_id"
        const val EXTRA_TASK_REVISION = "task_revision"
        const val EXTRA_TRIGGER_AT = "trigger_at"
    }
}

/** Restores pending alarms after reboot, time correction, timezone database changes, or app update. */
class TaskDeadlineReminderReconcileReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action !in RECONCILE_ACTIONS) return
        // A first-install/package-replaced broadcast has no user tasks to restore. Do not create
        // the database as a side effect before the Tasks feature has ever been used.
        if (!TaskDeadlineReminderPlanner.hasExistingDatabaseFile(
                context.getDatabasePath(TasksDatabase.DATABASE_NAME),
            )) return
        val pendingResult = goAsync()
        TaskDeadlineReceiverScope.io.launch {
            try {
                val repository = encryptedTaskRepository(context)
                AndroidTaskDeadlineReminderService(context).reconcile(repository.list(), Instant.now(), forceReschedule = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e(TAG, "Local task deadline alarms could not be restored.", failure)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private companion object {
        const val TAG = "SereaTaskReminder"
        val RECONCILE_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
    }
}

private fun encryptedTaskRepository(context: Context): EncryptedTaskRepository {
    val database = TasksDatabase.open(context.applicationContext)
    return EncryptedTaskRepository(database.taskDao(), KeystoreTaskCipher())
}

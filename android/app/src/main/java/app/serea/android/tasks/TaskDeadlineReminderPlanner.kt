package app.serea.android.tasks

import java.io.File
import java.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Whether the alert for one recorded deadline has been shown. */
enum class TaskDeadlineAlert {
    /** Not shown yet. System reconciliation re-arms it, even after the deadline. */
    PENDING,

    DELIVERED,

    /** A record saved before alerts were recorded: once overdue, it may or may not have been shown. */
    UNRECORDED,
}

/** Stable projection of a timed, open task onto a one-shot Android deadline alert. */
data class TaskDeadlineReminderPlan(
    val taskId: String,
    val taskRevision: Long,
    val triggerAtEpochMillis: Long,
    val alert: TaskDeadlineAlert = TaskDeadlineAlert.PENDING,
) {
    fun isFor(other: TaskDeadlineReminderPlan): Boolean = taskId == other.taskId &&
        taskRevision == other.taskRevision && triggerAtEpochMillis == other.triggerAtEpochMillis
}

/** Index line format. Records without the fourth field predate alert recording. */
internal object TaskDeadlineReminderRecord {
    fun encode(plan: TaskDeadlineReminderPlan): String {
        val fields = "${plan.taskId}|${plan.taskRevision}|${plan.triggerAtEpochMillis}"
        return when (plan.alert) {
            TaskDeadlineAlert.PENDING -> "$fields|pending"
            TaskDeadlineAlert.DELIVERED -> "$fields|delivered"
            TaskDeadlineAlert.UNRECORDED -> fields
        }
    }

    fun decode(value: String): TaskDeadlineReminderPlan {
        val parts = value.split('|')
        if (parts.size != 3 && parts.size != 4) {
            throw TaskStorageUnavailableException("Saved task reminders contain an invalid record.")
        }
        try { TaskValidation.validateId(parts[0]) } catch (_: InvalidTaskException) {
            throw TaskStorageUnavailableException("Saved task reminders contain an invalid record.")
        }
        val revision = parts[1].toLongOrNull()?.takeIf { it > 0 }
            ?: throw TaskStorageUnavailableException("Saved task reminders contain an invalid revision.")
        val triggerAt = parts[2].toLongOrNull()?.takeIf { it > 0 }
            ?: throw TaskStorageUnavailableException("Saved task reminders contain an invalid deadline.")
        val alert = when (parts.getOrNull(3)) {
            null -> TaskDeadlineAlert.UNRECORDED
            "pending" -> TaskDeadlineAlert.PENDING
            "delivered" -> TaskDeadlineAlert.DELIVERED
            else -> throw TaskStorageUnavailableException("Saved task reminders contain an invalid alert state.")
        }
        return TaskDeadlineReminderPlan(parts[0], revision, triggerAt, alert)
    }
}

/**
 * Plans only future timed deadlines. All-day tasks have no time-of-day contract and therefore
 * do not produce an implicit midnight alert. The encrypted Task repository remains authoritative;
 * this plan is disposable platform scheduling metadata, not a second task lifecycle.
 */
object TaskDeadlineReminderPlanner {
    internal fun hasExistingDatabaseFile(databaseFile: File): Boolean = databaseFile.isFile

    /** Includes overdue tasks so a disabled-notification warning remains visible after a missed alert. */
    fun hasTimedDeadline(task: Task): Boolean =
        task.status == TaskStatus.TODO && task.dueDate != null && task.dueTime != null

    fun plan(task: Task, now: Instant): TaskDeadlineReminderPlan? {
        if (task.status != TaskStatus.TODO) return null
        val deadline = task.dueInstantOrNull() ?: return null
        if (!deadline.isAfter(now)) return null
        val triggerAt = deadline.toEpochMillisOrNull() ?: return null
        return TaskDeadlineReminderPlan(task.id, task.revision, triggerAt)
    }
}

fun interface TaskDeadlineReminderReconciler {
    fun reconcile(tasks: List<Task>, now: Instant)
    fun reconcile(tasks: List<Task>, now: Instant, forceReschedule: Boolean) {
        reconcile(tasks, now)
    }

    companion object {
        /** Test-only default; production activities always provide the Android OS projection. */
        internal val NONE = TaskDeadlineReminderReconciler { _, _ -> }
    }
}

/**
 * Held by every caller in the process from the read of the tasks until the alarms are set from
 * them, so that a list read earlier is never applied after a later one. Waiting suspends; it does
 * not block the caller's thread. It is taken before the repository's and the coordinator's own
 * locks, never while holding them.
 */
internal val taskReminderLock = Mutex()

/** Reads the tasks and sets the alarms from them. */
internal suspend fun reconcileTaskReminders(
    repository: TaskRepository,
    reconciler: TaskDeadlineReminderReconciler,
    now: () -> Instant,
    forceReschedule: Boolean,
) = taskReminderLock.withLock {
    val tasks = repository.list()
    reconciler.reconcile(tasks, now(), forceReschedule)
}

/** Persistence for the disposable alarm projection; it must never contain task text or task authority. */
interface TaskDeadlineReminderIndex {
    fun read(): Set<TaskDeadlineReminderPlan>
    fun replace(plans: Set<TaskDeadlineReminderPlan>)
}

/** OS-facing operations kept separate so reconciliation is deterministic and testable without Android. */
interface TaskDeadlineReminderBackend {
    fun schedule(plan: TaskDeadlineReminderPlan)
    fun cancel(taskId: String)
    fun dismissNotification(taskId: String)
    fun dismissOrphanedNotifications(eligibleTaskIds: Set<String>) = Unit
}

/**
 * Reconciles AlarmManager projections against encrypted repository records. Rust TaskEngine and
 * Scheduler retain their independent lifecycle/execution responsibilities; this class only mirrors
 * local timed deadlines into one-shot OS notifications.
 */
class TaskDeadlineReminderCoordinator(
    private val index: TaskDeadlineReminderIndex,
    private val backend: TaskDeadlineReminderBackend,
) : TaskDeadlineReminderReconciler {
    override fun reconcile(tasks: List<Task>, now: Instant) = reconcile(tasks, now, forceReschedule = false)

    override fun reconcile(tasks: List<Task>, now: Instant, forceReschedule: Boolean) = synchronized(LOCK) {
        val currentById = tasks.associateBy(Task::id)
        require(currentById.size == tasks.size) { "Task repository returned duplicate IDs." }
        // The alarm index is disposable scheduling metadata; the encrypted task snapshot is
        // authoritative. If the index cannot be read or is ambiguous, rebuild it from that snapshot.
        // Unknown stale one-shot PendingIntents are harmless: delivery re-reads task status/revision/deadline.
        // Recovery removes visible reminders that are absent or no longer eligible in the authoritative snapshot.
        var indexRecovered = false
        val oldPlans = try {
            index.read().also { plans ->
                if (plans.associateBy(TaskDeadlineReminderPlan::taskId).size != plans.size) {
                    throw TaskStorageUnavailableException("Saved task reminder index is ambiguous.")
                }
            }
        } catch (_: TaskStorageUnavailableException) {
            indexRecovered = true
            emptySet()
        }
        val oldById = oldPlans.associateBy(TaskDeadlineReminderPlan::taskId)
        if (indexRecovered) {
            val eligibleReminderTaskIds = tasks.asSequence()
                .filter(TaskDeadlineReminderPlanner::hasTimedDeadline)
                .map(Task::id)
                .toSet()
            backend.dismissOrphanedNotifications(eligibleReminderTaskIds)
        }
        val desired = tasks.mapNotNull { TaskDeadlineReminderPlanner.plan(it, now) }
            .associateBy(TaskDeadlineReminderPlan::taskId)
        val retained = linkedMapOf<String, TaskDeadlineReminderPlan>()

        for ((taskId, oldPlan) in oldById) {
            val task = currentById[taskId]
            if (task == null || task.status != TaskStatus.TODO) {
                backend.cancel(taskId)
                backend.dismissNotification(taskId)
                continue
            }
            val currentDeadline = task.dueInstantOrNull()?.toEpochMillisOrNull()
            val unchanged = task.revision == oldPlan.taskRevision && currentDeadline == oldPlan.triggerAtEpochMillis
            val nextPlan = desired[taskId]
            if (!unchanged) {
                backend.cancel(taskId)
                backend.dismissNotification(taskId)
                if (nextPlan != null) {
                    backend.schedule(nextPlan)
                    retained[taskId] = nextPlan
                }
            } else {
                // A record from before alert recording is safe to re-arm only while its deadline
                // is still ahead: once overdue it may already have been shown.
                val plan = if (oldPlan.alert == TaskDeadlineAlert.UNRECORDED && nextPlan != null) {
                    nextPlan
                } else {
                    oldPlan
                }
                // A reboot drops alarms. System reconciliation restores every alert not shown yet,
                // including one whose deadline passed meanwhile: a past alarm fires at once.
                if (forceReschedule && plan.alert == TaskDeadlineAlert.PENDING) backend.schedule(plan)
                // Keep the plan when its deadline has elapsed. This prevents a regular refresh
                // from dismissing the one notification already delivered for an overdue task.
                retained[taskId] = plan
            }
        }

        for ((taskId, plan) in desired) {
            if (taskId !in oldById) {
                backend.schedule(plan)
                retained[taskId] = plan
            }
        }
        index.replace(retained.values.toSet())
    }

    /**
     * Runs [notify] unless this deadline's alert was already shown, and records a successful one.
     * Sharing the reconciliation lock keeps a re-armed alarm from showing the same alert twice.
     */
    fun notifyOnce(alarm: TaskDeadlineReminderPlan, notify: () -> Boolean): Boolean = synchronized(LOCK) {
        val records = try {
            index.read()
        } catch (_: TaskStorageUnavailableException) {
            // Losing the record must not lose the alert; reconciliation rebuilds the index.
            return@synchronized notify()
        }
        val record = records.firstOrNull { it.isFor(alarm) }
        if (record?.alert == TaskDeadlineAlert.DELIVERED) return@synchronized true
        val shown = notify()
        if (shown && record != null) {
            index.replace(records - record + record.copy(alert = TaskDeadlineAlert.DELIVERED))
        }
        shown
    }

    private companion object {
        val LOCK = Any()
    }
}

private fun Instant.toEpochMillisOrNull(): Long? = try {
    toEpochMilli()
} catch (_: ArithmeticException) {
    // Android AlarmManager accepts epoch milliseconds only; extreme but valid Java dates cannot
    // be represented by that API and must not break task loading or mutations.
    null
}

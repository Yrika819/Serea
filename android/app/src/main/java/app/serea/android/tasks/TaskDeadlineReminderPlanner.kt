package app.serea.android.tasks

import java.io.File
import java.time.Instant

/** Stable projection of a timed, open task onto a one-shot Android deadline alert. */
data class TaskDeadlineReminderPlan(
    val taskId: String,
    val taskRevision: Long,
    val triggerAtEpochMillis: Long,
)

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
                if (nextPlan != null && (forceReschedule || nextPlan != oldPlan)) backend.schedule(nextPlan)
                // Keep the last plan when its deadline has elapsed. This prevents a regular refresh
                // from dismissing the one notification already delivered for an overdue task.
                retained[taskId] = oldPlan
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

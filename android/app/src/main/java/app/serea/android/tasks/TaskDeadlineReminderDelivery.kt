package app.serea.android.tasks

import java.time.Instant

/** A local-only notification operation; false means the OS currently denies notification delivery. */
fun interface TaskDeadlineNotificationSink {
    fun notify(task: Task): Boolean
}

enum class TaskDeadlineDeliveryResult { DELIVERED, STALE, NOT_YET_DUE, PERMISSION_BLOCKED }

/** Revalidates durable task state at alarm delivery time, preventing deleted/edited tasks alerting. */
class TaskDeadlineReminderDelivery(
    private val repository: TaskRepository,
    private val notificationSink: TaskDeadlineNotificationSink,
) {
    suspend fun deliver(plan: TaskDeadlineReminderPlan, now: Instant): TaskDeadlineDeliveryResult {
        val task = repository.get(plan.taskId) ?: return TaskDeadlineDeliveryResult.STALE
        if (task.status != TaskStatus.TODO || task.revision != plan.taskRevision) {
            return TaskDeadlineDeliveryResult.STALE
        }
        val currentDeadline = task.dueInstantOrNull()?.let { deadline ->
            try { deadline.toEpochMilli() } catch (_: ArithmeticException) { null }
        } ?: return TaskDeadlineDeliveryResult.STALE
        if (currentDeadline != plan.triggerAtEpochMillis) return TaskDeadlineDeliveryResult.STALE
        if (now.toEpochMilli() < currentDeadline) return TaskDeadlineDeliveryResult.NOT_YET_DUE
        return if (notificationSink.notify(task)) TaskDeadlineDeliveryResult.DELIVERED
        else TaskDeadlineDeliveryResult.PERMISSION_BLOCKED
    }
}

package app.serea.android.tasks

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskDeadlineReminderDeliveryTest {
    private val now = Instant.parse("2026-10-20T00:00:00Z")
    private val deadline = Instant.parse("2026-10-25T09:00:00Z")
    private val task = Task(
        "00000000-0000-0000-0000-000000000001", "Private local task", "private note",
        TaskStatus.TODO, TaskPriority.HIGH, now, now,
        LocalDate.parse("2026-10-25"), LocalTime.of(18, 0), "Asia/Tokyo",
    )
    private val plan = TaskDeadlineReminderPlan(task.id, task.revision, deadline.toEpochMilli())

    @Test fun deliversOnlyTheCurrentOpenTaskAfterItsDeadline() = runBlocking {
        val repository = MutableTaskRepository(task)
        val sink = FakeSink()
        val delivery = TaskDeadlineReminderDelivery(repository, sink)

        assertEquals(TaskDeadlineDeliveryResult.DELIVERED, delivery.deliver(plan, deadline))
        assertEquals(listOf(task.id to task.title), sink.delivered)
        assertEquals(TaskDeadlineDeliveryResult.NOT_YET_DUE, delivery.deliver(plan, deadline.minusSeconds(1)))
        assertEquals(1, sink.delivered.size)
    }

    @Test fun staleDeletedCompletedOrRevisedTasksNeverNotify() = runBlocking {
        val repository = MutableTaskRepository(null)
        val sink = FakeSink()
        val delivery = TaskDeadlineReminderDelivery(repository, sink)
        assertEquals(TaskDeadlineDeliveryResult.STALE, delivery.deliver(plan, deadline))

        repository.task = task.copy(status = TaskStatus.COMPLETED, completedAt = deadline, revision = task.revision + 1)
        assertEquals(TaskDeadlineDeliveryResult.STALE, delivery.deliver(plan, deadline))
        repository.task = task.copy(revision = task.revision + 1)
        assertEquals(TaskDeadlineDeliveryResult.STALE, delivery.deliver(plan, deadline))
        assertTrue(sink.delivered.isEmpty())
    }

    @Test fun deniedNotificationPermissionIsReportedWithoutPretendingDelivery() = runBlocking {
        val sink = FakeSink(allowed = false)
        assertEquals(
            TaskDeadlineDeliveryResult.PERMISSION_BLOCKED,
            TaskDeadlineReminderDelivery(MutableTaskRepository(task), sink).deliver(plan, deadline),
        )
        assertTrue(sink.delivered.isEmpty())
    }

    private class MutableTaskRepository(var task: Task?) : TaskRepository {
        override suspend fun get(id: String): Task? = task?.takeIf { it.id == id }
        override suspend fun create(draft: TaskDraft): Task = error("unused")
        override suspend fun createFromApprovedProposal(draft: TaskDraft, proposalId: String): Task = error("unused")
        override suspend fun list(): List<Task> = listOfNotNull(task)
        override suspend fun update(id: String, expectedRevision: Long, draft: TaskDraft): Task = error("unused")
        override suspend fun complete(id: String, expectedRevision: Long): Task = error("unused")
        override suspend fun reopen(id: String, expectedRevision: Long): Task = error("unused")
        override suspend fun delete(id: String, expectedRevision: Long) { error("unused") }
        override suspend fun incomplete(): List<Task> = error("unused")
        override suspend fun completed(): List<Task> = error("unused")
        override suspend fun dueToday(today: LocalDate): List<Task> = error("unused")
        override suspend fun overdue(now: Instant, fallbackZone: ZoneId): List<Task> = error("unused")
    }

    private class FakeSink(private val allowed: Boolean = true) : TaskDeadlineNotificationSink {
        val delivered = mutableListOf<Pair<String, String>>()
        override fun notify(task: Task): Boolean {
            if (allowed) delivered += task.id to task.title
            return allowed
        }
    }
}

package app.serea.android.tasks

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskDeadlineReminderCoordinatorTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val now = Instant.parse("2026-10-20T00:00:00Z")
    private val task = Task(
        "00000000-0000-0000-0000-000000000001", "Private task title", "description",
        TaskStatus.TODO, TaskPriority.NORMAL, now, now,
        LocalDate.parse("2026-10-25"), LocalTime.of(18, 0), "Asia/Tokyo",
    )

    @Test fun systemReconciliationDoesNotInitializeAnAbsentTaskDatabase() {
        val database = File(temporaryFolder.root, TasksDatabase.DATABASE_NAME)
        assertFalse(TaskDeadlineReminderPlanner.hasExistingDatabaseFile(database))

        assertTrue(database.createNewFile())
        assertTrue(TaskDeadlineReminderPlanner.hasExistingDatabaseFile(database))
    }

    @Test fun reconcileSchedulesFutureDeadlineAndReplacesChangedRevision() {
        val index = FakeIndex()
        val backend = FakeBackend()
        val coordinator = TaskDeadlineReminderCoordinator(index, backend)

        coordinator.reconcile(listOf(task), now)
        assertEquals(setOf(TaskDeadlineReminderPlanner.plan(task, now)), index.plans)
        assertEquals(listOf(TaskDeadlineReminderPlanner.plan(task, now)), backend.scheduled)
        assertTrue(backend.orphanedNotificationRetainedIds.isEmpty())
        coordinator.reconcile(listOf(task), now)
        assertEquals("An unchanged refresh must not reset the OS alarm.", 1, backend.scheduled.size)
        coordinator.reconcile(listOf(task), now, forceReschedule = true)
        assertEquals("Boot/time-change recovery must restore the OS alarm.", 2, backend.scheduled.size)

        val revised = task.copy(
            dueDate = LocalDate.parse("2026-10-26"),
            revision = task.revision + 1,
            updatedAt = now.plusSeconds(1),
        )
        coordinator.reconcile(listOf(revised), now)
        assertEquals(listOf(task.id), backend.cancelled)
        assertEquals(listOf(task.id), backend.dismissed)
        assertEquals(TaskDeadlineReminderPlanner.plan(revised, now), backend.scheduled.last())
        assertEquals(setOf(TaskDeadlineReminderPlanner.plan(revised, now)), index.plans)
    }

    @Test fun completedOrDeletedTasksCancelTheirAlarmAndNotification() {
        val index = FakeIndex(setOf(TaskDeadlineReminderPlanner.plan(task, now)!!))
        val backend = FakeBackend()
        val coordinator = TaskDeadlineReminderCoordinator(index, backend)
        val completed = task.copy(status = TaskStatus.COMPLETED, completedAt = now, revision = task.revision + 1)

        coordinator.reconcile(listOf(completed), now)
        assertEquals(listOf(task.id), backend.cancelled)
        assertEquals(listOf(task.id), backend.dismissed)
        assertTrue(index.plans.isEmpty())

        index.plans = setOf(TaskDeadlineReminderPlanner.plan(task, now)!!)
        backend.clear()
        coordinator.reconcile(emptyList(), now)
        assertEquals(listOf(task.id), backend.cancelled)
        assertEquals(listOf(task.id), backend.dismissed)
        assertTrue(index.plans.isEmpty())
    }

    @Test fun overdueRefreshDoesNotRescheduleOrDismissAlreadyDeliveredNotification() {
        val plan = TaskDeadlineReminderPlanner.plan(task, now)!!
        val index = FakeIndex(setOf(plan))
        val backend = FakeBackend()
        TaskDeadlineReminderCoordinator(index, backend).reconcile(listOf(task), plan.triggerAtEpochMillis.let(Instant::ofEpochMilli).plusSeconds(60))

        assertTrue(backend.scheduled.isEmpty())
        assertTrue(backend.cancelled.isEmpty())
        assertTrue(backend.dismissed.isEmpty())
        assertEquals(setOf(plan), index.plans)
    }

    @Test fun systemReconciliationReArmsADeadlineMissedWhilePoweredOff() {
        val plan = TaskDeadlineReminderPlanner.plan(task, now)!!
        val index = FakeIndex(setOf(plan))
        val backend = FakeBackend()

        TaskDeadlineReminderCoordinator(index, backend).reconcile(
            listOf(task), Instant.ofEpochMilli(plan.triggerAtEpochMillis).plusSeconds(60), forceReschedule = true,
        )

        assertEquals("A past-due, undelivered alarm must be re-armed so it fires once.", listOf(plan), backend.scheduled)
        assertTrue(backend.cancelled.isEmpty())
        assertTrue(backend.dismissed.isEmpty())
    }

    @Test fun shownAlertIsNeverShownOrReArmedAgain() {
        val plan = TaskDeadlineReminderPlanner.plan(task, now)!!
        val index = FakeIndex(setOf(plan))
        val backend = FakeBackend()
        val coordinator = TaskDeadlineReminderCoordinator(index, backend)
        var shown = 0

        assertTrue(coordinator.notifyOnce(plan) { shown++; true })
        assertTrue(coordinator.notifyOnce(plan) { shown++; true })
        assertEquals("A second alarm for the same deadline must stay silent.", 1, shown)

        coordinator.reconcile(listOf(task), Instant.ofEpochMilli(plan.triggerAtEpochMillis).plusSeconds(60), true)
        coordinator.reconcile(listOf(task), now, forceReschedule = true) // Clock moved back before the deadline.
        assertTrue(backend.scheduled.isEmpty())
        assertEquals(setOf(plan.copy(alert = TaskDeadlineAlert.DELIVERED)), index.plans)
    }

    @Test fun blockedAlertStaysPendingUntilALaterSystemReconciliation() {
        val plan = TaskDeadlineReminderPlanner.plan(task, now)!!
        val index = FakeIndex(setOf(plan))
        val backend = FakeBackend()
        val coordinator = TaskDeadlineReminderCoordinator(index, backend)

        assertFalse(coordinator.notifyOnce(plan) { false })
        coordinator.reconcile(listOf(task), Instant.ofEpochMilli(plan.triggerAtEpochMillis).plusSeconds(60), true)

        assertEquals(listOf(plan), backend.scheduled)
        assertEquals(setOf(plan), index.plans)
    }

    @Test fun editedDeadlineAlertsAgain() {
        val plan = TaskDeadlineReminderPlanner.plan(task, now)!!
        val index = FakeIndex(setOf(plan.copy(alert = TaskDeadlineAlert.DELIVERED)))
        val backend = FakeBackend()
        val revised = task.copy(dueDate = LocalDate.parse("2026-10-26"), revision = task.revision + 1)

        TaskDeadlineReminderCoordinator(index, backend).reconcile(listOf(revised), now, forceReschedule = true)

        assertEquals(listOf(TaskDeadlineReminderPlanner.plan(revised, now)), backend.scheduled)
    }

    @Test fun overdueRecordFromBeforeAlertRecordingIsNotReArmedButItsAlarmStillAlerts() {
        val legacy = TaskDeadlineReminderPlanner.plan(task, now)!!.copy(alert = TaskDeadlineAlert.UNRECORDED)
        val index = FakeIndex(setOf(legacy))
        val backend = FakeBackend()
        val coordinator = TaskDeadlineReminderCoordinator(index, backend)

        coordinator.reconcile(listOf(task), Instant.ofEpochMilli(legacy.triggerAtEpochMillis).plusSeconds(60), true)
        assertTrue("It may already have been shown.", backend.scheduled.isEmpty())
        assertEquals(setOf(legacy), index.plans)

        var shown = 0
        assertTrue(coordinator.notifyOnce(legacy.copy(alert = TaskDeadlineAlert.PENDING)) { shown++; true })
        assertEquals(1, shown)
        assertEquals(setOf(legacy.copy(alert = TaskDeadlineAlert.DELIVERED)), index.plans)
    }

    @Test fun futureRecordFromBeforeAlertRecordingIsReArmedAsPending() {
        val pending = TaskDeadlineReminderPlanner.plan(task, now)!!
        val index = FakeIndex(setOf(pending.copy(alert = TaskDeadlineAlert.UNRECORDED)))
        val backend = FakeBackend()

        TaskDeadlineReminderCoordinator(index, backend).reconcile(listOf(task), now, forceReschedule = true)

        assertEquals(listOf(pending), backend.scheduled)
        assertEquals(setOf(pending), index.plans)
    }

    @Test fun unreadableIndexDoesNotSuppressAnAlert() {
        val index = FakeIndex(readFailure = TaskStorageUnavailableException("Synthetic corrupt index."))
        var shown = 0

        assertTrue(TaskDeadlineReminderCoordinator(index, FakeBackend())
            .notifyOnce(TaskDeadlineReminderPlanner.plan(task, now)!!) { shown++; true })

        assertEquals(1, shown)
    }

    @Test fun indexRecordsRoundTripAndReadRecordsWithoutAlertState() {
        val plan = TaskDeadlineReminderPlanner.plan(task, now)!!
        TaskDeadlineAlert.entries.forEach { alert ->
            val record = plan.copy(alert = alert)
            assertEquals(record, TaskDeadlineReminderRecord.decode(TaskDeadlineReminderRecord.encode(record)))
        }
        assertEquals(
            plan.copy(alert = TaskDeadlineAlert.UNRECORDED),
            TaskDeadlineReminderRecord.decode("${plan.taskId}|${plan.taskRevision}|${plan.triggerAtEpochMillis}"),
        )
        assertThrows(TaskStorageUnavailableException::class.java) {
            TaskDeadlineReminderRecord.decode("${plan.taskId}|1|1|shown")
        }
    }

    @Test fun failedScheduleLeavesOldIndexForRetry() {
        val oldPlan = TaskDeadlineReminderPlanner.plan(task, now)!!
        val revised = task.copy(dueDate = LocalDate.parse("2026-10-26"), revision = task.revision + 1)
        val index = FakeIndex(setOf(oldPlan))
        val backend = FakeBackend(failSchedule = true)

        assertThrows(IllegalStateException::class.java) {
            TaskDeadlineReminderCoordinator(index, backend).reconcile(listOf(revised), now)
        }
        assertEquals(setOf(oldPlan), index.plans)
    }

    @Test fun unreadableIndexRebuildsFromCurrentTasksAndSchedulesDesiredAlarms() {
        val index = FakeIndex(readFailure = TaskStorageUnavailableException("Synthetic corrupt index."))
        val backend = FakeBackend()
        val noReminderTask = task.copy(
            id = "00000000-0000-0000-0000-000000000013", title = "No deadline",
            dueDate = null, dueTime = null, timeZoneId = null,
        )
        val expectedPlan = TaskDeadlineReminderPlanner.plan(task, now)!!

        TaskDeadlineReminderCoordinator(index, backend).reconcile(listOf(task, noReminderTask), now)

        assertEquals(listOf(expectedPlan), backend.scheduled)
        assertTrue("Unknown old alarm IDs must not be guessed or cancelled.", backend.cancelled.isEmpty())
        assertEquals(listOf(setOf(task.id)), backend.orphanedNotificationRetainedIds)
        assertEquals(setOf(expectedPlan), index.plans)
        assertTrue("A successful replacement must make the new index readable.", index.readFailure == null)
    }

    @Test fun corruptIndexRetainsNotificationsOnlyForOpenTimedTasks() {
        val index = FakeIndex(readFailure = TaskStorageUnavailableException("Synthetic corrupt index."))
        val backend = FakeBackend()
        val completedTask = task.copy(
            id = "00000000-0000-0000-0000-000000000015",
            status = TaskStatus.COMPLETED,
            completedAt = now,
            revision = task.revision + 1,
        )
        val noDeadlineTask = task.copy(
            id = "00000000-0000-0000-0000-000000000016",
            dueDate = null,
            dueTime = null,
            timeZoneId = null,
        )
        val overdueTimedTask = task.copy(
            id = "00000000-0000-0000-0000-000000000017",
            dueDate = LocalDate.parse("2026-10-19"),
        )

        TaskDeadlineReminderCoordinator(index, backend).reconcile(
            listOf(task, completedTask, noDeadlineTask, overdueTimedTask), now,
        )

        assertEquals(
            "Recovery must retain active reminders for open timed tasks, including overdue tasks.",
            listOf(setOf(task.id, overdueTimedTask.id)),
            backend.orphanedNotificationRetainedIds,
        )
    }

    @Test fun duplicateTaskEntriesInIndexAreDiscardedAndRebuilt() {
        val oldPlan = TaskDeadlineReminderPlanner.plan(task, now)!!
        val duplicateIdPlan = oldPlan.copy(taskRevision = oldPlan.taskRevision + 1)
        val index = FakeIndex(setOf(oldPlan, duplicateIdPlan))
        val backend = FakeBackend()
        val expectedPlan = TaskDeadlineReminderPlanner.plan(task, now)!!

        TaskDeadlineReminderCoordinator(index, backend).reconcile(listOf(task), now)

        assertEquals(listOf(expectedPlan), backend.scheduled)
        assertEquals(setOf(expectedPlan), index.plans)
    }

    @Test fun orphanedNotificationFilterOnlyMatchesMissingOwnTaskReminders() {
        val missingId = "00000000-0000-0000-0000-000000000014"
        val retainedIds = setOf(task.id)
        fun match(
            packageName: String = "app.serea.android",
            channelId: String? = "task_deadlines",
            notificationId: Int = 0,
            tag: String? = missingId,
        ) = orphanedTaskReminderNotificationTag(
            packageName, "app.serea.android", channelId, "task_deadlines", notificationId, 0, tag, retainedIds,
        )

        assertEquals(missingId, match())
        assertEquals(null, match(tag = task.id))
        assertEquals(null, match(packageName = "another.package"))
        assertEquals(null, match(channelId = "another_channel"))
        assertEquals(null, match(notificationId = 1))
        assertEquals(null, match(tag = "not-a-task-id"))
        assertEquals(null, match(tag = null))
    }

    private class FakeIndex(
        var plans: Set<TaskDeadlineReminderPlan> = emptySet(),
        var readFailure: TaskStorageUnavailableException? = null,
    ) : TaskDeadlineReminderIndex {
        override fun read(): Set<TaskDeadlineReminderPlan> = readFailure?.let { throw it } ?: plans.toSet()
        override fun replace(plans: Set<TaskDeadlineReminderPlan>) {
            this.plans = plans.toSet()
            readFailure = null
        }
    }

    private class FakeBackend(private val failSchedule: Boolean = false) : TaskDeadlineReminderBackend {
        val scheduled = mutableListOf<TaskDeadlineReminderPlan>()
        val cancelled = mutableListOf<String>()
        val dismissed = mutableListOf<String>()
        val orphanedNotificationRetainedIds = mutableListOf<Set<String>>()

        override fun schedule(plan: TaskDeadlineReminderPlan) {
            if (failSchedule) throw IllegalStateException("Synthetic alarm failure.")
            scheduled += plan
        }
        override fun cancel(taskId: String) { cancelled += taskId }
        override fun dismissNotification(taskId: String) { dismissed += taskId }
        override fun dismissOrphanedNotifications(eligibleTaskIds: Set<String>) {
            orphanedNotificationRetainedIds += eligibleTaskIds.toSet()
        }
        fun clear() { scheduled.clear(); cancelled.clear(); dismissed.clear(); orphanedNotificationRetainedIds.clear() }
    }
}

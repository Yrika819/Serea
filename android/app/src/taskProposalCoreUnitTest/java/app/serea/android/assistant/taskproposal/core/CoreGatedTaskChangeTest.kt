package app.serea.android.assistant.taskproposal.core

import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.TaskProposalReviewSession
import app.serea.android.assistant.taskproposal.chat.TaskChangeRequest
import app.serea.android.assistant.taskproposal.chat.TaskChangeResult
import app.serea.android.assistant.taskproposal.chat.proposalFor
import app.serea.android.tasks.EncryptedTaskRepository
import app.serea.android.tasks.InvalidTaskException
import app.serea.android.tasks.Task
import app.serea.android.tasks.TaskConflictException
import app.serea.android.tasks.TaskDeadlineReminderBackend
import app.serea.android.tasks.TaskDeadlineReminderCoordinator
import app.serea.android.tasks.TaskDeadlineReminderIndex
import app.serea.android.tasks.TaskDeadlineReminderPlan
import app.serea.android.tasks.TaskDraft
import app.serea.android.tasks.TaskPriority
import app.serea.android.tasks.TaskProposal
import app.serea.android.tasks.TaskProposalOperation
import app.serea.android.tasks.TaskStatus
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Completing and changing a task through the same gate, with Core stood in for. */
class CoreGatedTaskChangeTest {
    private val base = CoreGatedTaskProposalRepositoryTest()

    @After fun stop() = base.stopWatchingReviews()

    private val newDay = LocalDate.parse("2027-04-05")

    private val requests = listOf(
        TaskChangeRequest.Complete(TITLE),
        TaskChangeRequest.Rename(TITLE, "新しい件名"),
        TaskChangeRequest.Reschedule(TITLE, newDay),
        TaskChangeRequest.Reschedule(TITLE, null),
    )

    private suspend fun CoreGatedTaskProposalRepositoryTest.Fixture.existing(title: String = TITLE): Task =
        tasks.create(
            TaskDraft(
                title, "secret description", TaskPriority.HIGH,
                LocalDate.parse("2027-03-04"), LocalTime.parse("05:06"), "Asia/Tokyo",
            ),
        )

    private fun proposalFor(request: TaskChangeRequest, task: Task): TaskProposal =
        (request.proposalFor(task) as TaskChangeResult.Proposed).proposal

    private suspend fun CoreGatedTaskProposalRepositoryTest.Fixture.approveFor(
        review: TaskProposalReviewSession,
    ) = review.approve(explicitlyApproved = true, selectedTaskId = review.snapshot.proposal.targetTaskId)

    private suspend fun CoreGatedTaskProposalRepositoryTest.Fixture.killedWhileApproving(
        review: TaskProposalReviewSession,
    ) {
        val ended = runCatching { approveFor(review) }.exceptionOrNull()
        assertTrue("The process was expected to end.", ended is Error)
    }

    /** What [request] should leave of [before]; times of change are not compared. */
    private fun expected(request: TaskChangeRequest, before: Task): Task = when (request) {
        is TaskChangeRequest.Complete -> before.copy(status = TaskStatus.COMPLETED)
        is TaskChangeRequest.Rename -> before.copy(title = request.newTitle)
        is TaskChangeRequest.Reschedule ->
            if (request.dueDate == null) {
                before.copy(dueDate = null, dueTime = null, timeZoneId = null)
            } else {
                before.copy(dueDate = request.dueDate)
            }
    }.copy(revision = before.revision + 1)

    private fun Task.comparable() = copy(updatedAt = createdAt, completedAt = null)

    @Test fun eachChangeIsAppliedOnceAfterApprovalAndKeepsEverythingElse(): Unit = runBlocking {
        for (request in requests) {
            val f = base.Fixture()
            val before = f.existing()
            val other = f.existing("別の件名")
            val proposal = proposalFor(request, before)
            val review = f.gate.review(proposal)
            assertEquals(before, f.tasks.get(before.id))
            assertEquals(before, review.snapshot.previousTask)

            assertTrue(f.approveFor(review) is TaskProposalReviewResult.Approved)
            f.approveFor(review)

            val after = checkNotNull(f.tasks.get(before.id))
            assertEquals(expected(request, before).comparable(), after.comparable())
            assertEquals(request is TaskChangeRequest.Complete, after.completedAt != null)
            assertEquals(other, f.tasks.get(other.id))
            assertEquals(CoreProposalResult.SUCCEEDED, f.resultOf(proposal))
            assertEquals(before.id, f.dao.receipts.getValue(proposal.proposalId).taskId)
            assertEquals(1, f.core.calls.count { it == "permit" })
        }
    }

    @Test fun declinedExpiredAndUnchangedRequestsChangeNothing(): Unit = runBlocking {
        for (request in requests) {
            val f = base.Fixture()
            val before = f.existing()
            val declined = proposalFor(request, before)
            val review = f.gate.review(declined)
            f.gate.finish(declined.proposalId, review.decline())
            assertEquals(CoreProposalState.DENIED, f.entryOf(declined).state)

            val expired = proposalFor(request, before)
            val late = f.gate.review(expired)
            f.now = f.now.plus(Duration.ofMinutes(5))
            val result = f.approveFor(late)
            assertEquals(TaskProposalReviewResult.Expired, result)
            f.gate.finish(expired.proposalId, result)
            assertEquals(CoreProposalState.WITHDRAWN, f.entryOf(expired).state)

            assertEquals(before, f.tasks.get(before.id))
            assertTrue(f.dao.receipts.isEmpty())
        }
        val f = base.Fixture()
        val task = f.existing()
        assertEquals(TaskChangeResult.Unchanged, TaskChangeRequest.Rename(TITLE, TITLE).proposalFor(task))
        assertEquals(TaskChangeResult.Unchanged, TaskChangeRequest.Reschedule(TITLE, task.dueDate).proposalFor(task))
        val undated = f.tasks.create(TaskDraft("期限なし"))
        assertEquals(TaskChangeResult.Unchanged, TaskChangeRequest.Reschedule("期限なし", null).proposalFor(undated))
    }

    @Test fun aDateOnWhichTheKeptTimeDoesNotExistIsNotProposed(): Unit = runBlocking {
        val f = base.Fixture()
        // 02:30 does not happen in New York on the day clocks move forward.
        val task = f.tasks.create(
            TaskDraft(TITLE, dueDate = LocalDate.parse("2027-03-13"), dueTime = LocalTime.parse("02:30"),
                timeZoneId = "America/New_York"),
        )
        assertEquals(
            TaskChangeResult.Invalid,
            TaskChangeRequest.Reschedule(TITLE, LocalDate.parse("2027-03-14")).proposalFor(task),
        )
    }

    @Test fun aTaskTouchedByHandAfterTheReviewOpenedIsNotWritten(): Unit = runBlocking {
        val touches: List<suspend (EncryptedTaskRepository, Task) -> Unit> = listOf(
            { tasks, task -> tasks.update(task.id, task.revision, TaskDraft("手で直した")) },
            { tasks, task -> tasks.complete(task.id, task.revision) },
            { tasks, task -> tasks.delete(task.id, task.revision) },
        )
        for (request in requests) {
            for (touch in touches) {
                val f = base.Fixture()
                val before = f.existing()
                val proposal = proposalFor(request, before)
                val review = f.gate.review(proposal)
                touch(f.tasks, before)
                val byHand = f.tasks.get(before.id)

                val result = f.approveFor(review)
                f.gate.finish(proposal.proposalId, result)

                assertEquals(TaskProposalReviewResult.Conflict, result)
                assertEquals(byHand, f.tasks.get(before.id))
                assertEquals(CoreProposalResult.FAILED, f.resultOf(proposal))
                assertEquals(NOT_WRITTEN_TASK_ID, f.dao.receipts.getValue(proposal.proposalId).taskId)
            }
        }
    }

    @Test fun aTaskGoneOrChangedBeforeTheReviewLeavesNothingWaitingInCore(): Unit = runBlocking {
        for (request in requests) {
            val f = base.Fixture()
            val before = f.existing()
            val proposal = proposalFor(request, before)
            f.tasks.delete(before.id, before.revision)

            assertThrows(TaskConflictException::class.java) { runBlocking { f.gate.review(proposal) } }

            assertTrue(f.core.entries.isEmpty())
            assertEquals(0, f.core.calls.count { it == "propose" })
        }
    }

    @Test fun deletingCannotBeReviewed(): Unit = runBlocking {
        val f = base.Fixture()
        val task = f.existing()
        val delete = TaskProposal(
            operation = TaskProposalOperation.DELETE, targetTaskId = task.id, expectedRevision = task.revision,
        )
        assertThrows(InvalidTaskException::class.java) { runBlocking { f.gate.review(delete) } }
        assertTrue(f.core.entries.isEmpty())
        assertEquals(task, f.tasks.get(task.id))
    }

    // ---- The points of the recovery table ----

    private enum class End(val written: Boolean, val result: CoreProposalResult?) {
        AFTER_THE_PROPOSAL(false, null),
        AFTER_THE_APPROVAL(false, null),
        AFTER_THE_PERMIT_BEFORE_THE_WRITE(false, CoreProposalResult.FAILED),
        AFTER_THE_WRITE_BEFORE_THE_REPORT(true, CoreProposalResult.SUCCEEDED),
        AFTER_THE_MARK_BEFORE_THE_REPORT(false, CoreProposalResult.FAILED),
    }

    @Test fun afterEveryEndTheTaskBookAndCoreTellTheSameStory(): Unit = runBlocking {
        for (request in requests) {
            for (end in End.entries) {
                val f = base.Fixture()
                val before = f.existing()
                val proposal = proposalFor(request, before)
                val review = f.gate.review(proposal)
                when (end) {
                    End.AFTER_THE_PROPOSAL -> Unit
                    End.AFTER_THE_APPROVAL -> {
                        f.core.killAt = "permit"
                        f.killedWhileApproving(review)
                    }
                    End.AFTER_THE_PERMIT_BEFORE_THE_WRITE -> {
                        f.dao.killBeforeWrite = true
                        f.killedWhileApproving(review)
                    }
                    End.AFTER_THE_WRITE_BEFORE_THE_REPORT -> {
                        f.core.killAt = "record"
                        f.killedWhileApproving(review)
                    }
                    End.AFTER_THE_MARK_BEFORE_THE_REPORT -> {
                        f.dao.killBeforeWrite = true
                        f.killedWhileApproving(review)
                        f.core.killAt = "record"
                        assertTrue(runCatching { f.startWithoutClearingFaults() }.exceptionOrNull() is Error)
                        assertEquals(LedgerEntry.NOT_WRITTEN, f.ledger.read(proposal.proposalId))
                    }
                }

                repeat(2) {
                    f.restart()
                    val label = "${request.javaClass.simpleName} $end"
                    val after = checkNotNull(f.tasks.get(before.id))
                    if (end.written) {
                        assertEquals(label, expected(request, before).comparable(), after.comparable())
                    } else {
                        assertEquals(label, before, after)
                    }
                    assertEquals(label, end.result, f.entryOf(proposal).result)
                    if (end.result == null) {
                        assertEquals(label, CoreProposalState.WITHDRAWN, f.entryOf(proposal).state)
                    }
                }
            }
        }
    }

    @Test fun nothingReadFromTheTaskBookReachesCore(): Unit = runBlocking {
        val f = base.Fixture()
        val before = f.existing()
        val proposal = proposalFor(TaskChangeRequest.Rename(TITLE, "新しい件名"), before)
        f.approveFor(f.gate.review(proposal))

        val sent = f.core.arguments.joinToString("\n")
        listOf(TITLE, "新しい件名", "secret description", "2027-03-04", "05:06", "Asia/Tokyo", before.id)
            .forEach { assertTrue(it, !sent.contains(it)) }
    }

    // ---- Deadline alerts, through the existing reconciliation ----

    private class Alarms : TaskDeadlineReminderBackend {
        val scheduled = mutableMapOf<String, Long>()
        override fun schedule(plan: TaskDeadlineReminderPlan) {
            scheduled[plan.taskId] = plan.triggerAtEpochMillis
        }
        override fun cancel(taskId: String) {
            scheduled.remove(taskId)
        }
        override fun dismissNotification(taskId: String) = Unit
    }

    private class Index : TaskDeadlineReminderIndex {
        private var plans = emptySet<TaskDeadlineReminderPlan>()
        override fun read() = plans
        override fun replace(plans: Set<TaskDeadlineReminderPlan>) {
            this.plans = plans
        }
    }

    @Test fun completingAndMovingTheDeadlineMovesTheAlert(): Unit = runBlocking {
        val tokyo = ZoneId.of("Asia/Tokyo")
        val moved = newDay.atTime(5, 6).atZone(tokyo).toInstant().toEpochMilli()
        for ((request, alert) in listOf(
            TaskChangeRequest.Complete(TITLE) to null,
            TaskChangeRequest.Reschedule(TITLE, newDay) to moved,
            TaskChangeRequest.Reschedule(TITLE, null) to null,
        )) {
            val f = base.Fixture()
            val before = f.existing()
            val alarms = Alarms()
            val reminders = TaskDeadlineReminderCoordinator(Index(), alarms)
            reminders.reconcile(f.tasks.list(), f.now)
            assertEquals(before.dueInstantOrNull()!!.toEpochMilli(), alarms.scheduled[before.id])

            f.approveFor(f.gate.review(proposalFor(request, before)))
            reminders.reconcile(f.tasks.list(), f.now)

            assertEquals(alert, alarms.scheduled[before.id])
            if (alert == null) assertNull(alarms.scheduled[before.id])
        }
    }

    private companion object {
        const val TITLE = "秘密の件名"
    }
}

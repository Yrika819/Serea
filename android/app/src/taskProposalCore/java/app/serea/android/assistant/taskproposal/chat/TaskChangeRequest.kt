package app.serea.android.assistant.taskproposal.chat

import app.serea.android.tasks.ProposalValidation
import app.serea.android.tasks.Task
import app.serea.android.tasks.TaskProposal
import app.serea.android.tasks.TaskProposalOperation
import app.serea.android.tasks.TaskStatus
import app.serea.android.tasks.validate
import java.time.LocalDate

/**
 * A change the person typed, not yet matched to a task. It holds only their
 * own words; the task book is read when they open it, never for the reply.
 */
internal sealed interface TaskChangeRequest {
    /** The exact title of the open task to change. */
    val title: String

    data class Complete(override val title: String) : TaskChangeRequest

    data class Rename(override val title: String, val newTitle: String) : TaskChangeRequest

    /** A null [dueDate] removes the deadline. */
    data class Reschedule(override val title: String, val dueDate: LocalDate?) : TaskChangeRequest

    /** Only an open task with exactly this title; nothing similar is guessed. */
    fun matches(task: Task): Boolean = task.status == TaskStatus.TODO && task.title == title
}

/** What a request asks of one task. */
internal sealed interface TaskChangeResult {
    data class Proposed(val proposal: TaskProposal) : TaskChangeResult

    /** The task already has what was asked for. */
    data object Unchanged : TaskChangeResult

    /** The task book would refuse the changed task, for example a time that does not exist. */
    data object Invalid : TaskChangeResult
}

/**
 * The proposal that applies this request to [task]. A change carries every
 * value the task has now, with only the asked one replaced, because the write
 * replaces them all.
 */
internal fun TaskChangeRequest.proposalFor(task: Task): TaskChangeResult {
    val current = TaskProposal(
        operation = TaskProposalOperation.UPDATE,
        title = task.title,
        description = task.description,
        dueDate = task.dueDate,
        dueTime = task.dueTime,
        timeZoneId = task.timeZoneId,
        priority = task.priority,
        targetTaskId = task.id,
        expectedRevision = task.revision,
    )
    val proposal = when (this) {
        is TaskChangeRequest.Complete -> TaskProposal(
            operation = TaskProposalOperation.COMPLETE,
            targetTaskId = task.id,
            expectedRevision = task.revision,
        )
        is TaskChangeRequest.Rename -> {
            if (newTitle == task.title) return TaskChangeResult.Unchanged
            current.copy(title = newTitle)
        }
        // The time and its zone stay with a new date and go with the date.
        is TaskChangeRequest.Reschedule -> when {
            dueDate == task.dueDate -> return TaskChangeResult.Unchanged
            dueDate == null -> current.copy(dueDate = null, dueTime = null, timeZoneId = null)
            else -> current.copy(dueDate = dueDate)
        }
    }
    return if (proposal.validate() == ProposalValidation.Valid) {
        TaskChangeResult.Proposed(proposal)
    } else {
        TaskChangeResult.Invalid
    }
}

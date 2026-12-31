package app.serea.android.assistant.taskproposal.trial

import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.TaskProposalReviewSession
import app.serea.android.assistant.taskproposal.chat.OfferedTaskProposal
import app.serea.android.assistant.taskproposal.chat.TaskChangeResult
import app.serea.android.assistant.taskproposal.chat.TaskProposalInbox
import app.serea.android.assistant.taskproposal.chat.proposalFor
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepository
import app.serea.android.tasks.Task
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal enum class ProposalAvailability { OPENING, READY, UNAVAILABLE }

/** Why opening a change led to no review. */
internal enum class TrialNotice { NO_SUCH_TASK, UNCHANGED, NOT_POSSIBLE, TASK_CHANGED }

/** Open tasks that share the typed title, for the person to pick one. */
internal class TaskChoices(val offered: OfferedTaskProposal, val tasks: List<Task>)

/**
 * Everything about proposals that must outlive a screen: the opened Core, the
 * unopened proposal and the open review. One per process, in memory only, so a
 * recreated screen finds the same ones and nothing is put in saved state. When
 * the process ends it is all gone, and the next start settles what Core holds.
 *
 * [openGate] may take long: nothing waits for it except opening a proposal.
 * [scope] must be on the main thread; reviews are approved in it, so that
 * recreating the screen cannot interrupt an approval.
 */
internal class TaskProposalTrialSession(
    val scope: CoroutineScope,
    openGate: suspend () -> CoreGatedTaskProposalRepository,
) {
    val inbox = TaskProposalInbox()

    private val mutableAvailability = MutableStateFlow(ProposalAvailability.OPENING)
    val availability: StateFlow<ProposalAvailability> = mutableAvailability.asStateFlow()

    private val mutableReview = MutableStateFlow<TaskProposalReviewSession?>(null)
    val review: StateFlow<TaskProposalReviewSession?> = mutableReview.asStateFlow()

    private val mutableFailedSend = MutableStateFlow<String?>(null)
    val failedSend: StateFlow<String?> = mutableFailedSend.asStateFlow()

    private val mutableFinished = MutableStateFlow(0)

    /** Counts ended reviews, so that the task book can be read again after each. */
    val finished: StateFlow<Int> = mutableFinished.asStateFlow()

    private val mutableChoices = MutableStateFlow<TaskChoices?>(null)
    val choices: StateFlow<TaskChoices?> = mutableChoices.asStateFlow()

    private val mutableNotice = MutableStateFlow<TrialNotice?>(null)
    val notice: StateFlow<TrialNotice?> = mutableNotice.asStateFlow()

    private var opening = false

    private val gate = scope.async {
        val opened = try {
            openGate().takeIf { it.isReconciled }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
        mutableAvailability.value = if (opened == null) ProposalAvailability.UNAVAILABLE else ProposalAvailability.READY
        opened
    }

    /** False only when this process is known to have no working Core. */
    fun offersProposals(): Boolean = availability.value != ProposalAvailability.UNAVAILABLE

    /** Null when Core could not be opened or what an earlier run left could not be settled. */
    suspend fun gate(): CoreGatedTaskProposalRepository? = gate.await()

    /**
     * The person's press on the notice. A second press while it opens does
     * nothing. A change is matched to the task book now, not before.
     */
    fun open(sendId: String) {
        if (opening || review.value != null || choices.value != null) return
        val taken = inbox.take(sendId) ?: return
        run(taken) { gate ->
            val change = taken.change
            if (change == null) {
                mutableReview.value = gate.review(checkNotNull(taken.proposal))
                return@run
            }
            val found = gate.list().filter(change::matches)
            when (found.size) {
                0 -> mutableNotice.value = TrialNotice.NO_SUCH_TASK
                1 -> reviewChange(gate, taken, found.single())
                else -> mutableChoices.value = TaskChoices(taken, found)
            }
        }
    }

    /** The person's pick among tasks with the same title, read again before use. */
    fun choose(taskId: String) {
        val open = choices.value ?: return
        if (opening) return
        mutableChoices.value = null
        run(open.offered) { gate ->
            val task = gate.get(taskId)
            if (task == null || !checkNotNull(open.offered.change).matches(task)) {
                mutableNotice.value = TrialNotice.TASK_CHANGED
            } else {
                reviewChange(gate, open.offered, task)
            }
        }
    }

    /** The person picks none; the offer is over. */
    fun cancelChoice() {
        mutableChoices.value = null
    }

    fun dismissNotice() {
        mutableNotice.value = null
    }

    private suspend fun reviewChange(
        gate: CoreGatedTaskProposalRepository,
        offered: OfferedTaskProposal,
        task: Task,
    ) {
        when (val result = checkNotNull(offered.change).proposalFor(task)) {
            is TaskChangeResult.Proposed -> mutableReview.value = gate.review(result.proposal)
            TaskChangeResult.Unchanged -> mutableNotice.value = TrialNotice.UNCHANGED
            TaskChangeResult.Invalid -> mutableNotice.value = TrialNotice.NOT_POSSIBLE
        }
    }

    private fun run(offered: OfferedTaskProposal, step: suspend (CoreGatedTaskProposalRepository) -> Unit) {
        opening = true
        mutableFailedSend.value = null
        mutableNotice.value = null
        scope.launch {
            try {
                val ready = gate()
                if (ready != null) step(ready)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableFailedSend.value = offered.sendId
                inbox.putBack(offered)
            } finally {
                opening = false
            }
        }
    }

    /** Tells Core how the open review ended. */
    fun finish(proposalId: String, result: TaskProposalReviewResult) {
        scope.launch {
            try {
                gate()?.finish(proposalId, result)
            } finally {
                mutableFinished.update { it + 1 }
            }
        }
    }

    fun closeReview() {
        mutableReview.value = null
    }
}

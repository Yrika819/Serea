package app.serea.android.assistant.taskproposal.core

import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.TaskProposalReviewSession
import app.serea.android.tasks.ApprovedTaskProposal
import app.serea.android.tasks.DurableTaskProposalApplyPort
import app.serea.android.tasks.InvalidTaskException
import app.serea.android.tasks.ProposalValidation
import app.serea.android.tasks.Task
import app.serea.android.tasks.TaskConflictException
import app.serea.android.tasks.TaskDraft
import app.serea.android.tasks.TaskProposal
import app.serea.android.tasks.TaskProposalOperation
import app.serea.android.tasks.TaskRepository
import app.serea.android.tasks.validate
import java.security.SecureRandom
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Puts Core's approval and one-time permit in front of the existing durable
 * proposal write. The write itself stays [DurableTaskProposalApplyPort], with
 * its `proposal_receipts` row in the same transaction.
 *
 * Manual task entry is delegated unchanged and never reaches Core.
 *
 * What this keeps (digests and reports still to be recorded) lives in memory
 * only. Recovering it after process death is a later stage.
 */
internal class CoreGatedTaskProposalRepository private constructor(
    private val core: TaskProposalCorePort,
    private val session: String,
    private val tasks: TaskRepository,
    private val writer: DurableTaskProposalApplyPort,
    private val receiptExists: suspend (proposalId: String) -> Boolean,
    private val clock: () -> Instant,
    private val random: (ByteArray) -> Unit,
) : TaskRepository by tasks, DurableTaskProposalApplyPort {
    private class Binding(val coreId: String, val salt: ByteArray, val digest: String)

    private class Report(val binding: Binding, val result: CoreProposalResult)

    private val mutex = Mutex()
    private val bindings = HashMap<String, Binding>()
    private val pending = LinkedHashMap<String, Report>()

    /**
     * Records the proposal in Core and returns the existing single-use review
     * gate over this repository. Core is asked to approve only when that gate
     * receives the person's press of the approve control.
     */
    suspend fun review(proposal: TaskProposal): TaskProposalReviewSession {
        retryPendingReports()
        mutex.withLock {
            if (proposal.operation != TaskProposalOperation.CREATE) {
                throw InvalidTaskException("Only adding a task can be reviewed with Core.")
            }
            (proposal.validate() as? ProposalValidation.Invalid)?.let { throw InvalidTaskException(it.reason) }
            val known = bindings[proposal.proposalId]
            val salt = known?.salt ?: newSalt(random)
            val binding = Binding(coreProposalId(proposal.proposalId), salt, contentDigest(proposal, salt))
            if (known != null && known.digest != binding.digest) throw TaskConflictException()
            core.propose(binding.coreId, binding.digest)
            bindings[proposal.proposalId] = binding
        }
        return TaskProposalReviewSession.prepare(proposal, this, clock)
    }

    /** Tells Core about a review that ended without approval. */
    suspend fun finish(proposalId: String, result: TaskProposalReviewResult) {
        val coreId = mutex.withLock { bindings[proposalId]?.coreId } ?: return
        try {
            when (result) {
                TaskProposalReviewResult.Declined -> core.deny(session, coreId)
                TaskProposalReviewResult.Expired -> core.expire(coreId)
                else -> Unit
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Nothing was written; an undecided proposal expires on its own.
        }
    }

    /** Core's recorded view of a reviewed proposal. */
    suspend fun status(proposalId: String): CoreProposalStatus? =
        core.status(coreProposalId(proposalId))

    /**
     * Records again what could not be recorded. It never writes a task.
     * Returns the ids whose outcome is still not definitely recorded.
     */
    suspend fun retryPendingReports(): Set<String> = mutex.withLock {
        for ((proposalId, report) in pending.entries.map { it.key to it.value }) {
            val result = if (hasReceipt(proposalId) == true) CoreProposalResult.SUCCEEDED else report.result
            record(proposalId, report.binding, result)
        }
        pending.keys.toSet()
    }

    /** A proposal write needs a permit, so this unguarded path is closed. */
    override suspend fun createFromApprovedProposal(draft: TaskDraft, proposalId: String): Task =
        throw SecurityException("A Core-gated proposal is written only after a permit.")

    override suspend fun applyApprovedProposal(approval: ApprovedTaskProposal): Task? = mutex.withLock {
        val proposal = approval.proposal
        val binding = bindings[proposal.proposalId]
        // What is written must be what was shown and what Core was told.
        if (binding == null || contentDigest(proposal, binding.salt) != binding.digest) {
            throw InvalidTaskException("The proposal differs from the one that was reviewed.")
        }
        try {
            core.approve(session, binding.coreId, binding.digest)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            throw InvalidTaskException("Core did not record the approval.")
        }
        val permit = try {
            core.permit(session, binding.coreId, binding.digest)
        } catch (error: CancellationException) {
            withContext(NonCancellable) { reportWithoutPermit(proposal.proposalId, binding, null) }
            throw error
        } catch (error: Exception) {
            if (reportWithoutPermit(proposal.proposalId, binding, error)) return@withLock null
            throw InvalidTaskException("Core did not permit the write.")
        }
        if (permit.proposalId != binding.coreId || permit.contentDigest != binding.digest ||
            !clock().isBefore(Instant.ofEpochMilli(permit.expiresAtEpochMillis))
        ) {
            record(proposal.proposalId, binding, CoreProposalResult.FAILED)
            throw InvalidTaskException("The permit does not allow this write now.")
        }

        val written = try {
            writer.applyApprovedProposal(approval)
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                val result = if (hasReceipt(proposal.proposalId) == true) {
                    CoreProposalResult.SUCCEEDED
                } else {
                    CoreProposalResult.UNKNOWN
                }
                record(proposal.proposalId, binding, result)
            }
            throw error
        } catch (error: Exception) {
            val result = when (hasReceipt(proposal.proposalId)) {
                true -> CoreProposalResult.SUCCEEDED
                // Validation precedes the transaction, and a conflict rolls it back.
                false -> if (error is InvalidTaskException || error is TaskConflictException) {
                    CoreProposalResult.FAILED
                } else {
                    CoreProposalResult.UNKNOWN
                }
                null -> CoreProposalResult.UNKNOWN
            }
            record(proposal.proposalId, binding, result)
            if (result == CoreProposalResult.SUCCEEDED) return@withLock null
            throw error
        }
        val result = if (hasReceipt(proposal.proposalId) == true) {
            CoreProposalResult.SUCCEEDED
        } else {
            CoreProposalResult.UNKNOWN
        }
        record(proposal.proposalId, binding, result)
        written
    }

    /**
     * Reports a permit call that returned no permit. This call started no
     * write. Returns true when an earlier write is already in the task book.
     */
    private suspend fun reportWithoutPermit(proposalId: String, binding: Binding, error: Exception?): Boolean {
        val receipt = hasReceipt(proposalId)
        val alreadyPermitted =
            (error as? CoreProposalException)?.reason == CoreProposalException.Reason.ALREADY_PERMITTED
        val result = when {
            receipt == true -> CoreProposalResult.SUCCEEDED
            // Another attempt holds the permit, so this one cannot confirm anything.
            receipt == null || alreadyPermitted -> CoreProposalResult.UNKNOWN
            else -> CoreProposalResult.FAILED
        }
        record(proposalId, binding, result)
        if (alreadyPermitted && receipt != true) throw IllegalStateException("The permit was already used.")
        return receipt == true
    }

    private suspend fun hasReceipt(proposalId: String): Boolean? = try {
        receiptExists(proposalId)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private suspend fun record(proposalId: String, binding: Binding, result: CoreProposalResult) {
        pending[proposalId] = Report(binding, result)
        try {
            core.recordResult(session, binding.coreId, binding.digest, result)
            // An unknown outcome stays, so that a receipt found later can settle it.
            if (result != CoreProposalResult.UNKNOWN) pending.remove(proposalId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: CoreProposalException) {
            // Core holds no permit, or already holds a definite result.
            if (error.reason == CoreProposalException.Reason.NOT_PERMITTED ||
                error.reason == CoreProposalException.Reason.RESULT_CONFLICT
            ) {
                pending.remove(proposalId)
            }
        } catch (_: Exception) {
            // Kept for retryPendingReports, for example after a clock moved backwards.
        }
    }

    companion object {
        /** Call once for each opened Core. */
        suspend fun open(
            core: TaskProposalCorePort,
            tasks: TaskRepository,
            writer: DurableTaskProposalApplyPort,
            receiptExists: suspend (proposalId: String) -> Boolean,
            clock: () -> Instant = Instant::now,
            random: (ByteArray) -> Unit = SecureRandom()::nextBytes,
        ) = CoreGatedTaskProposalRepository(
            core, core.openSession(), tasks, writer, receiptExists, clock, random,
        )
    }
}

package app.serea.android.assistant.taskproposal.core

import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.TaskProposalReviewSession
import app.serea.android.assistant.taskproposal.TaskProposalReviewStatus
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
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 * Nothing about an open proposal is stored on this side: what a proposal
 * showed and its random value are gone when the process ends. Core's list is
 * the only one, and it is settled before a new proposal is accepted:
 *
 * - not permitted: withdrawn, to be proposed again if it is still wanted;
 * - permitted, outcome unknown: succeeded if the write's receipt exists,
 *   otherwise failed, but only after "not written" is saved in the receipt's
 *   place. What cannot be read or saved stays unknown until the next start.
 *
 * "Failed" is never reported without that saved mark.
 */
internal class CoreGatedTaskProposalRepository private constructor(
    private val core: TaskProposalCorePort,
    private val session: String,
    private val tasks: TaskRepository,
    private val writer: DurableTaskProposalApplyPort,
    private val ledger: ProposalLedger,
    private val scope: CoroutineScope,
    private val clock: () -> Instant,
    private val random: (ByteArray) -> Unit,
) : TaskRepository by tasks, DurableTaskProposalApplyPort {
    private class Binding(val coreId: String, val salt: ByteArray, val digest: String) {
        var review: TaskProposalReviewSession? = null
    }

    private class Report(val coreId: String, val digest: String, val result: CoreProposalResult)

    private val mutex = Mutex()
    private val bindings = HashMap<String, Binding>()
    private val pending = LinkedHashMap<String, Report>()
    private var reconciled = false

    /** Whether what an earlier run left in Core has been settled. */
    val isReconciled: Boolean get() = reconciled

    /**
     * Records the proposal in Core and returns the existing single-use review
     * gate over this repository. Core is asked to approve only when that gate
     * receives the person's press of the approve control. When the review's
     * own time runs out, the proposal is withdrawn.
     */
    suspend fun review(proposal: TaskProposal): TaskProposalReviewSession {
        // Leftovers of an earlier run are settled before anything new is accepted.
        mutex.withLock { reconcile() }
        retryPendingReports()
        val binding = mutex.withLock {
            if (proposal.operation != TaskProposalOperation.CREATE) {
                throw InvalidTaskException("Only adding a task can be reviewed with Core.")
            }
            (proposal.validate() as? ProposalValidation.Invalid)?.let { throw InvalidTaskException(it.reason) }
            // Recovery rebuilds this id from Core's, so only one spelling is accepted.
            if (UUID.fromString(proposal.proposalId).toString() != proposal.proposalId) {
                throw InvalidTaskException("The proposal ID is not in its canonical form.")
            }
            val known = bindings[proposal.proposalId]
            val salt = known?.salt ?: newSalt(random)
            val binding = Binding(coreProposalId(proposal.proposalId), salt, contentDigest(proposal, salt))
            if (known != null && known.digest != binding.digest) throw TaskConflictException()
            // A withdrawn proposal is over; wanting it again takes a new one.
            if (core.propose(binding.coreId, binding.digest).state == CoreProposalState.WITHDRAWN) {
                throw TaskConflictException()
            }
            binding.also { bindings[proposal.proposalId] = it }
        }
        val review = TaskProposalReviewSession.prepare(proposal, this, clock)
        mutex.withLock { binding.review = review }
        scope.launch { endWhenExpired(proposal.proposalId, review) }
        return review
    }

    /** Tells Core about a review that ended without a write. */
    suspend fun finish(proposalId: String, result: TaskProposalReviewResult) = mutex.withLock {
        val binding = bindings[proposalId] ?: return@withLock
        when (result) {
            TaskProposalReviewResult.Declined -> quietly { core.deny(session, binding.coreId) }
            TaskProposalReviewResult.Expired,
            TaskProposalReviewResult.Rejected,
            TaskProposalReviewResult.Conflict,
            // An approval in progress settles itself. Core refuses after a permit.
            -> if (binding.review?.status != TaskProposalReviewStatus.EXECUTING) {
                quietly { core.withdraw(session, binding.coreId) }
            }
            else -> Unit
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
            val result = when (read(proposalId)) {
                LedgerEntry.WRITTEN -> CoreProposalResult.SUCCEEDED
                LedgerEntry.NOT_WRITTEN -> CoreProposalResult.FAILED
                LedgerEntry.NONE, null -> report.result
            }
            record(proposalId, report.coreId, report.digest, result)
        }
        pending.keys.toSet()
    }

    /** A proposal write needs a permit, so this unguarded path is closed. */
    override suspend fun createFromApprovedProposal(draft: TaskDraft, proposalId: String): Task =
        throw SecurityException("A Core-gated proposal is written only after a permit.")

    override suspend fun applyApprovedProposal(approval: ApprovedTaskProposal): Task? = mutex.withLock {
        val proposal = approval.proposal
        val proposalId = proposal.proposalId
        val binding = bindings[proposalId]
        // What is written must be what was shown and what Core was told.
        if (binding == null || contentDigest(proposal, binding.salt) != binding.digest) {
            throw InvalidTaskException("The proposal differs from the one that was reviewed.")
        }
        try {
            core.approve(session, binding.coreId, binding.digest)
        } catch (error: CancellationException) {
            withContext(NonCancellable) { quietly { core.withdraw(session, binding.coreId) } }
            throw error
        } catch (_: Exception) {
            quietly { core.withdraw(session, binding.coreId) }
            throw InvalidTaskException("Core did not record the approval.")
        }
        val permit = try {
            core.permit(session, binding.coreId, binding.digest)
        } catch (error: CancellationException) {
            withContext(NonCancellable) { endWithoutPermit(proposalId, binding, alreadyPermitted = false) }
            throw error
        } catch (error: Exception) {
            val alreadyPermitted =
                (error as? CoreProposalException)?.reason == CoreProposalException.Reason.ALREADY_PERMITTED
            if (endWithoutPermit(proposalId, binding, alreadyPermitted)) return@withLock null
            if (alreadyPermitted) throw IllegalStateException("The permit was already used.")
            throw InvalidTaskException("Core did not permit the write.")
        }
        if (permit.proposalId != binding.coreId || permit.contentDigest != binding.digest ||
            !clock().isBefore(Instant.ofEpochMilli(permit.expiresAtEpochMillis))
        ) {
            recordNotWritten(proposalId, binding.coreId, binding.digest)
            throw InvalidTaskException("The permit does not allow this write now.")
        }

        val written = try {
            writer.applyApprovedProposal(approval)
        } catch (error: CancellationException) {
            // The write may still commit, so it is not marked here.
            withContext(NonCancellable) {
                val result = when (read(proposalId)) {
                    LedgerEntry.WRITTEN -> CoreProposalResult.SUCCEEDED
                    LedgerEntry.NOT_WRITTEN -> CoreProposalResult.FAILED
                    LedgerEntry.NONE, null -> CoreProposalResult.UNKNOWN
                }
                record(proposalId, binding.coreId, binding.digest, result)
            }
            throw error
        } catch (error: Exception) {
            val entry = read(proposalId)
            // Validation precedes the transaction, and a conflict rolls it back.
            val refused = error is InvalidTaskException || error is TaskConflictException
            val result = if (entry == LedgerEntry.NONE && refused) {
                recordNotWritten(proposalId, binding.coreId, binding.digest)
            } else {
                when (entry) {
                    LedgerEntry.WRITTEN -> CoreProposalResult.SUCCEEDED
                    LedgerEntry.NOT_WRITTEN -> CoreProposalResult.FAILED
                    LedgerEntry.NONE, null -> CoreProposalResult.UNKNOWN
                }.also { record(proposalId, binding.coreId, binding.digest, it) }
            }
            if (result == CoreProposalResult.SUCCEEDED) return@withLock null
            throw error
        }
        val result = if (read(proposalId) == LedgerEntry.WRITTEN) {
            CoreProposalResult.SUCCEEDED
        } else {
            CoreProposalResult.UNKNOWN
        }
        record(proposalId, binding.coreId, binding.digest, result)
        written
    }

    /**
     * Ends a permit call that returned no permit, so this call starts no write.
     * Returns true when an earlier write is already in the task book.
     */
    private suspend fun endWithoutPermit(
        proposalId: String,
        binding: Binding,
        alreadyPermitted: Boolean,
    ): Boolean {
        if (read(proposalId) == LedgerEntry.WRITTEN) {
            record(proposalId, binding.coreId, binding.digest, CoreProposalResult.SUCCEEDED)
            return true
        }
        if (alreadyPermitted) {
            // Another attempt holds the permit, so this one cannot confirm anything.
            record(proposalId, binding.coreId, binding.digest, CoreProposalResult.UNKNOWN)
            return false
        }
        try {
            core.withdraw(session, binding.coreId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: CoreProposalException) {
            // The permit was issued and lost on the way back.
            if (error.reason == CoreProposalException.Reason.ALREADY_PERMITTED) {
                recordNotWritten(proposalId, binding.coreId, binding.digest)
            }
        } catch (_: Exception) {
            // Left for the next start.
        }
        return false
    }

    /** Settles, once per open, what an earlier run left in Core. It writes no task. */
    private suspend fun reconcile() {
        if (reconciled) return
        var after: String? = null
        do {
            val page = core.unfinished(session, after, RECONCILE_PAGE)
            page.forEach { settle(it) }
            after = page.lastOrNull()?.proposalId
        } while (page.size == RECONCILE_PAGE)
        reconciled = true
    }

    private suspend fun settle(left: CoreUnfinishedProposal) {
        if (left.result == null) {
            // What it showed is gone with the process that showed it.
            quietly { core.withdraw(session, left.proposalId) }
            return
        }
        val digest = left.contentDigest ?: return
        val proposalId = androidProposalId(left.proposalId) ?: return
        when (read(proposalId)) {
            LedgerEntry.WRITTEN ->
                record(proposalId, left.proposalId, digest, CoreProposalResult.SUCCEEDED)
            LedgerEntry.NOT_WRITTEN ->
                record(proposalId, left.proposalId, digest, CoreProposalResult.FAILED)
            LedgerEntry.NONE -> recordNotWritten(proposalId, left.proposalId, digest)
            null -> Unit
        }
    }

    private suspend fun endWhenExpired(proposalId: String, review: TaskProposalReviewSession) {
        while (review.status == TaskProposalReviewStatus.READY) {
            delay(EXPIRY_POLL_MILLIS)
            review.expireIfNeeded()
        }
        if (review.status != TaskProposalReviewStatus.EXPIRED) return
        // A newer review of the same proposal keeps it open.
        if (mutex.withLock { bindings[proposalId]?.review !== review }) return
        finish(proposalId, TaskProposalReviewResult.Expired)
    }

    /**
     * Saves "not written" first and reports a failure only when that holds. A
     * write that got there first is reported as success instead.
     */
    private suspend fun recordNotWritten(
        proposalId: String,
        coreId: String,
        digest: String,
    ): CoreProposalResult {
        val entry = try {
            ledger.markNotWritten(proposalId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        val result = when (entry) {
            LedgerEntry.NOT_WRITTEN -> CoreProposalResult.FAILED
            LedgerEntry.WRITTEN -> CoreProposalResult.SUCCEEDED
            LedgerEntry.NONE, null -> CoreProposalResult.UNKNOWN
        }
        record(proposalId, coreId, digest, result)
        return result
    }

    /** Null when the task book cannot be read. */
    private suspend fun read(proposalId: String): LedgerEntry? = try {
        ledger.read(proposalId)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private suspend fun record(proposalId: String, coreId: String, digest: String, result: CoreProposalResult) {
        pending[proposalId] = Report(coreId, digest, result)
        try {
            core.recordResult(session, coreId, digest, result)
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

    /** For calls whose failure leaves the proposal to the next start. */
    private suspend fun quietly(call: suspend () -> Unit) {
        try {
            call()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val RECONCILE_PAGE = 64
        private const val EXPIRY_POLL_MILLIS = 1_000L

        /**
         * Call once for each opened Core. It settles what an earlier run left;
         * if Core cannot list that yet, [review] retries and accepts nothing new
         * until it succeeds. [scope] watches open reviews for expiry.
         */
        suspend fun open(
            core: TaskProposalCorePort,
            tasks: TaskRepository,
            writer: DurableTaskProposalApplyPort,
            ledger: ProposalLedger,
            scope: CoroutineScope,
            clock: () -> Instant = Instant::now,
            random: (ByteArray) -> Unit = SecureRandom()::nextBytes,
        ): CoreGatedTaskProposalRepository {
            val gate = CoreGatedTaskProposalRepository(
                core, core.openSession(), tasks, writer, ledger, scope, clock, random,
            )
            gate.mutex.withLock { gate.quietly { gate.reconcile() } }
            return gate
        }
    }
}

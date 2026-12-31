package app.serea.android.assistant.taskproposal.core

import app.serea.android.tasks.TaskProposalOperation

/*
 * The boundary to Rust Core: add, complete or change one task of the task book.
 *
 * Only a proposal id, the operation, a salted content digest, the state, expiry
 * instants, the idempotency key and the result cross it. Titles, descriptions,
 * due dates, task ids and revisions never do.
 *
 * This source directory is compiled only by unit tests and by the Embedded Core
 * validation build, so normal builds do not contain it.
 */

/** WITHDRAWN was ended by this app before any permit; nobody denied it. */
internal enum class CoreProposalState { PENDING, APPROVED, DENIED, EXPIRED, WITHDRAWN }

/** FAILED means the device confirmed that it wrote nothing. */
internal enum class CoreProposalResult { SUCCEEDED, FAILED, UNKNOWN }

internal data class CoreProposalStatus(
    val state: CoreProposalState,
    val expiresAtEpochMillis: Long,
    val result: CoreProposalResult?,
)

/**
 * What a call names again: Core refuses another operation or content than the
 * proposed one.
 */
internal data class CoreClaim(
    val proposalId: String,
    val operation: TaskProposalOperation,
    val contentDigest: String,
)

/**
 * One proposal Core still holds as open. [result] is null before a permit.
 * [operation] and [contentDigest] are null when it was cut off before they
 * were stored.
 */
internal data class CoreUnfinishedProposal(
    val proposalId: String,
    val operation: TaskProposalOperation?,
    val contentDigest: String?,
    val state: CoreProposalState,
    val expiresAtEpochMillis: Long,
    val result: CoreProposalResult?,
)

internal data class CoreProposalPermit(
    val claim: CoreClaim,
    val idempotencyKey: String,
    val expiresAtEpochMillis: Long,
)

internal class CoreProposalException(val reason: Reason) : Exception("Core proposal call failed: ${reason.name}") {
    enum class Reason {
        NOT_AUTHENTICATED,
        DIGEST_MISMATCH,
        ALREADY_DECIDED,
        TOO_LATE_TO_APPROVE,
        EXPIRED,
        ALREADY_PERMITTED,
        NOT_PERMITTED,
        RESULT_CONFLICT,
        WITHDRAWN,
        REFUSED,
        UNAVAILABLE,
    }
}

internal interface TaskProposalCorePort {
    /** Issues the session value of the open Core. Core answers this once per open. */
    suspend fun openSession(): String
    suspend fun propose(claim: CoreClaim): CoreProposalStatus
    suspend fun status(proposalId: String): CoreProposalStatus?
    suspend fun approve(session: String, claim: CoreClaim): CoreProposalStatus
    suspend fun deny(session: String, proposalId: String): CoreProposalStatus
    suspend fun expire(proposalId: String): CoreProposalStatus
    suspend fun permit(session: String, claim: CoreClaim): CoreProposalPermit
    suspend fun recordResult(session: String, claim: CoreClaim, result: CoreProposalResult): CoreProposalStatus

    /** Ends a proposal that was never permitted. Core refuses after a permit. */
    suspend fun withdraw(session: String, proposalId: String): CoreProposalStatus

    /** At most [limit] open proposals in proposal-id order, after [after]. */
    suspend fun unfinished(session: String, after: String?, limit: Int): List<CoreUnfinishedProposal>
}

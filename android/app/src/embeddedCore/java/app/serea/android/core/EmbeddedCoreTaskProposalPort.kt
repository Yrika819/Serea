package app.serea.android.core

import app.serea.android.assistant.taskproposal.core.CoreClaim
import app.serea.android.assistant.taskproposal.core.CoreProposalException
import app.serea.android.assistant.taskproposal.core.CoreProposalPermit
import app.serea.android.assistant.taskproposal.core.CoreProposalResult
import app.serea.android.assistant.taskproposal.core.CoreProposalState
import app.serea.android.assistant.taskproposal.core.CoreProposalStatus
import app.serea.android.assistant.taskproposal.core.CoreUnfinishedProposal
import app.serea.android.assistant.taskproposal.core.TaskProposalCorePort
import app.serea.android.tasks.TaskProposalOperation
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.serea_android_bridge.TaskProposalBridgeException
import uniffi.serea_android_bridge.TaskProposalBridgeOperation
import uniffi.serea_android_bridge.TaskProposalBridgeResult
import uniffi.serea_android_bridge.TaskProposalBridgeState
import uniffi.serea_android_bridge.TaskProposalBridgeStatus
import uniffi.serea_android_bridge.taskProposalApprove
import uniffi.serea_android_bridge.taskProposalDeny
import uniffi.serea_android_bridge.taskProposalExpire
import uniffi.serea_android_bridge.taskProposalOpen
import uniffi.serea_android_bridge.taskProposalPermit
import uniffi.serea_android_bridge.taskProposalPropose
import uniffi.serea_android_bridge.taskProposalRecordResult
import uniffi.serea_android_bridge.taskProposalStatus
import uniffi.serea_android_bridge.taskProposalUnfinished
import uniffi.serea_android_bridge.taskProposalWithdraw

/** The task-proposal functions of one opened synthetic Core. Validation build only. */
internal class EmbeddedCoreTaskProposalPort(private val handle: ULong) : TaskProposalCorePort {
    override suspend fun openSession(): String = call { taskProposalOpen(handle) }

    override suspend fun propose(claim: CoreClaim) = call {
        taskProposalPropose(handle, claim.proposalId, claim.operation.toBridge(), claim.contentDigest).toStatus()
    }

    override suspend fun status(proposalId: String) = call {
        taskProposalStatus(handle, proposalId)?.toStatus()
    }

    override suspend fun approve(session: String, claim: CoreClaim) = call {
        taskProposalApprove(handle, session, claim.proposalId, claim.operation.toBridge(), claim.contentDigest)
            .toStatus()
    }

    override suspend fun deny(session: String, proposalId: String) = call {
        taskProposalDeny(handle, session, proposalId).toStatus()
    }

    override suspend fun expire(proposalId: String) = call {
        taskProposalExpire(handle, proposalId).toStatus()
    }

    override suspend fun permit(session: String, claim: CoreClaim) = call {
        val permit = taskProposalPermit(
            handle, session, claim.proposalId, claim.operation.toBridge(), claim.contentDigest,
        )
        CoreProposalPermit(
            CoreClaim(permit.proposalId, permit.operation.toOperation(), permit.contentDigest),
            permit.idempotencyKey,
            permit.expiresAtMs,
        )
    }

    override suspend fun recordResult(session: String, claim: CoreClaim, result: CoreProposalResult) = call {
        val reported = when (result) {
            CoreProposalResult.SUCCEEDED -> TaskProposalBridgeResult.SUCCEEDED
            CoreProposalResult.FAILED -> TaskProposalBridgeResult.FAILED
            CoreProposalResult.UNKNOWN -> TaskProposalBridgeResult.UNKNOWN
        }
        taskProposalRecordResult(
            handle, session, claim.proposalId, claim.operation.toBridge(), claim.contentDigest, reported,
        ).toStatus()
    }

    override suspend fun withdraw(session: String, proposalId: String) = call {
        taskProposalWithdraw(handle, session, proposalId).toStatus()
    }

    override suspend fun unfinished(session: String, after: String?, limit: Int) = call {
        taskProposalUnfinished(handle, session, after, limit.toUShort()).map {
            CoreUnfinishedProposal(
                it.proposalId,
                it.operation?.toOperation(),
                it.contentDigest,
                it.state.toState(),
                it.expiresAtMs,
                it.result?.toResult(),
            )
        }
    }

    private suspend fun <T> call(block: () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: CoreProposalException) {
            throw error
        } catch (error: TaskProposalBridgeException) {
            throw CoreProposalException(reasonOf(error))
        } catch (_: Exception) {
            throw CoreProposalException(CoreProposalException.Reason.UNAVAILABLE)
        } catch (_: LinkageError) {
            throw CoreProposalException(CoreProposalException.Reason.UNAVAILABLE)
        }
    }

    private fun reasonOf(error: TaskProposalBridgeException) = when (error) {
        is TaskProposalBridgeException.NotAuthenticated -> CoreProposalException.Reason.NOT_AUTHENTICATED
        is TaskProposalBridgeException.DigestMismatch -> CoreProposalException.Reason.DIGEST_MISMATCH
        is TaskProposalBridgeException.AlreadyDecided -> CoreProposalException.Reason.ALREADY_DECIDED
        is TaskProposalBridgeException.TooLateToApprove -> CoreProposalException.Reason.TOO_LATE_TO_APPROVE
        is TaskProposalBridgeException.Expired -> CoreProposalException.Reason.EXPIRED
        is TaskProposalBridgeException.AlreadyPermitted -> CoreProposalException.Reason.ALREADY_PERMITTED
        is TaskProposalBridgeException.NotPermitted -> CoreProposalException.Reason.NOT_PERMITTED
        is TaskProposalBridgeException.ResultConflict -> CoreProposalException.Reason.RESULT_CONFLICT
        is TaskProposalBridgeException.Withdrawn -> CoreProposalException.Reason.WITHDRAWN
        is TaskProposalBridgeException.Unavailable,
        is TaskProposalBridgeException.InvalidHandle,
        -> CoreProposalException.Reason.UNAVAILABLE
        else -> CoreProposalException.Reason.REFUSED
    }

    private fun TaskProposalOperation.toBridge() = when (this) {
        TaskProposalOperation.CREATE -> TaskProposalBridgeOperation.ADD_TASK
        TaskProposalOperation.COMPLETE -> TaskProposalBridgeOperation.COMPLETE_TASK
        TaskProposalOperation.UPDATE -> TaskProposalBridgeOperation.UPDATE_TASK
        TaskProposalOperation.DELETE -> throw CoreProposalException(CoreProposalException.Reason.REFUSED)
    }

    private fun TaskProposalBridgeOperation.toOperation() = when (this) {
        TaskProposalBridgeOperation.ADD_TASK -> TaskProposalOperation.CREATE
        TaskProposalBridgeOperation.COMPLETE_TASK -> TaskProposalOperation.COMPLETE
        TaskProposalBridgeOperation.UPDATE_TASK -> TaskProposalOperation.UPDATE
    }

    private fun TaskProposalBridgeStatus.toStatus() = CoreProposalStatus(
        state = state.toState(),
        expiresAtEpochMillis = expiresAtMs,
        result = result?.toResult(),
    )

    private fun TaskProposalBridgeState.toState() = when (this) {
        TaskProposalBridgeState.PENDING -> CoreProposalState.PENDING
        TaskProposalBridgeState.APPROVED -> CoreProposalState.APPROVED
        TaskProposalBridgeState.DENIED -> CoreProposalState.DENIED
        TaskProposalBridgeState.EXPIRED -> CoreProposalState.EXPIRED
        TaskProposalBridgeState.WITHDRAWN -> CoreProposalState.WITHDRAWN
    }

    private fun TaskProposalBridgeResult.toResult() = when (this) {
        TaskProposalBridgeResult.SUCCEEDED -> CoreProposalResult.SUCCEEDED
        TaskProposalBridgeResult.FAILED -> CoreProposalResult.FAILED
        TaskProposalBridgeResult.UNKNOWN -> CoreProposalResult.UNKNOWN
    }
}

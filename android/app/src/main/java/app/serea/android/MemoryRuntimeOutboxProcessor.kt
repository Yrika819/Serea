package app.serea.android

import kotlinx.coroutines.CancellationException

/** Short-lived owner authorization returned by a host authenticator after checking operation scope. */
internal class MemoryRuntimeCapability private constructor(
    val operationId: String,
    private val ownerBinding: String,
    private val sourceGeneration: Long,
    private val identityDigest: String,
    private val lineageDigest: String,
    private val expiresAtMs: Long,
    private val opaqueToken: String,
) {
    internal fun isBoundTo(row: MemoryRuntimeOutboxRow, nowMs: Long): Boolean =
        row.isValid() && expiresAtMs > nowMs && opaqueToken.isNotBlank() &&
            operationId == row.operationId && ownerBinding == row.ownerBinding &&
            sourceGeneration == row.sourceGeneration && identityDigest == row.identityDigest &&
            lineageDigest == row.lineageDigest

    override fun toString(): String = "MemoryRuntimeCapability([REDACTED])"

    companion object {
        /** Only the authenticated host adapter should issue a capability. */
        internal fun issue(
            row: MemoryRuntimeOutboxRow,
            expiresAtMs: Long,
            opaqueToken: String,
        ): MemoryRuntimeCapability = MemoryRuntimeCapability(
            row.operationId, row.ownerBinding, row.sourceGeneration, row.identityDigest,
            row.lineageDigest, expiresAtMs, opaqueToken,
        )
    }
}

/** Explicit testable wall-time source for capability/lease checks. */
internal fun interface MemoryRuntimeClock {
    fun nowMs(): Long
}

/** Owner authentication is explicit and happens after a durable operation is claimed. */
internal fun interface MemoryRuntimeOwnerAuthenticator {
    suspend fun authorize(row: MemoryRuntimeOutboxRow): MemoryRuntimeCapability?
}

/** Content-free receipt returned after the embedded Core API durably applies the operation. */
internal data class MemoryRuntimeReceipt(
    val operationId: String,
    val ownerBinding: String,
    val sourceGeneration: Long,
    val identityDigest: String,
    val lineageDigest: String,
) {
    internal fun matches(row: MemoryRuntimeOutboxRow): Boolean =
        operationId == row.operationId && ownerBinding == row.ownerBinding &&
            sourceGeneration == row.sourceGeneration && identityDigest == row.identityDigest &&
            lineageDigest == row.lineageDigest

    override fun toString(): String = "MemoryRuntimeReceipt([REDACTED])"

    companion object {
        internal fun forRow(row: MemoryRuntimeOutboxRow) = MemoryRuntimeReceipt(
            row.operationId, row.ownerBinding, row.sourceGeneration, row.identityDigest, row.lineageDigest,
        )
    }
}

internal sealed interface MemoryRuntimeCoreResult {
    data class Applied(val receipt: MemoryRuntimeReceipt) : MemoryRuntimeCoreResult
    data class RetryAt(val nextAttemptAtMs: Long) : MemoryRuntimeCoreResult
    data object Denied : MemoryRuntimeCoreResult
}

/** Embedded Core only; this port has no Cloud/network dispatch method. */
internal fun interface MemoryRuntimeCorePort {
    suspend fun apply(row: MemoryRuntimeOutboxRow, capability: MemoryRuntimeCapability): MemoryRuntimeCoreResult
}

/** Minimal durable-operation storage seam, implemented by Room and deterministic fakes. */
internal interface MemoryRuntimeOutboxStore {
    suspend fun get(operationId: String): MemoryRuntimeOutboxRow?
    suspend fun claim(operationId: String, nowMs: Long, leaseToken: String, leaseUntilMs: Long): MemoryRuntimeOutboxRow?
    suspend fun acknowledge(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean
    suspend fun retry(row: MemoryRuntimeOutboxRow, leaseToken: String, nextAttemptAtMs: Long): Boolean
    suspend fun revoke(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean
}

internal class RoomMemoryRuntimeOutboxStore(private val dao: HistoryDao) : MemoryRuntimeOutboxStore {
    override suspend fun get(operationId: String) = dao.memoryRuntimeOperation(operationId)
    override suspend fun claim(operationId: String, nowMs: Long, leaseToken: String, leaseUntilMs: Long) =
        dao.claimMemoryRuntimeOperation(operationId, nowMs, leaseToken, leaseUntilMs)

    override suspend fun acknowledge(row: MemoryRuntimeOutboxRow, leaseToken: String) =
        dao.acknowledgeMemoryRuntimeOperation(
            row.operationId, leaseToken, row.identityDigest, row.lineageDigest,
            row.sourceGeneration, row.contractVersion,
        )

    override suspend fun retry(row: MemoryRuntimeOutboxRow, leaseToken: String, nextAttemptAtMs: Long) =
        dao.retryMemoryRuntimeOperation(row.operationId, leaseToken, nextAttemptAtMs)

    override suspend fun revoke(row: MemoryRuntimeOutboxRow, leaseToken: String) =
        dao.revokeMemoryRuntimeOperation(row.operationId, leaseToken)
}

internal enum class MemoryRuntimeProcessingOutcome {
    ACKNOWLEDGED,
    RETRY_SCHEDULED,
    REVOKED,
    NOT_FOUND,
    NOT_CLAIMED,
    INVALID_REQUEST,
    INVALID_ROW,
    OUTCOME_UNKNOWN,
}

/**
 * Processes one content-free operation identity. Authorization precedes Core dispatch;
 * acknowledgements are fenced by the exact Room lease and a matching durable receipt.
 */
internal class MemoryRuntimeOutboxProcessor(
    private val store: MemoryRuntimeOutboxStore,
    private val ownerAuthenticator: MemoryRuntimeOwnerAuthenticator,
    private val core: MemoryRuntimeCorePort,
    private val clock: MemoryRuntimeClock,
) {
    suspend fun process(
        operationId: String,
        nowMs: Long,
        leaseToken: String,
        leaseUntilMs: Long,
        fallbackRetryAtMs: Long = leaseUntilMs,
    ): MemoryRuntimeProcessingOutcome {
        val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        if (!idPattern.matches(operationId) || !idPattern.matches(leaseToken) ||
            nowMs < 0 || leaseUntilMs <= nowMs || fallbackRetryAtMs <= nowMs
        ) return MemoryRuntimeProcessingOutcome.INVALID_REQUEST

        val queued = store.get(operationId) ?: return MemoryRuntimeProcessingOutcome.NOT_FOUND
        if (!queued.isValid() || queued.operationId != operationId) return MemoryRuntimeProcessingOutcome.INVALID_ROW
        val row = store.claim(operationId, nowMs, leaseToken, leaseUntilMs)
            ?: return MemoryRuntimeProcessingOutcome.NOT_CLAIMED
        if (!row.isValid() || row.operationId != operationId || row.state != "CLAIMED" ||
            row.leaseToken != leaseToken || row.leaseUntilMs != leaseUntilMs
        ) return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN

        val capability = try {
            ownerAuthenticator.authorize(row)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return scheduleRetry(row, leaseToken, fallbackRetryAtMs, nowMs)
        }
        val authorizationTimeMs = clock.nowMs()
        if (authorizationTimeMs < nowMs || authorizationTimeMs >= leaseUntilMs ||
            capability == null || !capability.isBoundTo(row, authorizationTimeMs)
        ) {
            return revoke(row, leaseToken)
        }

        val result = try {
            core.apply(row, capability)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return scheduleRetry(row, leaseToken, fallbackRetryAtMs, nowMs)
        }
        return when (result) {
            is MemoryRuntimeCoreResult.Applied ->
                if (result.receipt.matches(row)) {
                    if (store.acknowledge(row, leaseToken)) MemoryRuntimeProcessingOutcome.ACKNOWLEDGED
                    else MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
                } else {
                    // Core may have committed before returning a mismatched receipt; preserve the
                    // lease for explicit outcome recovery rather than declaring the operation revoked.
                    MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
                }
            is MemoryRuntimeCoreResult.RetryAt ->
                scheduleRetry(row, leaseToken, result.nextAttemptAtMs, nowMs)
            MemoryRuntimeCoreResult.Denied -> revoke(row, leaseToken)
        }
    }

    private suspend fun scheduleRetry(
        row: MemoryRuntimeOutboxRow,
        leaseToken: String,
        nextAttemptAtMs: Long,
        nowMs: Long,
    ): MemoryRuntimeProcessingOutcome {
        if (nextAttemptAtMs <= nowMs) return revoke(row, leaseToken)
        return if (store.retry(row, leaseToken, nextAttemptAtMs)) {
            MemoryRuntimeProcessingOutcome.RETRY_SCHEDULED
        } else {
            MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        }
    }

    private suspend fun revoke(
        row: MemoryRuntimeOutboxRow,
        leaseToken: String,
    ): MemoryRuntimeProcessingOutcome = if (store.revoke(row, leaseToken)) {
        MemoryRuntimeProcessingOutcome.REVOKED
    } else {
        MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
    }
}

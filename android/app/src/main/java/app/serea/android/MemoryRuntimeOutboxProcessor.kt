package app.serea.android

import kotlinx.coroutines.CancellationException

/** Short-lived owner authorization returned by a host authenticator after checking operation scope. */
internal class MemoryRuntimeCapability private constructor(
    val operationId: String,
    private val ownerBinding: String,
    private val sourceGeneration: Long,
    private val coreOwnerGeneration: Long,
    private val identityDigest: String,
    private val lineageDigest: String,
    private val expiresAtMs: Long,
    private val opaqueToken: String,
    private val leaseToken: String,
    private val leaseBootIdentity: String,
    private val leaseStartedElapsedMs: Long,
    private val leaseUntilElapsedMs: Long,
) {
    private var consumed = false

    @Synchronized
    internal fun isLeaseWindowOpen(sample: MemoryRuntimeClockSample): Boolean =
        sample.isValid() && sample.bootIdentity == leaseBootIdentity &&
            sample.elapsedRealtimeMs >= leaseStartedElapsedMs && sample.elapsedRealtimeMs < leaseUntilElapsedMs

    internal fun isExpiredAt(sample: MemoryRuntimeClockSample): Boolean =
        !sample.isValid() || expiresAtMs <= sample.wallTimeMs

    internal fun isBoundTo(row: MemoryRuntimeOutboxRow, sample: MemoryRuntimeClockSample): Boolean =
        !consumed && row.isValid() && isLeaseWindowOpen(sample) && !isExpiredAt(sample) &&
            opaqueToken.isNotBlank() && operationId == row.operationId && ownerBinding == row.ownerBinding &&
            sourceGeneration == row.sourceGeneration && coreOwnerGeneration == row.coreOwnerGeneration &&
            identityDigest == row.identityDigest && lineageDigest == row.lineageDigest &&
            leaseToken == row.leaseToken && leaseBootIdentity == row.leaseBootIdentity &&
            leaseStartedElapsedMs == row.leaseStartedElapsedMs &&
            leaseUntilElapsedMs == row.leaseUntilElapsedMs

    /** Transfer the opaque synthetic/host grant once, and only for this exact claimed row. */
    @Synchronized
    internal fun consumeForCore(row: MemoryRuntimeOutboxRow, sample: MemoryRuntimeClockSample): String? {
        if (!isBoundTo(row, sample)) return null
        consumed = true
        return opaqueToken
    }

    override fun toString(): String = "MemoryRuntimeCapability([REDACTED])"

    companion object {
        /** Only the authenticated host adapter should issue a capability. */
        internal fun issue(
            row: MemoryRuntimeOutboxRow,
            expiresAtMs: Long,
            opaqueToken: String,
        ): MemoryRuntimeCapability {
            require(row.state == "CLAIMED" && row.isValid())
            require(expiresAtMs >= 0 && opaqueToken.isNotBlank())
            return MemoryRuntimeCapability(
                row.operationId, row.ownerBinding, row.sourceGeneration, row.coreOwnerGeneration,
                row.identityDigest, row.lineageDigest, expiresAtMs, opaqueToken,
                requireNotNull(row.leaseToken), requireNotNull(row.leaseBootIdentity),
                requireNotNull(row.leaseStartedElapsedMs), requireNotNull(row.leaseUntilElapsedMs),
            )
        }
    }
}

/** Wall and monotonic observations are paired with an identity that remains stable for one boot. */
internal data class MemoryRuntimeClockSample(
    val wallTimeMs: Long,
    val bootIdentity: String?,
    val elapsedRealtimeMs: Long,
) {
    fun isValid(): Boolean = wallTimeMs >= 0 && elapsedRealtimeMs >= 0 &&
        bootIdentity?.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")) == true

    override fun toString(): String =
        "MemoryRuntimeClockSample(wallTimeMs=$wallTimeMs, bootIdentity=[REDACTED], elapsedRealtimeMs=$elapsedRealtimeMs)"
}

/** Testable clock seam; production synthetic integration overrides the boot and elapsed observations. */
internal fun interface MemoryRuntimeClock {
    fun nowMs(): Long

    fun sample(): MemoryRuntimeClockSample {
        val now = nowMs()
        return MemoryRuntimeClockSample(now, TEST_BOOT_IDENTITY, now)
    }

    companion object {
        const val TEST_BOOT_IDENTITY = "synthetic-test-boot"
    }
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
    val coreOwnerGeneration: Long,
    val identityDigest: String,
    val lineageDigest: String,
) {
    internal fun matches(row: MemoryRuntimeOutboxRow): Boolean =
        operationId == row.operationId && ownerBinding == row.ownerBinding &&
            sourceGeneration == row.sourceGeneration && coreOwnerGeneration == row.coreOwnerGeneration &&
            identityDigest == row.identityDigest && lineageDigest == row.lineageDigest

    override fun toString(): String = "MemoryRuntimeReceipt([REDACTED])"

    companion object {
        internal fun forRow(row: MemoryRuntimeOutboxRow) = MemoryRuntimeReceipt(
            row.operationId, row.ownerBinding, row.sourceGeneration, row.coreOwnerGeneration,
            row.identityDigest, row.lineageDigest,
        )
    }
}

internal sealed interface MemoryRuntimeCoreResult {
    data class Applied(val receipt: MemoryRuntimeReceipt) : MemoryRuntimeCoreResult
    data class RetryAt(val nextAttemptAtMs: Long) : MemoryRuntimeCoreResult
    data object Denied : MemoryRuntimeCoreResult
    /** A time/boot fence expired before FFI; leave the Room claim for safe lease recovery. */
    data object LeaseExpired : MemoryRuntimeCoreResult
}

/** Embedded Core only; implementations must consume the capability exactly once before FFI dispatch. */
internal fun interface MemoryRuntimeCorePort {
    suspend fun apply(row: MemoryRuntimeOutboxRow, capability: MemoryRuntimeCapability): MemoryRuntimeCoreResult
}

/** Minimal durable-operation storage seam, implemented by Room and deterministic fakes. */
internal interface MemoryRuntimeOutboxStore {
    suspend fun get(operationId: String): MemoryRuntimeOutboxRow?
    suspend fun pending(sample: MemoryRuntimeClockSample, limit: Int): List<MemoryRuntimeOutboxRow> = emptyList()
    suspend fun claim(
        operationId: String,
        sample: MemoryRuntimeClockSample,
        leaseToken: String,
        leaseUntilMs: Long,
        leaseStartedElapsedMs: Long,
        leaseUntilElapsedMs: Long,
    ): MemoryRuntimeOutboxRow?
    suspend fun acknowledge(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean
    suspend fun retry(row: MemoryRuntimeOutboxRow, leaseToken: String, nextAttemptAtMs: Long): Boolean
    suspend fun revoke(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean
}

internal class RoomMemoryRuntimeOutboxStore(private val dao: HistoryDao) : MemoryRuntimeOutboxStore {
    override suspend fun get(operationId: String) = dao.memoryRuntimeOperation(operationId)
    override suspend fun pending(sample: MemoryRuntimeClockSample, limit: Int) =
        dao.dueMemoryRuntimeOperations(sample.wallTimeMs, requireNotNull(sample.bootIdentity), sample.elapsedRealtimeMs, limit)
    override suspend fun claim(
        operationId: String,
        sample: MemoryRuntimeClockSample,
        leaseToken: String,
        leaseUntilMs: Long,
        leaseStartedElapsedMs: Long,
        leaseUntilElapsedMs: Long,
    ) = dao.claimMemoryRuntimeOperation(
        operationId, sample.wallTimeMs, requireNotNull(sample.bootIdentity), sample.elapsedRealtimeMs,
        leaseToken, leaseUntilMs, leaseStartedElapsedMs, leaseUntilElapsedMs,
    )

    override suspend fun acknowledge(row: MemoryRuntimeOutboxRow, leaseToken: String) =
        dao.acknowledgeMemoryRuntimeOperation(
            row.operationId, leaseToken, row.identityDigest, row.lineageDigest,
            row.sourceGeneration, row.coreOwnerGeneration, row.contractVersion,
        )

    override suspend fun retry(row: MemoryRuntimeOutboxRow, leaseToken: String, nextAttemptAtMs: Long) =
        dao.retryMemoryRuntimeOperation(row.operationId, leaseToken, nextAttemptAtMs)

    override suspend fun revoke(row: MemoryRuntimeOutboxRow, leaseToken: String) =
        dao.revokeMemoryRuntimeOperation(row.operationId, leaseToken)
}

internal data class MemoryRuntimeOutboxWorkerReport(
    val enumerated: Int,
    val outcomes: List<MemoryRuntimeProcessingOutcome>,
    val discoveryFailed: Boolean = false,
    val invalidClock: Boolean = false,
)

internal fun interface MemoryRuntimeOutboxWorkPort {
    suspend fun processDue(): MemoryRuntimeOutboxWorkerReport
}

internal class MemoryRuntimeOutboxWorker(
    private val store: MemoryRuntimeOutboxStore,
    private val processor: MemoryRuntimeOutboxProcessor,
    private val clock: MemoryRuntimeClock,
    private val leaseDurationMs: Long,
    private val maxBatchSize: Int,
    private val leaseTokenFactory: (Int) -> String = { java.util.UUID.randomUUID().toString() },
) {
    init {
        require(leaseDurationMs in 1..MAX_LEASE_DURATION_MS)
        require(maxBatchSize in 1..MAX_BATCH_SIZE)
    }

    /** Content-free bounded scan; a missed wake can be replayed from the durable Room queue. */
    suspend fun processDue(): MemoryRuntimeOutboxWorkerReport {
        val sample = try {
            clock.sample()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return MemoryRuntimeOutboxWorkerReport(0, emptyList(), invalidClock = true)
        }
        val leaseUntilMs = runCatching { Math.addExact(sample.wallTimeMs, leaseDurationMs) }.getOrNull()
        val leaseUntilElapsedMs = runCatching { Math.addExact(sample.elapsedRealtimeMs, leaseDurationMs) }.getOrNull()
        if (!sample.isValid() || leaseUntilMs == null || leaseUntilElapsedMs == null) {
            return MemoryRuntimeOutboxWorkerReport(0, emptyList(), invalidClock = true)
        }
        val due = try {
            store.pending(sample, maxBatchSize)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return MemoryRuntimeOutboxWorkerReport(0, emptyList(), discoveryFailed = true)
        }
        if (due.size > maxBatchSize) {
            return MemoryRuntimeOutboxWorkerReport(0, emptyList(), discoveryFailed = true)
        }
        val outcomes = due.mapIndexed { index, row ->
            val leaseToken = try {
                leaseTokenFactory(index)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@mapIndexed MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
            }
            try {
                processor.process(
                    operationId = row.operationId,
                    nowMs = sample.wallTimeMs,
                    leaseToken = leaseToken,
                    leaseUntilMs = leaseUntilMs,
                    fallbackRetryAtMs = leaseUntilMs,
                    leaseSample = sample,
                    leaseUntilElapsedMs = leaseUntilElapsedMs,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
            }
        }
        return MemoryRuntimeOutboxWorkerReport(due.size, outcomes)
    }

    private companion object {
        const val MAX_BATCH_SIZE = 32
        const val MAX_LEASE_DURATION_MS = 5 * 60 * 1000L
    }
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
        leaseSample: MemoryRuntimeClockSample = clock.sample(),
        leaseUntilElapsedMs: Long? = null,
    ): MemoryRuntimeProcessingOutcome {
        val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        val leaseDurationMs = leaseUntilMs - nowMs
        val leaseDeadline = leaseUntilElapsedMs ?: runCatching {
            Math.addExact(leaseSample.elapsedRealtimeMs, leaseDurationMs)
        }.getOrNull()
        if (!idPattern.matches(operationId) || !idPattern.matches(leaseToken) ||
            !leaseSample.isValid() || leaseSample.wallTimeMs != nowMs || nowMs < 0 || leaseUntilMs <= nowMs ||
            fallbackRetryAtMs <= nowMs || leaseDurationMs <= 0 || leaseDeadline == null ||
            leaseDeadline <= leaseSample.elapsedRealtimeMs
        ) return MemoryRuntimeProcessingOutcome.INVALID_REQUEST

        val queued = store.get(operationId) ?: return MemoryRuntimeProcessingOutcome.NOT_FOUND
        if (!queued.isValid() || queued.operationId != operationId) return MemoryRuntimeProcessingOutcome.INVALID_ROW
        val row = store.claim(
            operationId, leaseSample, leaseToken, leaseUntilMs,
            leaseSample.elapsedRealtimeMs, leaseDeadline,
        )
            ?: return MemoryRuntimeProcessingOutcome.NOT_CLAIMED
        if (!row.isValid() || row.operationId != operationId || row.state != "CLAIMED" ||
            row.leaseToken != leaseToken || row.leaseUntilMs != leaseUntilMs ||
            row.leaseBootIdentity != leaseSample.bootIdentity ||
            row.leaseStartedElapsedMs != leaseSample.elapsedRealtimeMs || row.leaseUntilElapsedMs != leaseDeadline
        ) return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN

        val capability = try {
            ownerAuthenticator.authorize(row)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return scheduleRetry(row, leaseToken, fallbackRetryAtMs, nowMs)
        }
        val authorizationSample = try {
            clock.sample()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        }
        if (!leaseIsCurrent(leaseSample, authorizationSample, leaseDeadline)) {
            return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        }
        if (capability == null) return revoke(row, leaseToken)
        if (capability.isExpiredAt(authorizationSample)) return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        if (!capability.isBoundTo(row, authorizationSample)) return revoke(row, leaseToken)

        // Authentication can suspend while Room deletion advances the source fence and revokes
        // this lease. Re-read the exact claimed row immediately before JNI; the native generation
        // tombstone remains the final fence for a deletion racing after this check.
        val latest = try {
            store.get(operationId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        }
        if (latest == null) return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        if (latest.operationId == operationId && latest.state == "REVOKED") {
            return MemoryRuntimeProcessingOutcome.REVOKED
        }
        if (latest != row) return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        val dispatchSample = try {
            clock.sample()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        }
        if (!leaseIsCurrent(authorizationSample, dispatchSample, leaseDeadline)) {
            return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        }
        if (capability.isExpiredAt(dispatchSample)) return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        if (!capability.isBoundTo(row, dispatchSample)) return revoke(row, leaseToken)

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
            MemoryRuntimeCoreResult.LeaseExpired -> MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        }
    }

    private suspend fun scheduleRetry(
        row: MemoryRuntimeOutboxRow,
        leaseToken: String,
        nextAttemptAtMs: Long,
        nowMs: Long,
    ): MemoryRuntimeProcessingOutcome {
        if (nextAttemptAtMs <= nowMs) return MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        return if (store.retry(row, leaseToken, nextAttemptAtMs)) {
            MemoryRuntimeProcessingOutcome.RETRY_SCHEDULED
        } else {
            MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
        }
    }

    private fun leaseIsCurrent(
        previous: MemoryRuntimeClockSample,
        current: MemoryRuntimeClockSample,
        leaseUntilElapsedMs: Long,
    ): Boolean = current.isValid() && previous.isValid() &&
        current.bootIdentity == previous.bootIdentity &&
        current.elapsedRealtimeMs >= previous.elapsedRealtimeMs &&
        current.elapsedRealtimeMs < leaseUntilElapsedMs

    private suspend fun revoke(
        row: MemoryRuntimeOutboxRow,
        leaseToken: String,
    ): MemoryRuntimeProcessingOutcome = if (store.revoke(row, leaseToken)) {
        MemoryRuntimeProcessingOutcome.REVOKED
    } else {
        MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN
    }
}

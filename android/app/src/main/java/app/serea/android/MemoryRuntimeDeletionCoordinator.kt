package app.serea.android

import kotlinx.coroutines.CancellationException

/** Durable wake boundary; implementations must not embed conversation or message content. */
internal interface MemoryRuntimeWakeScheduler {
    fun scheduleStartupRecovery(): Boolean
    fun onRecoveryNeeded(minimumLatencyMs: Long = 0L): Boolean
    fun cancel()
}

internal object NoOpMemoryRuntimeWakeScheduler : MemoryRuntimeWakeScheduler {
    override fun scheduleStartupRecovery() = false
    override fun onRecoveryNeeded(minimumLatencyMs: Long) = false
    override fun cancel() = Unit
}

/** Owner-auth boundary for starting a durable deletion intent. */
internal fun interface MemoryRuntimeSourceDeletionAuthorizer {
    suspend fun authorize(conversationId: String): Boolean
}

/** Core boundary for the durable Room-to-Rust source tombstone protocol. */
internal fun interface MemoryRuntimeSourceDeletionCorePort {
    suspend fun deleteSource(intent: MemoryRuntimeDeletionRow): Long
}

/**
 * Persists Room revocation before requesting Rust's protected source tombstone. Retrying a pending
 * row reuses the same operation identity, so a crash after the Rust commit but before the Room
 * acknowledgement is recoverable and idempotent.
 */
internal class MemoryRuntimeDeletionCoordinator(
    private val dao: HistoryDao,
    private val authorizer: MemoryRuntimeSourceDeletionAuthorizer,
    private val core: MemoryRuntimeSourceDeletionCorePort,
    private val clock: () -> Long = System::currentTimeMillis,
    private val wakeScheduler: MemoryRuntimeWakeScheduler? = null,
) {
    suspend fun begin(conversationId: String): MemoryRuntimeDeletionRow? {
        if (!authorizer.authorize(conversationId)) return null
        val row = dao.beginMemoryRuntimeConversationDeletion(conversationId, clock())
        if (row?.state == "PENDING") wakeScheduler?.onRecoveryNeeded(minimumLatencyMs = RECOVERY_WAKE_DELAY_MS)
        return row
    }

    suspend fun beginAll(conversationIds: List<String>): List<MemoryRuntimeDeletionRow>? {
        if (conversationIds.size > MAX_CONVERSATIONS_PER_PASS || conversationIds.distinct().size != conversationIds.size) {
            return null
        }
        for (conversationId in conversationIds) {
            if (!authorizer.authorize(conversationId)) return null
        }
        val rows = dao.beginMemoryRuntimeConversationDeletions(conversationIds, clock()) ?: return null
        if (rows.any { it.state == "PENDING" }) {
            wakeScheduler?.onRecoveryNeeded(minimumLatencyMs = RECOVERY_WAKE_DELAY_MS)
        }
        return rows
    }

    suspend fun recoverPending(maxRows: Int = MAX_ROWS_PER_PASS): Boolean {
        require(maxRows in 1..MAX_ROWS_PER_PASS)
        for (intent in dao.pendingMemoryRuntimeDeletions().take(maxRows)) {
            if (!intent.isValid()) return false
            try {
                val ownerGeneration = core.deleteSource(intent)
                if (ownerGeneration <= 0) return false
                val completedAtMs = maxOf(clock(), intent.requestedAtMs)
                if (!dao.completeMemoryRuntimeDeletion(intent, ownerGeneration, completedAtMs)) {
                    val persisted = dao.memoryRuntimeDeletion(intent.operationId)
                    if (persisted == null || !persisted.isValid() || persisted.state != "COMPLETE" ||
                        persisted.nativeOwnerGeneration != ownerGeneration) return false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                wakeScheduler?.onRecoveryNeeded(minimumLatencyMs = RECOVERY_WAKE_DELAY_MS)
                return false
            }
        }
        val complete = dao.pendingMemoryRuntimeDeletions().isEmpty()
        if (!complete) wakeScheduler?.onRecoveryNeeded(minimumLatencyMs = RECOVERY_WAKE_DELAY_MS)
        return complete
    }

    suspend fun hasPending(): Boolean = dao.pendingMemoryRuntimeDeletions().isNotEmpty()

    private companion object {
        const val MAX_ROWS_PER_PASS = 16
        const val MAX_CONVERSATIONS_PER_PASS = 128
        const val RECOVERY_WAKE_DELAY_MS = 60_000L
    }
}

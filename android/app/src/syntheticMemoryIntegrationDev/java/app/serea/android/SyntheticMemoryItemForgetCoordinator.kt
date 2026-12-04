package app.serea.android

import androidx.room.withTransaction
import uniffi.serea_android_bridge.syntheticMemoryForgetFixture

/**
 * Synthetic-only two-store Forget fence. The Room intent commits before native Forget; dispatch
 * authorization uses the same Room database transaction, so whichever intent/dispatch commits first
 * is the durable ordering point. A pending intent blocks all Memory reads until recovery completes.
 */
internal class SyntheticMemoryItemForgetCoordinator(
    private val database: SereaHistoryDatabase,
    private val onRecoveryNeeded: () -> Unit,
) {
    suspend fun begin(context: ContextMessage): SyntheticMemoryItemDeletionRow? {
        val proof = context.memoryProvenance ?: return null
        val memoryId = context.memoryId ?: return null
        val now = System.currentTimeMillis()
        if (!proof.verifies(context, proof.targetConversationId, now) ||
            proof.operationId.isBlank() || proof.sourceConversationId != context.sourceConversationId
        ) return null
        val intent = database.withTransaction {
            database.historyDao().beginSyntheticMemoryItemDeletion(
                SyntheticMemoryItemDeletionRow(
                    memoryId = memoryId,
                    sourceConversationId = proof.sourceConversationId,
                    operationId = proof.operationId,
                    requestedAtMs = now,
                    state = "PENDING",
                    completedAtMs = null,
                ),
            )
        }
        if (intent != null) onRecoveryNeeded()
        return intent
    }

    suspend fun complete(handle: ULong, intent: SyntheticMemoryItemDeletionRow): Boolean {
        if (intent.state == "COMPLETE") return true
        val forgotten = runCatching { syntheticMemoryForgetFixture(handle, intent.memoryId) }.getOrDefault(false)
        if (!forgotten) return false
        return database.withTransaction {
            database.historyDao().completeSyntheticMemoryItemDeletion(
                intent.memoryId, intent.operationId, System.currentTimeMillis(),
            )
        }
    }

    suspend fun forget(handle: ULong, context: ContextMessage): Boolean {
        val intent = begin(context) ?: return false
        return complete(handle, intent)
    }

    /** Retries durable Room intents after process replacement; failed attempts remain fail-closed. */
    suspend fun recoverPending(handle: ULong): Int {
        val pending = database.historyDao().pendingSyntheticMemoryItemDeletions()
        var completed = 0
        for (intent in pending) if (complete(handle, intent)) completed++
        return completed
    }
}

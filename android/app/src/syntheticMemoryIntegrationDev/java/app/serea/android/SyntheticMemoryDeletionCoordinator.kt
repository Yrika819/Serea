package app.serea.android

import uniffi.serea_android_bridge.syntheticMemoryDeleteConversation

/**
 * Explicitly invoked development-fixture recovery; not a production deletion API.
 * Room intent commits before native tombstoning. While pending, this fixture's worker
 * refuses to dispatch. Repeating the native operation after a crash is idempotent.
 */
internal class SyntheticMemoryDeletionCoordinator(
    private val database: SereaHistoryDatabase,
    private val onRecoveryNeeded: () -> Unit,
) {
    suspend fun begin(conversationId: String, now: Long) {
        database.historyDao().beginSyntheticDeletion(conversationId, now)
        onRecoveryNeeded()
    }

    suspend fun recoverOne(handle: ULong): Boolean {
        val dao = database.historyDao()
        val pending = dao.pendingSyntheticDeletions().firstOrNull() ?: return false
        val intent = dao.prepareSyntheticDeletion(pending.conversationId) ?: return false
        if (intent.state != "PENDING") return true
        val operationId = checkNotNull(intent.operationId)
        syntheticMemoryDeleteConversation(
            handle,
            intent.conversationId,
            intent.sourceGeneration.toULong(),
            intent.tombstoneGeneration.toULong(),
            operationId,
        )
        check(dao.completeSyntheticDeletion(intent.conversationId, operationId)) {
            "Synthetic deletion acknowledgement was fenced"
        }
        return true
    }
}

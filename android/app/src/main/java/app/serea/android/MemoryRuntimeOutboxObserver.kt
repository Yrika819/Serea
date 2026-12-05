package app.serea.android

/** Core supplies content-free operation identity metadata for a durably completed Chat turn. */
internal fun interface MemoryRuntimeOutboxIdentityPort {
    suspend fun identityFor(turn: CompletedTurnIdentity): MemoryRuntimeOutboxRow
}

/** Persists the metadata-only operation after the existing Chat completion fence. */
internal class RoomMemoryRuntimeOutboxObserver(
    private val dao: HistoryDao,
    private val identityPort: MemoryRuntimeOutboxIdentityPort,
) : CompletedTurnObserver {
    override suspend fun onCompleted(turn: CompletedTurnIdentity) {
        val row = identityPort.identityFor(turn)
        if (!row.isValid() || row.state != "PENDING" || row.attempts != 0 ||
            row.conversationId != turn.conversationId ||
            row.userMessageId != turn.userMessageId ||
            row.assistantMessageId != turn.assistantMessageId
        ) {
            throw IllegalArgumentException("Memory runtime identity is invalid.")
        }
        if (!dao.enqueueMemoryRuntimeOperation(row)) {
            throw IllegalStateException("Memory runtime outbox admission failed.")
        }
    }
}

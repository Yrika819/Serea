package app.serea.android

/** Core prepares content-free operation identity metadata before the Chat completion transaction. */
internal fun interface MemoryRuntimeOutboxIdentityPort {
    suspend fun identityFor(turn: CompletedTurnIdentity): MemoryRuntimeOutboxRow
}

internal fun MemoryRuntimeOutboxRow.matchesCompletedTurn(turn: CompletedTurnIdentity): Boolean =
    isValid() && state == "PENDING" && attempts == 0 && leaseToken == null && leaseUntilMs == null &&
        conversationId == turn.conversationId &&
        userMessageId == turn.userMessageId &&
        assistantMessageId == turn.assistantMessageId

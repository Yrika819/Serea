package app.serea.android

internal data class CompletedTurnIdentity(
    val conversationId: String,
    val userMessageId: String,
    val assistantMessageId: String,
)

internal fun interface CompletedTurnObserver {
    fun onCompleted(turn: CompletedTurnIdentity)
}

package app.serea.android

import androidx.room.withTransaction
import uniffi.serea_android_bridge.syntheticMemorySearchTextFixture

/**
 * Builds a single synthetic candidate for local tests only. This is not a production
 * retrieval or dispatch fence: a deletion can begin after this method returns.
 * Never route its result to a real provider.
 */
internal class SyntheticMemoryContextProvider(private val database: SereaHistoryDatabase) {
    suspend fun read(handle: ULong, nextConversationId: String, query: String): ContextMessage? {
        require(nextConversationId.startsWith("synthetic-chat-") && nextConversationId.length <= 96 &&
            nextConversationId.all { it.code < 128 && (it.isLetterOrDigit() || it == '-') })
        require(query == "Kyoto" || query == "Lisbon")
        return database.withTransaction {
            check(!database.historyDao().hasUnresolvedSyntheticDeletion()) { "Synthetic deletion pending" }
            val found = syntheticMemorySearchTextFixture(handle, query)
            if (found.isEmpty()) return@withTransaction null
            val parts = found.split('|', limit = 2)
            check(parts.size == 2 && parts[0].length == 68 && parts[0].startsWith("mem-") &&
                parts[0].drop(4).all { it in '0'..'9' || it in 'a'..'f' } &&
                parts[1] == "Synthetic note: Synthetic preference: $query")
            ContextMessage(
                role = MessageRole.USER,
                text = parts[1],
                classification = DataClassification.PERSONAL,
                sourceMessageId = parts[0],
                origin = DataOrigin.UNKNOWN,
                conversationId = nextConversationId,
                sourceLineage = setOf(DataOrigin.UNKNOWN),
            )
        }
    }
}

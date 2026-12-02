package app.serea.android

import androidx.room.withTransaction
import uniffi.serea_android_bridge.syntheticMemorySearchTextFixture

/**
 * Builds one bounded, explicitly synthetic context candidate for integration tests only.
 * It is not a production retrieval or dispatch fence: a deletion can begin after this
 * method returns. Never route this candidate to a real provider.
 */
internal class SyntheticMemoryContextProvider(
    private val database: SereaHistoryDatabase,
    private val handle: ULong? = null,
    private val cipher: KeystoreAesGcm? = null,
) : MemoryContextPort {
    override suspend fun contextFor(conversationId: String, query: String): List<ContextMessage> {
        val fixtureQuery = when {
            query.contains("Kyoto", ignoreCase = true) -> "Kyoto"
            query.contains("Lisbon", ignoreCase = true) -> "Lisbon"
            else -> return emptyList()
        }
        return listOfNotNull(read(checkNotNull(handle), conversationId, fixtureQuery))
    }

    suspend fun read(handle: ULong, nextConversationId: String, query: String): ContextMessage? {
        require(nextConversationId.startsWith("synthetic-chat-") && nextConversationId.length <= 96 &&
            nextConversationId.all { it.code < 128 && (it.isLetterOrDigit() || it == '-') })
        require(query == "Kyoto" || query == "Lisbon")
        return database.withTransaction {
            val dao = database.historyDao()
            check(!dao.hasUnresolvedSyntheticDeletion()) { "Synthetic deletion pending" }
            val found = syntheticMemorySearchTextFixture(handle, query, "PUBLIC")
            if (found.isEmpty()) return@withTransaction null
            val parts = found.split('|', limit = 3)
            check(parts.size == 3 && parts[0].matches(Regex("mem-[0-9a-f]{64}")) &&
                parts[1] == "Synthetic note: Synthetic preference: $query" &&
                parts[2].isNotEmpty() && parts[2].length <= 64 &&
                parts[2].all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == '-' })

            val sourceRow = dao.message(parts[2]) ?: return@withTransaction null
            val encryption = cipher ?: return@withTransaction null
            val sourceConversation = ConversationRepository(dao, encryption).get(sourceRow.conversationId)
                ?: return@withTransaction null
            val source = sourceConversation.messages.singleOrNull { it.id == sourceRow.id }
                ?: return@withTransaction null
            val verified = source.role == MessageRole.USER && source.status == "COMPLETED" &&
                source.classification == DataClassification.PUBLIC && source.origin == DataOrigin.USER_AUTHORED &&
                source.sourceLineage == setOf(DataOrigin.USER_AUTHORED) &&
                source.text == "Synthetic preference: $query" &&
                sourceRow.role == "USER" && sourceRow.status == "COMPLETED" &&
                sourceRow.classification == DataClassification.PUBLIC.name &&
                sourceRow.origin == DataOrigin.USER_AUTHORED.name
            if (!verified) return@withTransaction null

            ContextMessage(
                role = MessageRole.USER,
                text = parts[1],
                classification = DataClassification.PUBLIC,
                sourceMessageId = source.id,
                origin = DataOrigin.USER_AUTHORED,
                status = "COMPLETED",
                conversationId = nextConversationId,
                sourceLineage = source.sourceLineage,
                memoryId = parts[0],
                sourceConversationId = sourceConversation.id,
            )
        }
    }
}

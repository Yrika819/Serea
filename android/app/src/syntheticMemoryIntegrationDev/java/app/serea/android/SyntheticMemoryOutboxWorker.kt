package app.serea.android

import androidx.room.withTransaction
import uniffi.serea_android_bridge.syntheticMemoryProcessAndFindFixture
import uniffi.serea_android_bridge.syntheticMemoryQueueCompletedChat

/**
 * One explicitly invoked synthetic fixture attempt, not a production worker or scheduler.
 * The Room transaction serializes history deletion with the active JNI call in this
 * process, but does not make Room and Rust storage crash-atomic. Do not enable for real data.
 */
internal class SyntheticMemoryOutboxWorker(private val database: SereaHistoryDatabase) {
    suspend fun processOne(handle: ULong, token: String, now: Long, leaseUntil: Long): String? =
        database.withTransaction {
            val dao = database.historyDao()
            val event = dao.claimCompletedTurn(token, now, leaseUntil) ?: return@withTransaction null
            val conversation = dao.conversation(event.conversationId)
            val messages = dao.messages(event.conversationId)
            val valid = event.conversationId.startsWith("synthetic-chat-") &&
                conversation != null && conversation.deletedAt == null &&
                messages.any { it.id == event.userMessageId && it.role == "USER" && it.status == "COMPLETED" } &&
                messages.any { it.id == event.assistantMessageId && it.role == "ASSISTANT" && it.status == "COMPLETED" }
            if (!valid) {
                check(dao.finishCompletedTurn(event.userMessageId, token, now, CompletedTurnOutcome.REJECT))
                return@withTransaction null
            }
            try {
                val expected = syntheticMemoryQueueCompletedChat(handle, event.conversationId, event.userMessageId, event.assistantMessageId)
                val result = syntheticMemoryProcessAndFindFixture(handle)
                if (result.substringBefore('|') != expected || result.count { it == '|' } < 2) {
                    check(dao.finishCompletedTurn(event.userMessageId, token, now, CompletedTurnOutcome.RETRY))
                    return@withTransaction null
                }
                check(dao.finishCompletedTurn(event.userMessageId, token, now, CompletedTurnOutcome.SUCCESS))
                result
            } catch (failure: Exception) {
                check(dao.finishCompletedTurn(event.userMessageId, token, now, CompletedTurnOutcome.RETRY))
                null
            }
        }
}

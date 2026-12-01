package app.serea.android

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import uniffi.serea_android_bridge.BridgeException
import uniffi.serea_android_bridge.syntheticMemoryProcessAndFindFixture
import uniffi.serea_android_bridge.syntheticMemoryQueueCompletedChat

/**
 * One explicitly invoked synthetic fixture attempt, not a production worker or scheduler.
 * The Room transaction serializes history deletion with the active JNI call in this
 * process, but does not make Room and Rust storage crash-atomic. Do not enable for real data.
 */
internal class SyntheticMemoryOutboxWorker(
    private val database: SereaHistoryDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun processOne(handle: ULong, token: String, leaseDurationMs: Long): String? {
        require(leaseDurationMs > 0)
        val started = clock()
        require(started >= 0 && started <= Long.MAX_VALUE - leaseDurationMs)
        val expires = started + leaseDurationMs
        val dao = database.historyDao()
        if (dao.hasUnresolvedSyntheticDeletion()) return null
        // Commit the claim before work, so cancellation cannot roll back its attempt count.
        val event = dao.claimCompletedTurn(token, started, expires) ?: return null
        return database.withTransaction {
            val current = clock()
            if (current < started || current >= expires || dao.hasUnresolvedSyntheticDeletion()) return@withTransaction null
            val live = dao.completedTurn(event.userMessageId)
            if (live != event) return@withTransaction null
            val conversation = dao.conversation(event.conversationId)
            val messages = dao.messages(event.conversationId)
            val valid = event.conversationId.startsWith("synthetic-chat-") &&
                conversation != null && conversation.deletedAt == null &&
                messages.any { it.id == event.userMessageId && it.role == "USER" && it.status == "COMPLETED" } &&
                messages.any { it.id == event.assistantMessageId && it.role == "ASSISTANT" && it.status == "COMPLETED" }
            if (!valid) {
                val finished = clock()
                if (finished >= started) dao.finishCompletedTurn(event.userMessageId, token, event.attempts, finished, CompletedTurnOutcome.REJECT)
                return@withTransaction null
            }
            var permanentlyRejected = false
            val result = try {
                val expected = syntheticMemoryQueueCompletedChat(handle, event.conversationId, event.userMessageId, event.assistantMessageId)
                val retrieved = syntheticMemoryProcessAndFindFixture(handle, expected)
                retrieved.takeIf { it.substringBefore('|') == expected && it.count { ch -> ch == '|' } >= 2 }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: BridgeException.InvalidSyntheticInput) {
                permanentlyRejected = true
                null
            } catch (_: BridgeException.SyntheticConversationDeleted) {
                permanentlyRejected = true
                null
            } catch (_: BridgeException) {
                // Unknown native/storage failures remain bounded retries.
                null
            }
            val finished = clock()
            if (finished < started) return@withTransaction null
            val outcome = when {
                permanentlyRejected -> CompletedTurnOutcome.REJECT
                result == null -> CompletedTurnOutcome.RETRY
                else -> CompletedTurnOutcome.SUCCESS
            }
            if (!dao.finishCompletedTurn(event.userMessageId, token, event.attempts, finished, outcome)) return@withTransaction null
            result
        }
    }
}

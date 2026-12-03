package app.serea.android

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import uniffi.serea_android_bridge.BridgeException
import uniffi.serea_android_bridge.syntheticMemoryProcessAndFindFixture
import uniffi.serea_android_bridge.syntheticMemoryQueueCompletedChatText

/**
 * One attempt used only by the synthetic integration variant's test-only JobScheduler worker.
 * It is not enabled for ordinary application builds or real data. Claim and ack commit
 * separately; native work never holds a Room transaction. Pending
 * Room deletion fences fixture reads while the native tombstone is being recovered.
 * This is not a cross-store atomic transaction. Do not enable for real data.
 */
internal class SyntheticMemoryOutboxWorker(
    private val database: SereaHistoryDatabase,
    private val cipher: KeystoreAesGcm = KeystoreAesGcm("serea-history-v1"),
    private val clock: () -> Long = System::currentTimeMillis,
    private val afterNative: suspend () -> Unit = {},
    private val beforeNative: suspend () -> Unit = {},
) {
    suspend fun processOne(handle: ULong, token: String, leaseDurationMs: Long): String? {
        require(leaseDurationMs > 0)
        val started = clock()
        require(started >= 0 && started <= Long.MAX_VALUE - leaseDurationMs)
        val expires = started + leaseDurationMs
        val dao = database.historyDao()
        if (dao.hasUnresolvedSyntheticDeletion()) return null
        val event = dao.claimCompletedTurn(token, started, expires) ?: return null
        var sourceLineageUnavailable = false
        val user = database.withTransaction {
            val current = clock()
            if (current < started || current >= expires || dao.hasUnresolvedSyntheticDeletion()) return@withTransaction null
            if (dao.completedTurn(event.userMessageId) != event) return@withTransaction null
            val conversation = dao.conversation(event.conversationId)
            val generation = dao.syntheticMemoryGeneration(event.conversationId)
            val messages = dao.messages(event.conversationId)
            val candidate = messages.singleOrNull {
                it.id == event.userMessageId && it.role == "USER" && it.status == "COMPLETED" &&
                    it.classification == "PUBLIC" && it.origin == DataOrigin.USER_AUTHORED.name
            }
            val savedSource = try {
                ConversationRepository(dao, cipher).get(event.conversationId)?.messages
                    ?.singleOrNull { it.id == event.userMessageId }
            } catch (_: HistoryUnavailableException) {
                sourceLineageUnavailable = true
                null
            }
            val valid = event.conversationId.startsWith("synthetic-chat-") &&
                conversation != null && candidate != null && savedSource != null &&
                savedSource.classification == DataClassification.PUBLIC &&
                savedSource.origin == DataOrigin.USER_AUTHORED &&
                savedSource.sourceLineage == setOf(DataOrigin.USER_AUTHORED) &&
                event.sourceGeneration > 0 &&
                event.contractVersion == SYNTHETIC_MEMORY_EXTRACTION_CONTRACT_VERSION &&
                generation != null && generation >= event.sourceGeneration &&
                candidate.syntheticMemorySourceGeneration == event.sourceGeneration &&
                candidate.syntheticMemoryContractVersion == event.contractVersion &&
                messages.any { it.id == event.assistantMessageId && it.role == "ASSISTANT" && it.status == "COMPLETED" }
            if (!valid) {
                val finished = clock()
                if (finished >= started) dao.finishCompletedTurn(
                    event.userMessageId, token, event.attempts, finished,
                    if (sourceLineageUnavailable) CompletedTurnOutcome.RETRY else CompletedTurnOutcome.REJECT,
                )
                return@withTransaction null
            }
            candidate
        } ?: return null

        // Only these literal synthetic fixtures may cross the native boundary.
        var decryptionFailed = false
        val userText = try {
            val clear = cipher.decrypt(user.encryptedBody, historyMessageBodyAad(user.id).toByteArray(Charsets.UTF_8))
            try { clear.toString(Charsets.UTF_8) } finally { clear.fill(0) }
        } catch (_: HistoryUnavailableException) {
            decryptionFailed = true
            null
        }
        var permanentlyRejected = !decryptionFailed && userText != "Synthetic preference: Kyoto" &&
            userText != "Synthetic preference: Lisbon" && userText != "Synthetic preference: Sapporo"
        val result = if (decryptionFailed || permanentlyRejected) null else {
            beforeNative()
            // A committed deletion intent blocks dispatch; Rust also checks its own
            // durable tombstone if deletion completes between this check and JNI.
            if (dao.hasUnresolvedSyntheticDeletion()) return null
            try {
                val expected = syntheticMemoryQueueCompletedChatText(
                    handle,
                    event.conversationId,
                    event.userMessageId,
                    event.assistantMessageId,
                    event.sourceGeneration.toULong(),
                    event.contractVersion.toUInt(),
                    checkNotNull(userText),
                    user.classification,
                    user.origin,
                )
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
                null
            }
        }
        if (result != null) afterNative()
        return database.withTransaction {
            val finished = clock()
            val source = dao.message(event.userMessageId)
            val generation = dao.syntheticMemoryGeneration(event.conversationId)
            if (finished < started || dao.hasUnresolvedSyntheticDeletion() ||
                dao.conversation(event.conversationId) == null || dao.completedTurn(event.userMessageId) != event ||
                event.sourceGeneration <= 0 || event.contractVersion != SYNTHETIC_MEMORY_EXTRACTION_CONTRACT_VERSION ||
                generation == null || generation < event.sourceGeneration || source == null ||
                source.syntheticMemorySourceGeneration != event.sourceGeneration ||
                source.syntheticMemoryContractVersion != event.contractVersion
            ) {
                return@withTransaction null
            }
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

package app.serea.android

import androidx.room.withTransaction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID

/** Formal Memory context adapter used only in the disabled-Gate-C synthetic integration build. */
internal class SyntheticFormalMemoryContextProvider(
    private val database: SereaHistoryDatabase,
    private val history: ConversationHistoryPort,
    private val memory: MemoryManagementRepository,
    private val coreGeneration: SyntheticMemoryRuntimeCoreGenerationPort,
    private val clock: MemoryRuntimeClock,
) : MemoryContextPort {
    private val processSessionId = "formal-memory-${android.os.Process.myPid()}-${UUID.randomUUID()}"

    override suspend fun contextFor(conversationId: String, query: String): List<ContextMessage> {
        val now = clock.nowMs()
        if (!validId(conversationId) || now < 0) return emptyList()
        val result = memory.search(query) as? MemoryManagementReadResult.Ready ?: return emptyList()
        if (result.snapshot.generation <= 0 ||
            currentGenerationOrNull() != result.snapshot.generation
        ) return emptyList()
        return database.withTransaction {
            val dao = database.historyDao()
            dao.abandonPriorSessionMemoryDispatchAuthorizations(processSessionId)
            dao.compactTerminalMemoryDispatchAuthorizations(now - DISPATCH_RETENTION_MS)
            val target = dao.conversation(conversationId) ?: return@withTransaction emptyList()
            if (target.deletedAt != null) return@withTransaction emptyList()
            val contexts = mutableListOf<ContextMessage>()
            for (record in result.snapshot.records) {
                val context = contextForRecord(dao, conversationId, record, result.snapshot.generation, now)
                if (context != null) {
                    contexts += context
                    break
                }
            }
            contexts
        }
    }

    override suspend fun authorizeForDispatch(request: ModelChatRequest): MemoryContextDispatchAuthorization? {
        val context = request.context.singleOrNull { it.carriesMemoryMetadata() } ?: return null
        if (request.egressContract != null || request.memoryDispatchAuthorization != null) return null
        val proof = context.memoryProvenance ?: return null
        val now = clock.nowMs()
        if (now < 0) return null
        return database.withTransaction {
            val dao = database.historyDao()
            dao.abandonPriorSessionMemoryDispatchAuthorizations(processSessionId)
            dao.compactTerminalMemoryDispatchAuthorizations(now - DISPATCH_RETENTION_MS)
            val target = dao.conversation(request.conversationId) ?: return@withTransaction null
            if (dao.activeMemoryDispatchAuthorizationCount(processSessionId) >= MAX_ACTIVE_DISPATCH_AUTHORIZATIONS ||
                target.deletedAt != null ||
                !sourceStillCurrent(dao, context, proof, request.message, request.conversationId, now)
            ) return@withTransaction null
            val row = MemoryContextDispatchAuthorizationRow(
                sendId = request.sendId,
                memoryId = checkNotNull(context.memoryId),
                operationId = proof.operationId,
                sourceConversationId = proof.sourceConversationId,
                targetConversationId = request.conversationId,
                sourceGeneration = proof.sourceGeneration,
                contractVersion = proof.contractVersion,
                identityDigest = proof.identityDigest,
                lineageDigest = proof.lineageDigest,
                processSessionId = processSessionId,
                createdAtMs = now,
                state = "AUTHORIZED",
                dispatchedAtMs = null,
            )
            if (dao.insertMemoryContextDispatchAuthorization(row) < 0L) return@withTransaction null
            DurableDispatchAuthorization(row, request.message, context)
        }
    }

    private suspend fun contextForRecord(
        dao: HistoryDao,
        targetConversationId: String,
        record: MemoryManagementRecord,
        generation: Long,
        now: Long,
    ): ContextMessage? {
        val identityDigest = record.memoryId.removePrefix(MEMORY_ID_PREFIX)
        if (identityDigest == record.memoryId || !DIGEST.matches(identityDigest)) return null
        val operation = dao.acknowledgedMemoryRuntimeOperationForIdentityDigest(identityDigest) ?: return null
        if (!operation.isValid() || operation.state != "ACKNOWLEDGED" ||
            operation.identityDigest != identityDigest || operation.coreOwnerGeneration > generation ||
            !OWNER_BINDING.matches(operation.ownerBinding) ||
            record.classification != DataClassification.PUBLIC.name ||
            record.summary.isBlank() || record.summary.length > ChatContextBuilder.MAX_CONTEXT_CHARS
        ) return null
        val expiry = when (val value = record.expiresAtMs) {
            null, 0L -> Long.MAX_VALUE
            else -> if (value <= now) return null else value
        }
        val userRow = dao.message(operation.userMessageId) ?: return null
        val assistantRow = dao.message(operation.assistantMessageId) ?: return null
        val roomGeneration = dao.memoryRuntimeGeneration(operation.conversationId) ?: return null
        if (roomGeneration.revokedBeforeGeneration > operation.sourceGeneration ||
            userRow.conversationId != operation.conversationId || userRow.role != MessageRole.USER.name ||
            userRow.status != "COMPLETED" || roomGeneration.sourceGeneration < operation.sourceGeneration ||
            assistantRow.conversationId != operation.conversationId || assistantRow.role != MessageRole.ASSISTANT.name ||
            assistantRow.status != "COMPLETED"
        ) return null
        val sourceConversation = try {
            history.get(operation.conversationId)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return null
        if (dao.conversation(operation.conversationId)?.deletedAt != null ||
            sourceConversation.id != operation.conversationId
        ) return null
        // Only the exact, content-free public fixture is eligible here; never wire this adapter to production Chat.
        val source = sourceConversation.messages.singleOrNull { it.id == operation.userMessageId } ?: return null
        val assistant = sourceConversation.messages.singleOrNull { it.id == operation.assistantMessageId } ?: return null
        if (source.role != MessageRole.USER || source.status != "COMPLETED" ||
            source.classification != DataClassification.UNKNOWN || source.origin != DataOrigin.USER_AUTHORED ||
            source.sourceLineage != setOf(DataOrigin.USER_AUTHORED) ||
            source.text != SYNTHETIC_FORMAL_MEMORY_PROMPT ||
            assistant.role != MessageRole.ASSISTANT || assistant.status != "COMPLETED" ||
            assistant.origin != DataOrigin.MODEL_OUTPUT
        ) return null
        val text = "Saved memory: ${record.summary}"
        val context = ContextMessage(
            role = MessageRole.SYSTEM,
            text = text,
            classification = DataClassification.PUBLIC,
            sourceMessageId = operation.userMessageId,
            origin = DataOrigin.MEMORY,
            status = "COMPLETED",
            conversationId = operation.conversationId,
            sourceLineage = setOf(DataOrigin.MEMORY, DataOrigin.USER_AUTHORED),
            memoryId = record.memoryId,
            sourceConversationId = operation.conversationId,
            memoryProvenance = MemoryContextProvenance(
                ownerId = SYNTHETIC_MEMORY_OWNER_ID,
                operationId = operation.operationId,
                identityDigest = operation.identityDigest,
                lineageDigest = operation.lineageDigest,
                sourceConversationId = operation.conversationId,
                targetConversationId = targetConversationId,
                sourceMessageIds = listOf(operation.userMessageId),
                sourceGeneration = operation.sourceGeneration,
                contractVersion = operation.contractVersion,
                sourceClassification = DataClassification.PUBLIC,
                sourceOrigin = DataOrigin.USER_AUTHORED,
                expiresAtMillis = expiry,
                contentSha256 = sha256Utf8(text),
                contractFamily = MemoryContextContractFamily.MEMORY_RUNTIME_V1,
            ),
        )
        if (!context.isVerifiedMemoryFor(targetConversationId, now)) return null
        return context
    }

    private suspend fun currentGenerationOrNull(): Long? = try {
        coreGeneration.currentOwnerGeneration()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun sourceStillCurrent(
        dao: HistoryDao,
        context: ContextMessage,
        proof: MemoryContextProvenance,
        query: String,
        targetConversationId: String,
        now: Long,
    ): Boolean {
        if (now < 0 || !context.isVerifiedMemoryFor(targetConversationId, now) ||
            proof.ownerId != SYNTHETIC_MEMORY_OWNER_ID
        ) return false
        val target = dao.conversation(targetConversationId) ?: return false
        val source = dao.conversation(proof.sourceConversationId) ?: return false
        if (target.deletedAt != null || source.deletedAt != null) return false
        val generation = currentGenerationOrNull() ?: return false
        val result = memory.search(query) as? MemoryManagementReadResult.Ready ?: return false
        if (result.snapshot.generation != generation) return false
        val record = result.snapshot.records.singleOrNull { it.memoryId == context.memoryId } ?: return false
        val rebuilt = contextForRecord(dao, targetConversationId, record, generation, now) ?: return false
        val rebuiltProof = rebuilt.memoryProvenance ?: return false
        if (rebuilt.copy(memoryProvenance = null) != context.copy(memoryProvenance = null) ||
            rebuiltProof.ownerId != proof.ownerId || rebuiltProof.operationId != proof.operationId ||
            rebuiltProof.identityDigest != proof.identityDigest || rebuiltProof.lineageDigest != proof.lineageDigest ||
            rebuiltProof.sourceGeneration != proof.sourceGeneration || rebuiltProof.contractVersion != proof.contractVersion ||
            rebuiltProof.contentSha256 != proof.contentSha256 || rebuiltProof.expiresAtMillis != proof.expiresAtMillis ||
            rebuiltProof.contractFamily != proof.contractFamily
        ) return false
        val row = dao.acknowledgedMemoryRuntimeOperationForIdentityDigest(proof.identityDigest) ?: return false
        return row.operationId == proof.operationId && OWNER_BINDING.matches(row.ownerBinding) &&
            row.conversationId == proof.sourceConversationId && row.sourceGeneration == proof.sourceGeneration &&
            row.coreOwnerGeneration <= generation && row.contractVersion == proof.contractVersion &&
            row.identityDigest == proof.identityDigest && row.lineageDigest == proof.lineageDigest
    }

    private inner class DurableDispatchAuthorization(
        private val row: MemoryContextDispatchAuthorizationRow,
        private val originalMessage: String,
        private val expectedContext: ContextMessage,
    ) : MemoryContextDispatchAuthorization {
        @Volatile private var crossed = false
        @Volatile private var omitted = false

        override suspend fun consume(request: ModelChatRequest): Boolean {
            if (crossed || omitted || request.memoryDispatchAuthorization !== this ||
                request.sendId != row.sendId || request.message != originalMessage ||
                request.conversationId != row.targetConversationId ||
                request.context.filter { it.carriesMemoryMetadata() } != listOf(expectedContext)
            ) return false
            val contract = request.egressContract ?: return false
            if (contract.target != EgressTarget.LOCAL_DEMO ||
                contract.destination != ChatEgressGate.LOCAL_DEMO_DESTINATION ||
                contract.conversationId != row.targetConversationId ||
                contract.currentMessageId != row.sendId || contract.plannedBody != originalMessage ||
                contract.context != request.context
            ) return false
            val consumed = database.withTransaction {
                val dao = database.historyDao()
                val proof = expectedContext.memoryProvenance ?: return@withTransaction false
                val now = clock.nowMs()
                if (!sourceStillCurrent(
                        dao, expectedContext, proof, originalMessage, row.targetConversationId, now,
                    )
                ) return@withTransaction false
                dao.consumeMemoryContextDispatchAuthorization(
                    row.sendId,
                    row.memoryId,
                    row.operationId,
                    row.processSessionId,
                    row.identityDigest,
                    row.lineageDigest,
                    now,
                ) == 1
            }
            if (consumed) crossed = true
            return consumed
        }

        override suspend fun cancel() {
            if (crossed) return
            withContext(NonCancellable) {
                runCatching {
                    database.withTransaction {
                        database.historyDao().cancelMemoryContextDispatchAuthorization(
                            row.sendId, row.memoryId, row.processSessionId,
                        )
                    }
                }
            }
        }

        override suspend fun omitBeforeDispatch() {
            if (crossed) return
            omitted = true
            cancel()
        }

        override fun crossedBoundary(): Boolean = crossed
        override fun wasOmitted(): Boolean = omitted
    }

    private companion object {
        val DIGEST = Regex("[0-9a-f]{64}")
        const val SYNTHETIC_MEMORY_OWNER_ID = "own_0123456789abcdef0123456789abcdef"
        val OWNER_BINDING = Regex("[0-9a-f]{64}")
        const val MEMORY_ID_PREFIX = "memory-item-"
        const val DISPATCH_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
        const val MAX_ACTIVE_DISPATCH_AUTHORIZATIONS = 64

        fun validId(value: String): Boolean = value.length in 1..128 &&
            value.all { it.isLetterOrDigit() || it in "._:-" }
    }
}

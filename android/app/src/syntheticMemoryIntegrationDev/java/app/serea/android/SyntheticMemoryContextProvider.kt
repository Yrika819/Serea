package app.serea.android

import androidx.room.withTransaction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import uniffi.serea_android_bridge.syntheticMemoryContextIsCurrent
import uniffi.serea_android_bridge.syntheticMemorySearchContextFixture
import java.util.UUID

private const val SYNTHETIC_MEMORY_OWNER_ID = "own_00000000000000000000000000000071"
private val SYNTHETIC_MEMORY_DISPATCH_SESSION = "${android.os.Process.myPid()}-${UUID.randomUUID()}"

/**
 * Builds one bounded synthetic context candidate for isolated integration tests. A candidate keeps
 * its actual source conversation and can cross only the local Demo gate with a one-use Room/Rust
 * dispatch authorization. Cloud and Local Model egress remain forbidden for Memory-origin data.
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
        val nativeHandle = handle ?: return emptyList()
        SyntheticMemoryItemForgetCoordinator(database, onRecoveryNeeded = {}).recoverPending(nativeHandle)
        database.withTransaction {
            val dao = database.historyDao()
            dao.abandonPriorSessionMemoryDispatchAuthorizations(SYNTHETIC_MEMORY_DISPATCH_SESSION)
            dao.compactTerminalMemoryDispatchAuthorizations(System.currentTimeMillis() - DISPATCH_RETENTION_MS)
        }
        return listOfNotNull(read(nativeHandle, conversationId, fixtureQuery))
    }

    override suspend fun authorizeForDispatch(request: ModelChatRequest): MemoryContextDispatchAuthorization? {
        val memory = request.context.singleOrNull { it.carriesMemoryMetadata() } ?: return null
        if (request.egressContract != null || request.memoryDispatchAuthorization != null) return null
        val proof = memory.memoryProvenance ?: return null
        val nativeHandle = handle ?: return null
        val encryption = cipher ?: return null
        val now = System.currentTimeMillis()
        return database.withTransaction {
            val dao = database.historyDao()
            dao.abandonPriorSessionMemoryDispatchAuthorizations(SYNTHETIC_MEMORY_DISPATCH_SESSION)
            dao.compactTerminalMemoryDispatchAuthorizations(now - DISPATCH_RETENTION_MS)
            if (dao.activeMemoryDispatchAuthorizationCount(SYNTHETIC_MEMORY_DISPATCH_SESSION) >= MAX_ACTIVE_DISPATCH_AUTHORIZATIONS ||
                dao.hasUnresolvedSyntheticDeletion() || dao.hasUnresolvedSyntheticMemoryItemDeletion() ||
                dao.conversation(request.conversationId) == null ||
                !sourceStillCurrent(dao, memory, proof, request.conversationId, nativeHandle, encryption, now)
            ) return@withTransaction null
            val row = MemoryContextDispatchAuthorizationRow(
                sendId = request.sendId,
                memoryId = checkNotNull(memory.memoryId),
                operationId = proof.operationId,
                sourceConversationId = proof.sourceConversationId,
                targetConversationId = request.conversationId,
                sourceGeneration = proof.sourceGeneration,
                contractVersion = proof.contractVersion,
                identityDigest = proof.identityDigest,
                lineageDigest = proof.lineageDigest,
                processSessionId = SYNTHETIC_MEMORY_DISPATCH_SESSION,
                createdAtMs = now,
                state = "AUTHORIZED",
                dispatchedAtMs = null,
            )
            if (dao.insertMemoryContextDispatchAuthorization(row) < 0L) return@withTransaction null
            DurableDispatchAuthorization(
                row = row,
                originalMessage = request.message,
                expectedMemoryContext = listOf(memory),
                nativeHandle = nativeHandle,
                encryption = encryption,
            )
        }
    }

    suspend fun read(handle: ULong, targetConversationId: String, query: String): ContextMessage? {
        require(isSyntheticConversationId(targetConversationId))
        require(query == "Kyoto" || query == "Lisbon")
        return database.withTransaction {
            val dao = database.historyDao()
            if (dao.hasUnresolvedSyntheticDeletion() || dao.hasUnresolvedSyntheticMemoryItemDeletion()) return@withTransaction null
            val record = syntheticMemorySearchContextFixture(handle, query, "PUBLIC")
                ?: return@withTransaction null
            if (record.ownerId != SYNTHETIC_MEMORY_OWNER_ID ||
                !isSyntheticConversationId(record.sourceConversationId) ||
                !record.memoryId.matches(Regex("mem-[0-9a-f]{64}")) ||
                !record.operationId.matches(Regex("core-p7-dev-[0-9a-f]{64}")) ||
                record.sourceMessageIds.size != 1 || record.sourceGeneration == 0uL ||
                record.sourceGeneration > Long.MAX_VALUE.toULong() || record.contractVersion == 0u ||
                record.contractVersion > Int.MAX_VALUE.toUInt() || record.classification != "PUBLIC" ||
                record.sourceOrigin != "USER_AUTHORED" || record.expiresAtMs <= System.currentTimeMillis() ||
                !record.identityDigest.matches(Regex("[0-9a-f]{64}")) ||
                !record.lineageDigest.matches(Regex("[0-9a-f]{64}")) ||
                record.identityDigest.all { it == '0' } || record.lineageDigest.all { it == '0' } ||
                record.body != "Synthetic note: Synthetic preference: $query" ||
                dao.syntheticDeletionExists(record.sourceConversationId) ||
                dao.syntheticDeletionExists(targetConversationId) ||
                dao.syntheticMemoryItemDeletionExists(record.memoryId)
            ) return@withTransaction null

            val encryption = cipher ?: return@withTransaction null
            val classification = DataClassification.PUBLIC
            val contextText = "Saved memory: ${record.body}"
            val context = ContextMessage(
                role = MessageRole.SYSTEM,
                text = contextText,
                classification = classification,
                sourceMessageId = record.sourceMessageIds.single(),
                origin = DataOrigin.MEMORY,
                status = "COMPLETED",
                conversationId = record.sourceConversationId,
                sourceLineage = setOf(DataOrigin.MEMORY, DataOrigin.USER_AUTHORED),
                memoryId = record.memoryId,
                sourceConversationId = record.sourceConversationId,
                memoryProvenance = MemoryContextProvenance(
                    ownerId = record.ownerId,
                    operationId = record.operationId,
                    identityDigest = record.identityDigest,
                    lineageDigest = record.lineageDigest,
                    sourceConversationId = record.sourceConversationId,
                    targetConversationId = targetConversationId,
                    sourceMessageIds = record.sourceMessageIds,
                    sourceGeneration = record.sourceGeneration.toLong(),
                    contractVersion = record.contractVersion.toInt(),
                    sourceClassification = classification,
                    sourceOrigin = DataOrigin.USER_AUTHORED,
                    expiresAtMillis = record.expiresAtMs,
                    contentSha256 = sha256Utf8(contextText),
                ),
            )
            if (!sourceStillCurrent(
                    dao, context, checkNotNull(context.memoryProvenance), targetConversationId,
                    handle, encryption, System.currentTimeMillis(),
                )) return@withTransaction null
            context
        }
    }

    private suspend fun sourceStillCurrent(
        dao: HistoryDao,
        context: ContextMessage,
        proof: MemoryContextProvenance,
        targetConversationId: String,
        nativeHandle: ULong,
        encryption: KeystoreAesGcm,
        now: Long,
    ): Boolean {
        if (!proof.verifies(context, targetConversationId, now) ||
            proof.ownerId != SYNTHETIC_MEMORY_OWNER_ID || proof.sourceMessageIds.size != 1 ||
            dao.syntheticDeletionExists(proof.sourceConversationId) ||
            dao.syntheticDeletionExists(targetConversationId) ||
            dao.syntheticMemoryItemDeletionExists(checkNotNull(context.memoryId))
        ) return false
        val sourceRow = dao.message(proof.sourceMessageIds.single()) ?: return false
        val assistantId = sourceRow.syntheticMemoryAssistantId ?: return false
        val assistantRow = dao.message(assistantId) ?: return false
        val sourceConversation = ConversationRepository(dao, encryption).get(proof.sourceConversationId) ?: return false
        val source = sourceConversation.messages.singleOrNull { it.id == sourceRow.id } ?: return false
        val sourceIsCurrent = sourceConversation.id == proof.sourceConversationId &&
            source.role == MessageRole.USER && source.status == "COMPLETED" &&
            source.classification == proof.sourceClassification &&
            source.origin == proof.sourceOrigin &&
            source.sourceLineage == setOf(DataOrigin.USER_AUTHORED) &&
            source.text in setOf("Synthetic preference: Kyoto", "Synthetic preference: Lisbon") &&
            sourceRow.role == "USER" && sourceRow.status == "COMPLETED" &&
            sourceRow.classification == proof.sourceClassification.name &&
            sourceRow.origin == DataOrigin.USER_AUTHORED.name &&
            sourceRow.syntheticMemoryAssistantId == assistantId &&
            sourceRow.syntheticMemoryState == "COMPLETED" &&
            sourceRow.syntheticMemorySourceGeneration == proof.sourceGeneration &&
            sourceRow.syntheticMemoryContractVersion == proof.contractVersion &&
            assistantRow.role == "ASSISTANT" && assistantRow.status == "COMPLETED"
        if (!sourceIsCurrent) return false
        return runCatching {
            syntheticMemoryContextIsCurrent(
                nativeHandle,
                proof.operationId,
                checkNotNull(context.memoryId),
                proof.sourceConversationId,
                proof.sourceGeneration.toULong(),
                proof.contractVersion.toUInt(),
                proof.identityDigest,
                proof.lineageDigest,
            )
        }.getOrDefault(false)
    }

    private inner class DurableDispatchAuthorization(
        private val row: MemoryContextDispatchAuthorizationRow,
        private val originalMessage: String,
        private val expectedMemoryContext: List<ContextMessage>,
        private val nativeHandle: ULong,
        private val encryption: KeystoreAesGcm,
    ) : MemoryContextDispatchAuthorization {
        @Volatile private var crossed = false
        @Volatile private var omitted = false

        override suspend fun consume(request: ModelChatRequest): Boolean {
            if (crossed || omitted || request.memoryDispatchAuthorization !== this ||
                request.sendId != row.sendId || request.message != originalMessage ||
                request.conversationId != row.targetConversationId ||
                request.context.filter { it.carriesMemoryMetadata() } != expectedMemoryContext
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
                if (dao.hasUnresolvedSyntheticDeletion() || dao.hasUnresolvedSyntheticMemoryItemDeletion()) return@withTransaction false
                val memory = expectedMemoryContext.singleOrNull() ?: return@withTransaction false
                val proof = memory.memoryProvenance ?: return@withTransaction false
                if (!sourceStillCurrent(
                        dao, memory, proof, row.targetConversationId,
                        nativeHandle, encryption, System.currentTimeMillis(),
                    )) return@withTransaction false
                dao.consumeMemoryContextDispatchAuthorization(
                    row.sendId, row.memoryId, row.operationId, row.processSessionId,
                    row.identityDigest, row.lineageDigest, System.currentTimeMillis(),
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

    private fun isSyntheticConversationId(value: String): Boolean =
        value.startsWith("synthetic-chat-") && value.length <= 96 &&
            value.all { it.code < 128 && (it.isLetterOrDigit() || it == '-') }

    private companion object {
        const val MAX_ACTIVE_DISPATCH_AUTHORIZATIONS = 64
        const val DISPATCH_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
    }
}

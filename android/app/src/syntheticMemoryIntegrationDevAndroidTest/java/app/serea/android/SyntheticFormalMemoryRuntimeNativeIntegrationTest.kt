package app.serea.android

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import uniffi.serea_android_bridge.syntheticMemoryRuntimeGeneration

@RunWith(AndroidJUnit4::class)
class SyntheticFormalMemoryRuntimeNativeIntegrationTest {
    @Test
    fun formalMemoryApiConsumesRoomOutboxAndSupportsAuthorizedManagement() = runBlocking {
        assertNotNull(SyntheticMemoryManagementRepositoryFactoryLoader.loadOrNull())
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(
            context,
            SereaHistoryDatabase::class.java,
        ).build()
        val nowMs = System.currentTimeMillis()
        val conversationId = "conversation-${UUID.randomUUID()}"
        val cipherAlias = "formal-runtime-${UUID.randomUUID()}"
        val workerCompletions = Channel<Unit>(Channel.UNLIMITED)
        val dispatchedRequests = mutableListOf<ModelChatRequest>()
        val fixtureProvider = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                dispatchedRequests += request
                return ModelChatResponse(
                    "Demo response: synthetic fixture only.",
                    usage = ProviderUsage(inputTokens = 8, outputTokens = 5),
                )
            }
        }
        var ownedEmbeddedPort: EmbeddedCoreModelChatPort? = null
        try {
            val diagnosticBase = ChatSessionComposition(
                modelChatPort = EmbeddedCoreChatComposition.create(context, fixtureProvider),
                historyRepository = null,
                usageRepository = null,
                embeddedCoreDiagnostic = true,
            )
            val wiredSession = checkNotNull(SyntheticMemoryRuntimeChatSessionFactoryLoader.loadOrNull())
                .connect(context, diagnosticBase, database, KeystoreAesGcm(cipherAlias))
            assertNotNull(wiredSession.historyRepository)
            assertNotNull(wiredSession.usageRepository)
            assertNotNull(wiredSession.memoryRuntimeOutboxIdentityPort)
            assertNotNull(wiredSession.completedTurnObserver)
            assertNotNull(wiredSession.memoryManagementRepository)
            assertNotNull(wiredSession.memoryContextPort)

            val dao = database.historyDao()
            val history = wiredSession.historyRepository as ConversationRepository
            history.create(conversationId, "Synthetic runtime conversation", now = nowMs)
            val clock = MemoryRuntimeClock { System.currentTimeMillis() }
            val embeddedPort = diagnosticBase.modelChatPort as EmbeddedCoreModelChatPort
            ownedEmbeddedPort = embeddedPort
            val coreHandle: suspend () -> ULong = { embeddedPort.prepareSyntheticFixtureHandle() }
            val coreGeneration = SyntheticMemoryRuntimeCoreGenerationPort {
                syntheticMemoryRuntimeGeneration(
                    coreHandle(),
                    "synthetic-memory-list-v1",
                    System.currentTimeMillis().toULong(),
                ).toLong()
            }
            val managementRepository = checkNotNull(wiredSession.memoryManagementRepository)
            val memoryContextPort = checkNotNull(wiredSession.memoryContextPort)
            val chat = ChatViewModel(
                modelChat = wiredSession.modelChatPort,
                historyRepository = history,
                usageRepository = wiredSession.usageRepository,
                initialConversation = Conversation(
                    id = conversationId,
                    createdAt = Instant.ofEpochMilli(nowMs),
                ),
                completedTurnObserver = CompletedTurnObserver { completed ->
                    assertEquals(conversationId, completed.conversationId)
                    checkNotNull(wiredSession.completedTurnObserver).onCompleted(completed)
                    workerCompletions.send(Unit)
                },
                memoryContextPort = memoryContextPort,
                memoryRuntimeOutboxIdentityPort = checkNotNull(wiredSession.memoryRuntimeOutboxIdentityPort),
            )
            chat.updateInput(SYNTHETIC_FORMAL_MEMORY_PROMPT)
            chat.sendMessage()
            val completed = withTimeout(30_000) {
                chat.state.first { state ->
                    state.conversation.messages.any { it.role == MessageRole.ASSISTANT } &&
                        !state.isLoading && !state.isFinalizing
                }
            }
            assertEquals(null, completed.errorMessage)
            assertEquals(2, completed.conversation.messages.size)
            withTimeout(30_000) { workerCompletions.receive() }
            val firstRow = dao.memoryRuntimeOperationsForConversation(conversationId).single()
            assertEquals(1, firstRow.coreOwnerGeneration)
            assertEquals(1L, dao.memoryRuntimeGeneration(conversationId)?.sourceGeneration)
            assertEquals("ACKNOWLEDGED", dao.memoryRuntimeOperation(firstRow.operationId)?.state)
            assertEquals("MemoryRuntimeOutboxRow([REDACTED])", firstRow.toString())
            assertTrue(dao.message(firstRow.userMessageId)?.encryptedBody != SYNTHETIC_FORMAL_MEMORY_PROMPT)
            val memoryForBlockedCloud = memoryContextPort.contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT)
            assertEquals(1, memoryForBlockedCloud.size)
            val blockedSendId = "formal-memory-cloud-blocked-${UUID.randomUUID()}"
            val blockedRequest = ModelChatRequest(
                conversationId = conversationId,
                message = SYNTHETIC_FORMAL_MEMORY_PROMPT,
                sendId = blockedSendId,
                classification = DataClassification.PUBLIC,
                context = memoryForBlockedCloud,
                bodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
                selectedModelId = "unapproved/cloud-model",
            )
            val blockedAuthorization = checkNotNull(memoryContextPort.authorizeForDispatch(blockedRequest))
            val cloudContract = EgressContract(
                conversationId = conversationId,
                currentMessageId = blockedSendId,
                origin = DataOrigin.USER_AUTHORED,
                classification = DataClassification.PUBLIC,
                destination = "https://ollama.com/api/chat",
                plannedBody = SYNTHETIC_FORMAL_MEMORY_PROMPT,
                context = memoryForBlockedCloud,
                preparation = PayloadPreparation.RAW,
                explicitSendIntentAtMillis = nowMs,
                expiresAtMillis = nowMs + 60_000,
                selectedModelId = "unapproved/cloud-model",
                target = EgressTarget.CLOUD,
                plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
            )
            val blockedCloudRequest = blockedRequest.copy(
                memoryDispatchAuthorization = blockedAuthorization,
                egressContract = cloudContract,
            )
            assertFalse(checkNotNull(blockedAuthorization).consume(blockedCloudRequest))
            blockedAuthorization.cancel()
            assertEquals(
                EgressContractDecision.SOURCE_LINEAGE_DENIED,
                ChatEgressGate.evaluate(cloudContract, nowMs).decision,
            )

            chat.updateInput(SYNTHETIC_FORMAL_MEMORY_PROMPT)
            chat.sendMessage()
            val secondCompleted = withTimeout(30_000) {
                chat.state.first { state ->
                    state.conversation.messages.count { it.role == MessageRole.ASSISTANT } == 2 &&
                        !state.isLoading && !state.isFinalizing
                }
            }
            assertEquals(null, secondCompleted.errorMessage)
            assertEquals(4, secondCompleted.conversation.messages.size)
            withTimeout(30_000) { workerCompletions.receive() }
            val outboxRows = dao.memoryRuntimeOperationsForConversation(conversationId)
            assertEquals(2, outboxRows.size)
            assertTrue(outboxRows.all { it.state == "ACKNOWLEDGED" })
            assertEquals(2, dispatchedRequests.size)
            val dispatchedMemory = dispatchedRequests.last().context.single { it.carriesMemoryMetadata() }
            assertTrue(dispatchedMemory.isVerifiedMemoryFor(conversationId, nowMs))
            assertEquals(EgressTarget.LOCAL_DEMO, dispatchedRequests.last().egressContract?.target)
            assertTrue(dispatchedRequests.last().memoryDispatchAuthorization?.crossedBoundary() == true)
            val usageRows = database.usageDao().allLedgerRows()
            assertEquals(2, usageRows.size)
            assertTrue(usageRows.all {
                it.usageStatus == UsageLedgerState.SETTLED.name &&
                    it.providerInputTokens == 8L && it.providerOutputTokens == 5L &&
                    it.costStatus == CostEstimationStatus.UNKNOWN.name
            })

            val listed = managementRepository.list() as MemoryManagementReadResult.Ready
            assertEquals(2, listed.snapshot.records.size)
            val records = listed.snapshot.records
            assertTrue(records.all { it.summary == "Synthetic runtime memory: S1-02 synthetic runtime check" })
            assertTrue(records.all { it.classification == "PUBLIC" })
            assertTrue(records.all { checkNotNull(it.expiresAtMs) > checkNotNull(it.createdAtMs) })

            val searched = managementRepository.search("runtime") as MemoryManagementReadResult.Ready
            assertEquals(records.map { it.memoryId }.toSet(), searched.snapshot.records.map { it.memoryId }.toSet())
            val record = records.first()
            val deleted = managementRepository.delete(record.memoryId, listed.snapshot.generation)
            assertEquals(MemoryManagementMutationResult.Applied(listed.snapshot.generation + 1), deleted)
            assertEquals(
                MemoryManagementMutationResult.StaleGeneration,
                managementRepository.delete(records.last().memoryId, listed.snapshot.generation),
            )
            assertEquals(1, (managementRepository.list() as MemoryManagementReadResult.Ready).snapshot.records.size)
            val staleAuth = SyntheticFormalMemoryRuntimeOwnerAuthenticator(
                history,
                clock,
                coreGeneration = coreGeneration,
            )
            assertTrue(outboxRows.all { staleAuth.authorize(it) == null })
            val remainingContext = memoryContextPort.contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT)
            assertEquals(1, remainingContext.size)
            assertTrue(remainingContext.single().isVerifiedMemoryFor(conversationId, nowMs))
            val forgotten = managementRepository.forget(listed.snapshot.generation + 1)
            assertEquals(MemoryManagementMutationResult.Applied(listed.snapshot.generation + 2), forgotten)
            val afterForget = managementRepository.list() as MemoryManagementReadResult.Ready
            assertTrue(afterForget.snapshot.records.isEmpty())
            assertTrue((managementRepository.search(SYNTHETIC_FORMAL_MEMORY_PROMPT) as MemoryManagementReadResult.Ready).snapshot.records.isEmpty())
            assertTrue(memoryContextPort.contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT).isEmpty())
            assertTrue(outboxRows.all { staleAuth.authorize(it) == null })
        } finally {
            workerCompletions.close()
            ownedEmbeddedPort?.close()
            database.close()
            runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply {
                    load(null)
                    if (containsAlias(cipherAlias)) deleteEntry(cipherAlias)
                }
            }
        }
    }

}

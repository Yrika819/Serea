package app.serea.android

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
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
import uniffi.serea_android_bridge.close as closeCore
import uniffi.serea_android_bridge.initialize as initializeCore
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
        val corePath = File(context.cacheDir, "formal-memory-runtime-${UUID.randomUUID()}.sqlite").absolutePath
        val coreHandle = initializeCore(corePath)
        val nowMs = System.currentTimeMillis()
        val coreGeneration = SyntheticMemoryRuntimeCoreGenerationPort {
            syntheticMemoryRuntimeGeneration(coreHandle, "synthetic-memory-list-v1", nowMs.toULong()).toLong()
        }
        val conversationId = "conversation-${UUID.randomUUID()}"
        val cipherAlias = "formal-runtime-${UUID.randomUUID()}"
        val workerReports = Channel<MemoryRuntimeOutboxWorkerReport>(Channel.UNLIMITED)
        try {
            val dao = database.historyDao()
            val history = ConversationRepository(
                dao,
                KeystoreAesGcm(cipherAlias),
            )
            history.create(conversationId, "Synthetic runtime conversation", now = nowMs)
            val clock = MemoryRuntimeClock { nowMs }
            val baseIdentity = SyntheticFormalMemoryRuntimeIdentityPort(history, coreGeneration = coreGeneration)
            val outboxRows = mutableListOf<MemoryRuntimeOutboxRow>()
            val identityFailures = mutableListOf<String>()
            val identityPort = MemoryRuntimeOutboxIdentityPort { turn, sourceGeneration ->
                try {
                    baseIdentity.identityFor(turn, sourceGeneration).also(outboxRows::add)
                } catch (failure: Exception) {
                    identityFailures += "${failure::class.simpleName}: ${failure.message}"
                    throw failure
                }
            }
            val store = RoomMemoryRuntimeOutboxStore(dao)
            val processor = MemoryRuntimeOutboxProcessor(
                store = store,
                ownerAuthenticator = SyntheticFormalMemoryRuntimeOwnerAuthenticator(
                    history,
                    clock,
                    coreGeneration = coreGeneration,
                ),
                core = SyntheticFormalMemoryRuntimeCorePort({ coreHandle }, history, clock),
                clock = clock,
            )
            val worker = MemoryRuntimeOutboxWorker(
                store = store,
                processor = processor,
                clock = clock,
                leaseDurationMs = 60_000,
                maxBatchSize = 4,
                leaseTokenFactory = { "formal-runtime-lease-$it" },
            )
            val dispatchedRequests = mutableListOf<ModelChatRequest>()
            val managementRepository = SyntheticFormalMemoryManagementRepository(
                coreHandle = { coreHandle },
                clock = clock,
            )
            val memoryContextPort = SyntheticFormalMemoryContextProvider(
                database = database,
                history = history,
                memory = managementRepository,
                coreGeneration = coreGeneration,
                clock = clock,
            )
            val localDemo = DemoChatComposition.create(
                usage = UsageRepository(database.usageDao()) { nowMs },
                demoPort = object : ModelChatPort {
                    override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                        dispatchedRequests += request
                        return ModelChatResponse(
                            "Demo response: synthetic fixture only.",
                            usage = ProviderUsage(inputTokens = 8, outputTokens = 5),
                        )
                    }
                },
                clock = { Instant.ofEpochMilli(nowMs) },
            )
            val chat = ChatViewModel(
                modelChat = localDemo,
                historyRepository = history,
                initialConversation = Conversation(
                    id = conversationId,
                    createdAt = Instant.ofEpochMilli(nowMs),
                ),
                completedTurnObserver = CompletedTurnObserver { completed ->
                    assertEquals(conversationId, completed.conversationId)
                    workerReports.send(worker.processDue())
                },
                memoryContextPort = memoryContextPort,
                memoryRuntimeOutboxIdentityPort = identityPort,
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
            assertTrue("Memory outbox identity failed: $identityFailures", identityFailures.isEmpty())
            val firstWorkerReport = withTimeout(30_000) { workerReports.receive() }
            val firstRow = outboxRows.single()
            assertEquals(1, firstRow.coreOwnerGeneration)
            assertEquals(1L, dao.memoryRuntimeGeneration(conversationId)?.sourceGeneration)
            assertEquals(listOf(MemoryRuntimeProcessingOutcome.ACKNOWLEDGED), firstWorkerReport.outcomes)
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
            val secondWorkerReport = withTimeout(30_000) { workerReports.receive() }
            assertEquals(2, outboxRows.size)
            assertEquals(listOf(MemoryRuntimeProcessingOutcome.ACKNOWLEDGED), secondWorkerReport.outcomes)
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
            workerReports.close()
            database.close()
            closeCore(coreHandle)
            runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply {
                    load(null)
                    if (containsAlias(cipherAlias)) deleteEntry(cipherAlias)
                }
            }
        }
    }

}

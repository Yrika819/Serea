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
        val databaseName = "formal-memory-runtime-${UUID.randomUUID()}.db"
        val cipherAlias = "formal-memory-runtime-${UUID.randomUUID()}"
        val database = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, databaseName)
            .addMigrations(
                SereaHistoryDatabase.MIGRATION_1_2,
                SereaHistoryDatabase.MIGRATION_2_3,
                SereaHistoryDatabase.MIGRATION_3_4,
                SereaHistoryDatabase.MIGRATION_4_5,
                SereaHistoryDatabase.MIGRATION_5_6,
                SereaHistoryDatabase.MIGRATION_6_7,
                SereaHistoryDatabase.MIGRATION_7_8,
                SereaHistoryDatabase.MIGRATION_8_9,
                SereaHistoryDatabase.MIGRATION_9_10,
                SereaHistoryDatabase.MIGRATION_10_11,
                SereaHistoryDatabase.MIGRATION_11_12,
                SereaHistoryDatabase.MIGRATION_12_13,
                SereaHistoryDatabase.MIGRATION_13_14,
                SereaHistoryDatabase.MIGRATION_14_15,
            )
            .build()
        val scheduler = SyntheticFormalMemoryRuntimeScheduler(context, databaseName, cipherAlias)
        val nowMs = System.currentTimeMillis()
        val conversationId = "conversation-${UUID.randomUUID()}"
        val independentConversationId = "conversation-${UUID.randomUUID()}"
        val conversationIds = setOf(conversationId, independentConversationId)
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
            assertRoomWalHealthy(database, "before synthetic outbox operations")
            val diagnosticBase = ChatSessionComposition(
                modelChatPort = EmbeddedCoreChatComposition.create(context, fixtureProvider),
                historyRepository = null,
                usageRepository = null,
                embeddedCoreDiagnostic = true,
            )
            val wiredSession = checkNotNull(SyntheticMemoryRuntimeChatSessionFactoryLoader.loadOrNull())
                .connect(context, diagnosticBase, database, KeystoreAesGcm(cipherAlias), scheduler)
            assertNotNull(wiredSession.historyRepository)
            assertNotNull(wiredSession.usageRepository)
            assertNotNull(wiredSession.memoryRuntimeOutboxIdentityPort)
            assertNotNull(wiredSession.completedTurnObserver)
            assertNotNull(wiredSession.memoryManagementRepository)
            assertNotNull(wiredSession.memoryContextPort)
            assertTrue(wiredSession.memoryRuntimeWakeScheduler === scheduler)
            assertNotNull(wiredSession.memoryRuntimeOutboxWorkPort)
            assertTrue(scheduler.hasDurableJob(SyntheticFormalMemoryRuntimeScheduler.PERIODIC_JOB_ID))
            val jobScheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
            val periodicJob = jobScheduler.getPendingJob(SyntheticFormalMemoryRuntimeScheduler.PERIODIC_JOB_ID)
            assertNotNull("The persisted periodic job must be inspectable", periodicJob)
            val periodicToken = periodicJob?.extras?.getString(
                SyntheticFormalMemoryRuntimeScheduler.EXTRA_SCHEDULE_TOKEN,
            )
            assertTrue("The persisted periodic job must carry an opaque UUID token", !periodicToken.isNullOrEmpty())
            assertEquals(periodicToken, UUID.fromString(periodicToken).toString())

            scheduler.onRecoveryNeeded(SyntheticFormalMemoryRuntimeScheduler.MAX_WAKE_DELAY_MS)
            val firstOneShot = jobScheduler.getPendingJob(SyntheticFormalMemoryRuntimeScheduler.ONE_SHOT_JOB_ID)
            assertNotNull("The deferred one-shot job must be inspectable", firstOneShot)
            val firstOneShotToken = firstOneShot?.extras?.getString(
                SyntheticFormalMemoryRuntimeScheduler.EXTRA_SCHEDULE_TOKEN,
            )
            assertTrue("The one-shot job must carry a schedule token", !firstOneShotToken.isNullOrEmpty())
            assertEquals(firstOneShotToken, UUID.fromString(firstOneShotToken).toString())
            scheduler.onRecoveryNeeded(SyntheticFormalMemoryRuntimeScheduler.MAX_WAKE_DELAY_MS)
            val replacementOneShot = jobScheduler.getPendingJob(SyntheticFormalMemoryRuntimeScheduler.ONE_SHOT_JOB_ID)
            assertNotNull("The replacement one-shot job must be inspectable", replacementOneShot)
            val replacementToken = replacementOneShot?.extras?.getString(
                SyntheticFormalMemoryRuntimeScheduler.EXTRA_SCHEDULE_TOKEN,
            )
            assertTrue("The replacement one-shot job must carry a schedule token", !replacementToken.isNullOrEmpty())
            assertEquals(replacementToken, UUID.fromString(replacementToken).toString())
            assertTrue("Replacing one-shot work must issue a different token", replacementToken != firstOneShotToken)

            val dao = database.historyDao()
            val history = wiredSession.historyRepository as ConversationRepository
            history.create(conversationId, "Synthetic runtime conversation", now = nowMs)
            history.create(independentConversationId, "Independent synthetic conversation", now = nowMs)
            val clock = AndroidMemoryRuntimeClock(context)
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
            val completedTurnObserver = CompletedTurnObserver { completed ->
                assertTrue(completed.conversationId in conversationIds)
                checkNotNull(wiredSession.completedTurnObserver).onCompleted(completed)
                workerCompletions.send(Unit)
            }
            val chat = ChatViewModel(
                modelChat = wiredSession.modelChatPort,
                historyRepository = history,
                usageRepository = wiredSession.usageRepository,
                initialConversation = Conversation(
                    id = conversationId,
                    createdAt = Instant.ofEpochMilli(nowMs),
                ),
                completedTurnObserver = completedTurnObserver,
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
            assertTrue(scheduler.hasDurableJob(SyntheticFormalMemoryRuntimeScheduler.ONE_SHOT_JOB_ID))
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

            val independentChat = ChatViewModel(
                modelChat = wiredSession.modelChatPort,
                historyRepository = history,
                usageRepository = wiredSession.usageRepository,
                initialConversation = Conversation(
                    id = independentConversationId,
                    createdAt = Instant.ofEpochMilli(nowMs),
                ),
                completedTurnObserver = completedTurnObserver,
                memoryContextPort = memoryContextPort,
                memoryRuntimeOutboxIdentityPort = checkNotNull(wiredSession.memoryRuntimeOutboxIdentityPort),
            )
            independentChat.updateInput(SYNTHETIC_FORMAL_MEMORY_PROMPT)
            independentChat.sendMessage()
            val independentCompleted = withTimeout(30_000) {
                independentChat.state.first { state ->
                    state.conversation.messages.any { it.role == MessageRole.ASSISTANT } &&
                        !state.isLoading && !state.isFinalizing
                }
            }
            assertEquals(null, independentCompleted.errorMessage)
            assertEquals(2, independentCompleted.conversation.messages.size)
            withTimeout(30_000) { workerCompletions.receive() }
            val independentOutboxRows = dao.memoryRuntimeOperationsForConversation(independentConversationId)
            assertEquals(1, independentOutboxRows.size)
            assertEquals("ACKNOWLEDGED", independentOutboxRows.single().state)
            val allOutboxRows = outboxRows + independentOutboxRows

            assertEquals(3, dispatchedRequests.size)
            val dispatchedMemory = dispatchedRequests[1].context.single { it.carriesMemoryMetadata() }
            assertTrue(dispatchedMemory.isVerifiedMemoryFor(conversationId, nowMs))
            assertEquals(EgressTarget.LOCAL_DEMO, dispatchedRequests[1].egressContract?.target)
            assertTrue(dispatchedRequests[1].memoryDispatchAuthorization?.crossedBoundary() == true)
            val independentDispatchedMemory = dispatchedRequests[2].context.single { it.carriesMemoryMetadata() }
            assertTrue(independentDispatchedMemory.isVerifiedMemoryFor(independentConversationId, nowMs))
            assertEquals(EgressTarget.LOCAL_DEMO, dispatchedRequests[2].egressContract?.target)
            assertTrue(dispatchedRequests[2].memoryDispatchAuthorization?.crossedBoundary() == true)
            val usageRows = database.usageDao().allLedgerRows()
            assertEquals(3, usageRows.size)
            assertTrue(usageRows.all {
                it.usageStatus == UsageLedgerState.SETTLED.name &&
                    it.providerInputTokens == 8L && it.providerOutputTokens == 5L &&
                    it.costStatus == CostEstimationStatus.UNKNOWN.name
            })

            val conversationMemory = memoryContextPort.contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT)
            val independentMemory = memoryContextPort.contextFor(independentConversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT)
            assertEquals(1, conversationMemory.size)
            assertTrue(conversationMemory.single().isVerifiedMemoryFor(conversationId, nowMs))
            assertEquals(conversationId, conversationMemory.single().sourceConversationId)
            assertEquals(1, independentMemory.size)
            assertTrue(independentMemory.single().isVerifiedMemoryFor(independentConversationId, nowMs))
            assertEquals(independentConversationId, independentMemory.single().sourceConversationId)

            val listed = managementRepository.list() as MemoryManagementReadResult.Ready
            assertEquals(3, listed.snapshot.records.size)
            val records = listed.snapshot.records
            assertTrue(records.all { it.summary == "Synthetic runtime memory: S1-02 synthetic runtime check" })
            assertTrue(records.all { it.classification == "PUBLIC" })
            assertTrue(records.all { checkNotNull(it.expiresAtMs) > checkNotNull(it.createdAtMs) })

            val searched = managementRepository.search("runtime") as MemoryManagementReadResult.Ready
            assertEquals(records.map { it.memoryId }.toSet(), searched.snapshot.records.map { it.memoryId }.toSet())
            val deletionCoordinator = checkNotNull(wiredSession.memoryRuntimeDeletionCoordinator)
            history.delete(conversationId, nowMs)
            val deletionIntent = checkNotNull(dao.pendingMemoryRuntimeDeletion(conversationId))
            assertTrue(deletionIntent.isValid())
            assertEquals("PENDING", deletionIntent.state)
            assertTrue(scheduler.hasDurableJob(SyntheticFormalMemoryRuntimeScheduler.ONE_SHOT_JOB_ID))
            assertEquals(2L, deletionIntent.sourceGeneration)
            assertEquals(3L, deletionIntent.tombstoneGeneration)
            assertTrue(dao.messages(conversationId).isEmpty())
            assertTrue(memoryContextPort.contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT).isEmpty())
            assertTrue(deletionCoordinator.recoverPending())
            val completedDeletion = checkNotNull(dao.memoryRuntimeDeletion(deletionIntent.operationId))
            assertEquals("COMPLETE", completedDeletion.state)
            assertTrue(checkNotNull(completedDeletion.nativeOwnerGeneration) > 0)

            val afterSourceDeletion = managementRepository.list() as MemoryManagementReadResult.Ready
            assertEquals(1, afterSourceDeletion.snapshot.records.size)
            val survivingContext = memoryContextPort.contextFor(
                independentConversationId,
                SYNTHETIC_FORMAL_MEMORY_PROMPT,
            )
            assertEquals(1, survivingContext.size)
            assertTrue(survivingContext.single().isVerifiedMemoryFor(independentConversationId, nowMs))
            assertEquals(independentConversationId, survivingContext.single().sourceConversationId)
            val remainingRecord = afterSourceDeletion.snapshot.records.single()
            val deletedItem = managementRepository.delete(
                remainingRecord.memoryId,
                afterSourceDeletion.snapshot.generation,
            )
            assertEquals(
                MemoryManagementMutationResult.Applied(afterSourceDeletion.snapshot.generation + 1),
                deletedItem,
            )
            assertEquals(
                MemoryManagementMutationResult.Applied(afterSourceDeletion.snapshot.generation + 1),
                managementRepository.delete(remainingRecord.memoryId, afterSourceDeletion.snapshot.generation),
            )
            assertEquals(
                MemoryManagementMutationResult.StaleGeneration,
                managementRepository.delete("memory-stale-generation-probe", afterSourceDeletion.snapshot.generation),
            )
            val afterItemDeletion = managementRepository.list() as MemoryManagementReadResult.Ready
            assertTrue(afterItemDeletion.snapshot.records.isEmpty())
            val staleAuth = SyntheticFormalMemoryRuntimeOwnerAuthenticator(
                history,
                clock,
                coreGeneration = coreGeneration,
            )
            assertTrue(allOutboxRows.all { staleAuth.authorize(it) == null })
            assertTrue(memoryContextPort.contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT).isEmpty())
            assertTrue(memoryContextPort.contextFor(independentConversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT).isEmpty())
            val forgotten = managementRepository.forget(afterItemDeletion.snapshot.generation)
            assertEquals(MemoryManagementMutationResult.Applied(afterItemDeletion.snapshot.generation + 1), forgotten)
            val afterForget = managementRepository.list() as MemoryManagementReadResult.Ready
            assertTrue(afterForget.snapshot.records.isEmpty())
            assertTrue((managementRepository.search(SYNTHETIC_FORMAL_MEMORY_PROMPT) as MemoryManagementReadResult.Ready).snapshot.records.isEmpty())
            assertTrue(memoryContextPort.contextFor(conversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT).isEmpty())
            assertTrue(memoryContextPort.contextFor(independentConversationId, SYNTHETIC_FORMAL_MEMORY_PROMPT).isEmpty())
            assertTrue(allOutboxRows.all { staleAuth.authorize(it) == null })
            assertRoomWalHealthy(database, "after synthetic outbox and recovery operations")
        } finally {
            scheduler.cancel()
            workerCompletions.close()
            ownedEmbeddedPort?.close()
            database.close()
            context.deleteDatabase(databaseName)
            runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply {
                    load(null)
                    if (containsAlias(cipherAlias)) deleteEntry(cipherAlias)
                }
            }
        }
    }

}

private fun assertRoomWalHealthy(database: SereaHistoryDatabase, phase: String) {
    val raw = database.openHelper.writableDatabase
    raw.query("PRAGMA journal_mode").use { cursor ->
        assertTrue("$phase: journal_mode must return a row", cursor.moveToFirst())
        assertEquals("$phase: Room must use SQLite WAL for the file-backed synthetic DB", "wal", cursor.getString(0))
    }
    raw.query("PRAGMA wal_checkpoint(PASSIVE)").use { cursor ->
        assertTrue("$phase: WAL checkpoint must return a row", cursor.moveToFirst())
        assertEquals("$phase: PASSIVE checkpoint must not be busy", 0, cursor.getInt(0))
        assertTrue("$phase: checkpointed frames cannot exceed WAL frames", cursor.getInt(1) >= cursor.getInt(2))
    }
    raw.query("PRAGMA integrity_check").use { cursor ->
        assertTrue("$phase: integrity_check must return a row", cursor.moveToFirst())
        assertEquals("$phase: synthetic Room database must remain consistent", "ok", cursor.getString(0))
    }
}

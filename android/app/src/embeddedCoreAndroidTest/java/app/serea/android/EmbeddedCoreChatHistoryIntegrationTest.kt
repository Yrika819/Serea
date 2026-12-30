package app.serea.android

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.serea.android.core.EmbeddedCoreAdapter
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.serea_android_bridge.syntheticMemoryDeleteConversation
import uniffi.serea_android_bridge.syntheticMemoryProcessAndFindFixture
import uniffi.serea_android_bridge.syntheticMemoryQueueCompletedChat
import uniffi.serea_android_bridge.syntheticMemoryQueueCompletedChatText

/** Synthetic Chat -> real Embedded Core -> loopback model -> encrypted Room history. */
@RunWith(AndroidJUnit4::class)
class EmbeddedCoreChatHistoryIntegrationTest {
    @Test
    fun completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply() =
        synchronized(app.serea.android.core.EmbeddedCoreTestLock.monitor) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val databaseName = "synthetic-joined-${java.util.UUID.randomUUID()}.db"
            var database = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, databaseName).build()
            var usage = UsageRepository(database.usageDao())
            val alias = "core-chat-history-${java.util.UUID.randomUUID()}"
            var history = ConversationRepository(database.historyDao(), KeystoreAesGcm(alias), recordSyntheticCompletions = true)
            fun rebindRepositoriesAfterDatabaseReopen() {
                history = ConversationRepository(database.historyDao(), KeystoreAesGcm(alias), recordSyntheticCompletions = true)
                usage = UsageRepository(database.usageDao())
            }
            val memoryScheduler = SyntheticMemoryOutboxScheduler(context, databaseName, alias)
            val conversationId = "synthetic-chat-core-${java.util.UUID.randomUUID()}"
            val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
            val clientCertificates = HandshakeCertificates.Builder()
                .addTrustedCertificate(certificate.certificate).build()
            val server = MockWebServer().apply {
                useHttps(serverCertificates.sslSocketFactory(), false)
                start()
            }
            val core = EmbeddedCoreAdapter(context)
            val coreHealthyAtDispatch = AtomicBoolean(false)
            val dispatchFailure = AtomicReference<Throwable?>(null)
            val requestBodies = java.util.concurrent.CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestBodies += request.body.readUtf8()
                    if (requestBodies.size == 1) {
                        try {
                            coreHealthyAtDispatch.set(
                                core.getStatus().get(10, TimeUnit.SECONDS) &&
                                    core.schemaVersion().get(10, TimeUnit.SECONDS) > 0u,
                            )
                        } catch (failure: Exception) {
                            dispatchFailure.set(failure)
                            return MockResponse().setResponseCode(500)
                        }
                    }
                    return MockResponse().setBody(
                        """{"message":{"content":"synthetic core chat reply"},"done":true,"prompt_eval_count":7,"eval_count":3}""",
                    )
                }
            }

            var coreChat: EmbeddedCoreModelChatPort? = null
            var reopenedCore: EmbeddedCoreAdapter? = null
            var classificationBeforeTestAttestation: String? = null
            val completedObserverFinished = CompletableDeferred<Unit>()
            try {
                runBlocking { history.create(conversationId, "Synthetic Core Chat") }
                memoryScheduler.scheduleStartupRecovery()
                val recoveryJob = checkNotNull(
                    context.getSystemService(android.app.job.JobScheduler::class.java)
                        .getPendingJob(SyntheticMemoryOutboxScheduler.PERIODIC_JOB_ID),
                )
                assertTrue(recoveryJob.isPersisted)
                runBlocking {
                    val jobScheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
                    try {
                        withTimeout(30_000) {
                            while (jobScheduler.getPendingJob(SyntheticMemoryOutboxScheduler.STARTUP_JOB_ID) != null) {
                                kotlinx.coroutines.delay(250)
                            }
                        }
                    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                        throw AssertionError(
                            "Synthetic startup job did not drain: pending=${jobScheduler.allPendingJobs.map { it.id }}",
                            timeout,
                        )
                    }
                }
                val catalogNow = Instant.parse("2026-11-29T12:00:00Z")
                val loopbackHttp = MockHttpChatPort(server.url("/api/chat"), clientCertificates)
                val dispatchedRequests = java.util.concurrent.CopyOnWriteArrayList<ModelChatRequest>()
                val gatedLoopbackPort = object : ModelChatPort {
                    override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                        val contract = checkNotNull(request.egressContract) { "Loopback provider received no Egress contract." }
                        val evaluation = ChatEgressGate.evaluate(contract, System.currentTimeMillis())
                        check(evaluation.decision == EgressContractDecision.APPROVED) {
                            "Loopback provider rejected Egress: ${evaluation.decision}."
                        }
                        check(evaluation.payload?.target == EgressTarget.LOCAL_DEMO) {
                            "Loopback provider received payload target ${evaluation.payload?.target}."
                        }
                        val hasMemory = request.context.any { it.carriesMemoryMetadata() }
                        check(if (hasMemory) request.memoryDispatchAuthorization?.crossedBoundary() == true
                            else request.memoryDispatchAuthorization == null) {
                            "Loopback provider received an invalid Memory dispatch-boundary state."
                        }
                        dispatchedRequests += request
                        return loopbackHttp.send(request)
                    }
                }
                fun routedPortForCurrentDatabase(): ModelChatPort = DemoChatComposition.create(
                    usage = usage,
                    demoPort = gatedLoopbackPort,
                    clock = { catalogNow },
                )
                var routed = routedPortForCurrentDatabase()
                coreChat = EmbeddedCoreChatComposition.create(context, routed)
                val viewModel = ChatViewModel(
                    coreChat,
                    history,
                    usage,
                    initialConversation = Conversation(conversationId),
                    completedTurnObserver = CompletedTurnObserver { turn ->
                        val user = checkNotNull(database.historyDao().message(turn.userMessageId))
                        classificationBeforeTestAttestation = user.classification
                        database.historyDao().putMessage(user.copy(classification = DataClassification.PUBLIC.name))
                        memoryScheduler.onCompleted(turn)
                        completedObserverFinished.complete(Unit)
                    },
                )
                viewModel.updateInput("Synthetic preference: Kyoto")
                viewModel.sendMessage()

                runBlocking {
                    try {
                        withTimeout(30_000) {
                            viewModel.state.first {
                                !it.isLoading && it.conversation.messages.any { message -> message.role == MessageRole.ASSISTANT }
                            }
                        }
                    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                        val state = viewModel.state.value
                        throw AssertionError(
                            "Synthetic Chat response timed out: loopbackRequests=${server.requestCount}, " +
                                "capturedBodies=${requestBodies.size}, coreHealthyAtDispatch=${coreHealthyAtDispatch.get()}, " +
                                "dispatchFailure=${dispatchFailure.get()?.javaClass?.simpleName}, " +
                                "loading=${state.isLoading}, roles=${state.conversation.messages.map { it.role }}, " +
                                "error=${state.errorMessage}, observerCompleted=${completedObserverFinished.isCompleted}",
                            timeout,
                        )
                    }
                    try {
                        withTimeout(10_000) { completedObserverFinished.await() }
                    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                        throw AssertionError(
                            "Synthetic completion observer timed out: loopbackRequests=${server.requestCount}, " +
                                "coreHealthyAtDispatch=${coreHealthyAtDispatch.get()}, " +
                                "dispatchFailure=${dispatchFailure.get()?.javaClass?.simpleName}",
                            timeout,
                        )
                    }
                    val saved = history.get(conversationId)!!
                    assertEquals(listOf("COMPLETED", "COMPLETED"), saved.messages.map { it.status })
                    assertEquals(listOf("Synthetic preference: Kyoto", "synthetic core chat reply"), saved.messages.map { it.text })
                    // Test-only attestation: normal Chat stores UNKNOWN and must not be auto-promoted.
                    val syntheticUser = database.historyDao().messages(conversationId).single { it.id == saved.messages[0].id }
                    assertEquals("UNKNOWN", classificationBeforeTestAttestation)
                    assertEquals(DataClassification.PUBLIC.name, syntheticUser.classification)
                    assertTrue(coreHealthyAtDispatch.get())
                    assertEquals(1, server.requestCount)
                    assertEquals(1L, usage.snapshot().dailyRequests)
                    val ledger = database.usageDao().ledger(saved.messages.first().id)!!
                    assertEquals("SETTLED", ledger.usageStatus)
                    assertEquals(7L, ledger.providerInputTokens)
                    assertEquals(3L, ledger.providerOutputTokens)
                    // Release the foreground Core owner so the persisted job can open its isolated worker process.
                    runBlocking { checkNotNull(coreChat).close() }
                    coreChat = null
                    val jobScheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
                    withTimeout(120_000) {
                        while (database.historyDao().completedTurn(saved.messages[0].id)?.state != "COMPLETED" ||
                            jobScheduler.getPendingJob(SyntheticMemoryOutboxScheduler.ONE_SHOT_JOB_ID) != null
                        ) {
                            kotlinx.coroutines.delay(250)
                        }
                    }
                    // Subsequent claim/ack fault tests drive the worker manually and must not race
                    // the already-verified JobScheduler trigger or its periodic safety net.
                    memoryScheduler.cancel()
                    // Reopen the real Core after automatic outbox completion for durable Memory search.
                    database.close()
                    database = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, databaseName).build()
                    rebindRepositoriesAfterDatabaseReopen()
                    var outbox = database.historyDao()
                    val event = checkNotNull(outbox.completedTurn(saved.messages[0].id))
                    assertEquals("COMPLETED", event.state)
                    assertEquals(conversationId, event.conversationId)
                    assertEquals(saved.messages[0].id, event.userMessageId)
                    assertEquals(saved.messages[1].id, event.assistantMessageId)
                    val reopened = EmbeddedCoreAdapter(context)
                    reopenedCore = reopened
                    val reopenedHandle = reopened.initialize().get(10, TimeUnit.SECONDS)
                    assertTrue(reopened.getStatus().get(10, TimeUnit.SECONDS))
                    val secondExpected = syntheticMemoryQueueCompletedChatText(reopenedHandle, "synthetic-chat-second", "b1", "b2", 1uL, 1u, "Synthetic preference: Lisbon", "PUBLIC", "USER_AUTHORED")
                    val memoryContext = checkNotNull(
                        SyntheticMemoryContextProvider(database, reopenedHandle, KeystoreAesGcm(alias))
                            .read(reopenedHandle, "synthetic-chat-followup", "Kyoto"),
                    )
                    assertEquals(DataClassification.PUBLIC, memoryContext.classification)
                    assertEquals(DataOrigin.MEMORY, memoryContext.origin)
                    assertEquals(setOf(DataOrigin.MEMORY, DataOrigin.USER_AUTHORED), memoryContext.sourceLineage)
                    assertEquals(saved.messages[0].id, memoryContext.sourceMessageId)
                    assertEquals(conversationId, memoryContext.conversationId)
                    assertEquals(conversationId, memoryContext.sourceConversationId)
                    val memoryProvenance = checkNotNull(memoryContext.memoryProvenance)
                    assertEquals("synthetic-chat-followup", memoryProvenance.targetConversationId)
                    assertTrue(memoryProvenance.operationId.startsWith("core-p7-dev-"))
                    assertEquals(1L, memoryProvenance.sourceGeneration)
                    val memoryId = checkNotNull(memoryContext.memoryId)
                    assertTrue(memoryContext.text.contains("Kyoto"))
                    val requestId = syntheticMemoryQueueCompletedChatText(
                        reopenedHandle, conversationId, saved.messages[0].id, saved.messages[1].id,
                        1uL, 1u, "Synthetic preference: Kyoto", "PUBLIC", "USER_AUTHORED",
                    )
                    assertTrue(requestId.startsWith("core-p7-dev-"))
                    val egress = ChatEgressGate.evaluate(EgressContract(
                        conversationId = "synthetic-chat-followup", currentMessageId = "synthetic-followup-send",
                        origin = DataOrigin.USER_AUTHORED, classification = DataClassification.PUBLIC,
                        destination = ChatEgressGate.LOCAL_DEMO_DESTINATION, plannedBody = "Synthetic follow-up",
                        context = listOf(memoryContext), preparation = PayloadPreparation.RAW,
                        explicitSendIntentAtMillis = null, expiresAtMillis = null,
                        selectedModelId = ChatEgressGate.LOCAL_DEMO_MODEL_ID, target = EgressTarget.LOCAL_DEMO,
                        plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
                    ), 0L)
                    assertEquals(EgressContractDecision.APPROVED, egress.decision)
                    assertTrue(runCatching { SyntheticMemoryContextProvider(database).read(reopenedHandle, "not-synthetic", "Kyoto") }.isFailure)
                    assertTrue(runCatching { SyntheticMemoryContextProvider(database).read(reopenedHandle, "synthetic-chat-followup", "unapproved") }.isFailure)
                    assertTrue(outbox.pendingCompletedTurns().isEmpty())
                    outbox.createConversationWithFirstMessage(
                        syntheticConversationRow(alias, "synthetic-chat-second", 1L),
                        syntheticPublicUserMessageRow(alias, "b1", "synthetic-chat-second", "Synthetic preference: Lisbon", 2L),
                    )
                    outbox.completePendingTurn("b1", syntheticAssistantMessageRow(alias, "b2", "synthetic-chat-second", 3L), recordCompletion = true)
                    val times = ArrayDeque(listOf(300L, 300L, 401L))
                    assertEquals(null, SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = { times.removeFirst() }).processOne(reopenedHandle, "synthetic-expired", 100L))
                    assertEquals("IN_FLIGHT", outbox.completedTurn("b1")!!.state)
                    val retried = checkNotNull(SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = { 402L }).processOne(reopenedHandle, "synthetic-retry", 100L))
                    assertEquals(secondExpected, retried.substringBefore('|'))
                    assertTrue(retried.contains("Lisbon"))
                    assertEquals("COMPLETED", outbox.completedTurn("b1")!!.state)
                    // This distinct allowlisted outbox-only fact cannot shadow Kyoto retrieval/Forget assertions below.
                    outbox.createConversationWithFirstMessage(
                        syntheticConversationRow(alias, "synthetic-chat-third", 1L),
                        syntheticPublicUserMessageRow(alias, "c1", "synthetic-chat-third", "Synthetic preference: Sapporo", 2L),
                    )
                    outbox.completePendingTurn("c1", syntheticAssistantMessageRow(alias, "c2", "synthetic-chat-third", 3L), recordCompletion = true)
                    var cancellationReachedNativeFence = false
                    val cancellation = runCatching {
                        SyntheticMemoryOutboxWorker(
                            database,
                            cipher = KeystoreAesGcm(alias),
                            clock = { 500L },
                            beforeNative = {
                                cancellationReachedNativeFence = true
                                throw kotlinx.coroutines.CancellationException("synthetic cancellation")
                            },
                        ).processOne(reopenedHandle, "synthetic-cancelled", 100L)
                    }.exceptionOrNull()
                    assertTrue(
                        "Cancellation was not reached before JNI: completedTurn=${outbox.completedTurn("c1")}, " +
                            "pending=${outbox.pendingCompletedTurns().map { it.userMessageId }}, " +
                            "unresolvedDeletion=${outbox.hasUnresolvedSyntheticDeletion()}",
                        cancellationReachedNativeFence,
                    )
                    assertTrue("Expected cancellation, got ${cancellation?.javaClass?.name}",
                        cancellation is kotlinx.coroutines.CancellationException)
                    assertEquals("IN_FLIGHT", outbox.completedTurn("c1")!!.state)
                    assertEquals(1, outbox.completedTurn("c1")!!.attempts)
                    assertTrue(checkNotNull(SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = { 601L }).processOne(reopenedHandle, "synthetic-after-cancel", 100L)).contains("|"))
                    assertEquals("COMPLETED", outbox.completedTurn("c1")!!.state)
                    val deletion = SyntheticMemoryDeletionCoordinator(database, onRecoveryNeeded = {})
                    deletion.begin("synthetic-chat-second", 700L)
                    assertTrue(outbox.hasUnresolvedSyntheticDeletion())
                    assertNull(SyntheticMemoryContextProvider(database).read(reopenedHandle, "synthetic-chat-followup", "Kyoto"))
                    assertEquals(null, SyntheticMemoryOutboxWorker(database, clock = { 701L }).processOne(reopenedHandle, "synthetic-blocked-by-deletion", 100L))
                    database.close()
                    database = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, databaseName).build()
                    rebindRepositoriesAfterDatabaseReopen()
                    outbox = database.historyDao()
                    assertTrue(outbox.hasUnresolvedSyntheticDeletion())
                    val persistedDeletion = checkNotNull(
                        outbox.prepareSyntheticDeletion("synthetic-chat-second"),
                    )
                    syntheticMemoryDeleteConversation(
                        reopenedHandle,
                        persistedDeletion.conversationId,
                        persistedDeletion.sourceGeneration.toULong(),
                        persistedDeletion.tombstoneGeneration.toULong(),
                        checkNotNull(persistedDeletion.operationId),
                    )
                    database.close()
                    database = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, databaseName).build()
                    rebindRepositoriesAfterDatabaseReopen()
                    routed = routedPortForCurrentDatabase()
                    outbox = database.historyDao()
                    assertTrue(outbox.hasUnresolvedSyntheticDeletion())
                    assertTrue(SyntheticMemoryDeletionCoordinator(database, onRecoveryNeeded = {}).recoverOne(reopenedHandle))
                    assertTrue(!outbox.hasUnresolvedSyntheticDeletion())
                    assertEquals(null, SyntheticMemoryContextProvider(database).read(reopenedHandle, "synthetic-chat-followup", "Lisbon"))
                    assertTrue(checkNotNull(SyntheticMemoryContextProvider(database, reopenedHandle, KeystoreAesGcm(alias)).read(reopenedHandle, "synthetic-chat-followup", "Kyoto")).text.contains("Kyoto"))
                    val deletedRetry = runCatching { syntheticMemoryQueueCompletedChat(reopenedHandle, "synthetic-chat-second", "b1", "b2") }.exceptionOrNull()
                    assertTrue(deletedRetry is uniffi.serea_android_bridge.BridgeException.SyntheticConversationDeleted)
                    assertTrue(!SyntheticMemoryDeletionCoordinator(database, onRecoveryNeeded = {}).recoverOne(reopenedHandle))
                    val beforeJniConversation = "synthetic-chat-before-jni"
                    outbox.createConversationWithFirstMessage(
                        syntheticConversationRow(alias, beforeJniConversation, 1L),
                        syntheticPublicUserMessageRow(alias, "bef0", beforeJniConversation, "Synthetic preference: Kyoto", 2L),
                    )
                    outbox.completePendingTurn(
                        "bef0",
                        syntheticAssistantMessageRow(alias, "a55a", beforeJniConversation, 3L),
                        recordCompletion = true,
                    )
                    var beforeJniCallbackReached = false
                    val beforeJniWorker = SyntheticMemoryOutboxWorker(
                        database,
                        cipher = KeystoreAesGcm(alias),
                        clock = { 850L },
                        beforeNative = {
                            beforeJniCallbackReached = true
                            ConversationRepository(outbox, KeystoreAesGcm(alias), recordSyntheticCompletions = true)
                                .delete(beforeJniConversation, 851L)
                        },
                    )
                    assertEquals(null, beforeJniWorker.processOne(reopenedHandle, "synthetic-delete-before-jni", 100L))
                    assertTrue(beforeJniCallbackReached)
                    assertTrue(outbox.hasUnresolvedSyntheticDeletion())
                    assertTrue(SyntheticMemoryDeletionCoordinator(database, onRecoveryNeeded = {}).recoverOne(reopenedHandle))
                    val beforeJniQueueFailure = runCatching {
                        syntheticMemoryQueueCompletedChatText(
                            reopenedHandle,
                            beforeJniConversation,
                            "bef0",
                            "a55a",
                            1uL,
                            1u,
                            "Synthetic preference: Kyoto",
                            "PUBLIC",
                            "USER_AUTHORED",
                        )
                    }.exceptionOrNull()
                    assertTrue(
                        "Expected SyntheticConversationDeleted but got ${beforeJniQueueFailure?.javaClass?.simpleName ?: "success"}",
                        beforeJniQueueFailure is uniffi.serea_android_bridge.BridgeException.SyntheticConversationDeleted,
                    )

                    outbox.createConversationWithFirstMessage(
                        syntheticConversationRow(alias, "synthetic-chat-race", 1L),
                        syntheticPublicUserMessageRow(alias, "a11", "synthetic-chat-race", "Synthetic preference: Lisbon", 2L),
                    )
                    outbox.completePendingTurn("a11", syntheticAssistantMessageRow(alias, "a12", "synthetic-chat-race", 3L), recordCompletion = true)
                    var raceCallbackReached = false
                    val raceWorker = SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = { 900L }, afterNative = {
                        raceCallbackReached = true
                        val deletionJob = CoroutineScope(Dispatchers.IO).async {
                            val raceDeletion = SyntheticMemoryDeletionCoordinator(database, onRecoveryNeeded = {})
                            ConversationRepository(outbox, KeystoreAesGcm(alias), recordSyntheticCompletions = true)
                                .delete("synthetic-chat-race", 901L)
                            raceDeletion.recoverOne(reopenedHandle)
                        }
                        try {
                            assertTrue(withTimeout(15_000L) { deletionJob.await() })
                        } finally {
                            deletionJob.cancel()
                        }
                    })
                    assertEquals(null, raceWorker.processOne(reopenedHandle, "synthetic-delete-race", 100L))
                    assertTrue("native completion callback was not reached", raceCallbackReached)
                    assertEquals(null, outbox.conversation("synthetic-chat-race"))
                    assertEquals(null, outbox.completedTurn("a11"))
                    assertEquals(null, SyntheticMemoryContextProvider(database).read(reopenedHandle, "synthetic-chat-followup", "Lisbon"))
                    assertTrue(runCatching { syntheticMemoryQueueCompletedChatText(reopenedHandle, "synthetic-chat-race", "a11", "a12", 1uL, 1u, "Synthetic preference: Lisbon", "PERSONAL", "USER_AUTHORED") }.exceptionOrNull() is uniffi.serea_android_bridge.BridgeException.SyntheticConversationDeleted)
                    outbox.insertCompletedTurn(CompletedTurnOutboxRow("missing-user", "synthetic-chat-missing", "missing-assistant"))
                    assertEquals(null, SyntheticMemoryOutboxWorker(database, clock = { 102L }).processOne(reopenedHandle, "synthetic-rejected-lease", 98L))
                    assertTrue(outbox.pendingCompletedTurns().isEmpty())
                    outbox.createConversationWithFirstMessage(
                        syntheticConversationRow(alias, "synthetic-chat-invalid", 1L),
                        syntheticPublicUserMessageRow(alias, "not-hex", "synthetic-chat-invalid", "Synthetic preference: Kyoto", 2L),
                    )
                    outbox.completePendingTurn("not-hex", syntheticAssistantMessageRow(alias, "d2", "synthetic-chat-invalid", 3L), recordCompletion = true)
                    assertEquals(null, SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = { 103L }).processOne(reopenedHandle, "synthetic-invalid-lease", 97L))
                    assertEquals("REJECTED", outbox.completedTurn("not-hex")!!.state)
                    outbox.createConversationWithFirstMessage(
                        syntheticConversationRow(alias, "synthetic-chat-unapproved", 1L),
                        syntheticPublicUserMessageRow(alias, "e1", "synthetic-chat-unapproved", "not allowlisted", 2L),
                    )
                    outbox.completePendingTurn("e1", syntheticAssistantMessageRow(alias, "e2", "synthetic-chat-unapproved", 3L), recordCompletion = true)
                    assertEquals(null, SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = { 104L }).processOne(reopenedHandle, "synthetic-unapproved-lease", 96L))
                    assertEquals("REJECTED", outbox.completedTurn("e1")!!.state)
                    outbox.createConversationWithFirstMessage(
                        syntheticConversationRow(alias, "synthetic-chat-unknown", 1L),
                        syntheticPublicUserMessageRow(alias, "f1", "synthetic-chat-unknown", "Synthetic preference: Kyoto", 2L, DataClassification.UNKNOWN.name),
                    )
                    outbox.completePendingTurn("f1", syntheticAssistantMessageRow(alias, "f2", "synthetic-chat-unknown", 3L), recordCompletion = true)
                    assertEquals(null, SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = { 105L }).processOne(reopenedHandle, "synthetic-unknown-lease", 95L))
                    assertEquals("REJECTED", outbox.completedTurn("f1")!!.state)
                    outbox.createConversationWithFirstMessage(
                        syntheticConversationRow(alias, "synthetic-chat-corrupt", 1L),
                        syntheticPublicUserMessageRow(alias, "0d1", "synthetic-chat-corrupt", "Synthetic preference: Kyoto", 2L).copy(encryptedBody = "not-ciphertext"),
                    )
                    outbox.completePendingTurn("0d1", syntheticAssistantMessageRow(alias, "0d2", "synthetic-chat-corrupt", 3L), recordCompletion = true)
                    assertEquals(null, SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = { 106L }).processOne(reopenedHandle, "synthetic-corrupt-lease", 94L))
                    assertEquals("PENDING", outbox.completedTurn("0d1")!!.state)
                    assertTrue(outbox.completedTurn("0d1")!!.nextAttemptAtMs > 106L)

                    // Query the durable synthetic Memory from the next Chat through the same Core generation.
                    reopenedCore.close().get(10, TimeUnit.SECONDS)
                    reopenedCore = null
                    val followupId = "synthetic-chat-followup"
                    val followupText = "What synthetic preference did I save about Kyoto?"
                    val followupConversation = Conversation(followupId)
                    history.create(
                        followupId,
                        "Synthetic Memory follow-up",
                        now = followupConversation.createdAt.toEpochMilli(),
                    )
                    assertNotNull(history.get(followupId))
                    val followupPortFailure = AtomicReference<Throwable?>(null)
                    val followupPort = object : ModelChatPort {
                        override suspend fun send(request: ModelChatRequest): ModelChatResponse = try {
                            routed.send(request)
                        } catch (failure: Exception) {
                            followupPortFailure.compareAndSet(null, failure)
                            throw failure
                        }
                    }
                    val followupCoreChat = EmbeddedCoreChatComposition.create(context, followupPort)
                    coreChat = followupCoreChat
                    val followupHandle = runBlocking { followupCoreChat.prepareSyntheticFixtureHandle() }
                    val followupMemory = SyntheticMemoryContextProvider(
                        database, followupHandle, KeystoreAesGcm(alias),
                    )
                    val followupViewModel = ChatViewModel(
                        followupCoreChat,
                        history,
                        usage,
                        initialConversation = followupConversation,
                        completedTurnObserver = null,
                        memoryContextPort = followupMemory,
                    )
                    followupViewModel.updateInput(followupText)
                    followupViewModel.sendMessage()
                    try {
                        withTimeout(30_000) {
                            followupViewModel.state.first {
                                !it.isLoading && it.conversation.messages.any { message -> message.role == MessageRole.ASSISTANT }
                            }
                        }
                    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                        val state = followupViewModel.state.value
                        val providerFailure = followupPortFailure.get()?.let {
                            "${it.javaClass.simpleName}: ${it.message}"
                        } ?: "none"
                        throw AssertionError(
                            "Synthetic Memory follow-up timed out: requests=${server.requestCount}, " +
                                "bodies=${requestBodies.size}, dispatches=${dispatchedRequests.size}, " +
                                "loading=${state.isLoading}, roles=${state.conversation.messages.map { it.role }}, " +
                                "error=${state.errorMessage}, providerFailure=$providerFailure",
                            timeout,
                        )
                    }
                    val memoryDispatch = dispatchedRequests[1]
                    val memoryDispatchContract = checkNotNull(memoryDispatch.egressContract)
                    assertEquals(EgressTarget.LOCAL_DEMO, memoryDispatchContract.target)
                    assertEquals("synthetic-chat-followup", memoryDispatchContract.conversationId)
                    assertMemoryContextEquivalent(memoryContext, memoryDispatch.context.single())
                    assertMemoryContextEquivalent(memoryContext, memoryDispatchContract.context.single())
                    assertTrue(memoryDispatch.memoryDispatchAuthorization?.crossedBoundary() == true)
                    assertFalse(checkNotNull(memoryDispatch.memoryDispatchAuthorization).consume(memoryDispatch))
                    val dispatchReceipt = database.historyDao().memoryContextDispatchAuthorization(
                        memoryDispatch.sendId, checkNotNull(memoryContext.memoryId),
                    )
                    assertEquals("DISPATCHED", dispatchReceipt?.state)
                    assertNotNull(dispatchReceipt?.dispatchedAtMs)
                    assertEquals("synthetic-chat-followup", dispatchReceipt?.targetConversationId)
                    assertEquals(conversationId, memoryDispatch.context.single().conversationId)
                    assertEquals(DataOrigin.MEMORY, memoryDispatch.context.single().origin)
                    assertEquals(2, server.requestCount)
                    assertTrue(requestBodies[1].contains("\"role\":\"system\""))
                    assertTrue(requestBodies[1].contains(memoryContext.text))
                    assertFalse(requestBodies[1].contains("source-conversation"))
                    assertFalse(requestBodies[1].contains(checkNotNull(memoryContext.memoryProvenance).operationId))
                    val followupSaved = history.get(followupId)!!
                    assertEquals(listOf(followupText, "synthetic core chat reply"), followupSaved.messages.map { it.text })
                    assertTrue(followupSaved.messages.none { it.text == memoryContext.text })
                    assertEquals(setOf(DataOrigin.MODEL_OUTPUT, DataOrigin.USER_AUTHORED, DataOrigin.MEMORY), followupSaved.messages.last().sourceLineage)

                    // Capture a candidate before Forget, then prove it cannot obtain a dispatch fence afterward.
                    val staleContextAfterForget = checkNotNull(
                        followupMemory.read(followupHandle, "synthetic-chat-after-forget", "Kyoto"),
                    )
                    val raceSendId = "pre-forget-dispatch-race"
                    val raceBody = "synthetic request racing Forget"
                    val raceRequest = ModelChatRequest(
                        conversationId = followupId,
                        message = raceBody,
                        sendId = raceSendId,
                        classification = DataClassification.PUBLIC,
                        context = listOf(memoryContext),
                        bodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
                    )
                    val raceAuthorization = checkNotNull(followupMemory.authorizeForDispatch(raceRequest))
                    val forgetCoordinator = SyntheticMemoryItemForgetCoordinator(database, onRecoveryNeeded = {})
                    val forgetIntent = checkNotNull(forgetCoordinator.begin(memoryContext))
                    val raceContract = EgressContract(
                        conversationId = followupId,
                        currentMessageId = raceSendId,
                        origin = DataOrigin.USER_AUTHORED,
                        classification = DataClassification.PUBLIC,
                        destination = ChatEgressGate.LOCAL_DEMO_DESTINATION,
                        plannedBody = raceBody,
                        context = listOf(memoryContext),
                        preparation = PayloadPreparation.RAW,
                        explicitSendIntentAtMillis = null,
                        expiresAtMillis = null,
                        selectedModelId = ChatEgressGate.LOCAL_DEMO_MODEL_ID,
                        target = EgressTarget.LOCAL_DEMO,
                        plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
                    )
                    val racedRequest = raceRequest.copy(
                        selectedModelId = ChatEgressGate.LOCAL_DEMO_MODEL_ID,
                        egressContract = raceContract,
                        memoryDispatchAuthorization = raceAuthorization,
                    )
                    assertFalse(raceAuthorization.consume(racedRequest))
                    raceAuthorization.cancel()
                    assertEquals("ABANDONED", database.historyDao()
                        .memoryContextDispatchAuthorization(raceSendId, checkNotNull(memoryContext.memoryId))?.state)
                    assertTrue(forgetCoordinator.complete(followupHandle, forgetIntent))
                    assertEquals(null, followupMemory.read(followupHandle, "synthetic-chat-after-forget", "Kyoto"))
                    val replayRequestId = syntheticMemoryQueueCompletedChatText(
                        followupHandle, conversationId, saved.messages[0].id, saved.messages[1].id,
                        1uL, 1u, "Synthetic preference: Kyoto", "PUBLIC", "USER_AUTHORED",
                    )
                    assertEquals(requestId, replayRequestId)
                    assertTrue(syntheticMemoryProcessAndFindFixture(followupHandle, requestId).isEmpty())
                    assertEquals(null, followupMemory.read(followupHandle, "synthetic-chat-after-forget", "Kyoto"))

                    val forgottenText = "What synthetic preference did I save about Kyoto?"
                    val staleMemoryPort = object : MemoryContextPort {
                        override suspend fun contextFor(conversationId: String, query: String) = listOf(staleContextAfterForget)
                        override suspend fun authorizeForDispatch(request: ModelChatRequest) =
                            followupMemory.authorizeForDispatch(request)
                    }
                    val afterForgetConversationId = "synthetic-chat-after-forget"
                    runBlocking {
                        history.create(
                            afterForgetConversationId,
                            "Synthetic Memory after Forget",
                            now = System.currentTimeMillis(),
                        )
                    }
                    val forgottenViewModel = ChatViewModel(
                        followupCoreChat,
                        history,
                        usage,
                        initialConversation = Conversation(afterForgetConversationId),
                        completedTurnObserver = null,
                        memoryContextPort = staleMemoryPort,
                    )
                    forgottenViewModel.updateInput(forgottenText)
                    forgottenViewModel.sendMessage()
                    try {
                        withTimeout(30_000) {
                            forgottenViewModel.state.first {
                                !it.isLoading && it.conversation.messages.any { message -> message.role == MessageRole.ASSISTANT }
                            }
                        }
                    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                        val state = forgottenViewModel.state.value
                        throw AssertionError(
                            "Post-Forget Chat timed out: requests=${server.requestCount}, " +
                                "bodies=${requestBodies.size}, dispatches=${dispatchedRequests.size}, " +
                                "loading=${state.isLoading}, roles=${state.conversation.messages.map { it.role }}, " +
                                "error=${state.errorMessage}",
                            timeout,
                        )
                    }
                    assertTrue(dispatchedRequests[2].context.isEmpty())
                    assertNull(dispatchedRequests[2].memoryDispatchAuthorization)
                    assertNull(database.historyDao().memoryContextDispatchAuthorization(
                        dispatchedRequests[2].sendId, checkNotNull(memoryContext.memoryId),
                    ))
                    assertEquals(3, server.requestCount)
                    assertFalse(requestBodies[2].contains(memoryContext.text))
                    val forgottenSaved = history.get(afterForgetConversationId)!!
                    assertEquals(listOf(forgottenText, "synthetic core chat reply"), forgottenSaved.messages.map { it.text })
                    assertEquals(3L, usage.snapshot().dailyRequests)
                    // Release the foreground Core generation so JobService can acquire its cleanup lease.
                    followupCoreChat.close()
                    coreChat = null

                    val recoveryConversationId = "synthetic-chat-background-delete-recovery"
                    history.create(recoveryConversationId, "Synthetic deletion recovery")
                    val backgroundDeletionCoordinator = SyntheticMemoryDeletionCoordinator(database) {
                        memoryScheduler.onRecoveryNeeded(minimumLatencyMs = 10_000L)
                    }
                    backgroundDeletionCoordinator.begin(recoveryConversationId, System.currentTimeMillis())
                    val pendingDeletion = checkNotNull(database.historyDao().syntheticDeletion(recoveryConversationId))
                    assertEquals("PENDING", pendingDeletion.state)
                    val deletionOperationId = checkNotNull(pendingDeletion.operationId)
                    // Repeated persisted scheduling must still drive one idempotent Room–Rust recovery.
                    memoryScheduler.onRecoveryNeeded()
                    memoryScheduler.onRecoveryNeeded()
                    try {
                        withTimeout(30_000) {
                            while (database.historyDao().syntheticDeletion(recoveryConversationId)?.state != "COMPLETE") {
                                kotlinx.coroutines.delay(100)
                            }
                        }
                    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                        throw AssertionError(
                            "Persisted JobScheduler pass left a Room deletion intent pending after duplicate scheduling.",
                            timeout,
                        )
                    }
                    val completedDeletion = checkNotNull(database.historyDao().syntheticDeletion(recoveryConversationId))
                    assertEquals("COMPLETE", completedDeletion.state)
                    assertEquals(deletionOperationId, completedDeletion.operationId)
                    assertFalse(database.historyDao().hasUnresolvedSyntheticDeletion())
                }
            } finally {
                coreChat?.let { runBlocking { it.close() } }
                reopenedCore?.close()?.get(10, TimeUnit.SECONDS)
                memoryScheduler.cancel()
                server.shutdown()
                database.close()
                context.deleteDatabase(databaseName)
                java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
            }
        }
}

private fun assertMemoryContextEquivalent(expected: ContextMessage, actual: ContextMessage) {
    // Provenance intentionally has identity equality; compare its complete value without changing its API.
    assertEquals(expected.copy(memoryProvenance = null), actual.copy(memoryProvenance = null))
    val expectedProvenance = expected.memoryProvenance
    val actualProvenance = actual.memoryProvenance
    assertEquals(expectedProvenance == null, actualProvenance == null)
    if (expectedProvenance != null && actualProvenance != null) {
        assertEquals(expectedProvenance.ownerId, actualProvenance.ownerId)
        assertEquals(expectedProvenance.operationId, actualProvenance.operationId)
        assertEquals(expectedProvenance.identityDigest, actualProvenance.identityDigest)
        assertEquals(expectedProvenance.lineageDigest, actualProvenance.lineageDigest)
        assertEquals(expectedProvenance.sourceConversationId, actualProvenance.sourceConversationId)
        assertEquals(expectedProvenance.targetConversationId, actualProvenance.targetConversationId)
        assertEquals(expectedProvenance.sourceMessageIds, actualProvenance.sourceMessageIds)
        assertEquals(expectedProvenance.sourceGeneration, actualProvenance.sourceGeneration)
        assertEquals(expectedProvenance.contractVersion, actualProvenance.contractVersion)
        assertEquals(expectedProvenance.sourceClassification, actualProvenance.sourceClassification)
        assertEquals(expectedProvenance.sourceOrigin, actualProvenance.sourceOrigin)
        assertEquals(expectedProvenance.expiresAtMillis, actualProvenance.expiresAtMillis)
        assertEquals(expectedProvenance.contentSha256, actualProvenance.contentSha256)
    }
}

private fun syntheticPublicUserMessageRow(
    alias: String,
    messageId: String,
    conversationId: String,
    text: String,
    createdAt: Long,
    classification: String = DataClassification.PUBLIC.name,
): MessageRow {
    val cipher = KeystoreAesGcm(alias)
    val origin = DataOrigin.USER_AUTHORED
    return MessageRow(
        messageId,
        conversationId,
        "USER",
        cipher.encrypt(text.toByteArray(Charsets.UTF_8), historyMessageBodyAad(messageId).toByteArray(Charsets.UTF_8)),
        classification,
        createdAt,
        "PENDING",
        origin = origin.name,
        encryptedSourceLineage = cipher.encrypt(
            origin.name.toByteArray(Charsets.UTF_8),
            "message:$messageId:lineage".toByteArray(Charsets.UTF_8),
        ),
    )
}

private fun syntheticConversationRow(alias: String, conversationId: String, createdAt: Long): ConversationRow {
    val cipher = KeystoreAesGcm(alias)
    val title = cipher.encrypt(
        "Synthetic outbox fixture".toByteArray(Charsets.UTF_8),
        "conversation:$conversationId:title".toByteArray(Charsets.UTF_8),
    )
    return ConversationRow(conversationId, title, createdAt, createdAt, "fixture")
}

private fun syntheticAssistantMessageRow(
    alias: String,
    messageId: String,
    conversationId: String,
    createdAt: Long,
): MessageRow {
    val cipher = KeystoreAesGcm(alias)
    val origin = DataOrigin.MODEL_OUTPUT
    val lineage = setOf(DataOrigin.USER_AUTHORED, origin).sortedBy { it.ordinal }.joinToString(",") { it.name }
    return MessageRow(
        messageId,
        conversationId,
        "ASSISTANT",
        cipher.encrypt("Synthetic fixture reply".toByteArray(Charsets.UTF_8), historyMessageBodyAad(messageId).toByteArray(Charsets.UTF_8)),
        DataClassification.PUBLIC.name,
        createdAt,
        "COMPLETED",
        origin = origin.name,
        encryptedSourceLineage = cipher.encrypt(
            lineage.toByteArray(Charsets.UTF_8),
            "message:$messageId:lineage".toByteArray(Charsets.UTF_8),
        ),
    )
}

package app.serea.android

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.serea.android.core.EmbeddedCoreAdapter
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.serea_android_bridge.syntheticMemoryForgetFixture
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
            val usage = UsageRepository(database.usageDao())
            val alias = "core-chat-history-${java.util.UUID.randomUUID()}"
            val history = ConversationRepository(database.historyDao(), KeystoreAesGcm(alias), recordSyntheticCompletions = true)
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
            val requestBodies = java.util.concurrent.CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestBodies += request.body.readUtf8()
                    if (requestBodies.size == 1) coreHealthyAtDispatch.set(
                        core.getStatus().get(10, TimeUnit.SECONDS) && core.schemaVersion().get(10, TimeUnit.SECONDS) > 0u,
                    )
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
                    withTimeout(30_000) {
                        while (context.getSystemService(android.app.job.JobScheduler::class.java)
                                .getPendingJob(SyntheticMemoryOutboxScheduler.STARTUP_JOB_ID) != null
                        ) {
                            kotlinx.coroutines.delay(250)
                        }
                    }
                }
                val catalogNow = Instant.parse("2026-11-29T12:00:00Z")
                val modelId = "fixture/core-chat-v1"
                val descriptor = ModelDescriptor(
                    modelId, "fixture", "Core Chat Fixture", Knowledge.Known(8192), Knowledge.Known(512),
                    ModelCapabilities(setOf("text/plain")), ModelPricing(Knowledge.UNKNOWN, Knowledge.UNKNOWN),
                    ModelAvailability.AVAILABLE, authorized = true,
                    lastVerifiedAt = catalogNow.minusSeconds(30).toString(),
                    source = "fictional synthetic loopback fixture", verificationStatus = ModelVerificationStatus.TEST_FIXTURE,
                )
                val catalog = FakeModelCatalog(listOf(descriptor), clock = { catalogNow })
                val routed = RoutedModelChatPort(
                    UsageControlledModelChatPort(
                        MockHttpChatPort(server.url("/api/chat"), clientCertificates), usage,
                        attributionResolver = CatalogUsageAttributionResolver(catalog, clock = { catalogNow }),
                    ),
                    AdaptiveModelRouter(catalog),
                ) {
                    ModelRoutingPolicy(
                        mode = ModelSelectionMode.MANUAL,
                        manualModelId = modelId,
                        allowedProviderIds = setOf("fixture"),
                    )
                }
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
                    withTimeout(30_000) {
                        viewModel.state.first { !it.isLoading && it.conversation.messages.any { message -> message.role == MessageRole.ASSISTANT } }
                        completedObserverFinished.await()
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
                    // Reopen the real Core after automatic outbox completion for durable Memory search.
                    database.close()
                    database = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, databaseName).build()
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
                    val secondExpected = syntheticMemoryQueueCompletedChatText(reopenedHandle, "synthetic-chat-second", "b1", "b2", "Synthetic preference: Lisbon", "PERSONAL", "USER_AUTHORED")
                    val memoryContext = checkNotNull(
                        SyntheticMemoryContextProvider(database, reopenedHandle, KeystoreAesGcm(alias))
                            .read(reopenedHandle, "synthetic-chat-followup", "Kyoto"),
                    )
                    assertEquals(DataClassification.PUBLIC, memoryContext.classification)
                    assertEquals(DataOrigin.USER_AUTHORED, memoryContext.origin)
                    assertEquals(setOf(DataOrigin.USER_AUTHORED), memoryContext.sourceLineage)
                    assertEquals(saved.messages[0].id, memoryContext.sourceMessageId)
                    assertEquals(conversationId, memoryContext.sourceConversationId)
                    val memoryId = checkNotNull(memoryContext.memoryId)
                    assertTrue(memoryContext.text.contains("Kyoto"))
                    val requestId = syntheticMemoryQueueCompletedChatText(
                        reopenedHandle, conversationId, saved.messages[0].id, saved.messages[1].id,
                        "Synthetic preference: Kyoto", "PUBLIC", "USER_AUTHORED",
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
                    outbox.createConversationWithFirstMessage(
                        syntheticConversationRow(alias, "synthetic-chat-third", 1L),
                        syntheticPublicUserMessageRow(alias, "c1", "synthetic-chat-third", "Synthetic preference: Kyoto", 2L),
                    )
                    outbox.completePendingTurn("c1", syntheticAssistantMessageRow(alias, "c2", "synthetic-chat-third", 3L), recordCompletion = true)
                    var calls = 0
                    val cancelled = try {
                        SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = {
                            if (calls++ < 2) 500L else throw kotlinx.coroutines.CancellationException("synthetic cancellation")
                        }).processOne(reopenedHandle, "synthetic-cancelled", 100L)
                        false
                    } catch (_: kotlinx.coroutines.CancellationException) { true }
                    assertTrue(cancelled)
                    assertEquals("IN_FLIGHT", outbox.completedTurn("c1")!!.state)
                    assertEquals(1, outbox.completedTurn("c1")!!.attempts)
                    assertTrue(checkNotNull(SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = { 601L }).processOne(reopenedHandle, "synthetic-after-cancel", 100L)).contains("|"))
                    assertEquals("COMPLETED", outbox.completedTurn("c1")!!.state)
                    val deletion = SyntheticMemoryDeletionCoordinator(database)
                    deletion.begin("synthetic-chat-second", 700L)
                    assertTrue(outbox.hasUnresolvedSyntheticDeletion())
                    assertTrue(runCatching { SyntheticMemoryContextProvider(database).read(reopenedHandle, "synthetic-chat-followup", "Kyoto") }.isFailure)
                    assertEquals(null, SyntheticMemoryOutboxWorker(database, clock = { 701L }).processOne(reopenedHandle, "synthetic-blocked-by-deletion", 100L))
                    database.close()
                    database = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, databaseName).build()
                    outbox = database.historyDao()
                    assertTrue(outbox.hasUnresolvedSyntheticDeletion())
                    assertTrue(SyntheticMemoryDeletionCoordinator(database).recoverOne(reopenedHandle))
                    assertTrue(!outbox.hasUnresolvedSyntheticDeletion())
                    assertEquals(null, SyntheticMemoryContextProvider(database).read(reopenedHandle, "synthetic-chat-followup", "Lisbon"))
                    assertTrue(checkNotNull(SyntheticMemoryContextProvider(database, reopenedHandle, KeystoreAesGcm(alias)).read(reopenedHandle, "synthetic-chat-followup", "Kyoto")).text.contains("Kyoto"))
                    val deletedRetry = runCatching { syntheticMemoryQueueCompletedChat(reopenedHandle, "synthetic-chat-second", "b1", "b2") }.exceptionOrNull()
                    assertTrue(deletedRetry is uniffi.serea_android_bridge.BridgeException.SyntheticConversationDeleted)
                    assertTrue(!SyntheticMemoryDeletionCoordinator(database).recoverOne(reopenedHandle))
                    outbox.createConversationWithFirstMessage(
                        syntheticConversationRow(alias, "synthetic-chat-race", 1L),
                        syntheticPublicUserMessageRow(alias, "a11", "synthetic-chat-race", "Synthetic preference: Lisbon", 2L),
                    )
                    outbox.completePendingTurn("a11", syntheticAssistantMessageRow(alias, "a12", "synthetic-chat-race", 3L), recordCompletion = true)
                    var raceCallbackReached = false
                    val raceWorker = SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(alias), clock = { 900L }, afterNative = {
                        raceCallbackReached = true
                        val deletionJob = CoroutineScope(Dispatchers.IO).async {
                            val raceDeletion = SyntheticMemoryDeletionCoordinator(database)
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
                    assertTrue(runCatching { syntheticMemoryQueueCompletedChatText(reopenedHandle, "synthetic-chat-race", "a11", "a12", "Synthetic preference: Lisbon", "PERSONAL", "USER_AUTHORED") }.exceptionOrNull() is uniffi.serea_android_bridge.BridgeException.SyntheticConversationDeleted)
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
                    val observedRequests = java.util.concurrent.CopyOnWriteArrayList<ModelChatRequest>()
                    val observedRouted = object : ModelChatPort {
                        override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                            observedRequests += request
                            return routed.send(request)
                        }
                    }
                    val followupCoreChat = EmbeddedCoreChatComposition.create(context, observedRouted)
                    coreChat = followupCoreChat
                    val followupHandle = runBlocking { followupCoreChat.prepareSyntheticFixtureHandle() }
                    val followupMemory = SyntheticMemoryContextProvider(
                        database, followupHandle, KeystoreAesGcm(alias),
                    )
                    val followupViewModel = ChatViewModel(
                        followupCoreChat,
                        history,
                        usage,
                        initialConversation = Conversation(followupId),
                        completedTurnObserver = null,
                        memoryContextPort = followupMemory,
                    )
                    followupViewModel.updateInput(followupText)
                    followupViewModel.sendMessage()
                    withTimeout(30_000) {
                        followupViewModel.state.first {
                            !it.isLoading && it.conversation.messages.any { message -> message.role == MessageRole.ASSISTANT }
                        }
                    }
                    assertEquals(listOf(memoryContext), observedRequests[0].context)
                    assertEquals(2, server.requestCount)
                    assertTrue(requestBodies[1].contains(memoryContext.text))
                    val followupSaved = history.get(followupId)!!
                    assertEquals(listOf(followupText, "synthetic core chat reply"), followupSaved.messages.map { it.text })
                    assertTrue(followupSaved.messages.none { it.text == memoryContext.text })
                    assertEquals(setOf(DataOrigin.MODEL_OUTPUT, DataOrigin.USER_AUTHORED), followupSaved.messages.last().sourceLineage)

                    // Forget is durable: the next normal Chat asks the same synthetic query but gets no memory.
                    assertTrue(syntheticMemoryForgetFixture(followupHandle, memoryId))
                    assertEquals(null, followupMemory.read(followupHandle, "synthetic-chat-after-forget", "Kyoto"))
                    val replayRequestId = syntheticMemoryQueueCompletedChatText(
                        followupHandle, conversationId, saved.messages[0].id, saved.messages[1].id,
                        "Synthetic preference: Kyoto", "PUBLIC", "USER_AUTHORED",
                    )
                    assertEquals(requestId, replayRequestId)
                    assertTrue(syntheticMemoryProcessAndFindFixture(followupHandle, requestId).isEmpty())
                    assertEquals(null, followupMemory.read(followupHandle, "synthetic-chat-after-forget", "Kyoto"))

                    val forgottenText = "What synthetic preference did I save about Kyoto?"
                    val forgottenViewModel = ChatViewModel(
                        followupCoreChat,
                        history,
                        usage,
                        initialConversation = Conversation("synthetic-chat-after-forget"),
                        completedTurnObserver = null,
                        memoryContextPort = followupMemory,
                    )
                    forgottenViewModel.updateInput(forgottenText)
                    forgottenViewModel.sendMessage()
                    withTimeout(30_000) {
                        forgottenViewModel.state.first {
                            !it.isLoading && it.conversation.messages.any { message -> message.role == MessageRole.ASSISTANT }
                        }
                    }
                    assertTrue(observedRequests[1].context.isEmpty())
                    assertEquals(3, server.requestCount)
                    assertFalse(requestBodies[2].contains(memoryContext.text))
                    val forgottenSaved = history.get("synthetic-chat-after-forget")!!
                    assertEquals(listOf(forgottenText, "synthetic core chat reply"), forgottenSaved.messages.map { it.text })
                    assertEquals(3L, usage.snapshot().dailyRequests)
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

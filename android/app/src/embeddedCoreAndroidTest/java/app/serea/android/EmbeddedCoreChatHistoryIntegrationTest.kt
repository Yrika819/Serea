package app.serea.android

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.serea.android.core.EmbeddedCoreAdapter
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.serea_android_bridge.syntheticMemoryForgetFixture
import uniffi.serea_android_bridge.syntheticMemoryProcessAndFindFixture
import uniffi.serea_android_bridge.syntheticMemoryQueueCompletedChat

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
            val queuedRequestId = java.util.concurrent.atomic.AtomicReference<String>()
            val observerFailure = java.util.concurrent.atomic.AtomicReference<Throwable>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    coreHealthyAtDispatch.set(
                        core.getStatus().get(10, TimeUnit.SECONDS) && core.schemaVersion().get(10, TimeUnit.SECONDS) > 0u,
                    )
                    return MockResponse().setBody(
                        """{"message":{"content":"synthetic core chat reply"},"done":true,"prompt_eval_count":7,"eval_count":3}""",
                    )
                }
            }

            var coreChat: EmbeddedCoreModelChatPort? = null
            var reopenedCore: EmbeddedCoreAdapter? = null
            try {
                runBlocking { history.create(conversationId, "Synthetic Core Chat") }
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
                        try {
                            queuedRequestId.set(syntheticMemoryQueueCompletedChat(
                                checkNotNull(coreChat).syntheticFixtureHandle(), turn.conversationId, turn.userMessageId, turn.assistantMessageId,
                            ))
                        } catch (failure: Throwable) {
                            observerFailure.set(failure)
                            throw failure
                        }
                    },
                )
                viewModel.updateInput("synthetic history question")
                viewModel.sendMessage()

                runBlocking {
                    withTimeout(30_000) {
                        viewModel.state.first { !it.isLoading && it.conversation.messages.any { message -> message.role == MessageRole.ASSISTANT } }
                    }
                    withTimeout(10_000) {
                        while (queuedRequestId.get() == null && observerFailure.get() == null) delay(10)
                    }
                    val saved = history.get(conversationId)!!
                    assertEquals(listOf("COMPLETED", "COMPLETED"), saved.messages.map { it.status })
                    assertEquals(listOf("synthetic history question", "synthetic core chat reply"), saved.messages.map { it.text })
                    assertTrue(coreHealthyAtDispatch.get())
                    assertEquals(1, server.requestCount)
                    assertEquals(1L, usage.snapshot().dailyRequests)
                    val ledger = database.usageDao().ledger(saved.messages.first().id)!!
                    assertEquals("SETTLED", ledger.usageStatus)
                    assertEquals(7L, ledger.providerInputTokens)
                    assertEquals(3L, ledger.providerOutputTokens)
                    val requestId = queuedRequestId.get() ?: throw AssertionError(
                        "CompletedTurnObserver did not persist synthetic Memory work",
                        observerFailure.get(),
                    )
                    assertTrue(requestId.startsWith("core-p7-dev-"))

                    // Close and reopen the real Core before Rust queue recovery and Memory search.
                    runBlocking { checkNotNull(coreChat).close() }
                    coreChat = null
                    database.close()
                    database = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, databaseName).build()
                    val outbox = database.historyDao()
                    val event = outbox.pendingCompletedTurns().single()
                    assertEquals(conversationId, event.conversationId)
                    assertEquals(saved.messages[0].id, event.userMessageId)
                    assertEquals(saved.messages[1].id, event.assistantMessageId)
                    val reopened = EmbeddedCoreAdapter(context)
                    reopenedCore = reopened
                    val reopenedHandle = reopened.initialize().get(10, TimeUnit.SECONDS)
                    assertTrue(reopened.getStatus().get(10, TimeUnit.SECONDS))
                    val retrieved = checkNotNull(SyntheticMemoryOutboxWorker(database).processOne(reopenedHandle, "synthetic-joined-lease", 100, 200))
                    val (processedRequestId, memoryId, memoryBody) = retrieved.split('|', limit = 3)
                    assertEquals(requestId, processedRequestId)
                    assertTrue(memoryBody.contains("Kyoto"))
                    assertTrue(outbox.pendingCompletedTurns().isEmpty())
                    outbox.insertCompletedTurn(CompletedTurnOutboxRow("missing-user", "synthetic-chat-missing", "missing-assistant"))
                    assertEquals(null, SyntheticMemoryOutboxWorker(database).processOne(reopenedHandle, "synthetic-rejected-lease", 102, 200))
                    assertTrue(outbox.pendingCompletedTurns().isEmpty())
                    assertTrue(syntheticMemoryForgetFixture(reopenedHandle, memoryId))
                    val replayRequestId = syntheticMemoryQueueCompletedChat(
                        reopenedHandle, conversationId, saved.messages[0].id, saved.messages[1].id,
                    )
                    assertEquals(requestId, replayRequestId)
                    assertTrue(syntheticMemoryProcessAndFindFixture(reopenedHandle).isEmpty())
                }
            } finally {
                coreChat?.let { runBlocking { it.close() } }
                reopenedCore?.close()?.get(10, TimeUnit.SECONDS)
                server.shutdown()
                database.close()
                context.deleteDatabase(databaseName)
                java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
            }
        }
}

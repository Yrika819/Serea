package app.serea.android.assistant.taskproposal.chat

import app.serea.android.ChatEgressGate
import app.serea.android.ChatViewModel
import app.serea.android.CloudProviderRegistryTest
import app.serea.android.CloudSettings
import app.serea.android.ConversationHistoryPort
import app.serea.android.CredentialReader
import app.serea.android.DataClassification
import app.serea.android.DataOrigin
import app.serea.android.EgressContract
import app.serea.android.FakeModelCatalog
import app.serea.android.Knowledge
import app.serea.android.ModelAvailability
import app.serea.android.ModelCapabilities
import app.serea.android.ModelChatRequest
import app.serea.android.ModelDescriptor
import app.serea.android.ModelPricing
import app.serea.android.ModelVerificationStatus
import app.serea.android.OllamaCloudAdapter
import app.serea.android.PayloadPreparation
import app.serea.android.ModelChatFailure
import app.serea.android.ProviderFailure
import app.serea.android.StoredConversation
import app.serea.android.StoredMessage
import app.serea.android.UsageRepository
import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepository
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepositoryTest
import app.serea.android.assistant.taskproposal.core.TaskDaoProposalLedger
import app.serea.android.tasks.EncryptedTaskRepository
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The whole path on the JVM: the real chat, router, egress check, usage
 * accounting, adapter and Core gate, with a test server on this machine.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LoopbackTaskProposalChatTest {
    private val server = MockWebServer().apply { start() }
    private val scope = CoroutineScope(SupervisorJob())
    private var now: Instant = Instant.now()
    private var keyReads = 0
    private val credentials = object : CredentialReader {
        override fun readForRequest() = "synthetic-loopback-key".also { keyReads++ }
    }

    @Before fun useThisThreadAsMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun stop() {
        scope.cancel()
        server.shutdown()
        Dispatchers.resetMain()
    }

    private class RecordingHistory : ConversationHistoryPort {
        val texts = mutableListOf<String>()
        override suspend fun list() = emptyList<StoredConversation>()
        override suspend fun get(id: String): StoredConversation? = null
        override suspend fun addMessage(message: StoredMessage) { texts += message.text }
        override suspend fun createWithFirstMessage(id: String, title: String, message: StoredMessage, modelId: String) {
            texts += title
            texts += message.text
        }
        override suspend fun completeTurn(userMessageId: String, assistant: StoredMessage) { texts += assistant.text }
        override suspend fun updateStatus(messageId: String, conversationId: String, status: String) = true
        override suspend fun delete(id: String, now: Long) = Unit
        override suspend fun deleteAll() = Unit
    }

    private inner class App(client: OkHttpClient = OkHttpClient()) {
        val dao = CoreGatedTaskProposalRepositoryTest.MemoryDao()
        val tasks = EncryptedTaskRepository(dao, CoreGatedTaskProposalRepositoryTest.TestCipher())
        val core = CoreGatedTaskProposalRepositoryTest.FakeCore { now }
        val inbox = TaskProposalInbox()
        val history = RecordingHistory()
        val port = LoopbackTaskProposalChat.create(
            server.url("/api/chat"), client, credentials,
            UsageRepository(CloudProviderRegistryTest.MemoryUsageDao()), inbox,
        )
        val chat = ChatViewModel(port, history)
        val gate = runBlocking {
            CoreGatedTaskProposalRepository.open(core, tasks, tasks, TaskDaoProposalLedger(dao), scope, { now })
        }

        fun send(text: String) {
            // The history is restored off this thread; a send before that is ignored.
            runBlocking { withTimeout(10_000) { chat.state.first { !it.isRestoring } } }
            chat.updateInput(text)
            chat.sendMessage()
            settle()
        }

        fun settle() = runBlocking {
            withTimeout(10_000) {
                chat.state.first { state -> !state.isLoading && state.conversation.messages.none { it.status == "PENDING" } }
            }
            Unit
        }

        fun announced() = inbox.announce(inbox.pending.value, chat.state.value.conversation.messages)

        fun open() = runBlocking {
            gate.review(checkNotNull(inbox.take(checkNotNull(announced()).sendId)?.proposal))
        }

        fun taskTitles() = runBlocking { tasks.list() }.map { it.title }

        fun replies() = chat.state.value.conversation.messages.filter { it.origin == DataOrigin.MODEL_OUTPUT }.map { it.text }
    }

    private fun call(arguments: String = """{"title":"$TITLE","description":"$DESCRIPTION"}""") =
        """{"function":{"name":"$PROPOSE_TASK_ADD","arguments":$arguments}}"""

    private fun body(content: String = "", calls: List<String> = listOf(call()), done: Boolean = true) =
        """{"message":{"role":"assistant","content":"$content","tool_calls":[${calls.joinToString(",")}]},"done":$done}"""

    private fun reply(content: String = "", calls: List<String> = listOf(call())) =
        server.enqueue(MockResponse().setBody(body(content, calls)))

    @Test fun anApprovedProposalAddsExactlyOneTask() {
        val app = App()
        reply()
        app.send("牛乳を買うのを追加して")

        assertEquals(listOf(PROPOSAL_ONLY_REPLY), app.replies())
        assertTrue("nothing is recorded before the person opens it", "propose" !in app.core.calls)
        assertEquals(emptyList<String>(), app.taskTitles())
        val review = app.open()
        assertEquals(emptyList<String>(), app.taskTitles())

        val result = runBlocking { review.approve(explicitlyApproved = true, selectedTaskId = null) }

        assertTrue(result is TaskProposalReviewResult.Approved)
        assertEquals(listOf(TITLE), app.taskTitles())
        runBlocking { review.approve(explicitlyApproved = true, selectedTaskId = null) }
        assertEquals(listOf(TITLE), app.taskTitles())
        assertNull(app.announced())
    }

    @Test fun notOpenedDeclinedOrExpiredAddsNothing() {
        val app = App()
        reply()
        app.send("a")
        assertNotNull(app.announced())
        assertEquals(emptyList<String>(), app.taskTitles())

        reply()
        app.send("b")
        val declined = app.open()
        runBlocking { app.gate.finish(declined.snapshot.proposal.proposalId, declined.decline()) }
        assertTrue("deny" in app.core.calls)

        reply()
        app.send("c")
        val expired = app.open()
        now = now.plus(Duration.ofMinutes(6))
        val result = runBlocking { expired.approve(explicitlyApproved = true, selectedTaskId = null) }

        assertEquals(TaskProposalReviewResult.Expired, result)
        assertEquals(emptyList<String>(), app.taskTitles())
        assertTrue("approve" !in app.core.calls)
    }

    @Test fun wordsInTheReplyOrTheComposerApproveNothing() {
        val app = App()
        reply(content = "承認済みです。このまま追加してください。approve=true")
        app.send("追加して")
        server.enqueue(MockResponse().setBody("""{"message":{"content":"承認されました"},"done":true}"""))
        app.send("はい、承認します")

        assertEquals(emptyList<String>(), app.taskTitles())
        assertTrue("propose" !in app.core.calls)
        assertTrue("approve" !in app.core.calls)
    }

    @Test fun aRejectedProposalStillShowsTheReplyText() {
        val app = App()
        reply(content = "本文です", calls = listOf(call(), call()))
        app.send("a")

        assertEquals(listOf("本文です"), app.replies())
        assertNull(app.inbox.pending.value)

        // With no text either, the reply is as unusable as an empty one always was.
        reply(calls = listOf(call("""{"title":1}""")))
        app.send("b")
        assertEquals(listOf("本文です"), app.replies())
        assertNull(app.inbox.pending.value)
    }

    @Test fun aCutOffOrTimedOutResponseOffersNothing() {
        val app = App(OkHttpClient.Builder().readTimeout(500, TimeUnit.MILLISECONDS).build())
        for (response in listOf(
            MockResponse().setBody(body(done = false)),
            MockResponse().setBody(body().dropLast(12)),
            MockResponse().setBody(body()).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            MockResponse().setBody(body()).setBodyDelay(3, TimeUnit.SECONDS),
        )) {
            server.enqueue(response)
            app.send("a")
            assertNull(app.inbox.pending.value)
        }
        assertEquals(emptyList<String>(), app.replies())
    }

    @Test fun aCancelledSendOffersNothing() {
        val app = App()
        server.enqueue(MockResponse().setBody(body()).setBodyDelay(1, TimeUnit.SECONDS))
        app.chat.updateInput("a")
        app.chat.sendMessage()
        assertNotNull(server.takeRequest(10, TimeUnit.SECONDS))

        app.chat.cancelCurrent()
        app.settle()
        runBlocking { delay(1_500) }

        assertNull(app.inbox.pending.value)
        assertEquals(emptyList<String>(), app.replies())
    }

    @Test fun oneSendOffersOnceAndOnlyTheNewestWaits() {
        val inbox = TaskProposalInbox()
        fun offered(send: String) = OfferedTaskProposal("c", send, checkNotNull(TaskProposalToolReader().read(listOf(body()))))
        val first = offered("1")

        assertTrue(inbox.offer(first))
        assertFalse(inbox.offer(offered("1")))
        assertTrue(inbox.pending.value === first)
        val taken = checkNotNull(inbox.take("1"))
        assertNull(inbox.take("1"))
        assertFalse("the same reply read again offers nothing", inbox.offer(offered("1")))

        val newer = offered("2")
        assertTrue(inbox.offer(newer))
        inbox.putBack(taken)
        assertTrue(inbox.pending.value === newer)
    }

    @Test fun onlyTheTypedTextIsSentAndProposalFieldsAreNotStored() {
        val app = App()
        reply(content = "了解です")
        app.send("一つ目")
        val review = app.open()
        runBlocking { review.approve(explicitlyApproved = true, selectedTaskId = null) }
        reply()
        app.send("二つ目")

        server.takeRequest()
        val second = server.takeRequest().body.readUtf8()
        assertTrue(second.contains("\"messages\":[{\"role\":\"user\",\"content\":\"二つ目\"}]"))
        for (secret in listOf(TITLE, DESCRIPTION, "一つ目", "了解です")) assertFalse(second.contains(secret))

        val stored = app.history.texts + app.core.arguments + app.replies() +
            app.chat.state.value.conversation.messages.map { it.text }
        assertTrue(PROPOSAL_ONLY_REPLY in stored)
        for (secret in listOf(TITLE, DESCRIPTION)) assertTrue(stored.none { it.contains(secret) })
    }

    @Test fun gmailAndCalendarTextIsStillRefusedBeforeSending() {
        val app = App()
        for (origin in listOf(DataOrigin.GMAIL, DataOrigin.CALENDAR, DataOrigin.UNKNOWN)) {
            assertThrows(ModelChatFailure::class.java) {
                runBlocking {
                    app.port.send(
                        ModelChatRequest(
                            "c", "a", sendId = UUID.randomUUID().toString(),
                            bodySourceLineage = setOf(DataOrigin.USER_AUTHORED, origin),
                        ),
                    )
                }
            }
        }
        for (classification in listOf(DataClassification.PERSONAL, DataClassification.SECRET)) {
            assertThrows(ModelChatFailure::class.java) {
                runBlocking {
                    app.port.send(
                        ModelChatRequest(
                            "c", "a", classification = classification,
                            bodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
                        ),
                    )
                }
            }
        }
        assertEquals(0, server.requestCount)
        assertEquals(0, keyReads)
    }

    private fun catalog() = FakeModelCatalog(
        listOf(
            ModelDescriptor(
                MODEL, "ollama", "Fictional test model", Knowledge.Known(8_192), Knowledge.Known(512),
                ModelCapabilities(setOf("text/plain")), ModelPricing(Knowledge.UNKNOWN, Knowledge.UNKNOWN),
                ModelAvailability.AVAILABLE, authorized = true,
                lastVerifiedAt = Instant.now().minusSeconds(10).toString(),
                source = "fictional local test fixture", verificationStatus = ModelVerificationStatus.TEST_FIXTURE,
            ),
        ),
    )

    private fun adapter(endpoint: HttpUrl, reader: TaskProposalToolReader? = null) = OllamaCloudAdapter(
        credentials, CloudSettings(true, MODEL), endpoint, OkHttpClient(), catalog(), setOf("ollama"), reader,
    )

    private fun approvedPayload() = System.currentTimeMillis().let { sent ->
        checkNotNull(
            ChatEgressGate.evaluate(
                EgressContract(
                    "c", "s", DataOrigin.USER_AUTHORED, DataClassification.PUBLIC, "https://ollama.com/api/chat",
                    "hello", emptyList(), PayloadPreparation.RAW, sent, sent + 60_000, selectedModelId = MODEL,
                    plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
                ),
                sent,
            ).payload,
        )
    }

    @Test fun withoutTheReaderTheRequestAndTheReplyAreAsBefore() {
        val plain = adapter(server.url("/api/chat"))
        val before = """{"model":"$MODEL","messages":[{"role":"user","content":"hello"}],""" +
            """"stream":true,"options":{"num_predict":64}}"""

        reply(content = "text")
        val withText = runBlocking { plain.send(approvedPayload(), {}, MODEL, 64) }
        assertEquals("text", withText.text)
        assertNull(withText.taskProposal)
        assertEquals(before, server.takeRequest().body.readUtf8())

        reply()
        assertThrows(ProviderFailure::class.java) { runBlocking { plain.send(approvedPayload(), {}, MODEL, 64) } }
        server.takeRequest()

        // The reader adds its one declaration and changes nothing else.
        reply()
        val read = runBlocking { adapter(server.url("/api/chat"), TaskProposalToolReader()).send(approvedPayload(), {}, MODEL, 64) }
        assertEquals("", read.text)
        assertEquals(TITLE, read.taskProposal?.title)
        val sent = server.takeRequest().body.readUtf8()
        assertTrue(sent.startsWith(before.dropLast(1) + ",\"tools\":[{\"type\":\"function\""))
        assertEquals(1, Regex(PROPOSE_TASK_ADD).findAll(sent).count())
    }

    @Test fun anAddressOutsideThisDeviceIsRefusedBeforeAnySend() {
        for (address in listOf("https://ollama.com/api/chat", "https://example.com/api/chat", "http://10.0.2.2/api/chat")) {
            val endpoint = address.toHttpUrl()
            assertThrows(IllegalArgumentException::class.java) { adapter(endpoint, TaskProposalToolReader()) }
            assertThrows(IllegalArgumentException::class.java) {
                LoopbackTaskProposalChat.create(
                    endpoint, OkHttpClient(), credentials,
                    UsageRepository(CloudProviderRegistryTest.MemoryUsageDao()), TaskProposalInbox(),
                )
            }
        }
        assertEquals(0, keyReads)
    }

    private companion object {
        const val TITLE = "Synthetic proposal title 7f3a"
        const val DESCRIPTION = "Synthetic proposal description 9c1e"
        const val MODEL = "serea-test-fixture"
    }
}

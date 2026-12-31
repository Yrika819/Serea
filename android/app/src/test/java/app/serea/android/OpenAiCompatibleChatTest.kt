package app.serea.android

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The OpenAI-compatible format on the JVM, against a test server on this machine only. */
@OptIn(ExperimentalCoroutinesApi::class)
class OpenAiCompatibleChatTest {
    private val server = MockWebServer().apply { start() }
    private val history = mutableListOf<ChatMessage>()
    private var keyReads = 0
    private var key = KEY
    private val credential = object : DestinationCredential {
        override val destination = CloudDestination.COMPATIBLE_TEST
        override fun readForRequest() = key.also { keyReads++ }
    }

    @Before fun useThisThreadAsMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun stop() {
        server.shutdown()
        Dispatchers.resetMain()
    }

    // A fresh ledger each time: the daily limit and an unknown outcome would otherwise carry over.
    private fun usage() = UsageRepository(CloudProviderRegistryTest.MemoryUsageDao())

    private fun port(client: OkHttpClient = OkHttpClient(), usage: UsageRepository = usage()) =
        LoopbackCompatibleChat.create(
            server.url("/v1/chat/completions"), client, credential, usage, { history.toList() },
        )

    private fun request(
        text: String = "今回の質問",
        lineage: Set<DataOrigin> = setOf(DataOrigin.USER_AUTHORED),
        sendId: String = UUID.randomUUID().toString(),
    ) = ModelChatRequest(CONVERSATION, text, sendId = sendId, bodySourceLineage = lineage)

    private fun send(text: String = "今回の質問", deltas: MutableList<String> = mutableListOf()) =
        runBlocking { port().send(request(text)) { deltas += it } }

    private fun failure(client: OkHttpClient = OkHttpClient(), deltas: MutableList<String> = mutableListOf()) =
        assertThrows(ModelChatFailure::class.java) {
            runBlocking { port(client).send(request()) { deltas += it } }
        }

    private fun message(
        role: MessageRole,
        text: String,
        origin: DataOrigin = if (role == MessageRole.USER) DataOrigin.USER_AUTHORED else DataOrigin.MODEL_OUTPUT,
        lineage: Set<DataOrigin> = setOf(DataOrigin.USER_AUTHORED, origin),
        status: String = "COMPLETED",
        conversation: String = CONVERSATION,
        classification: DataClassification = DataClassification.UNKNOWN,
    ) = ChatMessage(UUID.randomUUID().toString(), role, text, Instant.now(), classification, status,
        origin, conversation, lineage)

    private fun turn(question: ChatMessage, answer: ChatMessage) {
        history += question
        history += answer
    }

    private fun turn(question: String, answer: String) =
        turn(message(MessageRole.USER, question), message(MessageRole.ASSISTANT, answer))

    private fun sse(vararg data: String) = data.joinToString("") { "data: $it\n\n" }

    private fun delta(content: String) =
        """{"id":"c1","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":${Gson().toJson(content)}},"finish_reason":null}]}"""

    private fun finish(reason: String = "stop") =
        """{"choices":[{"index":0,"delta":{},"finish_reason":"$reason"}]}"""

    private fun answer(text: String = "返事") = sse(delta(text), finish(), DONE)

    private fun reply(body: String = answer()) = server.enqueue(MockResponse().setBody(body))

    private fun sentBody(): JsonObject =
        JsonParser.parseString(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).asJsonObject

    private fun sentMessages() = sentBody().getAsJsonArray("messages").map {
        it.asJsonObject.get("role").asString to it.asJsonObject.get("content").asString
    }

    @Test fun sendsTheCompatibleShapeWithCompletedTurnsOldestFirst() {
        turn("一つ目の質問", "一つ目の返事")
        turn("二つ目の質問", "二つ目の返事")
        reply()

        assertEquals("返事", send().text)

        val sent = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", sent.method)
        assertEquals("/v1/chat/completions", sent.path)
        assertEquals("Bearer $KEY", sent.getHeader("Authorization"))
        assertEquals("text/event-stream", sent.getHeader("Accept"))
        val body = JsonParser.parseString(sent.body.readUtf8()).asJsonObject
        assertEquals(setOf("model", "messages", "stream", "max_tokens"), body.keySet())
        assertEquals(CloudDestination.COMPATIBLE_TEST.modelId, body.get("model").asString)
        assertTrue(body.get("stream").asBoolean)
        assertEquals(1_024, body.get("max_tokens").asInt)
        assertEquals(
            listOf("user" to "一つ目の質問", "assistant" to "一つ目の返事", "user" to "二つ目の質問",
                "assistant" to "二つ目の返事", "user" to "今回の質問"),
            body.getAsJsonArray("messages").map {
                it.asJsonObject.get("role").asString to it.asJsonObject.get("content").asString
            },
        )
    }

    @Test fun textSplitAtEveryByteIsReadWhole() {
        val stream = ": keep-alive\n\nevent: message\n" +
            sse(
                """{"choices":[{"index":0,"delta":{"role":"assistant","content":""},"finish_reason":null}]}""",
                delta("こんにちは、"),
                delta("世界🌏"),
                finish(),
                """{"choices":[],"usage":{"prompt_tokens":11,"completion_tokens":7}}""",
                DONE,
            )
        for (body in listOf(stream, stream.replace("\n", "\r\n"))) {
            server.enqueue(MockResponse().setChunkedBody(body, 1))
            val deltas = mutableListOf<String>()
            val response = send(deltas = deltas)

            assertEquals("こんにちは、世界🌏", response.text)
            assertEquals(listOf("こんにちは、", "世界🌏"), deltas)
            assertEquals(ProviderUsage(11, 7), response.usage)
        }
    }

    @Test fun thinkingIsNeitherShownNorReturned() {
        reply(sse(
            """{"choices":[{"index":0,"delta":{"reasoning":"秘密の思考","reasoning_content":"秘密の思考"}}]}""",
            delta("答え"), finish(), DONE,
        ))
        val deltas = mutableListOf<String>()

        assertEquals("答え", send(deltas = deltas).text)
        assertEquals(listOf("答え"), deltas)
    }

    @Test fun aReplyThatDidNotEndProperlyFails() {
        val twoChoices = """{"choices":[{"index":0,"delta":{"content":"a"}},{"index":1,"delta":{"content":"b"}}]}"""
        val broken = listOf(
            "cut after text" to sse(delta("途中")),
            "no [DONE]" to sse(delta("途中"), finish()),
            "no finish_reason" to sse(delta("途中"), DONE),
            "length" to sse(delta("途中"), finish("length"), DONE),
            "content_filter" to sse(delta("途中"), finish("content_filter"), DONE),
            "tool_calls without tools offered" to sse(delta("途中"), finish("tool_calls"), DONE),
            "cut inside a chunk" to sse(delta("途中")) + "data: {\"choices\":[{\"ind",
            "not JSON" to sse(delta("途中"), "{not json", finish(), DONE),
            "two objects" to sse(delta("途中") + delta("x"), finish(), DONE),
            "repeated key" to sse("""{"choices":[],"choices":[]}""", delta("途中"), finish(), DONE),
            "two choices" to sse(twoChoices, finish(), DONE),
            "second choice index" to sse("""{"choices":[{"index":1,"delta":{"content":"b"}}]}""", finish(), DONE),
            "text after finish" to sse(delta("途中"), finish(), delta("続き"), DONE),
            "data after [DONE]" to sse(delta("途中"), finish(), DONE, delta("続き")),
            "no choices" to sse("""{"object":"chat.completion.chunk"}""", DONE),
            "error with 200" to sse(delta("途中"), """{"error":{"message":"secret-error-text"}}""", finish(), DONE),
            "plain JSON with 200" to """{"error":{"message":"secret-error-text"}}""",
            "nothing but [DONE]" to sse(DONE),
            "empty answer" to sse(finish(), DONE),
            "invalid UTF-8" to "",
        )
        for ((name, body) in broken) {
            if (name == "invalid UTF-8") {
                server.enqueue(MockResponse().setBody(Buffer().writeUtf8("data: ").writeByte(0xff).writeUtf8("\n\n")))
            } else reply(body)
            val failure = failure() as ProviderModelChatFailure

            assertEquals(name, ProviderFailureKind.INVALID_RESPONSE, failure.kind)
            assertFalse(name, failure.message.orEmpty().contains("secret-error-text"))
        }
        assertEquals("one request each, never a retry", broken.size, server.requestCount)
    }

    @Test fun aLostConnectionFails() {
        server.enqueue(MockResponse().setBody(sse(delta("途中".repeat(2_000)), finish(), DONE))
            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))

        val failure = failure() as ProviderModelChatFailure

        assertTrue(failure.kind == ProviderFailureKind.NETWORK || failure.kind == ProviderFailureKind.INVALID_RESPONSE)
        assertTrue(failure.mayHaveDispatched)
    }

    @Test fun anOversizedReplyFails() {
        val oneLongLine = sse(delta("a".repeat(70 * 1024)), finish(), DONE)
        val manyLines = sse(*Array(20) { delta("a".repeat(60 * 1024)) }, finish(), DONE)
        for (body in listOf(oneLongLine, manyLines)) {
            reply(body)
            assertEquals(ProviderFailureKind.LIMIT_EXCEEDED, (failure() as ProviderModelChatFailure).kind)
            server.enqueue(MockResponse().setChunkedBody(body, 8_192))
            assertEquals(ProviderFailureKind.LIMIT_EXCEEDED, (failure() as ProviderModelChatFailure).kind)
        }
    }

    @Test fun aSilentServerTimesOut() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val client = OkHttpClient.Builder().callTimeout(300, TimeUnit.MILLISECONDS).build()

        assertEquals(ProviderFailureKind.TIMEOUT, (failure(client) as ProviderModelChatFailure).kind)
        assertEquals(1, server.requestCount)
    }

    @Test fun cancellingStopsTheOneRequest() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val port = port()
        val pending = async(Dispatchers.IO) { port.send(request()) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

        withTimeout(5_000) { pending.cancelAndJoin() }

        assertTrue(pending.isCancelled)
        assertEquals(1, server.requestCount)
        assertThrows(CancellationException::class.java) { runBlocking { pending.await() } }
        Unit
    }

    @Test fun errorStatusesMapToTheSameKindsWithoutTheirBody() {
        val expected = mapOf(
            401 to ProviderFailureKind.AUTHENTICATION,
            402 to ProviderFailureKind.USAGE_CREDITS_EXHAUSTED,
            403 to ProviderFailureKind.FORBIDDEN,
            404 to ProviderFailureKind.MODEL_UNAVAILABLE,
            429 to ProviderFailureKind.RATE_LIMITED,
            500 to ProviderFailureKind.SERVER,
            503 to ProviderFailureKind.SERVER,
        )
        expected.forEach { (status, kind) ->
            server.enqueue(MockResponse().setResponseCode(status).setBody("""{"error":"secret-error-text $KEY"}"""))
            val failure = failure() as ProviderModelChatFailure

            assertEquals(kind, failure.kind)
            assertFalse(failure.message.orEmpty().contains("secret-error-text"))
            assertFalse(failure.stackTraceToString().contains(KEY))
        }
        assertEquals(expected.size, server.requestCount)
    }

    @Test fun redirectsAreNotFollowed() {
        val other = MockWebServer().apply { start() }
        try {
            for (status in listOf(301, 302, 307, 308)) {
                server.enqueue(MockResponse().setResponseCode(status).setHeader("Location", other.url("/elsewhere")))
                assertEquals(ProviderFailureKind.INVALID_RESPONSE, (failure() as ProviderModelChatFailure).kind)
            }
            assertEquals(0, other.requestCount)
        } finally {
            other.shutdown()
        }
    }

    @Test fun theAdapterCannotBeBuiltForAnythingButThisDevice() {
        listOf(
            CloudDestination.COMPATIBLE_TEST.url,
            "https://ollama.com/api/chat",
            "https://api.example.com/v1/chat/completions",
            "http://10.0.2.2/v1/chat/completions",
            "http://127.0.0.2/v1/chat/completions",
            "http://localhost.example.com/v1/chat/completions",
        ).forEach { url ->
            assertThrows(url, IllegalArgumentException::class.java) {
                LoopbackCompatibleChat.create(url.toHttpUrl(), OkHttpClient(), credential, usage(), { emptyList() })
            }
        }
        assertEquals(0, keyReads)
    }

    @Test fun aKeyIsBoundToItsOwnDestination() {
        val ollamaKey = object : DestinationCredential {
            override val destination = CloudDestination.OLLAMA
            override fun readForRequest(): String = error("never read")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LoopbackCompatibleChat.create(server.url("/"), OkHttpClient(), ollamaKey, usage(), { emptyList() })
        }
        assertThrows(IllegalArgumentException::class.java) {
            OpenAiCompatibleAdapter(CloudDestination.OLLAMA, ollamaKey, server.url("/"))
        }
        // The store of the saved Ollama key cannot stand in for a destination's key at all.
        assertFalse(DestinationCredential::class.java.isAssignableFrom(CredentialRepository::class.java))
        assertFalse(CredentialReader::class.java.isAssignableFrom(DestinationCredential::class.java))
    }

    @Test fun anUnusableKeySendsNothingAndIsNotQuoted() {
        for (bad in listOf("", "with space", "line\nbreak", "日本語")) {
            key = bad
            val failure = failure()

            assertTrue(failure is PreDispatchModelChatFailure)
            if (bad.isNotEmpty()) assertFalse(failure.stackTraceToString().contains(bad))
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun onlyRegisteredUrlsPassTheEgressCheck() {
        val now = System.currentTimeMillis()
        fun decide(url: String) = ChatEgressGate.evaluate(
            EgressContract(
                conversationId = CONVERSATION,
                currentMessageId = "m1",
                origin = DataOrigin.USER_AUTHORED,
                classification = DataClassification.PUBLIC,
                destination = url,
                plannedBody = "hello",
                context = emptyList(),
                preparation = PayloadPreparation.RAW,
                explicitSendIntentAtMillis = now,
                expiresAtMillis = now + 60_000,
                plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
            ),
            now,
        ).decision

        CloudDestination.entries.forEach { assertEquals(EgressContractDecision.APPROVED, decide(it.url)) }
        val registered = CloudDestination.COMPATIBLE_TEST.url
        listOf(
            "$registered/", "$registered?a=1", registered.replace("https", "http"), registered.uppercase(),
            "https://openai-compatible.test.invalid", "https://ollama.com/api/chat/", server.url("/v1").toString(), "",
        ).forEach { assertEquals(it, EgressContractDecision.DESTINATION_DENIED, decide(it)) }
    }

    @Test fun onlyTypedAndModelTurnsOfThisConversationAreSent() {
        fun user(text: String, origin: DataOrigin = DataOrigin.USER_AUTHORED,
            lineage: Set<DataOrigin> = setOf(origin), status: String = "COMPLETED",
            conversation: String = CONVERSATION, classification: DataClassification = DataClassification.UNKNOWN) =
            message(MessageRole.USER, text, origin, lineage, status, conversation, classification)
        fun assistant(text: String, lineage: Set<DataOrigin> = setOf(DataOrigin.USER_AUTHORED, DataOrigin.MODEL_OUTPUT),
            status: String = "COMPLETED", conversation: String = CONVERSATION) =
            message(MessageRole.ASSISTANT, text, DataOrigin.MODEL_OUTPUT, lineage, status, conversation)

        turn(user("送れる質問"), assistant("送れる返事"))
        for (origin in listOf(DataOrigin.CALENDAR, DataOrigin.GMAIL, DataOrigin.MEMORY, DataOrigin.DEVICE, DataOrigin.UNKNOWN)) {
            // The question came from there; its answer inherited that.
            turn(user("NG-question-$origin", origin), assistant("NG-reply-$origin",
                setOf(DataOrigin.USER_AUTHORED, DataOrigin.MODEL_OUTPUT, origin)))
            // Typed text whose answer used that source.
            turn(user("NG-asked-$origin"), assistant("NG-used-$origin",
                setOf(DataOrigin.USER_AUTHORED, DataOrigin.MODEL_OUTPUT, origin)))
            // A question that carries it, with an answer that lost the mark.
            turn(user("NG-marked-$origin", lineage = setOf(DataOrigin.USER_AUTHORED, origin)),
                assistant("NG-partner-$origin"))
        }
        turn(user("NG-other", conversation = "other"), assistant("NG-other-reply", conversation = "other"))
        for (status in listOf("PENDING", "FAILED", "CANCELLED", "UNKNOWN", "OUTCOME_UNKNOWN", "DELETED")) {
            history += user("NG-$status", status = status)
        }
        turn(user("NG-half"), assistant("NG-unfinished", status = "FAILED"))
        turn(user("NG-personal", classification = DataClassification.PERSONAL), assistant("NG-personal-reply"))
        history += assistant("NG-orphan")
        history += user("NG-unanswered")
        reply()

        send()

        assertEquals(
            listOf("user" to "送れる質問", "assistant" to "送れる返事", "user" to "今回の質問"),
            sentMessages(),
        )
    }

    @Test fun aGoogleDerivedInputIsStillRefusedEntirely() {
        turn("前の質問", "前の返事")
        for (origin in listOf(DataOrigin.CALENDAR, DataOrigin.GMAIL, DataOrigin.UNKNOWN)) {
            val refused = assertThrows(ModelChatFailure::class.java) {
                runBlocking { port().send(request(lineage = setOf(DataOrigin.USER_AUTHORED, origin))) }
            }
            assertTrue(refused.message.orEmpty().contains("source_lineage_denied"))
        }
        assertEquals(0, server.requestCount)
        assertEquals(0, keyReads)
    }

    @Test fun theOldestPairsGiveWayToTheByteLimit() {
        // Each pair is about 5,400 bytes of UTF-8 and within the character limit; two do not fit with the input.
        turn("古い質問" + "あ".repeat(900), "古い返事" + "あ".repeat(900))
        turn("新しい質問" + "い".repeat(900), "新しい返事" + "い".repeat(900))
        val input = "う".repeat(2_000)
        reply()

        send(input)

        val messages = sentMessages()
        assertEquals(listOf("user", "assistant", "user"), messages.map { it.first })
        assertTrue(messages[0].second.startsWith("新しい質問"))
        assertEquals("the input is never clipped", input, messages.last().second)
        assertTrue(messages.sumOf { it.second.toByteArray().size } <= 16 * 1024)
    }

    @Test fun theExistingCharacterLimitAlsoHoldsAndNothingIsClipped() {
        turn("1".repeat(1_500), "2".repeat(1_500))
        turn("3".repeat(1_500), "4".repeat(1_500))
        reply()

        send()

        assertEquals(listOf("3".repeat(1_500), "4".repeat(1_500), "今回の質問"), sentMessages().map { it.second })
    }

    @Test fun anInputThatAloneExceedsTheLimitIsRefusedBeforeSending() {
        turn("前の質問", "前の返事")

        val refused = assertThrows(ModelChatFailure::class.java) { send("あ".repeat(6_000)) }

        assertTrue(refused.message.orEmpty().contains("limit_exceeded"))

        assertEquals(0, server.requestCount)
        assertEquals(0, keyReads)
    }

    @Test fun usageCountsTheHistoryThatWasSent() {
        turn("12345", "67890")
        reply()
        val sendId = UUID.randomUUID().toString()
        val usage = usage()

        runBlocking { port(usage = usage).send(request("abcde", sendId = sendId)) }

        assertEquals(15L * 4, runBlocking { usage.ledgerRow(sendId) }!!.estimatedInputTokens)
    }

    @Test fun theChatSendsItsOwnEarlierTurnsAndKeepsNoPartialReply() {
        lateinit var chat: ChatViewModel
        chat = ChatViewModel(LoopbackCompatibleChat.create(
            server.url("/v1/chat/completions"), OkHttpClient(), credential, usage(),
            { chat.state.value.conversation.messages },
        ))
        fun say(text: String) {
            chat.updateInput(text)
            chat.sendMessage()
            runBlocking {
                withTimeout(10_000) {
                    chat.state.first { state -> !state.isLoading && state.conversation.messages.none { it.status == "PENDING" } }
                }
            }
        }

        reply(answer("返事1"))
        say("質問1")
        reply(answer("返事2"))
        say("質問2")
        reply(sse(delta("途中まで")))
        say("失敗する質問")

        assertEquals(listOf("user" to "質問1"), sentMessages())
        assertEquals(listOf("user" to "質問1", "assistant" to "返事1", "user" to "質問2"), sentMessages())
        assertEquals(
            listOf("user" to "質問1", "assistant" to "返事1", "user" to "質問2", "assistant" to "返事2",
                "user" to "失敗する質問"),
            sentMessages(),
        )
        val messages = chat.state.value.conversation.messages
        assertFalse(messages.any { it.text.contains("途中まで") })
        assertNull(chat.state.value.streamingPreview)
        assertEquals(listOf("返事1", "返事2"), messages.filter { it.role == MessageRole.ASSISTANT }.map { it.text })
    }

    private companion object {
        const val CONVERSATION = "conversation"
        const val KEY = "synthetic-compatible-key"
        const val DONE = "[DONE]"
    }
}

package app.serea.android.assistant.taskproposal.chat

import app.serea.android.CloudDestination
import app.serea.android.CloudProviderRegistryTest
import app.serea.android.DataOrigin
import app.serea.android.DestinationCredential
import app.serea.android.LoopbackCompatibleChat
import app.serea.android.ModelChatFailure
import app.serea.android.ModelChatRequest
import app.serea.android.ModelChatResponse
import app.serea.android.UsageRepository
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** A proposal carried by the OpenAI-compatible wire format, checked by the same rules as Ollama's. */
class CompatibleTaskProposalTest {
    private val server = MockWebServer().apply { start() }
    private val credential = object : DestinationCredential {
        override val destination = CloudDestination.COMPATIBLE_TEST
        override fun readForRequest() = "synthetic-compatible-key"
    }

    @After fun stop() = server.shutdown()

    private fun send(
        vararg data: String,
        chunkBytes: Int = 4_096,
        reader: TaskProposalToolReader? = TaskProposalToolReader(),
    ): ModelChatResponse {
        server.enqueue(MockResponse().setChunkedBody(data.joinToString("") { "data: $it\n\n" }, chunkBytes))
        val port = LoopbackCompatibleChat.create(
            server.url("/v1/chat/completions"), OkHttpClient(), credential,
            UsageRepository(CloudProviderRegistryTest.MemoryUsageDao()), { emptyList() }, reader,
        )
        return runBlocking {
            port.send(ModelChatRequest("c", "牛乳を買うのを追加して",
                bodySourceLineage = setOf(DataOrigin.USER_AUTHORED)))
        }
    }

    private fun toolDelta(vararg calls: String, content: String? = null) =
        """{"choices":[{"index":0,"delta":{${content?.let { "\"content\":${Gson().toJson(it)}," }.orEmpty()}"tool_calls":[${calls.joinToString(",")}]},"finish_reason":null}]}"""

    private fun first(arguments: String = "", name: String = PROPOSE_TASK_ADD, index: Int = 0, id: String = "call_1") =
        """{"index":$index,"id":"$id","type":"function","function":{"name":"$name","arguments":${Gson().toJson(arguments)}}}"""

    private fun more(arguments: String, index: Int = 0) =
        """{"index":$index,"function":{"arguments":${Gson().toJson(arguments)}}}"""

    private fun finish(reason: String = "tool_calls") =
        """{"choices":[{"index":0,"delta":{},"finish_reason":"$reason"}]}"""

    private fun proposalFor(arguments: String, name: String = PROPOSE_TASK_ADD) =
        send(toolDelta(first(arguments, name)), finish(), DONE, reader = TaskProposalToolReader())
            .taskProposal

    @Test fun argumentsSplitAnywhereAreJoined() {
        val arguments = """{"title":"牛乳を買う","description":"低脂肪の🥛","due_date":"2026-12-31","priority":"high"}"""
        val pieces = arguments.chunked(3)

        val response = send(
            toolDelta(first()),
            *pieces.map { toolDelta(more(it)) }.toTypedArray(),
            finish(),
            DONE,
            chunkBytes = 1,
        )

        assertEquals("", response.text)
        val proposal = response.taskProposal
        assertNotNull(proposal)
        assertEquals("牛乳を買う", proposal!!.title)
        assertEquals("低脂肪の🥛", proposal.description)
        assertNotEquals("the wire's id is not the proposal's", "call_1", proposal.proposalId)
    }

    @Test fun theSameDeclarationIsOfferedAndTextMayComeWithIt() {
        val response = send(toolDelta(first("""{"title":"a"}"""), content = "提案します"), finish("stop"), DONE)

        assertEquals("提案します", response.text)
        assertNotNull(response.taskProposal)
        val body = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
        assertEquals(TaskProposalToolReader().tools(), body.getAsJsonArray("tools"))
        assertEquals(1, body.getAsJsonArray("tools").size())
    }

    @Test fun anythingButOneWellFormedCallIsNoProposal() {
        val good = """{"title":"a"}"""
        val cases = mapOf(
            "two calls in one chunk" to listOf(toolDelta(first(good), first(good, index = 1, id = "call_2"))),
            "second index later" to listOf(toolDelta(first(good)), toolDelta(first(good, index = 1, id = "call_2"))),
            "two calls, same index" to listOf(toolDelta(first(good)), toolDelta(first(good, id = "call_2"))),
            "name twice" to listOf(toolDelta(first("")), toolDelta(first(good))),
            "no name" to listOf(toolDelta(more(good))),
            "unknown field" to listOf(toolDelta("""{"index":0,"extra":1,"function":{"name":"$PROPOSE_TASK_ADD","arguments":"{}"}}""")),
            "other type" to listOf(toolDelta("""{"index":0,"type":"custom","function":{"name":"$PROPOSE_TASK_ADD","arguments":"{\"title\":\"a\"}"}}""")),
            "arguments not text" to listOf(toolDelta("""{"index":0,"function":{"name":"$PROPOSE_TASK_ADD","arguments":{"title":"a"}}}""")),
            "oversized arguments" to listOf(toolDelta(first("""{"title":"""" + "a".repeat(17 * 1024) + "\"}"))),
        )
        for ((name, chunks) in cases) {
            // Text keeps the reply itself valid; only the proposal is dropped.
            val response = send(
                *chunks.toTypedArray(),
                """{"choices":[{"index":0,"delta":{"content":"本文"}}]}""",
                finish(),
                DONE,
            )

            assertEquals(name, "本文", response.text)
            assertNull(name, response.taskProposal)
        }
    }

    @Test fun argumentsAreCheckedAsStrictlyAsOllamas() {
        assertNotNull(proposalFor("""{"title":"a"}""") )
        val refused = listOf(
            """{"title":"a","approve":true}""",
            """{"title":"a","title":"b"}""",
            """{"title":1}""",
            """{"title":""}""",
            """{"description":"a"}""",
            """{"title":"a","due_date":"tomorrow"}""",
            """{"title":"a","priority":"urgent"}""",
            """{"title":"a"} trailing""",
            """{"title":"a"""",
            "[]",
            "",
        )
        for (arguments in refused) {
            // With no text either, nothing is left of the reply.
            assertThrows(arguments, ModelChatFailure::class.java) { proposalFor(arguments) }
        }
    }

    @Test fun completionChangeAndDeletionAreNotProposed() {
        for (name in listOf("propose_task_complete", "propose_task_update", "propose_task_delete")) {
            assertThrows(name, ModelChatFailure::class.java) { proposalFor("""{"title":"a"}""", name) }
        }
    }

    @Test fun aCallCutOffBeforeTheEndIsNotRead() {
        val call = toolDelta(first("""{"title":"a"}"""))
        for (data in listOf(listOf(call), listOf(call, finish()), listOf(call, DONE), listOf(call, finish("length"), DONE))) {
            assertThrows(ModelChatFailure::class.java) { send(*data.toTypedArray()) }
        }
    }

    @Test fun aCallThatWasNotAskedForIsIgnored() {
        assertThrows(ModelChatFailure::class.java) {
            send(toolDelta(first("""{"title":"a"}""")), finish(), DONE, reader = null)
        }
    }

    private companion object {
        const val DONE = "[DONE]"
    }
}

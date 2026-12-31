package app.serea.android

import app.serea.android.tasks.TaskProposal
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * OpenAI-compatible Chat Completions with SSE. It can only be built for a server on this device:
 * no constructor accepts another address. There is no retry, redirect or fallback.
 */
internal class OpenAiCompatibleAdapter(
    private val registered: CloudDestination,
    private val credential: DestinationCredential,
    private val endpoint: HttpUrl,
    client: OkHttpClient = CloudHttpTransport.defaultClient(),
    private val proposalReader: CloudTaskProposalReader? = null,
) : CloudChatProvider {
    init {
        require(endpoint.host == "127.0.0.1" || endpoint.host == "localhost") {
            "Only a loopback test server is allowed."
        }
        require(registered != CloudDestination.OLLAMA) { "Ollama has its own wire format." }
        require(credential.destination == registered) { "The key belongs to another destination." }
    }

    private val client = CloudHttpTransport.singleAttempt(client)
    override val providerId: String = registered.id
    override val networkScope = CloudProviderNetworkScope.LOOPBACK_TEST
    override val destination: String = registered.url
    override val capabilities = CloudProviderCapabilities(
        supportsStreaming = true,
        supportedRoles = setOf("system", "user", "assistant"),
        maxInputBytes = registered.maxInputBytes,
        maxOutputTokens = registered.maxOutputTokens,
    )
    override val allowsTestFixtureModels: Boolean = true

    override suspend fun send(
        payload: EgressApprovedPayload,
        onDelta: (String) -> Unit,
        selectedModelId: String?,
        outputTokenLimit: Int,
    ): CloudReply {
        if (payload.target != EgressTarget.CLOUD) throw ProviderPreDispatchFailure(ProviderFailureKind.FORBIDDEN)
        if (selectedModelId != registered.modelId || payload.selectedModelId != selectedModelId) {
            throw ProviderPreDispatchFailure(ProviderFailureKind.MODEL_UNAVAILABLE)
        }
        if (payload.destination != destination || payload.origin != DataOrigin.USER_AUTHORED ||
            payload.classification != DataClassification.PUBLIC ||
            payload.dispatchPurpose != CloudDispatchPurpose.NORMAL_CHAT ||
            payload.conversationId.isNullOrBlank() || payload.sendId.isNullOrBlank()
        ) {
            throw ProviderPreDispatchFailure(ProviderFailureKind.FORBIDDEN)
        }
        val inputBytes = payload.messages.sumOf { (role, content) ->
            role.length.toLong() + content.toByteArray(Charsets.UTF_8).size + 64L
        }
        if (inputBytes > capabilities.maxInputBytes || outputTokenLimit !in 1..capabilities.maxOutputTokens) {
            throw ProviderPreDispatchFailure(ProviderFailureKind.LIMIT_EXCEEDED)
        }
        val request = withContext(Dispatchers.IO) {
            val key = try {
                credential.readForRequest()
            } catch (_: IllegalStateException) {
                throw ProviderPreDispatchFailure(ProviderFailureKind.CREDENTIAL_MISSING)
            } catch (_: HistoryUnavailableException) {
                throw ProviderPreDispatchFailure(ProviderFailureKind.CREDENTIAL_INVALID)
            }
            // Checked here so that no library exception can quote a malformed key.
            if (key.isEmpty() || key.any { it !in '!'..'~' }) {
                throw ProviderPreDispatchFailure(ProviderFailureKind.CREDENTIAL_INVALID)
            }
            val json = JsonObject().apply {
                addProperty("model", registered.modelId)
                add("messages", JsonArray().apply {
                    payload.messages.forEach { (role, content) ->
                        add(JsonObject().apply { addProperty("role", role); addProperty("content", content) })
                    }
                })
                addProperty("stream", true)
                addProperty("max_tokens", outputTokenLimit)
                proposalReader?.let { add("tools", it.tools()) }
            }
            Request.Builder().url(endpoint)
                .header("Authorization", "Bearer $key")
                .header("Accept", "text/event-stream")
                .post(Gson().toJson(json).toRequestBody(CloudHttpTransport.JSON_MEDIA_TYPE)).build()
        }
        return CloudHttpTransport.sendOnce(client, request) { response, active -> consume(response, onDelta, active) }
    }

    private fun consume(response: Response, onDelta: (String) -> Unit, active: () -> Boolean): CloudReply =
        response.use {
            val source = CloudHttpTransport.checkedBody(response)
            val reply = CompletionStream(onDelta, toolsOffered = proposalReader != null)
            val data = mutableListOf<String>()
            fun endOfEvent() {
                if (data.isNotEmpty()) reply.event(data.joinToString("\n"))
                data.clear()
            }
            CloudHttpTransport.forEachLine(source, active) { line ->
                when {
                    line.isEmpty() -> endOfEvent()
                    line.startsWith(":") || IGNORED_FIELDS.any(line::startsWith) -> Unit
                    line.startsWith("data:") -> data += line.removePrefix("data:").removePrefix(" ")
                    else -> invalid()
                }
            }
            // A last event without its blank line is read too; a cut-off one cannot pass the checks.
            endOfEvent()
            reply.finish(proposalReader)
        }

    /** The state of one streamed completion. Thinking fields are never read, shown or kept. */
    private class CompletionStream(
        private val onDelta: (String) -> Unit,
        private val toolsOffered: Boolean,
    ) {
        private val answer = StringBuilder()
        private var answerBytes = 0
        private var finishReason: String? = null
        private var done = false
        private var inputTokens: Int? = null
        private var outputTokens: Int? = null
        private val call = ToolCallAssembly()

        fun event(data: String) {
            if (done) invalid()
            if (data == "[DONE]") {
                done = true
                return
            }
            val chunk = CloudHttpTransport.strictJsonObject(data)
            if (!CloudHttpTransport.hasUniqueKeys(data)) invalid()
            // A provider can report an error inside a successful response. Its text is not kept.
            if (chunk.present("error") != null) invalid()
            chunk.present("usage")?.let { usage ->
                val counts = usage.asObject()
                inputTokens = CloudHttpTransport.tokenCount(counts.get("prompt_tokens")) ?: inputTokens
                outputTokens = CloudHttpTransport.tokenCount(counts.get("completion_tokens")) ?: outputTokens
            }
            val choices = chunk.get("choices")?.takeIf { it.isJsonArray }?.asJsonArray ?: invalid()
            if (choices.size() > 1) invalid()
            if (choices.size() == 1) choice(choices.get(0).asObject())
        }

        private fun choice(choice: JsonObject) {
            choice.present("index")?.let { if (!it.isZero()) invalid() }
            val delta = choice.present("delta")?.asObject()
            val content = delta?.present("content")?.let { it.asText() ?: invalid() }.orEmpty()
            val toolCalls = delta?.present("tool_calls")
            val reason = choice.present("finish_reason")?.let { it.asText() ?: invalid() }
            // Nothing may be added after the reply was declared finished.
            if (finishReason != null && (content.isNotEmpty() || toolCalls != null || reason != null)) invalid()
            if (content.isNotEmpty()) {
                answerBytes += content.toByteArray(Charsets.UTF_8).size
                if (answerBytes > CloudHttpTransport.MAX_RESPONSE_BYTES) {
                    throw ProviderFailure(ProviderFailureKind.LIMIT_EXCEEDED)
                }
                answer.append(content)
                onDelta(content)
            }
            toolCalls?.let(call::add)
            if (delta?.present("function_call") != null) call.reject()
            if (reason != null) finishReason = reason
        }

        fun finish(reader: CloudTaskProposalReader?): CloudReply {
            // "length", "content_filter" and the like mean the answer is not the whole answer.
            val finished = finishReason == "stop" || (toolsOffered && finishReason == "tool_calls")
            if (!done || !finished) invalid()
            val proposal: TaskProposal? = reader?.let { call.complete(it) }
            if (answer.isEmpty() && proposal == null) invalid()
            val usage = if (inputTokens != null || outputTokens != null) ProviderUsage(inputTokens, outputTokens) else null
            return CloudReply(answer.toString(), usage, proposal)
        }
    }

    /**
     * Joins the fragments of one streamed tool call. The wire's index, id and type are only checked
     * for their form; anything else, or a second call, leaves the reply without a proposal.
     */
    private class ToolCallAssembly {
        private var rejected = false
        private var id: String? = null
        private var name: String? = null
        private val arguments = StringBuilder()
        private var argumentBytes = 0

        fun reject() { rejected = true }

        fun add(toolCalls: JsonElement) {
            if (rejected) return
            try {
                toolCalls.asJsonArray.forEach { fragment(it.asJsonObject) }
            } catch (_: RuntimeException) {
                reject()
            }
        }

        private fun fragment(fragment: JsonObject) {
            require(fragment.keySet().all { it in setOf("index", "id", "type", "function") })
            require(requireNotNull(fragment.get("index")).isZero())
            fragment.present("id")?.let {
                val value = requireNotNull(it.asText())
                require(value.isNotBlank() && value.length <= MAX_ID_CHARS && (id == null || id == value))
                id = value
            }
            fragment.present("type")?.let { require(it.asText() == "function") }
            val function = fragment.present("function")?.asJsonObject ?: return
            require(function.keySet().all { it == "name" || it == "arguments" })
            function.present("name")?.let {
                require(name == null)
                name = requireNotNull(it.asText())
            }
            function.present("arguments")?.let {
                val piece = requireNotNull(it.asText())
                argumentBytes += piece.toByteArray(Charsets.UTF_8).size
                require(argumentBytes <= MAX_ARGUMENT_BYTES)
                arguments.append(piece)
            }
        }

        fun complete(reader: CloudTaskProposalReader): TaskProposal? {
            val calledName = name
            return if (rejected || calledName == null) null else reader.readCall(calledName, arguments.toString())
        }
    }

    private companion object {
        const val MAX_ARGUMENT_BYTES = 16 * 1024
        const val MAX_ID_CHARS = 256
        val IGNORED_FIELDS = listOf("event:", "id:", "retry:")

        fun invalid(): Nothing = throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)

        fun JsonObject.present(key: String): JsonElement? = get(key)?.takeUnless { it.isJsonNull }
        fun JsonElement.asObject(): JsonObject = takeIf { it.isJsonObject }?.asJsonObject ?: invalid()
        fun JsonElement.asText(): String? = takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        fun JsonElement.isZero(): Boolean = isJsonPrimitive && asJsonPrimitive.isNumber && asString == "0"
    }
}

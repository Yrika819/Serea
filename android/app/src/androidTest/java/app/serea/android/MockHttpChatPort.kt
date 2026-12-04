package app.serea.android

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.tls.HandshakeCertificates
import java.util.concurrent.TimeUnit

/** Test-only Ollama-shaped provider. It accepts loopback MockWebServer endpoints and has no credentials. */
internal class MockHttpChatPort(endpoint: HttpUrl, certificates: HandshakeCertificates) : ModelChatPort {
    private val endpoint = endpoint.also {
        require(it.isHttps && it.host in setOf("127.0.0.1", "localhost"))
    }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .sslSocketFactory(certificates.sslSocketFactory(), certificates.trustManager)
        .callTimeout(10, TimeUnit.SECONDS).build()

    override suspend fun send(request: ModelChatRequest): ModelChatResponse = withContext(Dispatchers.IO) {
        val contract = request.egressContract
            ?: throw PreDispatchModelChatFailure("Loopback HTTP requires a typed Egress contract.")
        val evaluation = ChatEgressGate.evaluate(contract, System.currentTimeMillis())
        val approved = evaluation.payload
            ?: throw PreDispatchModelChatFailure("Loopback HTTP rejected the Egress contract: ${evaluation.decision}.")
        if (approved.target != EgressTarget.CLOUD ||
            approved.destination != "https://ollama.com/api/chat" ||
            contract.destination != approved.destination ||
            approved.selectedModelId != request.selectedModelId ||
            contract.conversationId != request.conversationId || contract.currentMessageId != request.sendId ||
            contract.plannedBody != request.message || contract.context != request.context ||
            contract.classification != request.classification ||
            contract.plannedBodySourceLineage != request.bodySourceLineage.toSet()) {
            throw PreDispatchModelChatFailure("Loopback HTTP accepts only the exact approved Ollama Cloud payload.")
        }
        val messages = JsonArray().apply {
            approved.messages.forEach { (role, content) -> add(JsonObject().apply {
                addProperty("role", role)
                addProperty("content", content)
            }) }
        }
        val body = JsonObject().apply {
            addProperty("model", request.selectedModelId ?: "mock-http")
            addProperty("stream", false)
            add("messages", messages)
        }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val response = client.newCall(Request.Builder().url(endpoint).post(body).build()).execute()
        response.use {
            if (!it.isSuccessful) throw ModelChatFailure("Mock HTTP provider returned ${it.code}.")
            val json = try { JsonParser.parseString(it.body?.string().orEmpty()).asJsonObject }
            catch (_: Exception) { throw ModelChatFailure("Mock HTTP provider returned an invalid response.") }
            val text = json.getAsJsonObject("message")?.get("content")?.asString
                ?: throw ModelChatFailure("Mock HTTP provider omitted its response.")
            val usage = if (json.has("prompt_eval_count") && json.has("eval_count")) ProviderUsage(
                json.get("prompt_eval_count").asInt.coerceAtLeast(0), json.get("eval_count").asInt.coerceAtLeast(0),
            ) else null
            ModelChatResponse(text, usage)
        }
    }
}

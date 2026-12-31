package app.serea.android.assistant.taskproposal.chat

import app.serea.android.CatalogUsageAttributionResolver
import app.serea.android.CloudProviderRegistry
import app.serea.android.CloudSettings
import app.serea.android.CredentialReader
import app.serea.android.DataClassification
import app.serea.android.DataOrigin
import app.serea.android.DirectProviderChatComposition
import app.serea.android.EgressContract
import app.serea.android.FakeModelCatalog
import app.serea.android.Knowledge
import app.serea.android.ModelAvailability
import app.serea.android.ModelCapabilities
import app.serea.android.ModelChatPort
import app.serea.android.ModelChatRequest
import app.serea.android.ModelChatResponse
import app.serea.android.ModelDescriptor
import app.serea.android.ModelPricing
import app.serea.android.ModelRoutingPolicy
import app.serea.android.ModelSelectionMode
import app.serea.android.ModelVerificationStatus
import app.serea.android.OllamaCloudAdapter
import app.serea.android.OllamaCloudRequestLimits
import app.serea.android.PayloadPreparation
import app.serea.android.UsageRepository
import java.time.Instant
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/** Stored as the reply when a proposal came with no text of its own. */
internal const val PROPOSAL_ONLY_REPLY = "提案があります。"

/**
 * The only chat that can receive a proposal: typed text to a test server on
 * this device, through the existing routing, egress check, usage accounting and
 * adapter. The adapter refuses any other address when it is built.
 */
internal object LoopbackTaskProposalChat {
    private const val MODEL_ID = "serea-test-proposal"

    fun create(
        endpoint: HttpUrl,
        client: OkHttpClient,
        credentials: CredentialReader,
        usage: UsageRepository,
        inbox: TaskProposalInbox,
    ): ModelChatPort {
        val catalog = FakeModelCatalog(
            listOf(
                ModelDescriptor(
                    id = MODEL_ID,
                    providerId = "ollama",
                    displayName = "Serea task proposal test server (fictional)",
                    contextWindow = Knowledge.Known(8_192),
                    maxOutput = Knowledge.Known(OllamaCloudRequestLimits.OUTPUT_TOKENS),
                    capabilities = ModelCapabilities(input = setOf("text/plain")),
                    pricing = ModelPricing(Knowledge.UNKNOWN, Knowledge.UNKNOWN),
                    availability = ModelAvailability.AVAILABLE,
                    authorized = true,
                    lastVerifiedAt = Instant.now().toString(),
                    source = "fictional loopback test server; no external service",
                    verificationStatus = ModelVerificationStatus.TEST_FIXTURE,
                ),
            ),
        )
        val settings = CloudSettings(enabled = true, modelId = MODEL_ID)
        val adapter = OllamaCloudAdapter(
            credentials, settings, endpoint, client, catalog, setOf("ollama"), TaskProposalToolReader(),
        )
        val gated = DirectProviderChatComposition.create(
            credentials = credentials,
            usage = usage,
            settings = settings,
            catalog = catalog,
            routingPolicy = {
                ModelRoutingPolicy(
                    mode = ModelSelectionMode.MANUAL,
                    manualModelId = MODEL_ID,
                    maxInputTokens = OllamaCloudRequestLimits.INPUT_TOKENS,
                    requestedOutputTokens = OllamaCloudRequestLimits.OUTPUT_TOKENS,
                    allowedProviderIds = setOf("ollama"),
                )
            },
            usageAttributionResolver = CatalogUsageAttributionResolver(catalog),
            cloudProviderRegistry = CloudProviderRegistry(listOf(adapter), adapter.allowedProviderIds),
            maxConcurrentRequests = OllamaCloudRequestLimits.CONCURRENT_REQUESTS,
        )
        return TaskProposalChatPort(gated, inbox)
    }
}

/**
 * States the send for the existing egress check, and hands a proposal in a
 * finished reply to the inbox so that only its text goes on to the chat.
 *
 * Only the typed message is sent: no earlier turn, memory or task. It is
 * declared public because this composition reaches only a test server on the
 * device with synthetic input. Its provenance is passed on as it is, so the
 * check still refuses Gmail and Calendar text.
 */
private class TaskProposalChatPort(
    private val gated: ModelChatPort,
    private val inbox: TaskProposalInbox,
) : ModelChatPort {
    override suspend fun send(request: ModelChatRequest): ModelChatResponse = send(request, {})

    override suspend fun send(request: ModelChatRequest, onDelta: (String) -> Unit): ModelChatResponse {
        request.memoryDispatchAuthorization?.omitBeforeDispatch()
        val classification = request.classification.takeUnless { it == DataClassification.UNKNOWN }
            ?: DataClassification.PUBLIC
        val now = System.currentTimeMillis()
        val response = gated.send(
            request.copy(
                context = emptyList(),
                memoryDispatchAuthorization = null,
                classification = classification,
                egressContract = EgressContract(
                    conversationId = request.conversationId,
                    currentMessageId = request.sendId,
                    origin = DataOrigin.USER_AUTHORED,
                    classification = classification,
                    destination = "https://ollama.com/api/chat",
                    plannedBody = request.message,
                    context = emptyList(),
                    preparation = PayloadPreparation.RAW,
                    explicitSendIntentAtMillis = now,
                    expiresAtMillis = now + 60_000,
                    plannedBodySourceLineage = request.bodySourceLineage.toSet(),
                ),
            ),
            onDelta,
        )
        val proposal = response.taskProposal ?: return response
        // A cancelled or timed-out send offers nothing.
        coroutineContext.ensureActive()
        inbox.offer(OfferedTaskProposal(request.conversationId, request.sendId, proposal))
        return ModelChatResponse(response.text.ifEmpty { PROPOSAL_ONLY_REPLY }, response.usage)
    }
}

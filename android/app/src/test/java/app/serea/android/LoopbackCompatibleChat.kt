package app.serea.android

import java.time.Instant
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/**
 * The whole path for the OpenAI-compatible format, for a test server on this device only: history
 * selection, the existing egress check, routing, usage accounting and the adapter. It is test code,
 * so no APK contains it.
 *
 * It declares the typed text and the selected turns PUBLIC **only because the sole reachable server
 * is on this device**. Never reuse this declaration for a send that leaves the device.
 */
internal object LoopbackCompatibleChat {
    fun create(
        endpoint: HttpUrl,
        client: OkHttpClient,
        credential: DestinationCredential,
        usage: UsageRepository,
        history: suspend (conversationId: String) -> List<ChatMessage>,
        proposalReader: CloudTaskProposalReader? = null,
    ): ModelChatPort {
        val destination = CloudDestination.COMPATIBLE_TEST
        val adapter = OpenAiCompatibleAdapter(destination, credential, endpoint, client, proposalReader)
        val catalog = FakeModelCatalog(
            listOf(
                ModelDescriptor(
                    id = destination.modelId,
                    providerId = destination.id,
                    displayName = "Serea compatible test server (fictional)",
                    contextWindow = Knowledge.Known(destination.contextWindowTokens),
                    maxOutput = Knowledge.Known(destination.maxOutputTokens),
                    capabilities = ModelCapabilities(
                        input = setOf("text/plain"),
                        // The router asks for it before it routes a long or "analyze" message.
                        reasoning = Knowledge.Known(true),
                        toolCalling = Knowledge.Known(proposalReader != null),
                    ),
                    pricing = ModelPricing(Knowledge.UNKNOWN, Knowledge.UNKNOWN),
                    availability = ModelAvailability.AVAILABLE,
                    authorized = true,
                    lastVerifiedAt = Instant.now().toString(),
                    source = "fictional loopback test server; no external service",
                    verificationStatus = ModelVerificationStatus.TEST_FIXTURE,
                ),
            ),
        )
        val gated = DirectProviderChatComposition.create(
            credentials = null,
            usage = usage,
            settings = CloudSettings(enabled = true, modelId = destination.modelId),
            catalog = catalog,
            routingPolicy = {
                ModelRoutingPolicy(
                    mode = ModelSelectionMode.MANUAL,
                    manualModelId = destination.modelId,
                    requestedOutputTokens = destination.maxOutputTokens,
                    allowedProviderIds = setOf(destination.id),
                )
            },
            cloudProviderRegistry = CloudProviderRegistry(listOf(adapter), setOf(destination.id)),
            maxConcurrentRequests = 1,
        )
        return HistoryDeclaringPort(gated, destination, history)
    }

    private class HistoryDeclaringPort(
        private val gated: ModelChatPort,
        private val destination: CloudDestination,
        private val history: suspend (String) -> List<ChatMessage>,
    ) : ModelChatPort {
        override suspend fun send(request: ModelChatRequest): ModelChatResponse = send(request, {})

        override suspend fun send(request: ModelChatRequest, onDelta: (String) -> Unit): ModelChatResponse {
            // Memory never goes to a cloud destination.
            request.memoryDispatchAuthorization?.omitBeforeDispatch()
            val classification = request.classification.asLoopbackPublic()
            // The limit covers the input and the history together, counted as the egress check counts.
            val inputBytes = request.message.toByteArray(Charsets.UTF_8).size.toLong() + MESSAGE_OVERHEAD_BYTES
            val context = ChatContextBuilder.selectSendableTurns(
                history = history(request.conversationId).filter { it.id != request.sendId },
                conversationId = request.conversationId,
                maxCharacters = ChatContextBuilder.historyCharacterBudget(
                    destination.contextWindowTokens, request.message, destination.maxOutputTokens,
                ),
                maxBytes = destination.maxInputBytes - inputBytes,
            ).map { it.copy(classification = it.classification.asLoopbackPublic()) }
            val now = System.currentTimeMillis()
            return gated.send(
                request.copy(
                    context = context,
                    memoryDispatchAuthorization = null,
                    classification = classification,
                    egressContract = EgressContract(
                        conversationId = request.conversationId,
                        currentMessageId = request.sendId,
                        origin = DataOrigin.USER_AUTHORED,
                        classification = classification,
                        destination = destination.url,
                        plannedBody = request.message,
                        context = context,
                        preparation = PayloadPreparation.RAW,
                        explicitSendIntentAtMillis = now,
                        expiresAtMillis = now + 60_000,
                        plannedBodySourceLineage = request.bodySourceLineage.toSet(),
                    ),
                ),
                onDelta,
            )
        }

        private fun DataClassification.asLoopbackPublic(): DataClassification =
            if (this == DataClassification.UNKNOWN) DataClassification.PUBLIC else this

        private companion object {
            /** Role name and per-message allowance, as in the egress byte count. */
            const val MESSAGE_OVERHEAD_BYTES = 68L
        }
    }
}

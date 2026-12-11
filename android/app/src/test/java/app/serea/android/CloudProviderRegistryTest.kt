package app.serea.android

import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val SYNTHETIC_DEFAULT_DESTINATION = "https://ollama.com/api/chat"

class CloudProviderRegistryTest {
    private val ollamaDestination = SYNTHETIC_DEFAULT_DESTINATION
    private val now = System.currentTimeMillis()
    private val ollamaCatalogNow = Instant.parse("2026-12-03T23:59:00Z").toEpochMilli()

    private fun ollamaCatalog() = OllamaGemma4CloudCatalog.create { Instant.ofEpochMilli(ollamaCatalogNow) }

    private fun descriptor(id: String, providerId: String) = ModelDescriptor(
        id = id,
        providerId = providerId,
        displayName = "Synthetic $providerId",
        contextWindow = Knowledge.Known(1024),
        maxOutput = Knowledge.Known(64),
        capabilities = ModelCapabilities(setOf("text/plain")),
        availability = ModelAvailability.AVAILABLE,
        authorized = true,
        lastVerifiedAt = Instant.ofEpochMilli(now - 1_000).toString(),
        source = "synthetic provider registry test",
        verificationStatus = ModelVerificationStatus.TEST_FIXTURE,
    )

    private fun catalog() = FakeModelCatalog(listOf(
        descriptor("synthetic-a/model-v1", "synthetic-a"),
        descriptor("synthetic-b/model-v1", "synthetic-b"),
        descriptor("synthetic-c/model-v1", "synthetic-c"),
    ))

    private fun contract(
        modelId: String,
        sendId: String,
        context: List<ContextMessage> = emptyList(),
        endpoint: String = ollamaDestination,
    ) = EgressContract(
        conversationId = "conversation-$sendId",
        currentMessageId = sendId,
        origin = DataOrigin.USER_AUTHORED,
        classification = DataClassification.PUBLIC,
        destination = endpoint,
        plannedBody = "synthetic prompt",
        context = context,
        preparation = PayloadPreparation.RAW,
        explicitSendIntentAtMillis = now,
        expiresAtMillis = now + 30_000,
        selectedModelId = null,
        plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
    )

    private fun request(modelId: String, sendId: String, context: List<ContextMessage> = emptyList()) =
        ModelChatRequest(
            conversationId = "conversation-$sendId",
            message = "synthetic prompt",
            sendId = sendId,
            classification = DataClassification.PUBLIC,
            context = context,
            egressContract = contract(modelId, sendId, context),
            selectedModelId = null,
            bodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )

    private fun assistantContext(sendId: String) = listOf(ContextMessage(
        role = MessageRole.ASSISTANT,
        text = "previous assistant answer",
        classification = DataClassification.PUBLIC,
        sourceMessageId = "context-$sendId",
        origin = DataOrigin.USER_AUTHORED,
        conversationId = "conversation-$sendId",
        sourceLineage = setOf(DataOrigin.USER_AUTHORED),
    ))

    private fun registry(a: SyntheticProvider, b: SyntheticProvider) =
        CloudProviderRegistry(listOf(a, b), setOf("synthetic-a", "synthetic-b"))

    private fun composition(
        models: ModelCatalog,
        registry: CloudProviderRegistry,
        dao: MemoryUsageDao,
        modelId: String,
        sendId: String,
        outputTokens: Int = 32,
    ): ModelChatPort = DirectProviderChatComposition.create(
        credentials = object : CredentialReader { override fun readForRequest() = error("synthetic providers do not read credentials") },
        usage = UsageRepository(dao) { now },
        settings = CloudSettings(enabled = true),
        catalog = models,
        routingPolicy = {
            ModelRoutingPolicy(mode = ModelSelectionMode.MANUAL, manualModelId = modelId,
                requestedOutputTokens = outputTokens, allowedProviderIds = setOf("synthetic-a", "synthetic-b", "synthetic-c"))
        },
        cloudProviderRegistry = registry,
    )

    @Test fun directCompositionRoutesTwoSyntheticProvidersByCatalogProviderIdOnceEach() = runBlocking {
        val a = SyntheticProvider("synthetic-a", setOf("user"), supportsStreaming = false, maxInputBytes = 512, maxOutputTokens = 64)
        val b = SyntheticProvider("synthetic-b", setOf("user", "assistant"), supportsStreaming = true, maxInputBytes = 4096, maxOutputTokens = 128)
        val models = catalog()
        val dao = MemoryUsageDao()
        val providers = registry(a, b)

        val replyA = composition(models, providers, dao, "synthetic-a/model-v1", "send-a").send(
            request("synthetic-a/model-v1", "send-a"),
        )
        val replyB = composition(models, providers, dao, "synthetic-b/model-v1", "send-b").send(
            request("synthetic-b/model-v1", "send-b", assistantContext("send-b")),
        )

        assertEquals("reply from synthetic-a", replyA.text)
        assertEquals("reply from synthetic-b", replyB.text)
        assertEquals(1, a.sendCount)
        assertEquals(1, b.sendCount)
        assertEquals(32, a.lastOutputTokenLimit)
        assertEquals(32, b.lastOutputTokenLimit)
        assertEquals(32L, dao.ledger("send-a")?.reservedOutputTokens)
        assertEquals(32L, dao.ledger("send-b")?.reservedOutputTokens)
        assertEquals(1L, dao.reservation("send-a")?.outputTokens)
        assertEquals(1L, dao.reservation("send-b")?.outputTokens)
        assertEquals("synthetic-a/model-v1", dao.ledger("send-a")?.modelId)
        assertEquals("synthetic-a", dao.ledger("send-a")?.providerId)
        assertEquals("synthetic-b/model-v1", dao.ledger("send-b")?.modelId)
        assertEquals("synthetic-b", dao.ledger("send-b")?.providerId)
        assertEquals(UsageLedgerState.SETTLED.name, dao.reservation("send-a")?.state)
        assertEquals(UsageLedgerState.SETTLED.name, dao.reservation("send-b")?.state)
        assertFalse(a.capabilities.supportsStreaming)
        assertTrue(b.capabilities.supportsStreaming)
    }

    @Test fun syntheticOllamaProbeRunsThroughEgressUsageRouterAndMockTransport() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setBody("""{"message":{"content":"synthetic probe reply"},"done":true,"prompt_eval_count":16,"eval_count":4}"""))
            val dao = MemoryUsageDao()
            val port = CloudCandidatePort.create(
                credentials = object : CredentialReader { override fun readForRequest() = "test-key-only" },
                usage = UsageRepository(dao),
                testEndpoint = server.url("/api/chat"),
                testClient = OkHttpClient(),
                catalogClock = { ollamaCatalogNow },
            )

            var preparedSendId: String? = null
            val receipt = port.runFixedPublicContractProbe { preparedSendId = it }
            val sent = server.takeRequest()
            val body = sent.body.readUtf8()

            assertEquals("synthetic probe reply", receipt.response.text)
            assertEquals(receipt.sendId, preparedSendId)
            assertEquals("SETTLED", receipt.usage?.usageStatus)
            assertEquals("Bearer test-key-only", sent.getHeader("Authorization"))
            assertTrue(body.contains("\"model\":\"gemma4\""))
            assertTrue(body.contains("\"num_predict\":1024"))
            assertTrue(body.contains("\"messages\":[{\"role\":\"user\",\"content\":\"${CloudLiveDispatchPolicy.FIXED_PROBE_PROMPT}\"}]"))
            assertFalse(body.contains("test-key-only"))
            assertEquals(1, server.requestCount)
            assertEquals(1, dao.reservationCount)
            assertEquals(receipt.sendId, dao.allLedgerRows().single().requestId)
            assertEquals("gemma4", dao.allLedgerRows().single().modelId)
            assertEquals("ollama", dao.allLedgerRows().single().providerId)
            assertEquals(1_024L, dao.allLedgerRows().single().reservedOutputTokens)
            assertEquals("SETTLED", dao.allLedgerRows().single().usageStatus)
            assertEquals(16L, dao.allLedgerRows().single().providerInputTokens)
            assertEquals(4L, dao.allLedgerRows().single().providerOutputTokens)
        } finally {
            server.shutdown()
        }
    }

    @Test fun fixedProbePurposeCannotAuthorizeChangedPromptBeforeUsageOrCredentialRead() = runBlocking {
        val dao = MemoryUsageDao()
        var credentialReads = 0
        val cloudChat = DirectProviderChatComposition.create(
            credentials = object : CredentialReader {
                override fun readForRequest(): String {
                    credentialReads++
                    throw IllegalStateException("synthetic credential barrier; no real key")
                }
            },
            usage = UsageRepository(dao) { now },
            settings = CloudSettings(enabled = true, modelId = OllamaGemma4CloudCatalog.MODEL_ID),
            catalog = ollamaCatalog(),
            routingPolicy = {
                ModelRoutingPolicy(
                    mode = ModelSelectionMode.MANUAL,
                    manualModelId = OllamaGemma4CloudCatalog.MODEL_ID,
                    maxInputTokens = OllamaCloudRequestLimits.INPUT_TOKENS,
                    requestedOutputTokens = OllamaCloudRequestLimits.OUTPUT_TOKENS,
                    allowedProviderIds = setOf(OllamaGemma4CloudCatalog.PROVIDER_ID),
                )
            },
        )
        val id = java.util.UUID.randomUUID().toString()
        val conversationId = "ollama-contract-probe-$id"
        val sendId = "ollama-contract-probe-send-$id"
        val alteredPrompt = "private conversation text must never reach this fixed probe"
        val alteredContract = contract(OllamaGemma4CloudCatalog.MODEL_ID, sendId).copy(
            conversationId = conversationId,
            currentMessageId = sendId,
            plannedBody = alteredPrompt,
            selectedModelId = null,
            cloudDispatchPurpose = CloudDispatchPurpose.FIXED_SYNTHETIC_PROBE,
        )
        val alteredRequest = ModelChatRequest(
            conversationId = conversationId,
            message = alteredPrompt,
            sendId = sendId,
            classification = DataClassification.PUBLIC,
            egressContract = alteredContract,
            selectedModelId = null,
            bodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )

        val failure = runCatching { cloudChat.send(alteredRequest) }.exceptionOrNull()
        val privateContext = ContextMessage(
            role = MessageRole.USER,
            text = "private history must not be appended to the probe",
            classification = DataClassification.UNKNOWN,
            sourceMessageId = "private-history-row",
            origin = DataOrigin.USER_AUTHORED,
        )
        val contextContract = contract(OllamaGemma4CloudCatalog.MODEL_ID, sendId).copy(
            conversationId = conversationId,
            currentMessageId = sendId,
            plannedBody = CloudLiveDispatchPolicy.FIXED_PROBE_PROMPT,
            context = listOf(privateContext),
            selectedModelId = null,
            cloudDispatchPurpose = CloudDispatchPurpose.FIXED_SYNTHETIC_PROBE,
        )
        val contextRequest = ModelChatRequest(
            conversationId = conversationId,
            message = CloudLiveDispatchPolicy.FIXED_PROBE_PROMPT,
            context = listOf(privateContext),
            sendId = sendId,
            classification = DataClassification.PUBLIC,
            egressContract = contextContract,
            selectedModelId = null,
            bodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )
        val contextFailure = runCatching { cloudChat.send(contextRequest) }.exceptionOrNull()

        assertTrue(failure is ModelChatFailure)
        assertTrue("A fixed-probe purpose must not authorize appended chat history", contextFailure is ModelChatFailure)
        assertEquals(0, dao.reservationAttempts)
        assertEquals(0, credentialReads)
        assertEquals(0, dao.reservationCount)
    }

    @Test fun fixedProbeModelAndPriceFreshnessUseInjectedTimeAndFailAtExpiry() {
        fun millis(value: String) = Instant.parse(value).toEpochMilli()

        val fresh = CloudCandidatePort.catalogStatus(millis("2026-11-28T12:00:00Z"))
        val beforeExpiry = CloudCandidatePort.catalogStatus(millis("2026-12-03T23:59:59Z"))
        val expired = CloudCandidatePort.catalogStatus(millis("2026-12-04T00:00:00Z"))

        assertTrue(fresh.ready)
        assertTrue(beforeExpiry.ready)
        assertFalse(expired.ready)
        assertEquals("2026-12-04T00:00:00Z", expired.priceExpiresAt)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun catalogFreshnessRefreshesWhileSettingsStayOpenAcrossExpiry() = runTest {
        fun millis(value: String) = Instant.parse(value).toEpochMilli()
        var nowMillis = millis("2026-12-03T23:59:59Z")
        val observed = mutableListOf<CloudProbeCatalogStatus>()

        backgroundScope.launch {
            pollCloudProbeCatalogStatus(
                nowMillis = { nowMillis },
                refreshIntervalMillis = 1_000L,
            ) { observed += it }
        }
        runCurrent()
        assertTrue(observed.last().ready)

        nowMillis = millis("2026-12-04T00:00:00Z")
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(observed.last().ready)
    }

    @Test fun usageSnapshotRefreshesAfterProbeSuccessAndFailure() = runTest {
        val dao = MemoryUsageDao()
        val usage = UsageRepository(dao) { now }
        var snapshot: UsageSnapshot? = null
        val updateSnapshot: (UsageSnapshot?) -> Unit = { snapshot = it }

        val success = withUsageSnapshotRefresh(
            snapshotReader = { usage.snapshot() },
            onSnapshot = updateSnapshot,
        ) {
            val reservation = usage.reserve("probe-success", promptChars = 4, maxOutputTokens = 1)
            usage.complete(reservation.requestId, ProviderUsage(1, 1))
            "success"
        }
        assertEquals("success", success)
        assertEquals(1L, snapshot?.dailyRequests)
        assertEquals(1L, snapshot?.monthlyRequests)
        assertEquals(0L, snapshot?.uncertainRequests)

        snapshot = null
        val failure = runCatching {
            withUsageSnapshotRefresh(
                snapshotReader = { usage.snapshot() },
                onSnapshot = updateSnapshot,
            ) {
                val reservation = usage.reserve("probe-failure", promptChars = 4, maxOutputTokens = 1)
                usage.outcomeUnknown(reservation.requestId, "synthetic post-dispatch failure")
                error("synthetic probe failure")
            }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(2L, snapshot?.dailyRequests)
        assertEquals(2L, snapshot?.monthlyRequests)
        assertEquals(1L, snapshot?.uncertainRequests)
    }

    @Test fun fixedExternalProbeStopsAtSyntheticCredentialBarrierWithoutOpeningNetwork() = runBlocking {
        val dao = MemoryUsageDao()
        var credentialReads = 0
        val candidate = CloudCandidatePort.create(
            credentials = object : CredentialReader {
                override fun readForRequest(): String {
                    credentialReads++
                    throw IllegalStateException("synthetic credential barrier; no real key")
                }
            },
            usage = UsageRepository(dao) { now },
            catalogClock = { ollamaCatalogNow },
        )

        val failure = runCatching { candidate.runFixedPublicContractProbe() }.exceptionOrNull()

        assertTrue("The fixed probe must stop at the synthetic credential barrier", failure is ModelChatFailure)
        assertEquals("Only the exact probe may cross the dispatch gate", 1, dao.reservationAttempts)
        assertEquals("The fake credential barrier must be reached", 1, credentialReads)
        assertEquals("A proved pre-dispatch failure must release Usage", 0, dao.reservationCount)
        assertTrue("The fake key failure must happen before any provider request", dao.allLedgerRows().isEmpty())
    }

    @Test fun probeShapedNormalPurposeIsDeniedBeforeUsageCredentialAndDispatch() = runBlocking {
        val dao = MemoryUsageDao()
        var credentialReads = 0
        val cloudChat = DirectProviderChatComposition.create(
            credentials = object : CredentialReader {
                override fun readForRequest(): String {
                    credentialReads++
                    throw IllegalStateException("synthetic credential barrier; no real key")
                }
            },
            usage = UsageRepository(dao) { now },
            settings = CloudSettings(enabled = true, modelId = OllamaGemma4CloudCatalog.MODEL_ID),
            catalog = ollamaCatalog(),
            routingPolicy = {
                ModelRoutingPolicy(
                    mode = ModelSelectionMode.MANUAL,
                    manualModelId = OllamaGemma4CloudCatalog.MODEL_ID,
                    maxInputTokens = OllamaCloudRequestLimits.INPUT_TOKENS,
                    requestedOutputTokens = OllamaCloudRequestLimits.OUTPUT_TOKENS,
                    allowedProviderIds = setOf(OllamaGemma4CloudCatalog.PROVIDER_ID),
                )
            },
        )
        val id = java.util.UUID.randomUUID().toString()
        val conversationId = "ollama-contract-probe-$id"
        val sendId = "ollama-contract-probe-send-$id"
        val probeShapedContract = contract(OllamaGemma4CloudCatalog.MODEL_ID, sendId).copy(
            conversationId = conversationId,
            currentMessageId = sendId,
            plannedBody = CloudLiveDispatchPolicy.FIXED_PROBE_PROMPT,
            selectedModelId = OllamaGemma4CloudCatalog.MODEL_ID,
            cloudDispatchPurpose = CloudDispatchPurpose.NORMAL_CHAT,
        )
        val probeShapedRequest = ModelChatRequest(
            conversationId = conversationId,
            message = CloudLiveDispatchPolicy.FIXED_PROBE_PROMPT,
            sendId = sendId,
            classification = DataClassification.PUBLIC,
            egressContract = probeShapedContract,
            selectedModelId = OllamaGemma4CloudCatalog.MODEL_ID,
            bodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )

        assertFalse(CloudLiveDispatchPolicy.isFixedSyntheticProbeRequest(probeShapedRequest))
        val failure = runCatching { cloudChat.send(probeShapedRequest) }.exceptionOrNull()

        assertTrue("A probe-shaped normal Chat request must be denied", failure is ModelChatFailure)
        assertEquals(0, dao.reservationAttempts)
        assertEquals(0, credentialReads)
        assertEquals(0, dao.reservationCount)
    }

    @Test fun ordinaryExternalCloudChatRemainsDeniedBeforeUsageCredentialAndDispatch() = runBlocking {
        val dao = MemoryUsageDao()
        var credentialReads = 0
        val cloudChat = DirectProviderChatComposition.create(
            credentials = object : CredentialReader {
                override fun readForRequest(): String {
                    credentialReads++
                    throw IllegalStateException("synthetic credential barrier; no real key")
                }
            },
            usage = UsageRepository(dao) { now },
            settings = CloudSettings(enabled = true, modelId = OllamaGemma4CloudCatalog.MODEL_ID),
            catalog = ollamaCatalog(),
            routingPolicy = {
                ModelRoutingPolicy(
                    mode = ModelSelectionMode.MANUAL,
                    manualModelId = OllamaGemma4CloudCatalog.MODEL_ID,
                    maxInputTokens = OllamaCloudRequestLimits.INPUT_TOKENS,
                    requestedOutputTokens = OllamaCloudRequestLimits.OUTPUT_TOKENS,
                    allowedProviderIds = setOf(OllamaGemma4CloudCatalog.PROVIDER_ID),
                )
            },
        )

        val failure = runCatching { cloudChat.send(request(OllamaGemma4CloudCatalog.MODEL_ID, "send-normal-cloud-chat")) }.exceptionOrNull()

        assertTrue("Ordinary external Chat must remain unavailable", failure is ModelChatFailure)
        assertEquals(0, dao.reservationAttempts)
        assertEquals(0, credentialReads)
        assertEquals(0, dao.reservationCount)
    }

    @Test fun ollamaUsageCapsClampHigherSavedSettingsAndLimitInFlightDispatchesToOne() = runBlocking {
        val dao = MemoryUsageDao()
        dao.putSettings(UsageSettingsRow(dailyRequests = 500, dailyTokens = 9_000_000,
            monthlyRequests = 9_000, monthlyTokens = 90_000_000))
        val usage = UsageRepository(dao) { now }

        assertEquals(UsageLimits(20, 102_400, 200, 1_024_000), usage.snapshot().limits)
        usage.reserve("cloud-in-flight-1", 4, 12, maxConcurrentRequests = OllamaCloudRequestLimits.CONCURRENT_REQUESTS)
        val second = runCatching {
            usage.reserve("cloud-in-flight-2", 4, 12, maxConcurrentRequests = OllamaCloudRequestLimits.CONCURRENT_REQUESTS)
        }.exceptionOrNull()
        assertTrue(second is UsageLimitExceededException)
        assertEquals(1, dao.reservationCount)
    }

    @Test fun unknownAndUnapprovedModelsAreRejectedWithoutProviderDispatch() = runBlocking {
        val a = SyntheticProvider("synthetic-a", setOf("user"))
        val b = SyntheticProvider("synthetic-b", setOf("user"))
        val models = catalog()
        val dao = MemoryUsageDao()
        val providers = registry(a, b)

        val unknown = try {
            composition(models, providers, dao, "synthetic-missing/model", "send-unknown")
                .send(request("synthetic-missing/model", "send-unknown"))
            null
        } catch (failure: ModelChatFailure) { failure }
        assertTrue(unknown != null)
        assertEquals(0, a.sendCount + b.sendCount)
        assertEquals(0, dao.reservationCount)

        val unapproved = try {
            composition(models, providers, dao, "synthetic-c/model-v1", "send-unapproved")
                .send(request("synthetic-c/model-v1", "send-unapproved"))
            null
        } catch (failure: ModelChatFailure) { failure }
        assertTrue(unapproved != null)
        assertEquals(0, a.sendCount + b.sendCount)
        assertEquals(0, dao.reservationCount)
    }

    @Test fun providerRoleLimitAndGateDestinationFailBeforeTransport() = runBlocking {
        val a = SyntheticProvider("synthetic-a", setOf("user"))
        val b = SyntheticProvider("synthetic-b", setOf("user", "assistant"))
        val models = catalog()
        val dao = MemoryUsageDao()
        val providers = registry(a, b)

        val unsupportedRole = try {
            composition(models, providers, dao, "synthetic-a/model-v1", "send-role")
                .send(request("synthetic-a/model-v1", "send-role", assistantContext("send-role")))
            null
        } catch (failure: ModelChatFailure) { failure }
        assertTrue(unsupportedRole is PreDispatchModelChatFailure)
        assertEquals(0, a.sendCount + b.sendCount)
        assertEquals(0, dao.reservationCount)

        val wrongEndpointContract = contract("synthetic-b/model-v1", "send-wrong-endpoint", endpoint = "https://attacker.example/api/chat")
        val wrongEndpointRequest = request("synthetic-b/model-v1", "send-wrong-endpoint").copy(egressContract = wrongEndpointContract)
        val wrongEndpoint = try {
            composition(models, providers, dao, "synthetic-b/model-v1", "send-wrong-endpoint").send(wrongEndpointRequest)
            null
        } catch (failure: ModelChatFailure) { failure }
        assertTrue(wrongEndpoint != null)
        assertEquals(0, a.sendCount + b.sendCount)
        assertEquals(0, dao.reservationCount)
    }

    @Test fun registryPinsProviderDestinationAndInvokesTransportAtMostOnce() = runBlocking {
        val provider = SyntheticProvider("synthetic-a", setOf("user"), destination = "https://synthetic-a.example/v1/chat")
        val models = FakeModelCatalog(listOf(descriptor("synthetic-a/model-v1", "synthetic-a")))
        val providers = CloudProviderRegistry(listOf(provider), setOf("synthetic-a"))
        val validContract = contract("synthetic-a/model-v1", "direct-valid", endpoint = provider.destination)
            .copy(selectedModelId = "synthetic-a/model-v1")
        val validPayload = EgressApprovedPayload.fromApprovedContract(validContract, listOf("user" to "synthetic prompt"))
        assertEquals("reply from synthetic-a", providers.sendOnce(validPayload, "synthetic-a/model-v1", models).text)
        assertEquals(1, provider.sendCount)

        val wrongContract = contract("synthetic-a/model-v1", "direct-wrong", endpoint = "https://synthetic-b.example/v1/chat")
            .copy(selectedModelId = "synthetic-a/model-v1")
        val wrongPayload = EgressApprovedPayload.fromApprovedContract(wrongContract, listOf("user" to "synthetic prompt"))
        val failure = try {
            providers.sendOnce(wrongPayload, "synthetic-a/model-v1", models)
            null
        } catch (caught: ProviderFailure) { caught }
        assertTrue(failure is ProviderPreDispatchFailure)
        assertEquals(1, provider.sendCount)

        provider.failAfterDispatch = true
        try {
            providers.sendOnce(validPayload, "synthetic-a/model-v1", models)
            throw AssertionError("synthetic provider failure expected")
        } catch (_: ProviderFailure) { }
        assertEquals(2, provider.sendCount)
    }

    @Test fun cloudStreamingDeltasSurviveRoutingEgressUsageAndProviderBoundaries() = runBlocking {
        val provider = SyntheticProvider("synthetic-a", setOf("user"), supportsStreaming = true)
            .apply { deltas = listOf("first ", "second") }
        val dao = MemoryUsageDao()
        val port = composition(catalog(), registry(provider, SyntheticProvider("synthetic-b", setOf("user"))),
            dao, "synthetic-a/model-v1", "streamed-send")
        val received = mutableListOf<String>()

        val response = port.send(request("synthetic-a/model-v1", "streamed-send"), received::add)

        assertEquals(listOf("first ", "second"), received)
        assertEquals("reply from synthetic-a", response.text)
        assertEquals(UsageLedgerState.COMPLETED.name, dao.reservation("streamed-send")?.state)
    }

    @Test fun partialStreamFailureStillPreservesUncertainProviderOutcome() = runBlocking {
        val provider = SyntheticProvider("synthetic-a", setOf("user"), supportsStreaming = true)
            .apply { deltas = listOf("partial"); failAfterDispatch = true }
        val modelId = "synthetic-a/model-v1"
        val sendId = "partial-stream-failure"
        val dao = MemoryUsageDao()
        val port = composition(catalog(), registry(provider, SyntheticProvider("synthetic-b", setOf("user"))), dao, modelId, sendId)
        val received = mutableListOf<String>()

        val failure = try {
            port.send(request(modelId, sendId), received::add)
            null
        } catch (caught: ProviderModelChatFailure) { caught }

        assertEquals(listOf("partial"), received)
        assertTrue(failure?.mayHaveDispatched == true)
        assertEquals(UsageLedgerState.OUTCOME_UNKNOWN.name, dao.reservation(sendId)?.state)
    }

    @Test fun cloudChatAdapterPreservesPossibleProviderDispatchForRetrySafety() = runBlocking {
        val provider = SyntheticProvider("synthetic-a", setOf("user"), destination = ollamaDestination)
            .apply { failAfterDispatch = true }
        val modelId = "synthetic-a/model-v1"
        val base = request(modelId, "dispatch-uncertain")
        val approvedContract = requireNotNull(base.egressContract).copy(
            destination = provider.destination,
            selectedModelId = modelId,
            plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )
        val routed = base.copy(selectedModelId = modelId, egressContract = approvedContract)
        val port = CloudProviderModelChatPort(
            catalog(), CloudProviderRegistry(listOf(provider), setOf("synthetic-a")),
            clock = { now }, enabled = true,
        )

        val failure = try {
            port.send(routed)
            null
        } catch (caught: ProviderModelChatFailure) { caught }

        assertTrue("A dispatched provider failure must retain its uncertain outcome.", failure?.mayHaveDispatched == true)
        assertEquals(1, provider.sendCount)
    }

    @Test fun modelAndProviderOutputLimitsRejectBeforeReservationOrDispatch() = runBlocking {
        val a = SyntheticProvider("synthetic-a", setOf("user"), maxOutputTokens = 16)
        val b = SyntheticProvider("synthetic-b", setOf("user"), maxOutputTokens = 128)
        val models = catalog()
        val dao = MemoryUsageDao()
        val providers = registry(a, b)

        val modelLimit = try {
            composition(models, providers, dao, "synthetic-b/model-v1", "send-model-limit", outputTokens = 65)
                .send(request("synthetic-b/model-v1", "send-model-limit"))
            null
        } catch (failure: ModelChatFailure) { failure }
        assertTrue(modelLimit != null)
        assertEquals(0, dao.reservationCount)

        val providerLimit = try {
            composition(models, providers, dao, "synthetic-a/model-v1", "send-provider-limit", outputTokens = 32)
                .send(request("synthetic-a/model-v1", "send-provider-limit"))
            null
        } catch (failure: ModelChatFailure) { failure }
        assertTrue(providerLimit != null)
        assertEquals(0, a.sendCount + b.sendCount)
        assertEquals(0, dao.reservationCount)
    }

    @Test fun missingInvalidAndOutputOverLimitUsageStaysUnknownButInputMayExceedEstimate() = runBlocking {
        val provider = SyntheticProvider("synthetic-a", setOf("user"))
        val models = catalog()
        val dao = MemoryUsageDao()
        val port = { sendId: String -> composition(models, registry(provider, SyntheticProvider("synthetic-b", setOf("user"))), dao,
            "synthetic-a/model-v1", sendId) }

        listOf(null, ProviderUsage(-1, 1), ProviderUsage(1, 33)).forEachIndexed { index, usage ->
            provider.replyUsage = usage
            val sendId = "send-usage-$index"
            assertEquals("reply from synthetic-a", port(sendId).send(request("synthetic-a/model-v1", sendId)).text)
            val reservation = dao.reservation(sendId)
            val ledger = dao.ledger(sendId)
            assertEquals(UsageLedgerState.USAGE_UNKNOWN.name, reservation?.state)
            assertEquals(32L, reservation?.outputTokens)
            assertEquals(UsageLedgerState.USAGE_UNKNOWN.name, ledger?.usageStatus)
            assertEquals(null, ledger?.providerInputTokens)
            assertEquals(null, ledger?.providerOutputTokens)
            assertEquals(null, ledger?.estimatedCost)
        }
        val actualInputSend = "send-input-above-estimate"
        provider.replyUsage = ProviderUsage(100, 1)
        assertEquals("reply from synthetic-a", port(actualInputSend).send(request("synthetic-a/model-v1", actualInputSend)).text)
        assertEquals(UsageLedgerState.SETTLED.name, dao.reservation(actualInputSend)?.state)
        assertEquals(100L, dao.ledger(actualInputSend)?.providerInputTokens)
        assertEquals(1L, dao.ledger(actualInputSend)?.providerOutputTokens)
        assertEquals(4, provider.sendCount)
    }

    @Test fun repeatedSendIdCannotDispatchAgainAfterSettlement() = runBlocking {
        val a = SyntheticProvider("synthetic-a", setOf("user"))
        val b = SyntheticProvider("synthetic-b", setOf("user"))
        val models = catalog()
        val dao = MemoryUsageDao()
        val first = request("synthetic-a/model-v1", "send-duplicate")
        assertEquals("reply from synthetic-a", composition(models, registry(a, b), dao, "synthetic-a/model-v1", "send-duplicate").send(first).text)
        try {
            composition(models, registry(a, b), dao, "synthetic-a/model-v1", "send-duplicate").send(first)
            throw AssertionError("duplicate sendId must be refused")
        } catch (_: DuplicateUsageRequestException) { }
        assertEquals(1, a.sendCount)
        assertEquals(0, b.sendCount)
        assertEquals(UsageLedgerState.SETTLED.name, dao.reservation("send-duplicate")?.state)
    }

    @Test fun providerFailureAfterDispatchKeepsUsageOutcomeUnknownWithoutRetry() = runBlocking {
        val a = SyntheticProvider("synthetic-a", setOf("user")).apply { failAfterDispatch = true }
        val b = SyntheticProvider("synthetic-b", setOf("user"))
        val models = catalog()
        val dao = MemoryUsageDao()
        val sendId = "send-network-failure"
        try {
            composition(models, registry(a, b), dao, "synthetic-a/model-v1", sendId)
                .send(request("synthetic-a/model-v1", sendId))
            throw AssertionError("dispatched provider failure expected")
        } catch (_: ModelChatFailure) { }
        assertEquals(1, a.sendCount)
        assertEquals(UsageLedgerState.OUTCOME_UNKNOWN.name, dao.reservation(sendId)?.state)
        assertEquals(UsageLedgerState.OUTCOME_UNKNOWN.name, dao.ledger(sendId)?.usageStatus)
        try {
            composition(models, registry(a, b), dao, "synthetic-a/model-v1", sendId)
                .send(request("synthetic-a/model-v1", sendId))
            throw AssertionError("same sendId retry must be refused")
        } catch (_: DuplicateUsageRequestException) { }
        assertEquals(1, a.sendCount)
        assertEquals(0, b.sendCount)
    }

    @Test fun cancellationBeforeDispatchReleasesButAfterDispatchKeepsOutcomeUnknown() = runBlocking {
        val a = SyntheticProvider("synthetic-a", setOf("user"))
        val b = SyntheticProvider("synthetic-b", setOf("user"))
        val models = catalog()
        val dao = MemoryUsageDao()

        val preDispatchEntered = CompletableDeferred<Unit>()
        a.pause = CompletableDeferred()
        a.pauseEntered = preDispatchEntered
        a.markDispatchBeforePause = false
        val before = launch { composition(models, registry(a, b), dao, "synthetic-a/model-v1", "send-cancel-before")
            .send(request("synthetic-a/model-v1", "send-cancel-before")) }
        preDispatchEntered.await()
        before.cancel()
        before.join()
        assertEquals(null, dao.reservation("send-cancel-before"))
        assertEquals(null, dao.ledger("send-cancel-before"))

        val postDispatchEntered = CompletableDeferred<Unit>()
        a.pause = CompletableDeferred()
        a.pauseEntered = postDispatchEntered
        a.markDispatchBeforePause = true
        val after = launch { composition(models, registry(a, b), dao, "synthetic-a/model-v1", "send-cancel-after")
            .send(request("synthetic-a/model-v1", "send-cancel-after")) }
        postDispatchEntered.await()
        after.cancel()
        after.join()
        assertEquals(UsageLedgerState.OUTCOME_UNKNOWN.name, dao.reservation("send-cancel-after")?.state)
        assertEquals(UsageLedgerState.OUTCOME_UNKNOWN.name, dao.ledger("send-cancel-after")?.usageStatus)
        assertEquals(1L, dao.unresolvedCount())

        // No transport dispatch observation is not proof that no request was sent.
        val unobservedEntered = CompletableDeferred<Unit>()
        a.pause = CompletableDeferred()
        a.pauseEntered = unobservedEntered
        a.confirmNoDispatchBeforePause = false
        a.replyUsage = null
        a.failAfterDispatch = false
        val unobserved = launch { composition(models, registry(a, b), dao, "synthetic-a/model-v1", "send-cancel-unobserved")
            .send(request("synthetic-a/model-v1", "send-cancel-unobserved")) }
        unobservedEntered.await()
        unobserved.cancel()
        unobserved.join()
        assertEquals(UsageLedgerState.OUTCOME_UNKNOWN.name, dao.reservation("send-cancel-unobserved")?.state)
        assertEquals(UsageLedgerState.OUTCOME_UNKNOWN.name, dao.ledger("send-cancel-unobserved")?.usageStatus)
    }

    private class SyntheticProvider(
        override val providerId: String,
        roles: Set<String>,
        override val destination: String = SYNTHETIC_DEFAULT_DESTINATION,
        supportsStreaming: Boolean = false,
        maxInputBytes: Int = 1024,
        maxOutputTokens: Int = 64,
    ) : CloudChatProvider {
        override val networkScope = CloudProviderNetworkScope.SYNTHETIC
        override val capabilities = CloudProviderCapabilities(supportsStreaming, roles, maxInputBytes, maxOutputTokens)
        override val allowsTestFixtureModels = true
        var sendCount = 0
        var failAfterDispatch = false
        var lastOutputTokenLimit: Int? = null
        var replyUsage: ProviderUsage? = ProviderUsage(1, 1)
        var deltas: List<String> = emptyList()
        var pause: CompletableDeferred<Unit>? = null
        var pauseEntered: CompletableDeferred<Unit>? = null
        var markDispatchBeforePause = false
        var confirmNoDispatchBeforePause = true

        override suspend fun send(payload: EgressApprovedPayload, onDelta: (String) -> Unit, selectedModelId: String?, outputTokenLimit: Int): CloudReply {
            sendCount++
            lastOutputTokenLimit = outputTokenLimit
            check(selectedModelId == payload.selectedModelId)
            val pauseGate = pause
            if (pauseGate != null) {
                if (markDispatchBeforePause) currentCoroutineContext()[CloudProviderRequestContext]?.markDispatchPossible()
                else if (confirmNoDispatchBeforePause) currentCoroutineContext()[CloudProviderRequestContext]?.markDefinitelyUndispatched()
                pauseEntered?.complete(Unit)
                pauseGate.await()
            }
            deltas.forEach(onDelta)
            if (failAfterDispatch) throw ProviderFailure(ProviderFailureKind.NETWORK)
            return CloudReply("reply from $providerId", replyUsage)
        }
    }

    private class MemoryUsageDao : UsageDao {
        private val windows = mutableMapOf<String, UsageWindowRow>()
        private val reservations = mutableMapOf<String, UsageReservationRow>()
        private val ledgers = mutableMapOf<String, ModelUsageLedgerRow>()
        private var savedSettings: UsageSettingsRow? = null
        var reservationAttempts = 0
            private set
        val reservationCount: Int get() = reservations.size

        override suspend fun window(key: String) = windows[key]
        override suspend fun putWindow(row: UsageWindowRow) { windows[row.windowKey] = row }
        override suspend fun reservation(id: String) = reservations[id]
        override suspend fun insertReservation(row: UsageReservationRow) {
            reservationAttempts++
            reservations[row.requestId] = row
        }
        override suspend fun putReservation(row: UsageReservationRow) { reservations[row.requestId] = row }
        override suspend fun deleteInFlightReservation(id: String): Int {
            if (reservations[id]?.state != UsageLedgerState.IN_FLIGHT.name) return 0
            reservations.remove(id)
            ledgers.remove(id)
            return 1
        }
        override suspend fun inFlight() = reservations.values.filter { it.state == UsageLedgerState.IN_FLIGHT.name }
        override suspend fun markUnknown(id: String): Int {
            val old = reservations[id] ?: return 0
            if (old.state != UsageLedgerState.IN_FLIGHT.name) return 0
            reservations[id] = old.copy(state = UsageLedgerState.OUTCOME_UNKNOWN.name)
            ledgers[id]?.let { row -> ledgers[id] = row.copy(usageStatus = UsageLedgerState.OUTCOME_UNKNOWN.name,
                reservationState = UsageLedgerState.OUTCOME_UNKNOWN.name, costStatus = CostEstimationStatus.UNKNOWN.name,
                estimatedCost = null, uncertainOutcomeReason = "Synthetic dispatched result is unknown.") }
            return 1
        }
        override suspend fun settings() = savedSettings
        override suspend fun putSettings(row: UsageSettingsRow) { savedSettings = row }
        override suspend fun ledger(id: String) = ledgers[id]
        override suspend fun insertLedger(row: ModelUsageLedgerRow) { ledgers[row.requestId] = row }
        override suspend fun putLedger(row: ModelUsageLedgerRow) { ledgers[row.requestId] = row }
        override suspend fun allLedgerRows() = ledgers.values.toList()
        override suspend fun markRequestUnknown(id: String) = markUnknown(id)
        override suspend fun totals(key: String) = UsageWindowTotals(0, 0, 0, 0)
        override suspend fun unresolvedCount() = reservations.values.count {
            it.state in setOf(UsageLedgerState.IN_FLIGHT.name, UsageLedgerState.OUTCOME_UNKNOWN.name, UsageLedgerState.USAGE_UNKNOWN.name)
        }.toLong()
    }
}

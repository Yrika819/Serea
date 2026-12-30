package app.serea.android

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlinx.coroutines.runBlocking

class SecurityPortsTest {
    private fun verifiedMemoryContext(
        targetConversation: String,
        family: MemoryContextContractFamily = MemoryContextContractFamily.P7_DEVELOPMENT_FIXTURE,
    ): ContextMessage {
        val text = "Saved synthetic preference"
        val sourceMessageId = "memory-source-message"
        val provenance = MemoryContextProvenance(
            ownerId = "own_${"0".repeat(31)}1",
            operationId = if (family == MemoryContextContractFamily.P7_DEVELOPMENT_FIXTURE) {
                "core-p7-dev-${"a".repeat(64)}"
            } else "memory-op-${"a".repeat(32)}",
            identityDigest = "b".repeat(64),
            lineageDigest = "c".repeat(64),
            sourceConversationId = "source-conversation",
            targetConversationId = targetConversation,
            sourceMessageIds = listOf(sourceMessageId),
            sourceGeneration = 2L,
            contractVersion = 1,
            sourceClassification = DataClassification.PUBLIC,
            sourceOrigin = DataOrigin.USER_AUTHORED,
            expiresAtMillis = Long.MAX_VALUE,
            contentSha256 = sha256Utf8(text),
            contractFamily = family,
        )
        return ContextMessage(
            role = MessageRole.SYSTEM,
            text = text,
            classification = DataClassification.PUBLIC,
            sourceMessageId = sourceMessageId,
            origin = DataOrigin.MEMORY,
            conversationId = "source-conversation",
            sourceLineage = setOf(DataOrigin.MEMORY, DataOrigin.USER_AUTHORED),
            memoryId = if (family == MemoryContextContractFamily.P7_DEVELOPMENT_FIXTURE) {
                "mem-${"d".repeat(64)}"
            } else "memory-${"d".repeat(64)}-0",
            sourceConversationId = "source-conversation",
            memoryProvenance = provenance,
        )
    }

    @Test fun modelRoutingCannotChangeClassificationOrBypassEgressGate() = runBlocking {
        var providerCalls = 0
        val descriptor = ModelDescriptor("fixture/public-only", "fixture", "Fixture",
            Knowledge.Known(4096), Knowledge.Known(512), ModelCapabilities(setOf("text/plain")),
            ModelPricing(Knowledge.UNKNOWN, Knowledge.UNKNOWN), ModelAvailability.AVAILABLE, authorized = true, lastVerifiedAt = "2026-10-19T00:00:00Z", source = "unit-test fixture (fictional)", verificationStatus = ModelVerificationStatus.TEST_FIXTURE)
        val now = 50_000L
        val provider = EgressCheckedModelChatPort(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                providerCalls += 1
                return ModelChatResponse("unexpected")
            }
        }, { now })
        val routed = RoutedModelChatPort(provider, AdaptiveModelRouter(FakeModelCatalog(listOf(descriptor)))) {
            ModelRoutingPolicy(ModelSelectionMode.MANUAL, manualModelId = descriptor.id, allowedProviderIds = setOf("fixture"))
        }
        try {
            val context = emptyList<ContextMessage>()
            val sendId = "route-test"
            routed.send(ModelChatRequest("conversation", "classified sensitive", sendId = sendId,
                classification = DataClassification.SECRET, egressContract = EgressContract("conversation", sendId,
                    DataOrigin.USER_AUTHORED, DataClassification.SECRET, "https://ollama.com/api/chat",
                    "classified sensitive", context, PayloadPreparation.RAW, now, now + 30_000)))
            throw AssertionError("routing cannot authorize SECRET data")
        } catch (_: ModelChatFailure) { }
        assertEquals(0, providerCalls)
    }

    @Test fun verifiedMemoryRequiresOneUseAuthorizationAtLocalDemoBoundary() = runBlocking {
        val context = verifiedMemoryContext("memory-follow-up")
        val sendId = "memory-send"
        val body = "What did I save?"
        val contract = EgressContract(
            conversationId = "memory-follow-up",
            currentMessageId = sendId,
            origin = DataOrigin.USER_AUTHORED,
            classification = DataClassification.PUBLIC,
            destination = ChatEgressGate.LOCAL_DEMO_DESTINATION,
            plannedBody = body,
            context = listOf(context),
            preparation = PayloadPreparation.RAW,
            explicitSendIntentAtMillis = null,
            expiresAtMillis = null,
            selectedModelId = ChatEgressGate.LOCAL_DEMO_MODEL_ID,
            target = EgressTarget.LOCAL_DEMO,
            plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )
        var providerCalls = 0
        val checked = EgressCheckedModelChatPort(
            object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                    if (request.context.any { it.carriesMemoryMetadata() } &&
                        request.memoryDispatchAuthorization?.consume(request) != true) {
                        throw PreDispatchModelChatFailure("Synthetic local boundary rejected Memory.")
                    }
                    providerCalls++
                    return ModelChatResponse("local synthetic reply")
                }
            },
            clock = { 1L },
            expectedTarget = EgressTarget.LOCAL_DEMO,
        )
        val request = ModelChatRequest(
            conversationId = "memory-follow-up", message = body, sendId = sendId,
            classification = DataClassification.PUBLIC,
            context = listOf(context), egressContract = contract,
            selectedModelId = ChatEgressGate.LOCAL_DEMO_MODEL_ID,
            bodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )
        try {
            checked.send(request)
            throw AssertionError("Memory context without its durable authorization must fail closed")
        } catch (_: PreDispatchModelChatFailure) { }
        assertEquals(0, providerCalls)

        val authorization = object : MemoryContextDispatchAuthorization {
            private var crossed = false
            override suspend fun consume(request: ModelChatRequest): Boolean {
                crossed = request.memoryDispatchAuthorization === this &&
                    request.egressContract?.target == EgressTarget.LOCAL_DEMO
                return crossed
            }
            override suspend fun cancel() = Unit
            override fun crossedBoundary(): Boolean = crossed
        }
        checked.send(request.copy(memoryDispatchAuthorization = authorization))
        assertEquals(1, providerCalls)
        assertEquals(true, authorization.crossedBoundary())
    }

    @Test fun publicMayPassAndUnpreparedPersonalFailsClosed() {
        assertEquals(EgressDecision.ALLOW, ChatEgressGate.decide(DataClassification.PUBLIC))
        assertEquals(EgressDecision.DENY_UNPREPARED, ChatEgressGate.decide(DataClassification.PERSONAL))
    }

    @Test fun preparationMarkerCannotAuthorizePersonalData() {
        assertEquals(EgressDecision.DENY_UNPREPARED, ChatEgressGate.decide(DataClassification.PERSONAL, PreparedPersonalData("redacted")))
    }

    @Test fun privateSecretCredentialAndUnknownNeverPass() {
        listOf(DataClassification.PRIVATE, DataClassification.SECRET, DataClassification.CREDENTIAL).forEach {
            assertEquals(EgressDecision.DENY_SENSITIVE, ChatEgressGate.decide(it, PreparedPersonalData("cannot lower class")))
        }
        assertEquals(EgressDecision.DENY_UNCLASSIFIED, ChatEgressGate.decide(DataClassification.UNKNOWN))
    }

    @Test fun rejectedCloudRequestNeverReachesProvider() = runBlocking {
        var calls = 0
        val gated = EgressCheckedModelChatPort(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                calls += 1
                return ModelChatResponse("provider response")
            }
        })
        listOf(DataClassification.UNKNOWN, DataClassification.PRIVATE, DataClassification.SECRET,
            DataClassification.CREDENTIAL, DataClassification.PERSONAL).forEach { classification ->
            try {
                gated.send(ModelChatRequest("conversation", "sensitive", classification = classification))
                throw AssertionError("request should have been rejected")
            } catch (_: ModelChatFailure) { }
        }
        assertEquals(0, calls)
    }

    @Test fun preparationMarkerNeverReachesProvider() = runBlocking {
        var calls = 0
        val gated = EgressCheckedModelChatPort(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                calls += 1
                return ModelChatResponse("ok")
            }
        })
        try {
            gated.send(ModelChatRequest("conversation", "raw private text", classification = DataClassification.PERSONAL,
                preparedPersonal = PreparedPersonalData("minimized and redacted")))
            throw AssertionError("Personal data must be denied until a trusted preparation policy exists")
        } catch (_: ModelChatFailure) { }
        assertEquals(0, calls)
    }

    @Test fun sensitiveClassificationInPriorHistoryBlocksWholeRequest() = runBlocking {
        var calls = 0
        val gated = EgressCheckedModelChatPort(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                calls += 1
                return ModelChatResponse("unexpected")
            }
        })
        val prior = ContextMessage(MessageRole.USER, "private historical content", DataClassification.PRIVATE, "message-1")
        try {
            gated.send(ModelChatRequest("conversation", "a public probe", classification = DataClassification.PUBLIC,
                context = listOf(prior)))
            throw AssertionError("private history must not reach the provider")
        } catch (_: ModelChatFailure) { }
        assertEquals(0, calls)
    }

    @Test fun overLimitContextIsRejectedBeforeDelegate() = runBlocking {
        var calls = 0
        val gated = EgressCheckedModelChatPort(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                calls += 1
                return ModelChatResponse("unexpected")
            }
        })
        try {
            gated.send(ModelChatRequest("conversation", "prompt", classification = DataClassification.PUBLIC,
                context = listOf(ContextMessage(MessageRole.USER, "x".repeat(ChatContextBuilder.MAX_CONTEXT_CHARS + 1), DataClassification.PUBLIC, "large"))))
            throw AssertionError("oversized context must not reach the provider")
        } catch (_: ModelChatFailure) { }
        assertEquals(0, calls)
    }

    @Test fun typedEgressContractRequiresPublicClassificationOriginIntentAndFreshness() {
        val now = 50_000L
        fun contract(
            origin: DataOrigin = DataOrigin.USER_AUTHORED,
            classification: DataClassification = DataClassification.PUBLIC,
            intent: Long? = now,
            expiry: Long? = now + 30_000,
            context: List<ContextMessage> = emptyList(),
        ) = EgressContract("c", "m", origin, classification, "https://ollama.com/api/chat", "planned text",
            context, PayloadPreparation.RAW, intent, expiry,
            plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED))

        assertEquals(EgressContractDecision.APPROVED, ChatEgressGate.evaluate(contract(), now).decision)
        assertEquals(EgressContractDecision.CLASSIFICATION_DENIED,
            ChatEgressGate.evaluate(contract(classification = DataClassification.UNKNOWN), now).decision)
        assertEquals(EgressContractDecision.ORIGIN_DENIED,
            ChatEgressGate.evaluate(contract(origin = DataOrigin.CALENDAR), now).decision)
        assertEquals(EgressContractDecision.MISSING_INTENT,
            ChatEgressGate.evaluate(contract(intent = null), now).decision)
        assertEquals(EgressContractDecision.EXPIRED_INTENT,
            ChatEgressGate.evaluate(contract(intent = now - 60_001, expiry = now - 1), now).decision)
        assertEquals(EgressContractDecision.CLASSIFICATION_DENIED, ChatEgressGate.evaluate(contract(context = listOf(
            ContextMessage(MessageRole.USER, "private", DataClassification.PRIVATE, "source", DataOrigin.USER_AUTHORED),
        )), now).decision)
        assertEquals(EgressContractDecision.CLASSIFICATION_DENIED, ChatEgressGate.evaluate(contract(context = listOf(
            ContextMessage(
                MessageRole.USER, "personal memory", DataClassification.PERSONAL, "memory-source",
                DataOrigin.USER_AUTHORED, sourceLineage = setOf(DataOrigin.USER_AUTHORED),
            ),
        )), now).decision)
        assertEquals(EgressContractDecision.CONTENT_MISMATCH, ChatEgressGate.evaluate(contract(context = listOf(
            ContextMessage(MessageRole.USER, "partial", DataClassification.PUBLIC, "source", DataOrigin.USER_AUTHORED, "PENDING"),
        )), now).decision)
        listOf(
            emptySet(),
            setOf(DataOrigin.UNKNOWN),
            setOf(DataOrigin.USER_AUTHORED, DataOrigin.UNKNOWN),
            setOf(DataOrigin.USER_AUTHORED, DataOrigin.GMAIL),
            setOf(DataOrigin.USER_AUTHORED, DataOrigin.CALENDAR),
        ).forEach { lineage ->
            assertEquals(EgressContractDecision.SOURCE_LINEAGE_DENIED,
                ChatEgressGate.evaluate(contract().copy(plannedBodySourceLineage = lineage), now).decision)
        }
    }

    @Test fun localDemoAcceptsOnlyVerifiedCrossConversationMemoryAndCloudAlwaysRejectsIt() {
        val now = 50_000L
        val memory = verifiedMemoryContext("local-conversation")
        val localContract = EgressContract(
            conversationId = "local-conversation", currentMessageId = "local-send",
            origin = DataOrigin.USER_AUTHORED, classification = DataClassification.PUBLIC,
            destination = ChatEgressGate.LOCAL_DEMO_DESTINATION,
            plannedBody = "synthetic local fixture", context = listOf(memory),
            preparation = PayloadPreparation.RAW, explicitSendIntentAtMillis = null, expiresAtMillis = null,
            selectedModelId = ChatEgressGate.LOCAL_DEMO_MODEL_ID, target = EgressTarget.LOCAL_DEMO,
            plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )

        val approved = ChatEgressGate.evaluate(localContract, now)
        assertEquals(EgressContractDecision.APPROVED, approved.decision)
        assertEquals("source-conversation", memory.memoryProvenance?.sourceConversationId)
        assertEquals("local-conversation", memory.memoryProvenance?.targetConversationId)
        assertEquals("system" to memory.text, approved.payload?.messages?.first())
        assertEquals(EgressContractDecision.ORIGIN_DENIED,
            ChatEgressGate.evaluate(localContract.copy(context = listOf(memory.copy(text = "tampered"))), now).decision)
        assertEquals(EgressContractDecision.ORIGIN_DENIED,
            ChatEgressGate.evaluate(localContract.copy(context = listOf(memory.copy(memoryProvenance = null))), now).decision)

        val formalMemory = verifiedMemoryContext(
            "local-conversation", MemoryContextContractFamily.MEMORY_RUNTIME_V1,
        )
        val formalApproved = ChatEgressGate.evaluate(localContract.copy(context = listOf(formalMemory)), now)
        assertEquals(EgressContractDecision.APPROVED, formalApproved.decision)
        assertEquals("system" to formalMemory.text, formalApproved.payload?.messages?.first())
        val cloudContract = EgressContract(
            conversationId = "local-conversation", currentMessageId = "local-send",
            origin = DataOrigin.USER_AUTHORED, classification = DataClassification.PUBLIC,
            destination = "https://ollama.com/api/chat", plannedBody = "synthetic fixture",
            context = listOf(memory), preparation = PayloadPreparation.RAW,
            explicitSendIntentAtMillis = now, expiresAtMillis = now + 30_000,
            target = EgressTarget.CLOUD, plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )
        assertEquals(EgressContractDecision.SOURCE_LINEAGE_DENIED,
            ChatEgressGate.evaluate(cloudContract, now).decision)
        assertEquals(EgressContractDecision.SOURCE_LINEAGE_DENIED,
            ChatEgressGate.evaluate(cloudContract.copy(context = listOf(formalMemory)), now).decision)
    }

    @Test fun localDemoContractIsExplicitLocalOnlyAndNeedsNoCloudIntent() {
        val contract = EgressContract(
            conversationId = "local-conversation",
            currentMessageId = "local-send",
            origin = DataOrigin.USER_AUTHORED,
            classification = DataClassification.UNKNOWN,
            destination = ChatEgressGate.LOCAL_DEMO_DESTINATION,
            plannedBody = "synthetic local fixture",
            context = emptyList(),
            preparation = PayloadPreparation.RAW,
            explicitSendIntentAtMillis = null,
            expiresAtMillis = null,
            selectedModelId = ChatEgressGate.LOCAL_DEMO_MODEL_ID,
            target = EgressTarget.LOCAL_DEMO,
        )

        val approved = ChatEgressGate.evaluate(contract, nowMillis = 0)
        assertEquals(EgressContractDecision.APPROVED, approved.decision)
        assertEquals(EgressTarget.LOCAL_DEMO, approved.payload?.target)
        assertEquals(EgressContractDecision.CLASSIFICATION_DENIED,
            ChatEgressGate.evaluate(contract.copy(classification = DataClassification.SECRET), 0).decision)
        assertEquals(EgressContractDecision.ORIGIN_DENIED,
            ChatEgressGate.evaluate(contract.copy(context = listOf(ContextMessage(
                MessageRole.USER, "synthetic provider fixture", DataClassification.PUBLIC, "mail-item",
                DataOrigin.GMAIL, conversationId = "local-conversation",
            ))), 0).decision)
        assertEquals(EgressContractDecision.MISSING_INTENT,
            ChatEgressGate.evaluate(contract.copy(target = EgressTarget.CLOUD, destination = "https://ollama.com/api/chat"), 0).decision)
    }
}

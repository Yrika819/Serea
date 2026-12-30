package app.serea.android

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatContextBuilderTest {
    private val now = Instant.parse("2026-11-01T00:00:00Z")

    private fun message(
        id: String,
        text: String,
        conversation: String? = "conversation-a",
        role: MessageRole = MessageRole.USER,
        status: String = "COMPLETED",
        classification: DataClassification = DataClassification.PUBLIC,
        origin: DataOrigin = DataOrigin.USER_AUTHORED,
        lineage: Set<DataOrigin> = setOf(origin),
    ) = ChatMessage(id, role, text, now, classification, status, origin, conversation, lineage)

    private fun verifiedMemoryContext(
        targetConversation: String,
        sourceConversation: String = "source-conversation-a",
        text: String = "Saved synthetic preference",
    ): ContextMessage {
        val sourceMessageId = "memory-source-message"
        val proof = MemoryContextProvenance(
            ownerId = "own_${"0".repeat(31)}1",
            operationId = "core-p7-dev-${"a".repeat(64)}",
            identityDigest = "b".repeat(64),
            lineageDigest = "c".repeat(64),
            sourceConversationId = sourceConversation,
            targetConversationId = targetConversation,
            sourceMessageIds = listOf(sourceMessageId),
            sourceGeneration = 1L,
            contractVersion = 1,
            sourceClassification = DataClassification.PUBLIC,
            sourceOrigin = DataOrigin.USER_AUTHORED,
            expiresAtMillis = Long.MAX_VALUE,
            contentSha256 = sha256Utf8(text),
        )
        return ContextMessage(
            role = MessageRole.SYSTEM,
            text = text,
            classification = DataClassification.PUBLIC,
            sourceMessageId = sourceMessageId,
            origin = DataOrigin.MEMORY,
            conversationId = sourceConversation,
            sourceLineage = setOf(DataOrigin.MEMORY, DataOrigin.USER_AUTHORED),
            memoryId = "mem-${"d".repeat(64)}",
            sourceConversationId = sourceConversation,
            memoryProvenance = proof,
        )
    }

    private fun model(context: Knowledge<Int>) = ModelDescriptor(
        id = "synthetic/model-v1",
        providerId = "synthetic",
        displayName = "Synthetic fixture",
        contextWindow = context,
        maxOutput = Knowledge.Known(1_000),
        capabilities = ModelCapabilities(input = setOf("text/plain")),
        availability = ModelAvailability.AVAILABLE,
        authorized = true,
        lastVerifiedAt = now.toString(),
        source = "synthetic C-04 test fixture",
        verificationStatus = ModelVerificationStatus.TEST_FIXTURE,
    )

    @Test fun formalMemoryReceiptIdsAreAcceptedWithoutPromotingDevelopmentFixtureIds() {
        val text = "Synthetic formal Memory API result"
        val sourceMessageId = "source-message-1"
        val target = "conversation-target"
        val source = "conversation-source"
        val context = ContextMessage(
            role = MessageRole.SYSTEM,
            text = text,
            classification = DataClassification.PERSONAL,
            sourceMessageId = sourceMessageId,
            origin = DataOrigin.MEMORY,
            conversationId = source,
            sourceLineage = setOf(DataOrigin.MEMORY, DataOrigin.USER_AUTHORED),
            memoryId = "memory-${"d".repeat(64)}-0",
            sourceConversationId = source,
            memoryProvenance = MemoryContextProvenance(
                ownerId = "own_${"0".repeat(31)}1",
                operationId = "memory-op-${"a".repeat(32)}",
                identityDigest = "b".repeat(64),
                lineageDigest = "c".repeat(64),
                sourceConversationId = source,
                targetConversationId = target,
                sourceMessageIds = listOf(sourceMessageId),
                sourceGeneration = 4,
                contractVersion = 1,
                sourceClassification = DataClassification.PERSONAL,
                sourceOrigin = DataOrigin.USER_AUTHORED,
                expiresAtMillis = Long.MAX_VALUE,
                contentSha256 = sha256Utf8(text),
                contractFamily = MemoryContextContractFamily.MEMORY_RUNTIME_V1,
            ),
        )
        assertTrue(context.isVerifiedMemoryFor(target))
        assertFalse(context.isVerifiedMemoryFor("different-target"))
    }

    @Test fun knownModelBudgetReservesOutputAndBodyThenKeepsNewestHistoryFirst() {
        val oldLineage = setOf(DataOrigin.USER_AUTHORED, DataOrigin.CALENDAR)
        val old = message("old", "o".repeat(100), lineage = oldLineage)
        val recent = message("recent", "r".repeat(100), role = MessageRole.ASSISTANT,
            classification = DataClassification.PERSONAL, origin = DataOrigin.MODEL_OUTPUT,
            lineage = setOf(DataOrigin.MODEL_OUTPUT, DataOrigin.USER_AUTHORED))

        val built = ChatContextBuilder.buildForModel(
            history = listOf(old, recent), currentInput = "x".repeat(20),
            expectedConversationId = "conversation-a", model = model(Knowledge.Known(1_000)),
            requestedOutputTokens = 400, maxInputTokens = 800,
        )

        assertEquals(130, built.sumOf { it.text.length })
        assertEquals(listOf("old", "recent"), built.map { it.sourceMessageId })
        assertEquals(30, built.first().text.length)
        assertEquals(100, built.last().text.length)
        assertEquals(MessageRole.ASSISTANT, built.last().role)
        assertEquals(DataClassification.PERSONAL, built.last().classification)
        assertEquals(DataOrigin.MODEL_OUTPUT, built.last().origin)
        assertEquals(setOf(DataOrigin.MODEL_OUTPUT, DataOrigin.USER_AUTHORED), built.last().sourceLineage)
        assertEquals("conversation-a", built.last().conversationId)
    }

    @Test fun verifiedMemoryMayCrossConversationButKeepsItsSourceProvenance() {
        val history = listOf(message("history", "prior user turn"))
        val memory = verifiedMemoryContext(targetConversation = "conversation-a")
        val unverified = memory.copy(memoryProvenance = null)
        val wrongTarget = verifiedMemoryContext(targetConversation = "another-conversation")

        val built = ChatContextBuilder.build(
            history,
            currentInput = "follow-up",
            expectedConversationId = "conversation-a",
            additionalContext = listOf(unverified, wrongTarget, memory),
        )

        assertEquals(listOf(memory, history.single().let {
            ContextMessage(it.role, it.text, it.classification, it.id, it.origin, it.status, it.conversationId, it.sourceLineage)
        }), built)
        assertEquals("source-conversation-a", built.first().conversationId)
        assertEquals("conversation-a", built.first().memoryProvenance?.targetConversationId)
        assertEquals(DataOrigin.MEMORY, built.first().origin)
    }

    @Test fun memoryContextIsNeverClippedIntoAFalseProvenanceClaim() {
        val memory = verifiedMemoryContext(targetConversation = "conversation-a", text = "remembered preference")
        val currentInput = "x".repeat(ChatContextBuilder.MAX_CONTEXT_CHARS - 4)

        val built = ChatContextBuilder.build(
            emptyList(), currentInput, "conversation-a", additionalContext = listOf(memory),
        )

        assertTrue(built.isEmpty())
    }

    @Test fun legacyAndUnknownModelLimitsKeepTheFixedContextBudget() {
        val history = listOf(message("legacy", "c".repeat(ChatContextBuilder.MAX_CONTEXT_CHARS + 5)))
        val legacy = ChatContextBuilder.build(history, currentInput = "i".repeat(5), expectedConversationId = "conversation-a")
        val unknown = ChatContextBuilder.buildForModel(
            history, "i".repeat(5), "conversation-a", model(Knowledge.UNKNOWN), requestedOutputTokens = 512,
        )

        assertEquals(ChatContextBuilder.MAX_CONTEXT_CHARS - 5, legacy.single().text.length)
        assertEquals(legacy, unknown)
    }

    @Test fun incompleteFailedOtherAndUnownedConversationHistoryAreExcluded() {
        val selected = ChatContextBuilder.build(
            listOf(
                message("other", "other", conversation = "conversation-b"),
                message("unowned", "must not cross an unknown conversation boundary", conversation = null),
                message("pending", "pending", status = "PENDING"),
                message("failed", "failed", status = "FAILED"),
                message("complete", "current"),
            ),
            expectedConversationId = "conversation-a",
        )

        assertEquals(listOf("complete"), selected.map { it.sourceMessageId })
        assertEquals("current", selected.single().text)
    }

    @Test fun codePointSafeTruncationRetainsValidUnicodeAndMessageMetadata() {
        val source = message(
            "unicode", "a😀bc", role = MessageRole.ASSISTANT,
            classification = DataClassification.PRIVATE, origin = DataOrigin.MODEL_OUTPUT,
            lineage = setOf(DataOrigin.MODEL_OUTPUT, DataOrigin.GMAIL),
        ).let { original ->
            ContextMessage(original.role, original.text, original.classification, original.id, original.origin,
                original.status, original.conversationId, original.sourceLineage)
        }

        val clipped = ChatContextBuilder.fitForModel(
            listOf(source), currentInput = "", expectedConversationId = "conversation-a",
            modelContextWindowTokens = 20, requestedOutputTokens = 9,
        )

        assertEquals("a", clipped.single().text)
        assertFalse(clipped.single().text.any { Character.isSurrogate(it) })
        assertEquals(source.role, clipped.single().role)
        assertEquals(source.classification, clipped.single().classification)
        assertEquals(source.sourceMessageId, clipped.single().sourceMessageId)
        assertEquals(source.origin, clipped.single().origin)
        assertEquals(source.sourceLineage, clipped.single().sourceLineage)
        assertEquals(source.conversationId, clipped.single().conversationId)
        assertTrue(clipped.single().text.isNotEmpty())

        val noRoomForPair = ChatContextBuilder.fitForModel(
            listOf(source.copy(text = "😀")), "", "conversation-a", 4, requestedOutputTokens = 3,
        )
        assertTrue(noRoomForPair.isEmpty())
    }

    @Test fun routedRequestFitsModelBudgetBeforeBuildingEgressContract() = kotlinx.coroutines.runBlocking {
        val routedModel = model(Knowledge.Known(1_000)).copy(
            pricing = ModelPricing(Knowledge.Known(1.0), Knowledge.Known(1.0), Knowledge.Known("USD")),
        )
        val catalog = FakeModelCatalog(listOf(routedModel), clock = { now })
        val received = kotlinx.coroutines.CompletableDeferred<ModelChatRequest>()
        val delegate = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                received.complete(request)
                return ModelChatResponse("synthetic reply")
            }
        }
        val routed = RoutedModelChatPort(
            delegate = delegate,
            router = AdaptiveModelRouter(catalog),
            contractFactory = { request, selected ->
                assertEquals(listOf("same-conversation"), request.context.map { it.sourceMessageId })
                assertEquals(selected.id, request.selectedModelId)
                EgressContract(
                    conversationId = request.conversationId,
                    currentMessageId = request.sendId,
                    origin = DataOrigin.USER_AUTHORED,
                    classification = DataClassification.PUBLIC,
                    destination = ChatEgressGate.LOCAL_DEMO_DESTINATION,
                    plannedBody = request.message,
                    context = request.context,
                    preparation = PayloadPreparation.RAW,
                    explicitSendIntentAtMillis = null,
                    expiresAtMillis = null,
                    selectedModelId = selected.id,
                    target = EgressTarget.LOCAL_DEMO,
                    plannedBodySourceLineage = request.bodySourceLineage,
                )
            },
            policy = { ModelRoutingPolicy(
                mode = ModelSelectionMode.MANUAL,
                manualModelId = "synthetic/model-v1",
                allowedProviderIds = setOf("synthetic"),
                maxEstimatedCost = 0.0005,
                budgetCurrencyCode = "USD",
                requestedOutputTokens = 200,
            ) },
        )
        val request = ModelChatRequest(
            conversationId = "conversation-a", message = "hello", sendId = "send-c04",
            context = listOf(
                ContextMessage(MessageRole.USER, "x".repeat(50), DataClassification.PUBLIC, "same-conversation",
                    DataOrigin.USER_AUTHORED, conversationId = "conversation-a"),
                ContextMessage(MessageRole.USER, "u".repeat(800), DataClassification.PUBLIC, "unowned-conversation",
                    DataOrigin.USER_AUTHORED, conversationId = null),
                ContextMessage(MessageRole.USER, "wrong", DataClassification.PUBLIC, "other-conversation",
                    DataOrigin.USER_AUTHORED, conversationId = "conversation-b"),
                ContextMessage(MessageRole.ASSISTANT, "pending", DataClassification.PUBLIC, "incomplete",
                    DataOrigin.MODEL_OUTPUT, status = "FAILED", conversationId = "conversation-a"),
            ),
            bodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )

        assertEquals("synthetic reply", routed.send(request).text)
        val adapted = received.await()
        assertEquals("synthetic/model-v1", adapted.selectedModelId)
        assertEquals(50, adapted.context.single().text.length)
        assertEquals("conversation-a", adapted.egressContract?.conversationId)
        assertEquals(adapted.context, adapted.egressContract?.context)
        assertNull(request.selectedModelId)
    }

    @Test fun existingEgressApprovalIsRejectedInsteadOfRewrittenWhenContextWouldChange() = kotlinx.coroutines.runBlocking {
        val catalog = FakeModelCatalog(listOf(model(Knowledge.Known(1_000))), clock = { now })
        var delegateCalls = 0
        val delegate = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                delegateCalls++
                return ModelChatResponse("must not dispatch")
            }
        }
        val routed = RoutedModelChatPort(
            delegate = delegate,
            router = AdaptiveModelRouter(catalog),
            policy = { ModelRoutingPolicy(
                mode = ModelSelectionMode.MANUAL,
                manualModelId = "synthetic/model-v1",
                allowedProviderIds = setOf("synthetic"),
                requestedOutputTokens = 200,
            ) },
        )
        val approvedContext = listOf(ContextMessage(
            MessageRole.USER, "unowned but previously approved content", DataClassification.PUBLIC,
            "unowned-source", DataOrigin.USER_AUTHORED, conversationId = null,
        ))
        val originalContract = EgressContract(
            conversationId = "conversation-a", currentMessageId = "send-approved",
            origin = DataOrigin.USER_AUTHORED, classification = DataClassification.PUBLIC,
            destination = ChatEgressGate.LOCAL_DEMO_DESTINATION, plannedBody = "hello",
            context = approvedContext, preparation = PayloadPreparation.RAW,
            explicitSendIntentAtMillis = null, expiresAtMillis = null,
            selectedModelId = "synthetic/model-v1", target = EgressTarget.LOCAL_DEMO,
            plannedBodySourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )
        val request = ModelChatRequest(
            conversationId = "conversation-a", message = "hello", sendId = "send-approved",
            context = approvedContext, egressContract = originalContract,
        )

        val failure = org.junit.Assert.assertThrows(ModelChatFailure::class.java) {
            kotlinx.coroutines.runBlocking { routed.send(request) }
        }

        assertTrue(failure is PreDispatchModelChatFailure)
        assertEquals(0, delegateCalls)
        assertEquals(approvedContext, request.egressContract?.context)
        assertEquals(approvedContext, originalContract.context)
    }
}

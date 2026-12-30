package app.serea.android

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    @get:Rule val instantTaskExecutorRule = InstantTaskExecutorRule()
    private val dispatcher = StandardTestDispatcher()

    private fun trustedMemoryContext(
        targetConversation: String,
        sourceConversation: String = "source-conversation-a",
        text: String = "Synthetic remembered preference",
        classification: DataClassification = DataClassification.PERSONAL,
        family: MemoryContextContractFamily = MemoryContextContractFamily.P7_DEVELOPMENT_FIXTURE,
    ): ContextMessage {
        val sourceMessageId = "memory-source-message"
        return ContextMessage(
            role = MessageRole.SYSTEM,
            text = text,
            classification = classification,
            sourceMessageId = sourceMessageId,
            origin = DataOrigin.MEMORY,
            conversationId = sourceConversation,
            sourceLineage = setOf(DataOrigin.MEMORY, DataOrigin.USER_AUTHORED),
            memoryId = if (family == MemoryContextContractFamily.P7_DEVELOPMENT_FIXTURE) {
                "mem-${"d".repeat(64)}"
            } else "memory-${"d".repeat(64)}-0",
            sourceConversationId = sourceConversation,
            memoryProvenance = MemoryContextProvenance(
                ownerId = "own_${"0".repeat(31)}1",
                operationId = if (family == MemoryContextContractFamily.P7_DEVELOPMENT_FIXTURE) {
                    "core-p7-dev-${"a".repeat(64)}"
                } else "memory-op-${"a".repeat(32)}",
                identityDigest = "b".repeat(64),
                lineageDigest = "c".repeat(64),
                sourceConversationId = sourceConversation,
                targetConversationId = targetConversation,
                sourceMessageIds = listOf(sourceMessageId),
                sourceGeneration = 1,
                contractVersion = 1,
                sourceClassification = classification,
                sourceOrigin = DataOrigin.USER_AUTHORED,
                expiresAtMillis = Long.MAX_VALUE,
                contentSha256 = sha256Utf8(text),
                contractFamily = family,
            ),
        )
    }

    private class BlockingCompleteHistory(private val failCompleteTurn: Boolean = false) : ConversationHistoryPort {
        val completeStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseComplete = kotlinx.coroutines.CompletableDeferred<Unit>()
        var persistedUser: StoredMessage? = null
        var persistedAssistant: StoredMessage? = null
        var persistedMemoryRuntimeOperation: MemoryRuntimeOutboxRow? = null
        var getCalls = 0

        override suspend fun list() = emptyList<StoredConversation>()
        override suspend fun nextMemoryRuntimeSourceGeneration(conversationId: String) = 1L
        override suspend fun get(id: String): StoredConversation? {
            getCalls += 1
            return null
        }
        override suspend fun addMessage(message: StoredMessage) { persistedUser = message }
        override suspend fun createWithFirstMessage(id: String, title: String, message: StoredMessage, modelId: String) {
            persistedUser = message
        }
        override suspend fun completeTurn(userMessageId: String, assistant: StoredMessage) {
            if (failCompleteTurn) error("simulated completion persistence failure")
            completeStarted.complete(Unit)
            releaseComplete.await()
            persistedUser = persistedUser?.copy(status = "COMPLETED")
            persistedAssistant = assistant
        }
        override suspend fun completeTurnWithMemoryRuntimeOperation(
            userMessageId: String,
            assistant: StoredMessage,
            operation: MemoryRuntimeOutboxRow,
        ): Boolean {
            if (failCompleteTurn) error("simulated atomic completion failure")
            completeStarted.complete(Unit)
            releaseComplete.await()
            persistedUser = persistedUser?.copy(status = "COMPLETED")
            persistedAssistant = assistant
            persistedMemoryRuntimeOperation = operation
            return true
        }
        override suspend fun updateStatus(messageId: String, conversationId: String, status: String): Boolean {
            persistedUser = persistedUser?.copy(status = status)
            return persistedUser != null
        }
        override suspend fun delete(id: String, now: Long) = Unit
        override suspend fun deleteAll() = Unit
    }

    private class BlockingStatusHistory(
        private val blockedStatus: String,
        private val failingStatus: String? = null,
        private val failingStatusAfterRelease: String? = null,
        private val notPersistingStatus: String? = null,
    ) : ConversationHistoryPort {
        val updateStarted = kotlinx.coroutines.CompletableDeferred<String>()
        val releaseUpdate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val messages = linkedMapOf<String, StoredMessage>()
        val updateCalls = mutableListOf<Pair<String, String>>()

        override suspend fun list() = emptyList<StoredConversation>()
        override suspend fun get(id: String): StoredConversation? {
            val stored = messages.values.filter { it.conversationId == id }.sortedBy { it.createdAt }
            if (stored.isEmpty()) return null
            return StoredConversation(
                id = id,
                title = "Test conversation",
                createdAt = stored.first().createdAt,
                updatedAt = stored.last().createdAt,
                modelId = "demo-local",
                messages = stored,
            )
        }
        override suspend fun addMessage(message: StoredMessage) { messages[message.id] = message }
        override suspend fun createWithFirstMessage(id: String, title: String, message: StoredMessage, modelId: String) {
            messages[message.id] = message
        }
        override suspend fun completeTurn(userMessageId: String, assistant: StoredMessage) {
            val user = checkNotNull(messages[userMessageId])
            check(user.status == "PENDING")
            messages[userMessageId] = user.copy(status = "COMPLETED")
            messages[assistant.id] = assistant
        }
        override suspend fun updateStatus(messageId: String, conversationId: String, status: String): Boolean {
            updateCalls += messageId to status
            val current = checkNotNull(messages[messageId])
            if (status == failingStatus) error("simulated status persistence failure")
            if (status == blockedStatus && !releaseUpdate.isCompleted) {
                updateStarted.complete(messageId)
                releaseUpdate.await()
            }
            if (status == failingStatusAfterRelease) error("simulated status persistence failure after release")
            if (status == notPersistingStatus) return false
            messages[messageId] = current.copy(status = status)
            return true
        }
        override suspend fun delete(id: String, now: Long) = Unit
        override suspend fun deleteAll() = Unit
    }

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun completedTurnObserverRunsOnlyAfterHistoryCommit() = runTest(dispatcher) {
        val history = BlockingCompleteHistory()
        val observed = mutableListOf<CompletedTurnIdentity>()
        val vm = ChatViewModel(
            modelChat = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest) = ModelChatResponse("completed reply")
            },
            historyRepository = history,
            completedTurnObserver = CompletedTurnObserver { observed += it },
            memoryRuntimeOutboxIdentityPort = MemoryRuntimeOutboxIdentityPort { turn, sourceGeneration ->
                MemoryRuntimeOutboxRow(
                    operationId = turn.assistantMessageId,
                    ownerBinding = "a".repeat(64),
                    conversationId = turn.conversationId,
                    userMessageId = turn.userMessageId,
                    assistantMessageId = turn.assistantMessageId,
                    sourceGeneration = sourceGeneration,
                    contractVersion = 1,
                    identityDigest = "b".repeat(64),
                    lineageDigest = "c".repeat(64),
                    nextAttemptAtMs = 0,
                    attempts = 0,
                    state = "PENDING",
                )
            },
            initialConversation = Conversation(id = "observer-conversation"),
        )
        vm.updateInput("hello")
        vm.sendMessage()
        runCurrent()
        history.completeStarted.await()

        assertTrue(observed.isEmpty())
        assertEquals(null, history.persistedAssistant)
        assertEquals(null, history.persistedMemoryRuntimeOperation)

        history.releaseComplete.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, observed.size)
        assertEquals(observed.single().assistantMessageId, history.persistedMemoryRuntimeOperation?.assistantMessageId)
        assertEquals(observed.single().conversationId, history.persistedMemoryRuntimeOperation?.conversationId)
        assertEquals(
            CompletedTurnIdentity(
                conversationId = vm.state.value.conversation.id,
                userMessageId = checkNotNull(history.persistedUser).id,
                assistantMessageId = checkNotNull(history.persistedAssistant).id,
            ),
            observed.single(),
        )
        assertEquals("COMPLETED", history.persistedUser?.status)
        assertEquals("completed reply", history.persistedAssistant?.text)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), vm.state.value.conversation.messages.map { it.role })
    }

    @Test fun completedTurnObserverSkipsTurnWhenConversationIsNoLongerSelected() = runTest(dispatcher) {
        val history = BlockingCompleteHistory()
        val observed = mutableListOf<CompletedTurnIdentity>()
        val vm = ChatViewModel(
            modelChat = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest) = ModelChatResponse("completed reply")
            },
            historyRepository = history,
            completedTurnObserver = CompletedTurnObserver { observed += it },
            initialConversation = Conversation(id = "observer-conversation"),
        )
        vm.updateInput("hello")
        vm.sendMessage()
        runCurrent()
        history.completeStarted.await()

        vm.newConversation()
        val selectedConversationId = vm.state.value.conversation.id
        history.releaseComplete.complete(Unit)
        advanceUntilIdle()

        assertTrue(observed.isEmpty())
        assertEquals(selectedConversationId, vm.state.value.conversation.id)
        assertEquals("COMPLETED", history.persistedUser?.status)
        assertEquals("completed reply", history.persistedAssistant?.text)
    }

    @Test fun completedTurnObserverIsNotInvokedWithoutHistoryRepository() = runTest(dispatcher) {
        val observed = mutableListOf<CompletedTurnIdentity>()
        val vm = ChatViewModel(
            modelChat = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest) = ModelChatResponse("completed reply")
            },
            completedTurnObserver = CompletedTurnObserver { observed += it },
        )
        vm.updateInput("hello")
        vm.sendMessage()
        advanceUntilIdle()

        assertTrue(observed.isEmpty())
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), vm.state.value.conversation.messages.map { it.role })
    }

    @Test fun completedTurnObserverFailureDoesNotDowngradeChatCompletion() = runTest(dispatcher) {
        val history = BlockingCompleteHistory().apply { releaseComplete.complete(Unit) }
        val vm = ChatViewModel(
            modelChat = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest) = ModelChatResponse("completed reply")
            },
            historyRepository = history,
            completedTurnObserver = CompletedTurnObserver { throw IllegalStateException("observer failure") },
            initialConversation = Conversation(id = "observer-conversation"),
        )
        vm.updateInput("hello")
        vm.sendMessage()
        advanceUntilIdle()

        assertEquals("COMPLETED", history.persistedUser?.status)
        assertEquals("completed reply", history.persistedAssistant?.text)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), vm.state.value.conversation.messages.map { it.role })
        assertEquals(null, vm.state.value.errorMessage)
        assertFalse(vm.state.value.isLoading)
    }

    @Test fun sendsUserMessageAndDemoReply() = runTest(dispatcher) {
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest) = ModelChatResponse("Demo: ${request.message}")
        })
        vm.updateInput(" hello ")
        vm.sendMessage()
        assertTrue(vm.state.value.isLoading)
        advanceUntilIdle()
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), vm.state.value.conversation.messages.map { it.role })
        assertEquals("Demo: hello", vm.state.value.conversation.messages.last().text)
        assertFalse(vm.state.value.isLoading)
    }

    @Test fun suppliedMemoryContextIsSentOnlyThroughTheBoundedChatRequest() = runTest(dispatcher) {
        val requests = mutableListOf<ModelChatRequest>()
        val memory = trustedMemoryContext(
            targetConversation = "memory-follow-up",
            family = MemoryContextContractFamily.MEMORY_RUNTIME_V1,
        )
        val vm = ChatViewModel(
            modelChat = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                    requests += request
                    assertTrue(checkNotNull(request.memoryDispatchAuthorization).consume(request))
                    return ModelChatResponse("synthetic response uses remembered preference")
                }
            },
            initialConversation = Conversation(id = "memory-follow-up"),
            memoryContextPort = object : MemoryContextPort {
                override suspend fun contextFor(conversationId: String, query: String): List<ContextMessage> {
                    assertEquals("memory-follow-up", conversationId)
                    assertEquals("where is my preference", query)
                    return listOf(memory)
                }

                override suspend fun authorizeForDispatch(request: ModelChatRequest): MemoryContextDispatchAuthorization? =
                    if (request.context == listOf(memory)) TestMemoryDispatchAuthorization() else null
            },
        )
        vm.updateInput("where is my preference")
        vm.sendMessage()
        advanceUntilIdle()

        assertEquals(listOf(memory), requests.single().context)
        assertEquals(listOf("where is my preference", "synthetic response uses remembered preference"),
            vm.state.value.conversation.messages.map { it.text })
        assertTrue(vm.state.value.conversation.messages.none { it.text == memory.text })
    }

    @Test fun memoryForgottenBetweenRetrievalAndDispatchIsDroppedButOrdinaryChatContinues() = runTest(dispatcher) {
        val requests = mutableListOf<ModelChatRequest>()
        val memory = trustedMemoryContext(targetConversation = "memory-revoked")
        var authorizationChecks = 0
        val vm = ChatViewModel(
            modelChat = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                    requests += request
                    return ModelChatResponse("ordinary synthetic response")
                }
            },
            initialConversation = Conversation(id = "memory-revoked"),
            memoryContextPort = object : MemoryContextPort {
                override suspend fun contextFor(conversationId: String, query: String) = listOf(memory)
                override suspend fun authorizeForDispatch(request: ModelChatRequest): MemoryContextDispatchAuthorization? {
                    authorizationChecks++
                    return null
                }
            },
        )
        vm.updateInput("ordinary chat after Forget")
        vm.sendMessage()
        advanceUntilIdle()

        assertEquals(1, authorizationChecks)
        assertTrue(requests.single().context.isEmpty())
        assertEquals("ordinary synthetic response", vm.state.value.conversation.messages.last().text)
    }

    @Test fun oversizedMemoryResultsFailClosedWithoutBlockingOrdinaryChat() = runTest(dispatcher) {
        val requests = mutableListOf<ModelChatRequest>()
        val oversizedMemory = List(ChatContextBuilder.MAX_MEMORY_CONTEXT_ITEMS + 1) { index ->
            ContextMessage(
                role = MessageRole.USER,
                text = "Synthetic memory $index",
                classification = DataClassification.PUBLIC,
                sourceMessageId = "memory-source-$index",
                origin = DataOrigin.USER_AUTHORED,
                conversationId = "bounded-memory",
                sourceLineage = setOf(DataOrigin.USER_AUTHORED),
                memoryId = "memory-record-$index",
            )
        }
        val vm = ChatViewModel(
            modelChat = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                    requests += request
                    return ModelChatResponse("synthetic response")
                }
            },
            initialConversation = Conversation(id = "bounded-memory"),
            memoryContextPort = MemoryContextPort { _, _ -> oversizedMemory },
        )
        vm.updateInput("ordinary synthetic chat")
        vm.sendMessage()
        advanceUntilIdle()

        assertTrue(requests.single().context.isEmpty())
        assertEquals("synthetic response", vm.state.value.conversation.messages.last().text)
    }

    @Test fun oversizedMemoryItemFailsClosedWithoutBlockingOrdinaryChat() = runTest(dispatcher) {
        val requests = mutableListOf<ModelChatRequest>()
        val oversized = ContextMessage(
            role = MessageRole.USER,
            text = "x".repeat(ChatContextBuilder.MAX_CONTEXT_CHARS + 1),
            classification = DataClassification.PUBLIC,
            sourceMessageId = "memory-source",
            origin = DataOrigin.USER_AUTHORED,
            conversationId = "bounded-memory-item",
            sourceLineage = setOf(DataOrigin.USER_AUTHORED),
            memoryId = "memory-record-1",
            sourceConversationId = "source-conversation-a",
        )
        val vm = ChatViewModel(
            modelChat = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                    requests += request
                    return ModelChatResponse("synthetic response")
                }
            },
            initialConversation = Conversation(id = "bounded-memory-item"),
            memoryContextPort = MemoryContextPort { _, _ -> listOf(oversized) },
        )
        vm.updateInput("ordinary synthetic chat")
        vm.sendMessage()
        advanceUntilIdle()

        assertTrue(requests.single().context.isEmpty())
        assertEquals("synthetic response", vm.state.value.conversation.messages.last().text)
    }

    @Test fun directlyTypedMessageHasUserAuthoredLineageButRemainsUnclassified() = runTest(dispatcher) {
        val requests = mutableListOf<ModelChatRequest>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                requests += request
                return ModelChatResponse("synthetic reply")
            }
        })
        vm.updateInput("synthetic typed input")
        vm.sendMessage()
        advanceUntilIdle()

        val user = vm.state.value.conversation.messages.first()
        assertEquals(DataOrigin.USER_AUTHORED, user.origin)
        assertEquals(setOf(DataOrigin.USER_AUTHORED), user.sourceLineage)
        assertEquals(DataClassification.UNKNOWN, user.classification)
        assertTrue(requests.single().context.isEmpty())
        assertEquals(setOf(DataOrigin.USER_AUTHORED), requests.single().bodySourceLineage)
    }

    @Test fun providerPrefillWithoutTrustedHandoffCannotReachChatRoute() = runTest(dispatcher) {
        val requests = mutableListOf<ModelChatRequest>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                requests += request
                return ModelChatResponse("local fixture response")
            }
        })
        vm.prefillEditorFromProvider("synthetic Gmail body", DataOrigin.GMAIL)
        assertEquals(setOf(DataOrigin.GMAIL), vm.state.value.editorSourceLineage)

        // A normal delete-to-empty edit is not an explicit new-draft boundary.
        vm.updateInput("")
        assertTrue(vm.state.value.input.isEmpty())
        assertEquals(setOf(DataOrigin.GMAIL), vm.state.value.editorSourceLineage)

        vm.updateInput("synthetic edited Gmail body")
        assertEquals(setOf(DataOrigin.GMAIL, DataOrigin.USER_AUTHORED), vm.state.value.editorSourceLineage)
        vm.sendMessage()
        advanceUntilIdle()

        assertEquals(0, requests.size)
        assertTrue(vm.state.value.errorMessage.orEmpty().contains("Google handoff"))
        assertEquals("synthetic edited Gmail body", vm.state.value.input)
        assertEquals(setOf(DataOrigin.GMAIL, DataOrigin.USER_AUTHORED), vm.state.value.editorSourceLineage)
    }

    @Test fun typedGoogleHandoffAuthorizationIsCarriedToEgressRequest() = runTest(dispatcher) {
        val requests = mutableListOf<ModelChatRequest>()
        val authorization = object : LocalDemoGoogleHandoffAuthorization() {
            override val origin = DataOrigin.GMAIL
            override suspend fun consume(request: ModelChatRequest) = true
        }
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                requests += request
                return ModelChatResponse("local fixture response")
            }
        })
        vm.prefillEditorFromProvider("synthetic Gmail body", DataOrigin.GMAIL, authorization)
        vm.sendMessage()
        advanceUntilIdle()

        assertEquals(1, requests.size)
        assertEquals(setOf(DataOrigin.GMAIL), requests.single().bodySourceLineage)
        assertEquals(authorization, requests.single().localDemoGoogleHandoffAuthorization)
    }

    @Test fun staleEditorCallbackFromSentComposerCannotRestoreDraft() = runTest(dispatcher) {
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest) = ModelChatResponse("Demo: ${request.message}")
        })
        val sentComposerGeneration = vm.state.value.editorInputGeneration
        vm.updateInput("first question")
        vm.sendMessage()
        val nextComposerGeneration = vm.state.value.editorInputGeneration
        assertTrue(nextComposerGeneration > sentComposerGeneration)
        assertEquals("", vm.state.value.input)

        advanceUntilIdle()
        vm.updateEditorValue(TextFieldValue("first question"), sentComposerGeneration)
        assertEquals("", vm.state.value.input)

        vm.updateEditorValue(TextFieldValue("second question"), nextComposerGeneration)
        assertEquals("second question", vm.state.value.input)
    }

    @Test fun newConversationPreservesBlankComposerGenerationButInvalidatesDiscardedDraft() = runTest(dispatcher) {
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest) = ModelChatResponse("Demo: ${request.message}")
        })
        val blankGeneration = vm.state.value.editorInputGeneration
        vm.newConversation()
        assertEquals(blankGeneration, vm.state.value.editorInputGeneration)

        vm.updateInput("unsent draft")
        val draftGeneration = vm.state.value.editorInputGeneration
        vm.newConversation()
        val clearedGeneration = vm.state.value.editorInputGeneration
        assertTrue(clearedGeneration > draftGeneration)
        assertEquals("", vm.state.value.input)
        vm.updateEditorValue(TextFieldValue("unsent draft"), draftGeneration)
        assertEquals("", vm.state.value.input)

        vm.prefillEditorFromProvider("synthetic imported body", DataOrigin.GMAIL)
        vm.updateInput("")
        val blankImportedGeneration = vm.state.value.editorInputGeneration
        assertTrue(vm.state.value.editorSourceLineage.contains(DataOrigin.GMAIL))
        vm.newConversation()
        assertTrue(vm.state.value.editorInputGeneration > blankImportedGeneration)
        assertTrue(vm.state.value.editorSourceLineage.isEmpty())
        vm.updateEditorValue(TextFieldValue("stale imported callback"), blankImportedGeneration)
        assertEquals("", vm.state.value.input)
        assertTrue(vm.state.value.editorSourceLineage.isEmpty())
    }

    @Test fun restoreLatestUsesLatestHistoryEntryWithoutEnumeratingAllConversations() = runTest(dispatcher) {
        val saved = StoredConversation("latest-conversation", "Latest", 1L, 2L, "demo-local", emptyList())
        var listCalls = 0
        var latestCalls = 0
        val history = object : ConversationHistoryPort {
            override suspend fun list(): List<StoredConversation> {
                listCalls += 1
                error("restoreLatest must not enumerate and decrypt every conversation")
            }
            override suspend fun latest(): StoredConversation? {
                latestCalls += 1
                return saved
            }
            override suspend fun get(id: String) = saved.takeIf { it.id == id }
            override suspend fun addMessage(message: StoredMessage) = Unit
            override suspend fun createWithFirstMessage(id: String, title: String, message: StoredMessage, modelId: String) = Unit
            override suspend fun completeTurn(userMessageId: String, assistant: StoredMessage) = Unit
            override suspend fun updateStatus(messageId: String, conversationId: String, status: String) = true
            override suspend fun delete(id: String, now: Long) = Unit
            override suspend fun deleteAll() = Unit
        }

        val vm = ChatViewModel(MockModelChatPort(0), historyRepository = history)
        advanceUntilIdle()

        assertEquals(saved.id, vm.state.value.conversation.id)
        assertEquals(1, latestCalls)
        assertEquals(0, listCalls)
        assertFalse(vm.state.value.isRestoring)
    }

    @Test fun handoffDestinationGenerationChangesWhenConversationSelectionChanges() = runTest(dispatcher) {
        val saved = StoredConversation("restored-conversation", "Saved", 1L, 1L, "demo-local", emptyList())
        val history = object : ConversationHistoryPort {
            override suspend fun list() = listOf(saved)
            override suspend fun get(id: String) = saved.takeIf { it.id == id }
            override suspend fun addMessage(message: StoredMessage) = Unit
            override suspend fun createWithFirstMessage(id: String, title: String, message: StoredMessage, modelId: String) = Unit
            override suspend fun completeTurn(userMessageId: String, assistant: StoredMessage) = Unit
            override suspend fun updateStatus(messageId: String, conversationId: String, status: String) = true
            override suspend fun delete(id: String, now: Long) = Unit
            override suspend fun deleteAll() = Unit
        }
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest) = ModelChatResponse("local")
        }, historyRepository = history)
        val initialGeneration = vm.currentConversationSelectionGeneration()

        advanceUntilIdle()
        assertEquals("restored-conversation", vm.state.value.conversation.id)
        assertFalse(vm.state.value.isRestoring)
        assertTrue(vm.currentConversationSelectionGeneration() > initialGeneration)

        val restoredGeneration = vm.currentConversationSelectionGeneration()
        vm.newConversation()
        assertTrue(vm.currentConversationSelectionGeneration() > restoredGeneration)
    }

    @Test fun navigationKeepsUnchangedDraftSelectionUntilComposerRegainsFocus() = runTest(dispatcher) {
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest) = ModelChatResponse("Demo: ${request.message}")
        })
        val draft = "draft survives navigation"
        vm.updateEditorValue(TextFieldValue(draft, selection = TextRange(5, 5)))
        val correctionGeneration = vm.state.value.editorSelectionCorrectionGeneration

        vm.beginEditorSelectionPreservationForNavigation()
        vm.updateEditorValue(TextFieldValue(draft, selection = TextRange(draft.length, draft.length)))
        assertEquals(draft, vm.state.value.input)
        assertEquals(TextRange(5, 5), vm.state.value.editorValue.selection)
        assertTrue(vm.state.value.editorSelectionCorrectionGeneration > correctionGeneration)

        vm.updateEditorValue(TextFieldValue("draft! survives navigation", selection = TextRange(6, 6)))
        assertEquals("draft! survives navigation", vm.state.value.input)
        assertEquals(TextRange(6, 6), vm.state.value.editorValue.selection)

        vm.finishEditorSelectionPreservation()
        vm.updateEditorValue(TextFieldValue("draft! survives navigation", selection = TextRange(0, 0)))
        assertEquals(TextRange(0, 0), vm.state.value.editorValue.selection)
    }

    @Test fun mockConversationUsesPreviousTurnsInTheNextRequestContext() = runTest(dispatcher) {
        val requests = mutableListOf<ModelChatRequest>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                requests += request
                return MockModelChatPort(0).send(request)
            }
        })
        vm.updateInput("first turn")
        vm.sendMessage()
        advanceUntilIdle()
        vm.updateInput("second turn")
        vm.sendMessage()
        advanceUntilIdle()

        assertEquals(2, requests.size)
        assertTrue(requests[0].context.isEmpty())
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), requests[1].context.map { it.role })
        assertEquals("first turn", requests[1].context.first().text)
        assertTrue(vm.state.value.conversation.messages.last().text.contains("previous message: “first turn”"))
    }

    @Test fun contextIsBoundedAndKeepsSourceClassification() {
        val input = ChatMessage("user-1", MessageRole.USER, "a".repeat(25_000), java.time.Instant.EPOCH,
            DataClassification.PRIVATE, "COMPLETED")
        val pending = input.copy(id = "pending", text = "must not become context", status = "PENDING")
        val context = ChatContextBuilder.build(listOf(input, pending))
        assertEquals(1, context.size)
        assertTrue(context.single().text.length <= ChatContextBuilder.MAX_CONTEXT_TOKENS * 4)
        assertEquals(DataClassification.PRIVATE, context.single().classification)
        assertEquals("user-1", context.single().sourceMessageId)
    }

    @Test fun contextKeepsOriginAndExcludesOtherConversationMessages() {
        val current = ChatMessage("current", MessageRole.USER, "current text", java.time.Instant.EPOCH,
            DataClassification.PERSONAL, "COMPLETED", DataOrigin.CALENDAR, "conversation-current")
        val other = current.copy(id = "other", text = "other conversation", conversationId = "conversation-other")
        val context = ChatContextBuilder.build(listOf(other, current), expectedConversationId = "conversation-current")
        assertEquals(1, context.size)
        assertEquals("current", context.single().sourceMessageId)
        assertEquals(DataOrigin.CALENDAR, context.single().origin)
        assertEquals(setOf(DataOrigin.CALENDAR), context.single().sourceLineage)
        assertEquals("conversation-current", context.single().conversationId)
    }

    @Test fun modelOutputAndFutureContextRetainGoogleSourceLineage() = runTest(dispatcher) {
        for (source in listOf(DataOrigin.GMAIL, DataOrigin.CALENDAR)) {
            val conversationId = "lineage-${source.name.lowercase()}"
            val sourceMessage = ChatMessage(
                id = "summary-${source.name.lowercase()}",
                role = MessageRole.ASSISTANT,
                text = "synthetic summarized source",
                createdAt = java.time.Instant.EPOCH,
                classification = DataClassification.PUBLIC,
                origin = DataOrigin.MODEL_OUTPUT,
                conversationId = conversationId,
                sourceLineage = setOf(DataOrigin.MODEL_OUTPUT, DataOrigin.USER_AUTHORED, source),
            )
            val requests = mutableListOf<ModelChatRequest>()
            val vm = ChatViewModel(object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                    requests += request
                    return ModelChatResponse("synthetic follow-up answer")
                }
            }, initialConversation = Conversation(conversationId, messages = listOf(sourceMessage)))

            vm.updateInput("synthetic follow-up")
            vm.sendMessage()
            advanceUntilIdle()

            assertEquals(listOf(setOf(DataOrigin.MODEL_OUTPUT, DataOrigin.USER_AUTHORED, source)),
                requests.single().context.map { it.sourceLineage })
            assertEquals(setOf(DataOrigin.MODEL_OUTPUT, DataOrigin.USER_AUTHORED, source),
                vm.state.value.conversation.messages.last().sourceLineage)
        }
    }

    @Test fun conversationTitlesNormalizeWhitespaceAndKeepJapaneseEmojiAndWholeCodePoints() {
        assertEquals("日本語の相談 😀", conversationTitle("  日本語の相談\n😀  "))
        assertEquals("新しい会話", conversationTitle(" \n\t "))
        val longTitle = conversationTitle("😀".repeat(60))
        assertEquals(48, longTitle.codePointCount(0, longTitle.length))
        assertTrue(longTitle.endsWith("…"))
        assertEquals(48, conversationTitle("😀".repeat(48)).codePointCount(0, conversationTitle("😀".repeat(48)).length))
        assertEquals("first second", conversationTitle("first\u0000\nsecond"))
    }

    @Test fun conversationTitlesAreDerivedPerConversationAndLegacyTitlesRemainReadable() {
        val first = Conversation("conversation-a", listOf(ChatMessage(
            "m1", MessageRole.USER, "Planning the garden", java.time.Instant.EPOCH,
        )))
        val second = Conversation("conversation-b", listOf(ChatMessage(
            "m2", MessageRole.USER, "Reviewing the budget", java.time.Instant.EPOCH,
        )))
        assertEquals("Planning the garden", conversationDisplayTitle(first))
        assertEquals("Reviewing the budget", conversationDisplayTitle(second))
        assertEquals("Conversation 1234abcd", storedConversationDisplayTitle(
            StoredConversation("legacy", "Conversation 1234abcd", 1, 1, "demo-local", emptyList()),
        ))
    }

    @Test fun softLimitValidationRejectsEmptyZeroAndNegativeValues() {
        assertTrue(runCatching { validateUsageLimits("", "2", "10", "20") }.isFailure)
        assertTrue(runCatching { validateUsageLimits("0", "2", "10", "20") }.isFailure)
        assertTrue(runCatching { validateUsageLimits("-1", "2", "10", "20") }.isFailure)
    }

    @Test fun softLimitValidationRejectsNonNumericAndLongOverflow() {
        assertTrue(runCatching { validateUsageLimits("abc", "2", "10", "20") }.isFailure)
        assertTrue(runCatching { validateUsageLimits("9223372036854775808", "2", "10", "20") }.isFailure)
    }

    @Test fun softLimitValidationRejectsDailyRequestsAboveMonthlyRequests() {
        assertTrue(runCatching { validateUsageLimits("11", "2", "10", "20") }.isFailure)
    }

    @Test fun softLimitValidationRejectsDailyTokensAboveMonthlyTokens() {
        assertTrue(runCatching { validateUsageLimits("1", "21", "10", "20") }.isFailure)
    }

    @Test fun softLimitValidationAcceptsCorrectedPositiveLongValues() {
        assertEquals(UsageLimits(10, 20, 10, 20), validateUsageLimits("10", "20", "10", "20"))
    }

    @Test fun staleConversationIdCannotDeleteCurrentConversation() = runTest(dispatcher) {
        val selected = Conversation(id = "selected-conversation")
        val vm = ChatViewModel(MockModelChatPort(0), initialConversation = selected)
        vm.deleteCurrentConversation("different-conversation")
        advanceUntilIdle()
        assertEquals(selected.id, vm.state.value.conversation.id)
        assertTrue(vm.state.value.errorMessage!!.contains("会話が切り替わった"))
        assertFalse(vm.state.value.isRestoring)
    }

    @Test fun oversizedInputIsRejectedWithoutDispatch() = runTest(dispatcher) {
        var calls = 0
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                calls += 1
                return ModelChatResponse("unexpected")
            }
        })
        vm.updateInput("x".repeat(ChatContextBuilder.MAX_INPUT_CHARS + 1))
        vm.sendMessage()
        advanceUntilIdle()
        assertEquals(0, calls)
        assertTrue(vm.state.value.errorMessage!!.contains("local limit"))
        assertTrue(vm.state.value.conversation.messages.isEmpty())
    }

    @Test fun chatStreamsTransientPreviewAndReplacesItWithTheCompletedResponse() = runTest(dispatcher) {
        val callback = CompletableDeferred<(String) -> Unit>()
        val response = CompletableDeferred<ModelChatResponse>()
        val port = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                error("Streaming send must use the delta overload.")

            override suspend fun send(request: ModelChatRequest, onDelta: (String) -> Unit): ModelChatResponse {
                callback.complete(onDelta)
                return response.await()
            }
        }
        val vm = ChatViewModel(port)
        vm.updateInput("stream a response")
        vm.sendMessage()
        runCurrent()

        val emitDelta = callback.await()
        emitDelta("partial ")
        runCurrent()
        assertEquals("partial ", vm.state.value.streamingPreview?.text)
        assertTrue(vm.state.value.conversation.messages.none { it.text == "partial " })

        response.complete(ModelChatResponse("Complete response."))
        advanceUntilIdle()
        assertNull(vm.state.value.streamingPreview)
        assertEquals("Complete response.", vm.state.value.conversation.messages.last().text)
        assertEquals("COMPLETED", vm.state.value.conversation.messages.last().status)

        emitDelta("late stale chunk")
        assertNull(vm.state.value.streamingPreview)
        assertEquals("Complete response.", vm.state.value.conversation.messages.last().text)
    }

    @Test fun chatCancellationClearsPartialStreamAndDropsLateProviderChunks() = runTest(dispatcher) {
        val callback = CompletableDeferred<(String) -> Unit>()
        val port = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                error("Streaming send must use the delta overload.")

            override suspend fun send(request: ModelChatRequest, onDelta: (String) -> Unit): ModelChatResponse {
                callback.complete(onDelta)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val vm = ChatViewModel(port)
        vm.updateInput("cancel a streamed response")
        vm.sendMessage()
        runCurrent()
        val emitDelta = callback.await()
        emitDelta("partial content")
        runCurrent()
        assertEquals("partial content", vm.state.value.streamingPreview?.text)

        vm.cancelCurrent()
        advanceUntilIdle()
        assertNull(vm.state.value.streamingPreview)
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages.single().status)

        emitDelta("late stale chunk")
        assertNull(vm.state.value.streamingPreview)
    }

    @Test fun definiteUserFailureCanBeRetriedWithoutOverwritingComposerDraft() = runTest(dispatcher) {
        val requests = mutableListOf<ModelChatRequest>()
        val port = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                requests += request
                if (requests.size == 1) throw PreDispatchModelChatFailure("Synthetic definite failure before dispatch.")
                return ModelChatResponse("Recovered response.")
            }
        }
        val vm = ChatViewModel(port)
        vm.updateInput("repeat this safe user-authored request")
        vm.sendMessage()
        advanceUntilIdle()
        val failed = vm.state.value.conversation.messages.single()
        assertEquals("FAILED", failed.status)

        vm.updateInput("keep this separate draft")
        assertTrue(vm.canRetryFailedMessage(failed.id))
        vm.retryFailedMessage(failed.id)
        advanceUntilIdle()

        val messages = vm.state.value.conversation.messages
        assertEquals(listOf("FAILED", "COMPLETED", "COMPLETED"), messages.map { it.status })
        assertEquals("repeat this safe user-authored request", requests.last().message)
        assertEquals(setOf(DataOrigin.USER_AUTHORED), requests.last().bodySourceLineage)
        assertTrue(requests[0].sendId != requests[1].sendId)
        assertEquals("keep this separate draft", vm.state.value.input)
    }

    @Test fun retryRejectsUnknownOutcomesAndProviderDerivedFailures() = runTest(dispatcher) {
        var sends = 0
        val port = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                sends++
                throw AssertionError("Unsafe retry must not dispatch.")
            }
        }
        val conversationId = "retry-safety"
        val uncertain = ChatMessage(
            "uncertain", MessageRole.USER, "uncertain request", Instant.EPOCH,
            status = "OUTCOME_UNKNOWN", origin = DataOrigin.USER_AUTHORED,
            conversationId = conversationId, sourceLineage = setOf(DataOrigin.USER_AUTHORED),
        )
        val providerDerived = ChatMessage(
            "provider", MessageRole.USER, "calendar-derived request", Instant.EPOCH,
            status = "FAILED", origin = DataOrigin.USER_AUTHORED,
            conversationId = conversationId, sourceLineage = setOf(DataOrigin.CALENDAR),
        )
        val vm = ChatViewModel(port, initialConversation = Conversation(conversationId, listOf(uncertain, providerDerived)))

        assertFalse(vm.canRetryFailedMessage(uncertain.id))
        assertFalse(vm.canRetryFailedMessage(providerDerived.id))
        vm.retryFailedMessage(uncertain.id)
        vm.retryFailedMessage(providerDerived.id)
        advanceUntilIdle()
        assertEquals(0, sends)
        assertEquals(2, vm.state.value.conversation.messages.size)
    }

    @Test fun preDispatchCancellationIsDefiniteAndCanBeRetriedExplicitly() = runTest(dispatcher) {
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                throw PreDispatchModelChatCancellation("Synthetic cancellation before dispatch.")
        })
        vm.updateInput("request cancelled before dispatch")
        vm.sendMessage()
        advanceUntilIdle()

        val message = vm.state.value.conversation.messages.single()
        assertEquals("FAILED", message.status)
        assertTrue(vm.canRetryFailedMessage(message.id))
    }

    @Test fun possiblyDispatchedProviderFailureIsUnknownAndNeverRetryable() = runTest(dispatcher) {
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                throw ProviderModelChatFailure(ProviderFailureKind.SERVER, "Synthetic server failure after dispatch.", mayHaveDispatched = true)
        })
        vm.updateInput("do not duplicate a possible remote request")
        vm.sendMessage()
        advanceUntilIdle()

        val message = vm.state.value.conversation.messages.single()
        assertEquals("OUTCOME_UNKNOWN", message.status)
        assertFalse(vm.canRetryFailedMessage(message.id))
    }

    @Test fun modelFailureIsShownAndLoadingEnds() = runTest(dispatcher) {
        val history = BlockingCompleteHistory()
        val observed = mutableListOf<CompletedTurnIdentity>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse = throw ModelChatFailure("offline")
        }, historyRepository = history, completedTurnObserver = CompletedTurnObserver { observed += it },
            initialConversation = Conversation(id = "model-failure"))
        vm.updateInput("hello")
        vm.sendMessage()
        advanceUntilIdle()
        assertFalse(vm.state.value.isLoading)
        assertTrue(vm.state.value.errorMessage!!.contains("offline"))
        assertEquals("FAILED", vm.state.value.conversation.messages.last().status)
        assertTrue(observed.isEmpty())
    }

    @Test fun usageLimitRefusalDoesNotNotifyObserver() = runTest(dispatcher) {
        val history = BlockingCompleteHistory()
        val observed = mutableListOf<CompletedTurnIdentity>()
        val vm = ChatViewModel(
            modelChat = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                    throw UsageLimitExceededException()
            },
            historyRepository = history,
            completedTurnObserver = CompletedTurnObserver { observed += it },
            initialConversation = Conversation(id = "usage-limit-refusal"),
        )
        vm.updateInput("hello")
        vm.sendMessage()
        advanceUntilIdle()

        assertTrue(observed.isEmpty())
        assertFalse(vm.state.value.isLoading)
        assertEquals("FAILED", vm.state.value.conversation.messages.single().status)
        assertTrue(vm.state.value.errorMessage!!.contains("Soft Limit"))
    }

    @Test fun timeoutEndsLoadingWithoutAutomaticRetry() = runTest(dispatcher) {
        val history = BlockingCompleteHistory()
        val observed = mutableListOf<CompletedTurnIdentity>()
        var calls = 0
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                calls += 1
                kotlinx.coroutines.delay(Long.MAX_VALUE)
                return ModelChatResponse("unreachable")
            }
        }, historyRepository = history, completedTurnObserver = CompletedTurnObserver { observed += it },
            initialConversation = Conversation(id = "timeout"))
        vm.updateInput("hello")
        vm.sendMessage()
        runCurrent()
        advanceTimeBy(15_001)
        advanceUntilIdle()
        assertEquals(1, calls)
        assertFalse(vm.state.value.isLoading)
        assertTrue(vm.state.value.errorMessage!!.contains("timed out"))
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages.last().status)
        assertTrue(observed.isEmpty())
    }

    @Test fun explicitCancelStopsWaitingAndNeverRetries() = runTest(dispatcher) {
        val history = BlockingCompleteHistory()
        val observed = mutableListOf<CompletedTurnIdentity>()
        var calls = 0
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse {
                calls += 1
                kotlinx.coroutines.delay(Long.MAX_VALUE)
                return ModelChatResponse("late")
            }
        }, historyRepository = history, completedTurnObserver = CompletedTurnObserver { observed += it },
            initialConversation = Conversation(id = "explicit-cancel"))
        vm.updateInput("hello")
        vm.sendMessage()
        runCurrent()
        vm.cancelCurrent()
        advanceUntilIdle()
        assertEquals(1, calls)
        assertFalse(vm.state.value.isLoading)
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages.last().status)
        assertTrue(vm.state.value.errorMessage!!.contains("may still have completed remotely"))
        assertTrue(observed.isEmpty())
    }

    @Test fun historyCompletionFailureDoesNotNotifyObserver() = runTest(dispatcher) {
        val history = BlockingCompleteHistory(failCompleteTurn = true)
        val observed = mutableListOf<CompletedTurnIdentity>()
        val vm = ChatViewModel(
            modelChat = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest) = ModelChatResponse("reply")
            },
            historyRepository = history,
            completedTurnObserver = CompletedTurnObserver { observed += it },
            initialConversation = Conversation(id = "completion-failure"),
        )
        vm.updateInput("hello")
        vm.sendMessage()
        advanceUntilIdle()

        assertTrue(observed.isEmpty())
        assertFalse(vm.state.value.isLoading)
        assertEquals("FAILED", vm.state.value.conversation.messages.single().status)
        assertTrue(vm.state.value.errorMessage!!.contains("failed"))
    }

    @Test fun cancelledRequestCannotClearLoadingOrErrorForTheNextRequest() = runTest(dispatcher) {
        val history = BlockingCompleteHistory().apply { releaseComplete.complete(Unit) }
        val observed = mutableListOf<CompletedTurnIdentity>()
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val firstReply = kotlinx.coroutines.CompletableDeferred<ModelChatResponse>()
        val secondReply = kotlinx.coroutines.CompletableDeferred<ModelChatResponse>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    if (request.message == "first request") {
                        firstStarted.complete(Unit)
                        firstReply.await()
                    } else {
                        secondStarted.complete(Unit)
                        secondReply.await()
                    }
                }
        }, historyRepository = history, completedTurnObserver = CompletedTurnObserver { observed += it },
            initialConversation = Conversation(id = "late-result"))
        vm.updateInput("first request")
        vm.sendMessage()
        runCurrent()
        firstStarted.await()

        vm.cancelCurrent()
        vm.updateInput("second request")
        vm.sendMessage()
        runCurrent()
        secondStarted.await()

        assertEquals("PENDING", vm.state.value.conversation.messages[1].status)
        assertTrue(vm.state.value.isLoading)
        assertEquals(null, vm.state.value.errorMessage)

        firstReply.complete(ModelChatResponse("late first reply"))
        runCurrent()

        val messages = vm.state.value.conversation.messages
        assertEquals("OUTCOME_UNKNOWN", messages[0].status)
        assertEquals("PENDING", messages[1].status)
        assertTrue(messages.none { it.text == "late first reply" })
        assertTrue(observed.isEmpty())
        assertTrue(vm.state.value.isLoading)
        assertEquals(null, vm.state.value.errorMessage)

        secondReply.complete(ModelChatResponse("second reply"))
        advanceUntilIdle()
        assertFalse(vm.state.value.isLoading)
        assertEquals(listOf(MessageRole.USER, MessageRole.USER, MessageRole.ASSISTANT),
            vm.state.value.conversation.messages.map { it.role })
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages[0].status)
        assertEquals("COMPLETED", vm.state.value.conversation.messages[1].status)
        assertEquals("second reply", vm.state.value.conversation.messages.last().text)
        assertEquals(
            listOf(CompletedTurnIdentity(
                conversationId = vm.state.value.conversation.id,
                userMessageId = vm.state.value.conversation.messages[1].id,
                assistantMessageId = vm.state.value.conversation.messages.last().id,
            )),
            observed,
        )
    }

    @Test fun lateDefiniteProviderFailureAfterCancellationKeepsOutcomeUnknown() = runTest(dispatcher) {
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseFirstFailure = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondReply = kotlinx.coroutines.CompletableDeferred<ModelChatResponse>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                if (request.message == "first request") {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        firstStarted.complete(Unit)
                        releaseFirstFailure.await()
                        throw ModelChatFailure("late provider failure")
                    }
                } else {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        secondStarted.complete(Unit)
                        secondReply.await()
                    }
                }
        })
        vm.updateInput("first request")
        vm.sendMessage()
        runCurrent()
        firstStarted.await()

        vm.cancelCurrent()
        vm.updateInput("second request")
        vm.sendMessage()
        runCurrent()
        secondStarted.await()

        releaseFirstFailure.complete(Unit)
        runCurrent()
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages[0].status)
        assertEquals("PENDING", vm.state.value.conversation.messages[1].status)
        assertTrue(vm.state.value.isLoading)
        assertEquals(null, vm.state.value.errorMessage)

        secondReply.complete(ModelChatResponse("second reply"))
        advanceUntilIdle()
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages[0].status)
        assertEquals("COMPLETED", vm.state.value.conversation.messages[1].status)
        assertEquals("second reply", vm.state.value.conversation.messages.last().text)
    }

    @Test fun blockedUnknownStatusWriteForCancelledAProtectsBAndRejectsC() = runTest(dispatcher) {
        val history = BlockingStatusHistory("OUTCOME_UNKNOWN")
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondReply = kotlinx.coroutines.CompletableDeferred<ModelChatResponse>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse = when (request.message) {
                "request A" -> {
                    firstStarted.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
                "request B" -> {
                    secondStarted.complete(Unit)
                    secondReply.await()
                }
                else -> error("Unexpected provider request: ${request.message}")
            }
        }, historyRepository = history, initialConversation = Conversation("cancel-db-race"))

        vm.updateInput("request A")
        vm.sendMessage()
        runCurrent()
        firstStarted.await()
        val requestAId = vm.state.value.conversation.messages.single().id

        vm.cancelCurrent()
        runCurrent()
        assertEquals(requestAId, history.updateStarted.await())
        assertEquals("PENDING", history.messages[requestAId]?.status)
        assertEquals(listOf(requestAId to "OUTCOME_UNKNOWN"), history.updateCalls)

        vm.updateInput("request B")
        vm.sendMessage()
        runCurrent()
        secondStarted.await()
        val messagesBeforeAUpdateResumes = vm.state.value.conversation.messages
        val requestBId = messagesBeforeAUpdateResumes[1].id
        assertEquals(listOf("PENDING", "PENDING"), messagesBeforeAUpdateResumes.map { it.status })
        assertTrue(vm.state.value.isLoading)

        history.releaseUpdate.complete(Unit)
        runCurrent()
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages[0].status)
        assertEquals("PENDING", vm.state.value.conversation.messages[1].status)
        assertEquals("OUTCOME_UNKNOWN", history.messages[requestAId]?.status)
        assertTrue(vm.state.value.isLoading)
        assertEquals(null, vm.state.value.errorMessage)
        assertEquals(listOf(requestAId to "OUTCOME_UNKNOWN"), history.updateCalls)

        vm.updateInput("request C")
        vm.sendMessage()
        runCurrent()
        assertEquals(2, vm.state.value.conversation.messages.size)
        assertEquals("request C", vm.state.value.input)
        assertTrue(vm.state.value.isLoading)

        secondReply.complete(ModelChatResponse("reply B"))
        advanceUntilIdle()
        assertEquals(listOf("OUTCOME_UNKNOWN", "COMPLETED", "COMPLETED"),
            vm.state.value.conversation.messages.map { it.status })
        assertEquals("COMPLETED", history.messages[requestBId]?.status)
        assertEquals(listOf(requestAId to "OUTCOME_UNKNOWN"), history.updateCalls)
        assertEquals("reply B", vm.state.value.conversation.messages.last().text)
        assertFalse(vm.state.value.isLoading)
    }

    @Test fun cancellationCannotInterruptPersistingDefiniteFailureForA() = runTest(dispatcher) {
        val history = BlockingStatusHistory("FAILED")
        val secondStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondReply = kotlinx.coroutines.CompletableDeferred<ModelChatResponse>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse = when (request.message) {
                "request A" -> throw ModelChatFailure("provider rejected request")
                "request B" -> {
                    secondStarted.complete(Unit)
                    secondReply.await()
                }
                else -> error("Unexpected provider request: ${request.message}")
            }
        }, historyRepository = history, initialConversation = Conversation("failed-db-race"))

        vm.updateInput("request A")
        vm.sendMessage()
        runCurrent()
        val requestAId = history.updateStarted.await()
        assertTrue(vm.state.value.isLoading)
        assertTrue(vm.state.value.isFinalizing)
        assertEquals(listOf(requestAId to "FAILED"), history.updateCalls)

        vm.cancelCurrent()
        vm.updateInput("request B")
        vm.sendMessage()
        runCurrent()
        assertTrue(vm.state.value.isLoading)
        assertTrue(vm.state.value.isFinalizing)
        assertEquals(1, vm.state.value.conversation.messages.size)
        assertEquals(listOf(requestAId to "FAILED"), history.updateCalls)

        history.releaseUpdate.complete(Unit)
        runCurrent()
        assertEquals("FAILED", history.messages[requestAId]?.status)
        assertEquals("FAILED", vm.state.value.conversation.messages.single().status)
        assertFalse(vm.state.value.isLoading)
        assertFalse(vm.state.value.isFinalizing)
        assertEquals(listOf(requestAId to "FAILED"), history.updateCalls)

        vm.sendMessage()
        runCurrent()
        secondStarted.await()
        assertTrue(vm.state.value.isLoading)
        secondReply.complete(ModelChatResponse("reply B"))
        advanceUntilIdle()
        assertEquals(listOf("FAILED", "COMPLETED", "COMPLETED"),
            vm.state.value.conversation.messages.map { it.status })
        assertEquals("reply B", vm.state.value.conversation.messages.last().text)
    }

    @Test fun clearingViewModelCannotInterruptPersistingDefiniteFailure() = runTest(dispatcher) {
        val history = BlockingStatusHistory("FAILED")
        val viewModelStore = ViewModelStore()
        val port = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                throw ModelChatFailure("provider rejected request")
        }
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ChatViewModel(port, history, initialConversation = Conversation("viewmodel-clear-race")) as T
        }
        val vm = ViewModelProvider(viewModelStore, factory)[ChatViewModel::class.java]

        vm.updateInput("request A")
        vm.sendMessage()
        runCurrent()
        val requestAId = history.updateStarted.await()
        assertEquals("PENDING", history.messages[requestAId]?.status)
        assertTrue(vm.state.value.isFinalizing)

        viewModelStore.clear()
        runCurrent()
        history.releaseUpdate.complete(Unit)
        runCurrent()

        assertEquals("FAILED", history.messages[requestAId]?.status)
        assertEquals(listOf(requestAId to "FAILED"), history.updateCalls)
    }

    @Test fun cancellingTimeoutStatusWriteStillMarksAUnknownWithoutChangingB() = runTest(dispatcher) {
        val history = BlockingStatusHistory("OUTCOME_UNKNOWN")
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondReply = kotlinx.coroutines.CompletableDeferred<ModelChatResponse>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse = when (request.message) {
                "request A" -> {
                    firstStarted.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
                "request B" -> {
                    secondStarted.complete(Unit)
                    secondReply.await()
                }
                else -> error("Unexpected provider request: ${request.message}")
            }
        }, historyRepository = history, initialConversation = Conversation("timeout-db-race"))

        vm.updateInput("request A")
        vm.sendMessage()
        runCurrent()
        firstStarted.await()
        val requestAId = vm.state.value.conversation.messages.single().id

        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(requestAId, history.updateStarted.await())
        vm.cancelCurrent()
        vm.updateInput("request B")
        vm.sendMessage()
        runCurrent()
        secondStarted.await()
        val requestBId = vm.state.value.conversation.messages[1].id
        assertTrue(vm.state.value.isLoading)

        history.releaseUpdate.complete(Unit)
        runCurrent()
        assertEquals("OUTCOME_UNKNOWN", history.messages[requestAId]?.status)
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages[0].status)
        assertEquals("PENDING", vm.state.value.conversation.messages[1].status)
        assertEquals(requestBId, vm.state.value.conversation.messages[1].id)
        assertTrue(vm.state.value.isLoading)

        secondReply.complete(ModelChatResponse("reply B"))
        advanceUntilIdle()
        assertEquals(listOf("OUTCOME_UNKNOWN", "COMPLETED", "COMPLETED"),
            vm.state.value.conversation.messages.map { it.status })
        assertEquals("reply B", vm.state.value.conversation.messages.last().text)
    }

    @Test fun failedFailureStatusWriteReleasesChatAndReportsPersistenceError() = runTest(dispatcher) {
        val history = BlockingStatusHistory(blockedStatus = "never", notPersistingStatus = "FAILED")
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                throw ModelChatFailure("provider rejected request")
        }, historyRepository = history, initialConversation = Conversation("failed-persistence"))

        vm.updateInput("request A")
        vm.sendMessage()
        advanceUntilIdle()

        assertEquals("PENDING", history.messages.values.single().status)
        assertEquals("FAILED", vm.state.value.conversation.messages.single().status)
        assertFalse(vm.state.value.isLoading)
        assertFalse(vm.state.value.isFinalizing)
        val messageId = vm.state.value.conversation.messages.single().id
        assertTrue(vm.state.value.errorMessage?.contains("provider rejected request") == true)
        assertTrue(vm.state.value.historyPersistenceWarnings[messageId]?.contains("could not be saved") == true)
        assertFalse("Unpersisted failure status must not expose the retry action.", vm.canRetryFailedMessage(messageId))
    }

    @Test fun failedUnknownStatusWriteIsReportedWithoutChangingNextRequestOwnership() = runTest(dispatcher) {
        val history = BlockingStatusHistory(blockedStatus = "never", failingStatus = "OUTCOME_UNKNOWN")
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondReply = kotlinx.coroutines.CompletableDeferred<ModelChatResponse>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse = when (request.message) {
                "request A" -> {
                    firstStarted.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
                "request B" -> {
                    secondStarted.complete(Unit)
                    secondReply.await()
                }
                else -> error("Unexpected provider request: ${request.message}")
            }
        }, historyRepository = history, initialConversation = Conversation("failed-unknown-persistence"))

        vm.updateInput("request A")
        vm.sendMessage()
        runCurrent()
        firstStarted.await()
        vm.cancelCurrent()
        vm.updateInput("request B")
        vm.sendMessage()
        runCurrent()
        secondStarted.await()

        val requestAId = vm.state.value.conversation.messages[0].id
        val requestBId = vm.state.value.conversation.messages[1].id
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages[0].status)
        assertEquals("PENDING", vm.state.value.conversation.messages[1].status)
        assertEquals("PENDING", history.messages[requestAId]?.status)
        assertTrue(vm.state.value.isLoading)
        assertTrue(vm.state.value.historyPersistenceWarnings[requestAId]?.contains("could not be updated") == true)

        secondReply.complete(ModelChatResponse("reply B"))
        advanceUntilIdle()
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages[0].status)
        assertEquals("COMPLETED", vm.state.value.conversation.messages[1].status)
        assertEquals("COMPLETED", history.messages[requestBId]?.status)
        assertFalse(vm.state.value.isLoading)
        assertTrue(vm.state.value.historyPersistenceWarnings[requestAId]?.contains("could not be updated") == true)
    }

    @Test fun olderUnknownWriteFailureDoesNotReplaceNewerRequestError() = runTest(dispatcher) {
        val history = BlockingStatusHistory(
            blockedStatus = "OUTCOME_UNKNOWN",
            failingStatusAfterRelease = "OUTCOME_UNKNOWN",
        )
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondReply = kotlinx.coroutines.CompletableDeferred<ModelChatResponse>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse = when (request.message) {
                "request A" -> {
                    firstStarted.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
                "request B" -> {
                    secondStarted.complete(Unit)
                    secondReply.await()
                }
                else -> error("Unexpected provider request: ${request.message}")
            }
        }, historyRepository = history, initialConversation = Conversation("stale-warning-owner"))

        vm.updateInput("request A")
        vm.sendMessage()
        runCurrent()
        firstStarted.await()
        val requestAId = vm.state.value.conversation.messages[0].id
        vm.cancelCurrent()
        runCurrent()
        assertEquals(requestAId, history.updateStarted.await())

        vm.updateInput("request B")
        vm.sendMessage()
        runCurrent()
        secondStarted.await()
        val requestBId = vm.state.value.conversation.messages[1].id
        secondReply.completeExceptionally(ModelChatFailure("provider B rejected request"))
        advanceUntilIdle()
        assertEquals("FAILED", vm.state.value.conversation.messages[1].status)
        assertEquals("provider B rejected request", vm.state.value.errorMessage)
        assertTrue(vm.state.value.isFinalizing.not())

        history.releaseUpdate.complete(Unit)
        runCurrent()
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages[0].status)
        assertEquals("FAILED", vm.state.value.conversation.messages[1].status)
        assertEquals("PENDING", history.messages[requestAId]?.status)
        assertEquals("FAILED", history.messages[requestBId]?.status)
        assertEquals("provider B rejected request", vm.state.value.errorMessage)
        assertTrue(vm.state.value.historyPersistenceWarnings[requestAId]?.contains("could not be updated") == true)
    }

    @Test fun unknownStatusNoopWarnsAndKeepsMessageVisible() = runTest(dispatcher) {
        val history = BlockingStatusHistory(blockedStatus = "never", notPersistingStatus = "OUTCOME_UNKNOWN")
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse = kotlinx.coroutines.awaitCancellation()
        }, historyRepository = history, initialConversation = Conversation("unknown-status-noop"))

        vm.updateInput("request A")
        vm.sendMessage()
        runCurrent()
        val messageId = vm.state.value.conversation.messages.single().id
        vm.cancelCurrent()
        advanceUntilIdle()

        assertEquals("PENDING", history.messages[messageId]?.status)
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages.single().status)
        assertFalse(vm.state.value.isLoading)
        assertTrue(vm.state.value.historyPersistenceWarnings[messageId]?.contains("could not be updated") == true)
    }

    @Test fun reopeningHistoryClearsWarningWhenTerminalStatusIsNowSaved() = runTest(dispatcher) {
        val history = BlockingStatusHistory(blockedStatus = "never", notPersistingStatus = "OUTCOME_UNKNOWN")
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse = kotlinx.coroutines.awaitCancellation()
        }, historyRepository = history, initialConversation = Conversation("warning-reconciliation"))

        vm.updateInput("request A")
        vm.sendMessage()
        runCurrent()
        val messageId = vm.state.value.conversation.messages.single().id
        vm.cancelCurrent()
        advanceUntilIdle()
        assertTrue(vm.state.value.historyPersistenceWarnings.containsKey(messageId))

        history.messages[messageId] = checkNotNull(history.messages[messageId]).copy(status = "OUTCOME_UNKNOWN")
        vm.openConversation("warning-reconciliation")
        advanceUntilIdle()

        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages.single().status)
        assertFalse(vm.state.value.historyPersistenceWarnings.containsKey(messageId))
    }

    @Test fun reopeningPendingHistoryKeepsConversationVisibleWhenStatusWriteThrows() = runTest(dispatcher) {
        val history = BlockingStatusHistory(blockedStatus = "never", failingStatus = "OUTCOME_UNKNOWN")
        history.createWithFirstMessage(
            id = "status-write-failure",
            title = "Status write failure",
            message = StoredMessage(
                id = "pending-message",
                conversationId = "status-write-failure",
                role = MessageRole.USER,
                text = "saved request",
                classification = DataClassification.UNKNOWN,
                createdAt = 1L,
                status = "PENDING",
                origin = DataOrigin.USER_AUTHORED,
            ),
        )
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse = error("Unexpected send")
        }, historyRepository = history, initialConversation = Conversation("before-open"))

        vm.openConversation("status-write-failure")
        advanceUntilIdle()

        assertEquals("status-write-failure", vm.state.value.conversation.id)
        assertEquals("OUTCOME_UNKNOWN", vm.state.value.conversation.messages.single().status)
        assertTrue(vm.state.value.historyPersistenceWarnings.containsKey("pending-message"))
    }

    @Test fun completedReplyCannotBeCancelledBetweenPersistenceAndUiUpdate() = runTest(dispatcher) {
        val history = BlockingCompleteHistory()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest) = ModelChatResponse("known reply")
        }, historyRepository = history, initialConversation = Conversation("finalize-safely"))
        vm.updateInput("finish safely")
        vm.sendMessage()
        runCurrent()
        history.completeStarted.await()

        assertTrue(vm.state.value.isFinalizing)
        vm.openConversation(vm.state.value.conversation.id)
        runCurrent()
        assertEquals(0, history.getCalls)
        assertEquals("PENDING", history.persistedUser?.status)
        assertTrue(vm.state.value.isFinalizing)
        vm.cancelCurrent()
        assertTrue(vm.state.value.isLoading)
        history.releaseComplete.complete(Unit)
        advanceUntilIdle()

        assertFalse(vm.state.value.isLoading)
        assertFalse(vm.state.value.isFinalizing)
        assertEquals(listOf("COMPLETED", "COMPLETED"), vm.state.value.conversation.messages.map { it.status })
        assertEquals("COMPLETED", history.persistedUser?.status)
        assertEquals("COMPLETED", history.persistedAssistant?.status)
    }

    @Test fun changingConversationDuringFinalizationClearsSavingStateAndAllowsNextSend() = runTest(dispatcher) {
        val history = BlockingCompleteHistory()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest) = ModelChatResponse("known reply")
        }, historyRepository = history, initialConversation = Conversation("old-conversation"))
        vm.updateInput("finish old conversation")
        vm.sendMessage()
        runCurrent()
        history.completeStarted.await()
        assertTrue(vm.state.value.isFinalizing)

        vm.newConversation()
        val newConversationId = vm.state.value.conversation.id
        assertFalse(vm.state.value.isFinalizing)
        history.releaseComplete.complete(Unit)
        advanceUntilIdle()

        assertEquals(newConversationId, vm.state.value.conversation.id)
        assertFalse(vm.state.value.isLoading)
        assertFalse(vm.state.value.isFinalizing)
        vm.updateInput("send from new conversation")
        vm.sendMessage()
        advanceUntilIdle()
        assertFalse(vm.state.value.isLoading)
        assertEquals("send from new conversation", vm.state.value.conversation.messages.first().text)
        assertEquals("known reply", vm.state.value.conversation.messages.last().text)
    }

    @Test fun newConversationCannotReceiveLateReply() = runTest(dispatcher) {
        val reply = kotlinx.coroutines.CompletableDeferred<ModelChatResponse>()
        val vm = ChatViewModel(object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse =
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { reply.await() }
        })
        vm.updateInput("old conversation")
        vm.sendMessage()
        runCurrent()
        vm.newConversation()
        val newId = vm.state.value.conversation.id
        reply.complete(ModelChatResponse("late response"))
        advanceUntilIdle()
        assertEquals(newId, vm.state.value.conversation.id)
        assertTrue(vm.state.value.conversation.messages.none { it.text == "late response" })
    }
}

private class TestMemoryDispatchAuthorization : MemoryContextDispatchAuthorization {
    private var crossed = false

    override suspend fun consume(request: ModelChatRequest): Boolean {
        crossed = request.memoryDispatchAuthorization === this
        return crossed
    }

    override suspend fun cancel() = Unit
    override fun crossedBoundary(): Boolean = crossed
}

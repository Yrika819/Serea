package app.serea.android

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.serea_android_bridge.MemoryRuntimeOperationIdentity

class SyntheticFormalMemoryRuntimeTest {
    @Test
    fun unrelatedHistoryPortIsNotMistakenForVolatileDiagnosticHistory() {
        val base = ChatSessionComposition(
            modelChatPort = object : ModelChatPort {
                override suspend fun send(request: ModelChatRequest) = ModelChatResponse("demo")
            },
            historyRepository = FakeHistory(null),
            usageRepository = null,
            embeddedCoreDiagnostic = true,
        )

        val failure = runCatching {
            SyntheticFormalMemoryRuntimeChatSessionFactory().connect(ContextWrapper(null), base)
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("Synthetic Memory Core is unavailable.", failure?.message)
    }

    @Test
    fun identityPortAcceptsOnlyPersistedSyntheticSourceAndCreatesContentFreeRow() = runBlocking {
        val history = FakeHistory(conversation("PENDING", SYNTHETIC_FORMAL_MEMORY_PROMPT))
        var identityCalls = 0
        val port = SyntheticFormalMemoryRuntimeIdentityPort(
            history,
            SyntheticMemoryRuntimeCoreGenerationPort { 1L },
        ) { turn, generation ->
            identityCalls++
            identity(turn, generation)
        }
        val turn = CompletedTurnIdentity("conversation-fixture", "user-fixture", "assistant-fixture")

        val row = port.identityFor(turn, 7)

        assertEquals(1, identityCalls)
        assertEquals("memory-op-${"d".repeat(64)}", row.operationId)
        assertEquals("a".repeat(64), row.ownerBinding)
        assertEquals(7, row.sourceGeneration)
        assertEquals("b".repeat(64), row.identityDigest)
        assertEquals("c".repeat(64), row.lineageDigest)
        assertTrue(row.isValid())
        assertTrue(row.toString().contains("REDACTED"))
    }

    @Test
    fun ownerAuthorizationIsBoundAndSingleUseAfterPersistedTurnVerification() = runBlocking {
        val history = FakeHistory(conversation("PENDING", SYNTHETIC_FORMAL_MEMORY_PROMPT))
        val completedTurn = conversation("COMPLETED", SYNTHETIC_FORMAL_MEMORY_PROMPT).copy(
            messages = conversation("COMPLETED", SYNTHETIC_FORMAL_MEMORY_PROMPT).messages + StoredMessage(
                id = "assistant-fixture",
                conversationId = "conversation-fixture",
                role = MessageRole.ASSISTANT,
                text = "Demo response",
                classification = DataClassification.UNKNOWN,
                createdAt = 2,
                status = "COMPLETED",
                origin = DataOrigin.MODEL_OUTPUT,
                sourceLineage = setOf(DataOrigin.MODEL_OUTPUT, DataOrigin.USER_AUTHORED),
            ),
        )
        val turn = CompletedTurnIdentity("conversation-fixture", "user-fixture", "assistant-fixture")
        val row = SyntheticFormalMemoryRuntimeIdentityPort(
            history,
            SyntheticMemoryRuntimeCoreGenerationPort { 1L },
        ) { t, g -> identity(t, g) }.identityFor(turn, 7).copy(
            state = "CLAIMED",
            attempts = 1,
            leaseToken = "lease-owner-auth",
            leaseUntilMs = 1_100,
            leaseBootIdentity = MemoryRuntimeClock.TEST_BOOT_IDENTITY,
            leaseStartedElapsedMs = 1_000,
            leaseUntilElapsedMs = 1_100,
        )
        history.value = completedTurn
        val auth = SyntheticFormalMemoryRuntimeOwnerAuthenticator(
            history,
            MemoryRuntimeClock { 1_000 },
            SyntheticMemoryRuntimeCoreGenerationPort { 1L },
            SyntheticMemoryRuntimeIdentityNativePort { t, g -> identity(t, g) },
        )

        val capability = auth.authorize(row)

        assertNotNull(capability)
        val staleGenerationAuth = SyntheticFormalMemoryRuntimeOwnerAuthenticator(
            history,
            MemoryRuntimeClock { 1_000 },
            SyntheticMemoryRuntimeCoreGenerationPort { row.coreOwnerGeneration + 1 },
            SyntheticMemoryRuntimeIdentityNativePort { t, g -> identity(t, g) },
        )
        assertNull(staleGenerationAuth.authorize(row))
        val sample = MemoryRuntimeClockSample(1_000, MemoryRuntimeClock.TEST_BOOT_IDENTITY, 1_000)
        assertTrue(checkNotNull(capability).isBoundTo(row, sample))
        assertFalse(capability.isBoundTo(
            row.copy(leaseToken = "replacement-lease", leaseUntilElapsedMs = 1_200),
            sample,
        ))
        assertEquals("synthetic-memory-register-v1", capability.consumeForCore(row, sample))
        assertNull(capability.consumeForCore(row, sample))
        assertFalse(capability.isBoundTo(row, sample))
    }

    @Test
    fun wrongSourceAndStaleAssistantFailClosedBeforeNativeApply() = runBlocking {
        var identityCalls = 0
        val invalidHistory = FakeHistory(conversation("PENDING", "not the synthetic fixture"))
        val port = SyntheticFormalMemoryRuntimeIdentityPort(
            invalidHistory,
            SyntheticMemoryRuntimeCoreGenerationPort { 1L },
        ) { turn, generation ->
            identityCalls++
            identity(turn, generation)
        }
        val turn = CompletedTurnIdentity("conversation-fixture", "user-fixture", "assistant-fixture")
        assertTrue(runCatching { port.identityFor(turn, 1) }.isFailure)
        assertEquals(0, identityCalls)

        val history = FakeHistory(conversation("PENDING", SYNTHETIC_FORMAL_MEMORY_PROMPT))
        val row = SyntheticFormalMemoryRuntimeIdentityPort(
            history,
            SyntheticMemoryRuntimeCoreGenerationPort { 1L },
        ) { t, g -> identity(t, g) }.identityFor(turn, 1)
        history.value = conversation("COMPLETED", SYNTHETIC_FORMAL_MEMORY_PROMPT)
        val auth = SyntheticFormalMemoryRuntimeOwnerAuthenticator(
            history,
            MemoryRuntimeClock { 1_000 },
            SyntheticMemoryRuntimeCoreGenerationPort { 1L },
            SyntheticMemoryRuntimeIdentityNativePort { t, g -> identity(t, g) },
        )
        assertNull(auth.authorize(row))
    }

    private fun identity(turn: CompletedTurnIdentity, generation: Long) = MemoryRuntimeOperationIdentity(
        operationId = "memory-op-${"d".repeat(64)}",
        ownerBinding = "a".repeat(64),
        identityDigest = "b".repeat(64),
        lineageDigest = "c".repeat(64),
        sourceGeneration = generation.toULong(),
        contractVersion = 1u,
    ).also {
        assertEquals("conversation-fixture", turn.conversationId)
    }

    private fun conversation(status: String, body: String) = StoredConversation(
        id = "conversation-fixture",
        title = "Synthetic conversation",
        createdAt = 1,
        updatedAt = 2,
        modelId = "demo-local",
        messages = listOf(
            StoredMessage(
                id = "user-fixture",
                conversationId = "conversation-fixture",
                role = MessageRole.USER,
                text = body,
                classification = DataClassification.UNKNOWN,
                createdAt = 1,
                status = status,
                origin = DataOrigin.USER_AUTHORED,
                sourceLineage = setOf(DataOrigin.USER_AUTHORED),
            ),
        ),
    )

    private class FakeHistory(var value: StoredConversation?) : ConversationHistoryPort {
        override suspend fun list() = listOfNotNull(value)
        override suspend fun get(id: String) = value?.takeIf { it.id == id }
        override suspend fun addMessage(message: StoredMessage) = Unit
        override suspend fun createWithFirstMessage(id: String, title: String, message: StoredMessage, modelId: String) = Unit
        override suspend fun completeTurn(userMessageId: String, assistant: StoredMessage) = Unit
        override suspend fun updateStatus(messageId: String, conversationId: String, status: String) = true
        override suspend fun delete(id: String, now: Long) = Unit
        override suspend fun deleteAll() = Unit
    }
}

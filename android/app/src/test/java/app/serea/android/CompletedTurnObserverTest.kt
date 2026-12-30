package app.serea.android

import org.junit.Assert.assertEquals
import org.junit.Test

class CompletedTurnObserverTest {
    @Test
    fun completedTurnIdentityContainsOnlyOpaqueIdentifiers() {
        val identity = CompletedTurnIdentity("conversation-id", "user-id", "assistant-id")

        assertEquals("conversation-id", identity.conversationId)
        assertEquals("user-id", identity.userMessageId)
        assertEquals("assistant-id", identity.assistantMessageId)
    }
}

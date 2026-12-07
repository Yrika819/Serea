package app.serea.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSessionCompositionTest {
    @Test fun ordinaryCompositionHasNoFormalMemoryPorts() {
        val modelChat = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest) = ModelChatResponse("synthetic local response")
        }

        val composition = ChatSessionCompositionFactory.normalDemo(
            modelChatPort = modelChat,
            historyRepository = null,
            usageRepository = null,
        )

        assertSame(modelChat, composition.modelChatPort)
        assertFalse(composition.embeddedCoreDiagnostic)
        assertNull(composition.memoryRuntimeOutboxIdentityPort)
        assertNull(composition.completedTurnObserver)
        assertNull(composition.memoryManagementRepository)
        assertNull(composition.memoryContextPort)
        assertNull(composition.memoryRuntimeDeletionCoordinator)
        assertNull(composition.memoryRuntimeWakeScheduler)
        assertNull(composition.memoryRuntimeOutboxWorkPort)
    }

    @Test fun diagnosticCompositionIsSelectedOnlyByExplicitOptIn() {
        val modelChat = object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest) = ModelChatResponse("synthetic local response")
        }
        val normal = ChatSessionCompositionFactory.normalDemo(modelChat, null, null)
        val repository = object : MemoryManagementRepository {
            override suspend fun list() = MemoryManagementReadResult.Disabled
            override suspend fun search(query: String) = MemoryManagementReadResult.Disabled
            override suspend fun delete(memoryId: String, expectedGeneration: Long) =
                MemoryManagementMutationResult.Disabled
            override suspend fun forget(expectedGeneration: Long) = MemoryManagementMutationResult.Disabled
        }
        val diagnostic = normal.copy(memoryManagementRepository = repository)

        val selected = ChatSessionCompositionFactory.create(
            embeddedCoreDiagnosticEnabled = true,
            demo = { normal },
            embeddedCoreDiagnostic = { diagnostic },
        )

        assertTrue(selected.embeddedCoreDiagnostic)
        assertSame(repository, selected.memoryManagementRepository)
    }
}

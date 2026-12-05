package app.serea.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryManagementControllerTest {
    private class FakeRepository(
        initial: List<MemoryManagementRecord>,
    ) : MemoryManagementRepository {
        private val records = initial.toMutableList()
        private var generation = 1L

        override suspend fun list() = MemoryManagementReadResult.Ready(
            MemoryManagementSnapshot(generation, records.toList()),
        )

        override suspend fun search(query: String) = MemoryManagementReadResult.Ready(
            MemoryManagementSnapshot(
                generation,
                records.filter { it.summary.contains(query, ignoreCase = true) },
            ),
        )

        override suspend fun delete(memoryId: String, expectedGeneration: Long): MemoryManagementMutationResult {
            if (expectedGeneration != generation) return MemoryManagementMutationResult.StaleGeneration
            records.removeAll { it.memoryId == memoryId }
            generation++
            return MemoryManagementMutationResult.Applied(generation)
        }

        override suspend fun forget(expectedGeneration: Long): MemoryManagementMutationResult {
            if (expectedGeneration != generation) return MemoryManagementMutationResult.StaleGeneration
            records.clear()
            generation++
            return MemoryManagementMutationResult.Applied(generation)
        }
    }

    private val records = listOf(
        MemoryManagementRecord("memory-a", "Prefers quiet cafes", "SEMANTIC", "PERSONAL", 10, 1_000),
        MemoryManagementRecord("memory-b", "Lisbon itinerary", "EPISODIC", "PERSONAL", 20, null),
    )

    @Test fun ownerScopedSearchDeleteAndForgetRefreshAtDurableGeneration() = runBlocking {
        val repository = FakeRepository(records)
        val controller = MemoryManagementController(repository)

        controller.refresh()
        assertEquals(2, (controller.state.value as MemoryManagementUiState.Ready).snapshot.records.size)

        controller.search("lisbon")
        val search = controller.state.value as MemoryManagementUiState.Ready
        assertEquals("lisbon", search.query)
        assertEquals(listOf("memory-b"), search.snapshot.records.map { it.memoryId })

        controller.delete("memory-b")
        val afterDelete = controller.state.value as MemoryManagementUiState.Ready
        assertTrue(afterDelete.snapshot.records.isEmpty())
        assertEquals(2L, afterDelete.snapshot.generation)

        controller.search("")
        assertEquals(listOf("memory-a"), (controller.state.value as MemoryManagementUiState.Ready).snapshot.records.map { it.memoryId })
        controller.forget()
        val afterForget = controller.state.value as MemoryManagementUiState.Ready
        assertTrue(afterForget.snapshot.records.isEmpty())
        assertEquals(3L, afterForget.snapshot.generation)
    }

    private class RecordingOwnerAuth(
        private val allowed: Boolean,
        private val wrongScope: Boolean = false,
    ) : MemoryManagementOwnerAuthPort {
        val operations = mutableListOf<MemoryManagementOperation>()
        override suspend fun authorize(operation: MemoryManagementOperation) =
            if (allowed) {
                operations += operation
                MemoryManagementOwnerAuthorization.Granted(
                    MemoryManagementOwnerCapability(
                        operation = if (wrongScope) MemoryManagementOperation.Search else operation,
                        opaqueToken = "synthetic-capability",
                    ),
                )
            } else {
                operations += operation
                MemoryManagementOwnerAuthorization.Denied
            }
    }

    private class RecordingCore : MemoryManagementCorePort {
        var calls = 0
        private fun read() = MemoryManagementReadResult.Ready(MemoryManagementSnapshot(4, emptyList()))
        private fun mutation() = MemoryManagementMutationResult.Applied(5)
        override suspend fun list(capability: MemoryManagementOwnerCapability): MemoryManagementReadResult {
            calls++
            return read()
        }
        override suspend fun search(capability: MemoryManagementOwnerCapability, query: String): MemoryManagementReadResult {
            calls++
            return read()
        }
        override suspend fun delete(
            capability: MemoryManagementOwnerCapability,
            memoryId: String,
            expectedGeneration: Long,
        ): MemoryManagementMutationResult {
            calls++
            return mutation()
        }
        override suspend fun forget(
            capability: MemoryManagementOwnerCapability,
            expectedGeneration: Long,
        ): MemoryManagementMutationResult {
            calls++
            return mutation()
        }
    }

    @Test fun repositoryObtainsFreshOwnerAuthorizationBeforeEachOperation() = runBlocking {
        val auth = RecordingOwnerAuth(allowed = true)
        val core = RecordingCore()
        val repository = AuthenticatedMemoryManagementRepository(auth, core)

        repository.list()
        repository.search("synthetic")
        repository.delete("memory-a", 4)
        repository.forget(4)

        assertEquals(
            listOf(
                MemoryManagementOperation.List,
                MemoryManagementOperation.Search,
                MemoryManagementOperation.Delete,
                MemoryManagementOperation.Forget,
            ),
            auth.operations,
        )
        assertEquals(4, core.calls)
    }

    @Test fun deniedOwnerAuthorizationNeverCallsCore() = runBlocking {
        val auth = RecordingOwnerAuth(allowed = false)
        val core = RecordingCore()
        val repository = AuthenticatedMemoryManagementRepository(auth, core)

        assertEquals(MemoryManagementReadResult.Unauthorized, repository.list())
        assertEquals(
            MemoryManagementMutationResult.Unauthorized,
            repository.delete("memory-a", 4),
        )
        assertEquals(0, core.calls)
    }

    @Test fun mismatchedOwnerCapabilityPurposeNeverCallsCore() = runBlocking {
        val auth = RecordingOwnerAuth(allowed = true, wrongScope = true)
        val core = RecordingCore()
        val repository = AuthenticatedMemoryManagementRepository(auth, core)

        assertEquals(MemoryManagementReadResult.Unauthorized, repository.list())
        assertEquals(MemoryManagementMutationResult.Unauthorized, repository.forget(4))
        assertEquals(0, core.calls)
    }

    @Test fun disabledRepositoryNeverExposesItemsOrMutations() = runBlocking {
        val controller = MemoryManagementController(DisabledMemoryManagementRepository)
        controller.refresh()
        controller.search("secret")
        controller.delete("memory-a")
        controller.forget()
        assertEquals(MemoryManagementUiState.Disabled, controller.state.value)
    }
}

package app.serea.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Display-only Memory metadata returned after the repository's Owner-auth check. */
internal data class MemoryManagementRecord(
    val memoryId: String,
    val summary: String,
    val kind: String,
    val classification: String,
    val createdAtMs: Long,
    val expiresAtMs: Long?,
)

internal data class MemoryManagementSnapshot(
    val generation: Long,
    val records: List<MemoryManagementRecord>,
)

internal sealed interface MemoryManagementReadResult {
    data class Ready(val snapshot: MemoryManagementSnapshot) : MemoryManagementReadResult
    data object Disabled : MemoryManagementReadResult
    data object Unauthorized : MemoryManagementReadResult
    data object Failed : MemoryManagementReadResult
}

internal sealed interface MemoryManagementMutationResult {
    data class Applied(val newGeneration: Long) : MemoryManagementMutationResult
    data object StaleGeneration : MemoryManagementMutationResult
    data object Disabled : MemoryManagementMutationResult
    data object Unauthorized : MemoryManagementMutationResult
    data object Failed : MemoryManagementMutationResult
}

/**
 * Owner-authenticated management port. Implementations must authorize each operation before
 * returning any Memory content or changing persistent state; they must never log summaries.
 */
internal interface MemoryManagementRepository {
    suspend fun list(): MemoryManagementReadResult
    suspend fun search(query: String): MemoryManagementReadResult
    suspend fun delete(memoryId: String, expectedGeneration: Long): MemoryManagementMutationResult
    suspend fun forget(expectedGeneration: Long): MemoryManagementMutationResult
}

internal object DisabledMemoryManagementRepository : MemoryManagementRepository {
    override suspend fun list() = MemoryManagementReadResult.Disabled
    override suspend fun search(query: String) = MemoryManagementReadResult.Disabled
    override suspend fun delete(memoryId: String, expectedGeneration: Long) =
        MemoryManagementMutationResult.Disabled
    override suspend fun forget(expectedGeneration: Long) = MemoryManagementMutationResult.Disabled
}

internal sealed interface MemoryManagementUiState {
    data object Disabled : MemoryManagementUiState
    data object Loading : MemoryManagementUiState
    data object Unavailable : MemoryManagementUiState
    data class Ready(
        val snapshot: MemoryManagementSnapshot,
        val query: String = "",
    ) : MemoryManagementUiState
}

/** Content lives only while the authenticated panel is visible; each mutation rechecks generation. */
internal class MemoryManagementController(
    private val repository: MemoryManagementRepository,
) {
    private val mutableState = MutableStateFlow<MemoryManagementUiState>(MemoryManagementUiState.Disabled)
    val state: StateFlow<MemoryManagementUiState> = mutableState.asStateFlow()

    suspend fun refresh() = load(query = "")

    suspend fun search(query: String) = load(query.trim())

    suspend fun delete(memoryId: String) {
        val current = mutableState.value as? MemoryManagementUiState.Ready ?: return
        if (memoryId.isBlank() || current.snapshot.records.none { it.memoryId == memoryId }) return
        when (safeMutation {
            repository.delete(memoryId, current.snapshot.generation)
        }) {
            is MemoryManagementMutationResult.Applied,
            MemoryManagementMutationResult.StaleGeneration -> load(current.query)
            MemoryManagementMutationResult.Disabled,
            MemoryManagementMutationResult.Unauthorized -> mutableState.value = MemoryManagementUiState.Disabled
            MemoryManagementMutationResult.Failed -> mutableState.value = MemoryManagementUiState.Unavailable
        }
    }

    suspend fun forget() {
        val current = mutableState.value as? MemoryManagementUiState.Ready ?: return
        when (safeMutation { repository.forget(current.snapshot.generation) }) {
            is MemoryManagementMutationResult.Applied,
            MemoryManagementMutationResult.StaleGeneration -> load("")
            MemoryManagementMutationResult.Disabled,
            MemoryManagementMutationResult.Unauthorized -> mutableState.value = MemoryManagementUiState.Disabled
            MemoryManagementMutationResult.Failed -> mutableState.value = MemoryManagementUiState.Unavailable
        }
    }

    fun clearSensitiveState() {
        mutableState.value = MemoryManagementUiState.Disabled
    }

    private suspend fun load(query: String) {
        mutableState.value = MemoryManagementUiState.Loading
        val result = try {
            if (query.isEmpty()) repository.list() else repository.search(query)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            MemoryManagementReadResult.Failed
        }
        mutableState.value = when (result) {
            is MemoryManagementReadResult.Ready -> MemoryManagementUiState.Ready(result.snapshot, query)
            MemoryManagementReadResult.Disabled,
            MemoryManagementReadResult.Unauthorized -> MemoryManagementUiState.Disabled
            MemoryManagementReadResult.Failed -> MemoryManagementUiState.Unavailable
        }
    }

    private suspend fun safeMutation(
        operation: suspend () -> MemoryManagementMutationResult,
    ): MemoryManagementMutationResult = try {
        operation()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        MemoryManagementMutationResult.Failed
    }
}

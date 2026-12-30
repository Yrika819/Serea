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
    val createdAtMs: Long?,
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

internal enum class MemoryManagementOperation {
    List,
    Search,
    Delete,
    Forget,
}

internal class MemoryManagementOwnerCapability internal constructor(
    internal val operation: MemoryManagementOperation,
    internal val opaqueToken: String,
) {
    init {
        require(
            opaqueToken.length in 1..128 && opaqueToken.all {
                it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._:-"
            },
        )
    }

    override fun toString() = "MemoryManagementOwnerCapability([REDACTED])"
}

internal sealed interface MemoryManagementOwnerAuthorization {
    data class Granted(val capability: MemoryManagementOwnerCapability) : MemoryManagementOwnerAuthorization
    data object Denied : MemoryManagementOwnerAuthorization
    data object Disabled : MemoryManagementOwnerAuthorization
    data object Failed : MemoryManagementOwnerAuthorization
}

/** Fresh host authentication is requested separately for every operation. */
internal fun interface MemoryManagementOwnerAuthPort {
    suspend fun authorize(operation: MemoryManagementOperation): MemoryManagementOwnerAuthorization
}

/** Native boundary that must consume the exact capability supplied by the Owner auth port. */
internal interface MemoryManagementCorePort {
    suspend fun list(capability: MemoryManagementOwnerCapability): MemoryManagementReadResult
    suspend fun search(
        capability: MemoryManagementOwnerCapability,
        query: String,
    ): MemoryManagementReadResult
    suspend fun delete(
        capability: MemoryManagementOwnerCapability,
        memoryId: String,
        expectedGeneration: Long,
    ): MemoryManagementMutationResult
    suspend fun forget(
        capability: MemoryManagementOwnerCapability,
        expectedGeneration: Long,
    ): MemoryManagementMutationResult
}

/** Adapter that ensures authorization happens before each native read or mutation. */
internal class AuthenticatedMemoryManagementRepository(
    private val ownerAuth: MemoryManagementOwnerAuthPort,
    private val core: MemoryManagementCorePort,
) : MemoryManagementRepository {
    override suspend fun list() = read(MemoryManagementOperation.List) { core.list(it) }

    override suspend fun search(query: String) = read(MemoryManagementOperation.Search) {
        core.search(it, query)
    }

    override suspend fun delete(memoryId: String, expectedGeneration: Long) =
        mutation(MemoryManagementOperation.Delete) { core.delete(it, memoryId, expectedGeneration) }

    override suspend fun forget(expectedGeneration: Long) =
        mutation(MemoryManagementOperation.Forget) { core.forget(it, expectedGeneration) }

    private suspend fun authorization(operation: MemoryManagementOperation) = try {
        ownerAuth.authorize(operation)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        MemoryManagementOwnerAuthorization.Failed
    }

    private suspend fun read(
        operation: MemoryManagementOperation,
        call: suspend (MemoryManagementOwnerCapability) -> MemoryManagementReadResult,
    ): MemoryManagementReadResult = when (val auth = authorization(operation)) {
        is MemoryManagementOwnerAuthorization.Granted -> if (auth.capability.operation != operation) {
            MemoryManagementReadResult.Unauthorized
        } else try {
            call(auth.capability)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            MemoryManagementReadResult.Failed
        }
        MemoryManagementOwnerAuthorization.Denied -> MemoryManagementReadResult.Unauthorized
        MemoryManagementOwnerAuthorization.Disabled -> MemoryManagementReadResult.Disabled
        MemoryManagementOwnerAuthorization.Failed -> MemoryManagementReadResult.Failed
    }

    private suspend fun mutation(
        operation: MemoryManagementOperation,
        call: suspend (MemoryManagementOwnerCapability) -> MemoryManagementMutationResult,
    ): MemoryManagementMutationResult = when (val auth = authorization(operation)) {
        is MemoryManagementOwnerAuthorization.Granted -> if (auth.capability.operation != operation) {
            MemoryManagementMutationResult.Unauthorized
        } else try {
            call(auth.capability)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            MemoryManagementMutationResult.Failed
        }
        MemoryManagementOwnerAuthorization.Denied -> MemoryManagementMutationResult.Unauthorized
        MemoryManagementOwnerAuthorization.Disabled -> MemoryManagementMutationResult.Disabled
        MemoryManagementOwnerAuthorization.Failed -> MemoryManagementMutationResult.Failed
    }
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

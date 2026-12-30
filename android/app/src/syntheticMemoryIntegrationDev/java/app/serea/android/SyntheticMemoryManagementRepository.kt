package app.serea.android

import uniffi.serea_android_bridge.SyntheticMemoryApiMutation
import uniffi.serea_android_bridge.SyntheticMemoryApiMutationKind
import uniffi.serea_android_bridge.SyntheticMemoryApiSnapshot
import uniffi.serea_android_bridge.syntheticMemoryApiDeleteFixture
import uniffi.serea_android_bridge.syntheticMemoryApiForgetFixture
import uniffi.serea_android_bridge.syntheticMemoryApiListFixture
import uniffi.serea_android_bridge.syntheticMemoryApiSearchFixture
import uniffi.serea_android_bridge.syntheticMemoryApiSeedFixture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Opt-in fixture authorization only. This is not device, biometric, or human Owner authentication. */
private const val SYNTHETIC_MEMORY_API_SEED_TOKEN = "gate-c-memory-api-seed-v1"

internal class SyntheticMemoryManagementRepository(
    private val coreHandle: ULong,
) : MemoryManagementRepository by AuthenticatedMemoryManagementRepository(
    ownerAuth = MemoryManagementOwnerAuthPort { operation ->
        when (operation) {
            MemoryManagementOperation.List,
            MemoryManagementOperation.Search,
            MemoryManagementOperation.Delete,
            MemoryManagementOperation.Forget -> MemoryManagementOwnerAuthorization.Granted(
                MemoryManagementOwnerCapability(
                    operation = operation,
                    opaqueToken = syntheticMemoryApiToken(operation),
                ),
            )
        }
    },
    core = SyntheticMemoryManagementCorePort(coreHandle),
)

private class SyntheticMemoryManagementCorePort(
    private val coreHandle: ULong,
) : MemoryManagementCorePort {
    override suspend fun list(capability: MemoryManagementOwnerCapability) = withContext(Dispatchers.IO) {
        syntheticMemoryApiListFixture(
            coreHandle,
            capability.tokenFor(MemoryManagementOperation.List),
        ).toReadResult()
    }

    override suspend fun search(
        capability: MemoryManagementOwnerCapability,
        query: String,
    ) = withContext(Dispatchers.IO) {
        syntheticMemoryApiSearchFixture(
            coreHandle,
            capability.tokenFor(MemoryManagementOperation.Search),
            query,
        ).toReadResult()
    }

    override suspend fun delete(
        capability: MemoryManagementOwnerCapability,
        memoryId: String,
        expectedGeneration: Long,
    ): MemoryManagementMutationResult = withContext(Dispatchers.IO) {
        syntheticMemoryApiDeleteFixture(
            coreHandle,
            capability.tokenFor(MemoryManagementOperation.Delete),
            memoryId,
            expectedGeneration.toULong(),
        ).toMemoryManagementResult()
    }

    override suspend fun forget(
        capability: MemoryManagementOwnerCapability,
        expectedGeneration: Long,
    ): MemoryManagementMutationResult = withContext(Dispatchers.IO) {
        syntheticMemoryApiForgetFixture(
            coreHandle,
            capability.tokenFor(MemoryManagementOperation.Forget),
            expectedGeneration.toULong(),
        ).toMemoryManagementResult()
    }
}

private fun SyntheticMemoryApiMutation.toMemoryManagementResult() = when (kind) {
    SyntheticMemoryApiMutationKind.APPLIED ->
        generation?.toLong()?.let { MemoryManagementMutationResult.Applied(it) }
            ?: MemoryManagementMutationResult.Failed
    SyntheticMemoryApiMutationKind.STALE -> MemoryManagementMutationResult.StaleGeneration
    SyntheticMemoryApiMutationKind.UNAUTHORIZED -> MemoryManagementMutationResult.Unauthorized
}

private fun SyntheticMemoryApiSnapshot.toReadResult() = MemoryManagementReadResult.Ready(
    MemoryManagementSnapshot(
        generation = generation.toLong(),
        records = records.map { record ->
            MemoryManagementRecord(
                memoryId = record.memoryId,
                summary = record.summary,
                kind = record.kind,
                classification = record.classification,
                createdAtMs = record.createdAtMs?.toLong(),
                expiresAtMs = record.expiresAtMs?.toLong(),
            )
        },
    ),
)

/** Synthetic-only seeding hook for the exact CI instrumentation test. */
private fun syntheticMemoryApiToken(operation: MemoryManagementOperation) = when (operation) {
    MemoryManagementOperation.List -> "gate-c-memory-api-list-v1"
    MemoryManagementOperation.Search -> "gate-c-memory-api-search-v1"
    MemoryManagementOperation.Delete -> "gate-c-memory-api-delete-v1"
    MemoryManagementOperation.Forget -> "gate-c-memory-api-forget-v1"
}

private fun MemoryManagementOwnerCapability.tokenFor(operation: MemoryManagementOperation): String {
    check(this.operation == operation)
    return opaqueToken
}

internal fun seedSyntheticMemoryManagementFixture(coreHandle: ULong): Long =
    syntheticMemoryApiSeedFixture(coreHandle, SYNTHETIC_MEMORY_API_SEED_TOKEN).toLong()

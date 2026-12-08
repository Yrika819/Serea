package app.serea.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRuntimeOutboxProcessorTest {
    private val row = MemoryRuntimeOutboxRow(
        operationId = "op-123",
        ownerBinding = "a".repeat(64),
        conversationId = "conversation-1",
        userMessageId = "user-1",
        assistantMessageId = "assistant-1",
        sourceGeneration = 7,
        contractVersion = 2,
        identityDigest = "b".repeat(64),
        lineageDigest = "c".repeat(64),
    )

    @Test fun ownerCapabilityPrecedesCoreAndOnlyExactReceiptAcknowledges() = runBlocking {
        val store = FakeStore(row)
        var calls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store = store,
            ownerAuthenticator = MemoryRuntimeOwnerAuthenticator { claimed ->
                MemoryRuntimeCapability.issue(claimed, expiresAtMs = 10_000, opaqueToken = "synthetic-grant")
            },
            core = MemoryRuntimeCorePort { claimed, capability ->
                calls++
                assertTrue(capability.isBoundTo(claimed, MemoryRuntimeClockSample(100, MemoryRuntimeClock.TEST_BOOT_IDENTITY, 100)))
                MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(claimed))
            },
            clock = MemoryRuntimeClock { 100 },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.ACKNOWLEDGED,
            processor.process("op-123", nowMs = 100, leaseToken = "lease-1", leaseUntilMs = 500),
        )
        assertEquals(1, calls)
        assertEquals("ACKNOWLEDGED", store.current?.state)
        assertNull(store.current?.leaseToken)
    }

    @Test fun missingOrMismatchedOwnerCapabilityNeverCallsCore() = runBlocking {
        val store = FakeStore(row)
        var calls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { null },
            MemoryRuntimeCorePort { _, _ -> calls++; MemoryRuntimeCoreResult.Denied },
            MemoryRuntimeClock { 100 },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.REVOKED,
            processor.process("op-123", 100, "lease-2", 500),
        )
        assertEquals(0, calls)
        assertEquals("REVOKED", store.current?.state)
    }

    @Test fun bootChangeDuringOwnerAuthenticationNeverDispatchesCore() = runBlocking {
        val store = FakeStore(row)
        val samples = mutableListOf(
            MemoryRuntimeClockSample(100, "boot-before", 100),
            MemoryRuntimeClockSample(101, "boot-after", 1),
        )
        val clock = object : MemoryRuntimeClock {
            override fun nowMs() = samples.first().wallTimeMs
            override fun sample() = samples.removeAt(0)
        }
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { MemoryRuntimeCapability.issue(it, 10_000, "boot-bound-grant") },
            MemoryRuntimeCorePort { _, _ -> coreCalls++; MemoryRuntimeCoreResult.Denied },
            clock,
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN,
            processor.process("op-123", 100, "boot-lease", 500),
        )
        assertEquals(0, coreCalls)
        assertEquals("CLAIMED", store.current?.state)
        assertEquals("boot-before", store.current?.leaseBootIdentity)
    }

    @Test fun roomDeletionAfterClaimBeforeCoreDispatchNeverInvokesCore() = runBlocking {
        val store = FakeStore(row)
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { claimed ->
                store.current = checkNotNull(store.current).copy(
                    state = "REVOKED",
                    leaseToken = null,
                    leaseUntilMs = null,
                    leaseBootIdentity = null,
                    leaseStartedElapsedMs = null,
                    leaseUntilElapsedMs = null,
                )
                MemoryRuntimeCapability.issue(claimed, 10_000, "synthetic-grant")
            },
            MemoryRuntimeCorePort { claimed, _ ->
                coreCalls++
                MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(claimed))
            },
            MemoryRuntimeClock { 100 },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.REVOKED,
            processor.process("op-123", 100, "lease-delete-race", 500),
        )
        assertEquals(0, coreCalls)
        assertEquals("REVOKED", store.current?.state)
    }

    @Test fun capabilityExpiredDuringOwnerAuthenticationNeverCallsCore() = runBlocking {
        val store = FakeStore(row)
        var now = 100L
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator {
                now = 200
                MemoryRuntimeCapability.issue(it, expiresAtMs = 150, opaqueToken = "expired-grant")
            },
            MemoryRuntimeCorePort { _, _ -> coreCalls++; MemoryRuntimeCoreResult.Denied },
            MemoryRuntimeClock { now },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN,
            processor.process("op-123", 100, "lease-expired", 500),
        )
        assertEquals(0, coreCalls)
        assertEquals("CLAIMED", store.current?.state)
    }

    @Test fun badReceiptLeavesTheClaimForOutcomeRecovery() = runBlocking {
        val store = FakeStore(row)
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { MemoryRuntimeCapability.issue(it, 10_000, "synthetic-grant") },
            MemoryRuntimeCorePort { claimed, _ ->
                MemoryRuntimeCoreResult.Applied(
                    MemoryRuntimeReceipt.forRow(claimed).copy(identityDigest = "d".repeat(64)),
                )
            },
            MemoryRuntimeClock { 100 },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN,
            processor.process("op-123", 100, "lease-bad-receipt", 500),
        )
        assertEquals("CLAIMED", store.current?.state)
        assertEquals("lease-bad-receipt", store.current?.leaseToken)
    }

    @Test fun staleLeaseCannotAcknowledgeOrRetryAndBadReceiptIsRejected() = runBlocking {
        val store = FakeStore(row, acceptLeaseMutation = false)
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { MemoryRuntimeCapability.issue(it, 10_000, "synthetic-grant") },
            MemoryRuntimeCorePort { claimed, _ -> MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(claimed).copy(identityDigest = "d".repeat(64))) },
            MemoryRuntimeClock { 100 },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN,
            processor.process("op-123", 100, "lease-3", 500),
        )
        assertEquals("CLAIMED", store.current?.state)
    }

    @Test fun leaseExpiryBeforeNativeCoreLeavesClaimForMonotonicRecovery() = runBlocking {
        val store = FakeStore(row)
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { MemoryRuntimeCapability.issue(it, 10_000, "synthetic-grant") },
            MemoryRuntimeCorePort { _, _ -> MemoryRuntimeCoreResult.LeaseExpired },
            MemoryRuntimeClock { 100 },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN,
            processor.process("op-123", 100, "lease-expired-at-core", 500),
        )
        assertEquals("CLAIMED", store.current?.state)
    }

    @Test fun elapsedRetryDeadlineDoesNotRevokePendingOperation() = runBlocking {
        val store = FakeStore(row)
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { MemoryRuntimeCapability.issue(it, 10_000, "synthetic-grant") },
            MemoryRuntimeCorePort { _, _ -> MemoryRuntimeCoreResult.RetryAt(99) },
            MemoryRuntimeClock { 100 },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN,
            processor.process("op-123", 100, "past-retry-deadline", 500),
        )
        assertEquals("CLAIMED", store.current?.state)
    }

    @Test fun retryableCoreOutcomeReleasesOnlyTheCurrentLease() = runBlocking {
        val store = FakeStore(row)
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { MemoryRuntimeCapability.issue(it, 10_000, "synthetic-grant") },
            MemoryRuntimeCorePort { _, _ -> MemoryRuntimeCoreResult.RetryAt(1_000) },
            MemoryRuntimeClock { 100 },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.RETRY_SCHEDULED,
            processor.process("op-123", 100, "lease-4", 500),
        )
        assertEquals("RETRY", store.current?.state)
        assertEquals(1_000L, store.current?.nextAttemptAtMs)
        assertNull(store.current?.leaseToken)
    }

    @Test fun invalidRowsAndUnavailableLeasesDoNotInvokeOwnerOrCorePorts() = runBlocking {
        val invalidStore = FakeStore(row.copy(identityDigest = "not-a-digest"))
        var authCalls = 0
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            invalidStore,
            MemoryRuntimeOwnerAuthenticator { authCalls++; null },
            MemoryRuntimeCorePort { _, _ -> coreCalls++; MemoryRuntimeCoreResult.Denied },
            MemoryRuntimeClock { 100 },
        )
        assertEquals(
            MemoryRuntimeProcessingOutcome.INVALID_ROW,
            processor.process("op-123", 100, "lease-5", 500),
        )
        assertEquals(0, authCalls)
        assertEquals(0, coreCalls)

        val busyStore = FakeStore(row, claimAvailable = false)
        assertEquals(
            MemoryRuntimeProcessingOutcome.NOT_CLAIMED,
            MemoryRuntimeOutboxProcessor(
                busyStore,
                MemoryRuntimeOwnerAuthenticator { authCalls++; null },
                MemoryRuntimeCorePort { _, _ -> coreCalls++; MemoryRuntimeCoreResult.Denied },
                MemoryRuntimeClock { 100 },
            ).process("op-123", 100, "lease-6", 500),
        )
        assertEquals(0, authCalls)
        assertEquals(0, coreCalls)
    }

    private class FakeStore(
        initial: MemoryRuntimeOutboxRow,
        private val claimAvailable: Boolean = true,
        private val acceptLeaseMutation: Boolean = true,
    ) : MemoryRuntimeOutboxStore {
        var current: MemoryRuntimeOutboxRow? = initial

        override suspend fun get(operationId: String) = current?.takeIf { it.operationId == operationId }
        override suspend fun pending(sample: MemoryRuntimeClockSample, limit: Int) = emptyList<MemoryRuntimeOutboxRow>()
        override suspend fun claim(
            operationId: String,
            sample: MemoryRuntimeClockSample,
            leaseToken: String,
            leaseUntilMs: Long,
            leaseStartedElapsedMs: Long,
            leaseUntilElapsedMs: Long,
        ): MemoryRuntimeOutboxRow? {
            val existing = current?.takeIf { it.operationId == operationId } ?: return null
            if (!claimAvailable || existing.state !in setOf("PENDING", "RETRY") || existing.nextAttemptAtMs > sample.wallTimeMs) return null
            return existing.copy(
                state = "CLAIMED", attempts = existing.attempts + 1, leaseToken = leaseToken,
                leaseUntilMs = leaseUntilMs, leaseBootIdentity = sample.bootIdentity,
                leaseStartedElapsedMs = leaseStartedElapsedMs,
                leaseUntilElapsedMs = leaseUntilElapsedMs,
            ).also { current = it }
        }
        override suspend fun acknowledge(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean {
            if (!acceptLeaseMutation || current?.leaseToken != leaseToken) return false
            current = row.copy(
                state = "ACKNOWLEDGED", leaseToken = null, leaseUntilMs = null,
                leaseBootIdentity = null, leaseStartedElapsedMs = null, leaseUntilElapsedMs = null,
            )
            return true
        }
        override suspend fun retry(row: MemoryRuntimeOutboxRow, leaseToken: String, nextAttemptAtMs: Long): Boolean {
            if (!acceptLeaseMutation || current?.leaseToken != leaseToken) return false
            current = row.copy(
                state = "RETRY", nextAttemptAtMs = nextAttemptAtMs, leaseToken = null,
                leaseUntilMs = null, leaseBootIdentity = null,
                leaseStartedElapsedMs = null, leaseUntilElapsedMs = null,
            )
            return true
        }
        override suspend fun revoke(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean {
            if (!acceptLeaseMutation || current?.leaseToken != leaseToken) return false
            current = row.copy(
                state = "REVOKED", leaseToken = null, leaseUntilMs = null,
                leaseBootIdentity = null, leaseStartedElapsedMs = null, leaseUntilElapsedMs = null,
            )
            return true
        }
    }
}

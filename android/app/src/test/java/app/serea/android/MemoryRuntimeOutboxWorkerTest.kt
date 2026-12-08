package app.serea.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRuntimeOutboxWorkerTest {
    @Test
    fun wallClockRollbackDoesNotPreventMonotonicLeaseRecovery() = runBlocking {
        val oldLease = row("op-wall-rollback").copy(
            state = "CLAIMED",
            attempts = 1,
            leaseToken = "old-lease",
            leaseUntilMs = 100_000,
            leaseBootIdentity = MemoryRuntimeClock.TEST_BOOT_IDENTITY,
            leaseStartedElapsedMs = 100,
            leaseUntilElapsedMs = 150,
        )
        val store = FakeStore(listOf(oldLease))
        val sample = MemoryRuntimeClockSample(10, MemoryRuntimeClock.TEST_BOOT_IDENTITY, 200)
        val clock = object : MemoryRuntimeClock {
            override fun nowMs() = sample.wallTimeMs
            override fun sample() = sample
        }
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { MemoryRuntimeCapability.issue(it, 10_000, "recovery-grant") },
            MemoryRuntimeCorePort { claimed, _ ->
                assertEquals(2, claimed.attempts)
                assertEquals("recovered-lease-0", claimed.leaseToken)
                coreCalls++
                MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(claimed))
            },
            clock,
        )
        val report = MemoryRuntimeOutboxWorker(store, processor, clock, 50, 1) { "recovered-lease-$it" }
            .processDue()

        assertEquals(listOf(MemoryRuntimeProcessingOutcome.ACKNOWLEDGED), report.outcomes)
        assertEquals(1, coreCalls)
        assertEquals("ACKNOWLEDGED", store.rows[oldLease.operationId]?.state)
    }

    @Test
    fun wallClockForwardJumpDoesNotExpireAStillLiveSameBootLease() = runBlocking {
        val claimed = row("op-wall-forward").copy(
            state = "CLAIMED",
            attempts = 1,
            leaseToken = "live-lease",
            leaseUntilMs = 150,
            leaseBootIdentity = MemoryRuntimeClock.TEST_BOOT_IDENTITY,
            leaseStartedElapsedMs = 100,
            leaseUntilElapsedMs = 200,
        )
        val store = FakeStore(listOf(claimed))
        val sample = MemoryRuntimeClockSample(1_000, MemoryRuntimeClock.TEST_BOOT_IDENTITY, 199)
        val clock = object : MemoryRuntimeClock {
            override fun nowMs() = sample.wallTimeMs
            override fun sample() = sample
        }
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { MemoryRuntimeCapability.issue(it, 10_000, "live-grant") },
            MemoryRuntimeCorePort { _, _ -> coreCalls++; MemoryRuntimeCoreResult.Denied },
            clock,
        )

        val report = MemoryRuntimeOutboxWorker(store, processor, clock, 50, 1).processDue()

        assertEquals(0, report.enumerated)
        assertTrue(report.outcomes.isEmpty())
        assertEquals(0, coreCalls)
        assertEquals("live-lease", store.rows[claimed.operationId]?.leaseToken)
    }

    @Test
    fun bootChangeReclaimsLeaseEvenWhenWallAndElapsedClocksReset() = runBlocking {
        val oldLease = row("op-boot-change").copy(
            state = "CLAIMED",
            attempts = 1,
            leaseToken = "old-boot-lease",
            leaseUntilMs = 100_000,
            leaseBootIdentity = "boot-before-restart",
            leaseStartedElapsedMs = 0,
            leaseUntilElapsedMs = 100_000,
        )
        val store = FakeStore(listOf(oldLease))
        val sample = MemoryRuntimeClockSample(1, "boot-after-restart", 1)
        val clock = object : MemoryRuntimeClock {
            override fun nowMs() = sample.wallTimeMs
            override fun sample() = sample
        }
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { MemoryRuntimeCapability.issue(it, 10_000, "new-boot-grant") },
            MemoryRuntimeCorePort { claimed, _ ->
                assertEquals(2, claimed.attempts)
                assertEquals("boot-after-restart", claimed.leaseBootIdentity)
                MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(claimed))
            },
            clock,
        )
        val report = MemoryRuntimeOutboxWorker(store, processor, clock, 50, 1) { "new-boot-lease-$it" }
            .processDue()

        assertEquals(listOf(MemoryRuntimeProcessingOutcome.ACKNOWLEDGED), report.outcomes)
        assertEquals("ACKNOWLEDGED", store.rows[oldLease.operationId]?.state)
    }

    @Test
    fun monotonicRegressionBeforeNativeDispatchLeavesLeaseForSafeRecovery() = runBlocking {
        val samples = mutableListOf(
            MemoryRuntimeClockSample(100, "boot-stable", 100),
            MemoryRuntimeClockSample(101, "boot-stable", 99),
        )
        val clock = object : MemoryRuntimeClock {
            override fun nowMs() = samples.first().wallTimeMs
            override fun sample() = samples.removeAt(0)
        }
        val store = FakeStore(listOf(row("op-monotonic-regression")))
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { MemoryRuntimeCapability.issue(it, 10_000, "regression-grant") },
            MemoryRuntimeCorePort { _, _ -> coreCalls++; MemoryRuntimeCoreResult.Denied },
            clock,
        )
        val report = MemoryRuntimeOutboxWorker(store, processor, clock, 500, 1) { "regression-lease-$it" }
            .processDue()

        assertEquals(listOf(MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN), report.outcomes)
        assertEquals(0, coreCalls)
        assertEquals("CLAIMED", store.rows["op-monotonic-regression"]?.state)
    }

    @Test
    fun invalidBootIdentityAndElapsedOverflowFailClosedBeforeStorageAccess() = runBlocking {
        var pendingCalls = 0
        val store = object : MemoryRuntimeOutboxStore {
            override suspend fun get(operationId: String) = null
            override suspend fun pending(sample: MemoryRuntimeClockSample, limit: Int): List<MemoryRuntimeOutboxRow> {
                pendingCalls++
                return emptyList()
            }
            override suspend fun claim(
                operationId: String,
                sample: MemoryRuntimeClockSample,
                leaseToken: String,
                leaseUntilMs: Long,
                leaseStartedElapsedMs: Long,
                leaseUntilElapsedMs: Long,
            ): MemoryRuntimeOutboxRow? = null
            override suspend fun acknowledge(row: MemoryRuntimeOutboxRow, leaseToken: String) = false
            override suspend fun retry(row: MemoryRuntimeOutboxRow, leaseToken: String, nextAttemptAtMs: Long) = false
            override suspend fun revoke(row: MemoryRuntimeOutboxRow, leaseToken: String) = false
        }
        val processor = MemoryRuntimeOutboxProcessor(
            store,
            MemoryRuntimeOwnerAuthenticator { null },
            MemoryRuntimeCorePort { _, _ -> MemoryRuntimeCoreResult.Denied },
            MemoryRuntimeClock { 1 },
        )
        val invalidBootClock = object : MemoryRuntimeClock {
            override fun nowMs() = 1L
            override fun sample() = MemoryRuntimeClockSample(1, null, 1)
        }
        val invalidBoot = MemoryRuntimeOutboxWorker(store, processor, invalidBootClock, 10, 1).processDue()
        val overflowClock = object : MemoryRuntimeClock {
            override fun nowMs() = Long.MAX_VALUE
            override fun sample() = MemoryRuntimeClockSample(
                Long.MAX_VALUE, "boot-overflow", Long.MAX_VALUE,
            )
        }
        val overflow = MemoryRuntimeOutboxWorker(store, processor, overflowClock, 1, 1).processDue()

        assertTrue(invalidBoot.invalidClock)
        assertTrue(overflow.invalidClock)
        assertEquals(0, pendingCalls)
    }
    @Test
    fun workerProcessesOnlyBoundedDueRowsThroughTheAuthorizedProcessor() = runBlocking {
        val dueRows = listOf(row("op-1"), row("op-2"), row("op-future", nextAttemptAtMs = 1_000))
        val store = FakeStore(dueRows)
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store = store,
            ownerAuthenticator = MemoryRuntimeOwnerAuthenticator { claimed ->
                MemoryRuntimeCapability.issue(claimed, expiresAtMs = 10_000, opaqueToken = "synthetic-grant")
            },
            core = MemoryRuntimeCorePort { claimed, capability ->
                val sample = MemoryRuntimeClockSample(100, MemoryRuntimeClock.TEST_BOOT_IDENTITY, 100)
                assertTrue(capability.isBoundTo(claimed, sample))
                assertEquals("synthetic-grant", capability.consumeForCore(claimed, sample))
                assertEquals(null, capability.consumeForCore(claimed, sample))
                coreCalls++
                MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(claimed))
            },
            clock = MemoryRuntimeClock { 100 },
        )
        val worker = MemoryRuntimeOutboxWorker(
            store = store,
            processor = processor,
            clock = MemoryRuntimeClock { 100 },
            leaseDurationMs = 500,
            maxBatchSize = 2,
            leaseTokenFactory = { index -> "worker-lease-$index" },
        )

        val report = worker.processDue()
        assertEquals(2, report.enumerated)
        assertEquals(
            listOf(
                MemoryRuntimeProcessingOutcome.ACKNOWLEDGED,
                MemoryRuntimeProcessingOutcome.ACKNOWLEDGED,
            ),
            report.outcomes,
        )
        assertTrue(!report.discoveryFailed && !report.invalidClock)
        assertEquals(2, coreCalls)
        assertEquals("ACKNOWLEDGED", store.rows["op-1"]?.state)
        assertEquals("ACKNOWLEDGED", store.rows["op-2"]?.state)
        assertEquals("PENDING", store.rows["op-future"]?.state)
    }

    @Test
    fun duplicateSchedulerDeliveryDuringCoreDispatchDoesNotApplyTwice() = runBlocking {
        val store = FakeStore(listOf(row("op-duplicate")))
        val coreStarted = CompletableDeferred<Unit>()
        val allowCoreToFinish = CompletableDeferred<Unit>()
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store = store,
            ownerAuthenticator = MemoryRuntimeOwnerAuthenticator { claimed ->
                MemoryRuntimeCapability.issue(claimed, expiresAtMs = 10_000, opaqueToken = "synthetic-grant")
            },
            core = MemoryRuntimeCorePort { claimed, _ ->
                coreCalls++
                coreStarted.complete(Unit)
                allowCoreToFinish.await()
                MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(claimed))
            },
            clock = MemoryRuntimeClock { 100 },
        )
        val worker = MemoryRuntimeOutboxWorker(
            store = store,
            processor = processor,
            clock = MemoryRuntimeClock { 100 },
            leaseDurationMs = 500,
            maxBatchSize = 1,
            leaseTokenFactory = { "duplicate-lease-$it" },
        )

        val firstDelivery = async { worker.processDue() }
        coreStarted.await()
        val duplicateDelivery = worker.processDue()
        allowCoreToFinish.complete(Unit)
        val firstReport = firstDelivery.await()

        assertEquals(1, firstReport.enumerated)
        assertEquals(listOf(MemoryRuntimeProcessingOutcome.ACKNOWLEDGED), firstReport.outcomes)
        assertEquals(0, duplicateDelivery.enumerated)
        assertTrue(duplicateDelivery.outcomes.isEmpty())
        assertEquals(1, coreCalls)
        assertEquals("ACKNOWLEDGED", store.rows["op-duplicate"]?.state)
    }

    private fun row(operationId: String, nextAttemptAtMs: Long = 0) = MemoryRuntimeOutboxRow(
        operationId = operationId,
        ownerBinding = "a".repeat(64),
        conversationId = "conversation-1",
        userMessageId = "user-$operationId",
        assistantMessageId = "assistant-$operationId",
        sourceGeneration = 1,
        contractVersion = 1,
        identityDigest = "b".repeat(64),
        lineageDigest = "c".repeat(64),
        nextAttemptAtMs = nextAttemptAtMs,
    )

    private class FakeStore(initial: List<MemoryRuntimeOutboxRow>) : MemoryRuntimeOutboxStore {
        val rows = initial.associateByTo(mutableMapOf()) { it.operationId }

        override suspend fun get(operationId: String) = rows[operationId]

        override suspend fun pending(sample: MemoryRuntimeClockSample, limit: Int) = rows.values
            .filter { (it.state in setOf("PENDING", "RETRY") && it.nextAttemptAtMs <= sample.wallTimeMs) ||
                (it.state == "CLAIMED" && (it.leaseBootIdentity != sample.bootIdentity ||
                    it.leaseUntilElapsedMs == null || it.leaseUntilElapsedMs <= sample.elapsedRealtimeMs)) }
            .sortedBy { it.nextAttemptAtMs }
            .take(limit)

        override suspend fun claim(
            operationId: String,
            sample: MemoryRuntimeClockSample,
            leaseToken: String,
            leaseUntilMs: Long,
            leaseStartedElapsedMs: Long,
            leaseUntilElapsedMs: Long,
        ): MemoryRuntimeOutboxRow? {
            val row = rows[operationId] ?: return null
            val pendingDue = row.state in setOf("PENDING", "RETRY") && row.nextAttemptAtMs <= sample.wallTimeMs
            val leaseExpired = row.state == "CLAIMED" && (row.leaseBootIdentity != sample.bootIdentity ||
                row.leaseUntilElapsedMs == null || row.leaseUntilElapsedMs <= sample.elapsedRealtimeMs)
            if (!pendingDue && !leaseExpired) return null
            return row.copy(
                state = "CLAIMED",
                attempts = row.attempts + 1,
                leaseToken = leaseToken,
                leaseUntilMs = leaseUntilMs,
                leaseBootIdentity = sample.bootIdentity,
                leaseStartedElapsedMs = leaseStartedElapsedMs,
                leaseUntilElapsedMs = leaseUntilElapsedMs,
            ).also { rows[operationId] = it }
        }

        override suspend fun acknowledge(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean {
            if (rows[row.operationId]?.leaseToken != leaseToken) return false
            rows[row.operationId] = row.copy(
                state = "ACKNOWLEDGED", leaseToken = null, leaseUntilMs = null,
                leaseBootIdentity = null, leaseStartedElapsedMs = null, leaseUntilElapsedMs = null,
            )
            return true
        }

        override suspend fun retry(
            row: MemoryRuntimeOutboxRow,
            leaseToken: String,
            nextAttemptAtMs: Long,
        ): Boolean {
            if (rows[row.operationId]?.leaseToken != leaseToken) return false
            rows[row.operationId] = row.copy(
                state = "RETRY",
                nextAttemptAtMs = nextAttemptAtMs,
                leaseToken = null,
                leaseUntilMs = null,
                leaseBootIdentity = null,
                leaseStartedElapsedMs = null,
                leaseUntilElapsedMs = null,
            )
            return true
        }

        override suspend fun revoke(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean {
            if (rows[row.operationId]?.leaseToken != leaseToken) return false
            rows[row.operationId] = row.copy(
                state = "REVOKED", leaseToken = null, leaseUntilMs = null,
                leaseBootIdentity = null, leaseStartedElapsedMs = null, leaseUntilElapsedMs = null,
            )
            return true
        }
    }
}

package app.serea.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRuntimeOutboxWorkerTest {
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
                assertTrue(capability.isBoundTo(claimed, nowMs = 100))
                assertEquals("synthetic-grant", capability.consumeForCore(claimed, nowMs = 100))
                assertEquals(null, capability.consumeForCore(claimed, nowMs = 100))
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

        override suspend fun pending(nowMs: Long, limit: Int) = rows.values
            .filter { (it.state in setOf("PENDING", "RETRY") && it.nextAttemptAtMs <= nowMs) ||
                (it.state == "CLAIMED" && it.leaseUntilMs?.let { until -> until <= nowMs } == true) }
            .sortedBy { it.nextAttemptAtMs }
            .take(limit)

        override suspend fun claim(
            operationId: String,
            nowMs: Long,
            leaseToken: String,
            leaseUntilMs: Long,
        ): MemoryRuntimeOutboxRow? {
            val row = rows[operationId] ?: return null
            if (row.state !in setOf("PENDING", "RETRY") || row.nextAttemptAtMs > nowMs) return null
            return row.copy(
                state = "CLAIMED",
                attempts = row.attempts + 1,
                leaseToken = leaseToken,
                leaseUntilMs = leaseUntilMs,
            ).also { rows[operationId] = it }
        }

        override suspend fun acknowledge(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean {
            if (rows[row.operationId]?.leaseToken != leaseToken) return false
            rows[row.operationId] = row.copy(state = "ACKNOWLEDGED", leaseToken = null, leaseUntilMs = null)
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
            )
            return true
        }

        override suspend fun revoke(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean {
            if (rows[row.operationId]?.leaseToken != leaseToken) return false
            rows[row.operationId] = row.copy(state = "REVOKED", leaseToken = null, leaseUntilMs = null)
            return true
        }
    }
}

package app.serea.android

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MemoryRuntimeOutboxTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var database: SereaHistoryDatabase? = null
    private var databaseName: String? = null

    @After fun cleanup() {
        database?.close()
        database = null
        databaseName?.let(context::deleteDatabase)
        databaseName = null
    }

    private fun open(name: String = "serea-memory-runtime-${UUID.randomUUID()}.db") =
        Room.databaseBuilder(context, SereaHistoryDatabase::class.java, name)
            .addMigrations(SereaHistoryDatabase.MIGRATION_10_11, SereaHistoryDatabase.MIGRATION_11_12, SereaHistoryDatabase.MIGRATION_12_13)
            .build().also {
                database = it
                databaseName = name
            }

    private fun row(operationId: String = "memory-op-${"a".repeat(32)}") =
        MemoryRuntimeOutboxRow(
            operationId = operationId,
            ownerBinding = "b".repeat(64),
            conversationId = "conversation-alpha",
            userMessageId = "user-message-alpha",
            assistantMessageId = "assistant-message-alpha",
            sourceGeneration = 8,
            contractVersion = 1,
            identityDigest = "c".repeat(64),
            lineageDigest = "d".repeat(64),
        )

    @Test fun outboxIsContentFreeIdempotentLeasedAndReceiptFenced() = runBlocking {
        val dao = open().historyDao()
        val row = row().copy(nextAttemptAtMs = 50)
        assertTrue(dao.enqueueMemoryRuntimeOperation(row))
        assertTrue(dao.enqueueMemoryRuntimeOperation(row))
        assertFalse(dao.enqueueMemoryRuntimeOperation(row.copy(userMessageId = "different-message")))
        assertFalse(row.toString().contains("conversation-alpha"))

        assertNull(dao.claimMemoryRuntimeOperation(row.operationId, nowMs = 10, leaseToken = "lease-A", leaseUntilMs = 100))
        val claimed = dao.claimMemoryRuntimeOperation(row.operationId, nowMs = 50, leaseToken = "lease-A", leaseUntilMs = 100)
        assertNotNull(claimed)
        assertEquals("CLAIMED", claimed?.state)
        assertTrue(checkNotNull(claimed).isValid())
        assertFalse(dao.acknowledgeMemoryRuntimeOperation(
            row.operationId, "wrong-lease", row.identityDigest, row.lineageDigest,
            row.sourceGeneration, row.coreOwnerGeneration, row.contractVersion,
        ))
        assertFalse(dao.acknowledgeMemoryRuntimeOperation(
            row.operationId, "lease-A", "e".repeat(64), row.lineageDigest,
            row.sourceGeneration, row.coreOwnerGeneration, row.contractVersion,
        ))
        assertFalse(dao.acknowledgeMemoryRuntimeOperation(
            row.operationId, "lease-A", row.identityDigest, row.lineageDigest,
            row.sourceGeneration, row.coreOwnerGeneration + 1, row.contractVersion,
        ))
        assertTrue(dao.acknowledgeMemoryRuntimeOperation(
            row.operationId, "lease-A", row.identityDigest, row.lineageDigest,
            row.sourceGeneration, row.coreOwnerGeneration, row.contractVersion,
        ))
        assertEquals("ACKNOWLEDGED", dao.memoryRuntimeOperation(row.operationId)?.state)
    }

    @Test fun conversationDeletionAdvancesRuntimeFenceAndRevokesQueuedTurn() = runBlocking {
        val dao = open().historyDao()
        dao.createConversation(ConversationRow("conversation-alpha", "encrypted-title", 1, 1, "demo-local"))
        dao.putMessage(
            MessageRow(
                id = "user-message-alpha",
                conversationId = "conversation-alpha",
                role = "USER",
                encryptedBody = "encrypted-user-message",
                classification = "PERSONAL",
                createdAt = 1,
                status = "PENDING",
            ),
        )
        val operation = row().copy(
            sourceGeneration = 1,
            conversationId = "conversation-alpha",
            userMessageId = "user-message-alpha",
            assistantMessageId = "assistant-message-alpha",
        )
        dao.completePendingTurn(
            "user-message-alpha",
            MessageRow(
                id = "assistant-message-alpha",
                conversationId = "conversation-alpha",
                role = "ASSISTANT",
                encryptedBody = "encrypted-assistant-message",
                classification = "PERSONAL",
                createdAt = 2,
                status = "COMPLETED",
            ),
            memoryRuntimeOperation = operation,
        )
        dao.deleteConversationAndMessages("conversation-alpha", at = 3)

        val fence = checkNotNull(dao.memoryRuntimeGeneration("conversation-alpha"))
        assertEquals(2, fence.sourceGeneration)
        assertEquals(2, fence.revokedBeforeGeneration)
        assertEquals("REVOKED", dao.memoryRuntimeOperation(operation.operationId)?.state)
        assertNull(dao.claimMemoryRuntimeOperation(operation.operationId, 10, "lease-after-delete", 20))
        assertEquals(3L, dao.nextMemoryRuntimeSourceGeneration("conversation-alpha"))
    }

    @Test fun completePendingTurnEnqueuesMemoryOperationAtomically() = runBlocking {
        val dao = open().historyDao()
        dao.createConversation(ConversationRow("conversation-alpha", "encrypted-title", 1, 1, "demo-local"))
        dao.putMessage(
            MessageRow(
                id = "user-message-alpha",
                conversationId = "conversation-alpha",
                role = "USER",
                encryptedBody = "encrypted-user-message",
                classification = "PERSONAL",
                createdAt = 1,
                status = "PENDING",
            ),
        )
        val operation = row().copy(sourceGeneration = 1)
        val assistant = MessageRow(
            id = "assistant-message-alpha",
            conversationId = "conversation-alpha",
            role = "ASSISTANT",
            encryptedBody = "encrypted-assistant-message",
            classification = "PERSONAL",
            createdAt = 2,
            status = "COMPLETED",
        )

        dao.completePendingTurn("user-message-alpha", assistant, memoryRuntimeOperation = operation)

        assertEquals("COMPLETED", dao.messageStatus("user-message-alpha", "conversation-alpha"))
        assertEquals(assistant, dao.message("assistant-message-alpha"))
        assertEquals(operation, dao.memoryRuntimeOperation(operation.operationId))
        assertEquals(
            MemoryRuntimeGenerationRow("conversation-alpha", sourceGeneration = 1, revokedBeforeGeneration = 0),
            dao.memoryRuntimeGeneration("conversation-alpha"),
        )
        assertEquals(2L, dao.nextMemoryRuntimeSourceGeneration("conversation-alpha"))
        assertFalse(checkNotNull(dao.memoryRuntimeOperation(operation.operationId)).toString().contains("encrypted-assistant-message"))

        val secondOperation = operation.copy(
            operationId = "memory-op-${"d".repeat(32)}",
            userMessageId = "user-message-beta",
            assistantMessageId = "assistant-message-beta",
            sourceGeneration = 2,
        )
        dao.putMessage(
            MessageRow(
                id = "user-message-beta",
                conversationId = "conversation-alpha",
                role = "USER",
                encryptedBody = "encrypted-second-user-message",
                classification = "PERSONAL",
                createdAt = 3,
                status = "PENDING",
            ),
        )
        dao.completePendingTurn(
            "user-message-beta",
            assistant.copy(
                id = "assistant-message-beta",
                encryptedBody = "encrypted-second-assistant-message",
                createdAt = 4,
            ),
            memoryRuntimeOperation = secondOperation,
        )
        assertEquals(2L, dao.memoryRuntimeGeneration("conversation-alpha")?.sourceGeneration)
        assertEquals("PENDING", dao.memoryRuntimeOperation(operation.operationId)?.state)
        assertEquals(secondOperation, dao.memoryRuntimeOperation(secondOperation.operationId))
    }

    @Test fun invalidOutboxIdentityRollsBackBothTurnAndOperation() = runBlocking {
        val dao = open().historyDao()
        dao.createConversation(ConversationRow("conversation-alpha", "encrypted-title", 1, 1, "demo-local"))
        dao.putMessage(
            MessageRow(
                id = "user-message-alpha",
                conversationId = "conversation-alpha",
                role = "USER",
                encryptedBody = "encrypted-user-message",
                classification = "PERSONAL",
                createdAt = 1,
                status = "PENDING",
            ),
        )
        val operation = row().copy(sourceGeneration = 1, assistantMessageId = "mismatched-assistant")
        val assistant = MessageRow(
            id = "assistant-message-alpha",
            conversationId = "conversation-alpha",
            role = "ASSISTANT",
            encryptedBody = "encrypted-assistant-message",
            classification = "PERSONAL",
            createdAt = 2,
            status = "COMPLETED",
        )

        assertTrue(runCatching {
            dao.completePendingTurn("user-message-alpha", assistant, memoryRuntimeOperation = operation)
        }.isFailure)
        assertEquals("PENDING", dao.messageStatus("user-message-alpha", "conversation-alpha"))
        assertNull(dao.message("assistant-message-alpha"))
        assertNull(dao.memoryRuntimeOperation(operation.operationId))
    }

    @Test fun processorAcknowledgesRoomBackedCoreReceipt() = runBlocking {
        val dao = open().historyDao()
        val row = row().copy(nextAttemptAtMs = 50)
        assertTrue(dao.enqueueMemoryRuntimeOperation(row))
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store = RoomMemoryRuntimeOutboxStore(dao),
            ownerAuthenticator = MemoryRuntimeOwnerAuthenticator { claimed ->
                MemoryRuntimeCapability.issue(claimed, expiresAtMs = 100, opaqueToken = "test-owner-grant")
            },
            core = MemoryRuntimeCorePort { claimed, _ ->
                coreCalls++
                MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(claimed))
            },
            clock = MemoryRuntimeClock { 50 },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.ACKNOWLEDGED,
            processor.process(row.operationId, 50, "processor-lease", 100),
        )
        assertEquals(1, coreCalls)
        assertEquals("ACKNOWLEDGED", dao.memoryRuntimeOperation(row.operationId)?.state)
    }

    @Test fun retriesReleaseOnlyTheCurrentLeaseAndReclaimAtTheDurableDeadline() = runBlocking {
        val dao = open().historyDao()
        val row = row()
        assertTrue(dao.enqueueMemoryRuntimeOperation(row))
        assertNotNull(dao.claimMemoryRuntimeOperation(row.operationId, 0, "lease-A", 100))
        assertFalse(dao.retryMemoryRuntimeOperation(row.operationId, "wrong-lease", 200))
        assertTrue(dao.retryMemoryRuntimeOperation(row.operationId, "lease-A", 200))
        assertNull(dao.claimMemoryRuntimeOperation(row.operationId, 199, "lease-B", 300))
        val reclaimed = dao.claimMemoryRuntimeOperation(row.operationId, 200, "lease-B", 300)
        assertEquals("CLAIMED", reclaimed?.state)
        assertEquals(2, reclaimed?.attempts)
    }

    @Test fun workerDiscoversDueRowsWithLeaseAndGenerationFences() = runBlocking {
        val dao = open().historyDao()
        dao.putMemoryRuntimeGeneration(MemoryRuntimeGenerationRow("conversation-alpha", 2, 2))
        val due = row("memory-op-${"a".repeat(32)}").copy(sourceGeneration = 2)
        val expiredLease = row("memory-op-${"b".repeat(32)}").copy(sourceGeneration = 2)
        val future = row("memory-op-${"c".repeat(32)}").copy(sourceGeneration = 2, nextAttemptAtMs = 11)
        val revoked = row("memory-op-${"d".repeat(32)}").copy(sourceGeneration = 1)
        assertTrue(dao.enqueueMemoryRuntimeOperation(due))
        assertTrue(dao.enqueueMemoryRuntimeOperation(expiredLease))
        assertTrue(dao.enqueueMemoryRuntimeOperation(future))
        assertTrue(dao.enqueueMemoryRuntimeOperation(revoked))
        assertNotNull(dao.claimMemoryRuntimeOperation(expiredLease.operationId, 0, "expired-worker-lease", 5))

        val dueRows = dao.dueMemoryRuntimeOperations(nowMs = 10, limit = 2)
        assertEquals(setOf(due.operationId, expiredLease.operationId), dueRows.map { it.operationId }.toSet())
        assertFalse(dueRows.any { it.operationId == future.operationId || it.operationId == revoked.operationId })

        var coreCalls = 0
        val store = RoomMemoryRuntimeOutboxStore(dao)
        val processor = MemoryRuntimeOutboxProcessor(
            store = store,
            ownerAuthenticator = MemoryRuntimeOwnerAuthenticator { claimed ->
                MemoryRuntimeCapability.issue(claimed, expiresAtMs = 100, opaqueToken = "synthetic-worker-grant")
            },
            core = MemoryRuntimeCorePort { claimed, capability ->
                assertEquals("synthetic-worker-grant", capability.consumeForCore(claimed, 10))
                coreCalls++
                MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(claimed))
            },
            clock = MemoryRuntimeClock { 10 },
        )
        val worker = MemoryRuntimeOutboxWorker(
            store = store,
            processor = processor,
            clock = MemoryRuntimeClock { 10 },
            leaseDurationMs = 50,
            maxBatchSize = 2,
            leaseTokenFactory = { "due-worker-lease-$it" },
        )

        val report = worker.processDue()
        assertEquals(2, report.enumerated)
        assertEquals(2, coreCalls)
        assertEquals(2, report.outcomes.count { it == MemoryRuntimeProcessingOutcome.ACKNOWLEDGED })
        assertEquals("ACKNOWLEDGED", dao.memoryRuntimeOperation(due.operationId)?.state)
        assertEquals("ACKNOWLEDGED", dao.memoryRuntimeOperation(expiredLease.operationId)?.state)
        assertEquals("PENDING", dao.memoryRuntimeOperation(future.operationId)?.state)
        assertEquals("PENDING", dao.memoryRuntimeOperation(revoked.operationId)?.state)
    }

    @Test fun contentFreeOutboxSurvivesRoomCloseAndFreshOpen() = runBlocking {
        val name = "serea-memory-runtime-${UUID.randomUUID()}.db"
        val first = open(name)
        val row = row("memory-op-${"e".repeat(32)}")
        assertTrue(first.historyDao().enqueueMemoryRuntimeOperation(row))
        first.close()
        database = null

        val reopened = open(name)
        val found = reopened.historyDao().memoryRuntimeOperation(row.operationId)
        assertEquals(row, found)
        assertFalse(found.toString().contains("Synthetic personal Memory body"))
        val columns = reopened.openHelper.readableDatabase.query("PRAGMA table_info(memory_runtime_outbox)")
        val columnNames = buildSet {
            while (columns.moveToNext()) add(columns.getString(columns.getColumnIndexOrThrow("name")))
        }
        columns.close()
        assertFalse(columnNames.any { it.contains("body", ignoreCase = true) || it.contains("content", ignoreCase = true) })
        assertFalse(columnNames.contains("ownerId"))
    }

    @Test fun ownerGenerationRevokesPendingAndClaimedOperations() = runBlocking {
        val dao = open().historyDao()
        val first = row("memory-op-${"1".repeat(32)}")
        val second = row("memory-op-${"2".repeat(32)}")
        assertTrue(dao.enqueueMemoryRuntimeOperation(first))
        assertTrue(dao.enqueueMemoryRuntimeOperation(second))
        assertNotNull(dao.claimMemoryRuntimeOperation(second.operationId, 0, "active-lease", 1000))
        assertEquals(2, dao.revokeMemoryRuntimeOperations(first.ownerBinding, revokedBeforeGeneration = 9))
        assertEquals("REVOKED", dao.memoryRuntimeOperation(first.operationId)?.state)
        assertEquals("REVOKED", dao.memoryRuntimeOperation(second.operationId)?.state)
    }
}

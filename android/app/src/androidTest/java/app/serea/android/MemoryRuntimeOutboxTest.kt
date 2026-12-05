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
            .addMigrations(SereaHistoryDatabase.MIGRATION_10_11)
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
            row.sourceGeneration, row.contractVersion,
        ))
        assertFalse(dao.acknowledgeMemoryRuntimeOperation(
            row.operationId, "lease-A", "e".repeat(64), row.lineageDigest,
            row.sourceGeneration, row.contractVersion,
        ))
        assertTrue(dao.acknowledgeMemoryRuntimeOperation(
            row.operationId, "lease-A", row.identityDigest, row.lineageDigest,
            row.sourceGeneration, row.contractVersion,
        ))
        assertEquals("ACKNOWLEDGED", dao.memoryRuntimeOperation(row.operationId)?.state)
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
        val operation = row()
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
        assertFalse(checkNotNull(dao.memoryRuntimeOperation(operation.operationId)).toString().contains("encrypted-assistant-message"))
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
        val operation = row().copy(assistantMessageId = "mismatched-assistant")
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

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
            .addMigrations(SereaHistoryDatabase.MIGRATION_10_11, SereaHistoryDatabase.MIGRATION_11_12, SereaHistoryDatabase.MIGRATION_12_13, SereaHistoryDatabase.MIGRATION_13_14, SereaHistoryDatabase.MIGRATION_14_15)
            .build().also {
                database = it
                databaseName = name
            }

    private class SimulatedProcessDeathAtRoomAcknowledgement : RuntimeException()

    private suspend fun HistoryDao.claimForTest(
        operationId: String,
        nowMs: Long,
        leaseToken: String,
        leaseUntilMs: Long,
        bootIdentity: String = MemoryRuntimeClock.TEST_BOOT_IDENTITY,
        elapsedRealtimeMs: Long = nowMs,
        leaseUntilElapsedMs: Long = leaseUntilMs,
    ) = claimMemoryRuntimeOperation(
        operationId, nowMs, bootIdentity, elapsedRealtimeMs, leaseToken, leaseUntilMs,
        elapsedRealtimeMs, leaseUntilElapsedMs,
    )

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

        assertNull(dao.claimForTest(row.operationId, nowMs = 10, leaseToken = "lease-A", leaseUntilMs = 100))
        val claimed = dao.claimForTest(row.operationId, nowMs = 50, leaseToken = "lease-A", leaseUntilMs = 100)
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
        assertNull(dao.claimForTest(operation.operationId, 10, "lease-after-delete", 20))
        assertEquals(3L, dao.nextMemoryRuntimeSourceGeneration("conversation-alpha"))
    }

    @Test fun roomDeletionDuringAuthorizationRevokesClaimBeforeCoreDispatch() = runBlocking {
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

        val store = RoomMemoryRuntimeOutboxStore(dao)
        var coreCalls = 0
        val processor = MemoryRuntimeOutboxProcessor(
            store = store,
            ownerAuthenticator = MemoryRuntimeOwnerAuthenticator { claimed ->
                assertNotNull(dao.beginMemoryRuntimeConversationDeletion("conversation-alpha", requestedAtMs = 3))
                MemoryRuntimeCapability.issue(claimed, expiresAtMs = 10_000, opaqueToken = "synthetic-grant")
            },
            core = MemoryRuntimeCorePort { claimed, _ ->
                coreCalls++
                MemoryRuntimeCoreResult.Applied(MemoryRuntimeReceipt.forRow(claimed))
            },
            clock = MemoryRuntimeClock { 10 },
        )

        assertEquals(
            MemoryRuntimeProcessingOutcome.REVOKED,
            processor.process(operation.operationId, 10, "lease-delete-race", 100),
        )
        assertEquals(0, coreCalls)
        assertEquals("REVOKED", dao.memoryRuntimeOperation(operation.operationId)?.state)
        assertEquals("PENDING", dao.pendingMemoryRuntimeDeletion("conversation-alpha")?.state)
    }

    @Test fun formalSourceDeletionIsDurableIdempotentAndRevokesBeforeCompletion() = runBlocking {
        val name = "serea-memory-runtime-delete-${UUID.randomUUID()}.db"
        var dao = open(name).historyDao()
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

        val pending = checkNotNull(dao.beginMemoryRuntimeConversationDeletion("conversation-alpha", requestedAtMs = 3))
        assertTrue(pending.isValid())
        assertEquals("PENDING", pending.state)
        assertEquals(1, pending.sourceGeneration)
        assertEquals(2, pending.tombstoneGeneration)
        assertFalse(pending.operationId.contains("conversation-alpha"))
        assertEquals(pending, dao.beginMemoryRuntimeDeletion("conversation-alpha", requestedAtMs = 4))
        assertEquals(listOf(pending), dao.pendingMemoryRuntimeDeletions())
        assertEquals(
            MemoryRuntimeGenerationRow("conversation-alpha", sourceGeneration = 2, revokedBeforeGeneration = 2),
            dao.memoryRuntimeGeneration("conversation-alpha"),
        )
        assertEquals("REVOKED", dao.memoryRuntimeOperation(operation.operationId)?.state)
        assertEquals(3L, dao.conversationIncludingDeleted("conversation-alpha")?.deletedAt)
        assertTrue(dao.messages("conversation-alpha").isEmpty())
        assertNull(dao.claimForTest(operation.operationId, 10, "lease-after-delete", 20))

        database?.close()
        database = null
        dao = open(name).historyDao()
        val reopenedPending = checkNotNull(dao.pendingMemoryRuntimeDeletion("conversation-alpha"))
        assertEquals(pending, reopenedPending)
        assertFalse(dao.completeMemoryRuntimeDeletion(reopenedPending, nativeOwnerGeneration = 0, completedAtMs = 5))
        assertTrue(dao.completeMemoryRuntimeDeletion(reopenedPending, nativeOwnerGeneration = 2, completedAtMs = 5))
        assertTrue(dao.completeMemoryRuntimeDeletion(reopenedPending, nativeOwnerGeneration = 2, completedAtMs = 6))
        assertTrue(dao.pendingMemoryRuntimeDeletions().isEmpty())
        assertEquals("COMPLETE", dao.memoryRuntimeDeletion(pending.operationId)?.state)
        assertEquals(2L, dao.memoryRuntimeDeletion(pending.operationId)?.nativeOwnerGeneration)
        val repeated = checkNotNull(dao.beginMemoryRuntimeConversationDeletion("conversation-alpha", requestedAtMs = 7))
        assertEquals(pending.operationId, repeated.operationId)
        assertEquals("COMPLETE", repeated.state)
        assertEquals(3L, dao.nextMemoryRuntimeSourceGeneration("conversation-alpha"))
    }

    @Test fun formalConversationRepositoryDeleteAllPersistsAllSourceTombstones() = runBlocking {
        val dao = open().historyDao()
        listOf("conversation-alpha", "conversation-beta").forEach { id ->
            dao.createConversation(ConversationRow(id, "encrypted-title", 1, 1, "demo-local"))
        }
        val coordinator = MemoryRuntimeDeletionCoordinator(
            dao = dao,
            authorizer = MemoryRuntimeSourceDeletionAuthorizer { true },
            core = MemoryRuntimeSourceDeletionCorePort { error("Recovery is not expected in this test") },
            clock = { 20L },
        )
        val repository = ConversationRepository(
            dao,
            KeystoreAesGcm("formal-delete-all-${UUID.randomUUID()}"),
            memoryRuntimeDeletionCoordinator = coordinator,
        )

        repository.deleteAll()

        assertEquals(2, dao.pendingMemoryRuntimeDeletions().size)
        assertTrue(dao.pendingMemoryRuntimeDeletions().all { it.isValid() && it.state == "PENDING" })
        assertTrue(dao.conversations().isEmpty())
    }

    @Test fun deleteAllPreauthorizesEveryConversationBeforeAnyRoomMutation() = runBlocking {
        val dao = open().historyDao()
        listOf("conversation-alpha", "conversation-beta").forEach { id ->
            dao.createConversation(ConversationRow(id, "encrypted-title", 1, 1, "demo-local"))
        }
        val coordinator = MemoryRuntimeDeletionCoordinator(
            dao = dao,
            authorizer = MemoryRuntimeSourceDeletionAuthorizer { it != "conversation-beta" },
            core = MemoryRuntimeSourceDeletionCorePort { error("Recovery is not expected in this test") },
            clock = { 20L },
        )

        assertNull(coordinator.beginAll(listOf("conversation-alpha", "conversation-beta")))
        assertTrue(dao.pendingMemoryRuntimeDeletions().isEmpty())
        assertNull(dao.memoryRuntimeGeneration("conversation-alpha"))
        assertNull(dao.memoryRuntimeGeneration("conversation-beta"))
        assertNull(dao.conversation("conversation-alpha")?.deletedAt)
        assertNull(dao.conversation("conversation-beta")?.deletedAt)
    }

    @Test fun deleteAllRejectsConversationInsertedDuringAuthorization() = runBlocking {
        val dao = open().historyDao()
        dao.createConversation(ConversationRow("conversation-alpha", "encrypted-title", 1, 1, "demo-local"))
        var insertedDuringAuthorization = false
        val coordinator = MemoryRuntimeDeletionCoordinator(
            dao = dao,
            authorizer = MemoryRuntimeSourceDeletionAuthorizer {
                if (!insertedDuringAuthorization) {
                    insertedDuringAuthorization = true
                    dao.createConversation(
                        ConversationRow("conversation-created-during-auth", "encrypted-title", 2, 2, "demo-local"),
                    )
                }
                true
            },
            core = MemoryRuntimeSourceDeletionCorePort { error("Recovery is not expected in this test") },
            clock = { 20L },
        )
        val repository = ConversationRepository(
            dao,
            KeystoreAesGcm("formal-delete-all-race-${UUID.randomUUID()}"),
            memoryRuntimeDeletionCoordinator = coordinator,
        )

        var deleteAllRejected = false
        try {
            repository.deleteAll()
        } catch (_: IllegalStateException) {
            deleteAllRejected = true
        }

        assertTrue(deleteAllRejected)
        assertNotNull(dao.conversation("conversation-alpha"))
        assertNotNull(dao.conversation("conversation-created-during-auth"))
        assertTrue(dao.pendingMemoryRuntimeDeletions().isEmpty())
        assertNull(dao.memoryRuntimeGeneration("conversation-alpha"))
    }

    @Test fun unauthorizedFormalSourceDeletionDoesNotMutateRoom() = runBlocking {
        val dao = open().historyDao()
        dao.createConversation(ConversationRow("conversation-denied", "encrypted-title", 1, 1, "demo-local"))
        val coordinator = MemoryRuntimeDeletionCoordinator(
            dao = dao,
            authorizer = MemoryRuntimeSourceDeletionAuthorizer { false },
            core = MemoryRuntimeSourceDeletionCorePort { error("Core must not be called for denied deletion") },
            clock = { 20L },
        )

        assertNull(coordinator.begin("conversation-denied"))
        assertNull(dao.memoryRuntimeGeneration("conversation-denied"))
        assertTrue(dao.pendingMemoryRuntimeDeletions().isEmpty())
        assertNull(dao.conversation("conversation-denied")?.deletedAt)
    }

    @Test fun formalDeletionRecoveryRetriesIdempotentCoreIntentBeforeAck() = runBlocking {
        val dao = open().historyDao()
        val row = checkNotNull(dao.beginMemoryRuntimeDeletion("conversation-retry", requestedAtMs = 10))
        var failFirst = true
        val seen = mutableListOf<MemoryRuntimeDeletionRow>()
        val coordinator = MemoryRuntimeDeletionCoordinator(
            dao = dao,
            authorizer = MemoryRuntimeSourceDeletionAuthorizer { true },
            core = MemoryRuntimeSourceDeletionCorePort { intent ->
                seen += intent
                if (failFirst) {
                    failFirst = false
                    throw IllegalStateException("synthetic Core interruption")
                }
                2L
            },
            clock = { 20L },
        )

        assertFalse(coordinator.recoverPending())
        assertTrue(coordinator.hasPending())
        assertEquals("PENDING", dao.memoryRuntimeDeletion(row.operationId)?.state)
        assertTrue(coordinator.recoverPending())
        assertFalse(coordinator.hasPending())
        assertEquals(2, seen.size)
        assertEquals(seen.first(), seen.last())
        assertEquals(2L, dao.memoryRuntimeDeletion(row.operationId)?.nativeOwnerGeneration)
        assertTrue(coordinator.recoverPending())
        assertEquals(2, seen.size)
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

    @Test fun nativeCommitBeforeRoomAcknowledgementReopensAndAcknowledgesSameIdentity() = runBlocking {
        val name = "serea-memory-runtime-crash-${UUID.randomUUID()}.db"
        var dao = open(name).historyDao()
        val operation = row("memory-op-${"f".repeat(32)}")
        assertTrue(dao.enqueueMemoryRuntimeOperation(operation))
        val receipts = mutableMapOf<String, MemoryRuntimeReceipt>()
        var coreCalls = 0
        val core = MemoryRuntimeCorePort { claimed, _ ->
            coreCalls++
            MemoryRuntimeCoreResult.Applied(
                receipts.getOrPut(claimed.operationId) { MemoryRuntimeReceipt.forRow(claimed) },
            )
        }
        val crashingStore = object : MemoryRuntimeOutboxStore by RoomMemoryRuntimeOutboxStore(dao) {
            override suspend fun acknowledge(row: MemoryRuntimeOutboxRow, leaseToken: String): Boolean {
                throw SimulatedProcessDeathAtRoomAcknowledgement()
            }
        }
        fun worker(store: MemoryRuntimeOutboxStore, nowMs: Long) = MemoryRuntimeOutboxWorker(
            store = store,
            processor = MemoryRuntimeOutboxProcessor(
                store = store,
                ownerAuthenticator = MemoryRuntimeOwnerAuthenticator { claimed ->
                    MemoryRuntimeCapability.issue(claimed, expiresAtMs = 100, opaqueToken = "process-death-test")
                },
                core = core,
                clock = MemoryRuntimeClock { nowMs },
            ),
            clock = MemoryRuntimeClock { nowMs },
            leaseDurationMs = 10,
            maxBatchSize = 1,
            leaseTokenFactory = { "lease-$nowMs" },
        )

        val interrupted = worker(crashingStore, nowMs = 10).processDue()
        assertEquals(listOf(MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN), interrupted.outcomes)
        assertEquals("CLAIMED", dao.memoryRuntimeOperation(operation.operationId)?.state)
        assertEquals(1, dao.memoryRuntimeOperation(operation.operationId)?.attempts)

        database?.close()
        database = null
        dao = open(name).historyDao()
        assertEquals("CLAIMED", dao.memoryRuntimeOperation(operation.operationId)?.state)
        val recovered = worker(RoomMemoryRuntimeOutboxStore(dao), nowMs = 21).processDue()

        assertEquals(listOf(MemoryRuntimeProcessingOutcome.ACKNOWLEDGED), recovered.outcomes)
        assertEquals("ACKNOWLEDGED", dao.memoryRuntimeOperation(operation.operationId)?.state)
        assertEquals(2, dao.memoryRuntimeOperation(operation.operationId)?.attempts)
        assertEquals(2, coreCalls)
        assertEquals(setOf(operation.operationId), receipts.keys)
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
        assertNotNull(dao.claimForTest(row.operationId, 0, "lease-A", 100))
        assertFalse(dao.retryMemoryRuntimeOperation(row.operationId, "wrong-lease", 200))
        assertTrue(dao.retryMemoryRuntimeOperation(row.operationId, "lease-A", 200))
        assertNull(dao.claimForTest(row.operationId, 199, "lease-B", 300))
        val reclaimed = dao.claimForTest(row.operationId, 200, "lease-B", 300)
        assertEquals("CLAIMED", reclaimed?.state)
        assertEquals(2, reclaimed?.attempts)
    }

    @Test fun monotonicLeaseReclaimIgnoresWallClockJumpsAndFencesOldToken() = runBlocking {
        val dao = open().historyDao()
        val row = row("memory-op-${"f".repeat(32)}")
        assertTrue(dao.enqueueMemoryRuntimeOperation(row))
        assertNotNull(
            dao.claimMemoryRuntimeOperation(
                row.operationId, 100, "boot-before", 500, "lease-before", 1_000, 500, 600,
            ),
        )

        assertTrue(dao.dueMemoryRuntimeOperations(1_000_000, "boot-before", 599, 8).isEmpty())
        assertTrue(dao.dueMemoryRuntimeOperations(0, "boot-before", 599, 8).isEmpty())
        assertEquals(
            listOf(row.operationId),
            dao.dueMemoryRuntimeOperations(0, "boot-before", 600, 8).map(MemoryRuntimeOutboxRow::operationId),
        )
        val reclaimed = checkNotNull(
            dao.claimMemoryRuntimeOperation(
                row.operationId, 0, "boot-before", 600, "lease-after", 50, 600, 650,
            ),
        )
        assertEquals(2, reclaimed.attempts)
        assertEquals("lease-after", reclaimed.leaseToken)
        assertEquals("boot-before", reclaimed.leaseBootIdentity)
        assertFalse(dao.revokeMemoryRuntimeOperation(row.operationId, "lease-before"))
    }

    @Test fun bootChangeMakesOldLeaseImmediatelyClaimableAfterClockReset() = runBlocking {
        val dao = open().historyDao()
        val row = row("memory-op-${"0".repeat(32)}")
        assertTrue(dao.enqueueMemoryRuntimeOperation(row))
        assertNotNull(
            dao.claimMemoryRuntimeOperation(
                row.operationId, 100, "boot-before", 500, "lease-before", 1_000, 500, 600,
            ),
        )

        val due = dao.dueMemoryRuntimeOperations(0, "boot-after", 1, 8)
        assertEquals(listOf(row.operationId), due.map(MemoryRuntimeOutboxRow::operationId))
        val reclaimed = checkNotNull(
            dao.claimMemoryRuntimeOperation(
                row.operationId, 0, "boot-after", 1, "lease-after-boot", 60, 1, 61,
            ),
        )
        assertEquals(2, reclaimed.attempts)
        assertEquals("boot-after", reclaimed.leaseBootIdentity)
        assertEquals(61L, reclaimed.leaseUntilElapsedMs)
        assertFalse(dao.revokeMemoryRuntimeOperation(row.operationId, "lease-before"))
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
        assertNotNull(dao.claimForTest(expiredLease.operationId, 0, "expired-worker-lease", 5))

        val dueRows = dao.dueMemoryRuntimeOperations(
            nowMs = 10,
            bootIdentity = MemoryRuntimeClock.TEST_BOOT_IDENTITY,
            elapsedRealtimeMs = 10,
            limit = 2,
        )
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
                assertEquals(
                    "synthetic-worker-grant",
                    capability.consumeForCore(
                        claimed,
                        MemoryRuntimeClockSample(10, MemoryRuntimeClock.TEST_BOOT_IDENTITY, 10),
                    ),
                )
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
        assertNotNull(dao.claimForTest(second.operationId, 0, "active-lease", 1000))
        assertEquals(2, dao.revokeMemoryRuntimeOperations(first.ownerBinding, revokedBeforeGeneration = 9))
        assertEquals("REVOKED", dao.memoryRuntimeOperation(first.operationId)?.state)
        assertEquals("REVOKED", dao.memoryRuntimeOperation(second.operationId)?.state)
    }
}

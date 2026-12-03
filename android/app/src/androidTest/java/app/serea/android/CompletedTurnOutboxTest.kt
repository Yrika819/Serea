package app.serea.android

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompletedTurnOutboxTest {
    @Test fun completedTurnGenerationIsMonotonicPerConversation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, SereaHistoryDatabase::class.java).build()
        try {
            val dao = db.historyDao()
            val firstConversation = "synthetic-chat-generation-a"
            dao.createConversationWithFirstMessage(
                ConversationRow(firstConversation, "ciphertext", 1, 1, "fixture"),
                MessageRow("generation-a-u1", firstConversation, "USER", "ciphertext", "PUBLIC", 2, "PENDING"),
            )
            dao.completePendingTurn(
                "generation-a-u1",
                MessageRow("generation-a-a1", firstConversation, "ASSISTANT", "ciphertext", "PUBLIC", 3, "COMPLETED"),
                recordCompletion = true,
            )
            val first = checkNotNull(dao.completedTurn("generation-a-u1"))
            assertEquals(1L, first.sourceGeneration)
            assertEquals(1, first.contractVersion)

            dao.putMessageIfConversationIsActive(
                MessageRow("generation-a-u2", firstConversation, "USER", "ciphertext", "PUBLIC", 4, "PENDING"),
            )
            dao.completePendingTurn(
                "generation-a-u2",
                MessageRow("generation-a-a2", firstConversation, "ASSISTANT", "ciphertext", "PUBLIC", 5, "COMPLETED"),
                recordCompletion = true,
            )
            assertEquals(2L, checkNotNull(dao.completedTurn("generation-a-u2")).sourceGeneration)
            assertEquals(2L, dao.syntheticMemoryGeneration(firstConversation))

            val secondConversation = "synthetic-chat-generation-b"
            dao.createConversationWithFirstMessage(
                ConversationRow(secondConversation, "ciphertext", 1, 1, "fixture"),
                MessageRow("generation-b-u1", secondConversation, "USER", "ciphertext", "PUBLIC", 2, "PENDING"),
            )
            dao.completePendingTurn(
                "generation-b-u1",
                MessageRow("generation-b-a1", secondConversation, "ASSISTANT", "ciphertext", "PUBLIC", 3, "COMPLETED"),
                recordCompletion = true,
            )
            assertEquals(1L, checkNotNull(dao.completedTurn("generation-b-u1")).sourceGeneration)
            assertEquals(1L, dao.syntheticMemoryGeneration(secondConversation))
        } finally {
            db.close()
        }
    }

    @Test fun completedTurnGenerationAndOutboxRollBackTogetherOnOverflow() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, SereaHistoryDatabase::class.java).build()
        try {
            val dao = db.historyDao()
            val conversationId = "synthetic-chat-generation-overflow"
            dao.createConversationWithFirstMessage(
                ConversationRow(conversationId, "ciphertext", 1, 1, "fixture"),
                MessageRow("overflow-user", conversationId, "USER", "ciphertext", "PUBLIC", 2, "PENDING"),
            )
            dao.putSyntheticMemoryGeneration(SyntheticMemoryGenerationRow(conversationId, Long.MAX_VALUE))
            val before = checkNotNull(dao.conversation(conversationId))
            assertTrue(runCatching {
                dao.completePendingTurn(
                    "overflow-user",
                    MessageRow("overflow-assistant", conversationId, "ASSISTANT", "ciphertext", "PUBLIC", 3, "COMPLETED"),
                    recordCompletion = true,
                )
            }.isFailure)
            assertEquals("PENDING", dao.messageStatus("overflow-user", conversationId))
            assertEquals(null, dao.message("overflow-assistant"))
            assertEquals(null, dao.completedTurn("overflow-user"))
            assertEquals(Long.MAX_VALUE, dao.syntheticMemoryGeneration(conversationId))
            assertEquals(before, dao.conversation(conversationId))
        } finally {
            db.close()
        }
    }

    @Test fun syntheticDeletionPersistsGenerationBoundIdentityAcrossRetry() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, SereaHistoryDatabase::class.java).build()
        try {
            val dao = db.historyDao()
            val conversationId = "synthetic-chat-delete"
            dao.createConversationWithFirstMessage(
                ConversationRow(conversationId, "ciphertext", 1, 1, "fixture"),
                MessageRow("delete-user", conversationId, "USER", "ciphertext", "PUBLIC", 2, "PENDING"),
            )
            dao.completePendingTurn(
                "delete-user",
                MessageRow("delete-assistant", conversationId, "ASSISTANT", "ciphertext", "PUBLIC", 3, "COMPLETED"),
                recordCompletion = true,
            )
            assertEquals(1L, dao.syntheticMemoryGeneration(conversationId))

            dao.beginSyntheticDeletion(conversationId, 10)
            val first = dao.pendingSyntheticDeletions().single()
            assertEquals(1L, first.sourceGeneration)
            assertEquals(2L, first.tombstoneGeneration)
            assertEquals(
                "core-p7-dev-delete-ae49407eb572d5c477369d0081262cbf755950fd0f29566dbd20232221593a95",
                first.operationId,
            )
            assertEquals(2L, dao.syntheticMemoryGeneration(conversationId))

            dao.beginSyntheticDeletion(conversationId, 20)
            val retried = dao.pendingSyntheticDeletions().single()
            assertEquals(first.sourceGeneration, retried.sourceGeneration)
            assertEquals(first.tombstoneGeneration, retried.tombstoneGeneration)
            assertEquals(first.operationId, retried.operationId)
            assertTrue(dao.completeSyntheticDeletion(conversationId, checkNotNull(first.operationId)))
            assertTrue(dao.pendingSyntheticDeletions().isEmpty())
            assertTrue(dao.syntheticDeletionExists(conversationId))
            assertTrue(runCatching {
                dao.createConversationWithFirstMessage(
                    ConversationRow(conversationId, "ciphertext", 30, 30, "fixture"),
                    MessageRow("delete-new-user", conversationId, "USER", "ciphertext", "PUBLIC", 31, "PENDING"),
                )
            }.isFailure)
        } finally {
            db.close()
        }
    }

    @Test fun syntheticGenerationCannotBeRecordedForAnOrdinaryConversation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, SereaHistoryDatabase::class.java).build()
        try {
            val dao = db.historyDao()
            dao.createConversationWithFirstMessage(
                ConversationRow("ordinary-conversation", "ciphertext", 1, 1, "fixture"),
                MessageRow("ordinary-user", "ordinary-conversation", "USER", "ciphertext", "PUBLIC", 2, "PENDING"),
            )
            val failed = runCatching {
                dao.completePendingTurn(
                    "ordinary-user",
                    MessageRow("ordinary-assistant", "ordinary-conversation", "ASSISTANT", "ciphertext", "PUBLIC", 3, "COMPLETED"),
                    recordCompletion = true,
                )
            }.isFailure
            assertTrue(failed)
            assertEquals("PENDING", dao.messageStatus("ordinary-user", "ordinary-conversation"))
            assertEquals(null, dao.syntheticMemoryGeneration("ordinary-conversation"))
            assertTrue(dao.pendingCompletedTurns().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test fun failedEventInsertionRollsBackChatCompletion() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, SereaHistoryDatabase::class.java).build()
        try {
            val dao = db.historyDao()
            dao.createConversationWithFirstMessage(
                ConversationRow("synthetic-c", "ciphertext", 1, 1, "fixture"),
                MessageRow("synthetic-u", "synthetic-c", "USER", "ciphertext", "PUBLIC", 2, "PENDING"),
            )
            dao.insertCompletedTurn(CompletedTurnOutboxRow("synthetic-u", "synthetic-c", "prior"))
            val failed = runCatching {
                dao.completePendingTurn("synthetic-u", MessageRow(
                    "synthetic-a", "synthetic-c", "ASSISTANT", "ciphertext", "PUBLIC", 3, "COMPLETED",
                ), recordCompletion = true)
            }.isFailure
            assertTrue(failed)
            assertEquals("PENDING", dao.messageStatus("synthetic-u", "synthetic-c"))
            assertEquals(listOf("synthetic-u"), dao.messages("synthetic-c").map { it.id })
            assertEquals(null, dao.syntheticMemoryGeneration("synthetic-c"))
        } finally {
            db.close()
        }
    }

    @Test fun committedEventSurvivesReopenAndDeletionRemovesPendingWork() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "synthetic-outbox-${UUID.randomUUID()}.db"
        var db = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, name).build()
        try {
            val dao = db.historyDao()
            dao.createConversationWithFirstMessage(
                ConversationRow("synthetic-c1", "ciphertext", 1, 1, "fixture"),
                MessageRow("synthetic-u1", "synthetic-c1", "USER", "ciphertext", "PUBLIC", 2, "PENDING"),
            )
            dao.completePendingTurn("synthetic-u1", MessageRow(
                "synthetic-a1", "synthetic-c1", "ASSISTANT", "ciphertext", "PUBLIC", 3, "COMPLETED",
            ), recordCompletion = true)
            assertEquals("COMPLETED", dao.messageStatus("synthetic-u1", "synthetic-c1"))
            assertEquals(listOf("synthetic-u1"), dao.pendingCompletedTurns().map { it.userMessageId })
            db.close()
            db = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, name).build()
            val reopened = db.historyDao()
            assertEquals(listOf("synthetic-a1"), reopened.pendingCompletedTurns().map { it.assistantMessageId })
            val first = reopened.claimCompletedTurn("synthetic-lease-1", 10, 20)!!
            assertEquals(1, first.attempts)
            assertEquals(null, reopened.claimCompletedTurn("synthetic-lease-2", 19, 30))
            db.close()
            db = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, name).build()
            val recovered = db.historyDao()
            val retry = recovered.claimCompletedTurn("synthetic-lease-1", 20, 30)!!
            assertEquals(2, retry.attempts)
            // Even accidental reuse of a lease token cannot let an older attempt acknowledge the new lease.
            assertTrue(!recovered.finishCompletedTurn("synthetic-u1", "synthetic-lease-1", first.attempts, 20, CompletedTurnOutcome.SUCCESS))
            assertTrue(recovered.finishCompletedTurn("synthetic-u1", "synthetic-lease-1", retry.attempts, 21, CompletedTurnOutcome.RETRY))
            assertEquals(null, recovered.claimCompletedTurn("synthetic-lease-3", 2020, 3000))
            val finalClaim = recovered.claimCompletedTurn("synthetic-lease-3", 2021, 3000)!!
            assertEquals(3, finalClaim.attempts)
            recovered.deleteConversationAndMessages("synthetic-c1", 2024)
            assertTrue(!recovered.finishCompletedTurn("synthetic-u1", "synthetic-lease-3", finalClaim.attempts, 2025, CompletedTurnOutcome.SUCCESS))
            assertTrue(recovered.pendingCompletedTurns().isEmpty())
            recovered.insertCompletedTurn(CompletedTurnOutboxRow("synthetic-u2", "synthetic-c2", "synthetic-a2"))
            repeat(5) { attempt ->
                val now = 10_000L + attempt * 10L
                assertEquals(attempt + 1, recovered.claimCompletedTurn("expiry-$attempt", now, now + 5)!!.attempts)
            }
            assertEquals(null, recovered.claimCompletedTurn("expiry-limit", 10_050, 10_060))
            assertEquals("REJECTED", recovered.completedTurn("synthetic-u2")!!.state)
            recovered.createConversationWithFirstMessage(
                ConversationRow("synthetic-chat-delete", "ciphertext", 1, 1, "fixture"),
                MessageRow("d1", "synthetic-chat-delete", "USER", "ciphertext", "PUBLIC", 2, "PENDING"),
            )
            recovered.completePendingTurn("d1", MessageRow("d2", "synthetic-chat-delete", "ASSISTANT", "ciphertext", "PUBLIC", 3, "COMPLETED"), recordCompletion = true)
            recovered.beginSyntheticDeletion("synthetic-chat-delete", 30)
            assertEquals(null, recovered.conversation("synthetic-chat-delete"))
            assertTrue(recovered.pendingCompletedTurns().isEmpty())
            assertEquals(listOf("synthetic-chat-delete"), recovered.pendingSyntheticDeletions().map { it.conversationId })
            db.close()
            db = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, name).build()
            val pendingDeletion = db.historyDao().pendingSyntheticDeletions().single()
            assertEquals("synthetic-chat-delete", pendingDeletion.conversationId)
            assertTrue(db.historyDao().completeSyntheticDeletion(
                "synthetic-chat-delete",
                checkNotNull(pendingDeletion.operationId),
            ))
            assertTrue(db.historyDao().pendingSyntheticDeletions().isEmpty())
            assertTrue(runCatching {
                db.historyDao().createConversationWithFirstMessage(
                    ConversationRow("synthetic-chat-delete", "ciphertext", 40, 40, "fixture"),
                    MessageRow("d3", "synthetic-chat-delete", "USER", "ciphertext", "PUBLIC", 41, "PENDING"),
                )
            }.isFailure)
            assertEquals(null, db.historyDao().conversation("synthetic-chat-delete"))
            assertTrue(runCatching { db.historyDao().beginSyntheticDeletion("not-synthetic", 42) }.isFailure)
            val capacity = db.historyDao()
            repeat(66) { index ->
                val suffix = index.toString().padStart(3, '0')
                val conversationId = "synthetic-chat-capacity-$suffix"
                val userId = "capacity-user-$suffix"
                capacity.createConversationWithFirstMessage(
                    ConversationRow(conversationId, "ciphertext", 50L + index, 50L + index, "fixture"),
                    MessageRow(userId, conversationId, "USER", "ciphertext", "PUBLIC", 100L + index, "PENDING"),
                )
                capacity.completePendingTurn(userId, MessageRow("capacity-assistant-$suffix", conversationId, "ASSISTANT", "ciphertext", "PUBLIC", 200L + index, "COMPLETED"), recordCompletion = true)
            }
            assertEquals(64, capacity.activeSyntheticOutboxCount())
            assertEquals("COMPLETED", capacity.messageStatus("capacity-user-064", "synthetic-chat-capacity-064"))
            assertEquals("capacity-assistant-064", capacity.messages("synthetic-chat-capacity-064").single { it.id == "capacity-user-064" }.syntheticMemoryAssistantId)
            assertEquals(null, capacity.completedTurn("capacity-user-064"))
            capacity.deleteConversationAndMessages("synthetic-chat-capacity-065", 999L)
            db.close()
            db = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, name).build()
            val afterRestart = db.historyDao()
            val claimed = checkNotNull(afterRestart.claimCompletedTurn("capacity-lease", 40_000L, 41_000L))
            assertTrue(afterRestart.finishCompletedTurn(claimed.userMessageId, "capacity-lease", claimed.attempts, 40_001L, CompletedTurnOutcome.SUCCESS))
            assertEquals(1, afterRestart.refillSyntheticOutbox())
            assertEquals(64, afterRestart.activeSyntheticOutboxCount())
            val refilled = checkNotNull(afterRestart.completedTurn("capacity-user-064"))
            assertEquals("capacity-assistant-064", refilled.assistantMessageId)
            assertEquals(1L, refilled.sourceGeneration)
            assertEquals(1, refilled.contractVersion)
            assertEquals(1L, afterRestart.syntheticMemoryGeneration("synthetic-chat-capacity-064"))
            assertEquals(null, afterRestart.completedTurn("capacity-user-065"))
            repeat(5) { attempt ->
                val now = 50_000L + attempt * 10L
                val expired = checkNotNull(afterRestart.claimCompletedTurn("capacity-expiry-$attempt", now, now + 5L))
                assertEquals("capacity-user-001", expired.userMessageId)
                assertEquals(attempt + 1, expired.attempts)
            }
            assertEquals("capacity-user-002", checkNotNull(afterRestart.claimCompletedTurn("capacity-next", 50_050L, 50_060L)).userMessageId)
            assertEquals("REJECTED", checkNotNull(afterRestart.completedTurn("capacity-user-001")).state)
            assertEquals("REJECTED", afterRestart.messages("synthetic-chat-capacity-001").single { it.id == "capacity-user-001" }.syntheticMemoryState)
            repeat(63) { index ->
                val now = 60_000L + index * 10L
                val next = checkNotNull(afterRestart.claimCompletedTurn("capacity-finish-$index", now, now + 5L))
                assertTrue(afterRestart.finishCompletedTurn(next.userMessageId, "capacity-finish-$index", next.attempts, now + 1L, CompletedTurnOutcome.SUCCESS))
            }
            assertEquals(0, afterRestart.activeSyntheticOutboxCount())
            assertEquals(64, afterRestart.recoverableSyntheticTerminalOutboxCount())
            assertEquals(null, afterRestart.completedTurn("capacity-user-000"))
            val archived = afterRestart.messages("synthetic-chat-capacity-000").single { it.id == "capacity-user-000" }
            assertEquals("capacity-assistant-000", archived.syntheticMemoryAssistantId)
            assertEquals("COMPLETED", archived.syntheticMemoryState)
            assertEquals(1, archived.syntheticMemoryAttempts)
            assertEquals(40_001L, archived.syntheticMemoryNextAttemptAtMs)
            afterRestart.putMessageIfConversationIsActive(archived.copy(encryptedBody = "replacement", syntheticMemoryAssistantId = null, syntheticMemoryState = null, syntheticMemoryAttempts = null, syntheticMemoryNextAttemptAtMs = null, syntheticMemorySourceGeneration = null, syntheticMemoryContractVersion = null))
            val replaced = afterRestart.messages("synthetic-chat-capacity-000").single { it.id == "capacity-user-000" }
            assertEquals(archived.syntheticMemoryAssistantId, replaced.syntheticMemoryAssistantId)
            assertEquals(archived.syntheticMemoryState, replaced.syntheticMemoryState)
            assertEquals(archived.syntheticMemoryAttempts, replaced.syntheticMemoryAttempts)
            assertEquals(archived.syntheticMemoryNextAttemptAtMs, replaced.syntheticMemoryNextAttemptAtMs)
            assertEquals(archived.syntheticMemorySourceGeneration, replaced.syntheticMemorySourceGeneration)
            assertEquals(archived.syntheticMemoryContractVersion, replaced.syntheticMemoryContractVersion)
            // A terminal row without a matching durable marker is never silently discarded.
            assertEquals("REJECTED", checkNotNull(afterRestart.completedTurn("synthetic-u2")).state)
            afterRestart.createConversationWithFirstMessage(
                ConversationRow("synthetic-chat-corrupt", "ciphertext", 70, 70, "fixture"),
                MessageRow("corrupt-user", "synthetic-chat-corrupt", "USER", "ciphertext", "PUBLIC", 71, "PENDING"),
            )
            afterRestart.completePendingTurn("corrupt-user", MessageRow("corrupt-assistant", "synthetic-chat-corrupt", "ASSISTANT", "ciphertext", "PUBLIC", 72, "COMPLETED"), recordCompletion = true)
            db.openHelper.writableDatabase.execSQL("UPDATE completed_turn_outbox SET assistantMessageId = 'mismatched-assistant', attempts = 5 WHERE userMessageId = 'corrupt-user'")
            assertEquals(null, afterRestart.claimCompletedTurn("corrupt-lease", 90_000L, 90_100L))
            assertEquals("REJECTED", checkNotNull(afterRestart.completedTurn("corrupt-user")).state)
            assertEquals("PENDING", afterRestart.messages("synthetic-chat-corrupt").single { it.id == "corrupt-user" }.syntheticMemoryState)
            val repository = ConversationRepository(afterRestart, KeystoreAesGcm("synthetic-repository-delete-${UUID.randomUUID()}"), recordSyntheticCompletions = true)
            repository.create("synthetic-chat-repository-delete", "synthetic", now = 1)
            repository.delete("synthetic-chat-repository-delete", now = 2)
            assertTrue(afterRestart.syntheticDeletionExists("synthetic-chat-repository-delete"))
            assertTrue(runCatching { repository.create("synthetic-chat-repository-delete", "synthetic", now = 3) }.isFailure)
            repository.create("synthetic-chat-repository-all-1", "synthetic", now = 4)
            repository.create("synthetic-chat-repository-all-2", "synthetic", now = 5)
            repository.deleteAll()
            assertTrue(afterRestart.syntheticDeletionExists("synthetic-chat-repository-all-1"))
            assertTrue(afterRestart.syntheticDeletionExists("synthetic-chat-repository-all-2"))
            assertTrue(afterRestart.conversations().isEmpty())
            afterRestart.createConversationWithFirstMessage(
                ConversationRow("synthetic-chat-restart-delete", "ciphertext", 1, 1, "fixture"),
                MessageRow("restart-user", "synthetic-chat-restart-delete", "USER", "ciphertext", "PUBLIC", 2, "PENDING"),
            )
            afterRestart.completePendingTurn("restart-user", MessageRow("restart-assistant", "synthetic-chat-restart-delete", "ASSISTANT", "ciphertext", "PUBLIC", 3, "COMPLETED"), recordCompletion = true)
            val defaultRepository = ConversationRepository(afterRestart, KeystoreAesGcm("synthetic-repository-restart-${UUID.randomUUID()}"))
            defaultRepository.delete("synthetic-chat-restart-delete", now = 4)
            assertTrue(afterRestart.syntheticDeletionExists("synthetic-chat-restart-delete"))
            afterRestart.createConversationWithFirstMessage(
                ConversationRow("synthetic-chat-restart-all", "ciphertext", 5, 5, "fixture"),
                MessageRow("restart-all-user", "synthetic-chat-restart-all", "USER", "ciphertext", "PUBLIC", 6, "PENDING"),
            )
            afterRestart.completePendingTurn("restart-all-user", MessageRow("restart-all-assistant", "synthetic-chat-restart-all", "ASSISTANT", "ciphertext", "PUBLIC", 7, "COMPLETED"), recordCompletion = true)
            defaultRepository.deleteAll()
            assertTrue(afterRestart.syntheticDeletionExists("synthetic-chat-restart-all"))
            assertTrue(afterRestart.conversations().isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}

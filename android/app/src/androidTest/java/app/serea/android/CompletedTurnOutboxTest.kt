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
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}

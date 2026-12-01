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
            assertEquals(listOf("synthetic-a1"), db.historyDao().pendingCompletedTurns().map { it.assistantMessageId })
            db.historyDao().deleteConversationAndMessages("synthetic-c1", 4)
            assertTrue(db.historyDao().pendingCompletedTurns().isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}

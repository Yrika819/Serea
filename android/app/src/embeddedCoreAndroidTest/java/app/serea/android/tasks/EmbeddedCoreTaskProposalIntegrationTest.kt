package app.serea.android.tasks

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.serea.android.ChatScreen
import app.serea.android.ChatViewModel
import app.serea.android.CredentialReader
import app.serea.android.EmbeddedCoreChatComposition
import app.serea.android.InMemoryDiagnosticConversationHistory
import app.serea.android.SereaHistoryDatabase
import app.serea.android.UsageRepository
import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.TaskProposalReviewScreen
import app.serea.android.assistant.taskproposal.chat.LoopbackTaskProposalChat
import app.serea.android.assistant.taskproposal.chat.PROPOSAL_ONLY_REPLY
import app.serea.android.assistant.taskproposal.chat.TaskProposalChatSurface
import app.serea.android.assistant.taskproposal.chat.TaskProposalInbox
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepository
import app.serea.android.assistant.taskproposal.core.CoreProposalResult
import app.serea.android.assistant.taskproposal.core.LedgerEntry
import app.serea.android.assistant.taskproposal.core.TaskDaoProposalLedger
import app.serea.android.core.EmbeddedCoreAdapter
import app.serea.android.core.EmbeddedCoreTaskProposalPort
import app.serea.android.core.EmbeddedCoreTestLock
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The one check that the confirmation screen, the task book and the real
 * bridge connect. The rules themselves are tested in Rust and on the JVM.
 */
@RunWith(AndroidJUnit4::class)
class EmbeddedCoreTaskProposalIntegrationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun approvedProposalIsAddedOnceAndRecordedThroughRealCore(): Unit =
        synchronized(EmbeddedCoreTestLock.monitor) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val adapter = EmbeddedCoreAdapter(context)
            val handle = adapter.initialize().get(60, TimeUnit.SECONDS)
            val database = Room.inMemoryDatabaseBuilder(context, TasksDatabase::class.java).build()
            val scope = CoroutineScope(SupervisorJob())
            try {
                val dao = database.taskDao()
                val tasks = EncryptedTaskRepository(dao, KeystoreTaskCipher())
                val proposal = TaskProposal(
                    operation = TaskProposalOperation.CREATE,
                    title = "Synthetic task proposal",
                )
                val gate = runBlocking {
                    CoreGatedTaskProposalRepository.open(
                        EmbeddedCoreTaskProposalPort(handle), tasks, tasks, TaskDaoProposalLedger(dao), scope,
                    )
                }
                val session = runBlocking { gate.review(proposal) }
                var result: TaskProposalReviewResult? = null
                compose.setContent {
                    TaskProposalReviewScreen(session = session, selectedTaskId = null, onResult = { result = it })
                }

                compose.onNodeWithTag("task_proposal_approve").performScrollTo().performClick()
                compose.waitUntil(30_000) { result != null }

                assertEquals(TaskProposalReviewResult.Approved(TaskProposalOperation.CREATE), result)
                assertEquals(listOf(proposal.title), runBlocking { tasks.list() }.map { it.title })
                assertEquals(
                    CoreProposalResult.SUCCEEDED,
                    runBlocking { gate.status(proposal.proposalId) }?.result,
                )
                val coreFiles = File(context.noBackupFilesDir, "serea-core").listFiles().orEmpty()
                assertTrue(coreFiles.isNotEmpty())
                coreFiles.forEach { file ->
                    assertFalse(file.name, file.readBytes().toString(Charsets.ISO_8859_1).contains(proposal.title!!))
                }
                assertNotWrittenMarkBlocksTheWrite(dao, tasks)
            } finally {
                scope.cancel()
                database.close()
                adapter.close().get(10, TimeUnit.SECONDS)
            }
        }
    /** With the real Room: after "not written" is saved, neither path can write. */
    private fun assertNotWrittenMarkBlocksTheWrite(dao: TaskDao, tasks: EncryptedTaskRepository) = runBlocking {
        val blocked = TaskProposal(operation = TaskProposalOperation.CREATE, title = "Synthetic blocked proposal")
        val ledger = TaskDaoProposalLedger(dao)
        val before = dao.allRows()

        assertEquals(LedgerEntry.NOT_WRITTEN, ledger.markNotWritten(blocked.proposalId))
        assertTrue(
            runCatching { tasks.applyApprovedProposal(ApprovedTaskProposal(blocked)) }
                .exceptionOrNull() is TaskConflictException,
        )
        // A write that missed that check is rolled back whole by the receipt's key.
        val orphan = before.single().copy(id = UUID.randomUUID().toString())
        assertTrue(
            runCatching { dao.insertTaskForProposal(orphan, ProposalReceiptRow(blocked.proposalId, orphan.id)) }
                .exceptionOrNull() is SQLiteConstraintException,
        )

        assertEquals(before, dao.allRows())
        assertEquals(LedgerEntry.NOT_WRITTEN, ledger.read(blocked.proposalId))
    }

    /**
     * The one check that the chat, a test server on this device, the review,
     * real Core and real Room connect.
     */
    @Test fun aProposalFromTheChatIsAddedOnceAfterReviewThroughRealCore(): Unit =
        synchronized(EmbeddedCoreTestLock.monitor) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val title = "Synthetic chat proposal 51d8"
            val server = MockWebServer().apply { start() }
            server.enqueue(
                MockResponse().setBody(
                    """{"message":{"content":"","tool_calls":[{"function":{"name":"propose_task_add",""" +
                        """"arguments":{"title":"$title"}}}]},"done":true}""",
                ),
            )
            val database = Room.inMemoryDatabaseBuilder(context, TasksDatabase::class.java).build()
            val usageDatabase = Room.inMemoryDatabaseBuilder(context, SereaHistoryDatabase::class.java).build()
            val scope = CoroutineScope(SupervisorJob())
            val inbox = TaskProposalInbox()
            val history = InMemoryDiagnosticConversationHistory()
            val port = EmbeddedCoreChatComposition.create(
                context,
                LoopbackTaskProposalChat.create(
                    server.url("/api/chat"), OkHttpClient(),
                    object : CredentialReader {
                        override fun readForRequest() = "synthetic-loopback-key"
                    },
                    UsageRepository(usageDatabase.usageDao()), inbox,
                ),
            )
            try {
                val dao = database.taskDao()
                val tasks = EncryptedTaskRepository(dao, KeystoreTaskCipher())
                val gate = runBlocking {
                    CoreGatedTaskProposalRepository.open(
                        EmbeddedCoreTaskProposalPort(port.prepareSyntheticFixtureHandle()),
                        tasks, tasks, TaskDaoProposalLedger(dao), scope,
                    )
                }
                val chat = ChatViewModel(port, history)
                compose.setContent {
                    val state by chat.state.collectAsState()
                    TaskProposalChatSurface(state.conversation.messages, inbox, gate) {
                        ChatScreen(chatViewModel = chat, diagnosticOnly = true)
                    }
                }

                compose.onNodeWithTag("chat-composer").performTextInput("Synthetic request")
                compose.onNodeWithText("送信").performClick()
                compose.waitUntil(30_000) {
                    compose.onAllNodesWithTag("task_proposal_open").fetchSemanticsNodes().isNotEmpty()
                }
                val proposalId = checkNotNull(inbox.pending.value).proposal.proposalId
                assertTrue(runBlocking { tasks.list() }.isEmpty())
                compose.onNodeWithTag("task_proposal_open").performClick()
                compose.waitUntil(30_000) {
                    compose.onAllNodesWithTag("task_proposal_approve").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("task_proposal_approve").performScrollTo().performClick()
                compose.waitUntil(30_000) {
                    runBlocking { gate.status(proposalId) }?.result == CoreProposalResult.SUCCEEDED
                }

                assertEquals(listOf(title), runBlocking { tasks.list() }.map { it.title })
                assertEquals(1, server.requestCount)
                val messages = runBlocking { history.list() }.flatMap { it.messages }
                assertEquals(listOf("Synthetic request", PROPOSAL_ONLY_REPLY), messages.map { it.text })
                File(context.noBackupFilesDir, "serea-core").listFiles().orEmpty().forEach { file ->
                    assertFalse(file.name, file.readBytes().toString(Charsets.ISO_8859_1).contains(title))
                }
                assertFalse(readLogcat().contains(title))
            } finally {
                scope.cancel()
                runBlocking { port.close() }
                server.shutdown()
                database.close()
                usageDatabase.close()
            }
        }

    private fun readLogcat(): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("logcat -d"),
    ).use { it.readBytes().toString(Charsets.UTF_8) }

}

package app.serea.android.tasks

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.serea.android.MainActivity
import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.TaskProposalReviewScreen
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepository
import app.serea.android.assistant.taskproposal.core.CoreProposalResult
import app.serea.android.assistant.taskproposal.core.LedgerEntry
import app.serea.android.assistant.taskproposal.core.TaskDaoProposalLedger
import app.serea.android.assistant.taskproposal.trial.TRIAL_PROPOSAL_REPLY
import app.serea.android.assistant.taskproposal.trial.TaskProposalTrialActivity
import app.serea.android.assistant.taskproposal.trial.TaskProposalTrialRuntime
import app.serea.android.assistant.taskproposal.trial.TaskProposalTrialSession
import app.serea.android.core.EmbeddedCoreAdapter
import app.serea.android.core.EmbeddedCoreTaskProposalPort
import app.serea.android.core.EmbeddedCoreTestLock
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
     * The one check that the trial build's screens connect: its chat, the
     * proposal notice, the review, real Core, the real task book and its screen,
     * through recreation of the screen.
     */
    @Test fun aProposalFromTheChatIsAddedOnceAfterReviewThroughRealCore(): Unit =
        synchronized(EmbeddedCoreTestLock.monitor) {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val title = "Synthetic chat proposal 51d8"
            val scenario = ActivityScenario.launch(TaskProposalTrialActivity::class.java)
            var session: TaskProposalTrialSession? = null
            try {
                scenario.onActivity { session = TaskProposalTrialRuntime.session(it.applicationContext) }
                val trial = checkNotNull(session)
                val gate = checkNotNull(runBlocking { trial.gate() })
                val tasks = EncryptedTaskRepository(TasksDatabase.open(context).taskDao(), KeystoreTaskCipher())

                compose.onNodeWithTag("task_proposal_trial_banner").assertIsDisplayed()
                compose.waitUntil(30_000) {
                    runCatching { compose.onNodeWithTag("chat-composer").assertIsEnabled() }.isSuccess
                }
                compose.onNodeWithTag("chat-composer").performTextInput("タスク追加: $title")
                compose.onNodeWithText("送信").performClick()
                waitForTag("task_proposal_open")
                val proposalId = checkNotNull(trial.inbox.pending.value?.proposal).proposalId
                assertTrue(runBlocking { tasks.list() }.isEmpty())

                // A recreated screen offers the same single proposal.
                scenario.recreate()
                waitForTag("task_proposal_open")
                compose.onAllNodesWithTag("task_proposal_open").assertCountEquals(1)
                compose.onNodeWithTag("task_proposal_open").performClick()
                waitForTag("task_proposal_approve")

                // And keeps the same open review, with nothing of it in saved state.
                var saved = ByteArray(0)
                scenario.onActivity { activity ->
                    val state = Bundle()
                    instrumentation.callActivityOnSaveInstanceState(activity, state)
                    val parcel = Parcel.obtain()
                    parcel.writeBundle(state)
                    saved = parcel.marshall()
                    parcel.recycle()
                }
                assertFalse(saved.toString(Charsets.UTF_16LE).contains(title))
                scenario.recreate()
                waitForTag("task_proposal_approve")
                compose.onNodeWithTag("task_proposal_approve").performScrollTo().performClick()
                compose.waitUntil(30_000) {
                    runBlocking { gate.status(proposalId) }?.result == CoreProposalResult.SUCCEEDED
                }
                compose.waitUntil(30_000) {
                    runCatching { compose.onNodeWithTag("task_proposal_close").assertIsEnabled() }.isSuccess
                }
                compose.onNodeWithTag("task_proposal_close").performScrollTo().performClick()

                var messages = emptyList<String>()
                scenario.onActivity { activity ->
                    messages = (activity as MainActivity).chatViewModel.state.value.conversation.messages.map { it.text }
                }
                assertEquals(listOf("タスク追加: $title", TRIAL_PROPOSAL_REPLY), messages)

                waitForTag("destination_tasks")
                compose.onNodeWithTag("destination_tasks").performClick()
                compose.waitUntil(30_000) {
                    compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(title).assertIsDisplayed()

                assertEquals(listOf(title), runBlocking { tasks.list() }.map { it.title })

                completeThroughChat(trial, gate, tasks, title)

                File(context.noBackupFilesDir, "serea-core").listFiles().orEmpty().forEach { file ->
                    assertFalse(file.name, file.readBytes().toString(Charsets.ISO_8859_1).contains(title))
                }
                assertFalse(readLogcat().contains(title))
            } finally {
                scenario.close()
                runBlocking { withContext(Dispatchers.Main) { TaskProposalTrialRuntime.shutdown() } }
            }
        }

    /** Completes the task just added, through the same screens and real Core. */
    private fun completeThroughChat(
        trial: TaskProposalTrialSession,
        gate: CoreGatedTaskProposalRepository,
        tasks: EncryptedTaskRepository,
        title: String,
    ) {
        waitForTag("destination_chat")
        compose.onNodeWithTag("destination_chat").performClick()
        compose.waitUntil(30_000) {
            runCatching { compose.onNodeWithTag("chat-composer").assertIsEnabled() }.isSuccess
        }
        compose.onNodeWithTag("chat-composer").performTextInput("タスク完了: $title")
        compose.onNodeWithText("送信").performClick()
        waitForTag("task_proposal_open")
        compose.onNodeWithTag("task_proposal_open").performClick()
        waitForTag("task_proposal_approve")
        val proposalId = checkNotNull(trial.review.value).snapshot.proposal.proposalId
        assertEquals(TaskStatus.TODO, runBlocking { tasks.list() }.single().status)

        compose.onNodeWithTag("task_proposal_approve").performScrollTo().performClick()
        compose.waitUntil(30_000) {
            runBlocking { gate.status(proposalId) }?.result == CoreProposalResult.SUCCEEDED
        }
        compose.waitUntil(30_000) {
            runCatching { compose.onNodeWithTag("task_proposal_close").assertIsEnabled() }.isSuccess
        }
        compose.onNodeWithTag("task_proposal_close").performScrollTo().performClick()
        assertEquals(TaskStatus.COMPLETED, runBlocking { tasks.list() }.single().status)
    }

    private fun waitForTag(tag: String) = compose.waitUntil(30_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    private fun readLogcat(): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("logcat -d"),
    ).use { it.readBytes().toString(Charsets.UTF_8) }

}

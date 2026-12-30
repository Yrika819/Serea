package app.serea.android.tasks

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.TaskProposalReviewScreen
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepository
import app.serea.android.assistant.taskproposal.core.CoreProposalResult
import app.serea.android.assistant.taskproposal.core.TaskDaoProposalLedger
import app.serea.android.core.EmbeddedCoreAdapter
import app.serea.android.core.EmbeddedCoreTaskProposalPort
import app.serea.android.core.EmbeddedCoreTestLock
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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
            } finally {
                scope.cancel()
                database.close()
                adapter.close().get(10, TimeUnit.SECONDS)
            }
        }
}

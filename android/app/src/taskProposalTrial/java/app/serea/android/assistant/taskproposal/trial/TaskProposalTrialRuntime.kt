package app.serea.android.assistant.taskproposal.trial

import android.content.Context
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepository
import app.serea.android.assistant.taskproposal.core.TaskDaoProposalLedger
import app.serea.android.core.EmbeddedCoreAdapter
import app.serea.android.core.EmbeddedCoreTaskProposalPort
import app.serea.android.tasks.EncryptedTaskRepository
import app.serea.android.tasks.KeystoreTaskCipher
import app.serea.android.tasks.TasksDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.await

/**
 * Connects the trial session to the real Core and task book, once per process.
 * Core opens on its own thread, so no screen waits for it. Call on the main
 * thread.
 */
internal object TaskProposalTrialRuntime {
    private class Running(val core: EmbeddedCoreAdapter, val session: TaskProposalTrialSession)

    private var running: Running? = null

    fun session(context: Context): TaskProposalTrialSession =
        (running ?: start(context.applicationContext).also { running = it }).session

    private fun start(context: Context): Running {
        val core = EmbeddedCoreAdapter(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        return Running(core, TaskProposalTrialSession(scope) { openGate(context, core, scope) })
    }

    private suspend fun openGate(
        context: Context,
        core: EmbeddedCoreAdapter,
        scope: CoroutineScope,
    ): CoreGatedTaskProposalRepository {
        val handle = core.initialize().await()
        val dao = TasksDatabase.open(context).taskDao()
        val tasks = EncryptedTaskRepository(dao, KeystoreTaskCipher())
        return CoreGatedTaskProposalRepository.open(
            EmbeddedCoreTaskProposalPort(handle), tasks, tasks, TaskDaoProposalLedger(dao), scope,
        )
    }

    /** For tests in one process: lets go of Core so that it can be opened again. */
    suspend fun shutdown() {
        val stopped = running ?: return
        running = null
        stopped.session.scope.cancel()
        stopped.core.close().await()
    }
}

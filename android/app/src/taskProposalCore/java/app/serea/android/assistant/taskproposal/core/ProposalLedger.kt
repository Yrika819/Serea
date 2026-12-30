package app.serea.android.assistant.taskproposal.core

import app.serea.android.tasks.ProposalReceiptRow
import app.serea.android.tasks.TaskDao
import kotlin.coroutines.cancellation.CancellationException

/** What the task book says about one proposal. */
internal enum class LedgerEntry { NONE, WRITTEN, NOT_WRITTEN }

/**
 * The task book's own record of each proposal: its `proposal_receipts` row. A
 * row names either the task that was written or the fact that none ever will
 * be. The proposal id is the primary key and the write inserts its row in the
 * same transaction as the task, so only one of the two can ever be saved.
 */
internal interface ProposalLedger {
    suspend fun read(proposalId: String): LedgerEntry

    /** Saves "not written" unless a row exists, and returns what the row says. */
    suspend fun markNotWritten(proposalId: String): LedgerEntry
}

/** Stored where a task id would be. Task ids are UUIDs, so this cannot be one. */
internal const val NOT_WRITTEN_TASK_ID = "not-written"

internal class TaskDaoProposalLedger(private val dao: TaskDao) : ProposalLedger {
    override suspend fun read(proposalId: String): LedgerEntry =
        when (dao.receipt(proposalId)?.taskId) {
            null -> LedgerEntry.NONE
            NOT_WRITTEN_TASK_ID -> LedgerEntry.NOT_WRITTEN
            else -> LedgerEntry.WRITTEN
        }

    override suspend fun markNotWritten(proposalId: String): LedgerEntry {
        try {
            dao.insertReceipt(ProposalReceiptRow(proposalId, NOT_WRITTEN_TASK_ID))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Either a row was already there, or nothing could be saved.
            return read(proposalId).takeIf { it != LedgerEntry.NONE } ?: throw error
        }
        return read(proposalId)
    }
}

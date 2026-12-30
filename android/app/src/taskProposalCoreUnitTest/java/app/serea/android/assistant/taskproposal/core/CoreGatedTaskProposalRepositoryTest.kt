package app.serea.android.assistant.taskproposal.core

import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.TaskProposalReviewSession
import app.serea.android.tasks.EncryptedTaskRepository
import app.serea.android.tasks.InvalidTaskException
import app.serea.android.tasks.ProposalReceiptRow
import app.serea.android.tasks.TaskCipher
import app.serea.android.tasks.TaskConflictException
import app.serea.android.tasks.TaskDao
import app.serea.android.tasks.TaskDraft
import app.serea.android.tasks.TaskProposal
import app.serea.android.tasks.TaskProposalConfirmer
import app.serea.android.tasks.TaskProposalOperation
import app.serea.android.tasks.TaskRow
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreGatedTaskProposalRepositoryTest {
    private class MemoryDao : TaskDao {
        val rows = linkedMapOf<String, TaskRow>()
        val receipts = linkedMapOf<String, ProposalReceiptRow>()
        var insertFailure: Exception? = null
        var failureAfterCommit: Exception? = null

        override suspend fun allRows() = rows.values.toList()
        override suspend fun row(id: String) = rows[id]
        override suspend fun insert(row: TaskRow) { rows[row.id] = row }
        override suspend fun insertReceipt(row: ProposalReceiptRow) { receipts[row.proposalId] = row }
        override suspend fun receipt(proposalId: String) = receipts[proposalId]
        override suspend fun insertTaskForProposal(task: TaskRow, receipt: ProposalReceiptRow) {
            insertFailure?.let { throw it }
            if (receipt.proposalId in receipts) throw TaskConflictException()
            rows[task.id] = task
            receipts[receipt.proposalId] = receipt
            failureAfterCommit?.let { throw it }
        }
        override suspend fun compareAndSet(id: String, expectedRevision: Long, nextRevision: Long, encrypted: String): Int {
            val row = rows[id]?.takeIf { it.revision == expectedRevision } ?: return 0
            rows[id] = row.copy(revision = nextRevision, encryptedRecord = encrypted)
            return 1
        }
        override suspend fun deleteIfRevisionMatches(id: String, expectedRevision: Long) = 0
        override suspend fun deleteById(id: String) = 0
    }

    private class TestCipher : TaskCipher {
        override fun encrypt(id: String, plaintext: ByteArray): String = Base64.getEncoder().encodeToString(plaintext)
        override fun decrypt(id: String, ciphertext: String): ByteArray = Base64.getDecoder().decode(ciphertext)
    }

    /** Stands in for the bridge with Core's once-only rules. */
    private class FakeCore(private val clock: () -> Instant) : TaskProposalCorePort {
        class Entry(val digest: String, val expiresAt: Long) {
            var state = CoreProposalState.PENDING
            var permitted = false
            var result: CoreProposalResult? = null
        }

        val entries = linkedMapOf<String, Entry>()
        val calls = mutableListOf<String>()
        val arguments = mutableListOf<String>()
        var unavailable = false
        var recordFailures = 0
        var permitLifetime: Duration = Duration.ofMinutes(30)
        private var sessions = 0
        private var session = ""

        /** A reopened Core issues another session value. */
        fun reopen() {
            session = "ses_${++sessions}"
        }

        private fun enter(name: String, vararg values: String) {
            calls += name
            arguments += values
            if (unavailable) throw CoreProposalException(CoreProposalException.Reason.UNAVAILABLE)
        }

        private fun authenticate(presented: String) {
            if (presented != session) throw CoreProposalException(CoreProposalException.Reason.NOT_AUTHENTICATED)
        }

        private fun entry(id: String) = entries.getValue(id)
        private fun Entry.status() = CoreProposalStatus(state, expiresAt, result)

        override suspend fun openSession(): String {
            enter("open")
            reopen()
            return session
        }
        override suspend fun propose(proposalId: String, contentDigest: String): CoreProposalStatus {
            enter("propose", proposalId, contentDigest)
            return entries.getOrPut(proposalId) {
                Entry(contentDigest, clock().plus(Duration.ofMinutes(30)).toEpochMilli())
            }.status()
        }
        override suspend fun status(proposalId: String): CoreProposalStatus? {
            enter("status", proposalId)
            return entries[proposalId]?.status()
        }
        override suspend fun approve(session: String, proposalId: String, contentDigest: String): CoreProposalStatus {
            enter("approve", session, proposalId, contentDigest)
            authenticate(session)
            val entry = entry(proposalId)
            if (entry.digest != contentDigest) throw CoreProposalException(CoreProposalException.Reason.DIGEST_MISMATCH)
            entry.state = CoreProposalState.APPROVED
            return entry.status()
        }
        override suspend fun deny(session: String, proposalId: String): CoreProposalStatus {
            enter("deny", session, proposalId)
            authenticate(session)
            return entry(proposalId).also { it.state = CoreProposalState.DENIED }.status()
        }
        override suspend fun expire(proposalId: String): CoreProposalStatus {
            enter("expire", proposalId)
            return entry(proposalId).status()
        }
        override suspend fun permit(session: String, proposalId: String, contentDigest: String): CoreProposalPermit {
            enter("permit", session, proposalId, contentDigest)
            authenticate(session)
            val entry = entry(proposalId)
            if (entry.permitted) throw CoreProposalException(CoreProposalException.Reason.ALREADY_PERMITTED)
            entry.permitted = true
            entry.result = CoreProposalResult.UNKNOWN
            return CoreProposalPermit(proposalId, contentDigest, "key", clock().plus(permitLifetime).toEpochMilli())
        }
        override suspend fun recordResult(
            session: String,
            proposalId: String,
            contentDigest: String,
            result: CoreProposalResult,
        ): CoreProposalStatus {
            enter("record", session, proposalId, contentDigest, result.name)
            authenticate(session)
            if (recordFailures > 0) {
                recordFailures--
                throw CoreProposalException(CoreProposalException.Reason.UNAVAILABLE)
            }
            val entry = entry(proposalId)
            if (!entry.permitted) throw CoreProposalException(CoreProposalException.Reason.NOT_PERMITTED)
            entry.result = result
            return entry.status()
        }
    }

    private class Fixture {
        var now: Instant = Instant.parse("2027-01-01T00:00:00Z")
        var receiptLookupFails = false
        val dao = MemoryDao()
        private var nextId = 1
        val tasks = EncryptedTaskRepository(dao, TestCipher(), { now }) {
            "00000000-0000-0000-0000-${(nextId++).toString().padStart(12, '0')}"
        }
        val core = FakeCore { now }
        private var seed = 0
        val gate = runBlocking {
            CoreGatedTaskProposalRepository.open(
                core, tasks, tasks,
                { id -> check(!receiptLookupFails) { "disk" }; dao.receipt(id) != null },
                { now }, { it.fill((seed++).toByte()) },
            )
        }

        suspend fun approve(session: TaskProposalReviewSession) =
            session.approve(explicitlyApproved = true, selectedTaskId = null)

        fun resultOf(proposal: TaskProposal) = core.entries.getValue(coreProposalId(proposal.proposalId)).result
    }

    private fun proposal(title: String = "秘密の件名") = TaskProposal(
        operation = TaskProposalOperation.CREATE,
        title = title,
        description = "secret description",
        dueDate = LocalDate.parse("2027-03-04"),
        dueTime = LocalTime.parse("05:06"),
        timeZoneId = "Asia/Tokyo",
    )

    @Test fun approvalAddsExactlyOneTaskAndRecordsSuccess() = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        assertFalse("approve" in f.core.calls)

        assertTrue(f.approve(session) is TaskProposalReviewResult.Approved)

        assertEquals(listOf("秘密の件名"), f.tasks.list().map { it.title })
        assertEquals(listOf("open", "propose", "approve", "permit", "record"), f.core.calls)
        assertEquals(CoreProposalResult.SUCCEEDED, f.resultOf(proposal))
        assertEquals(CoreProposalResult.SUCCEEDED, f.gate.status(proposal.proposalId)?.result)
        assertTrue(f.gate.retryPendingReports().isEmpty())
    }

    @Test fun decliningAddsNothing() = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)

        f.gate.finish(proposal.proposalId, session.decline())

        assertTrue(f.tasks.list().isEmpty())
        assertEquals(listOf("open", "propose", "deny"), f.core.calls)
    }

    @Test fun anExpiredReviewAddsNothing() = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.now = f.now.plus(Duration.ofMinutes(5))

        val result = f.approve(session)
        f.gate.finish(proposal.proposalId, result)

        assertEquals(TaskProposalReviewResult.Expired, result)
        assertTrue(f.tasks.list().isEmpty())
        assertEquals(listOf("open", "propose", "expire"), f.core.calls)
    }

    @Test fun aPermitAtItsExpiryStartsNoWrite() = runBlocking {
        val f = Fixture()
        f.core.permitLifetime = Duration.ZERO
        val proposal = proposal()

        val result = f.approve(f.gate.review(proposal))

        assertEquals(TaskProposalReviewResult.Rejected, result)
        assertTrue(f.tasks.list().isEmpty())
        assertEquals(CoreProposalResult.FAILED, f.resultOf(proposal))
    }

    @Test fun contentThatDiffersFromTheReviewedOneIsNeverWritten() = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        f.gate.review(proposal)
        val changed = proposal.copy(title = "changed after review")

        assertThrows(InvalidTaskException::class.java) {
            runBlocking { TaskProposalConfirmer(f.gate).confirm(changed, explicitlyApproved = true) }
        }
        assertThrows(TaskConflictException::class.java) { runBlocking { f.gate.review(changed) } }
        // A proposal that was never reviewed is refused as well.
        assertThrows(InvalidTaskException::class.java) {
            runBlocking { TaskProposalConfirmer(f.gate).confirm(proposal("other"), explicitlyApproved = true) }
        }

        assertTrue(f.tasks.list().isEmpty())
        assertFalse("approve" in f.core.calls)
    }

    @Test fun aSessionFromAnEarlierCoreAddsNothing() = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.core.reopen()

        assertEquals(TaskProposalReviewResult.Rejected, f.approve(session))

        assertTrue(f.tasks.list().isEmpty())
        assertFalse("permit" in f.core.calls)
    }

    @Test fun approvingOrWritingTwiceKeepsOneTask() = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.approve(session)

        assertEquals(TaskProposalReviewResult.Rejected, f.approve(session))
        TaskProposalConfirmer(f.gate).confirm(proposal, explicitlyApproved = true)
        val secondReview = f.gate.review(proposal)
        f.approve(secondReview)

        assertEquals(1, f.tasks.list().size)
        assertEquals(CoreProposalResult.SUCCEEDED, f.resultOf(proposal))
    }

    @Test fun aReportThatFailsIsRecordedLaterWithoutASecondTask() = runBlocking {
        val f = Fixture()
        f.core.recordFailures = 2
        val proposal = proposal()

        assertTrue(f.approve(f.gate.review(proposal)) is TaskProposalReviewResult.Approved)
        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(proposal))
        assertEquals(setOf(proposal.proposalId), f.gate.retryPendingReports())
        assertTrue(f.gate.retryPendingReports().isEmpty())

        assertEquals(CoreProposalResult.SUCCEEDED, f.resultOf(proposal))
        assertEquals(1, f.tasks.list().size)
        assertEquals(1, f.core.calls.count { it == "permit" })
    }

    @Test fun aWriteThatMayHaveHappenedIsUnknown() = runBlocking {
        val f = Fixture()
        f.dao.insertFailure = IllegalStateException("disk")
        val proposal = proposal()
        val session = f.gate.review(proposal)

        assertEquals(TaskProposalReviewResult.OutcomeUnknown, f.approve(session))

        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(proposal))
        assertEquals(setOf(proposal.proposalId), f.gate.retryPendingReports())
        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(proposal))
        assertTrue(f.tasks.list().isEmpty())
    }

    @Test fun aRolledBackWriteIsFailed() = runBlocking {
        val f = Fixture()
        f.dao.insertFailure = TaskConflictException()
        val proposal = proposal()

        assertEquals(TaskProposalReviewResult.Conflict, f.approve(f.gate.review(proposal)))

        assertEquals(CoreProposalResult.FAILED, f.resultOf(proposal))
        assertTrue(f.tasks.list().isEmpty())
    }

    @Test fun anErrorAfterTheCommitIsSuccess() = runBlocking {
        val f = Fixture()
        f.dao.failureAfterCommit = IllegalStateException("after commit")
        val proposal = proposal()

        assertTrue(f.approve(f.gate.review(proposal)) is TaskProposalReviewResult.Approved)

        assertEquals(CoreProposalResult.SUCCEEDED, f.resultOf(proposal))
        assertEquals(1, f.tasks.list().size)
    }

    @Test fun anUnreadableReceiptIsUnknownUntilItCanBeRead() = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.dao.failureAfterCommit = IllegalStateException("after commit")
        f.receiptLookupFails = true

        assertEquals(TaskProposalReviewResult.OutcomeUnknown, f.approve(session))
        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(proposal))

        f.receiptLookupFails = false
        assertTrue(f.gate.retryPendingReports().isEmpty())
        assertEquals(CoreProposalResult.SUCCEEDED, f.resultOf(proposal))
        assertEquals(1, f.tasks.list().size)
    }

    @Test fun onlyIdentifiersAndDigestsReachCore() = runBlocking {
        val f = Fixture()
        val first = proposal()
        val second = proposal()
        f.approve(f.gate.review(first))
        val declined = f.gate.review(second)
        f.gate.finish(second.proposalId, declined.decline())

        val sent = f.core.arguments.joinToString("\n")
        listOf("秘密の件名", "secret description", "2027-03-04", "05:06", "Asia/Tokyo").forEach {
            assertFalse(it, sent.contains(it))
        }
        // The same content gives a different digest for every proposal.
        assertNotEquals(
            f.core.entries.getValue(coreProposalId(first.proposalId)).digest,
            f.core.entries.getValue(coreProposalId(second.proposalId)).digest,
        )
    }

    @Test fun manualTasksWorkWhenCoreIsUnavailable() = runBlocking {
        val f = Fixture()
        val session = f.gate.review(proposal())
        f.core.unavailable = true
        val callsBefore = f.core.calls.size

        val manual = f.gate.create(TaskDraft("typed by hand"))
        f.gate.complete(manual.id, manual.revision)
        assertEquals(callsBefore, f.core.calls.size)

        assertEquals(TaskProposalReviewResult.Rejected, f.approve(session))
        assertThrows(CoreProposalException::class.java) { runBlocking { f.gate.review(proposal()) } }
        assertThrows(CoreProposalException::class.java) {
            runBlocking {
                CoreGatedTaskProposalRepository.open(f.core, f.tasks, f.tasks, { false })
            }
        }
        assertEquals("typed by hand", f.tasks.create(TaskDraft("typed by hand")).title)
        assertTrue(f.dao.receipts.isEmpty())
    }

    @Test fun theUnguardedProposalWriteIsClosed() {
        val f = Fixture()
        assertThrows(SecurityException::class.java) {
            runBlocking { f.gate.createFromApprovedProposal(TaskDraft("x"), proposal().proposalId) }
        }
        assertTrue(f.dao.rows.isEmpty())
    }

    @Test fun coreIdsKeepAll128Bits() {
        assertEquals("prop_00000000000000000000000000", coreProposalId("00000000-0000-0000-0000-000000000000"))
        assertEquals("prop_7ZZZZZZZZZZZZZZZZZZZZZZZZZ", coreProposalId("ffffffff-ffff-ffff-ffff-ffffffffffff"))
        assertEquals("prop_00000000000000000000000001", coreProposalId("00000000-0000-0000-0000-000000000001"))
        assertEquals("prop_40000000000000000000000000", coreProposalId("80000000-0000-0000-0000-000000000000"))
    }
}

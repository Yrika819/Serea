package app.serea.android.assistant.taskproposal.core

import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.TaskProposalReviewSession
import app.serea.android.assistant.taskproposal.TaskProposalReviewStatus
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreGatedTaskProposalRepositoryTest {
    private val scopes = mutableListOf<CoroutineScope>()

    @After fun stopWatchingReviews() = scopes.forEach { it.cancel() }

    /** Ends the "process": no handler for ordinary failures catches it. */
    private class Killed : Error()

    /** The primary key and the task-plus-receipt transaction are atomic, as in Room. */
    internal class MemoryDao : TaskDao {
        val rows = linkedMapOf<String, TaskRow>()
        val receipts = linkedMapOf<String, ProposalReceiptRow>()
        var insertFailure: Exception? = null
        var failureAfterCommit: Exception? = null
        var killBeforeWrite = false

        override suspend fun allRows() = rows.values.toList()
        override suspend fun row(id: String) = rows[id]
        override suspend fun insert(row: TaskRow) { rows[row.id] = row }
        override suspend fun insertReceipt(row: ProposalReceiptRow) = synchronized(this) {
            check(row.proposalId !in receipts) { "UNIQUE constraint failed" }
            receipts[row.proposalId] = row
        }
        override suspend fun receipt(proposalId: String) = receipts[proposalId]
        override suspend fun insertTaskForProposal(task: TaskRow, receipt: ProposalReceiptRow) {
            if (killBeforeWrite) throw Killed()
            insertFailure?.let { throw it }
            synchronized(this) {
                if (receipt.proposalId in receipts) throw TaskConflictException()
                rows[task.id] = task
                receipts[receipt.proposalId] = receipt
            }
            failureAfterCommit?.let { throw it }
        }
        override suspend fun compareAndSet(id: String, expectedRevision: Long, nextRevision: Long, encrypted: String): Int {
            if (killBeforeWrite) throw Killed()
            insertFailure?.let { throw it }
            val row = rows[id]?.takeIf { it.revision == expectedRevision } ?: return 0
            rows[id] = row.copy(revision = nextRevision, encryptedRecord = encrypted)
            return 1
        }
        override suspend fun deleteIfRevisionMatches(id: String, expectedRevision: Long): Int {
            if (rows[id]?.revision != expectedRevision) return 0
            rows.remove(id)
            return 1
        }
        override suspend fun deleteById(id: String) = 0
    }

    internal class TestCipher : TaskCipher {
        override fun encrypt(id: String, plaintext: ByteArray): String = Base64.getEncoder().encodeToString(plaintext)
        override fun decrypt(id: String, ciphertext: String): ByteArray = Base64.getDecoder().decode(ciphertext)
    }

    /** Stands in for the bridge with Core's once-only rules. */
    internal class FakeCore(private val clock: () -> Instant) : TaskProposalCorePort {
        class Entry(val operation: TaskProposalOperation, val digest: String, val expiresAt: Long) {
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
        /** The process ends when this call is made, before Core does anything. */
        var killAt: String? = null
        var listFails = false
        var permitFails = false
        var permitAnswerIsLost = false
        private var sessions = 0
        private var session = ""

        /** A reopened Core issues another session value. */
        fun reopen() {
            session = "ses_${++sessions}"
        }

        private fun enter(name: String, vararg values: String) {
            calls += name
            arguments += values
            if (killAt == name) throw Killed()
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
        private val CoreClaim.values get() = arrayOf(proposalId, operation.name, contentDigest)

        /** Core refuses another operation as it refuses other content. */
        private fun Entry.require(claim: CoreClaim) {
            if (operation != claim.operation || digest != claim.contentDigest) {
                throw CoreProposalException(CoreProposalException.Reason.DIGEST_MISMATCH)
            }
        }

        override suspend fun propose(claim: CoreClaim): CoreProposalStatus {
            enter("propose", *claim.values)
            return entries.getOrPut(claim.proposalId) {
                Entry(claim.operation, claim.contentDigest, clock().plus(Duration.ofMinutes(30)).toEpochMilli())
            }.status()
        }
        override suspend fun status(proposalId: String): CoreProposalStatus? {
            enter("status", proposalId)
            return entries[proposalId]?.status()
        }
        override suspend fun approve(session: String, claim: CoreClaim): CoreProposalStatus {
            enter("approve", session, *claim.values)
            authenticate(session)
            val entry = entry(claim.proposalId)
            entry.requireNotWithdrawn()
            entry.require(claim)
            entry.state = CoreProposalState.APPROVED
            return entry.status()
        }
        override suspend fun deny(session: String, proposalId: String): CoreProposalStatus {
            enter("deny", session, proposalId)
            authenticate(session)
            return entry(proposalId).also {
                it.requireNotWithdrawn()
                it.state = CoreProposalState.DENIED
            }.status()
        }
        override suspend fun expire(proposalId: String): CoreProposalStatus {
            enter("expire", proposalId)
            return entry(proposalId).status()
        }
        override suspend fun permit(session: String, claim: CoreClaim): CoreProposalPermit {
            enter("permit", session, *claim.values)
            authenticate(session)
            val entry = entry(claim.proposalId)
            entry.requireNotWithdrawn()
            entry.require(claim)
            if (permitFails) throw CoreProposalException(CoreProposalException.Reason.REFUSED)
            if (entry.permitted) throw CoreProposalException(CoreProposalException.Reason.ALREADY_PERMITTED)
            entry.permitted = true
            entry.result = CoreProposalResult.UNKNOWN
            if (permitAnswerIsLost) throw CoreProposalException(CoreProposalException.Reason.UNAVAILABLE)
            return CoreProposalPermit(claim, "key", clock().plus(permitLifetime).toEpochMilli())
        }
        override suspend fun recordResult(
            session: String,
            claim: CoreClaim,
            result: CoreProposalResult,
        ): CoreProposalStatus {
            enter("record", session, *claim.values, result.name)
            authenticate(session)
            if (recordFailures > 0) {
                recordFailures--
                throw CoreProposalException(CoreProposalException.Reason.UNAVAILABLE)
            }
            val entry = entry(claim.proposalId)
            entry.require(claim)
            if (!entry.permitted) throw CoreProposalException(CoreProposalException.Reason.NOT_PERMITTED)
            entry.result = result
            return entry.status()
        }
        override suspend fun withdraw(session: String, proposalId: String): CoreProposalStatus {
            enter("withdraw", session, proposalId)
            authenticate(session)
            val entry = entry(proposalId)
            if (entry.permitted) throw CoreProposalException(CoreProposalException.Reason.ALREADY_PERMITTED)
            if (entry.state == CoreProposalState.PENDING || entry.state == CoreProposalState.APPROVED) {
                entry.state = CoreProposalState.WITHDRAWN
            }
            return entry.status()
        }
        override suspend fun unfinished(session: String, after: String?, limit: Int): List<CoreUnfinishedProposal> {
            enter("unfinished", session)
            authenticate(session)
            if (listFails) throw CoreProposalException(CoreProposalException.Reason.UNAVAILABLE)
            return entries.entries
                .filter { (id, entry) ->
                    (after == null || id > after) &&
                        (entry.state == CoreProposalState.PENDING || entry.state == CoreProposalState.APPROVED) &&
                        (!entry.permitted || entry.result == CoreProposalResult.UNKNOWN)
                }
                .sortedBy { it.key }
                .take(limit)
                .map { (id, entry) ->
                    CoreUnfinishedProposal(id, entry.operation, entry.digest, entry.state, entry.expiresAt, entry.result)
                }
        }

        private fun Entry.requireNotWithdrawn() {
            if (state == CoreProposalState.WITHDRAWN) {
                throw CoreProposalException(CoreProposalException.Reason.WITHDRAWN)
            }
        }
    }

    internal inner class Fixture {
        @Volatile var now: Instant = Instant.parse("2027-01-01T00:00:00Z")
        var receiptLookupFails = false
        var markFails = false
        val dao = MemoryDao()
        private var nextId = 1
        val tasks = EncryptedTaskRepository(dao, TestCipher(), { now }) {
            "00000000-0000-0000-0000-${(nextId++).toString().padStart(12, '0')}"
        }
        val core = FakeCore { now }
        private var seed = 0
        private val stored = TaskDaoProposalLedger(dao)
        val ledger = object : ProposalLedger {
            override suspend fun read(proposalId: String): LedgerEntry {
                check(!receiptLookupFails) { "disk" }
                return stored.read(proposalId)
            }
            override suspend fun markNotWritten(proposalId: String): LedgerEntry {
                check(!markFails) { "disk" }
                return stored.markNotWritten(proposalId)
            }
        }
        var gate = runBlocking { open() }

        private suspend fun open() = CoreGatedTaskProposalRepository.open(
            core, tasks, tasks, ledger,
            CoroutineScope(SupervisorJob()).also { scopes += it },
            { now }, { it.fill((seed++).toByte()) },
        )

        /** A new process: Core, the task book and nothing else survive. */
        suspend fun restart() {
            scopes.forEach { it.cancel() }
            core.killAt = null
            dao.killBeforeWrite = false
            gate = open()
        }

        /** A start that ends while it is still settling the leftovers. */
        suspend fun startWithoutClearingFaults() {
            scopes.forEach { it.cancel() }
            gate = open()
        }

        /** A start at which no report can be recorded. */
        suspend fun restartWithFailingReports() {
            core.recordFailures = Int.MAX_VALUE
            restart()
        }

        suspend fun approve(session: TaskProposalReviewSession) =
            session.approve(explicitlyApproved = true, selectedTaskId = null)

        /** Approves and lets the "process" end wherever it was told to. */
        suspend fun approveUntilKilled(session: TaskProposalReviewSession) {
            try {
                approve(session)
                throw AssertionError("The process was expected to end.")
            } catch (_: Killed) {
            }
        }

        fun entryOf(proposal: TaskProposal) = core.entries.getValue(coreProposalId(proposal.proposalId))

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

    @Test fun approvalAddsExactlyOneTaskAndRecordsSuccess(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        assertFalse("approve" in f.core.calls)

        assertTrue(f.approve(session) is TaskProposalReviewResult.Approved)

        assertEquals(listOf("秘密の件名"), f.tasks.list().map { it.title })
        assertEquals(listOf("open", "unfinished", "propose", "approve", "permit", "record"), f.core.calls)
        assertEquals(CoreProposalResult.SUCCEEDED, f.resultOf(proposal))
        assertEquals(CoreProposalResult.SUCCEEDED, f.gate.status(proposal.proposalId)?.result)
        assertTrue(f.gate.retryPendingReports().isEmpty())
    }

    @Test fun decliningAddsNothing(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)

        f.gate.finish(proposal.proposalId, session.decline())

        assertTrue(f.tasks.list().isEmpty())
        assertEquals(listOf("open", "unfinished", "propose", "deny"), f.core.calls)
    }

    @Test fun anExpiredReviewAddsNothing(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.now = f.now.plus(Duration.ofMinutes(5))

        val result = f.approve(session)
        f.gate.finish(proposal.proposalId, result)

        assertEquals(TaskProposalReviewResult.Expired, result)
        assertTrue(f.tasks.list().isEmpty())
        assertEquals(CoreProposalState.WITHDRAWN, f.entryOf(proposal).state)
        assertFalse("deny" in f.core.calls)
    }

    @Test fun aPermitAtItsExpiryStartsNoWrite(): Unit = runBlocking {
        val f = Fixture()
        f.core.permitLifetime = Duration.ZERO
        val proposal = proposal()

        val result = f.approve(f.gate.review(proposal))

        assertEquals(TaskProposalReviewResult.Rejected, result)
        assertTrue(f.tasks.list().isEmpty())
        assertEquals(CoreProposalResult.FAILED, f.resultOf(proposal))
    }

    @Test fun contentThatDiffersFromTheReviewedOneIsNeverWritten(): Unit = runBlocking {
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

    @Test fun aSessionFromAnEarlierCoreAddsNothing(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.core.reopen()

        assertEquals(TaskProposalReviewResult.Rejected, f.approve(session))

        assertTrue(f.tasks.list().isEmpty())
        assertFalse("permit" in f.core.calls)
    }

    @Test fun approvingOrWritingTwiceKeepsOneTask(): Unit = runBlocking {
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

    @Test fun aReportThatFailsIsRecordedLaterWithoutASecondTask(): Unit = runBlocking {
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

    @Test fun aWriteThatMayHaveHappenedIsUnknown(): Unit = runBlocking {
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

    @Test fun aRolledBackWriteIsFailed(): Unit = runBlocking {
        val f = Fixture()
        f.dao.insertFailure = TaskConflictException()
        val proposal = proposal()

        assertEquals(TaskProposalReviewResult.Conflict, f.approve(f.gate.review(proposal)))

        assertEquals(CoreProposalResult.FAILED, f.resultOf(proposal))
        assertTrue(f.tasks.list().isEmpty())
    }

    @Test fun anErrorAfterTheCommitIsSuccess(): Unit = runBlocking {
        val f = Fixture()
        f.dao.failureAfterCommit = IllegalStateException("after commit")
        val proposal = proposal()

        assertTrue(f.approve(f.gate.review(proposal)) is TaskProposalReviewResult.Approved)

        assertEquals(CoreProposalResult.SUCCEEDED, f.resultOf(proposal))
        assertEquals(1, f.tasks.list().size)
    }

    @Test fun anUnreadableReceiptIsUnknownUntilItCanBeRead(): Unit = runBlocking {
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

    @Test fun onlyIdentifiersAndDigestsReachCore(): Unit = runBlocking {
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

    @Test fun manualTasksWorkWhenCoreIsUnavailable(): Unit = runBlocking {
        val f = Fixture()
        val session = f.gate.review(proposal())
        f.core.unavailable = true
        val callsBefore = f.core.calls.size

        val manual = f.gate.create(TaskDraft("typed by hand"))
        f.gate.complete(manual.id, manual.revision)
        assertEquals(callsBefore, f.core.calls.size)

        assertEquals(TaskProposalReviewResult.Rejected, f.approve(session))
        assertThrows(CoreProposalException::class.java) { runBlocking { f.gate.review(proposal()) } }
        assertThrows(CoreProposalException::class.java) { runBlocking { f.restart() } }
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

    // ---- Recovery after the process ended ----

    /** After any restart the task book and Core must tell the same story. */
    private suspend fun assertRecovered(f: Fixture, proposal: TaskProposal, tasks: Int, result: CoreProposalResult?) {
        repeat(2) {
            f.restart()
            val entry = f.entryOf(proposal)
            assertEquals(tasks, f.tasks.list().size)
            assertEquals(result, entry.result)
            if (result == null) assertEquals(CoreProposalState.WITHDRAWN, entry.state)
        }
    }

    @Test fun endingAfterTheProposalWithdrawsIt(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        f.gate.review(proposal)

        assertRecovered(f, proposal, tasks = 0, result = null)
        assertTrue(f.dao.receipts.isEmpty())
    }

    @Test fun endingAfterTheApprovalWithdrawsIt(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.core.killAt = "permit"
        f.approveUntilKilled(session)
        assertEquals(CoreProposalState.APPROVED, f.entryOf(proposal).state)

        assertRecovered(f, proposal, tasks = 0, result = null)
        assertEquals(1, f.core.calls.count { it == "permit" })
    }

    @Test fun endingAfterThePermitBeforeTheWriteIsFailedForGood(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.dao.killBeforeWrite = true
        f.approveUntilKilled(session)
        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(proposal))

        assertRecovered(f, proposal, tasks = 0, result = CoreProposalResult.FAILED)

        // The saved mark stops every later write of this proposal.
        assertEquals(NOT_WRITTEN_TASK_ID, f.dao.receipts.getValue(proposal.proposalId).taskId)
        assertThrows(TaskConflictException::class.java) {
            runBlocking { f.tasks.createFromApprovedProposal(TaskDraft("late"), proposal.proposalId) }
        }
        assertTrue(f.tasks.list().isEmpty())
        assertEquals(1, f.core.calls.count { it == "permit" })
    }

    @Test fun endingAfterTheWriteBeforeTheReportIsSuccess(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.core.killAt = "record"
        f.approveUntilKilled(session)
        assertEquals(1, f.tasks.list().size)
        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(proposal))

        assertRecovered(f, proposal, tasks = 1, result = CoreProposalResult.SUCCEEDED)
    }

    @Test fun endingAfterTheMarkBeforeTheReportIsFailed(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.dao.killBeforeWrite = true
        f.approveUntilKilled(session)
        // The next start saves the mark and ends before it can report it.
        f.core.killAt = "record"
        assertThrows(Killed::class.java) {
            runBlocking {
                CoreGatedTaskProposalRepository.open(
                    f.core, f.tasks, f.tasks, f.ledger, CoroutineScope(SupervisorJob()).also { scopes += it },
                )
            }
        }
        assertEquals(LedgerEntry.NOT_WRITTEN, f.ledger.read(proposal.proposalId))
        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(proposal))

        assertRecovered(f, proposal, tasks = 0, result = CoreProposalResult.FAILED)
    }

    @Test fun recoveryThatIsItselfInterruptedEndsTheSameWay(): Unit = runBlocking {
        val f = Fixture()
        val proposals = List(3) { proposal() }
        proposals.forEach { f.gate.review(it) }
        f.core.killAt = "withdraw"
        assertThrows(Killed::class.java) { runBlocking { f.startWithoutClearingFaults() } }

        f.restart()

        proposals.forEach { assertEquals(CoreProposalState.WITHDRAWN, f.entryOf(it).state) }
        assertTrue(f.tasks.list().isEmpty())
    }

    @Test fun recoveryReadsEveryPage(): Unit = runBlocking {
        val f = Fixture()
        val proposals = List(70) { proposal() }
        proposals.forEach { f.gate.review(it) }

        f.restart()

        proposals.forEach { assertEquals(CoreProposalState.WITHDRAWN, f.entryOf(it).state) }
    }

    @Test fun whatCannotBeReadOrSavedStaysUnknownUntilALaterStart(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)
        f.dao.killBeforeWrite = true
        f.approveUntilKilled(session)

        f.receiptLookupFails = true
        f.restart()
        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(proposal))
        f.receiptLookupFails = false

        f.markFails = true
        f.restart()
        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(proposal))
        assertTrue(f.dao.receipts.isEmpty())
        f.markFails = false

        assertRecovered(f, proposal, tasks = 0, result = CoreProposalResult.FAILED)
    }

    @Test fun aClockThatMovedBackwardsIsRecordedLater(): Unit = runBlocking {
        val f = Fixture()
        val written = proposal()
        val unwritten = proposal()
        val first = f.gate.review(written)
        f.core.killAt = "record"
        f.approveUntilKilled(first)
        f.restartWithFailingReports()
        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(written))
        f.core.recordFailures = 0
        val second = f.gate.review(unwritten)
        f.dao.killBeforeWrite = true
        f.approveUntilKilled(second)
        f.restartWithFailingReports()
        assertEquals(CoreProposalResult.UNKNOWN, f.resultOf(unwritten))
        f.core.recordFailures = 0

        f.restart()

        assertEquals(CoreProposalResult.SUCCEEDED, f.resultOf(written))
        assertEquals(CoreProposalResult.FAILED, f.resultOf(unwritten))
        assertEquals(1, f.tasks.list().size)
    }

    @Test fun aListThatCannotBeReadHoldsNewProposalsAndLeavesManualTasksAlone(): Unit = runBlocking {
        val f = Fixture()
        val left = proposal()
        f.gate.review(left)
        f.core.listFails = true
        f.restart()

        assertThrows(CoreProposalException::class.java) { runBlocking { f.gate.review(proposal()) } }
        assertEquals("typed by hand", f.gate.create(TaskDraft("typed by hand")).title)
        assertEquals(1, f.core.calls.count { it == "propose" })

        f.core.listFails = false
        val next = proposal()
        f.approve(f.gate.review(next))
        assertEquals(CoreProposalState.WITHDRAWN, f.entryOf(left).state)
        assertEquals(CoreProposalResult.SUCCEEDED, f.resultOf(next))
    }

    @Test fun recoverySendsNoContentToCore(): Unit = runBlocking {
        val f = Fixture()
        val session = f.gate.review(proposal())
        f.dao.killBeforeWrite = true
        f.approveUntilKilled(session)
        f.core.arguments.clear()

        f.restart()

        val sent = f.core.arguments.joinToString("\n")
        assertTrue(sent.isNotEmpty())
        listOf("秘密の件名", "secret description", "2027-03-04", "05:06", "Asia/Tokyo").forEach {
            assertFalse(it, sent.contains(it))
        }
    }

    // ---- Endings in the same process ----

    @Test fun aReviewThatExpiresOnScreenIsWithdrawn(): Unit = runBlocking {
        val f = Fixture()
        val proposal = proposal()
        val session = f.gate.review(proposal)

        f.now = f.now.plus(Duration.ofMinutes(5))

        withTimeout(10_000) {
            while (f.entryOf(proposal).state != CoreProposalState.WITHDRAWN) delay(50)
        }
        assertEquals(TaskProposalReviewStatus.EXPIRED, session.status)
        assertThrows(TaskConflictException::class.java) { runBlocking { f.gate.review(proposal) } }
    }

    @Test fun aRefusedPermitLeavesNothingWaiting(): Unit = runBlocking {
        val f = Fixture()
        f.core.permitFails = true
        val proposal = proposal()

        assertEquals(TaskProposalReviewResult.Rejected, f.approve(f.gate.review(proposal)))

        assertEquals(CoreProposalState.WITHDRAWN, f.entryOf(proposal).state)
        assertTrue(f.tasks.list().isEmpty())
    }

    @Test fun aPermitWhoseAnswerWasLostIsMarkedAndFailed(): Unit = runBlocking {
        val f = Fixture()
        f.core.permitAnswerIsLost = true
        val proposal = proposal()

        assertEquals(TaskProposalReviewResult.Rejected, f.approve(f.gate.review(proposal)))

        assertEquals(CoreProposalResult.FAILED, f.resultOf(proposal))
        assertEquals(LedgerEntry.NOT_WRITTEN, f.ledger.read(proposal.proposalId))
        assertTrue(f.tasks.list().isEmpty())
    }

    @Test fun aWriteAndTheMarkAtTheSameTimeLetOnlyOneThrough(): Unit = runBlocking {
        val f = Fixture()
        repeat(200) { round ->
            val id = proposal().proposalId
            val before = f.dao.rows.size
            val (written, marked) = listOf(
                async(Dispatchers.Default) {
                    runCatching { f.tasks.createFromApprovedProposal(TaskDraft("race $round"), id) }.isSuccess
                },
                async(Dispatchers.Default) { f.ledger.markNotWritten(id) == LedgerEntry.NOT_WRITTEN },
            ).awaitAll()
            assertTrue("exactly one side wins", written != marked)
            assertEquals(before + if (written) 1 else 0, f.dao.rows.size)
            assertEquals(if (written) LedgerEntry.WRITTEN else LedgerEntry.NOT_WRITTEN, f.ledger.read(id))
        }
    }

    @Test fun androidIdsAreRestoredFromCoreIds() {
        listOf(
            "00000000-0000-0000-0000-000000000000",
            "ffffffff-ffff-ffff-ffff-ffffffffffff",
            "80000000-0000-0000-0000-000000000001",
            "1b4e28ba-2fa1-41d2-883f-0016d3cca427",
        ).forEach { assertEquals(it, androidProposalId(coreProposalId(it))) }
        assertNull(androidProposalId("prop_80000000000000000000000000"))
        assertNull(androidProposalId("prop_short"))
        assertNull(androidProposalId("tsk_00000000000000000000000000"))
    }

    @Test fun coreIdsKeepAll128Bits() {
        assertEquals("prop_00000000000000000000000000", coreProposalId("00000000-0000-0000-0000-000000000000"))
        assertEquals("prop_7ZZZZZZZZZZZZZZZZZZZZZZZZZ", coreProposalId("ffffffff-ffff-ffff-ffff-ffffffffffff"))
        assertEquals("prop_00000000000000000000000001", coreProposalId("00000000-0000-0000-0000-000000000001"))
        assertEquals("prop_40000000000000000000000000", coreProposalId("80000000-0000-0000-0000-000000000000"))
    }
}

package app.serea.android.tasks

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

/**
 * The task book, the screen's view model and the alarm reconciliation together:
 * what is armed must follow what is stored.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskReminderConsistencyTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setMain() = Dispatchers.setMain(dispatcher)

    @After fun resetMain() = Dispatchers.resetMain()

    private val now = Instant.parse("2027-01-01T00:00:00Z")

    private class MemoryDao : TaskDao {
        val rows = linkedMapOf<String, TaskRow>()
        private val receipts = linkedMapOf<String, ProposalReceiptRow>()
        override suspend fun allRows() = synchronized(rows) { rows.values.toList() }
        override suspend fun row(id: String) = synchronized(rows) { rows[id] }
        override suspend fun insert(row: TaskRow) = synchronized(rows) {
            if (rows.containsKey(row.id)) throw TaskConflictException()
            rows[row.id] = row
        }
        override suspend fun insertReceipt(row: ProposalReceiptRow) = synchronized(rows) {
            receipts[row.proposalId] = row
        }
        override suspend fun receipt(proposalId: String) = synchronized(rows) { receipts[proposalId] }
        override suspend fun compareAndSet(id: String, expectedRevision: Long, nextRevision: Long, encrypted: String) =
            synchronized(rows) {
                val row = rows[id]
                if (row == null || row.revision != expectedRevision) {
                    0
                } else {
                    rows[id] = row.copy(revision = nextRevision, encryptedRecord = encrypted)
                    1
                }
            }
        override suspend fun deleteIfRevisionMatches(id: String, expectedRevision: Long) = synchronized(rows) {
            if (rows[id]?.revision == expectedRevision) {
                rows.remove(id)
                1
            } else {
                0
            }
        }
        override suspend fun deleteById(id: String) = synchronized(rows) { if (rows.remove(id) != null) 1 else 0 }
    }

    private class PlainCipher : TaskCipher {
        override fun encrypt(id: String, plaintext: ByteArray): String =
            java.util.Base64.getEncoder().encodeToString(plaintext)
        override fun decrypt(id: String, ciphertext: String): ByteArray =
            java.util.Base64.getDecoder().decode(ciphertext)
    }

    /** Lets a test stop between the store and the caller. */
    private class HeldRepository(private val store: TaskRepository) : TaskRepository by store {
        /** The next list is read at once and handed over only when this completes. */
        var holdNextList: CompletableDeferred<Unit>? = null

        /** The next write is stored at once and returns only when this completes. */
        var holdAfterWrite: CompletableDeferred<Unit>? = null

        override suspend fun list(): List<Task> {
            val hold = holdNextList.also { holdNextList = null }
            val read = store.list()
            hold?.await()
            return read
        }

        override suspend fun create(draft: TaskDraft) = store.create(draft).also { afterWrite() }
        override suspend fun complete(id: String, expectedRevision: Long) =
            store.complete(id, expectedRevision).also { afterWrite() }
        override suspend fun delete(id: String, expectedRevision: Long) {
            store.delete(id, expectedRevision)
            afterWrite()
        }

        private suspend fun afterWrite() {
            holdAfterWrite.also { holdAfterWrite = null }?.await()
        }
    }

    /** What AlarmManager would hold. */
    private class Alarms : TaskDeadlineReminderBackend {
        val armed = ConcurrentHashMap<String, Long>()
        override fun schedule(plan: TaskDeadlineReminderPlan) {
            armed[plan.taskId] = plan.triggerAtEpochMillis
        }
        override fun cancel(taskId: String) {
            armed.remove(taskId)
        }
        override fun dismissNotification(taskId: String) = Unit
    }

    private class Index : TaskDeadlineReminderIndex {
        @Volatile private var plans = emptySet<TaskDeadlineReminderPlan>()
        override fun read() = plans
        override fun replace(plans: Set<TaskDeadlineReminderPlan>) {
            this.plans = plans
        }
    }

    private val dao = MemoryDao()
    private val ids = AtomicInteger()
    private val store = EncryptedTaskRepository(dao, PlainCipher(), { now }) {
        "00000000-0000-0000-0000-%012d".format(ids.incrementAndGet())
    }
    private val repository = HeldRepository(store)
    private val alarms = Alarms()
    private val reminders = TaskDeadlineReminderCoordinator(Index(), alarms)

    private val screens = ViewModelStore()

    private fun screen(key: String = "screen"): TaskViewModel = ViewModelProvider(
        screens,
        TaskViewModel.factory(repository, { now }, dispatcher, reminders),
    )[key, TaskViewModel::class.java]

    private fun timed(title: String, day: String = "2027-03-04") = TaskDraft(
        title, dueDate = LocalDate.parse(day), dueTime = LocalTime.parse("05:06"), timeZoneId = "UTC",
    )

    private fun TaskViewModel.add(draft: TaskDraft) {
        addTask()
        save(draft)
    }

    private fun stored(): List<Task> = runBlocking { store.list() }

    // ---- 1: a screen that closes right after a save ----

    @Test fun closingTheScreenRightAfterASaveStillArmsTheAlarm() = runTest(dispatcher) {
        val screen = screen()
        runCurrent()
        repository.holdAfterWrite = CompletableDeferred()
        screen.add(timed("a"))
        runCurrent()
        assertEquals(1, stored().size)

        screens.clear()
        runCurrent()

        assertEquals(setOf(stored().single().id), alarms.armed.keys)
    }

    @Test fun closingTheScreenWhileTheListIsReadAgainStillArmsTheAlarm() = runTest(dispatcher) {
        val screen = screen()
        runCurrent()
        repository.holdNextList = CompletableDeferred()
        screen.add(timed("a"))
        runCurrent()

        screens.clear()
        runCurrent()

        assertEquals(setOf(stored().single().id), alarms.armed.keys)
    }

    @Test fun closingTheScreenAfterACompletionOrADeletionStillCancelsTheAlarm() = runTest(dispatcher) {
        for (finish in listOf<TaskViewModel.(String) -> Unit>(
            { id -> toggleComplete(id) },
            { id ->
                requestDelete(id)
                confirmDelete()
            },
        )) {
            val task = runBlocking { store.create(timed("a")) }
            val screen = screen(task.id)
            runCurrent()
            assertEquals(setOf(task.id), alarms.armed.keys)

            repository.holdAfterWrite = CompletableDeferred()
            screen.finish(task.id)
            runCurrent()
            screens.clear()
            runCurrent()

            assertEquals(emptySet<String>(), alarms.armed.keys)
        }
    }

    @Test fun afterTheProcessEndedTheNextStartArmsTheSavedTask() = runTest(dispatcher) {
        // Stored, and the process ended before any alarm was set.
        val task = runBlocking { store.create(timed("a")) }

        screen()
        runCurrent()

        assertEquals(setOf(task.id), alarms.armed.keys)
    }

    // ---- 2: an older list must not undo a newer one ----

    @Test fun aScreenHoldingAnOlderListDoesNotCancelTheAlarmOfANewTask() = runTest(dispatcher) {
        repository.holdNextList = CompletableDeferred()
        val older = repository.holdNextList!!
        screen("older")
        runCurrent()
        val newer = screen("newer")
        runCurrent()
        newer.add(timed("a"))
        runCurrent()

        older.complete(Unit)
        runCurrent()

        assertEquals(setOf(stored().single().id), alarms.armed.keys)
    }

    @Test fun anOlderListDoesNotBringBackTheAlarmOfACompletedOrDeletedTask() = runTest(dispatcher) {
        for (finish in listOf<TaskViewModel.(String) -> Unit>(
            { id -> toggleComplete(id) },
            { id ->
                requestDelete(id)
                confirmDelete()
            },
        )) {
            val task = runBlocking { store.create(timed("a")) }
            val older = screen("older ${task.id}")
            val newer = screen("newer ${task.id}")
            runCurrent()
            val held = CompletableDeferred<Unit>()
            repository.holdNextList = held
            older.refresh()
            runCurrent()

            newer.finish(task.id)
            runCurrent()
            held.complete(Unit)
            runCurrent()

            assertEquals(emptySet<String>(), alarms.armed.keys)
        }
    }

    @Test fun theSystemReconciliationDoesNotCancelTheAlarmOfATaskAddedWhileItRead() = runTest(dispatcher) {
        val screen = screen()
        runCurrent()
        val held = CompletableDeferred<Unit>()
        repository.holdNextList = held
        launch { reconcileTaskReminders(repository, reminders, { now }, forceReschedule = true) }
        runCurrent()

        screen.add(timed("a"))
        runCurrent()
        held.complete(Unit)
        runCurrent()

        assertEquals(setOf(stored().single().id), alarms.armed.keys)
    }

    /** Real threads: every caller at once must finish, and end with what is stored. */
    @Test fun concurrentReconciliationsAndDeliveriesFinish(): Unit = runBlocking {
        withTimeout(30_000) {
            List(40) { number ->
                async(Dispatchers.Default) {
                    val task = store.create(timed("task $number"))
                    reconcileTaskReminders(store, reminders, { now }, forceReschedule = number % 2 == 0)
                    reminders.notifyOnce(TaskDeadlineReminderPlanner.plan(task, now)!!) { true }
                    if (number % 3 == 0) {
                        store.complete(task.id, task.revision)
                        reconcileTaskReminders(store, reminders, { now }, forceReschedule = false)
                    }
                }
            }.awaitAll()
        }
        assertEquals(
            stored().filter { it.status == TaskStatus.TODO }.map { it.id }.toSet(),
            alarms.armed.keys.toSet(),
        )
    }

    // ---- 3: one stored time that no longer names a single instant ----

    /** A row as an earlier time zone database could have let it be saved. */
    private fun storeAsSaved(id: String, title: String, day: String, time: String, zone: String) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun text(value: String) {
                val encoded = value.toByteArray(Charsets.UTF_8)
                out.writeInt(encoded.size)
                out.write(encoded)
            }
            fun nullable(value: String?) {
                out.writeBoolean(value != null)
                if (value != null) text(value)
            }
            out.writeInt(1)
            text(title)
            text("")
            text("TODO")
            text("NORMAL")
            out.writeLong(now.toEpochMilli())
            out.writeLong(now.toEpochMilli())
            nullable(day)
            nullable(time)
            nullable(zone)
            nullable(null)
        }
        dao.rows[id] = TaskRow(id, 1, PlainCipher().encrypt(id, bytes.toByteArray()))
    }

    private val skipped = "11111111-1111-1111-1111-111111111111"
    private val doubled = "22222222-2222-2222-2222-222222222222"

    /** 02:30 does not happen, and 01:30 happens twice, on these New York days. */
    private fun storeTwoBadTimesAndOneGood(): Task {
        storeAsSaved(skipped, "skipped", "2027-03-14", "02:30", "America/New_York")
        storeAsSaved(doubled, "doubled", "2027-11-07", "01:30", "America/New_York")
        return runBlocking { store.create(timed("good")) }
    }

    @Test fun aBadStoredTimeDoesNotHideTheTaskList(): Unit = runBlocking {
        val good = storeTwoBadTimesAndOneGood()
        val before = dao.rows.toMap()

        val listed = store.list()

        assertEquals(setOf(skipped, doubled, good.id), listed.map { it.id }.toSet())
        assertEquals(LocalTime.parse("02:30"), store.get(skipped)!!.dueTime)
        listed.forEach { it.isOverdue(Instant.parse("2028-01-01T00:00:00Z")) }
        assertNull(store.get(skipped)!!.dueInstantOrNull())
        assertEquals("Reading rewrites nothing.", before, dao.rows.toMap())
    }

    @Test fun onlyTheAlarmsOfTheBadTasksAreLeftOut() = runTest(dispatcher) {
        val good = storeTwoBadTimesAndOneGood()

        val screen = screen()
        runCurrent()

        assertEquals(setOf(good.id), alarms.armed.keys)
        assertEquals(3, screen.state.value.tasks.size)
        assertNull(screen.state.value.error)
        assertNull(screen.state.value.reminderError)
    }

    @Test fun anAlarmLeftForABadTimeShowsNothing(): Unit = runBlocking {
        storeTwoBadTimesAndOneGood()
        var shown = 0
        val delivery = TaskDeadlineReminderDelivery(store) {
            shown++
            true
        }
        val result = delivery.deliver(TaskDeadlineReminderPlan(skipped, 1, 1), now)
        assertEquals(TaskDeadlineDeliveryResult.STALE, result)
        assertEquals(0, shown)
    }

    @Test fun aBadTimeCannotBeSavedAgainButCanBeReplacedOrDeleted(): Unit = runBlocking {
        storeTwoBadTimesAndOneGood()
        val before = dao.rows.getValue(skipped)
        val same = TaskDraft(
            "skipped", dueDate = LocalDate.parse("2027-03-14"), dueTime = LocalTime.parse("02:30"),
            timeZoneId = "America/New_York",
        )

        assertThrows(InvalidTaskException::class.java) { runBlocking { store.create(same) } }
        assertThrows(InvalidTaskException::class.java) { runBlocking { store.update(skipped, 1, same) } }
        assertThrows(InvalidTaskException::class.java) { runBlocking { store.complete(skipped, 1) } }
        assertEquals(before, dao.rows.getValue(skipped))

        val repaired = store.update(skipped, 1, same.copy(dueTime = LocalTime.parse("03:30")))
        assertEquals(LocalTime.parse("03:30"), repaired.dueTime)
        store.delete(doubled, 1)
        assertNull(store.get(doubled))
    }
}

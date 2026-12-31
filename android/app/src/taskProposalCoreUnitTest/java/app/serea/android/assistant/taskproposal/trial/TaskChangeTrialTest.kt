package app.serea.android.assistant.taskproposal.trial

import app.serea.android.ChatViewModel
import app.serea.android.CloudProviderRegistryTest
import app.serea.android.ConversationHistoryPort
import app.serea.android.DataOrigin
import app.serea.android.MockModelChatPort
import app.serea.android.ModelChatRequest
import app.serea.android.StoredConversation
import app.serea.android.StoredMessage
import app.serea.android.UsageRepository
import app.serea.android.assistant.taskproposal.TaskProposalReviewResult
import app.serea.android.assistant.taskproposal.chat.TaskChangeRequest
import app.serea.android.assistant.taskproposal.chat.choiceText
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepository
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepositoryTest
import app.serea.android.assistant.taskproposal.core.TaskDaoProposalLedger
import app.serea.android.tasks.EncryptedTaskRepository
import app.serea.android.tasks.Task
import app.serea.android.tasks.TaskDraft
import app.serea.android.tasks.TaskProposalOperation
import app.serea.android.tasks.TaskStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The typed completion and change commands, from the chat to the task book. */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskChangeTrialTest {
    private val scopes = mutableListOf<CoroutineScope>()
    private val dao = CoreGatedTaskProposalRepositoryTest.MemoryDao()
    private val tasks = EncryptedTaskRepository(dao, CoreGatedTaskProposalRepositoryTest.TestCipher())
    private val core = CoreGatedTaskProposalRepositoryTest.FakeCore { Instant.now() }

    @Before fun useThisThreadAsMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun stop() {
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    private val stored = mutableListOf<StoredMessage>()

    private val history = object : ConversationHistoryPort {
        override suspend fun list() = emptyList<StoredConversation>()
        override suspend fun get(id: String): StoredConversation? = null
        override suspend fun addMessage(message: StoredMessage) { stored += message }
        override suspend fun createWithFirstMessage(id: String, title: String, message: StoredMessage, modelId: String) {
            stored += message
        }
        override suspend fun completeTurn(userMessageId: String, assistant: StoredMessage) { stored += assistant }
        override suspend fun updateStatus(messageId: String, conversationId: String, status: String) = true
        override suspend fun delete(id: String, now: Long) = Unit
        override suspend fun deleteAll() = Unit
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { scopes += it }
    private val session = TaskProposalTrialSession(scope) {
        CoreGatedTaskProposalRepository.open(core, tasks, tasks, TaskDaoProposalLedger(dao), scope)
    }
    private val port = TrialProposalChat.create(
        UsageRepository(CloudProviderRegistryTest.MemoryUsageDao()),
        session.inbox,
        session::offersProposals,
        MockModelChatPort(responseDelayMillis = 0),
    )
    private val chat = ChatViewModel(port, history)

    private fun send(text: String) {
        // The history is restored off this thread; a send before that is ignored.
        runBlocking { withTimeout(10_000) { chat.state.first { !it.isRestoring } } }
        chat.updateInput(text)
        chat.sendMessage()
        runBlocking {
            withTimeout(10_000) {
                chat.state.first { state ->
                    !state.isLoading && state.conversation.messages.none { it.status == "PENDING" }
                }
            }
        }
    }

    private fun lastReply() = chat.state.value.conversation.messages.last { it.origin == DataOrigin.MODEL_OUTPUT }.text

    private fun open() = session.open(
        checkNotNull(session.inbox.announce(session.inbox.pending.value, chat.state.value.conversation.messages)).sendId,
    )

    private fun approve(): TaskProposalReviewResult = runBlocking {
        val review = checkNotNull(session.review.value)
        val result = review.approve(true, selectedTaskId = review.snapshot.proposal.targetTaskId)
        session.finish(review.snapshot.proposal.proposalId, result)
        session.closeReview()
        result
    }

    /** The task as stored: the store keeps times only to the millisecond. */
    private fun add(title: String, description: String = "", day: String? = null): Task = runBlocking {
        read(tasks.create(TaskDraft(title, description, dueDate = day?.let(LocalDate::parse))))
    }

    private fun read(task: Task): Task = runBlocking { checkNotNull(tasks.get(task.id)) }

    private fun calls(name: String) = core.calls.count { it == name }

    @Test fun eachCommandReachesTheTaskBookOnlyAfterApproval() {
        val task = add("牛乳を買う", "低脂肪", "2027-03-04")

        send("タスク期限： 牛乳を買う → 2027-04-05")
        assertEquals(TRIAL_CHANGE_REPLY, lastReply())
        assertEquals(0, calls("propose"))
        open()
        assertEquals(TaskProposalOperation.UPDATE, session.review.value!!.snapshot.proposal.operation)
        assertEquals(task, read(task))
        assertTrue(approve() is TaskProposalReviewResult.Approved)
        assertEquals(LocalDate.parse("2027-04-05"), read(task).dueDate)

        send("タスク期限: 牛乳を買う -> なし")
        open()
        approve()
        assertNull(read(task).dueDate)

        send("タスク変更: 牛乳を買う → 豆乳を買う")
        open()
        approve()
        assertEquals("豆乳を買う", read(task).title)
        assertEquals("低脂肪", read(task).description)

        send("タスク完了: 豆乳を買う")
        open()
        approve()
        assertEquals(TaskStatus.COMPLETED, read(task).status)
        assertEquals(4, calls("permit"))
        assertEquals(4, session.finished.value)
    }

    @Test fun theReplyAndHistoryAreTheSameWhateverTheTaskBookHolds() {
        send("タスク完了: 会議")
        val none = lastReply()
        add("会議", "秘密の場所")
        send("タスク完了: 会議")
        assertEquals(none, lastReply())
        add("会議", "別の秘密")
        send("タスク完了: 会議")
        assertEquals(none, lastReply())
        open()

        assertEquals(2, session.choices.value!!.tasks.size)
        assertTrue(stored.isNotEmpty())
        assertFalse(stored.any { "秘密" in it.text })
        assertFalse(core.arguments.any { "秘密" in it || "会議" in it })
    }

    @Test fun onlyAnOpenTaskWithExactlyTheTypedTitleIsFound() {
        add("会議の準備")
        add("会議 ")
        val done = add("会議")
        runBlocking { tasks.complete(done.id, done.revision) }

        send("タスク完了: 会議")
        open()

        assertEquals(TrialNotice.NO_SUCH_TASK, session.notice.value)
        assertNull(session.review.value)
        assertNull(session.choices.value)
        assertNull(session.inbox.pending.value)
        assertEquals(0, calls("propose"))
    }

    @Test fun withTwoTasksOfOneTitleOnlyThePickedOneChanges() {
        val first = add("会議", "午前の部", "2027-03-04")
        val second = add("会議", "午後の部")

        send("タスク完了: 会議")
        open()
        val shown = session.choices.value!!.tasks.map { choiceText(it, ZoneOffset.UTC) }
        assertEquals(2, shown.toSet().size)
        assertTrue(shown.any { "期限: 2027-03-04" in it && "説明: 午前の部" in it })
        assertNull(session.review.value)
        session.choose(second.id)
        assertEquals(second.id, session.review.value!!.snapshot.proposal.targetTaskId)
        approve()

        assertEquals(TaskStatus.TODO, read(first).status)
        assertEquals(TaskStatus.COMPLETED, read(second).status)
    }

    @Test fun aPickedTaskThatHasChangedAndACancelledPickProposeNothing() {
        val first = add("会議")
        add("会議")
        send("タスク完了: 会議")
        open()
        runBlocking { tasks.update(first.id, first.revision, TaskDraft("別の会議")) }
        session.choose(first.id)
        assertEquals(TrialNotice.TASK_CHANGED, session.notice.value)
        assertNull(session.review.value)
        session.dismissNotice()
        assertNull(session.notice.value)

        add("会議")
        send("タスク完了: 会議")
        open()
        session.cancelChoice()
        assertNull(session.choices.value)
        assertNull(session.inbox.pending.value)
        assertEquals(0, calls("propose"))
    }

    @Test fun aRequestThatWouldChangeNothingProposesNothing() {
        add("牛乳を買う", day = "2027-03-04")
        for (text in listOf("タスク変更: 牛乳を買う → 牛乳を買う", "タスク期限: 牛乳を買う → 2027-03-04")) {
            send(text)
            open()
            assertEquals(text, TrialNotice.UNCHANGED, session.notice.value)
            assertNull(session.review.value)
        }
        assertEquals(0, calls("propose"))
    }

    @Test fun inputThatCannotBeReadOneWayIsNotProposed() {
        for (text in listOf(
            "タスク変更: a → b → c",
            "タスク変更: a -> b → c",
            "タスク変更: a",
            "タスク変更: → b",
            "タスク変更: a →",
            "タスク変更: a → b\u202Ec",
            "タスク変更: a → ${"b".repeat(201)}",
            "タスク期限: a → 明日",
            "タスク期限: a → 2027-02-30",
            "タスク期限: a → 2027-3-4",
            "タスク期限: a → +12027-03-04",
        )) {
            send(text)
            assertEquals(text, TRIAL_UNREADABLE_CHANGE_REPLY, lastReply())
            assertNull(text, session.inbox.pending.value)
        }
        for (text in listOf("タスク完了:", "タスク完了して", "明日 タスク完了: a")) {
            send(text)
            assertTrue(text, lastReply().startsWith("Demo response: "))
        }
    }

    @Test fun theCommandsAreReadAsTyped() {
        assertEquals(TaskChangeRequest.Complete("A → B"), typedChange("タスク完了：　A → B")!!.request)
        assertEquals(TaskChangeRequest.Rename("今の 題名", "新しい 題名"), typedChange("タスク変更: 今の 題名　->　新しい 題名")!!.request)
        assertEquals(
            TaskChangeRequest.Reschedule("a", LocalDate.parse("2027-03-04")),
            typedChange("タスク期限:a→2027-03-04 ")!!.request,
        )
        assertNull(typedChange("こんにちは"))
    }

    @Test fun wordsThatWereNotTypedProposeNoChange() {
        add("a")
        val imported = runBlocking { port.send(ModelChatRequest("conversation", "タスク完了: a")) }
        assertTrue(imported.text.startsWith("Demo response: "))
        assertNull(session.inbox.pending.value)
    }
}

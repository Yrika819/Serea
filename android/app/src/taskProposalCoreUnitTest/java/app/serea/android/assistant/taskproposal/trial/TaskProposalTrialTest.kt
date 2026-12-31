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
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepository
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepositoryTest
import app.serea.android.assistant.taskproposal.core.CoreProposalState
import app.serea.android.assistant.taskproposal.core.TaskDaoProposalLedger
import app.serea.android.tasks.EncryptedTaskRepository
import app.serea.android.tasks.TaskDraft
import app.serea.android.tasks.TaskViewModel
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The trial build's chat, proposal state and task book together on the JVM,
 * with Core stood in for. The screens are checked on the emulator.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskProposalTrialTest {
    private val scopes = mutableListOf<CoroutineScope>()
    private val dao = CoreGatedTaskProposalRepositoryTest.MemoryDao()
    private val tasks = EncryptedTaskRepository(dao, CoreGatedTaskProposalRepositoryTest.TestCipher())
    private val core = CoreGatedTaskProposalRepositoryTest.FakeCore { Instant.now() }

    @Before fun useThisThreadAsMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun stop() {
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    private class RecordingHistory : ConversationHistoryPort {
        override suspend fun list() = emptyList<StoredConversation>()
        override suspend fun get(id: String): StoredConversation? = null
        override suspend fun addMessage(message: StoredMessage) = Unit
        override suspend fun createWithFirstMessage(id: String, title: String, message: StoredMessage, modelId: String) =
            Unit
        override suspend fun completeTurn(userMessageId: String, assistant: StoredMessage) = Unit
        override suspend fun updateStatus(messageId: String, conversationId: String, status: String) = true
        override suspend fun delete(id: String, now: Long) = Unit
        override suspend fun deleteAll() = Unit
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { scopes += it }

    private inner class App(open: (suspend (CoroutineScope) -> CoreGatedTaskProposalRepository)? = null) {
        private val scope = newScope()
        val session = TaskProposalTrialSession(scope) { open?.invoke(scope) ?: openGate(scope) }
        val port = TrialProposalChat.create(
            UsageRepository(CloudProviderRegistryTest.MemoryUsageDao()),
            session.inbox,
            session::offersProposals,
            MockModelChatPort(responseDelayMillis = 0),
        )
        val chat = ChatViewModel(port, RecordingHistory())
        val taskBook = TaskViewModel(tasks, ioDispatcher = Dispatchers.Unconfined)

        fun send(text: String) {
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

        fun lastReply() = chat.state.value.conversation.messages.last { it.origin == DataOrigin.MODEL_OUTPUT }.text

        /** What any screen over this session shows in its notice. */
        fun announced() = session.inbox.announce(session.inbox.pending.value, chat.state.value.conversation.messages)

        fun approve() = runBlocking {
            val review = checkNotNull(session.review.value)
            val result = review.approve(explicitlyApproved = true, selectedTaskId = null)
            session.finish(review.snapshot.proposal.proposalId, result)
            result
        }

        fun shownTitles(): List<String> {
            taskBook.refresh()
            return taskBook.state.value.tasks.map { it.title }
        }
    }

    private suspend fun openGate(scope: CoroutineScope) =
        CoreGatedTaskProposalRepository.open(core, tasks, tasks, TaskDaoProposalLedger(dao), scope)

    private fun calls(name: String) = core.calls.count { it == name }

    @Test fun theTypedCommandAddsOneTaskOnlyAfterApproval() {
        val app = App()
        app.send("タスク追加: 牛乳を買う")

        assertEquals(TRIAL_PROPOSAL_REPLY, app.lastReply())
        assertEquals(0, calls("propose"))
        app.session.open(checkNotNull(app.announced()).sendId)
        assertEquals("牛乳を買う", app.session.review.value!!.snapshot.proposal.title)
        assertEquals(emptyList<String>(), app.shownTitles())

        assertTrue(app.approve() is TaskProposalReviewResult.Approved)

        assertEquals(listOf("牛乳を買う"), app.shownTitles())
        assertEquals(1, app.session.finished.value)
    }

    @Test fun otherInputGetsTheDemoReplyAndNoProposal() {
        val app = App()
        for (text in listOf("こんにちは", "タスク追加", "タスク追加:", "明日 タスク追加: a", "タスク追加して")) {
            app.send(text)
            assertTrue(text, app.lastReply().startsWith("Demo response: "))
            assertNull(text, app.session.inbox.pending.value)
        }
        // Words that were not typed by the person propose nothing.
        val imported = runBlocking { app.port.send(ModelChatRequest("conversation", "タスク追加: a")) }
        assertTrue(imported.text.startsWith("Demo response: "))
        assertNull(app.session.inbox.pending.value)

        app.send("タスク追加：　全角の題名")
        assertEquals("全角の題名", app.session.inbox.pending.value!!.proposal!!.title)
    }

    @Test fun aTitleThatFailsTheCheckIsNotProposed() {
        val app = App()
        for (title in listOf("a\u202Eb", "a\nb", "\u200B", "\u200D", "a".repeat(201))) {
            app.send("タスク追加: $title")
            assertEquals(TRIAL_REFUSED_REPLY, app.lastReply())
            assertNull(app.session.inbox.pending.value)
        }
    }

    @Test fun aRecreatedScreenFindsTheSameProposalAndCannotApproveItTwice() {
        val opened = CompletableDeferred<Unit>()
        val app = App { scope ->
            opened.await()
            openGate(scope)
        }
        app.send("タスク追加: 一件だけ")
        // Pressed, then pressed again by the recreated screen while Core is still opening.
        val sendId = checkNotNull(app.announced()).sendId
        app.session.open(sendId)
        app.session.open(sendId)
        assertNull(app.announced())
        opened.complete(Unit)

        val review = checkNotNull(app.session.review.value)
        app.session.open(sendId)
        assertSame(review, app.session.review.value)
        assertEquals(1, calls("propose"))

        runBlocking {
            List(2) { async(Dispatchers.Default) { review.approve(true, selectedTaskId = null) } }.awaitAll()
        }
        app.approve()

        assertEquals(1, calls("permit"))
        assertEquals(listOf("一件だけ"), app.shownTitles())
        app.session.closeReview()
        app.session.open(sendId)
        assertNull(app.session.review.value)
    }

    @Test fun withoutCoreOnlyProposalsStop() {
        val missing = App { throw UnsatisfiedLinkError("no bridge") }
        val unsettled = App { scope ->
            core.listFails = true
            openGate(scope)
        }
        for (app in listOf(missing, unsettled)) {
            assertEquals(ProposalAvailability.UNAVAILABLE, app.session.availability.value)
            app.send("タスク追加: a")
            assertEquals(TRIAL_UNAVAILABLE_REPLY, app.lastReply())
            assertNull(app.session.inbox.pending.value)
            app.send("こんにちは")
            assertTrue(app.lastReply().startsWith("Demo response: "))

            app.taskBook.addTask()
            app.taskBook.save(TaskDraft("手入力"))
            assertEquals(listOf("手入力"), app.shownTitles())
            val id = app.taskBook.state.value.tasks.single().id
            app.taskBook.editTask(id)
            app.taskBook.save(TaskDraft("直した"))
            assertEquals(listOf("直した"), app.shownTitles())
            app.taskBook.requestDelete(id)
            app.taskBook.confirmDelete()
            assertEquals(emptyList<String>(), app.shownTitles())
        }
    }

    @Test fun whileCoreIsOpeningChatAndTasksGoOn() {
        val app = App { CompletableDeferred<CoreGatedTaskProposalRepository>().await() }
        assertEquals(ProposalAvailability.OPENING, app.session.availability.value)

        app.send("こんにちは")
        assertTrue(app.lastReply().startsWith("Demo response: "))
        app.taskBook.addTask()
        app.taskBook.save(TaskDraft("手入力"))
        assertEquals(listOf("手入力"), app.shownTitles())
        app.send("タスク追加: a")
        app.session.open(checkNotNull(app.announced()).sendId)

        assertNull(app.session.review.value)
    }

    @Test fun theNextStartWithdrawsAReviewTheProcessLeftOpen() {
        val first = App()
        first.send("タスク追加: 残り")
        first.session.open(checkNotNull(first.announced()).sendId)
        assertNotNull(first.session.review.value)

        val next = App()

        assertEquals(ProposalAvailability.READY, next.session.availability.value)
        assertNull(next.session.review.value)
        assertNull(next.session.inbox.pending.value)
        assertEquals(CoreProposalState.WITHDRAWN, core.entries.values.single().state)
        assertEquals(emptyList<String>(), next.shownTitles())
    }
}

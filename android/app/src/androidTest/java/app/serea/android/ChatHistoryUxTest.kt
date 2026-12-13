package app.serea.android

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * These regressions use isolated in-memory or uniquely named file-backed Room databases
 * and unique Keystore aliases. They never open, clear, or modify the app's named
 * serea-history.db. Running this class alone is data-isolated; do not run the broader
 * ChatScreenTest suite on a personal device because other UI tests intentionally exercise app history.
 */
@RunWith(AndroidJUnit4::class)
class ChatHistoryUxTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun openingSeveralNewConversationsLeavesHistoryEmptyUntilFirstMessage() = runBlocking {
        withIsolatedHistory { repository, store, _, _ ->
            val vm = ChatViewModel(MockModelChatPort(0), repository)
            store.put("chat-history-ux", vm)
            awaitCondition { !vm.state.value.isRestoring }
            repeat(5) { vm.newConversation() }
            assertTrue(repository.list().isEmpty())

            vm.updateInput("日本語の相談 😀")
            vm.sendMessage()
            awaitCondition { !vm.state.value.isLoading && vm.state.value.conversation.messages.any { it.role == MessageRole.ASSISTANT } }
            val saved = repository.list()
            assertEquals(1, saved.size)
            assertEquals("日本語の相談 😀", saved.single().title)
            assertEquals(2, saved.single().messages.size)
        }
    }

    @Test fun olderPendingConversationLoadCannotReplaceLaterSelection() = runBlocking {
        withIsolatedHistory { baseRepository, store, dao, cipher ->
            baseRepository.create("conversation-a", "Conversation A", now = 1)
            baseRepository.addMessage(StoredMessage(
                "pending-a", "conversation-a", MessageRole.USER, "A pending turn",
                DataClassification.UNKNOWN, 2, "PENDING", DataOrigin.USER_AUTHORED,
            ))
            baseRepository.create("conversation-b", "Conversation B", now = 3)
            baseRepository.addMessage(StoredMessage(
                "completed-b", "conversation-b", MessageRole.USER, "B completed turn",
                DataClassification.UNKNOWN, 4, "COMPLETED", DataOrigin.USER_AUTHORED,
            ))

            val delayedDao = DelayedStatusHistoryDao(dao.historyDao(), "pending-a")
            val repository = ConversationRepository(delayedDao, cipher)
            val vm = ChatViewModel(MockModelChatPort(0), repository, initialConversation = Conversation("initial"))
            store.put("chat-history-race", vm)

            vm.openConversation("conversation-a")
            delayedDao.statusUpdateEntered.await()
            vm.openConversation("conversation-b")
            awaitCondition { vm.state.value.conversation.id == "conversation-b" }

            delayedDao.releaseStatusUpdate.complete(Unit)
            delayedDao.statusUpdateFinished.await()
            assertEquals("conversation-b", vm.state.value.conversation.id)
            assertEquals("B completed turn", vm.state.value.conversation.messages.single().text)
        }
    }

    @Test fun titleAndFirstMessageTransactionRollsBackOnMessageInsertFailure() = runBlocking {
        withIsolatedHistory { repository, _, database, _ ->
            val dao = database.historyDao()
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_test_message BEFORE INSERT ON messages " +
                    "WHEN NEW.id = 'reject-first-message' BEGIN SELECT RAISE(ABORT, 'fixture failure'); END",
            )
            val failure = runCatching {
                repository.createWithFirstMessage(
                    "conversation-rollback", "Fixture title",
                    StoredMessage("reject-first-message", "conversation-rollback", MessageRole.USER,
                        "Fixture body", DataClassification.UNKNOWN, 2, "PENDING", DataOrigin.USER_AUTHORED),
                )
            }.exceptionOrNull()
            assertNotNull(failure)
            assertNull(dao.conversation("conversation-rollback"))
            assertTrue(dao.messages("conversation-rollback").isEmpty())
            assertTrue(repository.list().isEmpty())
        }
    }

    @Test fun firstMessageAndTitleAreEncryptedInIsolatedHistory() = runBlocking {
        withIsolatedHistory { repository, _, database, _ ->
            val dao = database.historyDao()
            assertTrue(repository.list().isEmpty())
            val title = "Local fixture title 😀"
            repository.createWithFirstMessage(
                "first-conversation", title,
                StoredMessage("first-message", "first-conversation", MessageRole.USER, title,
                    DataClassification.UNKNOWN, 10, "PENDING", DataOrigin.USER_AUTHORED),
            )
            val rawConversation = dao.conversation("first-conversation")!!
            val rawMessage = dao.messages("first-conversation").single()
            assertFalse(rawConversation.encryptedTitle.contains(title))
            assertFalse(rawMessage.encryptedBody.contains(title))
            val restored = repository.get("first-conversation")!!
            assertEquals(title, restored.title)
            assertEquals(title, restored.messages.single().text)
        }
    }

    @Test fun largeHistoryRemainsConversationScopedAfterDatabaseReopen() = runBlocking {
        val databaseName = "chat-history-ux-${UUID.randomUUID()}.db"
        val keyAlias = "serea-history-ux-${UUID.randomUUID()}"
        val appHistory = context.getDatabasePath("serea-history.db")
        val appHistoryBefore = FileSnapshot(
            appHistory.exists(), appHistory.takeIf { it.exists() }?.length(),
            appHistory.takeIf { it.exists() }?.lastModified(),
        )
        val conversationIds = listOf("history-long-a", "history-long-b")
        val queryLog = CopyOnWriteArrayList<String>()
        val queryCallback = RoomDatabase.QueryCallback { sql, _ -> queryLog += sql }
        val queryCallbackExecutor = Executor { command -> command.run() }
        fun isolatedHistoryDatabase() = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, databaseName)
            .setQueryCallback(queryCallback, queryCallbackExecutor)
            .build()
        val padding = "x".repeat(256)
        val screenModel = mutableStateOf<ChatViewModel?>(null)
        val viewModelStores = mutableListOf<ViewModelStore>()
        var composeContentInstalled = false
        var database: SereaHistoryDatabase? = null
        try {
            database = isolatedHistoryDatabase()
            var repository = ConversationRepository(requireNotNull(database).historyDao(), KeystoreAesGcm(keyAlias))
            repository.create(conversationIds[0], "Synthetic A", now = 1)
            repository.create(conversationIds[1], "Synthetic B", now = 2)
            repeat(96) { turn ->
                conversationIds.forEachIndexed { conversationIndex, conversationId ->
                    val prefix = "fixture-$conversationIndex-turn-$turn"
                    val createdAt = conversationIndex * 1_000L + turn * 2L + 10
                    repository.addMessage(
                        StoredMessage(
                            "$conversationId-user-$turn", conversationId, MessageRole.USER,
                            "user $prefix $padding", DataClassification.UNKNOWN, createdAt,
                            "COMPLETED", DataOrigin.USER_AUTHORED,
                        ),
                    )
                    repository.addMessage(
                        StoredMessage(
                            "$conversationId-assistant-$turn", conversationId, MessageRole.ASSISTANT,
                            "assistant $prefix $padding", DataClassification.UNKNOWN, createdAt + 1,
                            "COMPLETED", DataOrigin.MODEL_OUTPUT,
                        ),
                    )
                }
            }

            requireNotNull(database).close()
            database = isolatedHistoryDatabase()
            repository = ConversationRepository(requireNotNull(database).historyDao(), KeystoreAesGcm(keyAlias))

            queryLog.clear()
            val latest = requireNotNull(repository.latest())
            assertEquals(conversationIds[1], latest.id)
            assertEquals(192, latest.messages.size)
            val messageReads = queryLog.count {
                it.trim().lowercase().startsWith("select * from messages where conversationid")
            }
            assertEquals("latest restore must read only the selected conversation's message rows", 1, messageReads)

            val restoredA = requireNotNull(repository.get(conversationIds[0]))
            val restoredB = requireNotNull(repository.get(conversationIds[1]))
            assertEquals(192, restoredA.messages.size)
            assertEquals(192, restoredB.messages.size)
            assertEquals("user fixture-0-turn-0 $padding", restoredA.messages.first().text)
            assertEquals("assistant fixture-0-turn-95 $padding", restoredA.messages.last().text)
            assertEquals("user fixture-1-turn-0 $padding", restoredB.messages.first().text)
            assertEquals("assistant fixture-1-turn-95 $padding", restoredB.messages.last().text)
            assertTrue(restoredA.messages.all { it.conversationId == conversationIds[0] })
            assertTrue(restoredB.messages.all { it.conversationId == conversationIds[1] })
            assertFalse(restoredA.messages.any { it.text.contains("fixture-1-") })
            assertFalse(restoredB.messages.any { it.text.contains("fixture-0-") })

            val lastAssistantText = "assistant fixture-1-turn-95 $padding"
            compose.setContent {
                SereaTheme {
                    screenModel.value?.let { ChatScreen(chatViewModel = it, diagnosticOnly = true) }
                }
            }
            composeContentInstalled = true
            val renderSamplesMs = mutableListOf<Long>()
            val instrumentedPssSamplesKb = mutableListOf<Int>()
            repeat(5) { sample ->
                val store = ViewModelStore()
                viewModelStores += store
                val startedAt = SystemClock.elapsedRealtimeNanos()
                val viewModel = ChatViewModel(MockModelChatPort(0), repository)
                store.put("large-history-render-$sample", viewModel)
                screenModel.value = viewModel
                compose.waitUntil(15_000L) {
                    !viewModel.state.value.isRestoring &&
                        compose.onAllNodesWithText(lastAssistantText).fetchSemanticsNodes().isNotEmpty()
                }
                compose.waitForIdle()
                compose.onNodeWithText(lastAssistantText).assertIsDisplayed()
                renderSamplesMs += (SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000_000L
                val memoryInfo = Debug.MemoryInfo()
                Debug.getMemoryInfo(memoryInfo)
                instrumentedPssSamplesKb += memoryInfo.totalPss
                screenModel.value = null
                compose.waitForIdle()
                store.clear()
                viewModelStores.remove(store)
            }
            assertEquals(5, renderSamplesMs.size)
            assertTrue(renderSamplesMs.all { it > 0 })
            val orderedSamples = renderSamplesMs.sorted()
            val warmSamples = renderSamplesMs.drop(1).sorted()
            val p50Index = nearestRankIndex(orderedSamples.size, 50)
            val p95Index = nearestRankIndex(orderedSamples.size, 95)
            val warmP50Index = nearestRankIndex(warmSamples.size, 50)
            val warmP95Index = nearestRankIndex(warmSamples.size, 95)
            assertEquals(5, instrumentedPssSamplesKb.size)
            assertTrue("instrumented-process PSS samples must be positive", instrumentedPssSamplesKb.all { it > 0 })
            val orderedInstrumentedPssSamplesKb = instrumentedPssSamplesKb.sorted()
            val instrumentedPssP50Index = nearestRankIndex(orderedInstrumentedPssSamplesKb.size, 50)
            val instrumentedPssP95Index = nearestRankIndex(orderedInstrumentedPssSamplesKb.size, 95)
            Log.i(
                "SereaChatHistoryPerf",
                "stage=restore_to_last_visible_message api=${android.os.Build.VERSION.SDK_INT} " +
                    "samples_ms=${renderSamplesMs.joinToString(",")} p50_ms=${orderedSamples[p50Index]} " +
                    "p95_ms=${orderedSamples[p95Index]} first_ms=${renderSamplesMs.first()} " +
                    "warm_samples_ms=${renderSamplesMs.drop(1).joinToString(",")} " +
                    "warm_p50_ms=${warmSamples[warmP50Index]} warm_p95_ms=${warmSamples[warmP95Index]} " +
                    "instrumented_process_pss_samples_kb=${instrumentedPssSamplesKb.joinToString(",")} " +
                    "instrumented_process_pss_p50_kb=${orderedInstrumentedPssSamplesKb[instrumentedPssP50Index]} " +
                    "instrumented_process_pss_p95_kb=${orderedInstrumentedPssSamplesKb[instrumentedPssP95Index]} " +
                    "instrumented_process_pss_range_kb=${orderedInstrumentedPssSamplesKb.last() - orderedInstrumentedPssSamplesKb.first()} " +
                    "messages_per_conversation=192 conversations=2",
            )
            assertEquals(conversationIds.toSet(), repository.list().map { it.id }.toSet())
        } finally {
            if (composeContentInstalled) {
                runCatching {
                    compose.runOnIdle { screenModel.value = null }
                    compose.waitForIdle()
                }
            }
            viewModelStores.forEach { it.clear() }
            database?.close()
            context.deleteDatabase(databaseName)
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(keyAlias) }
            val appHistoryAfter = FileSnapshot(
                appHistory.exists(), appHistory.takeIf { it.exists() }?.length(),
                appHistory.takeIf { it.exists() }?.lastModified(),
            )
            assertEquals("the app history database must remain untouched", appHistoryBefore, appHistoryAfter)
        }
    }

    private fun nearestRankIndex(sampleCount: Int, percentile: Int): Int =
        ((sampleCount * percentile + 99) / 100 - 1).coerceIn(0, sampleCount - 1)

    private suspend fun withIsolatedHistory(
        test: suspend (ConversationRepository, ViewModelStore, SereaHistoryDatabase, KeystoreAesGcm) -> Unit,
    ) {
        val database = Room.inMemoryDatabaseBuilder(context, SereaHistoryDatabase::class.java).build()
        val keyAlias = "serea-history-ux-${UUID.randomUUID()}"
        val cipher = KeystoreAesGcm(keyAlias)
        val repository = ConversationRepository(database.historyDao(), cipher)
        val store = ViewModelStore()
        val appHistory = context.getDatabasePath("serea-history.db")
        val appHistoryBefore = FileSnapshot(appHistory.exists(), appHistory.takeIf { it.exists() }?.length(), appHistory.takeIf { it.exists() }?.lastModified())
        try {
            test(repository, store, database, cipher)
        } finally {
            store.clear()
            database.close()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(keyAlias) }
            val appHistoryAfter = FileSnapshot(appHistory.exists(), appHistory.takeIf { it.exists() }?.length(), appHistory.takeIf { it.exists() }?.lastModified())
            assertEquals("the app history database must remain untouched", appHistoryBefore, appHistoryAfter)
        }
    }

    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(10_000) {
            while (!condition()) delay(10)
        }
    }

    private data class FileSnapshot(val exists: Boolean, val length: Long?, val modifiedAt: Long?)

    private class DelayedStatusHistoryDao(
        private val delegate: HistoryDao,
        private val delayedMessageId: String,
    ) : HistoryDao by delegate {
        val statusUpdateEntered = CompletableDeferred<Unit>()
        val releaseStatusUpdate = CompletableDeferred<Unit>()
        val statusUpdateFinished = CompletableDeferred<Unit>()

        override suspend fun transitionPendingMessage(messageId: String, conversationId: String, status: String): Int {
            if (messageId == delayedMessageId) {
                statusUpdateEntered.complete(Unit)
                releaseStatusUpdate.await()
                return try {
                    delegate.transitionPendingMessage(messageId, conversationId, status)
                } finally {
                    statusUpdateFinished.complete(Unit)
                }
            }
            return delegate.transitionPendingMessage(messageId, conversationId, status)
        }
    }
}

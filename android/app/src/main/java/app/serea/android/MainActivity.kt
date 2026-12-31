package app.serea.android

import android.app.Activity
import android.content.ContextWrapper
import android.os.Bundle
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.util.UUID

/** Open only for the trial build's Activity, which changes the three members marked for it. */
open class MainActivity : ComponentActivity() {
    private val database by lazy { SereaHistoryDatabase.open(this) }
    private val history by lazy {
        ConversationRepository(database.historyDao(), KeystoreAesGcm("serea-history-v1"))
    }
    private val usage by lazy { UsageRepository(database.usageDao()) }
    private val credentials by lazy { CredentialRepository(this) }
    private val tasksDatabase by lazy { app.serea.android.tasks.TasksDatabase.open(this) }
    private val taskClock: () -> Instant = Instant::now
    private val taskRepository by lazy {
        app.serea.android.tasks.EncryptedTaskRepository(
            tasksDatabase.taskDao(), app.serea.android.tasks.KeystoreTaskCipher(), taskClock,
        )
    }
    internal val shellTaskViewModel: app.serea.android.tasks.TaskViewModel by viewModels {
        app.serea.android.tasks.TaskViewModel.factory(
            taskRepository, taskClock,
            reminderReconciler = app.serea.android.tasks.AndroidTaskDeadlineReminderService(this),
        )
    }
    internal val shellCredentials: CredentialRepository get() = credentials
    internal val shellUsage: UsageRepository get() = usage
    private val providerComposition by viewModels<AppProviderCompositionViewModel>()
    internal val shellProviders: AppProviderComposition get() = providerComposition.providers
    private val chatSession by lazy {
        val demo = {
            val demoUsage = usage
            ChatSessionCompositionFactory.normalDemo(
                modelChatPort = demoChatPort(demoUsage),
                historyRepository = history,
                usageRepository = demoUsage,
            )
        }
        if (!usesEmbeddedCoreDiagnosticChat) {
            demo()
        } else {
            try {
                val provider = EmbeddedCoreDiagnosticChatSessionFactoryLoader.load()
                ChatSessionCompositionFactory.create(
                    embeddedCoreDiagnosticEnabled = true,
                    demo = demo,
                    embeddedCoreDiagnostic = { provider.create(this, applicationContext) },
                )
            } catch (_: ClassNotFoundException) {
                // The isolated variant without -PsereaEmbeddedCore remains on the ordinary Demo path.
                demo()
            } catch (failure: Exception) {
                ChatSessionCompositionFactory.create(true, demo) { throw failure }
            } catch (failure: LinkageError) {
                ChatSessionCompositionFactory.create(true, demo) { throw failure }
            }
        }
    }
    internal val chatViewModel: ChatViewModel by viewModels {
        val session = chatSession
        ChatViewModel.factory(
            session.modelChatPort,
            session.historyRepository,
            session.usageRepository,
            completedTurnObserver = session.completedTurnObserver,
            memoryRuntimeOutboxIdentityPort = session.memoryRuntimeOutboxIdentityPort,
            memoryContextPort = session.memoryContextPort,
        )
    }

    /** For the trial build: whether an isolated build may replace the screens with the Core diagnostic. */
    internal open val usesEmbeddedCoreDiagnosticChat: Boolean get() = BuildConfig.BUILD_TYPE == "isolated"

    /** For the trial build: the port that answers in the ordinary Demo chat. */
    internal open fun demoChatPort(usage: UsageRepository): ModelChatPort = DemoChatComposition.create(usage)

    /** For the trial build: what surrounds the ordinary screens. */
    @Composable
    internal open fun ShellFrame(shell: @Composable () -> Unit) {
        shell()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null || chatViewModel.isActivitySelectionRestorePending()) {
            chatViewModel.beginActivitySelectionRestore(this)
        }
        val session = chatSession
        val embeddedCoreCloudFactory = if (session.embeddedCoreDiagnostic) EmbeddedCoreCloudChatPortFactoryLoader.loadOrNull() else null
        val coreCloudWrapper: ((GatedCloudModelChatPort) -> ModelChatPort)? = embeddedCoreCloudFactory?.let { factory ->
            { cloudPort -> factory.wrap(this, applicationContext, cloudPort) }
        }
        setContent {
            SereaTheme {
                if (session.embeddedCoreDiagnostic) {
                    ChatScreen(
                        chatViewModel = chatViewModel,
                        credentials = credentials,
                        usage = usage,
                        diagnosticOnly = true,
                        cloudProbeChatWrapper = coreCloudWrapper,
                        memoryManagementRepository = session.memoryManagementRepository
                            ?: DisabledMemoryManagementRepository,
                    )
                } else {
                    ShellFrame {
                        SereaAppShell(
                            chatViewModel,
                            credentials,
                            usage,
                            shellTaskViewModel,
                            providers = shellProviders,
                        )
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Stop the old IME connection before it can report a stale end-of-text
        // selection into the ViewModel while the replacement Activity starts.
        chatViewModel.beginActivitySelectionRestore()
        val decorView = window.decorView
        decorView.windowToken?.let { windowToken ->
            getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
        }
        decorView.findFocus()?.clearFocus()
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (chatSession.embeddedCoreDiagnostic && isFinishing && !isChangingConfigurations) {
            chatViewModel.cancelCurrent()
        }
        super.onDestroy()
    }
}

data class ChatMessage(
    val id: String,
    val role: MessageRole,
    val text: String,
    val createdAt: Instant,
    val classification: DataClassification = DataClassification.UNKNOWN,
    val status: String = "COMPLETED",
    val origin: DataOrigin = DataOrigin.UNKNOWN,
    val conversationId: String? = null,
    /** Immediate and inherited sources used by the Cloud Egress boundary. */
    val sourceLineage: Set<DataOrigin> = defaultSourceLineage(origin),
)

enum class MessageRole { SYSTEM, USER, ASSISTANT }
enum class DataClassification { PUBLIC, PERSONAL, PRIVATE, SECRET, CREDENTIAL, UNKNOWN }
enum class DataOrigin { USER_AUTHORED, MODEL_OUTPUT, MEMORY, CALENDAR, GMAIL, DEVICE, UNKNOWN }

data class Conversation(
    val id: String,
    val messages: List<ChatMessage> = emptyList(),
    val createdAt: Instant = Instant.now(),
    val expiresAt: Instant? = null,
    val deletedAt: Instant? = null,
)

data class ChatStreamPreview(val conversationId: String, val sendId: String, val text: String = "")

data class ChatUiState(
    val conversation: Conversation = Conversation(id = UUID.randomUUID().toString()),
    val editorValue: TextFieldValue = TextFieldValue(),
    /** Inherited source taint can remain while blank until an explicit fresh-conversation boundary. */
    val editorSourceLineage: Set<DataOrigin> = emptySet(),
    val editorInputGeneration: Long = 0,
    val editorSelectionCorrectionGeneration: Long = 0,
    val isLoading: Boolean = false,
    /** Transient provider deltas; never written to history or used as completed context. */
    val streamingPreview: ChatStreamPreview? = null,
    val isFinalizing: Boolean = false,
    val isRestoring: Boolean = false,
    val showingHistory: Boolean = false,
    val history: List<StoredConversation> = emptyList(),
    val errorMessage: String? = null,
    val historyPersistenceWarnings: Map<String, String> = emptyMap(),
    /** In-memory only; only typed failures known not to have executed can be retried. */
    val retryableFailedMessageIds: Set<String> = emptySet(),
    val statusMessage: String? = null,
    val deleteConfirmation: String = "",
    val deleteTargetId: String = "",
    val deleteTargetTitle: String = "",
) {
    val input: String get() = editorValue.text
}

data class ModelChatRequest(
    val conversationId: String,
    val message: String,
    val sendId: String = UUID.randomUUID().toString(),
    val timeoutMillis: Long = 15_000,
    val classification: DataClassification = DataClassification.UNKNOWN,
    val preparedPersonal: PreparedPersonalData? = null,
    val context: List<ContextMessage> = emptyList(),
    val egressContract: EgressContract? = null,
    val selectedModelId: String? = null,
    /** Provenance of the current message body, separate from prior-turn context. */
    val bodySourceLineage: Set<DataOrigin> = setOf(DataOrigin.UNKNOWN),
    /** Kept in memory through routing so Egress can consume Google handoff consent before Usage. */
    val localDemoGoogleHandoffAuthorization: LocalDemoGoogleHandoffAuthorization? = null,
    /** One-use durable source-scope authorization for Memory-derived local Demo context. */
    val memoryDispatchAuthorization: MemoryContextDispatchAuthorization? = null,
)
data class ModelChatResponse(
    val text: String,
    val usage: ProviderUsage? = null,
    /** Set only by a loopback test adapter that reads proposals. Never stored with the chat. */
    val taskProposal: app.serea.android.tasks.TaskProposal? = null,
)

interface ModelChatPort {
    /** Must complete within the request timeout and preserve provider dispatch uncertainty in typed failures. */
    suspend fun send(request: ModelChatRequest): ModelChatResponse

    /** Older and local-only ports may emit the completed response as one final delta. */
    suspend fun send(request: ModelChatRequest, onDelta: (String) -> Unit): ModelChatResponse {
        val response = send(request)
        if (response.text.isNotEmpty()) onDelta(response.text)
        return response
    }
}

open class ModelChatFailure(message: String) : Exception(message)
/** Provider result failures must preserve whether request bytes may have reached the remote service. */
internal class ProviderModelChatFailure(
    val kind: ProviderFailureKind,
    message: String,
    val mayHaveDispatched: Boolean = true,
) : ModelChatFailure(message)

/** A local validation failed before the provider adapter could dispatch a request. */
internal class PreDispatchModelChatFailure(message: String) : ModelChatFailure(message)

/** Cancellation that is known to precede native/model dispatch and can release Usage safely. */
internal class PreDispatchModelChatCancellation(message: String) : CancellationException(message)

/** Deterministic demo only. It makes no network calls and never claims cloud inference. */
class MockModelChatPort(private val responseDelayMillis: Long = 450) : ModelChatPort {
    override suspend fun send(request: ModelChatRequest): ModelChatResponse {
        kotlinx.coroutines.delay(responseDelayMillis)
        val turns = request.context.size / 2
        val prior = request.context.lastOrNull { it.role == MessageRole.USER }?.text
        val contextNote = prior?.let { " I remember your previous message: “$it”." }.orEmpty()
        return ModelChatResponse("Demo response: I received “${request.message}”.$contextNote Context turns: $turns. No cloud AI was contacted.")
    }
}

internal class ChatViewModel(
    private val modelChat: ModelChatPort,
    private val historyRepository: ConversationHistoryPort? = null,
    private val usageRepository: UsageRepository? = null,
    initialConversation: Conversation? = null,
    private val completedTurnObserver: CompletedTurnObserver? = null,
    private val memoryContextPort: MemoryContextPort = DisabledMemoryContextPort,
    private val memoryRuntimeOutboxIdentityPort: MemoryRuntimeOutboxIdentityPort? = null,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ChatUiState(
        conversation = initialConversation ?: Conversation(id = UUID.randomUUID().toString()),
        isRestoring = historyRepository != null && initialConversation == null,
    ))
    val state: StateFlow<ChatUiState> = mutableState.asStateFlow()
    private var activeJob: Job? = null
    private var activeMessageId: String? = null
    private val finalizingMessageIds = mutableSetOf<String>()
    private var selectionGeneration = 0L
    private var preserveEditorSelectionDuringRestore = false
    private var preserveEditorSelectionDuringNavigation = false
    private var selectionRestoreOwner: Activity? = null
    private var pendingLocalDemoGoogleHandoffAuthorization: LocalDemoGoogleHandoffAuthorization? = null
    private val persistedConversationIds = mutableSetOf<String>().apply {
        if (historyRepository != null && initialConversation != null) add(initialConversation.id)
    }

    init { if (historyRepository != null && initialConversation == null) restoreLatest() }

    override fun onCleared() {
        activeJob?.cancel()
        activeJob = null
        super.onCleared()
    }

    /**
     * Generation used to bind a provider handoff to the selected Chat destination.
     * It advances whenever conversation selection changes, so a preview opened for
     * one conversation cannot be consumed after switching to another one.
     */
    internal fun currentConversationSelectionGeneration(): Long = selectionGeneration

    fun updateInput(value: String) = updateEditorValue(TextFieldValue(value))

    /** Provider-prefill entry point. Imported content stays tainted through later user edits. */
    internal fun prefillEditorFromProvider(
        value: String,
        origin: DataOrigin,
        localDemoGoogleHandoffAuthorization: LocalDemoGoogleHandoffAuthorization? = null,
    ) {
        require(origin in setOf(DataOrigin.GMAIL, DataOrigin.CALENDAR))
        require(value.isNotBlank()) { "Provider prefill must contain text; use a new conversation to clear the editor." }
        require(localDemoGoogleHandoffAuthorization == null || localDemoGoogleHandoffAuthorization.origin == origin)
        mutableState.update { current ->
            current.copy(
                editorValue = TextFieldValue(value),
                editorSourceLineage = if (value.isBlank()) emptySet() else setOf(origin),
                editorInputGeneration = if (value == current.editorValue.text) current.editorInputGeneration
                    else current.editorInputGeneration + 1,
                errorMessage = null,
            )
        }
        pendingLocalDemoGoogleHandoffAuthorization = localDemoGoogleHandoffAuthorization
    }

    fun beginActivitySelectionRestore(owner: Activity? = null) {
        preserveEditorSelectionDuringRestore = true
        selectionRestoreOwner = owner
    }

    fun finishActivitySelectionRestore(owner: Activity?) {
        if (!preserveEditorSelectionDuringRestore || selectionRestoreOwner !== owner) return
        preserveEditorSelectionDuringRestore = false
        selectionRestoreOwner = null
    }

    fun beginEditorSelectionPreservationForNavigation() {
        preserveEditorSelectionDuringNavigation = true
    }

    // Chat can return without focus, so release after its saved field has been recreated and
    // focus clearing has flushed stale IME selection callbacks.
    fun finishEditorSelectionPreservation() {
        preserveEditorSelectionDuringNavigation = false
    }

    fun isActivitySelectionRestorePending(): Boolean = preserveEditorSelectionDuringRestore

    fun updateEditorValue(
        value: TextFieldValue,
        sourceGeneration: Long = mutableState.value.editorInputGeneration,
    ) {
        mutableState.update { current ->
            if (sourceGeneration != current.editorInputGeneration) return@update current
            // Ignore stale InputConnection callbacks until the restored field
            // actually regains focus. They can carry either an end selection
            // or an old composing-text edit from the Activity being replaced.
            if (preserveEditorSelectionDuringRestore && value.text != current.input) {
                return@update current
            }
            val navigationSelectionCanBePreserved = preserveEditorSelectionDuringNavigation &&
                current.editorValue.composition == null && value.composition == null
            val preservingSelection = preserveEditorSelectionDuringRestore || navigationSelectionCanBePreserved
            val restoringSelection = preservingSelection &&
                value.text == current.editorValue.text && value.selection != current.editorValue.selection
            val editorValue = if (preservingSelection && value.text == current.editorValue.text) {
                value.copy(selection = current.editorValue.selection)
            } else {
                value
            }
            val editorSourceLineage = when {
                value.text == current.editorValue.text -> current.editorSourceLineage
                // Ordinary editor callbacks cannot erase imported ancestry. A user can
                // intentionally start clean through the explicit new-conversation boundary.
                value.text.isBlank() -> current.editorSourceLineage
                else -> current.editorSourceLineage + DataOrigin.USER_AUTHORED
            }
            if (value.text != current.editorValue.text) pendingLocalDemoGoogleHandoffAuthorization = null
            current.copy(
                editorValue = editorValue,
                editorSourceLineage = editorSourceLineage,
                editorSelectionCorrectionGeneration = if (restoringSelection) {
                    current.editorSelectionCorrectionGeneration + 1
                } else {
                    current.editorSelectionCorrectionGeneration
                },
                errorMessage = null,
            )
        }
    }

    fun requestCurrentConversationDeletionConfirmation() {
        val conversation = mutableState.value.conversation
        mutableState.update {
            it.copy(
                deleteConfirmation = "current",
                deleteTargetId = conversation.id,
                deleteTargetTitle = conversationDisplayTitle(conversation),
            )
        }
    }

    fun requestAllHistoryDeletionConfirmation() = mutableState.update {
        it.copy(deleteConfirmation = "all", deleteTargetId = "", deleteTargetTitle = "")
    }

    fun clearDeleteConfirmation() = mutableState.update {
        it.copy(deleteConfirmation = "", deleteTargetId = "", deleteTargetTitle = "")
    }

    fun confirmCurrentConversationDeletion() {
        val id = mutableState.value.deleteTargetId
        clearDeleteConfirmation()
        if (id.isNotBlank()) deleteCurrentConversation(id)
    }

    fun confirmAllHistoryDeletion() {
        clearDeleteConfirmation()
        deleteAllHistory()
    }

    fun canRetryFailedMessage(messageId: String): Boolean {
        val snapshot = mutableState.value
        val message = snapshot.conversation.messages.firstOrNull { it.id == messageId } ?: return false
        return isRetryEligible(message, snapshot)
    }

    fun retryFailedMessage(messageId: String) {
        if (canRetryFailedMessage(messageId)) sendMessage(retryFailedMessageId = messageId)
    }

    fun sendMessage() = sendMessage(retryFailedMessageId = null)

    private fun sendMessage(retryFailedMessageId: String?) {
        val snapshot = mutableState.value
        val retrySource = retryFailedMessageId?.let { id -> snapshot.conversation.messages.firstOrNull { it.id == id } }
        if (retryFailedMessageId != null && (retrySource == null || !isRetryEligible(retrySource, snapshot))) return
        val messageText = retrySource?.text ?: snapshot.input.trim()
        if (messageText.isEmpty() || snapshot.isLoading || snapshot.isRestoring || snapshot.showingHistory) return
        if (messageText.length > ChatContextBuilder.MAX_INPUT_CHARS) {
            mutableState.update { it.copy(errorMessage = "Message exceeds the ${ChatContextBuilder.MAX_INPUT_CHARS}-character local limit.") }
            return
        }
        val sourceLineage = retrySource?.sourceLineage ?: snapshot.editorSourceLineage
        val googleLineage = sourceLineage.intersect(setOf(DataOrigin.GMAIL, DataOrigin.CALENDAR))
        val googleHandoffAuthorization = if (retrySource == null) pendingLocalDemoGoogleHandoffAuthorization else null
        if (googleLineage.isNotEmpty() &&
            (googleLineage.size != 1 || googleHandoffAuthorization == null || googleHandoffAuthorization.origin !in googleLineage)) {
            mutableState.update { it.copy(errorMessage = "Google handoff is stale or changed. Select the source again and confirm local processing.") }
            return
        }
        if (googleLineage.isEmpty() && googleHandoffAuthorization != null) {
            pendingLocalDemoGoogleHandoffAuthorization = null
            mutableState.update { it.copy(errorMessage = "Google handoff no longer matches this draft. Select the source again.") }
            return
        }
        if (retrySource == null) pendingLocalDemoGoogleHandoffAuthorization = null
        val conversationId = snapshot.conversation.id
        val userMessage = ChatMessage(UUID.randomUUID().toString(), MessageRole.USER, messageText, nextMessageTime(snapshot.conversation), status = "PENDING",
            origin = DataOrigin.USER_AUTHORED, conversationId = conversationId,
            sourceLineage = sourceLineage.ifEmpty { setOf(DataOrigin.UNKNOWN) })
        activeMessageId = userMessage.id
        mutableState.update {
            it.copy(
                conversation = it.conversation.copy(messages = it.conversation.messages + userMessage),
                editorValue = if (retrySource == null) TextFieldValue() else it.editorValue,
                editorSourceLineage = if (retrySource == null) emptySet() else it.editorSourceLineage,
                editorInputGeneration = if (retrySource == null) it.editorInputGeneration + 1 else it.editorInputGeneration,
                isLoading = true,
                streamingPreview = ChatStreamPreview(conversationId, userMessage.id),
                isFinalizing = false,
                errorMessage = null,
            )
        }
        activeJob = viewModelScope.launch {
            var turnFinalized = false
            try {
                if (historyRepository != null) {
                    if (conversationId in persistedConversationIds) {
                        persist(userMessage, conversationId)
                    } else {
                        historyRepository.createWithFirstMessage(
                            conversationId, conversationTitle(messageText), userMessage.toStoredMessage(conversationId),
                        )
                        persistedConversationIds += conversationId
                    }
                }
                val memoryContext = try {
                    val provided = memoryContextPort.contextFor(conversationId, messageText)
                    provided.takeIf { items ->
                        items.size <= ChatContextBuilder.MAX_MEMORY_CONTEXT_ITEMS && items.all { item ->
                            fun validId(value: String): Boolean = value.length in 1..128 &&
                                value.all { it.isLetterOrDigit() || it in "._:-" }
                            item.status == "COMPLETED" && item.text.isNotBlank() &&
                                item.text.length <= ChatContextBuilder.MAX_CONTEXT_CHARS &&
                                validId(item.sourceMessageId) && item.sourceLineage.isNotEmpty() &&
                                item.sourceLineage.size <= DataOrigin.entries.size &&
                                item.sourceLineage.contains(item.origin) &&
                                if (item.carriesMemoryMetadata()) {
                                    item.origin == DataOrigin.MEMORY &&
                                        item.isVerifiedMemoryFor(conversationId, System.currentTimeMillis())
                                } else {
                                    item.conversationId == conversationId
                                }
                        }
                    }.orEmpty()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
                var context = ChatContextBuilder.build(
                    snapshot.conversation.messages,
                    messageText,
                    conversationId,
                    additionalContext = memoryContext,
                )
                val memoryInContext = context.filter { it.carriesMemoryMetadata() }
                val baseRequest = ModelChatRequest(
                    conversationId, messageText, sendId = userMessage.id, context = context,
                    bodySourceLineage = userMessage.sourceLineage,
                    localDemoGoogleHandoffAuthorization = googleHandoffAuthorization,
                )
                val memoryAuthorization = if (memoryInContext.isEmpty()) null else try {
                    memoryContextPort.authorizeForDispatch(baseRequest)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                val request = if (memoryInContext.isNotEmpty() && memoryAuthorization == null) {
                    context = ChatContextBuilder.build(
                        snapshot.conversation.messages,
                        messageText,
                        conversationId,
                        additionalContext = memoryContext.filterNot { it.carriesMemoryMetadata() },
                    )
                    baseRequest.copy(context = context)
                } else {
                    baseRequest.copy(memoryDispatchAuthorization = memoryAuthorization)
                }
                val streamBuffer = ChatStreamDeltaBuffer()
                val reply = try {
                    withTimeout(request.timeoutMillis) {
                        modelChat.send(request) { delta ->
                            streamBuffer.append(delta)?.let { publishStreamingDelta(conversationId, userMessage.id, it) }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    memoryAuthorization?.cancel()
                    throw cancelled
                } catch (failure: Exception) {
                    memoryAuthorization?.cancel()
                    throw failure
                }
                streamBuffer.flush()?.let { publishStreamingDelta(conversationId, userMessage.id, it) }
                if (memoryAuthorization != null && !memoryAuthorization.crossedBoundary() &&
                    !memoryAuthorization.wasOmitted()) {
                    memoryAuthorization.cancel()
                    throw PreDispatchModelChatFailure("Memory context did not cross the durable dispatch fence.")
                }
                currentCoroutineContext().ensureActive()
                if (activeMessageId != userMessage.id || mutableState.value.conversation.id != conversationId) {
                    markUnknown(userMessage, conversationId, "Request cancelled. A transmitted request may still have completed remotely.")
                    return@launch
                }
                val assistant = ChatMessage(UUID.randomUUID().toString(), MessageRole.ASSISTANT, reply.text,
                    nextMessageTime(snapshot.conversation.copy(messages = snapshot.conversation.messages + userMessage)),
                    origin = DataOrigin.MODEL_OUTPUT,
                    conversationId = conversationId,
                    sourceLineage = buildSet {
                        add(DataOrigin.MODEL_OUTPUT)
                        add(DataOrigin.USER_AUTHORED)
                        addAll(userMessage.sourceLineage)
                        context.forEach { addAll(it.sourceLineage) }
                    })
                mutableState.update { current ->
                    if (current.conversation.id != conversationId || activeMessageId != userMessage.id) current
                    else current.copy(isFinalizing = true)
                }
                finalizingMessageIds += userMessage.id
                withContext(NonCancellable) {
                    val assistantRecord = assistant.toStoredMessage(conversationId)
                    val completedIdentity = CompletedTurnIdentity(conversationId, userMessage.id, assistant.id)
                    val operation = if (historyRepository != null) {
                        val nextSourceGeneration = try {
                            historyRepository.nextMemoryRuntimeSourceGeneration(conversationId)
                        } catch (_: Exception) {
                            null
                        }
                        if (nextSourceGeneration == null || nextSourceGeneration <= 0L) {
                            null
                        } else {
                            try {
                                memoryRuntimeOutboxIdentityPort
                                    ?.identityFor(completedIdentity, nextSourceGeneration)
                                    ?.takeIf { it.matchesCompletedTurn(completedIdentity, nextSourceGeneration) }
                            } catch (_: Exception) {
                                null
                            }
                        }
                    } else {
                        null
                    }
                    val atomicallyEnqueued = if (operation != null && historyRepository != null) {
                        try {
                            historyRepository.completeTurnWithMemoryRuntimeOperation(
                                userMessage.id,
                                assistantRecord,
                                operation,
                            )
                        } catch (_: Exception) {
                            false
                        }
                    } else {
                        false
                    }
                    if (!atomicallyEnqueued) historyRepository?.completeTurn(userMessage.id, assistantRecord)
                    turnFinalized = true
                    mutableState.update { current ->
                        if (current.conversation.id != conversationId) current
                        else {
                            val ownsActiveRequest = activeMessageId == userMessage.id
                            current.copy(
                                conversation = current.conversation.copy(messages = current.conversation.messages
                                    .map { if (it.id == userMessage.id) it.copy(status = "COMPLETED") else it } + assistant),
                                isLoading = if (ownsActiveRequest) false else current.isLoading,
                                streamingPreview = current.streamingPreview.takeUnless { it?.sendId == userMessage.id },
                                isFinalizing = if (ownsActiveRequest) false else current.isFinalizing,
                                errorMessage = if (ownsActiveRequest) null else current.errorMessage,
                            )
                        }
                    }
                    if (historyRepository != null && turnFinalized && activeMessageId == userMessage.id &&
                        mutableState.value.conversation.id == conversationId) {
                        try {
                            completedTurnObserver?.onCompleted(completedIdentity)
                        } catch (_: Exception) {
                            // Observer failures must not change the completed Chat result.
                        }
                    }
                }
                refreshHistory()
            } catch (_: TimeoutCancellationException) {
                markUnknown(userMessage, conversationId, "The request timed out. Its remote outcome is unknown; retry explicitly.")
            } catch (cancelled: PreDispatchModelChatCancellation) {
                markFailed(userMessage, conversationId,
                    "Request cancelled before dispatch; no provider request was sent.", retryable = true)
            } catch (cancelled: CancellationException) {
                if (!turnFinalized) {
                    withContext(NonCancellable) { markUnknown(userMessage, conversationId, "Request cancelled. A transmitted request may still have completed remotely.") }
                }
            } catch (failure: PreDispatchModelChatFailure) {
                markFailureOrUnknown(userMessage, conversationId, failure.message ?: "The request was rejected before dispatch.", retryable = true)
            } catch (failure: ProviderModelChatFailure) {
                if (failure.mayHaveDispatched) {
                    markUnknown(userMessage, conversationId,
                        failure.message ?: "The remote outcome is uncertain. Check Usage before sending again.")
                } else {
                    markFailureOrUnknown(userMessage, conversationId,
                        failure.message ?: "The request was rejected before dispatch.", retryable = true)
                }
            } catch (failure: ModelChatFailure) {
                markFailureOrUnknown(userMessage, conversationId, failure.message ?: "The model request failed.")
            } catch (_: UsageLimitExceededException) {
                markFailureOrUnknown(userMessage, conversationId,
                    "ローカルの日次または月次Soft Limitを超えました。設定で上限を確認してください。", retryable = true)
            } catch (_: Exception) {
                markFailureOrUnknown(userMessage, conversationId, "Demo response failed. Please try again.")
            } finally {
                finalizingMessageIds -= userMessage.id
                if (activeMessageId == userMessage.id) { activeMessageId = null; activeJob = null }
            }
        }
    }

    fun cancelCurrent() {
        val id = activeMessageId ?: return
        if (id in finalizingMessageIds) return
        activeJob?.cancel()
        mutableState.update { current ->
            current.copy(
                isLoading = false,
                streamingPreview = current.streamingPreview.takeUnless { it?.sendId == id },
                errorMessage = "Request cancelled. A transmitted request may still have completed remotely.",
            )
        }
    }

    fun newConversation() {
        cancelCurrent()
        pendingLocalDemoGoogleHandoffAuthorization = null
        selectionGeneration += 1
        val id = UUID.randomUUID().toString()
        mutableState.update { it.copy(conversation = Conversation(id), editorValue = TextFieldValue(), editorSourceLineage = emptySet(),
            // A blank composer with inherited lineage still has stale IME callbacks to
            // invalidate before that lineage is cleared at this explicit fresh boundary.
            editorInputGeneration = if (it.editorValue.text.isEmpty() && it.editorSourceLineage.isEmpty()) {
                it.editorInputGeneration
            } else {
                it.editorInputGeneration + 1
            },
            isLoading = false, streamingPreview = null, isFinalizing = false, showingHistory = false,
            isRestoring = false, errorMessage = null, statusMessage = null,
            retryableFailedMessageIds = emptySet()) }
    }

    fun showHistory() {
        if (mutableState.value.isRestoring) return
        if (finalizingMessageIds.isNotEmpty()) {
            mutableState.update { it.copy(errorMessage = "応答の保存中は履歴を開けません。") }
            return
        }
        if (mutableState.value.isLoading) cancelCurrent()
        val generation = ++selectionGeneration
        viewModelScope.launch {
            try {
                val conversations = historyRepository?.list().orEmpty()
                if (generation != selectionGeneration) return@launch
                mutableState.update { it.copy(history = conversations, showingHistory = true, isLoading = false, streamingPreview = null, isFinalizing = false) }
            } catch (_: HistoryUnavailableException) {
                if (generation == selectionGeneration) mutableState.update { it.copy(errorMessage = "Saved history is unavailable because its encryption key or data is invalid.") }
            } catch (_: Exception) {
                if (generation == selectionGeneration) mutableState.update { it.copy(errorMessage = "Could not open saved history.") }
            }
        }
    }

    fun openConversation(id: String) {
        if (mutableState.value.isRestoring) return
        if (finalizingMessageIds.isNotEmpty()) {
            mutableState.update { it.copy(errorMessage = "応答の保存中は履歴を切り替えられません。") }
            return
        }
        cancelCurrent()
        val generation = ++selectionGeneration
        viewModelScope.launch {
            try {
                val saved = historyRepository?.get(id) ?: return@launch
                if (generation != selectionGeneration) return@launch
                persistedConversationIds += saved.id
                val persistenceWarningUpdates = mutableMapOf<String, String?>()
                val messages = saved.messages.map { message ->
                    if (message.status == "PENDING") {
                        val statusPersisted = tryPersistUnknownStatus(message.id, saved.id)
                        persistenceWarningUpdates[message.id] = if (statusPersisted) null else
                            "The saved history status for this message could not be updated; reopen history to reconcile."
                        message.copy(status = "OUTCOME_UNKNOWN").toChatMessage()
                    } else {
                        persistenceWarningUpdates[message.id] = null
                        message.toChatMessage()
                    }
                }
                if (generation != selectionGeneration) return@launch
                mutableState.update {
                    val warnings = it.historyPersistenceWarnings.toMutableMap()
                    persistenceWarningUpdates.forEach { (messageId, warning) ->
                        if (warning == null) warnings.remove(messageId) else warnings[messageId] = warning
                    }
                    it.copy(
                        conversation = Conversation(saved.id, messages, Instant.ofEpochMilli(saved.createdAt)),
                        showingHistory = false, isLoading = false, streamingPreview = null, isFinalizing = false,
                        historyPersistenceWarnings = warnings,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: HistoryUnavailableException) {
                if (generation == selectionGeneration) mutableState.update { it.copy(errorMessage = "Saved history is unavailable because its encryption key or data is invalid.") }
            } catch (_: Exception) {
                if (generation == selectionGeneration) mutableState.update { it.copy(errorMessage = "Could not open the selected conversation.") }
            }
        }
    }

    fun deleteCurrentConversation(expectedId: String) {
        if (finalizingMessageIds.isNotEmpty()) {
            mutableState.update { it.copy(errorMessage = "応答の保存中は会話を削除できません。") }
            return
        }
        val current = mutableState.value
        if (current.isRestoring || current.conversation.id != expectedId) {
            mutableState.update { it.copy(errorMessage = "削除対象の会話が切り替わったため、削除を中止しました。") }
            return
        }
        val id = expectedId
        cancelCurrent()
        val generation = ++selectionGeneration
        mutableState.update { it.copy(isRestoring = true, isLoading = false, isFinalizing = false, statusMessage = null) }
        viewModelScope.launch {
            try {
                historyRepository?.delete(id)
                if (generation != selectionGeneration) return@launch
                newConversation()
                refreshHistory()
                val completedGeneration = selectionGeneration
                mutableState.update { if (completedGeneration == selectionGeneration) it.copy(statusMessage = "この会話を削除しました。") else it }
            } catch (_: Exception) {
                if (generation == selectionGeneration) mutableState.update { it.copy(errorMessage = "この会話を削除できませんでした。", isRestoring = false) }
            }
        }
    }

    fun deleteAllHistory() {
        if (mutableState.value.isRestoring) return
        if (finalizingMessageIds.isNotEmpty()) {
            mutableState.update { it.copy(errorMessage = "応答の保存中は履歴を削除できません。") }
            return
        }
        cancelCurrent()
        val generation = ++selectionGeneration
        mutableState.update { it.copy(isRestoring = true, isLoading = false, isFinalizing = false, statusMessage = null) }
        viewModelScope.launch {
            try {
                historyRepository?.deleteAll()
                if (generation != selectionGeneration) return@launch
                newConversation()
                val completedGeneration = selectionGeneration
                mutableState.update { if (completedGeneration == selectionGeneration) it.copy(history = emptyList(), statusMessage = "全会話履歴を削除しました。") else it }
            } catch (_: Exception) {
                if (generation == selectionGeneration) mutableState.update { it.copy(errorMessage = "全会話履歴を削除できませんでした。", isRestoring = false) }
            }
        }
    }

    private fun restoreLatest() {
        val generation = selectionGeneration
        var generationToFinalize = generation
        viewModelScope.launch {
            try {
                usageRepository?.recoverAfterProcessRestart()
                val latest = historyRepository!!.latest()
                if (generation != selectionGeneration) return@launch
                if (latest == null) {
                    // Keep the new empty conversation in memory until its first message is sent.
                } else {
                    persistedConversationIds += latest.id
                    val persistenceWarningUpdates = mutableMapOf<String, String?>()
                    val messages = latest.messages.map { message ->
                        if (message.status == "PENDING") {
                            val statusPersisted = tryPersistUnknownStatus(message.id, latest.id)
                            persistenceWarningUpdates[message.id] = if (statusPersisted) null else
                                "The saved history status for this message could not be updated; reopen history to reconcile."
                        } else {
                            persistenceWarningUpdates[message.id] = null
                        }
                        message.copy(status = if (message.status == "PENDING") "OUTCOME_UNKNOWN" else message.status).toChatMessage()
                    }
                    if (generation != selectionGeneration) return@launch
                    if (latest.id != mutableState.value.conversation.id) {
                        selectionGeneration += 1
                        generationToFinalize = selectionGeneration
                    }
                    mutableState.update {
                        val warnings = it.historyPersistenceWarnings.toMutableMap()
                        persistenceWarningUpdates.forEach { (messageId, warning) ->
                            if (warning == null) warnings.remove(messageId) else warnings[messageId] = warning
                        }
                        it.copy(
                            conversation = Conversation(latest.id, messages, Instant.ofEpochMilli(latest.createdAt)),
                            historyPersistenceWarnings = warnings,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: HistoryUnavailableException) {
                if (generation == selectionGeneration) mutableState.update { it.copy(errorMessage = "Saved history is unavailable because its encryption key or data is invalid.") }
            } catch (_: Exception) {
                if (generation == selectionGeneration) mutableState.update { it.copy(errorMessage = "Could not restore saved history.") }
            } finally {
                if (generationToFinalize == selectionGeneration) mutableState.update { it.copy(isRestoring = false) }
            }
        }
    }

    private suspend fun persist(message: ChatMessage, conversationId: String) {
        historyRepository?.addMessage(message.toStoredMessage(conversationId))
    }
    private suspend fun tryPersistUnknownStatus(messageId: String, conversationId: String): Boolean = try {
        historyRepository?.updateStatus(messageId, conversationId, "OUTCOME_UNKNOWN") ?: true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    private fun nextMessageTime(conversation: Conversation): Instant = maxOf(
        Instant.now(), (conversation.messages.maxOfOrNull { it.createdAt } ?: Instant.EPOCH).plusMillis(1),
    )
    private fun publishStreamingDelta(conversationId: String, sendId: String, delta: String) {
        if (delta.isEmpty()) return
        mutableState.update { current ->
            val preview = current.streamingPreview
            if (current.conversation.id != conversationId || preview?.sendId != sendId) current
            else current.copy(streamingPreview = preview.copy(text = preview.text + delta))
        }
    }

    private suspend fun markUnknown(message: ChatMessage, conversationId: String, reason: String) {
        withContext(NonCancellable) {
            val statusPersisted = tryPersistUnknownStatus(message.id, conversationId)
            val persistenceWarning = if (statusPersisted) null else
                "The saved history status for this message could not be updated; reopen history to reconcile."
            mutableState.update { current ->
                val retryableIds = current.retryableFailedMessageIds - message.id
                val warnings = current.historyPersistenceWarnings.toMutableMap().apply {
                    if (persistenceWarning == null) remove(message.id) else put(message.id, persistenceWarning)
                }
                if (current.conversation.id != conversationId) {
                    val preview = current.streamingPreview.takeUnless { it?.sendId == message.id }
                    if (warnings == current.historyPersistenceWarnings && retryableIds == current.retryableFailedMessageIds &&
                        preview == current.streamingPreview) current
                    else current.copy(
                        streamingPreview = preview,
                        historyPersistenceWarnings = warnings,
                        retryableFailedMessageIds = retryableIds,
                    )
                } else {
                    val ownsActiveRequest = activeMessageId == message.id
                    current.copy(
                        isLoading = if (ownsActiveRequest) false else current.isLoading,
                        isFinalizing = if (ownsActiveRequest) false else current.isFinalizing,
                        conversation = current.conversation.copy(messages = current.conversation.messages
                            .map { if (it.id == message.id) it.copy(status = "OUTCOME_UNKNOWN") else it }),
                        errorMessage = if (ownsActiveRequest && statusPersisted) reason else current.errorMessage,
                        streamingPreview = current.streamingPreview.takeUnless { it?.sendId == message.id },
                        historyPersistenceWarnings = warnings,
                        retryableFailedMessageIds = retryableIds,
                    )
                }
            }
        }
    }
    private fun isRetryEligible(message: ChatMessage, state: ChatUiState): Boolean =
        !state.isLoading && !state.isFinalizing && !state.isRestoring && !state.showingHistory &&
            message.id !in state.historyPersistenceWarnings &&
            message.id in state.retryableFailedMessageIds &&
            message.conversationId == state.conversation.id &&
            message.role == MessageRole.USER && message.status == "FAILED" &&
            message.origin == DataOrigin.USER_AUTHORED &&
            message.sourceLineage == setOf(DataOrigin.USER_AUTHORED)

    private suspend fun markFailureOrUnknown(
        message: ChatMessage,
        conversationId: String,
        reason: String,
        retryable: Boolean = false,
    ) {
        if (currentCoroutineContext().isActive) {
            markFailed(message, conversationId, reason, retryable)
        } else {
            withContext(NonCancellable) {
                markUnknown(message, conversationId, "Request cancelled. A transmitted request may still have completed remotely.")
            }
        }
    }
    private suspend fun markFailed(
        message: ChatMessage,
        conversationId: String,
        reason: String = "Demo response failed. Please try again.",
        retryable: Boolean = false,
    ) {
        val ownsActiveRequest = activeMessageId == message.id && mutableState.value.conversation.id == conversationId
        if (ownsActiveRequest) {
            finalizingMessageIds += message.id
            mutableState.update { current ->
                if (current.conversation.id == conversationId && activeMessageId == message.id) {
                    current.copy(isFinalizing = true)
                } else current
            }
        }
        try {
            withContext(NonCancellable) {
                val statusPersisted = try {
                    historyRepository?.updateStatus(message.id, conversationId, "FAILED") ?: true
                } catch (_: Exception) {
                    false
                }
                val persistenceWarning = if (statusPersisted) null else
                    "The failure status for this message could not be saved; reopen history to check the saved record."
                mutableState.update { current ->
                    val retryableIds = current.retryableFailedMessageIds.toMutableSet().apply {
                        if (statusPersisted && retryable) add(message.id) else remove(message.id)
                    }
                    val warnings = current.historyPersistenceWarnings.toMutableMap().apply {
                        if (persistenceWarning == null) remove(message.id) else put(message.id, persistenceWarning)
                    }
                    if (current.conversation.id != conversationId) {
                        val preview = current.streamingPreview.takeUnless { it?.sendId == message.id }
                        if (warnings == current.historyPersistenceWarnings && preview == current.streamingPreview) current
                        else current.copy(streamingPreview = preview, historyPersistenceWarnings = warnings)
                    } else {
                        val stillOwnsActiveRequest = activeMessageId == message.id
                        current.copy(
                            isLoading = if (stillOwnsActiveRequest) false else current.isLoading,
                            isFinalizing = if (stillOwnsActiveRequest) false else current.isFinalizing,
                            conversation = current.conversation.copy(messages = current.conversation.messages
                                .map { if (it.id == message.id) it.copy(status = "FAILED") else it }),
                            errorMessage = if (stillOwnsActiveRequest) reason else current.errorMessage,
                            streamingPreview = current.streamingPreview.takeUnless { it?.sendId == message.id },
                            historyPersistenceWarnings = warnings,
                            retryableFailedMessageIds = retryableIds,
                        )
                    }
                }
            }
        } finally {
            if (ownsActiveRequest) finalizingMessageIds -= message.id
        }
    }
    private fun refreshHistory() {
        val generation = selectionGeneration
        viewModelScope.launch {
            runCatching { historyRepository?.list().orEmpty() }.onSuccess { list ->
                if (generation == selectionGeneration) mutableState.update { it.copy(history = list) }
            }
        }
    }

    companion object {
        fun factory(
            port: ModelChatPort,
            history: ConversationHistoryPort? = null,
            usage: UsageRepository? = null,
            completedTurnObserver: CompletedTurnObserver? = null,
            memoryRuntimeOutboxIdentityPort: MemoryRuntimeOutboxIdentityPort? = null,
            memoryContextPort: MemoryContextPort? = null,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ChatViewModel(
                    port,
                    history,
                    usage,
                    completedTurnObserver = completedTurnObserver,
                    memoryRuntimeOutboxIdentityPort = memoryRuntimeOutboxIdentityPort,
                    memoryContextPort = memoryContextPort ?: DisabledMemoryContextPort,
                ) as T
        }
    }
}

internal fun validateUsageLimits(dailyRequests: String, dailyTokens: String, monthlyRequests: String, monthlyTokens: String): UsageLimits {
    fun positiveLong(raw: String, label: String): Long {
        val value = raw.trim().toLongOrNull() ?: throw IllegalArgumentException("$label はLong範囲内の整数で入力してください。")
        require(value > 0) { "$label は1以上で入力してください。" }
        return value
    }
    val dailyRequestLimit = positiveLong(dailyRequests, "日次requests")
    val dailyTokenLimit = positiveLong(dailyTokens, "日次tokens")
    val monthlyRequestLimit = positiveLong(monthlyRequests, "月次requests")
    val monthlyTokenLimit = positiveLong(monthlyTokens, "月次tokens")
    require(dailyRequestLimit <= monthlyRequestLimit) { "日次requestsは月次requests以下にしてください。" }
    require(dailyTokenLimit <= monthlyTokenLimit) { "日次tokensは月次tokens以下にしてください。" }
    return UsageLimits(dailyRequestLimit, dailyTokenLimit, monthlyRequestLimit, monthlyTokenLimit)
}

private fun ChatMessage.toStoredMessage(conversationId: String) = StoredMessage(
    id, conversationId, role, text, classification, createdAt.toEpochMilli(), status, origin, sourceLineage.toSet(),
)

internal fun conversationTitle(firstMessage: String): String {
    val clean = buildString(firstMessage.length) {
        firstMessage.forEach { char -> append(if (char.isISOControl() || char == '\u2028' || char == '\u2029') ' ' else char) }
    }.replace(Regex("\\s+"), " ").trim()
    if (clean.isEmpty()) return "新しい会話"
    val limit = 48
    val codePointCount = clean.codePointCount(0, clean.length)
    val truncated = codePointCount > limit
    val visibleCodePoints = if (truncated) limit - 1 else limit
    val end = clean.offsetByCodePoints(0, minOf(codePointCount, visibleCodePoints))
    return clean.substring(0, end).trimEnd() + if (truncated) "…" else ""
}

internal fun conversationDisplayTitle(conversation: Conversation): String =
    conversation.messages.firstOrNull { it.role == MessageRole.USER }?.text?.let(::conversationTitle)
        ?: "新しい会話 · ${conversation.id.take(8)}"

internal fun storedConversationDisplayTitle(conversation: StoredConversation): String {
    val legacyTitle = Regex("^Conversation [0-9a-fA-F]{8}$").matches(conversation.title)
    if (!legacyTitle) return conversation.title
    return conversation.messages.firstOrNull { it.role == MessageRole.USER }?.text?.let(::conversationTitle)
        ?: conversation.title
}

private fun <T> Knowledge<T>.displayValue(): String = when (this) {
    Knowledge.UNKNOWN -> "UNKNOWN"
    is Knowledge.Known<*> -> value.toString()
}

private fun StoredMessage.toChatMessage() = ChatMessage(id, role, text, Instant.ofEpochMilli(createdAt), classification,
    status, origin, conversationId, sourceLineage.toSet())

@Composable
internal fun ChatScreen(
    chatViewModel: ChatViewModel = androidx.lifecycle.viewmodel.compose.viewModel(),
    credentials: CredentialRepository? = null,
    usage: UsageRepository? = null,
    onOpenTasks: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    settingsDestination: Boolean = false,
    onSettingsClosed: (() -> Unit)? = null,
    googleAuthorizationDemoViewModel: app.serea.android.googleauth.GoogleAuthorizationDemoViewModel? = null,
    privateGoogleAuthorizationViewModel: app.serea.android.googleauth.PrivateGoogleAuthorizationViewModel? = null,
    onOpenGoogleCalendarDemo: ((app.serea.android.calendar.CalendarProviderSession) -> Unit)? = null,
    focusClearRequest: Int = 0,
    diagnosticOnly: Boolean = false,
    cloudProbeChatWrapper: ((GatedCloudModelChatPort) -> ModelChatPort)? = null,
    memoryManagementRepository: MemoryManagementRepository = DisabledMemoryManagementRepository,
) {
    val state by chatViewModel.state.collectAsState()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val context = LocalContext.current
    val hostActivity = remember(context) {
        var current: android.content.Context? = context
        while (current != null && current !is Activity) current = (current as? ContextWrapper)?.baseContext
        current as? Activity
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val memoryManagementController = remember(memoryManagementRepository) {
        MemoryManagementController(memoryManagementRepository)
    }
    var settingsVisible by rememberSaveable(settingsDestination) { mutableStateOf(settingsDestination) }
    var previewVisible by remember { mutableStateOf(false) }
    var secretText by remember { mutableStateOf("") }
    var settingsMessage by remember { mutableStateOf("") }
    var overflowExpanded by remember { mutableStateOf(false) }
    var credentialReady by remember { mutableStateOf(credentials?.isConfigured() == true) }
    var dailyRequestsText by remember { mutableStateOf("20") }
    var dailyTokensText by remember { mutableStateOf(OllamaCloudRequestLimits.DAILY_TOKEN_BUDGET.toString()) }
    var monthlyRequestsText by remember { mutableStateOf(OllamaCloudRequestLimits.MONTHLY_REQUESTS.toString()) }
    var monthlyTokensText by remember { mutableStateOf(OllamaCloudRequestLimits.MONTHLY_TOKEN_BUDGET.toString()) }
    var freeAllowanceConfirmed by remember { mutableStateOf(false) }
    var cloudProbeRunning by remember { mutableStateOf(false) }
    var cloudProbeConfirmationVisible by remember { mutableStateOf(false) }
    var cloudProbeReceipt by remember { mutableStateOf<CloudProbeReceipt?>(null) }
    var cloudProbeCatalogStatus by remember { mutableStateOf(CloudCandidatePort.catalogStatus(System.currentTimeMillis())) }

    var usageSnapshot by remember { mutableStateOf<UsageSnapshot?>(null) }
    val modelSettings = remember(context) { ModelSelectionSettings(context.getSharedPreferences("model_selection", android.content.Context.MODE_PRIVATE)) }
    val modelRouter = remember { AdaptiveModelRouter(LocalModelCatalog()) }
    var modelPolicy by remember { mutableStateOf(if (diagnosticOnly) ModelRoutingPolicy() else modelSettings.load()) }
    var budgetAmountText by remember { mutableStateOf(modelPolicy.maxEstimatedCost?.toString().orEmpty()) }
    var budgetCurrencyText by remember { mutableStateOf(modelPolicy.budgetCurrencyCode.orEmpty()) }
    val modelCatalog by remember { mutableStateOf(LocalModelCatalog().all()) }
    val routePreview = remember(modelPolicy, state.input, state.conversation.messages.size) {
        modelRouter.select(RoutingRequest(state.input.trim(), state.conversation.messages.sumOf { it.text.length }), modelPolicy)
    }
    LaunchedEffect(settingsVisible) {
        if (settingsVisible) {
            // Settings can leave and re-enter the SaveableStateHolder route.
            // Refresh the editable budget draft from the committed policy on each entry.
            modelPolicy = modelSettings.load()
            budgetAmountText = modelPolicy.maxEstimatedCost?.toString().orEmpty()
            budgetCurrencyText = modelPolicy.budgetCurrencyCode.orEmpty()
            usageSnapshot = runCatching { usage?.snapshot() }.getOrNull()
            usageSnapshot?.limits?.let { limits ->
                dailyRequestsText = limits.dailyRequests.toString()
                dailyTokensText = limits.dailyTokens.toString()
                monthlyRequestsText = limits.monthlyRequests.toString()
                monthlyTokensText = limits.monthlyTokens.toString()
            }
            pollCloudProbeCatalogStatus { cloudProbeCatalogStatus = it }
        } else {
            freeAllowanceConfirmed = false
            cloudProbeConfirmationVisible = false
        }
    }
    LaunchedEffect(state.conversation.messages.size, state.isLoading, state.showingHistory, settingsVisible) {
        if (!state.showingHistory && !settingsVisible) {
            val targetIndex = state.conversation.messages.size + if (state.isLoading) 1 else 0
            if (targetIndex > 0) {
                withFrameNanos { }
                withFrameNanos { }
                listState.scrollToItem(targetIndex - 1)
            }
        }
    }
    DisposableEffect(hostActivity, settingsVisible) {
        val window = hostActivity?.window
        if (settingsVisible) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (settingsVisible) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    val keystoreProfile = remember(credentials, settingsVisible) {
        if (settingsVisible) runCatching { credentials?.securityProfile() }.getOrNull() ?: "未確認" else "未確認"
    }
    val configuration = LocalConfiguration.current
    val compactChat = configuration.fontScale >= 1.5f || configuration.screenWidthDp < 340
    var composerFocusAllowed by remember(focusClearRequest) {
        mutableStateOf(focusClearRequest == 0)
    }
    var composerRestoreFocusReady by remember(hostActivity, chatViewModel) {
        mutableStateOf(!chatViewModel.isActivitySelectionRestorePending())
    }
    LaunchedEffect(focusClearRequest) {
        if (focusClearRequest > 0) {
            composerFocusAllowed = false
            keyboard?.hide()
            focusManager.clearFocus(force = true)
            withFrameNanos { }
            keyboard?.hide()
            focusManager.clearFocus(force = true)
            withFrameNanos { }
            composerFocusAllowed = true
            focusManager.clearFocus(force = true)
            chatViewModel.finishEditorSelectionPreservation()
        }
    }
    LaunchedEffect(hostActivity, chatViewModel) {
        if (chatViewModel.isActivitySelectionRestorePending()) {
            // Do not reconnect the old IME selection before the ViewModel-backed value is restored.
            composerRestoreFocusReady = false
            keyboard?.hide()
            focusManager.clearFocus(force = true)
            withFrameNanos { }
            keyboard?.hide()
            focusManager.clearFocus(force = true)
            withFrameNanos { }
            focusManager.clearFocus(force = true)
            // Activity identity is checked by the ViewModel, so once this new
            // Activity has flushed stale IME focus we can release its restore
            // barrier even if the composer regained focus during the frames.
            chatViewModel.finishActivitySelectionRestore(hostActivity)
            composerRestoreFocusReady = true
        }
    }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        val screenModifier = Modifier.fillMaxSize().imePadding()
            .then(if (settingsVisible) Modifier.verticalScroll(rememberScrollState()) else Modifier)
            .padding(if (compactChat) 8.dp else 16.dp)
        Column(modifier = screenModifier, verticalArrangement = Arrangement.spacedBy(if (compactChat) 4.dp else 12.dp)) {
            Text("Serea", style = if (compactChat) MaterialTheme.typography.labelLarge else MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() })
            if (!diagnosticOnly && !settingsDestination && (!compactChat || onOpenTasks == null)) {
                Button(onClick = {
                    if (onOpenTasks != null) onOpenTasks()
                    else context.startActivity(android.content.Intent(context, app.serea.android.tasks.TasksActivity::class.java))
                }, modifier = Modifier.testTag("open_tasks")) { Text("タスク") }
            }
            if (diagnosticOnly) {
                Text(
                    "EMBEDDED CORE DIAGNOSTIC · synthetic Core + Mock AI · Chatはメモリ内のみ · 外部通信なし",
                    color = MaterialTheme.colorScheme.primary,
                    style = if (compactChat) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelLarge,
                )
                Text("合成プロンプトのみ使用してください。Core障害時はMock AIへフォールバックしません。",
                    style = MaterialTheme.typography.bodySmall)
            } else if (compactChat) {
                Text("DEMO · Cloud送信: 無効", color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelSmall, maxLines = 1)
            } else {
                Text("DEMO · Mock会話 · クラウドAI未接続", color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge)
                Text(
                    "Cloud未利用 · Provider利用条件/送信対象未承認 · 資格情報: ${if (credentialReady) "端末内に保存済み" else "未設定"} · オフラインでもデモ会話は利用できます。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (settingsVisible) {
                Text("モデル選択", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                Text("通常Chatは端末内のSerea Local DemoをRouter・Egress・Usage経路に通します。外部モデルCatalogは未確認のため選択できず、Cloud送信は無効です。選択設定は端末内に保存されます。",
                    style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        modelPolicy = modelPolicy.copy(mode = ModelSelectionMode.AUTO, manualModelId = null)
                        modelSettings.save(modelPolicy)
                    }, enabled = modelPolicy.mode != ModelSelectionMode.AUTO) { Text("自動") }
                    Button(onClick = {
                        modelPolicy = modelPolicy.copy(mode = ModelSelectionMode.MANUAL)
                        modelSettings.save(modelPolicy)
                    }, enabled = modelPolicy.mode != ModelSelectionMode.MANUAL) { Text("手動") }
                }
                Text("自動選択方針", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    AutoRoutingPolicy.entries.forEach { option ->
                        TextButton(onClick = {
                            modelPolicy = modelPolicy.copy(autoPolicy = option)
                            modelSettings.save(modelPolicy)
                        }, enabled = modelPolicy.autoPolicy != option) {
                            Text(when (option) { AutoRoutingPolicy.BALANCED -> "バランス重視"; AutoRoutingPolicy.COST_PRIORITY -> "費用優先"; AutoRoutingPolicy.QUALITY_PRIORITY -> "品質優先" })
                        }
                    }
                }
                Text("選択方式: ${if (modelPolicy.mode == ModelSelectionMode.AUTO) "自動" else "手動"} · 方針: ${when (modelPolicy.autoPolicy) { AutoRoutingPolicy.BALANCED -> "バランス重視"; AutoRoutingPolicy.COST_PRIORITY -> "費用優先"; AutoRoutingPolicy.QUALITY_PRIORITY -> "品質優先" }}", style = MaterialTheme.typography.bodyMedium)
                Text("選択モデルID: ${routePreview.selectedModelId ?: "なし"}" +
                    (modelPolicy.manualModelId?.let { " · 保存済み手動指定: $it" } ?: ""), style = MaterialTheme.typography.bodyMedium)
                routePreview.estimatedCost?.let { cost ->
                    Text("1要求の推定費用: ${cost.amount} ${cost.currencyCode} · 入力予約 ${cost.estimatedInputTokens} トークン / 出力予約 ${cost.reservedOutputTokens} トークン。Provider請求額ではありません。",
                        style = MaterialTheme.typography.bodySmall)
                } ?: Text("推定費用: 料金または通貨が未確認のため算出できません。", style = MaterialTheme.typography.bodySmall)
                routePreview.model?.let { model ->
                    Text("${model.displayName} · ${model.providerId} · Context ${model.contextWindow.knownInt()?.toString() ?: "UNKNOWN"} · 最大出力 ${model.maxOutput.knownInt()?.toString() ?: "UNKNOWN"} · 入力 ${model.capabilities.input.joinToString().ifEmpty { "UNKNOWN" }} · Tool ${model.capabilities.toolCalling.displayValue()} · Structured ${model.capabilities.structuredOutput.displayValue()} · Reasoning ${model.capabilities.reasoning.displayValue()} · 利用枠 ${model.contractLimits.displayValue()} · 利用可否 ${model.availability} · 最終確認 ${model.lastVerifiedAt ?: "UNKNOWN"} · 情報源 ${model.source ?: "UNKNOWN"}",
                        style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = budgetAmountText, onValueChange = { budgetAmountText = it.filter { c -> c.isDigit() || c == '.' } },
                        modifier = Modifier.weight(2f).testTag("model-budget-amount"), label = { Text("任意の1要求費用上限") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
                    OutlinedTextField(value = budgetCurrencyText, onValueChange = { budgetCurrencyText = it.filter(Char::isLetter).take(3).uppercase() },
                        modifier = Modifier.weight(1f).testTag("model-budget-currency"), label = { Text("通貨コード") }, singleLine = true)
                }
                Button(onClick = {
                    val amount = budgetAmountText.trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                    val currency = budgetCurrencyText.trim().uppercase()
                    runCatching {
                        require(budgetAmountText.isBlank() || amount != null && amount.isFinite() && amount >= 0)
                        require(amount == null || currency.matches(Regex("[A-Z]{3}")))
                        modelPolicy.copy(maxEstimatedCost = amount, budgetCurrencyCode = currency.takeIf { amount != null })
                    }.onSuccess { updated ->
                        modelSettings.save(updated); modelPolicy = updated
                        keyboard?.hide()
                        focusManager.clearFocus(force = true)
                        settingsMessage = "費用上限を保存しました。ローカル推定でありProvider請求上限ではありません。"
                    }.onFailure { settingsMessage = "費用上限を保存できません。金額と3文字の通貨コードを確認してください。" }
                }) { Text("ルーター設定を保存") }
                Text(if (modelCatalog.isEmpty()) "外部Providerモデル: 0 · Catalog未取得または未確認" else "外部Providerモデル: ${modelCatalog.size}")
                if (modelCatalog.isEmpty()) Text("外部Providerの手動モデル選択: 選択可能なモデルはありません。任意のモデルIDやProvider Hostは入力できません。",
                    style = MaterialTheme.typography.bodySmall)
                Text("判定: ${routePreview.task} · ${routePreview.reason}", style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Text("制約: ${routePreview.constraints.joinToString(" · ")}", style = MaterialTheme.typography.bodySmall)
                Text("候補除外: ${routePreview.excluded.joinToString { it.reason }.ifEmpty { "なし" }} · 未確認: ${routePreview.unknownFields.joinToString().ifEmpty { "なし" }}",
                    style = MaterialTheme.typography.bodySmall)
                Text("料金: 確認済みモデルがないため表示なし · Context: Catalog未確認 · 利用可否: 未確認 · 最終確認日時: なし · 本番Cloud: 無効",
                    style = MaterialTheme.typography.bodySmall)
                usageSnapshot?.let { usageState ->
                    Text("ローカルソフト上限（UTC）: 今日 ${usageState.dailyRequests}/${usageState.limits.dailyRequests} 件 · 予約推定 ${usageState.dailyEstimatedInputTokens + usageState.dailyEstimatedOutputTokens} / 実測 ${usageState.dailyProviderInputTokens + usageState.dailyProviderOutputTokens} トークン（上限 ${usageState.limits.dailyTokens}）",
                        style = MaterialTheme.typography.bodySmall)
                    Text("今月 ${usageState.monthlyRequests}/${usageState.limits.monthlyRequests} 件 · 予約推定 ${usageState.monthlyEstimatedInputTokens + usageState.monthlyEstimatedOutputTokens} / 実測 ${usageState.monthlyProviderInputTokens + usageState.monthlyProviderOutputTokens} トークン（上限 ${usageState.limits.monthlyTokens}） · 未確定 ${usageState.uncertainRequests}件",
                        style = MaterialTheme.typography.bodySmall)
                }
                Text("トークン数は入力長からの概算予約とProvider実測を区別します。Timeout/Cancel/使用量欠落では予約を戻しません。端末時計に基づくソフト上限で、Provider請求上限やクレジット制御ではありません。",
                    style = MaterialTheme.typography.bodySmall)
                Text("Cloudの設定可能な上限は日20 requests・月200 requests・日102400/月1024000 estimated tokensです。既存のより低い上限は維持します。",
                    style = MaterialTheme.typography.bodySmall)
                Text("UsageControlled経路の要求数と予約を記録します。ローカルDemoも予約・完了記録に含みますが、Provider実測や請求は発生しません。日次/月次はUTC境界です。",
                    style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = dailyRequestsText, onValueChange = { dailyRequestsText = it; settingsMessage = "" },
                        modifier = Modifier.weight(1f), label = { Text("日次requests") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                    OutlinedTextField(value = dailyTokensText, onValueChange = { dailyTokensText = it; settingsMessage = "" },
                        modifier = Modifier.weight(1f), label = { Text("日次tokens") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = monthlyRequestsText, onValueChange = { monthlyRequestsText = it; settingsMessage = "" },
                        modifier = Modifier.weight(1f), label = { Text("月次requests") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                    OutlinedTextField(value = monthlyTokensText, onValueChange = { monthlyTokensText = it; settingsMessage = "" },
                        modifier = Modifier.weight(1f), label = { Text("月次tokens") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                }
                Button(onClick = {
                    scope.launch {
                        runCatching {
                            val limits = validateUsageLimits(dailyRequestsText, dailyTokensText, monthlyRequestsText, monthlyTokensText)
                            usage?.updateLimits(limits) ?: error("Usage settings unavailable")
                            limits
                        }.onSuccess {
                            usageSnapshot = usage?.snapshot()
                            settingsMessage = "Soft Limit設定を保存しました。Provider請求上限ではありません。"
                            usageSnapshot?.limits?.let { effectiveLimits ->
                                dailyRequestsText = effectiveLimits.dailyRequests.toString()
                                dailyTokensText = effectiveLimits.dailyTokens.toString()
                                monthlyRequestsText = effectiveLimits.monthlyRequests.toString()
                                monthlyTokensText = effectiveLimits.monthlyTokens.toString()
                            }
                        }.onFailure {
                            settingsMessage = "Soft Limit設定を保存できません。日次/月次上限と正の数値を確認してください。"
                        }
                    }
                }, enabled = usage != null && runCatching {
                    validateUsageLimits(dailyRequestsText, dailyTokensText, monthlyRequestsText, monthlyTokensText)
                }.isSuccess) { Text("ソフト上限を保存") }
                runCatching { validateUsageLimits(dailyRequestsText, dailyTokensText, monthlyRequestsText, monthlyTokensText) }
                    .exceptionOrNull()?.message?.let { validationMessage ->
                        Text(validationMessage, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
                    }
            }
            if (!settingsDestination) {
                if (!compactChat) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = chatViewModel::newConversation, enabled = !state.isRestoring,
                            modifier = Modifier.weight(1f)) { Text("新しい会話") }
                        Button(onClick = chatViewModel::showHistory, enabled = !state.isRestoring,
                            modifier = Modifier.weight(1f)) { Text("履歴") }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!diagnosticOnly) {
                        Button(onClick = {
                            if (onOpenSettings != null) onOpenSettings()
                            else { settingsVisible = !settingsVisible; secretText = "" }
                        }, enabled = !state.isRestoring, modifier = Modifier.weight(1f).testTag("open_settings")) { Text("設定") }
                    } else if (cloudProbeChatWrapper != null) {
                        Button(onClick = { settingsVisible = true }, enabled = !state.isRestoring,
                            modifier = Modifier.weight(1f).testTag("open_cloud_probe")) { Text("固定Cloud probe") }
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        TextButton(onClick = { overflowExpanded = true }, enabled = !state.isRestoring,
                            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "その他の操作" }) { Text("その他の操作") }
                        DropdownMenu(expanded = overflowExpanded, onDismissRequest = { overflowExpanded = false }) {
                            if (compactChat) {
                                DropdownMenuItem(text = { Text("新しい会話") }, enabled = !state.isRestoring,
                                    onClick = { overflowExpanded = false; chatViewModel.newConversation() })
                                DropdownMenuItem(text = { Text("履歴") }, enabled = !state.isRestoring,
                                    onClick = { overflowExpanded = false; chatViewModel.showHistory() })
                            }
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text("この会話を削除", color = MaterialTheme.colorScheme.error) }, enabled = !state.isRestoring,
                                onClick = { overflowExpanded = false; chatViewModel.requestCurrentConversationDeletionConfirmation() })
                            DropdownMenuItem(text = { Text("全履歴を削除", color = MaterialTheme.colorScheme.error) }, enabled = !state.isRestoring,
                                onClick = { overflowExpanded = false; chatViewModel.requestAllHistoryDeletionConfirmation() })
                        }
                    }
                }
            }
            state.statusMessage?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            if (settingsVisible) {
                Text("Provider: Ollama Cloud · モデル: gemma4", style = MaterialTheme.typography.titleMedium)
                Text("API: https://ollama.com/api/chat · CLI tag gemma4:cloudとは別のAPI model IDです。", style = MaterialTheme.typography.bodySmall)
                Text("料金情報（2026-11-27確認）: 入力 \$0.14 / 1M tokens、出力 \$0.40 / 1M tokens。公式価格は従量課金表示です。",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Text("アカウントでgemma4が無料枠内と確認できない場合は送信しません。自動切替・有料利用はありません。アプリ内制限は0円を保証しません。",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Text("Cloud probe: 合成の公開文1件のみ · 入力推定上限 4096 tokens · 出力 1024 tokens · 日20件/月200件 · 同時1件。通常会話はDemoのままです。",
                    style = MaterialTheme.typography.bodySmall)
                Text("APIキー: ${if (credentialReady) "設定済み" else "未設定"}", style = MaterialTheme.typography.bodyMedium)
                Text("保存先: Android Keystoreで暗号化 · $keystoreProfile",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = secretText, onValueChange = { secretText = it },
                    modifier = Modifier.fillMaxWidth(), label = { Text("Ollama Cloud APIキー") },
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    singleLine = true, supportingText = { Text("端末内に暗号化保存します。キーは会話・保存状態・ログへ保存しません。設定を開いている間は画面キャプチャを無効にします。") })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val secret = secretText
                        secretText = ""
                        scope.launch {
                            runCatching { credentials?.store(secret.toCharArray()) }
                                .onSuccess { credentialReady = credentials?.isConfigured() == true; settingsMessage = "APIキーを暗号化保存しました。固定probeは価格・無料利用条件・最終確認が必要です。通常会話のCloud送信は無効のままです。" }
                                .onFailure { error -> settingsMessage = if (error is HardwareBackedKeyRequiredException)
                                    "Cloud APIキーにはHardware-backed Android Keystoreが必要です。この端末ではキーを保存しません。"
                                else "APIキーを安全に保存できませんでした。" }
                        }
                    }, enabled = secretText.isNotEmpty() && credentials != null) { Text("保存") }
                    TextButton(onClick = {
                        scope.launch {
                            runCatching { credentials?.currentHandle()?.let { credentials.delete(it) } }
                                .onSuccess { credentialReady = false; settingsMessage = "APIキーを削除しました。" }
                                .onFailure { settingsMessage = "APIキーを削除できませんでした。" }
                        }
                    }, enabled = credentialReady && credentials != null) { Text("削除") }
                }
                Text("固定probe予定本文: ${CloudLiveDispatchPolicy.FIXED_PROBE_PROMPT} · Chat入力/履歴/Google由来データは含めません。",
                    style = MaterialTheme.typography.bodySmall)
                Text("モデル・価格の確認: ${if (cloudProbeCatalogStatus.modelFresh) "モデル情報有効" else "モデル情報期限切れ"} · モデル確認 ${cloudProbeCatalogStatus.modelVerifiedAt ?: "未確認"} · ${if (cloudProbeCatalogStatus.priceFresh) "価格情報有効" else "価格情報期限切れ"} · 価格期限 ${cloudProbeCatalogStatus.priceExpiresAt ?: "不明"}",
                    style = MaterialTheme.typography.bodySmall)
                Text("確認済み価格: 入力 ${cloudProbeCatalogStatus.inputPricePerMillion ?: "不明"} / 1M tokens · 出力 ${cloudProbeCatalogStatus.outputPricePerMillion ?: "不明"} / 1M tokens · ${cloudProbeCatalogStatus.currency ?: "通貨不明"}。期限切れ・未確認時は送信できません。",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(checked = freeAllowanceConfirmed, onCheckedChange = { freeAllowanceConfirmed = it }, enabled = !cloudProbeRunning)
                    Text("Ollamaアカウントでgemma4無料利用可・残枠あり、購入クレジット/有料プラン/自動課金なしを確認しました")
                }
                Text("この確認後も、送信は別の確認画面で内容を見て確定するまで行いません。通常の会話はDemoのままです。",
                    style = MaterialTheme.typography.bodySmall)
                Button(onClick = {
                    val credentialRepo = credentials
                    val currentStatus = CloudCandidatePort.catalogStatus(System.currentTimeMillis())
                    when {
                        !currentStatus.ready -> settingsMessage = "モデルまたは価格の検証情報が期限切れです。送信しません。"
                        cloudProbeChatWrapper == null -> settingsMessage = "Embedded Coreセッションが利用できません。送信しません。"
                        !freeAllowanceConfirmed -> settingsMessage = "Ollamaアカウントの無料利用条件を確認してください。"
                        credentialRepo == null || usage == null || !credentialReady -> settingsMessage = "Hardware-backed Keystoreの資格情報とUsage状態が必要です。"
                        !runCatching { credentialRepo.isHardwareBacked() }.getOrDefault(false) -> settingsMessage = "Hardware-backed Android Keystoreが確認できません。送信しません。"
                        else -> cloudProbeConfirmationVisible = true
                    }
                }, enabled = CloudLiveDispatchPolicy.FIXED_SYNTHETIC_PROBE_ENABLED && cloudProbeCatalogStatus.ready &&
                    cloudProbeChatWrapper != null && freeAllowanceConfirmed && credentialReady && !cloudProbeRunning &&
                    credentials?.let { runCatching { it.isHardwareBacked() }.getOrDefault(false) } == true && usage != null) {
                    Text(if (cloudProbeRunning) "Cloud送信中…" else "固定Cloud probeを確認")
                }
                if (cloudProbeChatWrapper == null) {
                    Text("Embedded Coreセッションが利用できないためCloud probeは無効です。通常会話はDemoのままです。",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (!cloudProbeCatalogStatus.ready) {
                    Text("モデルまたは価格が期限切れ、または未確認です。Ollama公式情報の再検証なしに送信できません。",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                cloudProbeReceipt?.let { receipt ->
                    Text("固定probe結果 · ${receipt.sendId}", style = MaterialTheme.typography.titleSmall)
                    Text("応答: ${receipt.response.text.take(500)}", style = MaterialTheme.typography.bodySmall)
                    val usageRow = receipt.usage
                    Text(if (usageRow == null) "Usage台帳行を取得できません。再送せずUsage画面で確認してください。" else
                        "Usage: ${usageRow.usageStatus} · ${usageRow.providerInputTokens ?: "不明"}/${usageRow.providerOutputTokens ?: "不明"} provider tokens · " +
                            "Serea推定費用（Provider請求額ではない） ${usageRow.estimatedCost ?: "不明"} ${usageRow.currency ?: ""} (${usageRow.costStatus})",
                        style = MaterialTheme.typography.bodySmall)
                }
                if (cloudProbeConfirmationVisible) {
                    AlertDialog(
                        onDismissRequest = { cloudProbeConfirmationVisible = false },
                        title = { Text("固定Cloud probeの最終確認") },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("送信先: ${OllamaGemma4CloudCatalog.DESTINATION}")
                                Text("モデル: ${OllamaGemma4CloudCatalog.MODEL_ID} · 上限: 入力 ${OllamaCloudRequestLimits.INPUT_TOKENS} / 出力 ${OllamaCloudRequestLimits.OUTPUT_TOKENS} tokens")
                                Text("本文（固定の合成公開文）: ${CloudLiveDispatchPolicy.FIXED_PROBE_PROMPT}")
                                Text("会話履歴・入力中の文章・Google由来データは含めません。保存済みAPIキーをAuthorization: Bearerヘッダーに使用し、1回だけネットワーク送信します。")
                                Text("価格: 入力 ${cloudProbeCatalogStatus.inputPricePerMillion ?: "不明"} / 1M · 出力 ${cloudProbeCatalogStatus.outputPricePerMillion ?: "不明"} / 1M ${cloudProbeCatalogStatus.currency ?: ""} · 有効期限 ${cloudProbeCatalogStatus.priceExpiresAt ?: "不明"}")
                            }
                        },
                        confirmButton = {
                            Button(onClick = {
                                cloudProbeConfirmationVisible = false
                                val credentialRepo = credentials
                                val currentStatus = CloudCandidatePort.catalogStatus(System.currentTimeMillis())
                                val wrapCloudWithCore = cloudProbeChatWrapper
                                if (!currentStatus.ready || !freeAllowanceConfirmed || credentialRepo == null || usage == null ||
                                    wrapCloudWithCore == null || !credentialReady || !runCatching { credentialRepo.isHardwareBacked() }.getOrDefault(false)) {
                                    settingsMessage = "最終確認時に必要条件が変わりました。送信しません。"
                                    return@Button
                                }
                                scope.launch {
                                    cloudProbeRunning = true
                                    cloudProbeReceipt = null
                                    settingsMessage = "確認済みの固定合成probeを1回送信中です…"
                                    try {
                                        val receipt = withUsageSnapshotRefresh(
                                            snapshotReader = { usage.snapshot() },
                                            onSnapshot = { usageSnapshot = it },
                                        ) {
                                            CloudCandidatePort.create(credentialRepo, usage, chatWrapper = wrapCloudWithCore)
                                                .runFixedPublicContractProbe()
                                        }
                                        cloudProbeReceipt = receipt
                                        settingsMessage = "合成probe完了。応答とUsage台帳を以下に表示します。会話履歴には追加していません。"
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (failure: ProviderModelChatFailure) {
                                        settingsMessage = when (failure.kind) {
                                            ProviderFailureKind.AUTHENTICATION, ProviderFailureKind.CREDENTIAL_INVALID -> "認証に失敗しました。キーを確認してください。自動再送はありません。"
                                            ProviderFailureKind.USAGE_CREDITS_EXHAUSTED -> "無料利用枠を確認できないか使い切りました。有料利用や別モデルへの切替は行いません。"
                                            ProviderFailureKind.RATE_LIMITED -> "Providerのrate limitです。時間をおいてUsage状態を確認してください。自動再送はありません。"
                                            ProviderFailureKind.MODEL_UNAVAILABLE, ProviderFailureKind.FORBIDDEN -> "アカウントでgemma4を利用できません。別モデルへ切り替えず停止しました。"
                                            ProviderFailureKind.TIMEOUT, ProviderFailureKind.NETWORK -> "通信結果を確認できません。UsageでOUTCOME_UNKNOWNを確認し、再送しないでください。"
                                            else -> "Cloud probeが失敗しました。Usage状態を確認してください。再送は明示操作のみです。"
                                        }
                                    } catch (_: Exception) {
                                        settingsMessage = "Cloud probeが失敗しました。Usage状態を確認してください。自動再送はありません。"
                                    } finally {
                                        cloudProbeRunning = false
                                        freeAllowanceConfirmed = false
                                    }
                                }
                            }, enabled = !cloudProbeRunning) { Text("この内容を確認して1回送信") }
                        },
                        dismissButton = { TextButton(onClick = { cloudProbeConfirmationVisible = false }) { Text("キャンセル") } },
                    )
                }
                TextButton(onClick = { previewVisible = !previewVisible }) { Text(if (previewVisible) "送信予定プレビューを閉じる" else "送信予定内容をプレビュー") }
                if (previewVisible) {
                    val contextPreview = ChatContextBuilder.build(state.conversation.messages, state.input.trim(), state.conversation.id)
                    Text("ローカル表示のみ · Cloud送信は無効 · 秘密情報が含まれないことを証明するものではありません。",
                        style = MaterialTheme.typography.bodySmall)
                    Text("送信先候補: https://ollama.com/api/chat · 出所: USER_AUTHORED · 分類: UNKNOWN · 送信意思: なし · 状態: 無効",
                        style = MaterialTheme.typography.bodySmall)
                    Text("予定本文: ${state.input.trim()}", style = MaterialTheme.typography.bodyMedium)
                    Text("送信コンテキスト (${contextPreview.size} 件、文字数ベースの保守上限。厳密なトークン数ではありません):", style = MaterialTheme.typography.labelMedium)
                    contextPreview.forEach { item ->
                        Text("${item.role} · ${item.sourceMessageId} · ${item.origin} · ${item.classification} · ${item.status}: ${item.text}",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (settingsMessage.isNotEmpty()) Text(settingsMessage, style = MaterialTheme.typography.bodySmall)
                Text("Freeプランの利用枠とモデル数には上限があります。固定probe以外の通常会話のCloud送信は無効です。",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                HorizontalDivider()
                MemoryManagementPanel(memoryManagementController)
                if (!diagnosticOnly) {
                    HorizontalDivider()
                    if (privateGoogleAuthorizationViewModel != null) {
                        app.serea.android.googleauth.PrivateGoogleAuthorizationPanel(
                            viewModel = privateGoogleAuthorizationViewModel,
                            onOpenCalendar = onOpenGoogleCalendarDemo,
                        )
                    } else if (googleAuthorizationDemoViewModel == null) {
                        app.serea.android.googleauth.GoogleAuthorizationDemoPanel(
                            onOpenCalendar = onOpenGoogleCalendarDemo,
                        )
                    } else {
                        app.serea.android.googleauth.GoogleAuthorizationDemoPanel(
                            viewModel = googleAuthorizationDemoViewModel,
                            onOpenCalendar = onOpenGoogleCalendarDemo,
                        )
                    }
                }
                if (onSettingsClosed == null) {
                    Button(onClick = {
                        secretText = ""
                        settingsVisible = false
                    }) { Text("設定を閉じる") }
                }
            } else if (state.showingHistory) {
                Text("保存された会話", style = MaterialTheme.typography.titleMedium)
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.history, key = { it.id }) { conversation ->
                        TextButton(onClick = { chatViewModel.openConversation(conversation.id) }, modifier = Modifier.fillMaxWidth()) {
                            Text("${storedConversationDisplayTitle(conversation)} · ${conversation.messages.size}件")
                        }
                    }
                    if (state.history.isEmpty()) item { Text("履歴はありません。") }
                }
            } else {
                if (!compactChat) Text("会話: ${conversationDisplayTitle(state.conversation)}", style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (state.conversation.messages.isEmpty()) {
                    Text(if (state.isRestoring) "会話を復元しています…" else if (diagnosticOnly) "合成会話 · このセッションのメモリ内だけに保持されます。" else
                        if (compactChat) "端末内のデモ会話 · Cloud送信なし" else "端末内の暗号化履歴に保存されるデモ会話です。Cloud送信は無効です。",
                        style = if (compactChat) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge)
                }
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().testTag("conversation-list"), state = listState,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.conversation.messages, key = { it.id }) { message ->
                        Surface(color = if (message.role == MessageRole.USER) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                            shape = MaterialTheme.shapes.medium) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Text(if (message.role == MessageRole.USER) "あなた · ${message.status}" else if (diagnosticOnly) "Mock AI応答" else "デモ応答",
                                    style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                Text(message.text, style = MaterialTheme.typography.bodyLarge)
                                if (chatViewModel.canRetryFailedMessage(message.id)) {
                                    TextButton(
                                        onClick = { chatViewModel.retryFailedMessage(message.id) },
                                        modifier = Modifier.testTag("chat_retry_${message.id}"),
                                    ) { Text("このメッセージを再試行") }
                                }
                            }
                        }
                    }
                    state.streamingPreview?.takeIf { it.conversationId == state.conversation.id && it.text.isNotEmpty() }?.let { preview ->
                        item(key = "streaming-${preview.sendId}") {
                            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium) {
                                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                    Text("応答を受信中", style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                    Text(preview.text, style = MaterialTheme.typography.bodyLarge)
                                }
                            }
                        }
                    }
                    if (state.isLoading) item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                        CircularProgressIndicator(modifier = Modifier.padding(4.dp), strokeWidth = 2.dp)
                        Text(if (state.isFinalizing) "応答を保存しています…" else if (state.streamingPreview?.text?.isNotEmpty() == true) "応答を受信しています…" else if (diagnosticOnly) "Mock AI応答を準備しています…" else "Demo応答を準備しています…",
                            modifier = Modifier.padding(top = 8.dp))
                    } }
                }
            }
            state.errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) }
            state.conversation.messages.forEachIndexed { index, message ->
                state.historyPersistenceWarnings[message.id]?.let { warning ->
                    Text("Message ${index + 1}: $warning", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
                }
            }
            if (!settingsDestination) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val composerModifier = Modifier.weight(1f)
                        .focusProperties { canFocus = composerFocusAllowed && composerRestoreFocusReady }
                        .onFocusChanged { focusState ->
                            if (focusState.isFocused) {
                                chatViewModel.finishEditorSelectionPreservation()
                                if (composerRestoreFocusReady) {
                                    chatViewModel.finishActivitySelectionRestore(hostActivity)
                                }
                            }
                        }
                        .testTag("chat-composer")
                    val composerInputGeneration = state.editorInputGeneration
                    key(hostActivity, focusClearRequest, composerInputGeneration, state.editorSelectionCorrectionGeneration) {
                        OutlinedTextField(value = state.editorValue, onValueChange = { value ->
                            chatViewModel.updateEditorValue(value, composerInputGeneration)
                        },
                            modifier = composerModifier, label = { Text("メッセージ") },
                            enabled = !state.isLoading && !state.isRestoring && !state.showingHistory,
                            maxLines = if (compactChat) 1 else 4, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { chatViewModel.sendMessage(); keyboard?.hide() }),
                            supportingText = if (compactChat) null else ({ Text(if (diagnosticOnly) "合成入力専用。Mock AIのみで外部へ送信されず、履歴はディスク保存されません。" else "デモ専用。Cloudへは送信されません。") }))
                    }
                    if (state.isLoading && !state.isFinalizing) Button(onClick = chatViewModel::cancelCurrent, modifier = Modifier.padding(top = 8.dp)) { Text("キャンセル") }
                    else if (!state.isLoading) Button(onClick = { chatViewModel.sendMessage(); keyboard?.hide() },
                        enabled = state.input.isNotBlank() && !state.isRestoring && !state.showingHistory,
                        modifier = Modifier.padding(top = 8.dp)) { Text("送信") }
                }
            }
            if (state.deleteConfirmation == "current") {
                AlertDialog(
                    onDismissRequest = chatViewModel::clearDeleteConfirmation,
                    title = { Text("この会話を削除しますか？") },
                    text = {
                        Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                            Text("対象: ${state.deleteTargetTitle}")
                            Text("選択した会話のローカル履歴を削除します。")
                            Text("この操作はアプリ内から取り消せません。")
                        }
                    },
                    confirmButton = { TextButton(enabled = !state.isRestoring, onClick = {
                        chatViewModel.confirmCurrentConversationDeletion()
                    }) { Text("この会話を削除") } },
                    dismissButton = { TextButton(onClick = chatViewModel::clearDeleteConfirmation) { Text("キャンセル") } },
                )
            } else if (state.deleteConfirmation == "all") {
                AlertDialog(
                    onDismissRequest = chatViewModel::clearDeleteConfirmation,
                    title = { Text("全会話履歴を削除しますか？") },
                    text = {
                        Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                            Text("すべてのローカル会話履歴が削除されます。")
                            Text("この操作はアプリ内から取り消せません。")
                        }
                    },
                    confirmButton = { TextButton(enabled = !state.isRestoring, onClick = {
                        chatViewModel.confirmAllHistoryDeletion()
                    }) { Text("全履歴を削除") } },
                    dismissButton = { TextButton(onClick = chatViewModel::clearDeleteConfirmation) { Text("キャンセル") } },
                )
            }
        }
    }
}

@Composable
fun SereaTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val colors = if (darkTheme) darkColorScheme() else lightColorScheme()
    MaterialTheme(colorScheme = colors, content = content)
}

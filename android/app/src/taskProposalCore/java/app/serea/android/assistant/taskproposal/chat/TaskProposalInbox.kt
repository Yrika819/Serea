package app.serea.android.assistant.taskproposal.chat

import app.serea.android.ChatMessage
import app.serea.android.ModelChatRequest
import app.serea.android.ModelChatResponse
import app.serea.android.tasks.TaskProposal
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Stored as the reply when a proposal came with no text of its own. */
internal const val PROPOSAL_ONLY_REPLY = "提案があります。"

/**
 * A proposal nobody has opened yet, and the turn that carried it. It is either
 * a finished [proposal] or a [change] still to be matched to a task.
 */
internal class OfferedTaskProposal private constructor(
    val conversationId: String,
    val sendId: String,
    val proposal: TaskProposal?,
    val change: TaskChangeRequest?,
) {
    constructor(conversationId: String, sendId: String, proposal: TaskProposal) :
        this(conversationId, sendId, proposal, null)

    constructor(conversationId: String, sendId: String, change: TaskChangeRequest) :
        this(conversationId, sendId, null, change)
}

/**
 * Holds at most one unopened proposal, in memory only. A newer one replaces it,
 * and one send can offer only once.
 */
internal class TaskProposalInbox {
    private val lock = Any()
    private val offeredSends = HashSet<String>()
    private val mutablePending = MutableStateFlow<OfferedTaskProposal?>(null)
    val pending: StateFlow<OfferedTaskProposal?> = mutablePending.asStateFlow()

    fun offer(offered: OfferedTaskProposal): Boolean = synchronized(lock) {
        offeredSends.add(offered.sendId).also { if (it) mutablePending.value = offered }
    }

    /**
     * Holds the proposal of a finished reply, if it has one, and returns the
     * reply without it, so that only its text goes on to the chat.
     */
    suspend fun keep(request: ModelChatRequest, response: ModelChatResponse): ModelChatResponse {
        val proposal = response.taskProposal ?: return response
        // A cancelled or timed-out send offers nothing.
        coroutineContext.ensureActive()
        offer(OfferedTaskProposal(request.conversationId, request.sendId, proposal))
        return ModelChatResponse(response.text.ifEmpty { PROPOSAL_ONLY_REPLY }, response.usage)
    }

    /** Holds the change of a finished reply, under the same rules. */
    suspend fun keepChange(request: ModelChatRequest, change: TaskChangeRequest) {
        coroutineContext.ensureActive()
        offer(OfferedTaskProposal(request.conversationId, request.sendId, change))
    }

    /** Removes the proposal so that it can be opened once. */
    fun take(sendId: String): OfferedTaskProposal? = synchronized(lock) {
        mutablePending.value?.takeIf { it.sendId == sendId }?.also { mutablePending.value = null }
    }

    /** For an opening that failed. A newer proposal wins. */
    fun putBack(offered: OfferedTaskProposal) = synchronized(lock) {
        if (mutablePending.value == null) mutablePending.value = offered
    }

    /**
     * The proposal to announce among [messages]. It is announced only after its
     * turn finished, and dropped if that turn ended any other way.
     */
    fun announce(offered: OfferedTaskProposal?, messages: List<ChatMessage>): OfferedTaskProposal? {
        val turn = messages.firstOrNull { it.id == offered?.sendId } ?: return null
        return when (turn.status) {
            "COMPLETED" -> offered
            "PENDING" -> null
            else -> null.also { take(turn.id) }
        }
    }
}

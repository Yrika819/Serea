package app.serea.android.assistant.taskproposal.chat

import app.serea.android.ChatMessage
import app.serea.android.tasks.TaskProposal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A proposal nobody has opened yet, and the turn that carried it. */
internal class OfferedTaskProposal(
    val conversationId: String,
    val sendId: String,
    val proposal: TaskProposal,
)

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

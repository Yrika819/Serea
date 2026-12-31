package app.serea.android.assistant.taskproposal.trial

import app.serea.android.DataOrigin
import app.serea.android.DemoChatComposition
import app.serea.android.MockModelChatPort
import app.serea.android.ModelChatPort
import app.serea.android.ModelChatRequest
import app.serea.android.ModelChatResponse
import app.serea.android.UsageRepository
import app.serea.android.assistant.taskproposal.chat.TaskChangeRequest
import app.serea.android.assistant.taskproposal.chat.TaskProposalInbox
import app.serea.android.assistant.taskproposal.chat.hasReadableText
import app.serea.android.assistant.taskproposal.chat.isReadableProposalTitle
import app.serea.android.tasks.ProposalValidation
import app.serea.android.tasks.TaskProposal
import app.serea.android.tasks.TaskProposalOperation
import app.serea.android.tasks.validate
import java.time.DateTimeException
import java.time.LocalDate

internal const val TRIAL_PROPOSAL_REPLY =
    "お試し版の固定の返答です(AIではありません)。提案を1件用意しました。上の「開く」で内容を確認してください。承認するまでタスクは追加されません。"
internal const val TRIAL_REFUSED_REPLY =
    "お試し版の固定の返答です(AIではありません)。題名に使えない文字があるか長すぎるため、提案しませんでした。"
internal const val TRIAL_UNAVAILABLE_REPLY =
    "お試し版の固定の返答です(AIではありません)。提案機能を使えないため、提案しませんでした。タスク帳から手入力で追加できます。"

/** The same words whatever the task book holds: it is not read for a reply. */
internal const val TRIAL_CHANGE_REPLY =
    "お試し版の固定の返答です(AIではありません)。上の「開く」を押すと、この端末のタスク帳から題名が同じ未完了のタスクを探します。承認するまでタスクは変わりません。"
internal const val TRIAL_UNREADABLE_CHANGE_REPLY =
    "お試し版の固定の返答です(AIではありません)。読み方が1つに決まらないか、使えない文字や日付があるため、提案しませんでした。"
internal const val TRIAL_CHANGE_UNAVAILABLE_REPLY =
    "お試し版の固定の返答です(AIではありません)。提案機能を使えないため、提案しませんでした。タスク帳から手で変更できます。"

/** A Japanese keyboard often gives the full-width colon. */
private val COMMAND = Regex("^タスク追加[:：](.*)$", RegexOption.DOT_MATCHES_ALL)
private val CHANGE_COMMAND = Regex("^タスク(完了|変更|期限)[:：](.*)$", RegexOption.DOT_MATCHES_ALL)
private val ARROW = Regex("→|->")
private val DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val SPACES = charArrayOf(' ', '\u3000')

/** What a typed change command asks for. [request] is null when it cannot be read one way. */
internal class TypedChange(val request: TaskChangeRequest?)

/**
 * Reads "タスク完了: title", "タスク変更: title → new title" and
 * "タスク期限: title → YYYY-MM-DD or なし". Null when [message] is none of them.
 * Titles are taken as typed, less the spaces around the colon and the arrow.
 */
internal fun typedChange(message: String): TypedChange? {
    val match = CHANGE_COMMAND.matchEntire(message) ?: return null
    val command = match.groupValues[1]
    val rest = match.groupValues[2].trimStart(*SPACES)
    if (rest.isEmpty()) return null
    if (command == "完了") return TypedChange(TaskChangeRequest.Complete(rest))
    // More than one arrow could split the two values in more than one way.
    val arrow = ARROW.findAll(rest).toList().singleOrNull() ?: return TypedChange(null)
    val title = rest.substring(0, arrow.range.first).trimEnd(*SPACES)
    val value = rest.substring(arrow.range.last + 1).trimStart(*SPACES)
    if (title.isEmpty() || value.isEmpty()) return TypedChange(null)
    return TypedChange(if (command == "変更") rename(title, value) else reschedule(title, value))
}

/** A new title passes the same checks as the title of a new task. */
private fun rename(title: String, newTitle: String): TaskChangeRequest? {
    val asNewTask = TaskProposal(operation = TaskProposalOperation.CREATE, title = newTitle)
    return TaskChangeRequest.Rename(title, newTitle).takeIf {
        isReadableProposalTitle(newTitle) && asNewTask.validate() == ProposalValidation.Valid
    }
}

private fun reschedule(title: String, value: String): TaskChangeRequest? {
    val day = value.trimEnd(*SPACES)
    if (day == "なし") return TaskChangeRequest.Reschedule(title, null)
    if (!DATE.matches(day)) return null
    return try {
        TaskChangeRequest.Reschedule(title, LocalDate.parse(day))
    } catch (_: DateTimeException) {
        null
    }
}

/** Only words typed by the person count, not text brought in from mail or a calendar. */
private fun ModelChatRequest.isTyped(): Boolean = bodySourceLineage == setOf(DataOrigin.USER_AUTHORED)

/**
 * The trial build's chat: the ordinary local Demo chat, where typing one of the
 * task commands gives a fixed reply and one proposal. Nothing leaves the device
 * and no input is declared public.
 */
internal object TrialProposalChat {
    fun create(
        usage: UsageRepository,
        inbox: TaskProposalInbox,
        offersProposals: () -> Boolean,
        demo: ModelChatPort = MockModelChatPort(),
    ): ModelChatPort {
        val gated = DemoChatComposition.create(usage, FixedReplyPort(demo, offersProposals))
        return object : ModelChatPort {
            override suspend fun send(request: ModelChatRequest): ModelChatResponse = send(request, {})

            override suspend fun send(request: ModelChatRequest, onDelta: (String) -> Unit): ModelChatResponse {
                val response = gated.send(request, onDelta)
                val change = typedChange(request.message)?.request
                // Offered only when the reply that announces it was given.
                if (change != null && response.text == TRIAL_CHANGE_REPLY) inbox.keepChange(request, change)
                return inbox.keep(request, response)
            }
        }
    }

    /** Sits where the Demo reply is made, behind the Demo chat's own routing, check and accounting. */
    private class FixedReplyPort(
        private val demo: ModelChatPort,
        private val offersProposals: () -> Boolean,
    ) : ModelChatPort {
        override suspend fun send(request: ModelChatRequest): ModelChatResponse {
            typedChange(request.message)?.takeIf { request.isTyped() }?.let { return reply(it) }
            val title = COMMAND.matchEntire(request.message)?.groupValues?.get(1)?.trimStart(*SPACES)
            if (title.isNullOrEmpty() || !request.isTyped()) return demo.send(request)
            if (!offersProposals()) return ModelChatResponse(TRIAL_UNAVAILABLE_REPLY)
            val proposal = TaskProposal(operation = TaskProposalOperation.CREATE, title = title)
            if (!proposal.hasReadableText() || proposal.validate() != ProposalValidation.Valid) {
                return ModelChatResponse(TRIAL_REFUSED_REPLY)
            }
            return ModelChatResponse(TRIAL_PROPOSAL_REPLY, taskProposal = proposal)
        }

        private fun reply(change: TypedChange) = ModelChatResponse(
            when {
                !offersProposals() -> TRIAL_CHANGE_UNAVAILABLE_REPLY
                change.request == null -> TRIAL_UNREADABLE_CHANGE_REPLY
                else -> TRIAL_CHANGE_REPLY
            },
        )
    }
}

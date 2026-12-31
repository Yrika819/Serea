package app.serea.android.assistant.taskproposal.trial

import app.serea.android.DataOrigin
import app.serea.android.DemoChatComposition
import app.serea.android.MockModelChatPort
import app.serea.android.ModelChatPort
import app.serea.android.ModelChatRequest
import app.serea.android.ModelChatResponse
import app.serea.android.UsageRepository
import app.serea.android.assistant.taskproposal.chat.TaskProposalInbox
import app.serea.android.assistant.taskproposal.chat.hasReadableText
import app.serea.android.tasks.ProposalValidation
import app.serea.android.tasks.TaskProposal
import app.serea.android.tasks.TaskProposalOperation
import app.serea.android.tasks.validate

internal const val TRIAL_PROPOSAL_REPLY =
    "お試し版の固定の返答です(AIではありません)。提案を1件用意しました。上の「開く」で内容を確認してください。承認するまでタスクは追加されません。"
internal const val TRIAL_REFUSED_REPLY =
    "お試し版の固定の返答です(AIではありません)。題名に使えない文字があるか長すぎるため、提案しませんでした。"
internal const val TRIAL_UNAVAILABLE_REPLY =
    "お試し版の固定の返答です(AIではありません)。提案機能を使えないため、提案しませんでした。タスク帳から手入力で追加できます。"

/** A Japanese keyboard often gives the full-width colon. */
private val COMMAND = Regex("^タスク追加[:：](.*)$", RegexOption.DOT_MATCHES_ALL)

/**
 * The trial build's chat: the ordinary local Demo chat, where typing
 * "タスク追加: title" gives a fixed reply and one proposal. Nothing leaves the
 * device and no input is declared public.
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

            override suspend fun send(request: ModelChatRequest, onDelta: (String) -> Unit): ModelChatResponse =
                inbox.keep(request, gated.send(request, onDelta))
        }
    }

    /** Sits where the Demo reply is made, behind the Demo chat's own routing, check and accounting. */
    private class FixedReplyPort(
        private val demo: ModelChatPort,
        private val offersProposals: () -> Boolean,
    ) : ModelChatPort {
        override suspend fun send(request: ModelChatRequest): ModelChatResponse {
            val title = COMMAND.matchEntire(request.message)?.groupValues?.get(1)?.trimStart(' ', '\u3000')
            // Only words typed by the person count, not text brought in from mail or a calendar.
            if (title.isNullOrEmpty() || request.bodySourceLineage != setOf(DataOrigin.USER_AUTHORED)) {
                return demo.send(request)
            }
            if (!offersProposals()) return ModelChatResponse(TRIAL_UNAVAILABLE_REPLY)
            val proposal = TaskProposal(operation = TaskProposalOperation.CREATE, title = title)
            if (!proposal.hasReadableText() || proposal.validate() != ProposalValidation.Valid) {
                return ModelChatResponse(TRIAL_REFUSED_REPLY)
            }
            return ModelChatResponse(TRIAL_PROPOSAL_REPLY, taskProposal = proposal)
        }
    }
}

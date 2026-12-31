package app.serea.android.assistant.taskproposal.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.serea.android.ChatMessage
import app.serea.android.assistant.taskproposal.TaskProposalReviewScreen
import app.serea.android.assistant.taskproposal.trial.ProposalAvailability
import app.serea.android.assistant.taskproposal.trial.TaskProposalTrialSession

/**
 * The chat in [content] with a line saying that there is a proposal. Nothing
 * opens by itself: the press records the proposal in Core and shows the
 * existing review, and only that review's control approves it. The line is at
 * the top, so that the keyboard does not cover it.
 */
@Composable
internal fun TaskProposalChatSurface(
    messages: List<ChatMessage>,
    session: TaskProposalTrialSession,
    content: @Composable () -> Unit,
) {
    val review by session.review.collectAsState()
    val failedSend by session.failedSend.collectAsState()
    val availability by session.availability.collectAsState()
    val pending by session.inbox.pending.collectAsState()
    var announced by remember { mutableStateOf<OfferedTaskProposal?>(null) }
    LaunchedEffect(pending, messages) { announced = session.inbox.announce(pending, messages) }

    val open = review
    if (open != null) {
        Box(Modifier.fillMaxSize().navigationBarsPadding()) {
            TaskProposalReviewScreen(
                session = open,
                selectedTaskId = null,
                onResult = { result -> session.finish(open.snapshot.proposal.proposalId, result) },
                onClose = session::closeReview,
                actionScope = session.scope,
            )
        }
        return
    }
    Column(Modifier.fillMaxSize()) {
        if (availability == ProposalAvailability.UNAVAILABLE) {
            Text(
                "提案機能は使えません。手入力のタスクとチャットは使えます。",
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp).testTag("task_proposal_unavailable"),
            )
        }
        val offered = announced?.takeIf { it === pending && availability != ProposalAvailability.UNAVAILABLE }
        if (offered != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (failedSend == offered.sendId) "提案を開けませんでした。" else "提案があります",
                    Modifier.weight(1f).testTag("task_proposal_notice"),
                )
                Button(
                    modifier = Modifier.testTag("task_proposal_open"),
                    onClick = { session.open(offered.sendId) },
                ) { Text("開く") }
            }
        }
        Box(Modifier.weight(1f)) { content() }
    }
}

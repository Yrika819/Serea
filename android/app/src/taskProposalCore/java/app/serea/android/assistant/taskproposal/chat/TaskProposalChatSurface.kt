package app.serea.android.assistant.taskproposal.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.serea.android.ChatMessage
import app.serea.android.assistant.taskproposal.TaskProposalReviewScreen
import app.serea.android.assistant.taskproposal.TaskProposalReviewSession
import app.serea.android.assistant.taskproposal.core.CoreGatedTaskProposalRepository
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

/**
 * The chat in [content] with a line saying that there is a proposal. Nothing
 * opens by itself: the press records the proposal in Core and shows the
 * existing review, and only that review's control approves it.
 */
@Composable
internal fun TaskProposalChatSurface(
    messages: List<ChatMessage>,
    inbox: TaskProposalInbox,
    gate: CoreGatedTaskProposalRepository,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var review by remember { mutableStateOf<TaskProposalReviewSession?>(null) }
    var failedSend by remember { mutableStateOf<String?>(null) }
    val pending by inbox.pending.collectAsState()
    var announced by remember { mutableStateOf<OfferedTaskProposal?>(null) }
    LaunchedEffect(pending, messages) { announced = inbox.announce(pending, messages) }

    val open = review
    if (open != null) {
        TaskProposalReviewScreen(
            session = open,
            selectedTaskId = null,
            onResult = { result -> scope.launch { gate.finish(open.snapshot.proposal.proposalId, result) } },
            onClose = { review = null },
        )
        return
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) { content() }
        val offered = announced?.takeIf { it === pending }
        if (offered != null) {
            Row(
                Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (failedSend == offered.sendId) "提案を開けませんでした。" else "提案があります",
                    Modifier.weight(1f).testTag("task_proposal_notice"),
                )
                Button(
                    modifier = Modifier.testTag("task_proposal_open"),
                    onClick = {
                        val taken = inbox.take(offered.sendId) ?: return@Button
                        scope.launch {
                            try {
                                review = gate.review(taken.proposal)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                failedSend = taken.sendId
                                inbox.putBack(taken)
                            }
                        }
                    },
                ) { Text("開く") }
            }
        }
    }
}

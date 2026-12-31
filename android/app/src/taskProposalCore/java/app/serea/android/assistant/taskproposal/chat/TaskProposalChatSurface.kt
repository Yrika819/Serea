package app.serea.android.assistant.taskproposal.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.serea.android.ChatMessage
import app.serea.android.assistant.taskproposal.TaskProposalReviewScreen
import app.serea.android.assistant.taskproposal.trial.ProposalAvailability
import app.serea.android.assistant.taskproposal.trial.TaskProposalTrialSession
import app.serea.android.assistant.taskproposal.trial.TrialNotice
import app.serea.android.tasks.Task
import java.time.ZoneId
import java.time.format.DateTimeFormatter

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
    val choices by session.choices.collectAsState()
    val notice by session.notice.collectAsState()
    var announced by remember { mutableStateOf<OfferedTaskProposal?>(null) }
    LaunchedEffect(pending, messages) { announced = session.inbox.announce(pending, messages) }

    val open = review
    if (open != null) {
        Box(Modifier.fillMaxSize().navigationBarsPadding()) {
            TaskProposalReviewScreen(
                session = open,
                // The task the person picked, or the only one with the typed title.
                selectedTaskId = open.snapshot.proposal.targetTaskId,
                onResult = { result -> session.finish(open.snapshot.proposal.proposalId, result) },
                onClose = session::closeReview,
                actionScope = session.scope,
            )
        }
        return
    }
    choices?.let {
        TaskChoiceList(it.tasks, session::choose, session::cancelChoice)
        return
    }
    Column(Modifier.fillMaxSize()) {
        if (availability == ProposalAvailability.UNAVAILABLE) {
            Text(
                "提案機能は使えません。手入力のタスクとチャットは使えます。",
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp).testTag("task_proposal_unavailable"),
            )
        }
        notice?.let {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(noticeText(it), Modifier.weight(1f).testTag("task_proposal_trial_notice"))
                TextButton(onClick = session::dismissNotice) { Text("閉じる") }
            }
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

private fun noticeText(notice: TrialNotice): String = when (notice) {
    TrialNotice.NO_SUCH_TASK -> "題名が同じ未完了のタスクはありません。提案しませんでした。"
    TrialNotice.UNCHANGED -> "今の内容と同じため、提案しませんでした。"
    TrialNotice.NOT_POSSIBLE -> "この内容には変更できないため、提案しませんでした。"
    TrialNotice.TASK_CHANGED -> "選んだタスクが変わったため、提案しませんでした。"
}

/** Tasks with the same title, told apart by their deadline, description and creation. */
@Composable
private fun TaskChoiceList(tasks: List<Task>, onChoose: (String) -> Unit, onCancel: () -> Unit) {
    BackHandler(onBack = onCancel)
    Column(
        Modifier.fillMaxSize().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "同じ題名の未完了タスクが複数あります。対象を選んでください。",
            Modifier.semantics { heading() },
        )
        tasks.forEachIndexed { index, task ->
            OutlinedButton(
                modifier = Modifier.fillMaxWidth().testTag("task_proposal_choice_$index"),
                onClick = { onChoose(task.id) },
            ) { Text(choiceText(task), Modifier.fillMaxWidth()) }
        }
        TextButton(
            modifier = Modifier.testTag("task_proposal_choice_cancel"),
            onClick = onCancel,
        ) { Text("やめる") }
    }
}

private val CREATED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private const val DESCRIPTION_HEAD = 40

internal fun choiceText(task: Task, zone: ZoneId = ZoneId.systemDefault()): String {
    val due = listOfNotNull(task.dueDate, task.dueTime).joinToString(" ").ifEmpty { "なし" }
    val line = task.description.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
    val head = if (line.codePointCount(0, line.length) <= DESCRIPTION_HEAD) {
        line
    } else {
        line.substring(0, line.offsetByCodePoints(0, DESCRIPTION_HEAD)) + "…"
    }
    return "${task.title}\n期限: $due\n説明: ${head.ifEmpty { "（空欄）" }}\n" +
        "作成: ${CREATED.format(task.createdAt.atZone(zone))}"
}

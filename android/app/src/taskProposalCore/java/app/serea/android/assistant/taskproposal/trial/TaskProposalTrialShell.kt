package app.serea.android.assistant.taskproposal.trial

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.serea.android.ChatMessage
import app.serea.android.assistant.taskproposal.chat.TaskProposalChatSurface

/** The ordinary app screens in [content], marked as the trial build, with proposals above them. */
@Composable
internal fun TaskProposalTrialShell(
    session: TaskProposalTrialSession,
    messages: List<ChatMessage>,
    onTasksChanged: () -> Unit,
    content: @Composable () -> Unit,
) {
    val finished by session.finished.collectAsState()
    LaunchedEffect(finished) { if (finished > 0) onTasksChanged() }
    Column(Modifier.fillMaxSize()) {
        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.tertiaryContainer) {
            Text(
                "お試し版(AIには接続しません)",
                Modifier.statusBarsPadding().padding(horizontal = 12.dp, vertical = 4.dp)
                    .testTag("task_proposal_trial_banner"),
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Box(Modifier.weight(1f).consumeWindowInsets(WindowInsets.statusBars)) {
            TaskProposalChatSurface(messages, session, content)
        }
    }
}

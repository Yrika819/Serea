package app.serea.android.assistant.taskproposal.trial

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import app.serea.android.MainActivity
import app.serea.android.ModelChatPort
import app.serea.android.UsageRepository

/**
 * The trial build's start screen: the ordinary chat and task book, with task
 * proposals connected. Declared only by Embedded Core builds; see
 * docs/android/task-proposal-trial.md.
 */
class TaskProposalTrialActivity : MainActivity() {
    private val session by lazy { TaskProposalTrialRuntime.session(applicationContext) }

    override val usesEmbeddedCoreDiagnosticChat: Boolean get() = false

    override fun demoChatPort(usage: UsageRepository): ModelChatPort =
        TrialProposalChat.create(usage, session.inbox, session::offersProposals)

    @Composable
    override fun ShellFrame(shell: @Composable () -> Unit) {
        val state by chatViewModel.state.collectAsState()
        TaskProposalTrialShell(session, state.conversation.messages, shellTaskViewModel::refresh, shell)
    }
}

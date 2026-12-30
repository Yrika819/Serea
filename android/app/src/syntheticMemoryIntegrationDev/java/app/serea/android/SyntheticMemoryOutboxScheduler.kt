package app.serea.android

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import java.util.UUID

/** Durable, synthetic-only JobScheduler trigger for the Room outbox. */
internal class SyntheticMemoryOutboxScheduler(
    context: Context,
    private val databaseName: String,
    private val keyAlias: String,
) : CompletedTurnObserver {
    private val appContext = context.applicationContext

    init {
        require(databaseName.matches(DATABASE_NAME_PATTERN))
        require(keyAlias.matches(KEY_ALIAS_PATTERN))
    }

    /** Install a persisted safety-net scan before any synthetic Chat can complete. */
    fun scheduleStartupRecovery() {
        schedule(PERIODIC_JOB_ID, periodic = true)
        schedule(STARTUP_JOB_ID, periodic = false)
    }

    override suspend fun onCompleted(turn: CompletedTurnIdentity) {
        if (!turn.conversationId.startsWith("synthetic-chat-")) return
        onRecoveryNeeded()
    }

    /** Persist an immediate scan after a durable deletion intent or completed turn. */
    fun onRecoveryNeeded(minimumLatencyMs: Long = 0L) {
        require(minimumLatencyMs >= 0L)
        schedule(ONE_SHOT_JOB_ID, periodic = false, minimumLatencyMs = minimumLatencyMs)
    }

    fun cancel() {
        val scheduler = appContext.getSystemService(JobScheduler::class.java)
        scheduler.cancel(PERIODIC_JOB_ID)
        scheduler.cancel(STARTUP_JOB_ID)
        scheduler.cancel(ONE_SHOT_JOB_ID)
    }

    private fun schedule(jobId: Int, periodic: Boolean, minimumLatencyMs: Long = 0L) {
        val extras = PersistableBundle().apply {
            putString(EXTRA_DATABASE_NAME, databaseName)
            putString(EXTRA_KEY_ALIAS, keyAlias)
            // Distinguish a replaced JobInfo from a late onStopJob callback for the previous schedule.
            putString(EXTRA_SCHEDULE_TOKEN, UUID.randomUUID().toString())
        }
        val builder = JobInfo.Builder(jobId, ComponentName(appContext, SyntheticMemoryOutboxJobService::class.java))
            .setExtras(extras)
            .setPersisted(true)
        if (periodic) {
            builder.setPeriodic(PERIODIC_INTERVAL_MS)
        } else {
            builder.setMinimumLatency(minimumLatencyMs)
                .setOverrideDeadline(ONE_SHOT_DEADLINE_MS)
                .setBackoffCriteria(RETRY_BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        }
        val result = appContext.getSystemService(JobScheduler::class.java).schedule(builder.build())
        check(result == JobScheduler.RESULT_SUCCESS) { "Synthetic outbox job was not durably scheduled" }
    }

    companion object {
        internal const val PERIODIC_JOB_ID = 0x534101
        internal const val ONE_SHOT_JOB_ID = 0x534102
        internal const val STARTUP_JOB_ID = 0x534103
        internal const val EXTRA_DATABASE_NAME = "syntheticMemoryDatabaseName"
        internal const val EXTRA_KEY_ALIAS = "syntheticMemoryKeyAlias"
        internal const val EXTRA_SCHEDULE_TOKEN = "syntheticMemoryScheduleToken"
        internal const val PERIODIC_INTERVAL_MS = 15 * 60 * 1000L
        private const val ONE_SHOT_DEADLINE_MS = 30_000L
        private const val RETRY_BACKOFF_MS = 10_000L
        private val DATABASE_NAME_PATTERN = Regex("synthetic-joined-[0-9a-fA-F-]{36}\\.db")
        private val KEY_ALIAS_PATTERN = Regex("core-chat-history-[0-9a-fA-F-]{36}")
    }
}

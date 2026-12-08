package app.serea.android

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import java.util.UUID

/** Persisted, no-network wake policy for the opt-in formal Memory integration lane only. */
internal class SyntheticFormalMemoryRuntimeScheduler(
    context: Context,
    private val databaseName: String,
    private val historyKeyAlias: String,
) : MemoryRuntimeWakeScheduler {
    private val appContext = context.applicationContext

    init {
        require(databaseName.matches(DATABASE_NAME_PATTERN))
        require(historyKeyAlias.matches(KEY_ALIAS_PATTERN))
    }

    override fun scheduleStartupRecovery(): Boolean {
        val periodicScheduled = schedule(PERIODIC_JOB_ID, periodic = true)
        val startupScheduled = schedule(STARTUP_JOB_ID, minimumLatencyMs = 0L)
        return periodicScheduled || startupScheduled
    }

    override fun onRecoveryNeeded(minimumLatencyMs: Long): Boolean {
        require(minimumLatencyMs in 0..MAX_WAKE_DELAY_MS)
        return schedule(ONE_SHOT_JOB_ID, minimumLatencyMs = minimumLatencyMs)
    }

    override fun cancel() {
        val scheduler = appContext.getSystemService(JobScheduler::class.java)
        scheduler.cancel(PERIODIC_JOB_ID)
        scheduler.cancel(STARTUP_JOB_ID)
        scheduler.cancel(ONE_SHOT_JOB_ID)
    }

    fun hasDurableJob(jobId: Int): Boolean =
        appContext.getSystemService(JobScheduler::class.java)
            .getPendingJob(jobId) != null

    private fun schedule(
        jobId: Int,
        periodic: Boolean = false,
        minimumLatencyMs: Long = 0L,
    ): Boolean {
        val extras = PersistableBundle().apply {
            putString(EXTRA_DATABASE_NAME, databaseName)
            putString(EXTRA_HISTORY_KEY_ALIAS, historyKeyAlias)
            // A new schedule identity fences late callbacks from a replaced JobInfo.
            putString(EXTRA_SCHEDULE_TOKEN, UUID.randomUUID().toString())
        }
        val component = ComponentName(appContext, SyntheticFormalMemoryRuntimeJobService::class.java)
        val builder = JobInfo.Builder(jobId, component)
            .setExtras(extras)
            .setPersisted(true)
        if (periodic) {
            builder.setPeriodic(PERIODIC_INTERVAL_MS)
        } else {
            builder.setMinimumLatency(minimumLatencyMs)
                .setOverrideDeadline(minimumLatencyMs + ONE_SHOT_DEADLINE_MS)
                .setBackoffCriteria(RETRY_BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        }
        return try {
            appContext.getSystemService(JobScheduler::class.java).schedule(builder.build()) ==
                JobScheduler.RESULT_SUCCESS
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    companion object {
        internal const val PERIODIC_JOB_ID = 0x534201
        internal const val ONE_SHOT_JOB_ID = 0x534202
        internal const val STARTUP_JOB_ID = 0x534203
        internal const val EXTRA_DATABASE_NAME = "formalMemoryDatabaseName"
        internal const val EXTRA_HISTORY_KEY_ALIAS = "formalMemoryHistoryKeyAlias"
        internal const val EXTRA_SCHEDULE_TOKEN = "formalMemoryScheduleToken"
        internal const val PERIODIC_INTERVAL_MS = 15 * 60 * 1000L
        internal const val MAX_WAKE_DELAY_MS = 60 * 60 * 1000L
        private const val ONE_SHOT_DEADLINE_MS = 60_000L
        private const val RETRY_BACKOFF_MS = 10_000L
        private val DATABASE_NAME_PATTERN = Regex("(?:serea-history\\.db|formal-memory-runtime-[0-9a-fA-F-]{36}\\.db)")
        private val KEY_ALIAS_PATTERN = Regex("(?:serea-history-v1|formal-memory-runtime-[0-9a-fA-F-]{36})")
    }
}

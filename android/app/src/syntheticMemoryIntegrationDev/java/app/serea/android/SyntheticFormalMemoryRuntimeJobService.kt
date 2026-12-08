package app.serea.android

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import android.util.Log
import androidx.room.Room
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Separate-process durable recovery worker for the opt-in formal Memory runtime lane. */
internal class SyntheticFormalMemoryRuntimeJobService : JobService() {
    private data class ActiveRun(
        val generation: Long,
        val scheduleToken: String,
        val mayFinish: AtomicBoolean = AtomicBoolean(true),
        var job: Job? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeRuns = ActiveJobRunRegistry<ActiveRun>()
    private val nextRunGeneration = AtomicLong(0)
    private val workMutex = Mutex()

    override fun onStartJob(params: JobParameters): Boolean {
        val scheduleToken = params.extras.getString(SyntheticFormalMemoryRuntimeScheduler.EXTRA_SCHEDULE_TOKEN)
            ?: run {
                Log.w(TAG, "Formal Memory job start rejected; schedule identity missing")
                return false
            }
        val run = ActiveRun(nextRunGeneration.incrementAndGet(), scheduleToken)
        val previous = activeRuns.replace(params.jobId, run)
        Log.i(
            TAG,
            "Formal Memory job start; jobId=${params.jobId} runGeneration=${run.generation} replaced=${previous != null} previousGeneration=${previous?.generation ?: 0}",
        )
        previous?.let {
            it.mayFinish.set(false)
            it.job?.cancel()
        }
        run.job = scope.launch(start = CoroutineStart.LAZY) {
            val retry = try {
                workMutex.withLock { processOne(params) }
            } catch (_: CancellationException) {
                true
            } catch (failure: Exception) {
                Log.w(TAG, "Formal Memory recovery will retry (${failure.javaClass.simpleName})")
                true
            } catch (failure: LinkageError) {
                Log.w(TAG, "Formal Memory runtime unavailable; recovery will retry (${failure.javaClass.simpleName})")
                true
            }
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                val ownsActiveRun = activeRuns.finishIfOwner(
                    params.jobId,
                    run,
                    mayFinish = { run.mayFinish.compareAndSet(true, false) },
                ) { jobFinished(params, retry) }
                Log.i(
                    TAG,
                    "Formal Memory job finish decision; jobId=${params.jobId} runGeneration=${run.generation} ownsActiveRun=$ownsActiveRun retry=$retry finishCalled=$ownsActiveRun",
                )
                if (ownsActiveRun && activeRuns.isEmpty()) stopSelf()
                Log.i(
                    TAG,
                    "Formal Memory job terminal; jobId=${params.jobId} runGeneration=${run.generation} terminal=${if (ownsActiveRun) "FINISHED" else "STALE"}",
                )
            }
        }
        run.job?.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        Log.i(TAG, "FORMAL_MEMORY_JOB_STOP:START:jobId=${params.jobId}")
        val scheduleToken = params.extras.getString(SyntheticFormalMemoryRuntimeScheduler.EXTRA_SCHEDULE_TOKEN)
        if (scheduleToken == null) {
            Log.i(TAG, "FORMAL_MEMORY_JOB_STOP:TERMINAL:stopResult=MISSING_TOKEN:identityMatches=false")
            return false
        }
        val run = activeRuns.removeIfOwner(params.jobId) { it.scheduleToken == scheduleToken }
        if (run == null) {
            Log.i(TAG, "FORMAL_MEMORY_JOB_STOP:TERMINAL:stopResult=STALE_OR_MISSING:identityMatches=false")
            return false
        }
        run.mayFinish.set(false)
        run.job?.cancel()
        Log.i(TAG, "FORMAL_MEMORY_JOB_STOP:TERMINAL:stopResult=OWNER:identityMatches=true")
        return true
    }

    override fun onDestroy() {
        activeRuns.clear().forEach { run ->
            run.mayFinish.set(false)
            run.job?.cancel()
        }
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun processOne(params: JobParameters): Boolean {
        val databaseName = params.extras.getString(SyntheticFormalMemoryRuntimeScheduler.EXTRA_DATABASE_NAME)
            ?: return false
        val keyAlias = params.extras.getString(SyntheticFormalMemoryRuntimeScheduler.EXTRA_HISTORY_KEY_ALIAS)
            ?: return false
        if (!databaseName.matches(DATABASE_NAME_PATTERN) || !keyAlias.matches(KEY_ALIAS_PATTERN)) return false

        var database: SereaHistoryDatabase? = null
        var embeddedPort: EmbeddedCoreModelChatPort? = null
        return try {
            database = Room.databaseBuilder(applicationContext, SereaHistoryDatabase::class.java, databaseName)
                .addMigrations(
                    SereaHistoryDatabase.MIGRATION_1_2,
                    SereaHistoryDatabase.MIGRATION_2_3,
                    SereaHistoryDatabase.MIGRATION_3_4,
                    SereaHistoryDatabase.MIGRATION_4_5,
                    SereaHistoryDatabase.MIGRATION_5_6,
                    SereaHistoryDatabase.MIGRATION_6_7,
                    SereaHistoryDatabase.MIGRATION_7_8,
                    SereaHistoryDatabase.MIGRATION_8_9,
                    SereaHistoryDatabase.MIGRATION_9_10,
                    SereaHistoryDatabase.MIGRATION_10_11,
                    SereaHistoryDatabase.MIGRATION_11_12,
                    SereaHistoryDatabase.MIGRATION_12_13,
                    SereaHistoryDatabase.MIGRATION_13_14,
                    SereaHistoryDatabase.MIGRATION_14_15,
                )
                .build()
            val base = ChatSessionComposition(
                modelChatPort = EmbeddedCoreChatComposition.create(applicationContext),
                historyRepository = null,
                usageRepository = null,
                embeddedCoreDiagnostic = true,
            )
            embeddedPort = base.modelChatPort as? EmbeddedCoreModelChatPort ?: return true
            val session = SyntheticMemoryRuntimeChatSessionFactoryLoader.loadOrNull()
                ?.connect(
                    applicationContext,
                    base,
                    database,
                    KeystoreAesGcm(keyAlias),
                    NoOpMemoryRuntimeWakeScheduler,
                ) ?: return true
            val report = session.memoryRuntimeOutboxWorkPort?.processDue() ?: return true
            report.discoveryFailed || report.invalidClock || report.outcomes.any {
                it == MemoryRuntimeProcessingOutcome.RETRY_SCHEDULED ||
                    it == MemoryRuntimeProcessingOutcome.OUTCOME_UNKNOWN ||
                    it == MemoryRuntimeProcessingOutcome.NOT_CLAIMED
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "Formal Memory recovery will retry (${failure.javaClass.simpleName})")
            true
        } catch (failure: LinkageError) {
            Log.w(TAG, "Formal Memory runtime unavailable; recovery will retry (${failure.javaClass.simpleName})")
            true
        } finally {
            try {
                embeddedPort?.close()
            } catch (_: Exception) {
                // The next durable pass remains available; no user content is logged.
            }
            database?.close()
        }
    }

    private companion object {
        const val TAG = "SereaFormalMemoryJob"
        private val DATABASE_NAME_PATTERN = Regex("(?:serea-history\\.db|formal-memory-runtime-[0-9a-fA-F-]{36}\\.db)")
        private val KEY_ALIAS_PATTERN = Regex("(?:serea-history-v1|formal-memory-runtime-[0-9a-fA-F-]{36})")
    }
}

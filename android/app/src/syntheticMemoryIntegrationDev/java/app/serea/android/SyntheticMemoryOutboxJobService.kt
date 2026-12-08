package app.serea.android

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import android.util.Log
import androidx.room.Room
import app.serea.android.core.EmbeddedCoreAdapter
import app.serea.android.core.SyntheticInitializationFuture
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Android's persisted scheduler entry point, compiled only for the synthetic integration flavor. */
internal class SyntheticMemoryOutboxJobService : JobService() {
    private data class ActiveRun(
        val generation: Long,
        val scheduleToken: String,
        val mayFinish: AtomicBoolean = AtomicBoolean(true),
        var job: Job? = null,
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serialization = Mutex()
    private val activeRuns = ActiveJobRunRegistry<ActiveRun>()
    private val nextRunGeneration = AtomicLong(0)

    override fun onStartJob(params: JobParameters): Boolean {
        val scheduleToken = params.extras.getString(SyntheticMemoryOutboxScheduler.EXTRA_SCHEDULE_TOKEN)
            ?: run {
                Log.w(TAG, "Synthetic outbox job start rejected; schedule identity missing")
                return false
            }
        val run = ActiveRun(nextRunGeneration.incrementAndGet(), scheduleToken)
        val previous = activeRuns.replace(params.jobId, run)
        Log.i(
            TAG,
            "Synthetic outbox job start; jobId=${params.jobId} runGeneration=${run.generation} replaced=${previous != null} previousGeneration=${previous?.generation ?: 0}",
        )
        previous?.let {
            it.mayFinish.set(false)
            it.job?.cancel()
        }
        run.job = serviceScope.launch {
            val retry = try {
                serialization.withLock { processOne(applicationContext, params) }
            } catch (_: CancellationException) {
                true
            } catch (failure: Exception) {
                Log.w(TAG, "Synthetic outbox execution will retry (${failure.javaClass.simpleName})")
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
                    "Synthetic outbox job finish decision; jobId=${params.jobId} runGeneration=${run.generation} ownsActiveRun=$ownsActiveRun retry=$retry finishCalled=$ownsActiveRun",
                )
                if (ownsActiveRun && activeRuns.isEmpty()) stopSelf()
                Log.i(
                    TAG,
                    "Synthetic outbox job terminal; jobId=${params.jobId} runGeneration=${run.generation} terminal=${if (ownsActiveRun) "FINISHED" else "STALE"}",
                )
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        Log.i(TAG, "SYNTHETIC_OUTBOX_STOP:START:jobId=${params.jobId}")
        val scheduleToken = params.extras.getString(SyntheticMemoryOutboxScheduler.EXTRA_SCHEDULE_TOKEN)
        if (scheduleToken == null) {
            Log.i(TAG, "SYNTHETIC_OUTBOX_STOP:TERMINAL:stopResult=MISSING_TOKEN:identityMatches=false")
            return false
        }
        val run = activeRuns.removeIfOwner(params.jobId) { it.scheduleToken == scheduleToken }
        if (run == null) {
            Log.i(TAG, "SYNTHETIC_OUTBOX_STOP:TERMINAL:stopResult=STALE_OR_MISSING:identityMatches=false")
            return false
        }
        run.mayFinish.set(false)
        run.job?.cancel()
        Log.i(TAG, "SYNTHETIC_OUTBOX_STOP:TERMINAL:stopResult=OWNER:identityMatches=true")
        return true
    }

    override fun onDestroy() {
        activeRuns.clear().forEach { run ->
            run.mayFinish.set(false)
            run.job?.cancel()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun processOne(context: Context, params: JobParameters): Boolean {
        val databaseName = params.extras.getString(SyntheticMemoryOutboxScheduler.EXTRA_DATABASE_NAME)
            ?: return false
        val keyAlias = params.extras.getString(SyntheticMemoryOutboxScheduler.EXTRA_KEY_ALIAS)
            ?: return false
        if (!databaseName.matches(DATABASE_NAME_PATTERN) || !keyAlias.matches(KEY_ALIAS_PATTERN)) return false

        var database: SereaHistoryDatabase? = null
        var core: EmbeddedCoreAdapter? = null
        var coreInitialization: SyntheticInitializationFuture? = null
        var reschedule = true
        try {
            database = Room.databaseBuilder(context, SereaHistoryDatabase::class.java, databaseName).build()
            val dao = database.historyDao()
            val hasOutboxWork = dao.activeSyntheticOutboxCount() > 0 || dao.deferredSyntheticCompletions(64).isNotEmpty()
            val hasDeletionWork = dao.hasUnresolvedSyntheticDeletion() || dao.hasUnresolvedSyntheticMemoryItemDeletion()
            if (!hasOutboxWork && !hasDeletionWork) return false

            val adapter = EmbeddedCoreAdapter(context)
            core = adapter
            val initialization = adapter.initializeForCleanup()
            coreInitialization = initialization
            val lease = initialization.get(30, TimeUnit.SECONDS)
            if (hasDeletionWork) {
                val deletionCoordinator = SyntheticMemoryDeletionCoordinator(database, onRecoveryNeeded = {})
                var recoveredConversationDeletions = 0
                while (recoveredConversationDeletions < MAX_CONVERSATION_DELETIONS_PER_PASS) {
                    if (!deletionCoordinator.recoverOne(lease.handle)) break
                    recoveredConversationDeletions++
                }
                SyntheticMemoryItemForgetCoordinator(database, onRecoveryNeeded = {}).recoverPending(lease.handle)
            }
            if (dao.hasUnresolvedSyntheticDeletion() || dao.hasUnresolvedSyntheticMemoryItemDeletion()) {
                reschedule = true
                return reschedule
            }
            if (hasOutboxWork) {
                SyntheticMemoryOutboxWorker(database, cipher = KeystoreAesGcm(keyAlias)).processOne(
                    handle = lease.handle,
                    token = UUID.randomUUID().toString(),
                    leaseDurationMs = LEASE_DURATION_MS,
                )
            }
            reschedule = dao.activeSyntheticOutboxCount() > 0 ||
                dao.deferredSyntheticCompletions(64).isNotEmpty() ||
                dao.hasUnresolvedSyntheticDeletion() || dao.hasUnresolvedSyntheticMemoryItemDeletion()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            reschedule = true
        } finally {
            val initialization = coreInitialization
            val adapter = core
            if (initialization != null && adapter != null) {
                try {
                    initialization.registerCleanup(adapter).get(30, TimeUnit.SECONDS)
                } catch (_: Exception) {
                    reschedule = true
                }
            }
            database?.close()
        }
        return reschedule
    }

    companion object {
        private const val TAG = "SereaMemoryOutboxJob"
        private const val LEASE_DURATION_MS = 60_000L
        private const val MAX_CONVERSATION_DELETIONS_PER_PASS = 16
        private val DATABASE_NAME_PATTERN = Regex("synthetic-joined-[0-9a-fA-F-]{36}\\.db")
        private val KEY_ALIAS_PATTERN = Regex("core-chat-history-[0-9a-fA-F-]{36}")
    }
}

internal class ActiveJobRunRegistry<R : Any> {
    private val lock = Any()
    private val activeRuns = mutableMapOf<Int, R>()

    fun replace(jobId: Int, run: R): R? = synchronized(lock) {
        activeRuns.put(jobId, run)
    }

    fun removeIfOwner(jobId: Int, isOwner: (R) -> Boolean): R? = synchronized(lock) {
        val current = activeRuns[jobId] ?: return@synchronized null
        if (!isOwner(current)) return@synchronized null
        activeRuns.remove(jobId)
    }

    fun clear(): List<R> = synchronized(lock) {
        activeRuns.values.toList().also { activeRuns.clear() }
    }

    fun isEmpty(): Boolean = synchronized(lock) { activeRuns.isEmpty() }

    fun finishIfOwner(
        jobId: Int,
        run: R,
        mayFinish: () -> Boolean,
        finish: () -> Unit,
    ): Boolean = synchronized(lock) {
        if (activeRuns[jobId] !== run || !mayFinish()) return@synchronized false
        finish()
        activeRuns.remove(jobId)
        true
    }
}

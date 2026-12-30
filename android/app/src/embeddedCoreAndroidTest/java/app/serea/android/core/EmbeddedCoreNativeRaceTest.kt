package app.serea.android.core

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.serea_android_bridge.BridgeException
import uniffi.serea_android_bridge.beginInitialization as nativeBeginInitialization
import uniffi.serea_android_bridge.cancelInitialization as nativeCancelInitialization
import uniffi.serea_android_bridge.close as nativeClose
import uniffi.serea_android_bridge.diagnosticArm as nativeDiagnosticArm
import uniffi.serea_android_bridge.diagnosticArmBeforePublish as nativeDiagnosticArmBeforePublish
import uniffi.serea_android_bridge.diagnosticRelease as nativeDiagnosticRelease
import uniffi.serea_android_bridge.diagnosticReleaseBeforePublish as nativeDiagnosticReleaseBeforePublish
import uniffi.serea_android_bridge.diagnosticWaitBeforePublishEntered as nativeDiagnosticWaitBeforePublishEntered
import uniffi.serea_android_bridge.diagnosticWaitEntered as nativeDiagnosticWaitEntered
import uniffi.serea_android_bridge.getStatus as nativeStatus
import uniffi.serea_android_bridge.initializeCancellable as nativeInitializeCancellable
import uniffi.serea_android_bridge.schemaVersion as nativeSchema

/** Covers adapter-level ordering and a feature-gated checkpoint inside the synchronous Rust FFI. */
@RunWith(AndroidJUnit4::class)
class EmbeddedCoreNativeRaceTest {
    @Test fun cancellationLifecycleRaces() {
        cancelledQueuedCloseStillClosesAndAllowsReopen()
        cancelledRunningStatusStillFinishesBeforeQueuedClose()
        cancelledNativeInitializationIsReconciled()
    }

    // The adapter owns a process-wide handle. Only close after this initialization succeeds;
    // on timeout the callback queues cleanup even if initialization completes later.
    private fun initialize(adapter: EmbeddedCoreAdapter): SyntheticInitializationFuture =
        adapter.initializeForCleanup()

    private fun finish(
        native: GatedNative,
        closeQueued: Boolean,
        adapter: EmbeddedCoreAdapter,
        initializations: List<CompletableFuture<SyntheticCoreLease>>,
        database: File,
        cacheDirectory: File,
        primary: Throwable?,
    ) {
        var cleanupFailure: Throwable? = null
        try {
            SyntheticRaceCleanup.run(
                adapter, initializations, if (closeQueued) native.closeResult else null,
                60, TimeUnit.SECONDS, { native.releaseStatus.countDown() }, {},
            )
        } catch (failure: Throwable) {
            cleanupFailure = failure
        }
        if (cleanupFailure == null) {
            try { SyntheticRaceCleanup.removeOwnedSyntheticDatabase(database, cacheDirectory) }
            catch (failure: Throwable) { cleanupFailure = failure }
        }
        if (primary != null) {
            cleanupFailure?.let(primary::addSuppressed)
            throw primary
        }
        cleanupFailure?.let { throw it }
    }

    private class GatedNative : SyntheticCoreNative {
        val statusReturned = CountDownLatch(1)
        val releaseStatus = CountDownLatch(1)
        val closeResult = CompletableFuture<Unit>()
        override fun beginInitialization() = nativeBeginInitialization()
        override fun initialize(path: String) = nativeInitializeCancellable(path, nativeBeginInitialization())
        override fun initialize(path: String, operationId: ULong) = nativeInitializeCancellable(path, operationId)
        override fun cancelInitialization(operationId: ULong) = nativeCancelInitialization(operationId)
        override fun status(handle: ULong): Boolean {
            val result = nativeStatus(handle)
            statusReturned.countDown()
            check(releaseStatus.await(10, TimeUnit.SECONDS))
            return result
        }
        override fun schema(handle: ULong) = nativeSchema(handle)
        override fun close(handle: ULong) {
            try {
                nativeClose(handle)
                closeResult.complete(Unit)
            } catch (failure: Throwable) {
                closeResult.completeExceptionally(failure)
                throw failure
            }
        }
    }

    @Test fun cancelledQueuedCloseStillClosesAndAllowsReopen(): Unit = synchronized(EmbeddedCoreTestLock.monitor) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val native = GatedNative()
        val path = File(context.cacheDir, "synthetic-race-${UUID.randomUUID()}.db").absolutePath
        val adapter = EmbeddedCoreAdapter({ path }, native)
        val initializations = mutableListOf<CompletableFuture<SyntheticCoreLease>>()
        var closeQueued = false
        var primary: Throwable? = null
        try {
            val initialization = initialize(adapter).also { initializations.add(it) }
            val lease = initialization.get(60, TimeUnit.SECONDS)
            val status = adapter.getStatus()
            assertTrue(native.statusReturned.await(10, TimeUnit.SECONDS))
            val close = adapter.closeIfOwned(lease)
            // Retain the lease: an ambiguous close failure leaves ownership for cleanup to retry.
            closeQueued = true
            assertTrue(close.cancel(false))
            val afterClose = adapter.schemaVersion()
            native.releaseStatus.countDown()
            assertTrue(status.get(10, TimeUnit.SECONDS))
            assertTrue(close.isCancelled)
            assertThrows(ExecutionException::class.java) { afterClose.get(10, TimeUnit.SECONDS) }
            // The queued close ran despite cancellation of its Future.
            initialize(adapter).also { initializations.add(it) }.get(60, TimeUnit.SECONDS)
        } catch (error: Throwable) {
            primary = error
            throw error
        } finally {
            finish(native, closeQueued, adapter, initializations, File(path), context.cacheDir, primary)
        }
    }

    private fun elapsedRealtimeMsSince(startedAtNanos: Long): Double =
        (SystemClock.elapsedRealtimeNanos() - startedAtNanos) / 1_000_000.0

    private fun cancelledNativeInitializationIsReconciled(): Unit = synchronized(EmbeddedCoreTestLock.monitor) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adapter = EmbeddedCoreAdapter(context)
        val initializations = mutableListOf<CompletableFuture<SyntheticCoreLease>>()
        var checkpointEntered = false
        var publishCheckpointEntered = false
        var primary: Throwable? = null
        try {
            nativeDiagnosticArm()
            val initialization = initialize(adapter).also { initializations.add(it) }
            val nativeCancellation = initialization.observeNativeCancellation()
            val nativeCompletion = initialization.observeNativeCompletion()
            nativeDiagnosticWaitEntered()
            checkpointEntered = true

            // Cancellation is cooperative at a safe native stage boundary after Core::open and
            // before Core::recover: the recovery call and handle publication must not proceed. The
            // FFI call still owns its local Core and DB lock until it returns, so cleanup waits.
            val cancelRequestStartedAt = SystemClock.elapsedRealtimeNanos()
            assertTrue(initialization.cancel(false))
            val cancelRequestReturnMs = elapsedRealtimeMsSince(cancelRequestStartedAt)
            val nativeCancelStartedAt = SystemClock.elapsedRealtimeNanos()
            assertTrue("native token should accept cancellation", nativeCancellation.get(10, TimeUnit.SECONDS))
            val nativeCancelAckMs = elapsedRealtimeMsSince(nativeCancelStartedAt)
            val cleanup = checkNotNull(initialization.observeCleanup())
            assertFalse("native ownership must remain held until the FFI call returns", cleanup.isDone)
            assertFalse("native completion is distinct from the caller's cancellation", nativeCompletion.isDone)
            val releaseStartedAt = SystemClock.elapsedRealtimeNanos()
            nativeDiagnosticRelease()
            checkpointEntered = false
            val nativeOutcome = nativeCompletion.get(60, TimeUnit.SECONDS)
            assertNull("cancelled initialization must publish no handle", nativeOutcome.lease)
            assertTrue("cancellation error should be safely propagated", nativeOutcome.failure is IllegalStateException)
            assertTrue("native cancellation should remain the cause", nativeOutcome.failure?.cause is BridgeException.Cancelled)
            assertTrue(cleanup.get(60, TimeUnit.SECONDS))
            Log.i(
                "SereaEmbeddedCoreCancellationPerf",
                "stage=after-open-before-recover cancel_request_return_ms=$cancelRequestReturnMs " +
                    "native_cancel_ack_ms=$nativeCancelAckMs post_release_cleanup_ms=${elapsedRealtimeMsSince(releaseStartedAt)} " +
                    "guarantee=token-accepted-and-cleanup-completed-after-release-not-preemptive-stop",
            )
            assertTrue(initialization.isCancelled)
            assertThrows(ExecutionException::class.java) {
                adapter.getStatus().get(10, TimeUnit.SECONDS)
            }

            // Cancel again after recovery has returned and passed its final token check but before
            // the publication fence. The registry lock must still prevent a stale handle publish.
            nativeDiagnosticArmBeforePublish()
            val publicationRace = initialize(adapter).also { initializations.add(it) }
            val publicationCancellation = publicationRace.observeNativeCancellation()
            val publicationCompletion = publicationRace.observeNativeCompletion()
            nativeDiagnosticWaitBeforePublishEntered()
            publishCheckpointEntered = true
            val publicationCancelStartedAt = SystemClock.elapsedRealtimeNanos()
            assertTrue(publicationRace.cancel(false))
            val publicationCancelRequestReturnMs = elapsedRealtimeMsSince(publicationCancelStartedAt)
            val publicationAckStartedAt = SystemClock.elapsedRealtimeNanos()
            assertTrue(publicationCancellation.get(10, TimeUnit.SECONDS))
            val publicationCancelAckMs = elapsedRealtimeMsSince(publicationAckStartedAt)
            val publicationCleanup = checkNotNull(publicationRace.observeCleanup())
            assertFalse(publicationCleanup.isDone)
            val publicationReleaseStartedAt = SystemClock.elapsedRealtimeNanos()
            nativeDiagnosticReleaseBeforePublish()
            publishCheckpointEntered = false
            val publicationOutcome = publicationCompletion.get(60, TimeUnit.SECONDS)
            assertNull("cancelled publication must return no handle", publicationOutcome.lease)
            assertTrue(publicationOutcome.failure?.cause is BridgeException.Cancelled)
            assertTrue(publicationCleanup.get(60, TimeUnit.SECONDS))
            Log.i(
                "SereaEmbeddedCoreCancellationPerf",
                "stage=after-recover-before-publish cancel_request_return_ms=$publicationCancelRequestReturnMs " +
                    "native_cancel_ack_ms=$publicationCancelAckMs " +
                    "post_release_cleanup_ms=${elapsedRealtimeMsSince(publicationReleaseStartedAt)} " +
                    "guarantee=token-accepted-and-cleanup-completed-after-release-not-preemptive-stop",
            )
            assertThrows(ExecutionException::class.java) {
                adapter.getStatus().get(10, TimeUnit.SECONDS)
            }

            // Reopening proves cancelled initialization did not publish a stale handle or retain
            // the native process lock after the result was discarded.
            val replacement = initialize(adapter).also { initializations.add(it) }
            val lease = replacement.get(60, TimeUnit.SECONDS)
            assertTrue(adapter.getStatus().get(10, TimeUnit.SECONDS))
            assertTrue(adapter.closeIfOwned(lease).get(60, TimeUnit.SECONDS))
        } catch (error: Throwable) {
            primary = error
            throw error
        } finally {
            var cleanupFailure: Throwable? = null
            try {
                SyntheticRaceCleanup.run(
                    adapter, initializations, null, 60, TimeUnit.SECONDS,
                    {
                        if (checkpointEntered) nativeDiagnosticRelease()
                        if (publishCheckpointEntered) nativeDiagnosticReleaseBeforePublish()
                    }, {},
                )
            } catch (failure: Throwable) {
                cleanupFailure = failure
            }
            val failedTest = primary
            if (failedTest != null) cleanupFailure?.let(failedTest::addSuppressed)
            else cleanupFailure?.let { throw it }
        }
    }

    @Test fun cancelledRunningStatusStillFinishesBeforeQueuedClose(): Unit = synchronized(EmbeddedCoreTestLock.monitor) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val native = GatedNative()
        val path = File(context.cacheDir, "synthetic-race-${UUID.randomUUID()}.db").absolutePath
        val adapter = EmbeddedCoreAdapter({ path }, native)
        val initializations = mutableListOf<CompletableFuture<SyntheticCoreLease>>()
        var closeQueued = false
        var primary: Throwable? = null
        try {
            val initialization = initialize(adapter).also { initializations.add(it) }
            val lease = initialization.get(60, TimeUnit.SECONDS)
            val status = adapter.getStatus()
            assertTrue(native.statusReturned.await(10, TimeUnit.SECONDS))
            assertTrue(status.cancel(true))
            val close = adapter.closeIfOwned(lease)
            // Retain the lease: an ambiguous close failure leaves ownership for cleanup to retry.
            closeQueued = true
            val afterClose = adapter.getStatus()
            native.releaseStatus.countDown()
            close.get(60, TimeUnit.SECONDS)
            assertTrue(status.isCancelled)
            assertThrows(ExecutionException::class.java) { afterClose.get(10, TimeUnit.SECONDS) }
            initialize(adapter).also { initializations.add(it) }.get(60, TimeUnit.SECONDS)
        } catch (error: Throwable) {
            primary = error
            throw error
        } finally {
            finish(native, closeQueued, adapter, initializations, File(path), context.cacheDir, primary)
        }
    }
}

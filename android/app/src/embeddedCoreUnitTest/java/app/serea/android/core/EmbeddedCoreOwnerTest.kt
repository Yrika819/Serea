package app.serea.android.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test

class EmbeddedCoreOwnerTest {
    private class Fake : SyntheticCoreNative {
        @Volatile var current: ULong? = null
        var started: CountDownLatch? = null
        var proceed: CountDownLatch? = null
        var closeStarted: CountDownLatch? = null
        var closeProceed: CountDownLatch? = null
        var closeCount = 0
        var failNextClose = false
        var failureBeforeFfi: Throwable? = null
        var failureDuringCancellation: Throwable? = null
        var acceptNativeCancellation = false
        var cancellationRequests = 0
        override fun initialize(path: String): ULong {
            started?.countDown()
            check(proceed?.await(5, TimeUnit.SECONDS) != false)
            check(current == null)
            return 17uL.also { current = it }
        }
        override fun initialize(path: String, operationId: ULong): ULong {
            failureBeforeFfi?.let { failure ->
                failureBeforeFfi = null
                throw failure
            }
            return initialize(path)
        }
        override fun cancelInitialization(operationId: ULong): Boolean {
            cancellationRequests++
            failureDuringCancellation?.let { failure ->
                failureDuringCancellation = null
                throw failure
            }
            return acceptNativeCancellation
        }
        override fun status(handle: ULong): Boolean = current == handle
        override fun schema(handle: ULong): UInt { check(current == handle); return 3u }
        override fun close(handle: ULong) {
            closeStarted?.countDown()
            check(closeProceed?.await(5, TimeUnit.SECONDS) != false)
            check(current == handle)
            if (failNextClose) {
                failNextClose = false
                throw IllegalStateException("synthetic close failure")
            }
            closeCount++
            current = null
        }
    }

    @Test fun ffiEntryFailureDiscardsOperationTokenAndReportsFailureWithoutClaimingCancellation() {
        val fake = Fake().apply {
            failureBeforeFfi = LinkageError("synthetic FFI entry failure")
            acceptNativeCancellation = true
        }
        val attempt = EmbeddedCoreAdapter({ "synthetic" }, fake).initializeForCleanup()

        val nativeOutcome = attempt.observeNativeCompletion().get(5, TimeUnit.SECONDS)
        assertNull(nativeOutcome.lease)
        assertTrue(nativeOutcome.failure is IllegalStateException)
        assertTrue(nativeOutcome.failure?.cause is LinkageError)
        assertFalse("failure cleanup is not a caller cancellation", attempt.observeNativeCancellation().get(5, TimeUnit.SECONDS))
        assertEquals("the unused native token should be discarded exactly once", 1, fake.cancellationRequests)
        assertNull(fake.current)
        assertThrows(ExecutionException::class.java) { attempt.get(5, TimeUnit.SECONDS) }
    }

    @Test fun nativePanicCompletesTheFutureAndDiscardsItsReservedOperation() {
        val nativePanic = AssertionError("synthetic native panic")
        val fake = Fake().apply { failureBeforeFfi = nativePanic }
        val attempt = EmbeddedCoreAdapter({ "synthetic" }, fake).initializeForCleanup()

        val nativeOutcome = attempt.observeNativeCompletion().get(5, TimeUnit.SECONDS)
        assertNull(nativeOutcome.lease)
        assertSame(nativePanic, nativeOutcome.failure?.cause)
        assertFalse(attempt.observeNativeCancellation().get(5, TimeUnit.SECONDS))
        assertEquals(1, fake.cancellationRequests)
        assertThrows(ExecutionException::class.java) { attempt.get(5, TimeUnit.SECONDS) }
    }

    @Test fun nativeCancellationFailureIsObservableAndLateLeaseStillGetsCleaned() {
        val nativeFailure = AssertionError("synthetic native cancellation panic")
        val fake = Fake().apply {
            started = CountDownLatch(1)
            proceed = CountDownLatch(1)
            closeStarted = CountDownLatch(1)
            closeProceed = CountDownLatch(1)
            failureDuringCancellation = nativeFailure
        }
        val adapter = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val attempt = adapter.initializeForCleanup()
        var cleanup: CompletableFuture<Boolean>? = null
        try {
            assertTrue(fake.started!!.await(5, TimeUnit.SECONDS))
            assertTrue(attempt.cancel(false))
            val cancellationFailure = assertThrows(ExecutionException::class.java) {
                attempt.observeNativeCancellation().get(5, TimeUnit.SECONDS)
            }
            assertSame(nativeFailure, cancellationFailure.cause)
            cleanup = checkNotNull(attempt.observeCleanup())
            fake.proceed!!.countDown()
            assertTrue(fake.closeStarted!!.await(5, TimeUnit.SECONDS))
            assertNotNull(attempt.observeNativeCompletion().get(5, TimeUnit.SECONDS).lease)
            fake.closeProceed!!.countDown()
            assertTrue(cleanup.get(5, TimeUnit.SECONDS))
            assertNull(fake.current)
        } finally {
            fake.proceed!!.countDown()
            fake.closeProceed!!.countDown()
            if (!attempt.isCancelled) attempt.cancel(false)
            runCatching { attempt.observeCleanup()?.get(5, TimeUnit.SECONDS) }
            if (fake.current != null) runCatching { adapter.close().get(5, TimeUnit.SECONDS) }
        }
    }

    @Test fun timedOutInitializationCanCleanUpItsLateLease() {
        val fake = Fake().apply {
            started = CountDownLatch(1)
            proceed = CountDownLatch(1)
        }
        val adapter = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val initialization = adapter.initializeForCleanup()
        try {
            assertTrue(fake.started!!.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { initialization.get(50, TimeUnit.MILLISECONDS) }
            fake.proceed!!.countDown()
            val lease = initialization.get(5, TimeUnit.SECONDS)
            assertTrue(adapter.getStatus().get(5, TimeUnit.SECONDS))
            assertTrue(adapter.closeIfOwned(lease).get(5, TimeUnit.SECONDS))
            assertEquals(1, fake.closeCount)
            assertNull(fake.current)
        } finally {
            fake.proceed!!.countDown()
            val lease = initialization.get(5, TimeUnit.SECONDS)
            adapter.closeIfOwned(lease).get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun queuedInitializationCannotAcquireOwnerUntilFirstLeaseIsClosed() {
        val fake = Fake().apply {
            started = CountDownLatch(1)
            proceed = CountDownLatch(1)
        }
        val first = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val second = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val initial = first.initializeForCleanup()
        try {
            assertTrue(fake.started!!.await(5, TimeUnit.SECONDS))
            val competing = second.initializeForCleanup()
            fake.proceed!!.countDown()
            val lease = initial.get(5, TimeUnit.SECONDS)
            assertThrows(ExecutionException::class.java) { competing.get(5, TimeUnit.SECONDS) }
            assertTrue(second.getStatus().get(5, TimeUnit.SECONDS))
            assertEquals(0, fake.closeCount)
            assertTrue(first.closeIfOwned(lease).get(5, TimeUnit.SECONDS))
            val replacement = second.initializeForCleanup().get(5, TimeUnit.SECONDS)
            try {
                assertEquals(lease.handle, replacement.handle)
                assertFalse(first.closeIfOwned(lease).get(5, TimeUnit.SECONDS))
                assertTrue(second.getStatus().get(5, TimeUnit.SECONDS))
            } finally {
                second.closeIfOwned(replacement).get(5, TimeUnit.SECONDS)
            }
        } finally {
            fake.proceed!!.countDown()
            val lease = initial.get(5, TimeUnit.SECONDS)
            first.closeIfOwned(lease).get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun staleInitializationCleanupMustNotCloseReinitializedOwnerEvenWhenHandleIsReused() {
        val fake = Fake()
        val first = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val second = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val initialization = first.initializeForCleanup()
        val firstLease = initialization.get(5, TimeUnit.SECONDS)
        first.close().get(5, TimeUnit.SECONDS)
        val secondHandle = second.initialize().get(5, TimeUnit.SECONDS)
        try {
            assertEquals(firstLease.handle, secondHandle) // Native handle ABA.
            assertFalse(initialization.thenCompose { first.closeIfOwned(it) }.get(5, TimeUnit.SECONDS))
            assertEquals(1, fake.closeCount)
            assertTrue(second.getStatus().get(5, TimeUnit.SECONDS))
        } finally {
            if (fake.current != null) second.close().get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun failedConditionalCloseRetainsLeaseForRetry() {
        val fake = Fake()
        val adapter = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val lease = adapter.initializeForCleanup().get(5, TimeUnit.SECONDS)
        try {
            fake.failNextClose = true
            assertThrows(ExecutionException::class.java) { adapter.closeIfOwned(lease).get(5, TimeUnit.SECONDS) }
            assertTrue(adapter.getStatus().get(5, TimeUnit.SECONDS))
            assertTrue(adapter.closeIfOwned(lease).get(5, TimeUnit.SECONDS))
            assertNull(fake.current)
        } finally {
            if (fake.current != null) adapter.closeIfOwned(lease).get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun cancelledCloseStillReleasesOwnershipBeforeReinitialize() {
        val fake = Fake()
        fake.closeStarted = CountDownLatch(1)
        fake.closeProceed = CountDownLatch(1)
        val first = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val second = EmbeddedCoreAdapter({ "synthetic" }, fake)
        first.initialize().get(5, TimeUnit.SECONDS)
        val close = first.close()
        assertTrue(fake.closeStarted!!.await(5, TimeUnit.SECONDS))
        assertTrue(close.cancel(false))
        val next = second.initialize()
        fake.closeProceed!!.countDown()
        assertEquals(17uL, next.get(5, TimeUnit.SECONDS))
        second.close().get(5, TimeUnit.SECONDS)
        assertNull(fake.current)
    }

    @Test fun compatibilityObserverCancellationCleansAnUnobservedLateLease() {
        val fake = Fake().apply {
            started = CountDownLatch(1)
            proceed = CountDownLatch(1)
            closeStarted = CountDownLatch(1)
            closeProceed = CountDownLatch(1)
        }
        val first = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val second = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val observer = first.initialize()
        try {
            assertTrue(fake.started!!.await(5, TimeUnit.SECONDS))
            assertTrue(observer.cancel(false))
            fake.proceed!!.countDown()
            assertTrue("the unobserved lease must be closed", fake.closeStarted!!.await(5, TimeUnit.SECONDS))
            val queuedStatus = second.getStatus()
            fake.closeProceed!!.countDown()
            assertThrows(ExecutionException::class.java) { queuedStatus.get(5, TimeUnit.SECONDS) }
            assertEquals(1, fake.closeCount)
            assertNull(fake.current)
        } finally {
            fake.proceed!!.countDown()
            fake.closeProceed!!.countDown()
            if (fake.current != null) runCatching { first.close().get(5, TimeUnit.SECONDS) }
        }
    }

    @Test fun nativeCancellationObservationCompletesFalseAfterUncancelledSuccess() {
        val fake = Fake()
        val adapter = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val attempt = adapter.initializeForCleanup()
        try {
            val nativeOutcome = attempt.observeNativeCompletion().get(5, TimeUnit.SECONDS)
            assertNotNull(nativeOutcome.lease)
            assertNull(nativeOutcome.failure)
            assertFalse(attempt.cancel(false))
            assertFalse(attempt.observeNativeCancellation().get(5, TimeUnit.SECONDS))
            assertTrue(adapter.closeIfOwned(checkNotNull(nativeOutcome.lease)).get(5, TimeUnit.SECONDS))
            assertNull(fake.current)
        } finally {
            if (fake.current != null) runCatching { adapter.close().get(5, TimeUnit.SECONDS) }
        }
    }

    @Test fun nativeCompletionAndCleanupAreObservedSeparatelyAfterCallerCancellation() {
        val fake = Fake().apply {
            started = CountDownLatch(1)
            proceed = CountDownLatch(1)
            closeStarted = CountDownLatch(1)
            closeProceed = CountDownLatch(1)
        }
        val first = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val second = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val initialization = first.initializeForCleanup()
        val nativeCancellation = initialization.observeNativeCancellation()
        val nativeCompletion = initialization.observeNativeCompletion()
        var cleanup: CompletableFuture<Boolean>? = null
        try {
            assertTrue(fake.started!!.await(5, TimeUnit.SECONDS))
            assertTrue(initialization.cancel(false))
            assertFalse("fake native layer declines cancellation", nativeCancellation.get(5, TimeUnit.SECONDS))
            cleanup = checkNotNull(initialization.observeCleanup())
            assertFalse(cleanup.isDone)

            fake.proceed!!.countDown()
            assertTrue("the lease must enter cleanup after native completion", fake.closeStarted!!.await(5, TimeUnit.SECONDS))
            val nativeOutcome = nativeCompletion.get(5, TimeUnit.SECONDS)
            assertNotNull(nativeOutcome.lease)
            assertNull(nativeOutcome.failure)
            assertFalse("native completion must be observable before close finishes", cleanup.isDone)
            fake.closeProceed!!.countDown()
            assertTrue(cleanup.get(5, TimeUnit.SECONDS))
            assertTrue(initialization.isCancelled)
            assertThrows(ExecutionException::class.java) { second.getStatus().get(5, TimeUnit.SECONDS) }
            val lease = second.initializeForCleanup().get(5, TimeUnit.SECONDS)
            assertTrue(second.closeIfOwned(lease).get(5, TimeUnit.SECONDS))
            assertNull(fake.current)
        } finally {
            fake.proceed!!.countDown()
            fake.closeProceed!!.countDown()
            if (!initialization.isCancelled) initialization.cancel(false)
            runCatching { initialization.observeCleanup()?.get(5, TimeUnit.SECONDS) }
            if (fake.current != null) runCatching { first.close().get(5, TimeUnit.SECONDS) }
        }
    }

    @Test fun anotherAdapterCanCloseProcessOwnedCore() {
        val fake = Fake()
        val first = EmbeddedCoreAdapter({ "synthetic" }, fake)
        val second = EmbeddedCoreAdapter({ "synthetic" }, fake)
        first.initialize().get(5, TimeUnit.SECONDS)
        try {
            assertThrows(ExecutionException::class.java) { second.initialize().get(5, TimeUnit.SECONDS) }
            assertTrue(second.getStatus().get(5, TimeUnit.SECONDS))
            assertEquals(3u, second.schemaVersion().get(5, TimeUnit.SECONDS))
            second.close().get(5, TimeUnit.SECONDS)
            assertNull(fake.current)
        } finally {
            if (fake.current != null) first.close().get(5, TimeUnit.SECONDS)
        }
    }
}

package app.serea.android.core

import android.content.Context
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import uniffi.serea_android_bridge.BridgeException
import uniffi.serea_android_bridge.beginInitialization as beginCoreInitialization
import uniffi.serea_android_bridge.cancelInitialization as cancelCoreInitialization
import uniffi.serea_android_bridge.close as closeCore
import uniffi.serea_android_bridge.getStatus as coreStatus
import uniffi.serea_android_bridge.initializeCancellable as initializeCoreCancellable
import uniffi.serea_android_bridge.schemaVersion as coreSchemaVersion

internal interface SyntheticCoreNative {
    fun beginInitialization(): ULong = 0uL
    fun initialize(path: String): ULong
    fun initialize(path: String, operationId: ULong): ULong = initialize(path)
    fun cancelInitialization(operationId: ULong): Boolean = false
    fun status(handle: ULong): Boolean
    fun schema(handle: ULong): UInt
    fun close(handle: ULong)
}

internal class SyntheticCoreLease internal constructor(val handle: ULong, internal val generation: Any)

internal data class SyntheticNativeInitializationOutcome(
    val lease: SyntheticCoreLease?,
    val failure: Throwable?,
)

/**
 * Caller cancellation abandons observation and requests cooperative native cancellation. A request
 * is not proof that synchronous Core/SQLite work stopped: cleanup waits for the FFI call to reach a
 * safe checkpoint, discard its unpublished result, and release local Core/file-lock ownership.
 */
internal class SyntheticInitializationFuture(private val adapter: EmbeddedCoreAdapter) : CompletableFuture<SyntheticCoreLease>() {
    private val ownership = CompletableFuture<SyntheticCoreLease?>()
    private val nativeCompletion = CompletableFuture<SyntheticNativeInitializationOutcome>()
    private val nativeCancellationAction = AtomicReference<(() -> Boolean)?>(null)
    private val nativeCancellationSent = AtomicBoolean(false)
    private val nativeCancellationResult = CompletableFuture<Boolean>()
    private var lastCleanup: CompletableFuture<Boolean>? = null

    internal fun registerNativeCancellation(action: () -> Boolean) {
        check(nativeCancellationAction.compareAndSet(null, action))
        requestNativeCancellationIfCancelled()
    }

    /** Detached result: true means the native token accepted caller cancellation, not that work has stopped. */
    internal fun observeNativeCancellation(): CompletableFuture<Boolean> = nativeCancellationResult.thenApply { it }

    /** Detached operation result; it completes when the synchronous native call has returned. */
    internal fun observeNativeCompletion(): CompletableFuture<SyntheticNativeInitializationOutcome> =
        nativeCompletion.thenApply { it }

    private fun requestNativeCancellationIfCancelled() {
        if (!isCancelled) return
        val action = nativeCancellationAction.get() ?: return
        if (!nativeCancellationSent.compareAndSet(false, true)) return
        try {
            nativeCancellationResult.complete(action())
        } catch (failure: Throwable) {
            nativeCancellationResult.completeExceptionally(failure)
            if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
        }
    }

    internal fun completeOwnership(lease: SyntheticCoreLease) {
        // A completed operation with no accepted request has a terminal negative result.
        nativeCancellationResult.complete(false)
        nativeCompletion.complete(SyntheticNativeInitializationOutcome(lease, null))
        ownership.complete(lease)
        super.complete(lease)
    }

    internal fun failOwnership(failure: Throwable) {
        // Native initialization publishes no handle on failure; there is no lease to close.
        // If no cancellation action was reached, no native request was accepted.
        nativeCancellationResult.complete(false)
        nativeCompletion.complete(SyntheticNativeInitializationOutcome(null, failure))
        ownership.complete(null)
        super.completeExceptionally(failure)
    }

    override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
        val cancelled = super.cancel(false)
        if (cancelled) {
            registerCleanup(adapter)
            requestNativeCancellationIfCancelled()
        }
        return cancelled
    }

    override fun complete(value: SyntheticCoreLease): Boolean = throw UnsupportedOperationException("worker-owned completion")
    override fun completeExceptionally(ex: Throwable): Boolean = throw UnsupportedOperationException("worker-owned completion")
    override fun obtrudeValue(value: SyntheticCoreLease): Unit = throw UnsupportedOperationException("worker-owned completion")
    override fun obtrudeException(ex: Throwable): Unit = throw UnsupportedOperationException("worker-owned completion")
    override fun completeAsync(supplier: java.util.function.Supplier<out SyntheticCoreLease>): CompletableFuture<SyntheticCoreLease> =
        throw UnsupportedOperationException("worker-owned completion")
    override fun completeAsync(supplier: java.util.function.Supplier<out SyntheticCoreLease>, executor: java.util.concurrent.Executor): CompletableFuture<SyntheticCoreLease> =
        throw UnsupportedOperationException("worker-owned completion")
    override fun orTimeout(timeout: Long, unit: java.util.concurrent.TimeUnit): CompletableFuture<SyntheticCoreLease> =
        throw UnsupportedOperationException("worker-owned completion")
    override fun completeOnTimeout(value: SyntheticCoreLease, timeout: Long, unit: java.util.concurrent.TimeUnit): CompletableFuture<SyntheticCoreLease> =
        throw UnsupportedOperationException("worker-owned completion")

    @Synchronized
    internal fun registerCleanup(adapter: EmbeddedCoreAdapter): CompletableFuture<Boolean> {
        val result = lastCleanup ?: ownership.thenCompose { lease ->
            if (lease == null) CompletableFuture.completedFuture(true) else adapter.closeIfOwned(lease)
        }.also { lastCleanup = it }
        return result.thenApply { it }
    }

    /** Retry is explicit, preserving a failed attempt until a caller chooses to retry. */
    @Synchronized
    internal fun retryCleanup(): CompletableFuture<Boolean> {
        val previous = checkNotNull(lastCleanup)
        check(previous.isDone && previous.isCompletedExceptionally)
        val result = ownership.thenCompose { lease ->
            if (lease == null) CompletableFuture.completedFuture(true) else adapter.closeIfOwned(lease)
        }
        lastCleanup = result
        return result.thenApply { it }
    }

    /** A detached observer: cancelling it cannot cancel the pending cleanup. */
    @Synchronized
    internal fun observeCleanup(): CompletableFuture<Boolean>? = lastCleanup?.thenApply { it }
}

private object RealSyntheticCore : SyntheticCoreNative {
    override fun beginInitialization() = beginCoreInitialization()
    override fun initialize(path: String): ULong {
        val operationId = beginInitialization()
        return try {
            initializeCoreCancellable(path, operationId)
        } catch (failure: Throwable) {
            runCatching { cancelCoreInitialization(operationId) }
            throw failure
        }
    }
    override fun initialize(path: String, operationId: ULong) = initializeCoreCancellable(path, operationId)
    override fun cancelInitialization(operationId: ULong) = cancelCoreInitialization(operationId)
    override fun status(handle: ULong) = coreStatus(handle)
    override fun schema(handle: ULong) = coreSchemaVersion(handle)
    override fun close(handle: ULong) = closeCore(handle)
}

/** Isolated synthetic diagnostic only. Nothing here is connected to product UI or Room. */
class EmbeddedCoreAdapter internal constructor(
    private val path: () -> String,
    private val native: SyntheticCoreNative,
) {
    constructor(context: Context) : this(syntheticPath(context.applicationContext), RealSyntheticCore)

    companion object {
        private fun syntheticPath(appContext: Context): () -> String = {
            val directory = File(appContext.noBackupFilesDir, "serea-core")
            check(directory.isDirectory || directory.mkdirs())
            File(directory, "synthetic-v1.db").absolutePath
        }
        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "serea-synthetic-core").apply { isDaemon = true }
        }
        // Process-owned and accessed only on the single worker. Futures do not own the Core.
        private var handle: ULong? = null
        private var owner: SyntheticCoreNative? = null
        private var generation: Any? = null
    }

    private fun <T> submit(block: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        worker.execute {
            try { result.complete(block()) }
            catch (_: Exception) { result.completeExceptionally(IllegalStateException("Synthetic Core unavailable")) }
            catch (_: LinkageError) { result.completeExceptionally(IllegalStateException("Synthetic Core unavailable")) }
        }
        return result
    }

    private fun initializeCurrent(result: SyntheticInitializationFuture): SyntheticCoreLease {
        check(handle == null)
        val databasePath = path()
        val currentGeneration = Any()
        val operationId = native.beginInitialization()
        result.registerNativeCancellation { native.cancelInitialization(operationId) }
        val current = try {
            native.initialize(databasePath, operationId)
        } catch (failure: Throwable) {
            // If the JNI/UniFFI entry itself failed before its Rust RAII guard could consume the
            // token, release that registration without replacing the original native failure.
            runCatching { native.cancelInitialization(operationId) }
            throw failure
        }
        handle = current
        owner = native
        generation = currentGeneration
        return SyntheticCoreLease(current, currentGeneration)
    }

    fun initialize(): CompletableFuture<ULong> {
        val ownedInitialization = initializeForCleanup()
        val observer = CompletableFuture<ULong>()
        ownedInitialization.whenComplete { lease, failure ->
            if (failure == null) observer.complete(checkNotNull(lease).handle)
            else observer.completeExceptionally(failure)
        }
        observer.whenComplete { _, _ ->
            if (observer.isCancelled && !ownedInitialization.cancel(false)) {
                // If native completion won the race, the legacy observer may still be cancelled
                // before it receives the handle; close the now-unobserved published lease.
                ownedInitialization.registerCleanup(this)
            }
        }
        return observer
    }

    internal fun initializeForCleanup(): SyntheticInitializationFuture {
        val result = SyntheticInitializationFuture(this)
        worker.execute {
            try {
                result.completeOwnership(initializeCurrent(result))
            } catch (failure: Throwable) {
                result.failOwnership(IllegalStateException("Synthetic Core unavailable", failure))
                if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
            }
        }
        return result
    }

    internal fun closeIfOwned(lease: SyntheticCoreLease): CompletableFuture<Boolean> = submit {
        if (generation !== lease.generation) false else {
            closeCurrent()
            true
        }
    }
    fun getStatus(): CompletableFuture<Boolean> = submit { checkNotNull(owner).status(checkNotNull(handle)) }
    fun schemaVersion(): CompletableFuture<UInt> = submit { checkNotNull(owner).schema(checkNotNull(handle)) }
    fun close(): CompletableFuture<Unit> = submit { closeCurrent() }

    private fun closeCurrent() {
        val current = checkNotNull(handle)
        val currentOwner = checkNotNull(owner)
        try {
            currentOwner.close(current)
            handle = null
            owner = null
            generation = null
        } catch (failure: BridgeException.StorageUnavailable) {
            // Rust removes the handle before shutdown; this error means it was consumed.
            handle = null
            owner = null
            generation = null
            throw failure
        }
        // Other errors are ambiguous: keep ownership, fail closed and allow retry.
    }
}

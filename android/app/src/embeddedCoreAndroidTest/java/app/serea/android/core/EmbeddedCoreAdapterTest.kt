package app.serea.android.core

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.Lifecycle
import app.serea.android.MainActivity
import java.util.concurrent.ExecutionException
import uniffi.serea_android_bridge.BridgeException
import uniffi.serea_android_bridge.beginInitialization as rawBeginInitialization
import uniffi.serea_android_bridge.getStatus as rawStatus
import uniffi.serea_android_bridge.initializeCancellable as rawInitializeCancellable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CompletableFuture

@RunWith(AndroidJUnit4::class)
class EmbeddedCoreAdapterTest {
    private fun rawInitialize(path: String): ULong =
        rawInitializeCancellable(path, rawBeginInitialization())

    @Test fun processOwnerSurvivesAdapterReplacement(): Unit = synchronized(EmbeddedCoreTestLock.monitor) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val first = EmbeddedCoreAdapter(context)
        val second = EmbeddedCoreAdapter(context)
        first.initialize().get(60, TimeUnit.SECONDS)
        try {
            assertThrows(ExecutionException::class.java) { second.initialize().get(10, TimeUnit.SECONDS) }
            assertTrue(second.getStatus().get(10, TimeUnit.SECONDS))
            assertTrue(second.schemaVersion().get(10, TimeUnit.SECONDS) > 0u)
        } finally {
            second.close().get(10, TimeUnit.SECONDS)
        }
        first.initialize().get(60, TimeUnit.SECONDS)
        first.close().get(10, TimeUnit.SECONDS)
    }

    @Test fun syntheticLifecycle(): Unit = synchronized(EmbeddedCoreTestLock.monitor) {
        val adapter = EmbeddedCoreAdapter(ApplicationProvider.getApplicationContext<Context>())
        val heartbeat = CountDownLatch(1)
        lateinit var initial: CompletableFuture<ULong>
        val start = SystemClock.elapsedRealtime()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            initial = adapter.initialize()
            Handler(Looper.getMainLooper()).post { heartbeat.countDown() }
        }
        assertTrue("main looper heartbeat timed out", heartbeat.await(5, TimeUnit.SECONDS))
        assertTrue(initial.get(60, TimeUnit.SECONDS) > 0uL)
        Log.i("SereaEmbeddedCoreTest", "first_open_ms=${SystemClock.elapsedRealtime() - start}")
        assertTrue(adapter.getStatus().get(10, TimeUnit.SECONDS))
        assertTrue(adapter.schemaVersion().get(10, TimeUnit.SECONDS) > 0u)
        assertThrows(Exception::class.java) { adapter.initialize().get(10, TimeUnit.SECONDS) }
        adapter.close().get(10, TimeUnit.SECONDS)
        assertThrows(Exception::class.java) { adapter.close().get(10, TimeUnit.SECONDS) }
        assertThrows(Exception::class.java) { adapter.getStatus().get(10, TimeUnit.SECONDS) }
        val reopenSamplesMs = mutableListOf<Long>()
        repeat(3) { sampleIndex ->
            val reopenStart = SystemClock.elapsedRealtime()
            adapter.initialize().get(60, TimeUnit.SECONDS)
            val reopenMs = SystemClock.elapsedRealtime() - reopenStart
            reopenSamplesMs += reopenMs
            Log.i("SereaEmbeddedCoreTest", "reopen_${sampleIndex + 1}_ms=$reopenMs")
            assertTrue(adapter.getStatus().get(10, TimeUnit.SECONDS))
            assertTrue(adapter.schemaVersion().get(10, TimeUnit.SECONDS) > 0u)
            adapter.close().get(10, TimeUnit.SECONDS)
        }
        val sortedReopenSamples = reopenSamplesMs.sorted()
        Log.i(
            "SereaEmbeddedCoreTest",
            "reopen_samples_ms=${reopenSamplesMs.joinToString(",")}; " +
                "median_ms=${sortedReopenSamples[sortedReopenSamples.size / 2]}; " +
                "range_ms=${sortedReopenSamples.last() - sortedReopenSamples.first()}",
        )
        assertThrows(BridgeException.InvalidHandle::class.java) { rawStatus(ULong.MAX_VALUE) }
        assertThrows(BridgeException.StorageUnavailable::class.java) { rawInitialize("/dev/null/synthetic.db") }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val error = assertThrows(ExecutionException::class.java) {
                adapter.getStatus().get(10, TimeUnit.SECONDS)
            }
            assertEquals("Synthetic Core unavailable", error.cause?.message)
            val uiHeartbeat = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post { uiHeartbeat.countDown() }
            assertTrue("UI stopped responding after Core error", uiHeartbeat.await(5, TimeUnit.SECONDS))
            assertTrue(scenario.state.isAtLeast(Lifecycle.State.RESUMED))
        }
    }
}

package app.serea.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import uniffi.serea_android_bridge.beginInitialization as beginCoreInitialization
import uniffi.serea_android_bridge.close as closeCore
import uniffi.serea_android_bridge.initializeCancellable as initializeCoreCancellable

@RunWith(AndroidJUnit4::class)
class SyntheticMemoryManagementNativeIntegrationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun initializeCore(databasePath: String): ULong =
        initializeCoreCancellable(databasePath, beginCoreInitialization())

    @Test
    fun genericMemoryApiSearchDeleteAndForgetUseFreshOwnerCapabilitiesAndDurableGeneration() {
        // #region agent log
        val probe = MemoryManagementProbe()
        // #endregion
        // #region agent log
        probe.flowStart(android.os.Build.VERSION.SDK_INT)
        // #endregion
        // #region agent log
        probe.stage("core-init", "start")
        // #endregion
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val databasePath = File(
            context.filesDir,
            "gate-c-memory-api-${UUID.randomUUID()}.sqlite",
        ).absolutePath
        val coreHandle = initializeCore(databasePath)
        // #region agent log
        probe.stage("core-init", "returned", resultKind = if (coreHandle == 0uL) "zero" else "nonzero")
        // #endregion
        // #region agent log
        val repository = ProbedMemoryManagementRepository(
            SyntheticMemoryManagementRepository(coreHandle),
            probe,
        )
        // #endregion
        val controller = MemoryManagementController(repository)
        try {
            // #region agent log
            probe.stage("fixture-seed", "start")
            // #endregion
            val seedGeneration = seedSyntheticMemoryManagementFixture(coreHandle)
            assertTrue("Synthetic memory fixture must advance its generation.", seedGeneration > 0)
            // #region agent log
            probe.stage("fixture-seed", "returned", resultKind = "generation:$seedGeneration")
            // #endregion
            // #region agent log
            probe.stage("compose-mount", "start")
            // #endregion
            compose.setContent { MemoryManagementPanel(controller) }
            // #region agent log
            probe.stage("compose-mount", "returned")
            // #endregion

            // #region agent log
            probe.stage("initial-state-wait", "start")
            // #endregion
            val initialStateWaitFailure = runCatching {
                compose.waitUntil(10_000) {
                    val ready = controller.state.value as? MemoryManagementUiState.Ready
                    ready?.snapshot?.records?.size == 2
                }
            }.exceptionOrNull()
            val observedState = controller.state.value
            val observedReady = observedState as? MemoryManagementUiState.Ready
            assertTrue(
                "Expected two synthetic memory records; observedState=${observedState.javaClass.simpleName}, " +
                    "recordCount=${observedReady?.snapshot?.records?.size}, " +
                    "generation=${observedReady?.snapshot?.generation}, " +
                    "waitFailure=${initialStateWaitFailure?.javaClass?.simpleName}",
                initialStateWaitFailure == null,
            )
            // #region agent log
            probe.stateCheckpoint("initial-state", controller.state.value)
            // #endregion
            // #region agent log
            probe.stage("initial-state-wait", "returned")
            // #endregion
            val initialReady = controller.state.value as MemoryManagementUiState.Ready
            val generationBeforeDelete = initialReady.snapshot.generation
            val kyotoRecord = initialReady.snapshot.records.single {
                it.memoryId == "memory-synthetic-kyoto"
            }
            val createdAtMs = checkNotNull(kyotoRecord.createdAtMs)
            val expiresAtMs = checkNotNull(kyotoRecord.expiresAtMs)
            assertTrue(expiresAtMs > createdAtMs)
            // #region agent log
            probe.stage("initial-visible-wait", "start")
            // #endregion
            compose.waitUntil(10_000) {
                runCatching {
                    compose.onNodeWithTag("memory-record-memory-synthetic-kyoto").assertIsDisplayed()
                    compose.onNodeWithTag("memory-record-memory-synthetic-quiet").assertIsDisplayed()
                }.isSuccess
            }
            // #region agent log
            probe.stage("initial-visible-wait", "returned")
            // #endregion
            // #region agent log
            probe.stage("initial-visible-assertions", "start")
            // #endregion
            compose.onNodeWithTag("memory-record-memory-synthetic-kyoto").assertIsDisplayed()
            compose.onNodeWithTag("memory-record-memory-synthetic-quiet").assertIsDisplayed()
            // #region agent log
            probe.stage("initial-visible-assertions", "returned")
            // #endregion

            // #region agent log
            probe.stage("search-text-input", "start")
            // #endregion
            compose.onNodeWithTag("memory-management-search").performTextInput("kyoto")
            // #region agent log
            probe.stage("search-text-input", "returned")
            // #endregion
            // #region agent log
            probe.stage("search-submit", "start")
            // #endregion
            compose.onNodeWithTag("memory-management-search-submit").performClick()
            // #region agent log
            probe.stage("search-submit", "returned")
            // #endregion
            // #region agent log
            probe.stage("search-state-wait", "start")
            // #endregion
            compose.waitUntil(10_000) {
                val ready = controller.state.value as? MemoryManagementUiState.Ready
                ready?.snapshot?.records?.map { it.memoryId } == listOf("memory-synthetic-kyoto")
            }
            // #region agent log
            probe.stateCheckpoint("search-state", controller.state.value)
            // #endregion
            // #region agent log
            probe.stage("search-state-wait", "returned")
            // #endregion
            // #region agent log
            probe.stage("delete-visible-wait", "start")
            // #endregion
            compose.waitUntil(10_000) {
                runCatching {
                    compose.onNodeWithTag("memory-delete-memory-synthetic-kyoto").assertIsDisplayed()
                }.isSuccess
            }
            // #region agent log
            probe.stage("delete-visible-wait", "returned")
            // #endregion

            // #region agent log
            probe.stage("delete-open", "start")
            // #endregion
            compose.onNodeWithTag("memory-delete-memory-synthetic-kyoto").performClick()
            // #region agent log
            probe.stage("delete-open", "returned")
            // #endregion
            // #region agent log
            probe.stage("delete-confirm", "start")
            // #endregion
            compose.onNodeWithTag("memory-delete-confirm").performClick()
            // #region agent log
            probe.stage("delete-confirm", "returned")
            // #endregion
            // #region agent log
            probe.stage("delete-state-wait", "start")
            // #endregion
            compose.waitUntil(10_000) {
                val ready = controller.state.value as? MemoryManagementUiState.Ready
                ready?.snapshot?.records?.isEmpty() == true &&
                    ready.snapshot.generation > generationBeforeDelete
            }
            // #region agent log
            probe.stateCheckpoint("delete-state", controller.state.value)
            // #endregion
            // #region agent log
            probe.stage("delete-state-wait", "returned")
            // #endregion
            val generationAfterDelete =
                (controller.state.value as MemoryManagementUiState.Ready).snapshot.generation
            assertTrue(generationAfterDelete > generationBeforeDelete)
            // #region agent log
            probe.stage("stale-generation-delete", "start")
            val staleDelete = runBlocking {
                repository.delete("memory-synthetic-quiet", generationBeforeDelete)
            }
            probe.stage("stale-generation-delete", "returned", resultKind = staleDelete.javaClass.simpleName)
            assertEquals(MemoryManagementMutationResult.StaleGeneration, staleDelete)
            // #endregion

            // #region agent log
            probe.stage("search-clear", "start")
            // #endregion
            compose.onNodeWithTag("memory-management-search").performTextClearance()
            // #region agent log
            probe.stage("search-clear", "returned")
            // #endregion
            // #region agent log
            probe.stage("search-all-submit", "start")
            // #endregion
            compose.onNodeWithTag("memory-management-search-submit").performClick()
            // #region agent log
            probe.stage("search-all-submit", "returned")
            // #endregion
            // #region agent log
            probe.stage("search-all-state-wait", "start")
            // #endregion
            compose.waitUntil(10_000) {
                val ready = controller.state.value as? MemoryManagementUiState.Ready
                ready != null && ready.query.isEmpty() &&
                    ready.snapshot.records.map { it.memoryId } == listOf("memory-synthetic-quiet")
            }
            // #region agent log
            probe.stateCheckpoint("search-all-state", controller.state.value)
            // #endregion
            // #region agent log
            probe.stage("search-all-state-wait", "returned")
            // #endregion
            // StateFlow may update before Compose has recomposed the visible action.
            // #region agent log
            probe.stage("forget-visible-wait", "start")
            // #endregion
            compose.waitUntil(10_000) {
                runCatching {
                    compose.onNodeWithTag("memory-record-memory-synthetic-quiet").assertIsDisplayed()
                    compose.onNodeWithTag("memory-forget-all").assertIsDisplayed().assertIsEnabled()
                }.isSuccess
            }
            // #region agent log
            probe.stage("forget-visible-wait", "returned")
            // #endregion
            // #region agent log
            probe.stage("forget-open", "start")
            // #endregion
            compose.onNodeWithTag("memory-forget-all").performClick()
            // #region agent log
            probe.stage("forget-open", "returned")
            // #endregion
            // #region agent log
            probe.stage("forget-confirm", "start")
            // #endregion
            compose.onNodeWithTag("memory-forget-confirm").performClick()
            // #region agent log
            probe.stage("forget-confirm", "returned")
            // #endregion
            // #region agent log
            probe.stage("forget-state-wait", "start")
            // #endregion
            compose.waitUntil(10_000) {
                val ready = controller.state.value as? MemoryManagementUiState.Ready
                ready?.snapshot?.records?.isEmpty() == true &&
                    ready.snapshot.generation > generationAfterDelete
            }
            // #region agent log
            probe.stateCheckpoint("forget-state", controller.state.value)
            // #endregion
            // #region agent log
            probe.stage("forget-state-wait", "returned")
            // #endregion
            // #region agent log
            probe.stage("final-ui-check", "start")
            // #endregion
            compose.runOnIdle {
                val ready = controller.state.value as MemoryManagementUiState.Ready
                assertTrue(ready.snapshot.records.isEmpty())
                assertEquals("", ready.query)
            }
            // #region agent log
            probe.stateCheckpoint("final-ui-check", controller.state.value)
            // #endregion
            // #region agent log
            probe.stage("final-ui-check", "returned")
            // #endregion
        } finally {
            // #region agent log
            probe.stage("cleanup-unmount", "start")
            // #endregion
            try {
                // Unmount the panel (disposing its effects and state collectors) before closing Core.
                compose.runOnIdle { compose.activity.setContent { } }
                // #region agent log
                probe.stage("cleanup-unmount", "returned")
                // #endregion
                // #region agent log
                probe.stage("cleanup-idle", "start")
                // #endregion
                compose.waitForIdle()
                // #region agent log
                probe.stage("cleanup-idle", "returned")
                // #endregion
                // #region agent log
                probe.stage("cleanup-node-check", "start")
                // #endregion
                compose.onAllNodesWithTag("memory-management-status").assertCountEquals(0)
                // #region agent log
                probe.stage("cleanup-node-check", "returned")
                // #endregion
                // #region agent log
                probe.stage("cleanup-clear-state", "start")
                // #endregion
                compose.runOnIdle { controller.clearSensitiveState() }
                // #region agent log
                probe.stage("cleanup-clear-state", "returned")
                // #endregion
            } finally {
                // #region agent log
                try {
                    closeCore(coreHandle)
                    probe.stage("core-close", "returned")
                } finally {
                    probe.flowTerminal("cleanup-finally-exit")
                }
                // #endregion
            }
        }
    }
}

// #region agent log config
private class ProbedMemoryManagementRepository(
    private val delegate: MemoryManagementRepository,
    private val probe: MemoryManagementProbe,
) : MemoryManagementRepository {
    override suspend fun list() = observe("list") { delegate.list() }

    override suspend fun search(query: String) = observe("search") { delegate.search(query) }

    override suspend fun delete(memoryId: String, expectedGeneration: Long) =
        observe("delete") { delegate.delete(memoryId, expectedGeneration) }

    override suspend fun forget(expectedGeneration: Long) =
        observe("forget") { delegate.forget(expectedGeneration) }

    private suspend fun <T : Any> observe(operation: String, block: suspend () -> T): T {
        probe.repository(operation, "start")
        return try {
            val result = block()
            probe.repository(operation, "returned", result.javaClass.simpleName)
            result
        } catch (failure: Throwable) {
            probe.repository(operation, "threw", failure.javaClass.simpleName)
            throw failure
        }
    }
}

private class MemoryManagementProbe {
    private val runId = InstrumentationRegistry.getArguments().getString("sereaDebugRunId")
    private val expectedPageSize = InstrumentationRegistry.getArguments()
        .getString("sereaDebugExpectedPageSize")?.toIntOrNull()
    private val sequence = java.util.concurrent.atomic.AtomicLong()

    fun flowStart(apiLevel: Int) = emit(
        probeId = "mem.flow-start",
        event = "exact synthetic Memory Management flow started",
        stage = "test-flow",
        phase = "start",
        apiLevel = apiLevel,
        expectedPageSize = expectedPageSize,
    )

    fun stage(stage: String, phase: String, resultKind: String? = null) = emit(
        probeId = "mem.stage",
        event = "test phase boundary",
        stage = stage,
        phase = phase,
        resultKind = resultKind,
    )

    fun repository(operation: String, phase: String, resultKind: String? = null) = emit(
        probeId = "mem.repository",
        event = "synthetic repository boundary",
        stage = "repository",
        phase = phase,
        operation = operation,
        resultKind = resultKind,
    )

    fun stateCheckpoint(stage: String, state: MemoryManagementUiState) {
        val ready = state as? MemoryManagementUiState.Ready
        emit(
            probeId = "mem.state-checkpoint",
            event = "controller state checkpoint",
            stage = stage,
            phase = "observed",
            state = state.javaClass.simpleName,
            generation = ready?.snapshot?.generation,
            recordCount = ready?.snapshot?.records?.size,
        )
    }

    fun flowTerminal(outcome: String) = emit(
        probeId = "mem.flow-terminal",
        event = "test cleanup finally exited",
        stage = "test-flow",
        phase = "terminal",
        outcome = outcome,
    )

    private fun emit(
        probeId: String,
        event: String,
        stage: String,
        phase: String,
        operation: String? = null,
        resultKind: String? = null,
        state: String? = null,
        generation: Long? = null,
        recordCount: Int? = null,
        apiLevel: Int? = null,
        expectedPageSize: Int? = null,
        outcome: String? = null,
    ) {
        val id = runId ?: return
        val payload = org.json.JSONObject()
            .put("schema", "serea-debug-probe-v1")
            .put("runId", id)
            .put("correlationId", id)
            .put("sequence", sequence.incrementAndGet())
            .put("timestampMs", System.currentTimeMillis())
            .put("monotonicMs", android.os.SystemClock.elapsedRealtimeNanos() / 1_000_000L)
            .put("probeId", probeId)
            .put("event", event)
            .put("sourceLocation", PROBE_LOG_LOCATION)
            .put("stage", stage)
            .put("phase", phase)
        if (operation != null) payload.put("operation", operation)
        if (resultKind != null) payload.put("resultKind", resultKind)
        if (state != null) payload.put("state", state)
        if (generation != null) payload.put("generation", generation)
        if (recordCount != null) payload.put("recordCount", recordCount)
        if (apiLevel != null) payload.put("apiLevel", apiLevel)
        if (expectedPageSize != null) payload.put("expectedPageSize", expectedPageSize)
        if (outcome != null) payload.put("outcome", outcome)
        check(android.util.Log.i(TAG, payload.toString()) > 0) {
            "Serea memory diagnostic event could not be written to Android Logcat."
        }
    }

    private companion object {
        const val TAG = "SereaMemProbe"
        const val PROBE_SOURCE_PATH =
            "android/app/src/syntheticMemoryIntegrationDevAndroidTest/java/app/serea/android/"
        const val PROBE_LOG_LOCATION = PROBE_SOURCE_PATH +
            "SyntheticMemoryManagementNativeIntegrationTest.kt:444"
    }
}
// #endregion

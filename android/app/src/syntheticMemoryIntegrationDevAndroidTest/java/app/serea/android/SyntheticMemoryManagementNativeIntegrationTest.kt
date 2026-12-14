package app.serea.android

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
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
    @get:Rule val compose = createComposeRule()

    private fun initializeCore(databasePath: String): ULong =
        initializeCoreCancellable(databasePath, beginCoreInitialization())

    @Test
    fun genericMemoryApiSearchDeleteAndForgetUseFreshOwnerCapabilitiesAndDurableGeneration() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val databasePath = File(
            context.filesDir,
            "gate-c-memory-api-${UUID.randomUUID()}.sqlite",
        ).absolutePath
        val coreHandle = initializeCore(databasePath)
        val repository = SyntheticMemoryManagementRepository(coreHandle)
        val controller = MemoryManagementController(repository)
        val panelVisible = mutableStateOf(true)
        try {
            seedSyntheticMemoryManagementFixture(coreHandle)
            compose.setContent {
                if (panelVisible.value) MemoryManagementPanel(controller)
            }

            compose.waitUntil(10_000) {
                val ready = controller.state.value as? MemoryManagementUiState.Ready
                ready?.snapshot?.records?.size == 2
            }
            val initialReady = controller.state.value as MemoryManagementUiState.Ready
            val generationBeforeDelete = initialReady.snapshot.generation
            val kyotoRecord = initialReady.snapshot.records.single {
                it.memoryId == "memory-synthetic-kyoto"
            }
            val createdAtMs = checkNotNull(kyotoRecord.createdAtMs)
            val expiresAtMs = checkNotNull(kyotoRecord.expiresAtMs)
            assertTrue(expiresAtMs > createdAtMs)
            compose.waitUntil(10_000) {
                runCatching {
                    compose.onNodeWithTag("memory-record-memory-synthetic-kyoto").assertIsDisplayed()
                    compose.onNodeWithTag("memory-record-memory-synthetic-quiet").assertIsDisplayed()
                }.isSuccess
            }
            compose.onNodeWithTag("memory-record-memory-synthetic-kyoto").assertIsDisplayed()
            compose.onNodeWithTag("memory-record-memory-synthetic-quiet").assertIsDisplayed()

            compose.onNodeWithTag("memory-management-search").performTextInput("kyoto")
            compose.onNodeWithTag("memory-management-search-submit").performClick()
            compose.waitUntil(10_000) {
                val ready = controller.state.value as? MemoryManagementUiState.Ready
                ready?.snapshot?.records?.map { it.memoryId } == listOf("memory-synthetic-kyoto")
            }
            compose.waitUntil(10_000) {
                runCatching {
                    compose.onNodeWithTag("memory-delete-memory-synthetic-kyoto").assertIsDisplayed()
                }.isSuccess
            }

            compose.onNodeWithTag("memory-delete-memory-synthetic-kyoto").performClick()
            compose.onNodeWithTag("memory-delete-confirm").performClick()
            compose.waitUntil(10_000) {
                val ready = controller.state.value as? MemoryManagementUiState.Ready
                ready?.snapshot?.records?.isEmpty() == true &&
                    ready.snapshot.generation > generationBeforeDelete
            }
            val generationAfterDelete =
                (controller.state.value as MemoryManagementUiState.Ready).snapshot.generation
            assertTrue(generationAfterDelete > generationBeforeDelete)
            assertEquals(
                MemoryManagementMutationResult.StaleGeneration,
                runBlocking {
                    repository.delete("memory-synthetic-quiet", generationBeforeDelete)
                },
            )

            compose.onNodeWithTag("memory-management-search").performTextClearance()
            compose.onNodeWithTag("memory-management-search-submit").performClick()
            compose.waitUntil(10_000) {
                val ready = controller.state.value as? MemoryManagementUiState.Ready
                ready != null && ready.query.isEmpty() &&
                    ready.snapshot.records.map { it.memoryId } == listOf("memory-synthetic-quiet")
            }
            // StateFlow may update before Compose has recomposed the visible action.
            compose.waitUntil(10_000) {
                runCatching {
                    compose.onNodeWithTag("memory-record-memory-synthetic-quiet").assertIsDisplayed()
                    compose.onNodeWithTag("memory-forget-all").assertIsDisplayed().assertIsEnabled()
                }.isSuccess
            }
            compose.onNodeWithTag("memory-forget-all").performClick()
            compose.onNodeWithTag("memory-forget-confirm").performClick()
            compose.waitUntil(10_000) {
                val ready = controller.state.value as? MemoryManagementUiState.Ready
                ready?.snapshot?.records?.isEmpty() == true &&
                    ready.snapshot.generation > generationAfterDelete
            }
            compose.runOnIdle {
                val ready = controller.state.value as MemoryManagementUiState.Ready
                assertTrue(ready.snapshot.records.isEmpty())
                assertEquals("", ready.query)
            }
        } finally {
            try {
                // Unmount the panel (disposing its effects and state collectors) before closing Core.
                compose.runOnIdle { panelVisible.value = false }
                compose.waitForIdle()
                compose.onAllNodesWithTag("memory-management-status").assertCountEquals(0)
                compose.runOnIdle { controller.clearSensitiveState() }
            } finally {
                closeCore(coreHandle)
            }
        }
    }
}

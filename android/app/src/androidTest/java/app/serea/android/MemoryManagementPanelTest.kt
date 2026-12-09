package app.serea.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MemoryManagementPanelTest {
    @get:Rule val compose = createComposeRule()

    private class SyntheticRepository : MemoryManagementRepository {
        private val rows = mutableListOf(
            MemoryManagementRecord("memory-a", "Prefers quiet cafes", "SEMANTIC", "PERSONAL", 10, 1_000),
            MemoryManagementRecord("memory-b", "Lisbon itinerary", "EPISODIC", "PERSONAL", 20, null),
        )
        private var generation = 1L

        override suspend fun list() = MemoryManagementReadResult.Ready(
            MemoryManagementSnapshot(generation, rows.toList()),
        )

        override suspend fun search(query: String) = MemoryManagementReadResult.Ready(
            MemoryManagementSnapshot(generation, rows.filter { it.summary.contains(query, true) }),
        )

        override suspend fun delete(memoryId: String, expectedGeneration: Long): MemoryManagementMutationResult {
            if (expectedGeneration != generation) return MemoryManagementMutationResult.StaleGeneration
            rows.removeAll { it.memoryId == memoryId }
            return MemoryManagementMutationResult.Applied(++generation)
        }

        override suspend fun forget(expectedGeneration: Long): MemoryManagementMutationResult {
            if (expectedGeneration != generation) return MemoryManagementMutationResult.StaleGeneration
            rows.clear()
            return MemoryManagementMutationResult.Applied(++generation)
        }
    }

    private class RetryRepository : MemoryManagementRepository {
        var listCalls = 0
            private set

        override suspend fun list(): MemoryManagementReadResult {
            listCalls += 1
            return if (listCalls == 1) {
                MemoryManagementReadResult.Failed
            } else {
                MemoryManagementReadResult.Ready(
                    MemoryManagementSnapshot(
                        2,
                        listOf(MemoryManagementRecord("memory-recovered", "Synthetic recovered item", "SEMANTIC", "PERSONAL", 10, null)),
                    ),
                )
            }
        }

        override suspend fun search(query: String) = list()
        override suspend fun delete(memoryId: String, expectedGeneration: Long) = MemoryManagementMutationResult.Failed
        override suspend fun forget(expectedGeneration: Long) = MemoryManagementMutationResult.Failed
    }

    @Test fun unavailableManagementCanBeRetriedAndRecover() {
        val repository = RetryRepository()
        val controller = MemoryManagementController(repository)
        compose.setContent { SereaTheme { MemoryManagementPanel(controller) } }

        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithText("Memory管理を利用できません。Owner認証またはStorageを確認してください。").assertIsDisplayed() }.isSuccess
        }
        compose.onNodeWithTag("memory-management-retry").assertIsEnabled().performClick()
        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithText("保存済みMemory: 1件").assertIsDisplayed() }.isSuccess
        }
        compose.onNodeWithTag("memory-record-memory-recovered").assertIsDisplayed()
        assertEquals(2, repository.listCalls)
    }

    @Test fun syntheticOwnerCanSearchDeleteAndForgetWithFreshGeneration() {
        val repository = SyntheticRepository()
        val controller = MemoryManagementController(repository)
        compose.setContent { SereaTheme { MemoryManagementPanel(controller) } }

        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithText("保存済みMemory: 2件").assertIsDisplayed() }.isSuccess
        }
        compose.onNodeWithTag("memory-management-search").performTextInput("Lisbon")
        compose.onNodeWithTag("memory-management-search-submit").performClick()
        compose.onNodeWithTag("memory-record-memory-b").assertIsDisplayed()
        compose.onAllNodesWithTag("memory-record-memory-a").assertCountEquals(0)

        compose.onNodeWithTag("memory-delete-memory-b").performClick()
        compose.onNodeWithText("選択したMemoryをOwnerの保存領域から削除します。").assertIsDisplayed()
        compose.onNodeWithTag("memory-delete-confirm").performClick()
        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithText("保存済みMemoryはありません。").assertIsDisplayed() }.isSuccess
        }

        compose.onNodeWithTag("memory-management-search").performTextClearance()
        compose.onNodeWithTag("memory-management-search-submit").performClick()
        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithText("保存済みMemory: 1件").assertIsDisplayed() }.isSuccess
        }
        compose.onNodeWithTag("memory-forget-all").assertIsEnabled().performClick()
        compose.onNodeWithText("Ownerの保存領域にあるMemoryをすべて削除します。この操作は取り消せません。").assertIsDisplayed()
        compose.onNodeWithTag("memory-forget-confirm").performClick()
        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithText("保存済みMemoryはありません。").assertIsDisplayed() }.isSuccess
        }
        assertEquals(3L, (controller.state.value as MemoryManagementUiState.Ready).snapshot.generation)
    }
}

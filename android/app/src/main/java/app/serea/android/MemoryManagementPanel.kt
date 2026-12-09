package app.serea.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun MemoryManagementPanel(controller: MemoryManagementController) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    var query by remember(controller) { mutableStateOf("") }
    var deleteTarget by remember(controller) { mutableStateOf<MemoryManagementRecord?>(null) }
    var confirmForget by remember(controller) { mutableStateOf(false) }

    LaunchedEffect(controller) { controller.refresh() }
    DisposableEffect(controller) {
        onDispose { controller.clearSensitiveState() }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Memory管理", modifier = Modifier.semantics { heading() })
        when (state) {
            MemoryManagementUiState.Disabled -> {
                Text(
                    "Memoryは無効です。記憶の抽出・検索・保存・Chatへの追加は行っていません。保存済みMemoryはありません。",
                    modifier = Modifier.testTag("memory-management-status"),
                )
                TextButton(onClick = {}, enabled = false, modifier = Modifier.testTag("memory-forget-all")) {
                    Text("すべてのMemoryを削除 (無効)")
                }
            }
            MemoryManagementUiState.Loading -> Text(
                "Memoryを確認しています。",
                modifier = Modifier.testTag("memory-management-status"),
            )
            MemoryManagementUiState.Unavailable -> {
                Text(
                    "Memory管理を利用できません。Owner認証またはStorageを確認してください。",
                    modifier = Modifier.testTag("memory-management-status"),
                )
                TextButton(
                    onClick = { scope.launch { controller.refresh() } },
                    modifier = Modifier.testTag("memory-management-retry"),
                ) { Text("再試行") }
            }
            is MemoryManagementUiState.Ready -> {
                val ready = state as MemoryManagementUiState.Ready
                Text(
                    if (ready.snapshot.records.isEmpty()) "保存済みMemoryはありません。"
                    else "保存済みMemory: ${ready.snapshot.records.size}件",
                    modifier = Modifier.testTag("memory-management-status"),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        enabled = true,
                        label = { Text("Memoryを検索") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("memory-management-search"),
                    )
                    Button(
                        onClick = { scope.launch { controller.search(query) } },
                        modifier = Modifier.testTag("memory-management-search-submit"),
                    ) { Text("検索") }
                }
                ready.snapshot.records.forEach { record ->
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                            .testTag("memory-record-${record.memoryId}"),
                    ) {
                        Text(record.summary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${record.kind} · ${record.classification}" +
                                (record.expiresAtMs?.let { " · 有効期限 $it" } ?: ""),
                        )
                        TextButton(
                            onClick = { deleteTarget = record },
                            modifier = Modifier.testTag("memory-delete-${record.memoryId}"),
                        ) { Text("削除") }
                    }
                    HorizontalDivider()
                }
                TextButton(
                    onClick = { confirmForget = true },
                    enabled = ready.snapshot.records.isNotEmpty(),
                    modifier = Modifier.testTag("memory-forget-all"),
                ) { Text("すべてのMemoryを削除") }
            }
        }
    }

    deleteTarget?.let { record ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Memoryを削除しますか") },
            text = { Text("選択したMemoryをOwnerの保存領域から削除します。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteTarget = null
                        scope.launch { controller.delete(record.memoryId) }
                    },
                    modifier = Modifier.testTag("memory-delete-confirm"),
                ) { Text("削除") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("キャンセル") } },
        )
    }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("すべてのMemoryを削除しますか") },
            text = { Text("Ownerの保存領域にあるMemoryをすべて削除します。この操作は取り消せません。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmForget = false
                        scope.launch { controller.forget() }
                    },
                    modifier = Modifier.testTag("memory-forget-confirm"),
                ) { Text("すべて削除") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("キャンセル") } },
        )
    }
}

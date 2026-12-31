package app.serea.android.googleauth

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Owner-only UI. Default Private Beta uses synthetic Account/consent results and Fake providers. */
@Composable
internal fun PrivateGoogleAuthorizationPanel(
    viewModel: PrivateGoogleAuthorizationViewModel,
    onOpenCalendar: ((app.serea.android.calendar.CalendarProviderSession) -> Unit)? = null,
) {
    val state by viewModel.state.collectAsState()
    val calendarSession by viewModel.calendarSession.collectAsState()

    val accountPicker = rememberLauncherForActivityResult(PrivateGoogleAccountPickerContract()) { result ->
        val requestId = result.requestId
        val requestGeneration = result.generation
        if (requestId != null && requestGeneration != null) {
            viewModel.onRealAccountSelected(
                requestId,
                requestGeneration,
                result.requestToken,
                result.accountName,
                result.accountType,
            )
        } else {
            viewModel.cancelRealAccountSelection(requestId, requestGeneration, result.requestToken)
        }
    }
    val consentResult = rememberLauncherForActivityResult(PrivateGoogleConsentRelayContract()) { result ->
        viewModel.completeRealConsentResult(result)
    }
    LaunchedEffect(viewModel) {
        viewModel.pendingConsentLaunches.collect { request ->
            if (request.identity.generation == viewModel.state.value.pendingRealConsentGeneration &&
                request.identity.requestId == viewModel.state.value.pendingRealConsentRequestId &&
                request.identity.authorizationSessionId == viewModel.state.value.pendingRealConsentSessionId
            ) {
                try {
                    consentResult.launch(request)
                } catch (_: Exception) {
                    viewModel.failConsentLaunch(request.identity)
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().testTag("private_google_auth_section"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "Owner用Google認証（Private Beta）",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() }.testTag("private_google_auth_heading"),
        )
        Text(
            "対象: Primary Calendar · 読み取り専用\nScope: ${GoogleScope.CALENDAR_EVENTS_READ_ONLY.value}",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("private_google_auth_scope"),
        )
        Text("Gmailは無効です。Calendar一覧Scope、書込み、Cloud送信は有効化しません。")
        Text(
            state.message,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                .testTag("private_google_auth_message"),
        )
        Text(
            "状態: ${state.status.label()} · ${calendarConnectionLabel(
                state, calendarSession, viewModel.opensGoogleProvider, viewModel.calendarProviderSelectionAllowed,
            )}",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                .testTag("private_google_auth_status"),
        )

        if (!state.realOAuthEnabled) {
            Text("架空アカウントを選択", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SyntheticGoogleAccount.entries.forEach { account ->
                    FilterChip(
                        selected = state.syntheticAccount == account,
                        onClick = { viewModel.selectSyntheticAccount(account) },
                        label = { Text(account.label) },
                        modifier = Modifier.testTag("private_google_synthetic_account_${account.name.lowercase()}"),
                    )
                }
            }
        } else {
            Button(
                onClick = {
                    viewModel.beginRealAccountSelection()?.let(accountPicker::launch)
                },
                enabled = state.enabledInThisVariant && state.pendingAccountSelectionId == null &&
                    state.status != PrivateGoogleAuthStatus.CONSENT_PENDING &&
                    state.status != PrivateGoogleAuthStatus.AUTHORIZING,
                modifier = Modifier.testTag("private_google_select_account"),
            ) { Text("Googleアカウントを選ぶ") }
            SavedAccountControls(state, viewModel::reconnectSavedAccount, viewModel::forgetSavedAccount)
        }

        Button(
            onClick = viewModel::requestPrimaryCalendarConsent,
            enabled = state.hasSelectedAccount && state.enabledInThisVariant &&
                state.status != PrivateGoogleAuthStatus.CONSENT_PENDING &&
                state.status != PrivateGoogleAuthStatus.AUTHORIZING,
            modifier = Modifier.testTag("private_google_request_calendar_consent"),
        ) { Text("Calendar読み取り認可を確認") }

        if (state.status == PrivateGoogleAuthStatus.AUTHORIZED && onOpenCalendar != null) {
            if (viewModel.calendarProviderSelectionAllowed) {
                OutlinedButton(
                    onClick = { viewModel.openPrimaryCalendar()?.let(onOpenCalendar) },
                    modifier = Modifier.testTag("private_google_open_calendar"),
                ) {
                    Text(if (viewModel.opensGoogleProvider) "Google CalendarのPrimary予定を表示" else "架空のPrimary予定を表示")
                }
            } else {
                Text(
                    "OAuth/HTTP gateの不整合によりCalendar Provider選択は遮断されています。",
                    modifier = Modifier.testTag("private_google_calendar_provider_blocked"),
                )
            }
        }
        if (state.hasSelectedAccount) {
            TextButton(
                onClick = viewModel::disconnectCalendarInApp,
                enabled = state.status != PrivateGoogleAuthStatus.REVOKING && !state.revokeConfirmationPending,
                modifier = Modifier.testTag("private_google_disconnect_calendar"),
            ) { Text("Calendarをアプリ内で切断") }
            if (state.realOAuthEnabled) {
                TextButton(
                    onClick = { viewModel.requestGoogleGrantRevoke() },
                    enabled = state.status != PrivateGoogleAuthStatus.REVOKING && !state.revokeConfirmationPending,
                    modifier = Modifier.testTag("private_google_revoke_google_grant"),
                ) { Text("Google側のSerea認可を取り消す") }
            }
        }
    }

    if (state.revokeConfirmationPending) {
        AlertDialog(
            onDismissRequest = viewModel::cancelGoogleGrantRevoke,
            title = { Text("Google認可を取り消しますか？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("対象アカウント: ${state.selectedAccountDisplayName ?: "選択済みアカウント"}")
                    Text("Sereaに付与したGoogle認可を取り消します。再利用時には、Googleで改めて認可が必要になる場合があります。")
                    Text("取消を開始すると、結果にかかわらずこの端末の接続とTokenは直ちに停止します。")
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.confirmGoogleGrantRevoke() },
                    modifier = Modifier.testTag("private_google_revoke_google_grant_confirm"),
                ) { Text("Google認可を取り消す") }
            },
            dismissButton = {
                TextButton(
                    onClick = viewModel::cancelGoogleGrantRevoke,
                    modifier = Modifier.testTag("private_google_revoke_google_grant_cancel"),
                ) { Text("キャンセル") }
            },
        )
    }

    val preview = state.pendingMockConsent
    if (preview != null) {
        AlertDialog(
            onDismissRequest = { viewModel.cancelMockConsent(preview) },
            title = { Text("Calendar認可のMock確認") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("架空アカウントのみを使用します。実Googleには接続しません。")
                    Text("要求範囲: ${preview.scopes.singleOrNull()?.value ?: "不正なScope"}")
                    Text("Calendarイベントの読み取り専用です。書込みとCalendar一覧アクセスは含みません。")
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.approveMockConsent(preview) },
                    modifier = Modifier.testTag("private_google_mock_consent_approve"),
                ) { Text("Mockで許可") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { viewModel.denyMockConsent(preview) },
                        modifier = Modifier.testTag("private_google_mock_consent_deny"),
                    ) { Text("拒否") }
                    TextButton(
                        onClick = { viewModel.cancelMockConsent(preview) },
                        modifier = Modifier.testTag("private_google_mock_consent_cancel"),
                    ) { Text("取消") }
                }
            },
        )
    }
}

@Composable
private fun SavedAccountControls(
    state: PrivateGoogleAuthorizationUiState,
    onReconnect: () -> Unit,
    onForget: () -> Unit,
) {
    val savedName = state.savedAccountName
    if (savedName != null) {
        Text(
            "前回のアカウント: $savedName",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("private_google_saved_account"),
        )
        if (!state.hasSelectedAccount && state.pendingAccountSelectionId == null &&
            state.status != PrivateGoogleAuthStatus.AUTHORIZING &&
            state.status != PrivateGoogleAuthStatus.CONSENT_PENDING &&
            state.status != PrivateGoogleAuthStatus.REVOKING
        ) {
            Button(
                onClick = onReconnect,
                modifier = Modifier.testTag("private_google_reconnect_saved_account"),
            ) { Text("前回のアカウントで再接続") }
        }
    }
    state.savedAccountNotice?.let { notice ->
        Text(
            notice,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                .testTag("private_google_saved_account_notice"),
        )
    }
    if (savedName != null || state.savedAccountDeleteFailed) {
        TextButton(
            onClick = onForget,
            modifier = Modifier.testTag("private_google_forget_saved_account"),
        ) { Text("保存したアカウント名を削除") }
    }
}

private fun calendarConnectionLabel(
    state: PrivateGoogleAuthorizationUiState,
    session: app.serea.android.calendar.CalendarProviderSession?,
    opensGoogleProvider: Boolean,
    providerSelectionAllowed: Boolean,
): String = when {
    !providerSelectionAllowed && state.status == PrivateGoogleAuthStatus.AUTHORIZED ->
        "OAuth/HTTP gate不整合 · Calendar Provider選択遮断 · Google通信なし"
    session?.kind == app.serea.android.calendar.CalendarProviderKind.GOOGLE_READ_ONLY -> "Google Calendar Provider選択済み · 予定取得結果は通常Calendarで確認"
    session?.kind == app.serea.android.calendar.CalendarProviderKind.FAKE &&
        state.status == PrivateGoogleAuthStatus.AUTHORIZED && state.realOAuthEnabled &&
        state.hasSelectedAccount && state.syntheticAccount == null && !opensGoogleProvider ->
        "OAuth認可済み · HTTP無効 · Mock / Demo表示中 · Google未接続"
    session?.kind == app.serea.android.calendar.CalendarProviderKind.FAKE -> "Mock / Demo表示中 · Google未接続"
    state.status == PrivateGoogleAuthStatus.ERROR -> "再認証または接続確認が必要"
    state.status == PrivateGoogleAuthStatus.AUTHORIZED && state.hasSelectedAccount &&
        state.syntheticAccount == null && !opensGoogleProvider -> "OAuth認可済み · HTTP無効 · Google未接続"
    state.status == PrivateGoogleAuthStatus.AUTHORIZED && state.hasSelectedAccount &&
        state.syntheticAccount == null && opensGoogleProvider -> "OAuth認可済み · Calendar Provider未接続"
    state.status == PrivateGoogleAuthStatus.AUTHORIZED -> "Mock / Demo表示中 · Google未接続"
    else -> "Google Calendar未接続"
}

private fun PrivateGoogleAuthStatus.label(): String = when (this) {
    PrivateGoogleAuthStatus.DISCONNECTED -> "未接続"
    PrivateGoogleAuthStatus.ACCOUNT_SELECTION_PENDING -> "Googleアカウント選択待ち"
    PrivateGoogleAuthStatus.ACCOUNT_SELECTED -> "Googleアカウント選択済み・未認可"
    PrivateGoogleAuthStatus.AUTHORIZING -> "認可処理中"
    PrivateGoogleAuthStatus.CONSENT_PENDING -> "認可結果待ち"
    PrivateGoogleAuthStatus.AUTHORIZED -> "認可状態を確認済み"
    PrivateGoogleAuthStatus.REVOKING -> "Google認可取消中・ローカル接続停止済み"
    PrivateGoogleAuthStatus.CANCELLED -> "取消"
    PrivateGoogleAuthStatus.REVOKED -> "アプリ内切断"
    PrivateGoogleAuthStatus.ERROR -> "利用不可"
}

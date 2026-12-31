package app.serea.android.googleauth

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.serea.android.BuildConfig
import app.serea.android.calendar.CalendarProviderKind
import app.serea.android.calendar.CalendarProviderSession
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

internal enum class PrivateGoogleAuthStatus {
    DISCONNECTED,
    ACCOUNT_SELECTION_PENDING,
    ACCOUNT_SELECTED,
    AUTHORIZING,
    CONSENT_PENDING,
    AUTHORIZED,
    REVOKING,
    CANCELLED,
    REVOKED,
    ERROR,
}

internal enum class SyntheticGoogleAccount(val label: String) {
    A("架空アカウント A"),
    B("架空アカウント B"),
}

internal data class PrivateGoogleConsentPreview(
    val id: Long,
    val generation: Long,
    val scopes: Set<GoogleScope>,
)

internal data class PrivateGoogleAuthorizationUiState(
    val enabledInThisVariant: Boolean,
    val realOAuthEnabled: Boolean,
    val hasSelectedAccount: Boolean = false,
    /**
     * Shown to identify the account; never logged. Only after a successful authorization in an
     * OAuth-enabled Private Beta build is this name stored, encrypted (ADR-0048).
     */
    val selectedAccountDisplayName: String? = null,
    /** Name stored by an earlier successful authorization; offered for explicit reconnection. */
    val savedAccountName: String? = null,
    /** A delete failed, so the stored name may still be on the device. */
    val savedAccountDeleteFailed: Boolean = false,
    /** Fixed text about the stored name. Never contains the name itself. */
    val savedAccountNotice: String? = null,
    val revokeConfirmationPending: Boolean = false,
    val syntheticAccount: SyntheticGoogleAccount? = null,
    val status: PrivateGoogleAuthStatus = PrivateGoogleAuthStatus.DISCONNECTED,
    val pendingAccountSelectionId: Long? = null,
    val pendingAccountSelectionGeneration: Long? = null,
    val pendingAccountSelectionToken: String? = null,
    val pendingMockConsent: PrivateGoogleConsentPreview? = null,
    val pendingRealConsentRequestId: String? = null,
    val pendingRealConsentGeneration: Long? = null,
    val pendingRealConsentSessionId: String? = null,
    val message: String,
) {
    /** Account labels, consent/session IDs, and request tokens are never printable diagnostics. */
    override fun toString(): String =
        "PrivateGoogleAuthorizationUiState(enabledInThisVariant=$enabledInThisVariant, " +
            "realOAuthEnabled=$realOAuthEnabled, hasSelectedAccount=$hasSelectedAccount, " +
            "selectedAccountDisplayName=<redacted>, savedAccountName=<redacted>, " +
            "savedAccountDeleteFailed=$savedAccountDeleteFailed, " +
            "revokeConfirmationPending=$revokeConfirmationPending, " +
            "syntheticAccount=$syntheticAccount, status=$status, pendingIdentity=<redacted>, message=<redacted>)"
}

internal data class PendingGoogleConsentActivityResult(
    val identity: PrivateGoogleConsentIdentity,
    val pendingIntent: PendingIntent,
)

internal data class PendingGoogleAccountSelection(val requestId: Long, val generation: Long, val requestToken: String)

/**
 * Private-variant-only authorization UI state. Public variants never construct a real gateway;
 * OAuth and Live Calendar access require their separate explicit Private Beta build gates. Provider
 * eligibility is configuration only and does not imply authorization, a session, or a Calendar read.
 */
internal class PrivateGoogleAuthorizationViewModel(
    context: Context?,
    private val enabledInThisVariant: Boolean,
    private val realOAuthEnabled: Boolean,
    private val fakeGatewayFactory: () -> FakeGoogleAuthorizationGateway = { FakeGoogleAuthorizationGateway() },
    private val realGatewayFactory: (Context?, String) -> PrivateGoogleRealAuthorizationGateway = { context, accountName ->
        PlayServicesGoogleAuthorizationGateway(
            context = requireNotNull(context) { "Application Context is unavailable." },
            realOAuthEnabled = true,
            selectedAccount = Account(accountName, GOOGLE_ACCOUNT_TYPE),
        )
    },
    private val calendarGatewayForTests: GoogleAuthorizationGateway? = null,
    private val calendarCompositionFactoryForTests: (() -> PrivateGoogleCalendarProviderComposition)? = null,
    accountStore: SavedGoogleAccountStore? = null,
) : ViewModel() {
    init {
        check(calendarGatewayForTests == null || BuildConfig.BUILD_TYPE == "isolated") {
            "Synthetic Calendar authorization gateways are restricted to the isolated variant."
        }
        check(calendarCompositionFactoryForTests == null || BuildConfig.BUILD_TYPE == "isolated") {
            "Synthetic Calendar compositions are restricted to the isolated variant."
        }
    }

    private val appContext = context?.applicationContext
    private val calendarComposition = calendarCompositionFactoryForTests?.invoke()
        ?: PrivateGoogleCalendarComposition()
    /** Live-provider build eligibility only; it does not imply authorization or network activity. */
    val opensGoogleProvider: Boolean get() = calendarComposition.opensGoogleProvider
    /** Whether the configured gates allow selecting either the Fake or the eligible Live provider. */
    val calendarProviderSelectionAllowed: Boolean
        get() = !BuildConfig.PRIVATE_GOOGLE_CALENDAR_HTTP_ENABLED || calendarComposition.opensGoogleProvider
    /** Null unless real OAuth can run here, so no other build reads or writes the stored name. */
    private val accountStore = accountStore.takeIf { enabledInThisVariant && realOAuthEnabled }
    /** Store ticket of the running authorization; a later delete stops it from saving the name. */
    private var authorizationTicket = 0L
    private var fakeGateway = fakeGatewayFactory()
    private var realGateway: PrivateGoogleRealAuthorizationGateway? = null
    private val consentIdentityGate = PrivateGoogleConsentIdentityGate()
    private var generation = 0L
    private var nextPreviewId = 0L
    private var nextAccountSelectionId = 0L
    private val mutableCalendarSession = MutableStateFlow<CalendarProviderSession?>(null)
    val calendarSession: StateFlow<CalendarProviderSession?> = mutableCalendarSession.asStateFlow()
    private val consentLaunches = Channel<PendingGoogleConsentActivityResult>(Channel.BUFFERED)
    val pendingConsentLaunches = consentLaunches.receiveAsFlow()
    private val mutableState = MutableStateFlow(
        PrivateGoogleAuthorizationUiState(
            enabledInThisVariant = enabledInThisVariant,
            realOAuthEnabled = realOAuthEnabled,
            message = if (!enabledInThisVariant) {
                "Owner専用Google UIはこのBuild Variantでは無効です。"
            } else if (!calendarProviderSelectionAllowed) {
                "OAuth gateが無効のままCalendar HTTP gateが有効です。安全のためCalendar Provider選択を遮断します。認可・Token・予定通信は行いません。"
            } else if (!realOAuthEnabled) {
                "Mock専用です。このBuildでは実Googleアカウント、OAuth、Token、通信は使いません。"
            } else if (calendarComposition.opensGoogleProvider) {
                "Google OAuth認可はOwnerの明示操作時のみ開始します。予定データはまだ未取得です。認可だけではデータを取得せず、Calendarを明示的に開いたときPrimary予定を読み取り専用で取得します。"
            } else {
                "Google OAuth認可はOwnerの明示操作時のみ開始します。このBuildではLive Calendar Providerは利用できず、Calendar表示はMock/Demoです。予定データは未取得です。"
            },
        ),
    )
    val state: StateFlow<PrivateGoogleAuthorizationUiState> = mutableState.asStateFlow()

    init {
        // Reading the stored name is the only startup work: no gateway, authorization or token.
        this.accountStore?.let(::loadSavedAccount)
    }

    private fun loadSavedAccount(store: SavedGoogleAccountStore) {
        val ticket = store.ticket()
        val load = store.load()
        viewModelScope.launch {
            val found = load.await()
            if (ticket != store.ticket()) return@launch
            when (found) {
                SavedGoogleAccountLoad.None -> Unit
                // Only this field changes, so a selection the user has already started is untouched.
                is SavedGoogleAccountLoad.Saved -> mutableState.value = mutableState.value.copy(
                    savedAccountName = mutableState.value.savedAccountName ?: found.accountName,
                )
                SavedGoogleAccountLoad.UnreadableAndNotDeleted -> mutableState.value =
                    mutableState.value.copy(savedAccountDeleteFailed = true, savedAccountNotice = DELETE_FAILED)
            }
        }
    }

    /**
     * Explicit reconnection with the stored account name. It starts the ordinary authorization flow,
     * which continues silently when the grant remains and shows Google consent when it does not.
     */
    fun reconnectSavedAccount() {
        val current = mutableState.value
        val accountName = current.savedAccountName ?: return
        if (accountStore == null || current.hasSelectedAccount || current.pendingAccountSelectionId != null ||
            current.revokeConfirmationPending || current.status in BUSY_STATUSES
        ) return
        generation++
        closeCalendarSession()
        cancelPendingRealConsent()
        if (!installRealAccount(accountName)) return
        requestPrimaryCalendarConsent()
    }

    /** Removes only the stored name; the current connection is not changed. */
    fun forgetSavedAccount() {
        val store = accountStore ?: return
        val delete = store.delete()
        mutableState.value = mutableState.value.copy(
            savedAccountName = null,
            savedAccountDeleteFailed = false,
            savedAccountNotice = null,
        )
        viewModelScope.launch {
            if (!delete.await()) {
                mutableState.value = mutableState.value.copy(
                    savedAccountDeleteFailed = true,
                    savedAccountNotice = DELETE_FAILED,
                )
            }
        }
    }

    private fun rememberAuthorizedAccount() {
        val store = accountStore ?: return
        val accountName = mutableState.value.selectedAccountDisplayName ?: return
        val ticket = authorizationTicket
        val save = store.save(accountName, ticket)
        viewModelScope.launch {
            val saved = save.await()
            // A delete that happened meanwhile wins over this save.
            if (ticket != store.ticket()) return@launch
            val previous = mutableState.value.savedAccountName
            if (saved) {
                mutableState.value = mutableState.value.copy(
                    savedAccountName = accountName,
                    savedAccountDeleteFailed = false,
                    savedAccountNotice = null,
                )
                return@launch
            }
            // Do not keep offering an older account after another one was authorized.
            if (previous != null && previous != accountName) forgetSavedAccount()
            mutableState.value = mutableState.value.copy(
                savedAccountNotice = "アカウント名を保存できませんでした。今回の接続はそのまま使えます。",
            )
        }
    }

    /** Claims one explicit AccountPicker Activity Result operation. */
    fun beginRealAccountSelection(): PendingGoogleAccountSelection? {
        if (!enabledInThisVariant || !realOAuthEnabled ||
            mutableState.value.pendingAccountSelectionId != null ||
            mutableState.value.status == PrivateGoogleAuthStatus.AUTHORIZING ||
            mutableState.value.status == PrivateGoogleAuthStatus.CONSENT_PENDING ||
            mutableState.value.status == PrivateGoogleAuthStatus.REVOKING ||
            mutableState.value.revokeConfirmationPending
        ) return null
        generation++
        closeCalendarSession()
        cancelPendingRealConsent()
        realGateway?.disableInApp(GoogleFeature.CALENDAR)
        realGateway = null
        val request = PendingGoogleAccountSelection(
            requestId = ++nextAccountSelectionId,
            generation = generation,
            requestToken = java.util.UUID.randomUUID().toString(),
        )
        mutableState.value = mutableState.value.copy(
            hasSelectedAccount = false,
            selectedAccountDisplayName = null,
            revokeConfirmationPending = false,
            syntheticAccount = null,
            status = PrivateGoogleAuthStatus.ACCOUNT_SELECTION_PENDING,
            pendingAccountSelectionId = request.requestId,
            pendingAccountSelectionGeneration = request.generation,
            pendingAccountSelectionToken = request.requestToken,
            pendingMockConsent = null,
            pendingRealConsentRequestId = null,
            pendingRealConsentGeneration = null,
            pendingRealConsentSessionId = null,
            message = "Android AccountPickerを待っています。認可はまだ開始していません。",
        )
        return request
    }

    /** The selected account label is exposed only so the explicit revoke dialog names its target. */
    fun onRealAccountSelected(
        requestId: Long,
        requestGeneration: Long,
        requestToken: String?,
        accountName: String?,
        accountType: String?,
    ) {
        if (!enabledInThisVariant || !realOAuthEnabled ||
            mutableState.value.pendingAccountSelectionId != requestId ||
            mutableState.value.pendingAccountSelectionGeneration != requestGeneration ||
            mutableState.value.pendingAccountSelectionToken != requestToken ||
            generation != requestGeneration
        ) return
        mutableState.value = mutableState.value.copy(
            pendingAccountSelectionId = null,
            pendingAccountSelectionGeneration = null,
            pendingAccountSelectionToken = null,
        )
        if (accountName.isNullOrBlank() || accountType != GOOGLE_ACCOUNT_TYPE) {
            realGateway = null
            mutableState.value = mutableState.value.copy(
                hasSelectedAccount = false,
                selectedAccountDisplayName = null,
                syntheticAccount = null,
                pendingAccountSelectionId = null,
                pendingAccountSelectionGeneration = null,
                pendingAccountSelectionToken = null,
                pendingMockConsent = null,
                status = PrivateGoogleAuthStatus.CANCELLED,
                message = "アカウント選択は取り消されました。認証は開始していません。",
            )
            return
        }
        installRealAccount(accountName)
    }

    private fun installRealAccount(accountName: String): Boolean {
        realGateway?.disableInApp(GoogleFeature.CALENDAR)
        realGateway = runCatching { realGatewayFactory(appContext, accountName) }
            .getOrElse {
                mutableState.value = mutableState.value.copy(
                    status = PrivateGoogleAuthStatus.ERROR,
                    message = "認可Sessionを安全に作成できません。認証を開始していません。",
                )
                return false
            }.also { it.disableInApp(GoogleFeature.GMAIL) }
        mutableState.value = mutableState.value.copy(
            hasSelectedAccount = true,
            selectedAccountDisplayName = accountName,
            syntheticAccount = null,
            pendingAccountSelectionId = null,
            pendingAccountSelectionGeneration = null,
            pendingAccountSelectionToken = null,
            pendingMockConsent = null,
            status = PrivateGoogleAuthStatus.ACCOUNT_SELECTED,
            message = "アカウントを選択しました。Calendar認可は別の明示操作が必要です。",
        )
        return true
    }

    /** Fail closed if Android cannot return the request identity with an AccountPicker result. */
    fun cancelRealAccountSelection(requestId: Long?, requestGeneration: Long?, requestToken: String?): Boolean {
        if (requestId == null || requestGeneration == null || requestToken.isNullOrBlank() ||
            mutableState.value.pendingAccountSelectionId != requestId ||
            mutableState.value.pendingAccountSelectionGeneration != requestGeneration ||
            mutableState.value.pendingAccountSelectionToken != requestToken ||
            generation != requestGeneration
        ) return false
        generation++
        mutableState.value = mutableState.value.copy(
            hasSelectedAccount = false,
            selectedAccountDisplayName = null,
            pendingAccountSelectionId = null,
            pendingAccountSelectionGeneration = null,
            pendingAccountSelectionToken = null,
            status = PrivateGoogleAuthStatus.CANCELLED,
            message = "AccountPickerの結果を照合できません。認証は開始していません。",
        )
        return true
    }

    /** Mock account selection is local UI state; it contains no account identifier or PII. */
    fun selectSyntheticAccount(account: SyntheticGoogleAccount) {
        if (!enabledInThisVariant || realOAuthEnabled) return
        generation++
        closeCalendarSession()
        cancelPendingRealConsent()
        fakeGateway = fakeGatewayFactory().also { it.disableInApp(GoogleFeature.GMAIL) }
        mutableState.value = mutableState.value.copy(
            hasSelectedAccount = true,
            syntheticAccount = account,
            pendingMockConsent = null,
            status = PrivateGoogleAuthStatus.ACCOUNT_SELECTED,
            message = "${account.label}を選択しました。これは架空アカウントです。",
        )
    }

    /** No account selection or consent is initiated from startup or recomposition. */
    fun requestPrimaryCalendarConsent() {
        if (!enabledInThisVariant || !mutableState.value.hasSelectedAccount) return
        if (mutableState.value.revokeConfirmationPending || mutableState.value.status == PrivateGoogleAuthStatus.REVOKING) return
        if (mutableState.value.status == PrivateGoogleAuthStatus.AUTHORIZING ||
            mutableState.value.status == PrivateGoogleAuthStatus.CONSENT_PENDING
        ) return
        val currentGeneration = generation
        authorizationTicket = accountStore?.ticket() ?: 0L
        val requestedScopes = PrivatePrimaryCalendarScopeContract.scopes
        // Claim the one authorization slot synchronously before scheduling gateway work.
        mutableState.value = mutableState.value.copy(
            status = PrivateGoogleAuthStatus.AUTHORIZING,
            pendingMockConsent = null,
            message = "Calendar認可を準備しています。",
        )
        viewModelScope.launch {
            if (realOAuthEnabled) {
                val gateway = realGateway ?: run {
                    setFailure("選択済みAccount sessionがありません。", currentGeneration)
                    return@launch
                }
                when (val outcome = gateway.authorize(requestedScopes)) {
                    is AuthorizationOutcome.Authorized -> {
                        outcome.lease.close()
                        markAuthorized(gateway, currentGeneration)
                    }
                    is AuthorizationOutcome.ConsentRequired -> {
                        val requestId = outcome.requestId ?: run {
                            setFailure("認可要求IDがありません。安全のため停止しました。", currentGeneration)
                            return@launch
                        }
                        val pendingIntent = gateway.takePendingConsentIntent(requestId) ?: run {
                            gateway.cancelConsentRequest(requestId)
                            setFailure("認可画面を安全に開始できませんでした。", currentGeneration)
                            return@launch
                        }
                        if (currentGeneration != generation) {
                            gateway.cancelConsentRequest(requestId)
                            return@launch
                        }
                        val sessionId = gateway.authorizationSessionId
                        if (sessionId.isNullOrBlank()) {
                            gateway.cancelConsentRequest(requestId)
                            setFailure("認可Sessionを照合できません。安全のため停止しました。", currentGeneration)
                            return@launch
                        }
                        val identity = PrivateGoogleConsentIdentity(requestId, currentGeneration, sessionId)
                        if (!consentIdentityGate.begin(identity)) {
                            gateway.cancelConsentRequest(requestId)
                            setFailure("別の認可要求が処理中です。", currentGeneration)
                            return@launch
                        }
                        mutableState.value = mutableState.value.copy(
                            status = PrivateGoogleAuthStatus.CONSENT_PENDING,
                            pendingRealConsentRequestId = requestId,
                            pendingRealConsentGeneration = currentGeneration,
                            pendingRealConsentSessionId = sessionId,
                            message = "Calendar予定の読み取り専用認可を待っています。",
                        )
                        consentLaunches.send(PendingGoogleConsentActivityResult(identity, pendingIntent))
                    }
                    is AuthorizationOutcome.Rejected -> if (
                        outcome.failure == AuthorizationFailure.ACCOUNT_UNAVAILABLE
                    ) {
                        dropUnavailableAccount(currentGeneration)
                    } else {
                        setFailure("Calendar認可を開始できません: ${outcome.failure}", currentGeneration)
                    }
                }
            } else {
                when (val outcome = fakeGateway.authorize(requestedScopes)) {
                    is AuthorizationOutcome.ConsentRequired -> {
                        val preview = PrivateGoogleConsentPreview(
                            id = ++nextPreviewId,
                            generation = currentGeneration,
                            scopes = outcome.missingScopes,
                        )
                        mutableState.value = mutableState.value.copy(
                            status = PrivateGoogleAuthStatus.CONSENT_PENDING,
                            pendingMockConsent = preview,
                            message = "Mock認可内容を確認してください。実Googleへは要求されません。",
                        )
                    }
                    is AuthorizationOutcome.Authorized -> {
                        outcome.lease.close()
                        markAuthorized(fakeGateway, currentGeneration)
                    }
                    is AuthorizationOutcome.Rejected -> setFailure(
                        "Mock認可を開始できません: ${outcome.failure}", currentGeneration,
                    )
                }
            }
        }
    }

    fun approveMockConsent(preview: PrivateGoogleConsentPreview) {
        if (!isCurrent(preview) || realOAuthEnabled) return
        // Consume the exact preview before any coroutine can suspend, preventing duplicate taps.
        mutableState.value = mutableState.value.copy(
            pendingMockConsent = null,
            status = PrivateGoogleAuthStatus.AUTHORIZING,
            message = "Mock認可を処理しています。",
        )
        fakeGateway.grant(*preview.scopes.toTypedArray())
        viewModelScope.launch {
            when (val outcome = fakeGateway.authorize(PrivatePrimaryCalendarScopeContract.scopes)) {
                is AuthorizationOutcome.Authorized -> {
                    outcome.lease.close()
                    markAuthorized(fakeGateway, preview.generation)
                }
                is AuthorizationOutcome.ConsentRequired -> setFailure("Mock Scopeが不足しています。", preview.generation)
                is AuthorizationOutcome.Rejected -> setFailure("Mock認可を拒否しました: ${outcome.failure}", preview.generation)
            }
        }
    }

    fun denyMockConsent(preview: PrivateGoogleConsentPreview) {
        if (!isCurrent(preview) || realOAuthEnabled) return
        mutableState.value = mutableState.value.copy(
            pendingMockConsent = null,
            status = PrivateGoogleAuthStatus.AUTHORIZING,
            message = "Mock認可の拒否を処理しています。",
        )
        fakeGateway.denyNext(AuthorizationFailure.DENIED)
        viewModelScope.launch {
            val outcome = fakeGateway.authorize(PrivatePrimaryCalendarScopeContract.scopes)
            if (outcome is AuthorizationOutcome.Authorized) outcome.lease.close()
            if (preview.generation == generation) {
                mutableState.value = mutableState.value.copy(
                    pendingMockConsent = null,
                    status = PrivateGoogleAuthStatus.ERROR,
                    message = "Mock認可を拒否しました。ProviderはFakeのままです。",
                )
            }
        }
    }

    fun cancelMockConsent(preview: PrivateGoogleConsentPreview) {
        if (!isCurrent(preview) || realOAuthEnabled) return
        mutableState.value = mutableState.value.copy(
            pendingMockConsent = null,
            status = PrivateGoogleAuthStatus.CANCELLED,
            message = "Mock認可を取り消しました。権限は追加されていません。",
        )
    }

    /** Only the one-shot identity captured by the Consent Relay can complete a request. */
    fun completeRealConsentResult(result: PrivateGoogleConsentActivityResult) {
        val identity = result.identity ?: return
        val gateway = realGateway ?: return
        if (!enabledInThisVariant || !realOAuthEnabled || !consentIdentityGate.isPending(identity) ||
            identity.generation != generation ||
            mutableState.value.pendingRealConsentRequestId != identity.requestId ||
            mutableState.value.pendingRealConsentGeneration != identity.generation ||
            mutableState.value.pendingRealConsentSessionId != identity.authorizationSessionId ||
            gateway.authorizationSessionId != identity.authorizationSessionId ||
            mutableState.value.status != PrivateGoogleAuthStatus.CONSENT_PENDING
        ) {
            return
        }
        if (!consentIdentityGate.consume(identity)) return
        mutableState.value = mutableState.value.copy(
            pendingRealConsentRequestId = null,
            pendingRealConsentGeneration = null,
            pendingRealConsentSessionId = null,
        )
        if (result.resultCode != android.app.Activity.RESULT_OK) {
            gateway.cancelConsentRequest(identity.requestId)
            mutableState.value = mutableState.value.copy(
                status = PrivateGoogleAuthStatus.CANCELLED,
                message = "認可画面を取り消しました。Calendar ProviderはFakeのままです。",
            )
            return
        }
        if (result.resultData == null) {
            gateway.cancelConsentRequest(identity.requestId)
            mutableState.value = mutableState.value.copy(
                status = PrivateGoogleAuthStatus.ERROR,
                message = "認可結果がありません。Calendar ProviderはFakeのままです。",
            )
            return
        }
        val outcome = gateway.completeConsentResult(identity.requestId, result.resultData)
        when (outcome) {
            is AuthorizationOutcome.Authorized -> {
                outcome.lease.close()
                markAuthorized(gateway, identity.generation)
            }
            is AuthorizationOutcome.ConsentRequired -> setFailure("Calendarの読み取りScopeが承認されませんでした。", identity.generation)
            is AuthorizationOutcome.Rejected -> if (outcome.failure == AuthorizationFailure.ACCOUNT_UNAVAILABLE) {
                dropUnavailableAccount(identity.generation)
            } else {
                setFailure("Calendar認可結果を拒否しました: ${outcome.failure}", identity.generation)
            }
        }
    }

    /** Fail only the matching pending request if launching the Private relay fails. */
    fun failConsentLaunch(identity: PrivateGoogleConsentIdentity) {
        if (!consentIdentityGate.cancel(identity) || generation != identity.generation ||
            mutableState.value.pendingRealConsentRequestId != identity.requestId ||
            mutableState.value.pendingRealConsentGeneration != identity.generation ||
            mutableState.value.pendingRealConsentSessionId != identity.authorizationSessionId
        ) return
        realGateway?.cancelConsentRequest(identity.requestId)
        mutableState.value = mutableState.value.copy(
            pendingRealConsentRequestId = null,
            pendingRealConsentGeneration = null,
            pendingRealConsentSessionId = null,
            status = PrivateGoogleAuthStatus.ERROR,
            message = "認可画面を安全に開始できませんでした。",
        )
    }

    /** Selects the authorized primary provider on explicit user action; opening it does not itself read events. */
    fun openPrimaryCalendar(): CalendarProviderSession? {
        if (mutableState.value.status != PrivateGoogleAuthStatus.AUTHORIZED) return null
        val gateway: GoogleAuthorizationGateway = calendarGatewayForTests
            ?: if (realOAuthEnabled) realGateway ?: return null else fakeGateway
        closeCalendarSession()
        return try {
            calendarComposition.openAuthorizedPrimary(gateway).also { session ->
                mutableCalendarSession.value = session
                mutableState.value = mutableState.value.copy(
                    message = when (session.kind) {
                        CalendarProviderKind.GOOGLE_READ_ONLY ->
                            "Live Google Calendar Providerを選択しました。最新の予定取得状態と結果はCalendar画面で確認できます。"
                        CalendarProviderKind.FAKE ->
                            "Mock/Demo Providerを選択しました。表示は架空データで、Google実データは取得しません。結果はCalendar画面で確認できます。"
                    },
                )
            }
        } catch (_: Exception) {
            setFailure("Primary Calendarを安全に開けませんでした。認可状態を再確認してください。", generation)
            null
        }
    }

    fun disconnectCalendarInApp() {
        if (mutableState.value.status == PrivateGoogleAuthStatus.REVOKING) return
        generation++
        forgetSavedAccount()
        if (realOAuthEnabled) realGateway?.disableInApp(GoogleFeature.CALENDAR)
        else fakeGateway.disableInApp(GoogleFeature.CALENDAR)
        closeCalendarSession()
        cancelPendingRealConsent()
        mutableState.value = mutableState.value.copy(
            pendingMockConsent = null,
            revokeConfirmationPending = false,
            status = PrivateGoogleAuthStatus.REVOKED,
            message = when {
                !calendarProviderSelectionAllowed ->
                    "Calendarはアプリ内で切断されました。OAuth/HTTP gate不整合のためProvider選択は遮断中です。Google共有Grantは変更していません。"
                calendarComposition.opensGoogleProvider ->
                    "Calendarはアプリ内で切断されました。Google共有Grantは変更していません。Live ProviderはBuild設定上利用可能ですが、接続は解除されました。再利用には明示的な再認可が必要です。"
                else ->
                    "Calendarはアプリ内で切断されました。Google共有Grantは変更していません。現在の表示ProviderはFake/Demoです。"
            },
        )
    }

    /** Opens a confirmation dialog without changing the Google grant or local session. */
    fun requestGoogleGrantRevoke(): Boolean {
        val state = mutableState.value
        if (!enabledInThisVariant || !realOAuthEnabled || !state.hasSelectedAccount || realGateway == null ||
            state.revokeConfirmationPending || state.status in setOf(
                PrivateGoogleAuthStatus.ACCOUNT_SELECTION_PENDING,
                PrivateGoogleAuthStatus.AUTHORIZING,
                PrivateGoogleAuthStatus.CONSENT_PENDING,
                PrivateGoogleAuthStatus.REVOKING,
            )
        ) return false
        mutableState.value = state.copy(revokeConfirmationPending = true)
        return true
    }

    fun cancelGoogleGrantRevoke() {
        if (mutableState.value.revokeConfirmationPending) {
            mutableState.value = mutableState.value.copy(revokeConfirmationPending = false)
        }
    }

    /** Locally invalidates the selected session before starting the account-bound Google revoke. */
    fun confirmGoogleGrantRevoke(): Boolean {
        val state = mutableState.value
        val gateway = realGateway
        if (!state.revokeConfirmationPending || !state.hasSelectedAccount || gateway == null ||
            state.status == PrivateGoogleAuthStatus.REVOKING
        ) return false

        val targetSessionId = gateway.authorizationSessionId ?: return false
        generation++
        // The stored name goes when the revoke starts, whatever Google answers later.
        forgetSavedAccount()
        val revokeGeneration = generation
        gateway.disableInApp(GoogleFeature.CALENDAR)
        gateway.disableInApp(GoogleFeature.GMAIL)
        closeCalendarSession()
        cancelPendingRealConsent()
        consentIdentityGate.clear()
        mutableState.value = mutableState.value.copy(
            hasSelectedAccount = false,
            revokeConfirmationPending = false,
            status = PrivateGoogleAuthStatus.REVOKING,
            message = "選択中のGoogle Accountの認可を取り消しています。ローカルSessionは停止済みです。",
        )

        viewModelScope.launch {
            val failure = try {
                gateway.revokeGoogleGrant()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                AuthorizationFailure.CANCELLED
            } catch (_: Exception) {
                AuthorizationFailure.UNAVAILABLE
            }
            if (generation != revokeGeneration || realGateway !== gateway ||
                gateway.authorizationSessionId != targetSessionId ||
                mutableState.value.status != PrivateGoogleAuthStatus.REVOKING
            ) return@launch

            realGateway = null
            mutableState.value = mutableState.value.copy(
                hasSelectedAccount = false,
                selectedAccountDisplayName = null,
                pendingAccountSelectionId = null,
                pendingAccountSelectionGeneration = null,
                pendingAccountSelectionToken = null,
                pendingRealConsentRequestId = null,
                pendingRealConsentGeneration = null,
                pendingRealConsentSessionId = null,
                status = if (failure == null) PrivateGoogleAuthStatus.REVOKED else PrivateGoogleAuthStatus.ERROR,
                message = if (failure == null) {
                    "Google認可を取り消しました。再利用時は改めて認可が必要です。"
                } else {
                    "ローカル接続は停止しましたが、Google側の取消は確認できませんでした (${failure.name})。自動再試行はしません。"
                },
            )
        }
        return true
    }

    private fun markAuthorized(gateway: GoogleAuthorizationGateway, requestGeneration: Long) {
        if (requestGeneration != generation) return
        // Provider session is deliberately not opened until the user explicitly opens the calendar.
        val scopes = PrivatePrimaryCalendarScopeContract.scopes
        val status = gateway.status(scopes)
        if (!status.permits(scopes)) {
            setFailure("必要なCalendar read-only Scopeを確認できません。", requestGeneration)
            return
        }
        mutableState.value = mutableState.value.copy(
            pendingMockConsent = null,
            pendingRealConsentRequestId = null,
            pendingRealConsentGeneration = null,
            pendingRealConsentSessionId = null,
            status = PrivateGoogleAuthStatus.AUTHORIZED,
            message = if (!calendarProviderSelectionAllowed) {
                "Mock認可を確認しましたが、OAuth gateが無効のままCalendar HTTP gateが有効なため、Provider選択を遮断しています。Google認可・Token・予定通信は行いません。"
            } else if (realOAuthEnabled && calendarComposition.opensGoogleProvider) {
                "Google OAuth認可を確認しました。認可操作自体では予定データを取得しません。認可完了時点では予定データは未取得です。Live Primary Calendarの読み取りは、Calendarを明示的に開いたときに開始します。"
            } else if (realOAuthEnabled) {
                "Google OAuth認可を確認しました。認可操作自体では予定データを取得しません。このBuildではLive Calendar Providerは利用できず、Calendar表示はMock/Demoです。認可完了時点で予定データは未取得です。"
            } else {
                "Mock認可に成功しました。Calendar表示は架空データです。実データは取得しません。"
            },
        )
        if (gateway === realGateway) rememberAuthorizedAccount()
    }

    /** Only for a definite "this account cannot be used"; temporary failures keep the stored name. */
    private fun dropUnavailableAccount(requestGeneration: Long) {
        if (requestGeneration != generation) return
        val accountName = mutableState.value.selectedAccountDisplayName
        if (accountName != null && accountName == mutableState.value.savedAccountName) forgetSavedAccount()
        generation++
        closeCalendarSession()
        cancelPendingRealConsent()
        realGateway?.disableInApp(GoogleFeature.CALENDAR)
        realGateway = null
        mutableState.value = mutableState.value.copy(
            hasSelectedAccount = false,
            selectedAccountDisplayName = null,
            status = PrivateGoogleAuthStatus.ERROR,
            message = "このGoogleアカウントは利用できません。「Googleアカウントを選ぶ」で選び直してください。",
        )
    }

    private fun setFailure(message: String, requestGeneration: Long) {
        if (requestGeneration != generation) return
        cancelPendingRealConsent()
        closeCalendarSession()
        mutableState.value = mutableState.value.copy(
            pendingMockConsent = null,
            pendingRealConsentRequestId = null,
            pendingRealConsentGeneration = null,
            pendingRealConsentSessionId = null,
            status = PrivateGoogleAuthStatus.ERROR,
            message = message,
        )
    }

    private fun isCurrent(preview: PrivateGoogleConsentPreview): Boolean =
        enabledInThisVariant && !realOAuthEnabled &&
            mutableState.value.pendingMockConsent == preview && preview.generation == generation

    private fun cancelPendingRealConsent() {
        val state = mutableState.value
        val requestId = state.pendingRealConsentRequestId
        val requestGeneration = state.pendingRealConsentGeneration
        val sessionId = state.pendingRealConsentSessionId
        if (requestId != null && requestGeneration != null && sessionId != null) {
            val identity = PrivateGoogleConsentIdentity(requestId, requestGeneration, sessionId)
            if (consentIdentityGate.cancel(identity)) realGateway?.cancelConsentRequest(identity.requestId)
        }
        mutableState.value = mutableState.value.copy(
            pendingMockConsent = null,
            pendingRealConsentRequestId = null,
            pendingRealConsentGeneration = null,
            pendingRealConsentSessionId = null,
        )
    }

    private fun closeCalendarSession() {
        calendarComposition.closeCurrent()
        mutableCalendarSession.value = null
    }

    override fun onCleared() {
        closeCalendarSession()
        realGateway?.disableInApp(GoogleFeature.CALENDAR)
        consentLaunches.close()
        calendarComposition.close()
        super.onCleared()
    }

    companion object {
        const val GOOGLE_ACCOUNT_TYPE = "com.google"
        private const val DELETE_FAILED =
            "保存したアカウント名を削除できませんでした。端末に残っている可能性があります。もう一度削除してください。"
        private val BUSY_STATUSES = setOf(
            PrivateGoogleAuthStatus.ACCOUNT_SELECTION_PENDING,
            PrivateGoogleAuthStatus.AUTHORIZING,
            PrivateGoogleAuthStatus.CONSENT_PENDING,
            PrivateGoogleAuthStatus.REVOKING,
        )
    }
}

internal class PrivateGoogleAuthorizationViewModelFactory(
    context: Context,
) : ViewModelProvider.Factory {
    private val appContext = context.applicationContext

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(PrivateGoogleAuthorizationViewModel::class.java))
        return PrivateGoogleAuthorizationViewModel(
            context = appContext,
            enabledInThisVariant = BuildConfig.PRIVATE_GOOGLE_AUTH_UI_ENABLED,
            realOAuthEnabled = BuildConfig.OWNER_PRIVATE_BETA_GOOGLE_OAUTH_ENABLED,
            accountStore = savedGoogleAccountStoreFor(
                BuildConfig.BUILD_TYPE,
                BuildConfig.OWNER_PRIVATE_BETA_GOOGLE_OAUTH_ENABLED,
            ) { keystoreSavedGoogleAccountStore(appContext) },
        ) as T
    }
}

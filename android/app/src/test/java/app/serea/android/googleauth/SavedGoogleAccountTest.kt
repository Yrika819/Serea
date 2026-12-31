package app.serea.android.googleauth

import android.accounts.Account
import android.app.Activity
import android.app.PendingIntent
import android.content.ContextWrapper
import android.content.Intent
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** ADR-0048. Fictional account names only; no Google service, Keystore or device is used. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedGoogleAccountTest {
    @get:Rule val folder = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()

    @Before fun setMain() = Dispatchers.setMain(dispatcher)
    @After fun resetMain() = Dispatchers.resetMain()

    private class JvmCipher : SavedGoogleAccountCipher {
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var failEncrypt = false
        var calls = 0
        override fun encrypt(clear: ByteArray): String {
            calls++
            check(!failEncrypt) { "synthetic encrypt failure" }
            val iv = ByteArray(12).also(SecureRandom()::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            return java.util.Base64.getEncoder().encodeToString(iv + cipher.doFinal(clear))
        }
        override fun decrypt(encoded: String): ByteArray {
            calls++
            val bytes = java.util.Base64.getDecoder().decode(encoded)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            return cipher.doFinal(bytes.copyOfRange(12, bytes.size))
        }
    }

    /** Every Google-facing call is counted so "nothing before the button" can be asserted. */
    private class Gateway : PrivateGoogleRealAuthorizationGateway {
        override val mode = GoogleAuthorizationMode.PLAY_SERVICES
        override val authorizationSessionId = "synthetic-session"
        var authorizeCalls = 0
        var statusCalls = 0
        var tokenCalls = 0
        var revokeCalls = 0
        var outcome: AuthorizationOutcome? = null
        var holdAuthorize: CompletableDeferred<Unit>? = null
        var holdRevoke: CompletableDeferred<Unit>? = null
        var pendingIntent: PendingIntent? = null
        private val disabled = mutableSetOf<GoogleFeature>()

        override suspend fun acquire(feature: GoogleFeature, scopes: Set<GoogleScope>): TokenSupplyResult {
            tokenCalls++
            return TokenSupplyResult.Unavailable(AuthorizationFailure.NOT_CONFIGURED)
        }
        override fun status(scopes: Set<GoogleScope>): AuthorizationStatus {
            statusCalls++
            return AuthorizationStatus(GoogleServiceState.AVAILABLE, scopes.associateWith { ScopePermission.GRANTED })
        }
        override suspend fun authorize(scopes: Set<GoogleScope>): AuthorizationOutcome {
            authorizeCalls++
            holdAuthorize?.await()
            return outcome ?: authorized(scopes)
        }
        private fun authorized(scopes: Set<GoogleScope>) = AuthorizationOutcome.Authorized(
            AccessTokenLease("synthetic-token", scopes, null, authorizationSessionId),
        )
        override fun completeConsentResult(requestId: String, data: Intent?) =
            authorized(PrivatePrimaryCalendarScopeContract.scopes)
        override fun takePendingConsentIntent(requestId: String) = pendingIntent
        override fun cancelConsentRequest(requestId: String) = true
        override fun disableInApp(feature: GoogleFeature) { disabled += feature }
        override suspend fun revokeGoogleGrant(): AuthorizationFailure? {
            revokeCalls++
            holdRevoke?.await()
            return null
        }
    }

    private class Device(val file: File, val cipher: JvmCipher = JvmCipher()) {
        var gatewaysCreated = 0
        val gateway = Gateway()
    }

    private fun device() = Device(File(folder.newFolder(), SavedGoogleAccountStore.FILE_NAME))

    private fun store(device: Device) = SavedGoogleAccountStore(device.file, device.cipher, dispatcher)

    private fun TestScope.screen(device: Device, realOAuthEnabled: Boolean = true) =
        PrivateGoogleAuthorizationViewModel(
            context = null,
            enabledInThisVariant = true,
            realOAuthEnabled = realOAuthEnabled,
            realGatewayFactory = { _, _ ->
                device.gatewaysCreated++
                device.gateway
            },
            accountStore = store(device),
        ).also { advanceUntilIdle() }

    private fun PrivateGoogleAuthorizationViewModel.choose(name: String) {
        val request = checkNotNull(beginRealAccountSelection())
        onRealAccountSelected(
            request.requestId,
            request.generation,
            request.requestToken,
            name,
            PrivateGoogleAuthorizationViewModel.GOOGLE_ACCOUNT_TYPE,
        )
    }

    private fun TestScope.authorize(viewModel: PrivateGoogleAuthorizationViewModel, name: String = NAME) {
        viewModel.choose(name)
        viewModel.requestPrimaryCalendarConsent()
        advanceUntilIdle()
    }

    private fun TestScope.savedName(device: Device): String? {
        val load = store(device).load()
        advanceUntilIdle()
        return (load.getCompleted() as? SavedGoogleAccountLoad.Saved)?.accountName
    }

    @Test fun recreationShowsTheAccountAndCallsNothingUntilTheButton() = runTest(dispatcher) {
        val device = device()
        authorize(screen(device))
        val gatewaysBefore = device.gatewaysCreated
        val authorizeBefore = device.gateway.authorizeCalls
        val statusBefore = device.gateway.statusCalls

        val recreated = screen(device)

        assertEquals(NAME, recreated.state.value.savedAccountName)
        assertFalse(recreated.state.value.hasSelectedAccount)
        assertEquals(PrivateGoogleAuthStatus.DISCONNECTED, recreated.state.value.status)
        assertNull(recreated.calendarSession.value)
        assertEquals(gatewaysBefore, device.gatewaysCreated)
        assertEquals(authorizeBefore, device.gateway.authorizeCalls)
        assertEquals(statusBefore, device.gateway.statusCalls)
        assertEquals(0, device.gateway.tokenCalls)

        recreated.reconnectSavedAccount()
        advanceUntilIdle()

        assertEquals(PrivateGoogleAuthStatus.AUTHORIZED, recreated.state.value.status)
        assertEquals(gatewaysBefore + 1, device.gatewaysCreated)
        assertEquals(authorizeBefore + 1, device.gateway.authorizeCalls)
        assertEquals(0, device.gateway.tokenCalls)
    }

    @Test fun selectionOrFailedAuthorizationStoresNothing() = runTest(dispatcher) {
        val device = device()
        screen(device).choose(NAME)
        advanceUntilIdle()
        assertNull(savedName(device))

        listOf(
            AuthorizationFailure.DENIED,
            AuthorizationFailure.CANCELLED,
            AuthorizationFailure.NETWORK,
        ).forEach { failure ->
            device.gateway.outcome = AuthorizationOutcome.Rejected(failure)
            val viewModel = screen(device)
            authorize(viewModel)
            assertEquals(PrivateGoogleAuthStatus.ERROR, viewModel.state.value.status)
            assertNull(viewModel.state.value.savedAccountName)
            assertFalse(device.file.exists())
        }
    }

    @Test fun cancelledConsentStoresNothing() = runTest(dispatcher) {
        val device = device()
        device.gateway.outcome = AuthorizationOutcome.ConsentRequired(PrivatePrimaryCalendarScopeContract.scopes, "request-1")
        device.gateway.pendingIntent = syntheticPendingIntent()
        val viewModel = screen(device)
        authorize(viewModel)
        assertEquals(PrivateGoogleAuthStatus.CONSENT_PENDING, viewModel.state.value.status)

        viewModel.completeRealConsentResult(
            PrivateGoogleConsentActivityResult(consentIdentity(viewModel), Activity.RESULT_CANCELED, null),
        )
        advanceUntilIdle()

        assertEquals(PrivateGoogleAuthStatus.CANCELLED, viewModel.state.value.status)
        assertFalse(device.file.exists())
    }

    @Test fun disconnectRevokeAndForgetLeaveNothingBehind() = runTest(dispatcher) {
        val removals: List<Pair<String, (PrivateGoogleAuthorizationViewModel) -> Unit>> = listOf(
            "disconnect" to { it.disconnectCalendarInApp() },
            "revoke" to {
                assertTrue(it.requestGoogleGrantRevoke())
                assertTrue(it.confirmGoogleGrantRevoke())
            },
            "forget" to { it.forgetSavedAccount() },
        )
        removals.forEach { (label, remove) ->
            val device = device()
            val viewModel = screen(device)
            authorize(viewModel)
            assertTrue(label, device.file.exists())

            remove(viewModel)
            advanceUntilIdle()

            assertFalse(label, device.file.exists())
            assertNull(label, viewModel.state.value.savedAccountName)
            assertNull(label, screen(device).state.value.savedAccountName)
        }
    }

    @Test fun forgettingKeepsTheCurrentConnection() = runTest(dispatcher) {
        val device = device()
        val viewModel = screen(device)
        authorize(viewModel)

        viewModel.forgetSavedAccount()
        advanceUntilIdle()

        assertEquals(PrivateGoogleAuthStatus.AUTHORIZED, viewModel.state.value.status)
        assertTrue(viewModel.state.value.hasSelectedAccount)
    }

    @Test fun revokeDeletesTheNameWhenItStartsNotWhenGoogleAnswers() = runTest(dispatcher) {
        val device = device()
        val viewModel = screen(device)
        authorize(viewModel)
        val answer = CompletableDeferred<Unit>()
        device.gateway.holdRevoke = answer
        viewModel.requestGoogleGrantRevoke()
        viewModel.confirmGoogleGrantRevoke()
        advanceUntilIdle()

        assertEquals(PrivateGoogleAuthStatus.REVOKING, viewModel.state.value.status)
        assertFalse(device.file.exists())
        answer.complete(Unit)
        advanceUntilIdle()
        assertFalse(device.file.exists())
    }

    @Test fun authorizationFinishingAfterDisconnectOrForgetStoresNothing() = runTest(dispatcher) {
        listOf<(PrivateGoogleAuthorizationViewModel) -> Unit>(
            { it.disconnectCalendarInApp() },
            { it.forgetSavedAccount() },
        ).forEach { remove ->
            val device = device()
            val finish = CompletableDeferred<Unit>()
            device.gateway.holdAuthorize = finish
            val viewModel = screen(device)
            authorize(viewModel)
            assertEquals(PrivateGoogleAuthStatus.AUTHORIZING, viewModel.state.value.status)

            remove(viewModel)
            finish.complete(Unit)
            advanceUntilIdle()

            assertFalse(device.file.exists())
            assertNull(viewModel.state.value.savedAccountName)
        }
    }

    @Test fun aDeleteMakesEarlierSavesStaleAcrossInstances() = runTest(dispatcher) {
        val device = device()
        val authorizing = store(device)
        val ticket = authorizing.ticket()
        val delete = store(device).delete()
        val save = authorizing.save(NAME, ticket)
        advanceUntilIdle()

        assertTrue(delete.getCompleted())
        assertFalse(save.getCompleted())
        assertFalse(device.file.exists())
    }

    @Test fun damagedOrUndecryptableValuesBecomeUnselectedAndAreRemoved() = runTest(dispatcher) {
        val damaged = listOf<(Device) -> Unit>(
            { it.file.writeText("") },
            { it.file.writeText("not base64 ***") },
            { it.file.writeBytes(ByteArray(8_192) { 'A'.code.toByte() }) },
            { it.file.writeText(JvmCipher().encrypt(NAME.toByteArray())) },
            { it.file.writeText(it.cipher.encrypt(byteArrayOf(0xC3.toByte()))) },
        )
        damaged.forEach { damage ->
            val device = device()
            damage(device)

            val viewModel = screen(device)

            assertNull(viewModel.state.value.savedAccountName)
            assertFalse(viewModel.state.value.hasSelectedAccount)
            assertFalse(viewModel.state.value.savedAccountDeleteFailed)
            assertFalse(device.file.exists())
        }
    }

    @Test fun temporaryFailureKeepsTheStoredName() = runTest(dispatcher) {
        val device = device()
        authorize(screen(device))
        device.gateway.outcome = AuthorizationOutcome.Rejected(AuthorizationFailure.NETWORK)

        val viewModel = screen(device)
        viewModel.reconnectSavedAccount()
        advanceUntilIdle()

        assertEquals(PrivateGoogleAuthStatus.ERROR, viewModel.state.value.status)
        assertEquals(NAME, viewModel.state.value.savedAccountName)
        assertEquals(NAME, savedName(device))
    }

    @Test fun unusableAccountIsForgottenAndReselectionIsRequested() = runTest(dispatcher) {
        val device = device()
        authorize(screen(device))
        device.gateway.outcome = AuthorizationOutcome.Rejected(AuthorizationFailure.ACCOUNT_UNAVAILABLE)

        val viewModel = screen(device)
        viewModel.reconnectSavedAccount()
        advanceUntilIdle()

        assertFalse(viewModel.state.value.hasSelectedAccount)
        assertNull(viewModel.state.value.savedAccountName)
        assertTrue(viewModel.state.value.message.contains("選び直してください"))
        assertFalse(device.file.exists())
    }

    @Test fun anotherUnusableAccountDoesNotRemoveTheStoredOne() = runTest(dispatcher) {
        val device = device()
        authorize(screen(device))
        device.gateway.outcome = AuthorizationOutcome.Rejected(AuthorizationFailure.ACCOUNT_UNAVAILABLE)

        authorize(screen(device), OTHER_NAME)

        assertEquals(NAME, savedName(device))
    }

    @Test fun onlyInvalidAccountIsReportedAsAnUnusableAccount() = runBlocking {
        suspend fun failureFor(error: Exception): AuthorizationOutcome {
            val gateway = PlayServicesGoogleAuthorizationGateway(
                context = ContextWrapper(null),
                realOAuthEnabled = true,
                selectedAccount = Account(NAME, "com.google"),
                authorizationOperations = object : GoogleAuthorizationOperations {
                    override suspend fun authorize(
                        account: Account,
                        scopes: Set<GoogleScope>,
                        optOutIncludingGrantedScopes: Boolean,
                    ): GoogleAuthorizationResultSnapshot = throw error
                    override fun resultFromIntent(data: Intent?): GoogleAuthorizationResultSnapshot = throw error
                    override suspend fun revoke(account: Account, scopes: Set<GoogleScope>) = Unit
                },
                serviceStateOverride = { GoogleServiceState.AVAILABLE },
                elapsedRealtimeMillis = { 1_000L },
                oauthBuildPolicy = PrivateGoogleOAuthBuildPolicy { true },
            )
            return gateway.authorize(PrivatePrimaryCalendarScopeContract.scopes)
        }
        assertEquals(
            AuthorizationOutcome.Rejected(AuthorizationFailure.ACCOUNT_UNAVAILABLE),
            failureFor(ApiException(Status(CommonStatusCodes.INVALID_ACCOUNT))),
        )
        assertEquals(
            AuthorizationOutcome.Rejected(AuthorizationFailure.NETWORK),
            failureFor(ApiException(Status(CommonStatusCodes.NETWORK_ERROR))),
        )
        assertEquals(
            AuthorizationOutcome.Rejected(AuthorizationFailure.UNAVAILABLE),
            failureFor(ApiException(Status(CommonStatusCodes.INTERNAL_ERROR))),
        )
    }

    @Test fun aLaterSuccessReplacesTheStoredName() = runTest(dispatcher) {
        val device = device()
        val viewModel = screen(device)
        authorize(viewModel)
        authorize(viewModel, OTHER_NAME)

        assertEquals(OTHER_NAME, viewModel.state.value.savedAccountName)
        assertEquals(OTHER_NAME, savedName(device))
    }

    @Test fun aSelectionStartedWhileLoadingWins() = runTest(dispatcher) {
        val device = device()
        authorize(screen(device))
        val viewModel = PrivateGoogleAuthorizationViewModel(
            context = null,
            enabledInThisVariant = true,
            realOAuthEnabled = true,
            realGatewayFactory = { _, _ -> device.gateway },
            accountStore = store(device),
        )
        // The load is still queued.
        val request = checkNotNull(viewModel.beginRealAccountSelection())
        advanceUntilIdle()

        assertEquals(PrivateGoogleAuthStatus.ACCOUNT_SELECTION_PENDING, viewModel.state.value.status)
        assertEquals(request.requestId, viewModel.state.value.pendingAccountSelectionId)
        viewModel.reconnectSavedAccount()
        advanceUntilIdle()
        assertEquals(PrivateGoogleAuthStatus.ACCOUNT_SELECTION_PENDING, viewModel.state.value.status)
    }

    @Test fun failedSaveKeepsTheConnectionAndDropsTheOlderName() = runTest(dispatcher) {
        val device = device()
        val viewModel = screen(device)
        authorize(viewModel)
        device.cipher.failEncrypt = true

        authorize(viewModel, OTHER_NAME)

        assertEquals(PrivateGoogleAuthStatus.AUTHORIZED, viewModel.state.value.status)
        assertNull(viewModel.state.value.savedAccountName)
        assertTrue(checkNotNull(viewModel.state.value.savedAccountNotice).contains("保存できません"))
        assertFalse(device.file.exists())
    }

    @Test fun failedDeleteIsShown() = runTest(dispatcher) {
        val device = device()
        val viewModel = screen(device)
        authorize(viewModel)
        // A non-empty directory in place of the file cannot be deleted by File.delete().
        assertTrue(device.file.delete())
        assertTrue(File(device.file, "child").mkdirs())

        viewModel.forgetSavedAccount()
        advanceUntilIdle()

        assertTrue(viewModel.state.value.savedAccountDeleteFailed)
        assertTrue(checkNotNull(viewModel.state.value.savedAccountNotice).contains("削除できません"))
    }

    @Test fun storedBytesAndPrintableFormsDoNotContainTheName() = runTest(dispatcher) {
        val device = device()
        val viewModel = screen(device)
        authorize(viewModel)

        val stored = device.file.readBytes()
        assertFalse(stored.decodeToString().contains(NAME))
        assertFalse(java.util.Base64.getDecoder().decode(stored).decodeToString().contains(NAME))
        assertEquals(listOf(SavedGoogleAccountStore.FILE_NAME), device.file.parentFile!!.list()!!.toList())
        assertEquals(NAME, viewModel.state.value.savedAccountName)
        assertFalse(viewModel.state.value.toString().contains(NAME))
        assertFalse(SavedGoogleAccountLoad.Saved(NAME).toString().contains(NAME))
    }

    @Test fun onlyOAuthEnabledPrivateBetaGetsAStore() {
        listOf("debug", "beta", "release", "isolated").forEach { buildType ->
            listOf(true, false).forEach { oauth ->
                assertNull(savedGoogleAccountStoreFor(buildType, oauth) { error("must not be created") })
            }
        }
        assertNull(savedGoogleAccountStoreFor("privateBeta", false) { error("must not be created") })
        val device = device()
        assertTrue(savedGoogleAccountStoreFor("privateBeta", true) { store(device) } != null)
    }

    @Test fun oauthDisabledScreenNeitherReadsNorWritesNorDeletes() = runTest(dispatcher) {
        val device = device()
        device.file.writeText("left as it is")
        val viewModel = screen(device, realOAuthEnabled = false)

        viewModel.selectSyntheticAccount(SyntheticGoogleAccount.A)
        viewModel.requestPrimaryCalendarConsent()
        advanceUntilIdle()
        viewModel.approveMockConsent(checkNotNull(viewModel.state.value.pendingMockConsent))
        advanceUntilIdle()
        assertEquals(PrivateGoogleAuthStatus.AUTHORIZED, viewModel.state.value.status)
        viewModel.forgetSavedAccount()
        viewModel.reconnectSavedAccount()
        viewModel.disconnectCalendarInApp()
        advanceUntilIdle()

        assertEquals("left as it is", device.file.readText())
        assertEquals(0, device.cipher.calls)
        assertNull(viewModel.state.value.savedAccountName)
    }

    /** `noBackupFilesDir` is under the root domain, which every backup rule excludes. */
    @Test fun backupRulesExcludeTheStoredValue() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:allowBackup=\"false\""))
        val exclusion = "<exclude domain=\"root\" path=\".\" />"
        assertEquals(1, File("src/main/res/xml/backup_rules.xml").readText().split(exclusion).size - 1)
        assertEquals(2, File("src/main/res/xml/data_extraction_rules.xml").readText().split(exclusion).size - 1)
    }

    private fun consentIdentity(viewModel: PrivateGoogleAuthorizationViewModel): PrivateGoogleConsentIdentity {
        val state = viewModel.state.value
        return PrivateGoogleConsentIdentity(
            checkNotNull(state.pendingRealConsentRequestId),
            checkNotNull(state.pendingRealConsentGeneration),
            checkNotNull(state.pendingRealConsentSessionId),
        )
    }

    /** Only stored and identity-compared by the view model; no PendingIntent API is called. */
    private fun syntheticPendingIntent(): PendingIntent {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, PendingIntent::class.java) as PendingIntent
    }

    private companion object {
        const val NAME = "synthetic-owner@example.invalid"
        const val OTHER_NAME = "synthetic-second@example.invalid"
    }
}

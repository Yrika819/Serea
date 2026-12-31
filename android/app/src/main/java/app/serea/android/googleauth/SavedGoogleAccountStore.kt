package app.serea.android.googleauth

import android.content.Context
import app.serea.android.KeystoreAesGcm
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/** Encryption seam of [SavedGoogleAccountStore]. JVM tests have no Android Keystore. */
internal interface SavedGoogleAccountCipher {
    fun encrypt(clear: ByteArray): String
    fun decrypt(encoded: String): ByteArray
}

/** What [SavedGoogleAccountStore.load] found. The name is never printable. */
internal sealed interface SavedGoogleAccountLoad {
    data object None : SavedGoogleAccountLoad
    class Saved(val accountName: String) : SavedGoogleAccountLoad {
        override fun toString(): String = "Saved(accountName=<redacted>)"
    }
    /** The stored value could not be used and could not be deleted either. */
    data object UnreadableAndNotDeleted : SavedGoogleAccountLoad
}

/**
 * Keeps one value: the account name of the last successful Private Beta Calendar authorization,
 * encrypted (ADR-0048). No token, authorization code, consent result or calendar data is stored.
 *
 * Every file operation is queued on one serial dispatcher in call order and outlives the caller,
 * so closing a screen cannot drop a delete. [delete] also makes every earlier [ticket] stale at
 * once, so an authorization that finishes late cannot write the name back.
 */
internal class SavedGoogleAccountStore(
    private val file: File,
    private val cipher: SavedGoogleAccountCipher,
    dispatcher: CoroutineDispatcher = serialDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val temporary = File(file.parentFile, "${file.name}.tmp")

    /** Capture when an operation starts; a later [delete] makes it stale. */
    fun ticket(): Long = deletions.get()

    fun load(): Deferred<SavedGoogleAccountLoad> = scope.async {
        if (!file.exists() && !temporary.exists()) return@async SavedGoogleAccountLoad.None
        val name = try {
            require(file.length() in 1..MAX_STORED_BYTES)
            val decoded = cipher.decrypt(file.readText()).decodeToString(throwOnInvalidSequence = true)
            require(isAccountName(decoded))
            decoded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Undecryptable or damaged values are dropped and treated as "nothing selected".
            null
        }
        when {
            name != null -> SavedGoogleAccountLoad.Saved(name)
            deleteFiles() -> SavedGoogleAccountLoad.None
            else -> SavedGoogleAccountLoad.UnreadableAndNotDeleted
        }
    }

    /** False when nothing was written, including when a delete happened after [ticket]. */
    fun save(accountName: String, ticket: Long): Deferred<Boolean> = scope.async {
        if (ticket != deletions.get() || !isAccountName(accountName)) return@async false
        try {
            file.parentFile?.mkdirs()
            temporary.writeText(cipher.encrypt(accountName.encodeToByteArray()))
            check(temporary.renameTo(file))
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            temporary.delete()
            false
        }
    }

    /** False when the stored value may still be on the device. */
    fun delete(): Deferred<Boolean> {
        deletions.incrementAndGet()
        return scope.async { deleteFiles() }
    }

    private fun deleteFiles(): Boolean = try {
        temporary.delete()
        file.delete()
        !file.exists() && !temporary.exists()
    } catch (_: SecurityException) {
        false
    }

    private fun isAccountName(value: String): Boolean =
        value.isNotBlank() && value.length <= MAX_ACCOUNT_NAME_CHARS && value.none { it.isISOControl() }

    companion object {
        const val FILE_NAME = "private_google_account_v1"
        const val KEY_ALIAS = "serea-private-google-account-v1"
        private const val MAX_ACCOUNT_NAME_CHARS = 320
        private const val MAX_STORED_BYTES = 4096L

        /** Shared by all instances so a delete also stops a save started by another screen instance. */
        private val deletions = AtomicLong()

        @OptIn(ExperimentalCoroutinesApi::class)
        private val serialDispatcher = Dispatchers.IO.limitedParallelism(1)
    }
}

private class KeystoreSavedGoogleAccountCipher : SavedGoogleAccountCipher {
    private val aes = KeystoreAesGcm(SavedGoogleAccountStore.KEY_ALIAS)
    private val associatedData = SavedGoogleAccountStore.KEY_ALIAS.encodeToByteArray()
    override fun encrypt(clear: ByteArray): String = aes.encrypt(clear, associatedData)
    override fun decrypt(encoded: String): ByteArray = aes.decrypt(encoded, associatedData)
}

/** Only an OAuth-enabled Private Beta build reads or writes the saved account name. */
internal fun savedGoogleAccountStoreFor(
    buildType: String,
    oauthEnabled: Boolean,
    create: () -> SavedGoogleAccountStore,
): SavedGoogleAccountStore? = if (buildType == "privateBeta" && oauthEnabled) create() else null

/** `noBackupFilesDir` is outside Android backup, in addition to the manifest's backup rules. */
internal fun keystoreSavedGoogleAccountStore(context: Context): SavedGoogleAccountStore =
    SavedGoogleAccountStore(
        File(context.noBackupFilesDir, SavedGoogleAccountStore.FILE_NAME),
        KeystoreSavedGoogleAccountCipher(),
    )

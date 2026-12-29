package app.serea.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.os.Build
import android.util.Base64
import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.Index
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** AES-GCM backed by a non-exportable Android Keystore key. Ciphertext includes IV and tag. */
internal class KeystoreAesGcm(private val alias: String) {
    private val key: SecretKey
        get() {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = store.getKey(alias, null) as? SecretKey
            return existing ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build())
                generateKey()
            }
        }

    fun encrypt(clear: ByteArray, associatedData: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(associatedData)
        val encrypted = cipher.doFinal(clear)
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    fun decrypt(encoded: String, associatedData: ByteArray): ByteArray {
        try {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            require(bytes.size > GCM_IV_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, bytes.copyOfRange(0, GCM_IV_BYTES)))
            cipher.updateAAD(associatedData)
            return cipher.doFinal(bytes.copyOfRange(GCM_IV_BYTES, bytes.size))
        } catch (error: Exception) {
            throw HistoryUnavailableException("Saved history cannot be decrypted on this device.", error)
        }
    }

    @Suppress("DEPRECATION") // Used only on API 26–30; API 31+ reports the exact security level above.
    fun securityProfile(): String {
        return try {
            val secretKey = key
            val info = SecretKeyFactory.getInstance(secretKey.algorithm, "AndroidKeyStore")
                .getKeySpec(secretKey, KeyInfo::class.java) as? KeyInfo
                ?: return "Android Keystore level unavailable"
            if (Build.VERSION.SDK_INT >= 31) when (info.getSecurityLevel()) {
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox"
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "Hardware-backed TEE"
                KeyProperties.SECURITY_LEVEL_SOFTWARE -> "Software-backed Android Keystore"
                else -> "Android Keystore level unavailable"
            } else if (info.isInsideSecureHardware()) {
                "Hardware-backed Android Keystore"
            } else {
                "Software-backed Android Keystore"
            }
        } catch (_: Exception) {
            // KeyInfo lookup failures are unknown protection, never evidence of hardware backing.
            "Android Keystore level unavailable"
        }
    }

    companion object { private const val GCM_IV_BYTES = 12; private const val GCM_TAG_BITS = 128 }
}

class HistoryUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)
class HardwareBackedKeyRequiredException : Exception("Cloud credentials require hardware-backed Android Keystore protection.")

@Entity(tableName = "conversations")
data class ConversationRow(
    @PrimaryKey val id: String,
    val encryptedTitle: String,
    val createdAt: Long,
    val updatedAt: Long,
    val modelId: String,
    val deletedAt: Long? = null,
)

@Entity(tableName = "messages", primaryKeys = ["id"])
data class MessageRow(
    val id: String,
    val conversationId: String,
    val role: String,
    val encryptedBody: String,
    val classification: String,
    val createdAt: Long,
    val status: String,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    @ColumnInfo(defaultValue = "'UNKNOWN'") val origin: String = "UNKNOWN",
    /** Ciphertext containing the immutable message source lineage; UNKNOWN marks pre-lineage rows. */
    @ColumnInfo(defaultValue = "'UNKNOWN'") val encryptedSourceLineage: String = LEGACY_SOURCE_LINEAGE,
    // Synthetic-only durable overflow identity, written atomically with completed Chat.
    val syntheticMemoryAssistantId: String? = null,
    val syntheticMemoryState: String? = null,
    val syntheticMemoryAttempts: Int? = null,
    val syntheticMemoryNextAttemptAtMs: Long? = null,
    val syntheticMemorySourceGeneration: Long? = null,
    val syntheticMemoryContractVersion: Int? = null,
)

// Disabled unless an explicit synthetic test composition opts in. No message content is copied.
@Entity(tableName = "completed_turn_outbox")
data class CompletedTurnOutboxRow(
    @PrimaryKey val userMessageId: String,
    val conversationId: String,
    val assistantMessageId: String,
    @ColumnInfo(defaultValue = "0") val sourceGeneration: Long = 0,
    @ColumnInfo(defaultValue = "0") val contractVersion: Int = 0,
    val state: String = "PENDING",
    val attempts: Int = 0,
    val nextAttemptAtMs: Long = 0,
    val leaseToken: String? = null,
    val leaseUntilMs: Long? = null,
)

// Development-only deletion intent; never written by the normal Chat composition.
@Entity(tableName = "synthetic_memory_generations")
data class SyntheticMemoryGenerationRow(
    @PrimaryKey val conversationId: String,
    val generation: Long,
)

@Entity(
    tableName = "synthetic_memory_deletions",
    indices = [Index(value = ["operationId"], unique = true)],
)
data class SyntheticMemoryDeletionRow(
    @PrimaryKey val conversationId: String,
    val requestedAt: Long,
    @ColumnInfo(defaultValue = "0") val sourceGeneration: Long = 0,
    @ColumnInfo(defaultValue = "0") val tombstoneGeneration: Long = 0,
    val operationId: String? = null,
    val state: String = "PENDING",
)

/** Content-free, one-use Memory dispatch fence; rows never contain Chat or Memory text. */
@Entity(
    tableName = "memory_context_dispatch_authorizations",
    primaryKeys = ["sendId", "memoryId"],
    indices = [Index(value = ["state", "createdAtMs"])],
)
data class MemoryContextDispatchAuthorizationRow(
    val sendId: String,
    val memoryId: String,
    val operationId: String,
    val sourceConversationId: String,
    val targetConversationId: String,
    val sourceGeneration: Long,
    val contractVersion: Int,
    val identityDigest: String,
    val lineageDigest: String,
    val processSessionId: String,
    val createdAtMs: Long,
    val state: String,
    val dispatchedAtMs: Long?,
)

/** Durable Room side of the native Forget protocol; COMPLETE rows remain revocation tombstones. */
@Entity(tableName = "synthetic_memory_item_deletions")
data class SyntheticMemoryItemDeletionRow(
    @PrimaryKey val memoryId: String,
    val sourceConversationId: String,
    val operationId: String,
    val requestedAtMs: Long,
    val state: String,
    val completedAtMs: Long?,
)

// Formal-runtime durable operation identity only. No Chat/Memory body or raw owner ID is persisted.
@Entity(
    tableName = "memory_runtime_outbox",
    indices = [
        Index(value = ["state", "nextAttemptAtMs"]),
        Index(value = ["ownerBinding", "sourceGeneration"]),
        Index(value = ["state", "leaseBootIdentity", "leaseUntilElapsedMs"]),
    ],
)
data class MemoryRuntimeOutboxRow(
    @PrimaryKey val operationId: String,
    val ownerBinding: String,
    val conversationId: String,
    val userMessageId: String,
    val assistantMessageId: String,
    val sourceGeneration: Long,
    @ColumnInfo(defaultValue = "1") val coreOwnerGeneration: Long = 1,
    val contractVersion: Int,
    val identityDigest: String,
    val lineageDigest: String,
    val state: String = "PENDING",
    val attempts: Int = 0,
    val nextAttemptAtMs: Long = 0,
    val leaseToken: String? = null,
    val leaseUntilMs: Long? = null,
    val leaseBootIdentity: String? = null,
    val leaseStartedElapsedMs: Long? = null,
    val leaseUntilElapsedMs: Long? = null,
) {
    internal fun isValid(): Boolean {
        val canonicalId = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        val digest = Regex("[0-9a-f]{64}")
        return canonicalId.matches(operationId) && !operationId.startsWith("core-p7-dev-") &&
            canonicalId.matches(conversationId) && canonicalId.matches(userMessageId) &&
            canonicalId.matches(assistantMessageId) && digest.matches(ownerBinding) &&
            digest.matches(identityDigest) && digest.matches(lineageDigest) &&
            sourceGeneration > 0 && coreOwnerGeneration > 0 && contractVersion > 0 && attempts >= 0 &&
            nextAttemptAtMs >= 0 && (leaseUntilMs == null || leaseUntilMs >= 0) &&
            state in setOf("PENDING", "RETRY", "CLAIMED", "ACKNOWLEDGED", "REVOKED") &&
            ((state == "CLAIMED" && leaseToken?.matches(canonicalId) == true && leaseUntilMs != null &&
                leaseBootIdentity?.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")) == true &&
                leaseStartedElapsedMs != null && leaseStartedElapsedMs >= 0 &&
                leaseUntilElapsedMs != null && leaseUntilElapsedMs > leaseStartedElapsedMs) ||
                (state != "CLAIMED" && leaseToken == null && leaseUntilMs == null &&
                    leaseBootIdentity == null && leaseStartedElapsedMs == null && leaseUntilElapsedMs == null))
    }

    override fun toString(): String = "MemoryRuntimeOutboxRow([REDACTED])"
}

/** Per-conversation source sequence plus a durable deletion replay fence. */
@Entity(tableName = "memory_runtime_generations")
data class MemoryRuntimeGenerationRow(
    @PrimaryKey val conversationId: String,
    val sourceGeneration: Long,
    val revokedBeforeGeneration: Long,
) {
    init {
        require(sourceGeneration >= 0 && revokedBeforeGeneration in 0..sourceGeneration)
    }
}

/** Durable formal-runtime tombstone request. Contains identifiers and generations, never Chat text. */
@Entity(
    tableName = "memory_runtime_deletions",
    indices = [Index(value = ["conversationId", "tombstoneGeneration"], unique = true), Index(value = ["state", "requestedAtMs"])],
)
data class MemoryRuntimeDeletionRow(
    @PrimaryKey val operationId: String,
    val conversationId: String,
    val sourceGeneration: Long,
    val tombstoneGeneration: Long,
    val requestedAtMs: Long,
    @ColumnInfo(defaultValue = "'PENDING'") val state: String = "PENDING",
    @ColumnInfo(defaultValue = "NULL") val nativeOwnerGeneration: Long? = null,
    @ColumnInfo(defaultValue = "NULL") val completedAtMs: Long? = null,
) {
    fun isValid(): Boolean =
        operationId == memoryRuntimeDeletionOperationId(conversationId, sourceGeneration, tombstoneGeneration) &&
            requestedAtMs >= 0 && sourceGeneration >= 0 && tombstoneGeneration > sourceGeneration &&
            when (state) {
                "PENDING" -> nativeOwnerGeneration == null && completedAtMs == null
                "COMPLETE" -> nativeOwnerGeneration != null && nativeOwnerGeneration > 0 &&
                    completedAtMs != null && completedAtMs >= requestedAtMs
                else -> false
            }

    override fun toString(): String = "MemoryRuntimeDeletionRow([REDACTED])"
}

enum class CompletedTurnOutcome { SUCCESS, RETRY, REJECT }

private const val LEGACY_SOURCE_LINEAGE = "UNKNOWN"
internal const val SYNTHETIC_MEMORY_EXTRACTION_CONTRACT_VERSION = 1
internal fun historyMessageBodyAad(messageId: String): String = "message:$messageId:body"

internal fun memoryRuntimeDeletionOperationId(
    conversationId: String,
    sourceGeneration: Long,
    tombstoneGeneration: Long,
): String {
    require(conversationId.matches(Regex("[A-Za-z0-9_-]{1,128}")))
    require(sourceGeneration >= 0 && tombstoneGeneration > sourceGeneration)
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("serea.memory.runtime.source-deletion.v1\u0000".toByteArray(Charsets.UTF_8))
    digest.update(conversationId.toByteArray(Charsets.UTF_8))
    digest.update(ByteBuffer.allocate(Long.SIZE_BYTES * 2).order(ByteOrder.BIG_ENDIAN)
        .putLong(sourceGeneration).putLong(tombstoneGeneration).array())
    return "memory-runtime-delete-" + digest.digest().joinToString("") {
        (it.toInt() and 0xff).toString(16).padStart(2, '0')
    }
}

internal fun syntheticDeletionOperationId(
    conversationId: String,
    sourceGeneration: Long,
    tombstoneGeneration: Long,
): String {
    val id = conversationId.toByteArray(Charsets.UTF_8)
    require(id.isNotEmpty() && id.size <= 128)
    require(conversationId.all { (it in 'a'..'z') || (it in 'A'..'Z') || (it in '0'..'9') || it == '-' || it == '_' })
    require(sourceGeneration >= 0 && tombstoneGeneration > sourceGeneration)
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("serea.core.p7.dev.deletion-receipt.v1\u0000".toByteArray(Charsets.UTF_8))
    digest.update(ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.BIG_ENDIAN).putLong(id.size.toLong()).array())
    digest.update(id)
    digest.update(ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.BIG_ENDIAN).putLong(sourceGeneration).array())
    digest.update(ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.BIG_ENDIAN).putLong(tombstoneGeneration).array())
    return "core-p7-dev-delete-" + digest.digest().joinToString("") {
        (it.toInt() and 0xff).toString(16).padStart(2, '0')
    }
}

@Dao
interface HistoryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMemoryRuntimeOutbox(row: MemoryRuntimeOutboxRow): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMemoryRuntimeGeneration(row: MemoryRuntimeGenerationRow)

    @Query("SELECT * FROM memory_runtime_generations WHERE conversationId = :conversationId")
    suspend fun memoryRuntimeGeneration(conversationId: String): MemoryRuntimeGenerationRow?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMemoryRuntimeDeletion(row: MemoryRuntimeDeletionRow): Long

    @Query("SELECT * FROM memory_runtime_deletions WHERE operationId = :operationId")
    suspend fun memoryRuntimeDeletion(operationId: String): MemoryRuntimeDeletionRow?

    @Query("SELECT * FROM memory_runtime_deletions WHERE conversationId = :conversationId ORDER BY tombstoneGeneration DESC LIMIT 1")
    suspend fun latestMemoryRuntimeDeletion(conversationId: String): MemoryRuntimeDeletionRow?

    @Query("SELECT * FROM memory_runtime_deletions WHERE conversationId = :conversationId AND state = 'PENDING' ORDER BY requestedAtMs LIMIT 1")
    suspend fun pendingMemoryRuntimeDeletion(conversationId: String): MemoryRuntimeDeletionRow?

    @Query("SELECT * FROM memory_runtime_deletions WHERE state = 'PENDING' ORDER BY requestedAtMs, operationId")
    suspend fun pendingMemoryRuntimeDeletions(): List<MemoryRuntimeDeletionRow>

    @Query("UPDATE memory_runtime_deletions SET state = 'COMPLETE', nativeOwnerGeneration = :nativeOwnerGeneration, completedAtMs = :completedAtMs WHERE operationId = :operationId AND conversationId = :conversationId AND sourceGeneration = :sourceGeneration AND tombstoneGeneration = :tombstoneGeneration AND state = 'PENDING'")
    suspend fun markMemoryRuntimeDeletionComplete(
        operationId: String,
        conversationId: String,
        sourceGeneration: Long,
        tombstoneGeneration: Long,
        nativeOwnerGeneration: Long,
        completedAtMs: Long,
    ): Int

    @Transaction
    suspend fun beginMemoryRuntimeDeletion(
        conversationId: String,
        requestedAtMs: Long,
    ): MemoryRuntimeDeletionRow? {
        if (!conversationId.matches(Regex("[A-Za-z0-9_-]{1,128}")) || requestedAtMs < 0) return null
        val generation = memoryRuntimeGeneration(conversationId)
            ?: MemoryRuntimeGenerationRow(conversationId, sourceGeneration = 0, revokedBeforeGeneration = 0)
        val latest = latestMemoryRuntimeDeletion(conversationId)
        if (latest != null && !latest.isValid()) return null
        if (latest?.state == "PENDING") return latest
        if (generation.sourceGeneration == Long.MAX_VALUE) return null
        val tombstoneGeneration = generation.sourceGeneration + 1
        val row = MemoryRuntimeDeletionRow(
            operationId = memoryRuntimeDeletionOperationId(conversationId, generation.sourceGeneration, tombstoneGeneration),
            conversationId = conversationId,
            sourceGeneration = generation.sourceGeneration,
            tombstoneGeneration = tombstoneGeneration,
            requestedAtMs = requestedAtMs,
        )
        if (!row.isValid()) return null
        if (insertMemoryRuntimeDeletion(row) == -1L) {
            return latestMemoryRuntimeDeletion(conversationId)?.takeIf(MemoryRuntimeDeletionRow::isValid)
        }
        putMemoryRuntimeGeneration(
            MemoryRuntimeGenerationRow(conversationId, tombstoneGeneration, tombstoneGeneration),
        )
        revokeMemoryRuntimeOperationsForConversation(conversationId, tombstoneGeneration)
        return row
    }

    @Transaction
    suspend fun completeMemoryRuntimeDeletion(
        row: MemoryRuntimeDeletionRow,
        nativeOwnerGeneration: Long,
        completedAtMs: Long,
    ): Boolean {
        if (!row.isValid() || row.state != "PENDING" || nativeOwnerGeneration <= 0 || completedAtMs < row.requestedAtMs) return false
        val existing = memoryRuntimeDeletion(row.operationId) ?: return false
        if (existing.conversationId != row.conversationId ||
            existing.sourceGeneration != row.sourceGeneration ||
            existing.tombstoneGeneration != row.tombstoneGeneration) return false
        if (existing.state == "COMPLETE") {
            return existing.isValid() && existing.nativeOwnerGeneration == nativeOwnerGeneration
        }
        return markMemoryRuntimeDeletionComplete(
            row.operationId,
            row.conversationId,
            row.sourceGeneration,
            row.tombstoneGeneration,
            nativeOwnerGeneration,
            completedAtMs,
        ) == 1
    }

    @Transaction
    suspend fun beginMemoryRuntimeConversationDeletion(
        conversationId: String,
        requestedAtMs: Long,
    ): MemoryRuntimeDeletionRow? {
        if (!conversationId.matches(Regex("[A-Za-z0-9_-]{1,128}")) || requestedAtMs < 0) return null
        val conversation = conversation(conversationId)
        if (conversation == null || conversation.deletedAt != null) {
            return latestMemoryRuntimeDeletion(conversationId)?.takeIf(MemoryRuntimeDeletionRow::isValid)
        }
        val row = beginMemoryRuntimeDeletion(conversationId, requestedAtMs) ?: return null
        if (row.state == "PENDING") {
            deleteCompletedTurns(conversationId)
            deleteConversation(conversationId, requestedAtMs)
            deleteMessages(conversationId)
        }
        return row
    }

    @Transaction
    suspend fun beginMemoryRuntimeConversationDeletions(
        conversationIds: List<String>,
        requestedAtMs: Long,
    ): List<MemoryRuntimeDeletionRow>? {
        if (conversationIds.size > 128 || conversationIds.distinct().size != conversationIds.size || requestedAtMs < 0) {
            return null
        }
        if (activeConversationIds().toSet() != conversationIds.toSet()) return null
        val rows = ArrayList<MemoryRuntimeDeletionRow>(conversationIds.size)
        for (conversationId in conversationIds) {
            rows += beginMemoryRuntimeConversationDeletion(conversationId, requestedAtMs)
                ?: throw IllegalStateException("Formal Memory source deletion could not be journaled.")
        }
        return rows
    }

    @Transaction
    suspend fun nextMemoryRuntimeSourceGeneration(conversationId: String): Long? {
        val current = memoryRuntimeGeneration(conversationId)?.sourceGeneration ?: 0L
        return if (current == Long.MAX_VALUE) null else current + 1L
    }

    @Query("SELECT conversationId FROM memory_runtime_outbox UNION SELECT conversationId FROM memory_runtime_generations UNION SELECT id FROM conversations")
    suspend fun memoryRuntimeConversationIds(): List<String>

    @Query("UPDATE memory_runtime_outbox SET state = 'REVOKED', leaseToken = NULL, leaseUntilMs = NULL, leaseBootIdentity = NULL, leaseStartedElapsedMs = NULL, leaseUntilElapsedMs = NULL WHERE conversationId = :conversationId AND sourceGeneration < :revokedBeforeGeneration AND state IN ('PENDING','RETRY','CLAIMED')")
    suspend fun revokeMemoryRuntimeOperationsForConversation(conversationId: String, revokedBeforeGeneration: Long): Int

    @Query("SELECT * FROM memory_runtime_outbox WHERE operationId = :operationId")
    suspend fun memoryRuntimeOperation(operationId: String): MemoryRuntimeOutboxRow?

    @Query("SELECT * FROM memory_runtime_outbox WHERE conversationId = :conversationId ORDER BY sourceGeneration, operationId")
    suspend fun memoryRuntimeOperationsForConversation(conversationId: String): List<MemoryRuntimeOutboxRow>

    @Query("SELECT * FROM memory_runtime_outbox WHERE identityDigest = :identityDigest AND state = 'ACKNOWLEDGED' LIMIT 1")
    suspend fun acknowledgedMemoryRuntimeOperationForIdentityDigest(identityDigest: String): MemoryRuntimeOutboxRow?

    @Query("""
        SELECT * FROM memory_runtime_outbox
        WHERE sourceGeneration >= COALESCE((SELECT revokedBeforeGeneration FROM memory_runtime_generations
            WHERE conversationId = memory_runtime_outbox.conversationId), 0)
          AND ((state IN ('PENDING','RETRY') AND nextAttemptAtMs <= :nowMs) OR
               (state = 'CLAIMED' AND (leaseBootIdentity IS NULL OR leaseBootIdentity != :bootIdentity OR
                   leaseUntilElapsedMs IS NULL OR leaseUntilElapsedMs <= :elapsedRealtimeMs)))
        ORDER BY CASE WHEN state = 'CLAIMED' THEN 0 ELSE 1 END,
                 CASE WHEN state = 'CLAIMED' THEN leaseUntilElapsedMs ELSE nextAttemptAtMs END,
                 operationId
        LIMIT :limit
    """)
    suspend fun dueMemoryRuntimeOperations(
        nowMs: Long,
        bootIdentity: String,
        elapsedRealtimeMs: Long,
        limit: Int,
    ): List<MemoryRuntimeOutboxRow>

    @Transaction
    suspend fun enqueueMemoryRuntimeOperation(row: MemoryRuntimeOutboxRow): Boolean {
        if (!row.isValid() || row.state != "PENDING" || row.attempts != 0 || row.leaseToken != null) return false
        val inserted = insertMemoryRuntimeOutbox(row)
        if (inserted != -1L) return true
        return memoryRuntimeOperation(row.operationId) == row
    }

    @Query("""
        UPDATE memory_runtime_outbox
        SET state = 'CLAIMED', attempts = attempts + 1, leaseToken = :leaseToken,
          leaseUntilMs = :leaseUntilMs, leaseBootIdentity = :bootIdentity,
          leaseStartedElapsedMs = :leaseStartedElapsedMs, leaseUntilElapsedMs = :leaseUntilElapsedMs
        WHERE operationId = :operationId AND (
          (state IN ('PENDING','RETRY') AND nextAttemptAtMs <= :nowMs) OR
          (state = 'CLAIMED' AND (leaseBootIdentity IS NULL OR leaseBootIdentity != :bootIdentity OR
            leaseUntilElapsedMs IS NULL OR leaseUntilElapsedMs <= :elapsedRealtimeMs))
        )
          AND sourceGeneration >= COALESCE((SELECT revokedBeforeGeneration FROM memory_runtime_generations WHERE conversationId = memory_runtime_outbox.conversationId), 0)
    """)
    suspend fun claimMemoryRuntimeOperationRow(
        operationId: String,
        nowMs: Long,
        bootIdentity: String,
        elapsedRealtimeMs: Long,
        leaseToken: String,
        leaseUntilMs: Long,
        leaseStartedElapsedMs: Long,
        leaseUntilElapsedMs: Long,
    ): Int

    @Transaction
    suspend fun claimMemoryRuntimeOperation(
        operationId: String,
        nowMs: Long,
        bootIdentity: String,
        elapsedRealtimeMs: Long,
        leaseToken: String,
        leaseUntilMs: Long,
        leaseStartedElapsedMs: Long,
        leaseUntilElapsedMs: Long,
    ): MemoryRuntimeOutboxRow? {
        if (!Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}").matches(operationId) ||
            !Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}").matches(leaseToken) ||
            !Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}").matches(bootIdentity) ||
            nowMs < 0 || elapsedRealtimeMs < 0 || leaseUntilMs <= nowMs ||
            leaseStartedElapsedMs != elapsedRealtimeMs || leaseUntilElapsedMs <= leaseStartedElapsedMs) return null
        val pending = memoryRuntimeOperation(operationId) ?: return null
        val revokedBefore = memoryRuntimeGeneration(pending.conversationId)?.revokedBeforeGeneration ?: 0L
        if (pending.sourceGeneration < revokedBefore) {
            revokeMemoryRuntimeOperationsForConversation(pending.conversationId, revokedBefore)
            return null
        }
        if (claimMemoryRuntimeOperationRow(
                operationId, nowMs, bootIdentity, elapsedRealtimeMs,
                leaseToken, leaseUntilMs, leaseStartedElapsedMs, leaseUntilElapsedMs,
            ) != 1) return null
        return memoryRuntimeOperation(operationId)
    }

    @Transaction
    suspend fun acknowledgeMemoryRuntimeOperation(
        operationId: String,
        leaseToken: String,
        identityDigest: String,
        lineageDigest: String,
        sourceGeneration: Long,
        coreOwnerGeneration: Long,
        contractVersion: Int,
    ): Boolean = acknowledgeMemoryRuntimeOperationRows(
        operationId, leaseToken, identityDigest, lineageDigest, sourceGeneration, coreOwnerGeneration, contractVersion,
    ) == 1

    @Query("""
        UPDATE memory_runtime_outbox SET state = 'RETRY', nextAttemptAtMs = :nextAttemptAtMs,
          leaseToken = NULL, leaseUntilMs = NULL, leaseBootIdentity = NULL,
          leaseStartedElapsedMs = NULL, leaseUntilElapsedMs = NULL
        WHERE operationId = :operationId AND state = 'CLAIMED' AND leaseToken = :leaseToken
          AND sourceGeneration >= COALESCE((SELECT revokedBeforeGeneration FROM memory_runtime_generations WHERE conversationId = memory_runtime_outbox.conversationId), 0)
    """)
    suspend fun retryMemoryRuntimeOperationRow(
        operationId: String,
        leaseToken: String,
        nextAttemptAtMs: Long,
    ): Int

    suspend fun retryMemoryRuntimeOperation(
        operationId: String,
        leaseToken: String,
        nextAttemptAtMs: Long,
    ): Boolean = nextAttemptAtMs >= 0 &&
        retryMemoryRuntimeOperationRow(operationId, leaseToken, nextAttemptAtMs) == 1

    @Query("""
        UPDATE memory_runtime_outbox SET state = 'REVOKED', leaseToken = NULL, leaseUntilMs = NULL,
          leaseBootIdentity = NULL, leaseStartedElapsedMs = NULL, leaseUntilElapsedMs = NULL
        WHERE operationId = :operationId AND state = 'CLAIMED' AND leaseToken = :leaseToken
    """)
    suspend fun revokeMemoryRuntimeOperationRow(operationId: String, leaseToken: String): Int

    suspend fun revokeMemoryRuntimeOperation(operationId: String, leaseToken: String): Boolean =
        revokeMemoryRuntimeOperationRow(operationId, leaseToken) == 1

    @Query("""
        UPDATE memory_runtime_outbox SET state = 'ACKNOWLEDGED', leaseToken = NULL, leaseUntilMs = NULL,
          leaseBootIdentity = NULL, leaseStartedElapsedMs = NULL, leaseUntilElapsedMs = NULL
        WHERE operationId = :operationId AND state = 'CLAIMED' AND leaseToken = :leaseToken
          AND identityDigest = :identityDigest AND lineageDigest = :lineageDigest
          AND sourceGeneration = :sourceGeneration AND coreOwnerGeneration = :coreOwnerGeneration
          AND contractVersion = :contractVersion
          AND sourceGeneration >= COALESCE((SELECT revokedBeforeGeneration FROM memory_runtime_generations WHERE conversationId = memory_runtime_outbox.conversationId), 0)
    """)
    suspend fun acknowledgeMemoryRuntimeOperationRows(
        operationId: String,
        leaseToken: String,
        identityDigest: String,
        lineageDigest: String,
        sourceGeneration: Long,
        coreOwnerGeneration: Long,
        contractVersion: Int,
    ): Int

    @Query("""
        UPDATE memory_runtime_outbox SET state = 'REVOKED', leaseToken = NULL, leaseUntilMs = NULL,
          leaseBootIdentity = NULL, leaseStartedElapsedMs = NULL, leaseUntilElapsedMs = NULL
        WHERE ownerBinding = :ownerBinding AND sourceGeneration < :revokedBeforeGeneration
          AND state IN ('PENDING','RETRY','CLAIMED')
    """)
    suspend fun revokeMemoryRuntimeOperations(ownerBinding: String, revokedBeforeGeneration: Long): Int
    @Query("SELECT id FROM conversations WHERE deletedAt IS NULL") suspend fun activeConversationIds(): List<String>
    @Query("SELECT * FROM conversations WHERE deletedAt IS NULL ORDER BY updatedAt DESC") suspend fun conversations(): List<ConversationRow>
    @Query("SELECT * FROM conversations WHERE deletedAt IS NULL ORDER BY updatedAt DESC LIMIT 1") suspend fun latestConversation(): ConversationRow?
    @Query("SELECT * FROM conversations WHERE id = :id AND deletedAt IS NULL") suspend fun conversation(id: String): ConversationRow?
    @Query("SELECT * FROM conversations WHERE id = :id") suspend fun conversationIncludingDeleted(id: String): ConversationRow?
    @Query("SELECT * FROM messages WHERE conversationId = :id ORDER BY createdAt, id") suspend fun messages(id: String): List<MessageRow>
    @Query("SELECT * FROM messages WHERE id = :id") suspend fun message(id: String): MessageRow?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putConversation(row: ConversationRow)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putSyntheticMemoryGeneration(row: SyntheticMemoryGenerationRow)
    @Query("SELECT generation FROM synthetic_memory_generations WHERE conversationId = :conversationId")
    suspend fun syntheticMemoryGeneration(conversationId: String): Long?
    @Transaction
    suspend fun advanceSyntheticMemoryGeneration(conversationId: String): Long {
        val current = syntheticMemoryGeneration(conversationId) ?: 0L
        check(current < Long.MAX_VALUE) { "Synthetic Memory generation exhausted" }
        val next = current + 1L
        putSyntheticMemoryGeneration(SyntheticMemoryGenerationRow(conversationId, next))
        return next
    }
    @Transaction
    suspend fun createConversation(row: ConversationRow) {
        if (row.id.startsWith("synthetic-chat-")) {
            check(!syntheticDeletionExists(row.id)) { "Synthetic conversation is deleted" }
        }
        putConversation(row)
    }
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putMessage(row: MessageRow)
    @Query("UPDATE messages SET status = :status WHERE id = :messageId AND conversationId = :conversationId AND status = 'PENDING'")
    suspend fun transitionPendingMessage(messageId: String, conversationId: String, status: String): Int
    @Query("SELECT status FROM messages WHERE id = :messageId AND conversationId = :conversationId")
    suspend fun messageStatus(messageId: String, conversationId: String): String?
    @Transaction
    suspend fun putMessageIfConversationIsActive(row: MessageRow) {
        val conversation = conversation(row.conversationId)
            ?: throw IllegalArgumentException("Conversation does not exist")
        val existing = message(row.id)
        require(existing == null || existing.conversationId == row.conversationId) { "Message belongs to another conversation" }
        // Upserting Chat content must not erase a pending or compacted synthetic receipt.
        val preserved = if (existing?.syntheticMemoryAssistantId != null) row.copy(
            syntheticMemoryAssistantId = existing.syntheticMemoryAssistantId,
            syntheticMemoryState = existing.syntheticMemoryState,
            syntheticMemoryAttempts = existing.syntheticMemoryAttempts,
            syntheticMemoryNextAttemptAtMs = existing.syntheticMemoryNextAttemptAtMs,
            syntheticMemorySourceGeneration = existing.syntheticMemorySourceGeneration,
            syntheticMemoryContractVersion = existing.syntheticMemoryContractVersion,
        ) else row
        putMessage(preserved)
        putConversation(conversation.copy(updatedAt = maxOf(conversation.updatedAt, row.createdAt)))
    }
    @Transaction
    suspend fun createConversationWithFirstMessage(conversation: ConversationRow, message: MessageRow) {
        require(conversation.id == message.conversationId)
        require(message.role == MessageRole.USER.name && message.status == "PENDING")
        check(message(message.id)?.syntheticMemoryAssistantId == null) { "Message identity already has a synthetic receipt" }
        if (conversation.id.startsWith("synthetic-chat-")) {
            check(!syntheticDeletionExists(conversation.id)) { "Synthetic conversation is deleted" }
        }
        putConversation(conversation)
        putMessage(message)
    }
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCompletedTurn(row: CompletedTurnOutboxRow)
    @Query("SELECT COUNT(*) FROM completed_turn_outbox WHERE state IN ('PENDING', 'IN_FLIGHT')")
    suspend fun activeSyntheticOutboxCount(): Int
    @Query("UPDATE messages SET syntheticMemoryAssistantId = :assistantId, syntheticMemoryState = 'PENDING', syntheticMemorySourceGeneration = :sourceGeneration, syntheticMemoryContractVersion = :contractVersion WHERE id = :userId AND conversationId = :conversationId AND role = 'USER' AND status = 'COMPLETED' AND syntheticMemoryAssistantId IS NULL")
    suspend fun markSyntheticMemoryPending(userId: String, conversationId: String, assistantId: String, sourceGeneration: Long, contractVersion: Int): Int
    @Query("UPDATE messages SET syntheticMemoryState = :state, syntheticMemoryAttempts = :attempts, syntheticMemoryNextAttemptAtMs = :nextAttemptAtMs WHERE id = :userId AND conversationId = :conversationId AND syntheticMemoryAssistantId = :assistantId AND syntheticMemorySourceGeneration = :sourceGeneration AND syntheticMemoryContractVersion = :contractVersion AND syntheticMemoryState = 'PENDING'")
    suspend fun finishSyntheticMemoryMarker(userId: String, conversationId: String, assistantId: String, sourceGeneration: Long, contractVersion: Int, state: String, attempts: Int, nextAttemptAtMs: Long): Int
    @Query("UPDATE messages SET syntheticMemoryState = 'REJECTED', syntheticMemoryAttempts = (SELECT attempts FROM completed_turn_outbox WHERE userMessageId = messages.id), syntheticMemoryNextAttemptAtMs = :now WHERE syntheticMemoryState = 'PENDING' AND EXISTS (SELECT 1 FROM completed_turn_outbox o WHERE o.userMessageId = messages.id AND o.conversationId = messages.conversationId AND o.assistantMessageId = messages.syntheticMemoryAssistantId AND o.sourceGeneration = messages.syntheticMemorySourceGeneration AND o.contractVersion = messages.syntheticMemoryContractVersion AND o.attempts >= 5 AND (o.state = 'PENDING' OR (o.state = 'IN_FLIGHT' AND o.leaseUntilMs <= :now)))")
    suspend fun rejectExhaustedSyntheticMarkers(now: Long)
    // Only remove duplicate terminal rows when the message retains every outbox field.
    // Rows with missing/mismatched evidence are deliberately kept, not repaired or discarded.
    @Query("SELECT COUNT(*) FROM completed_turn_outbox o JOIN messages m ON m.id = o.userMessageId WHERE o.state IN ('COMPLETED', 'REJECTED') AND o.conversationId = m.conversationId AND o.assistantMessageId = m.syntheticMemoryAssistantId AND o.sourceGeneration = m.syntheticMemorySourceGeneration AND o.contractVersion = m.syntheticMemoryContractVersion AND o.state = m.syntheticMemoryState AND o.attempts = m.syntheticMemoryAttempts AND o.nextAttemptAtMs = m.syntheticMemoryNextAttemptAtMs AND o.leaseToken IS NULL AND o.leaseUntilMs IS NULL")
    suspend fun recoverableSyntheticTerminalOutboxCount(): Int
    @Query("DELETE FROM completed_turn_outbox WHERE userMessageId IN (SELECT o.userMessageId FROM completed_turn_outbox o JOIN messages m ON m.id = o.userMessageId WHERE o.state IN ('COMPLETED', 'REJECTED') AND o.conversationId = m.conversationId AND o.assistantMessageId = m.syntheticMemoryAssistantId AND o.sourceGeneration = m.syntheticMemorySourceGeneration AND o.contractVersion = m.syntheticMemoryContractVersion AND o.state = m.syntheticMemoryState AND o.attempts = m.syntheticMemoryAttempts AND o.nextAttemptAtMs = m.syntheticMemoryNextAttemptAtMs AND o.leaseToken IS NULL AND o.leaseUntilMs IS NULL ORDER BY o.nextAttemptAtMs DESC, o.userMessageId DESC LIMIT -1 OFFSET 64)")
    suspend fun compactRecoverableSyntheticTerminals(): Int
    @Query("SELECT m.id AS userMessageId, m.conversationId AS conversationId, m.syntheticMemoryAssistantId AS assistantMessageId, COALESCE(m.syntheticMemorySourceGeneration, 0) AS sourceGeneration, COALESCE(m.syntheticMemoryContractVersion, 0) AS contractVersion, 'PENDING' AS state, 0 AS attempts, 0 AS nextAttemptAtMs, NULL AS leaseToken, NULL AS leaseUntilMs FROM messages m JOIN conversations c ON c.id = m.conversationId WHERE m.role = 'USER' AND m.status = 'COMPLETED' AND m.syntheticMemoryState = 'PENDING' AND m.syntheticMemoryAssistantId IS NOT NULL AND c.deletedAt IS NULL AND NOT EXISTS (SELECT 1 FROM completed_turn_outbox o WHERE o.userMessageId = m.id) ORDER BY m.createdAt, m.id LIMIT :limit")
    suspend fun deferredSyntheticCompletions(limit: Int): List<CompletedTurnOutboxRow>
    @Transaction
    suspend fun refillSyntheticOutbox(): Int {
        val slots = (64 - activeSyntheticOutboxCount()).coerceAtLeast(0)
        if (slots == 0) return 0
        val deferred = deferredSyntheticCompletions(slots)
        deferred.forEach { insertCompletedTurn(it) }
        return deferred.size
    }
    @Query("SELECT * FROM completed_turn_outbox WHERE state = 'PENDING' ORDER BY userMessageId LIMIT 64")
    suspend fun pendingCompletedTurns(): List<CompletedTurnOutboxRow>
    @Query("UPDATE completed_turn_outbox SET state = 'REJECTED', nextAttemptAtMs = :now, leaseToken = NULL, leaseUntilMs = NULL WHERE attempts >= 5 AND (state = 'PENDING' OR (state = 'IN_FLIGHT' AND leaseUntilMs <= :now))")
    suspend fun rejectExhaustedCompletedTurns(now: Long)
    @Query("SELECT * FROM completed_turn_outbox WHERE attempts < 5 AND ((state = 'PENDING' AND nextAttemptAtMs <= :now) OR (state = 'IN_FLIGHT' AND leaseUntilMs <= :now)) ORDER BY userMessageId LIMIT 1")
    suspend fun nextClaimableCompletedTurn(now: Long): CompletedTurnOutboxRow?
    @Query("UPDATE completed_turn_outbox SET state = 'IN_FLIGHT', leaseToken = :token, leaseUntilMs = :until, attempts = attempts + 1 WHERE userMessageId = :id AND sourceGeneration = :sourceGeneration AND contractVersion = :contractVersion AND ((state = 'PENDING' AND nextAttemptAtMs <= :now) OR (state = 'IN_FLIGHT' AND leaseUntilMs <= :now))")
    suspend fun claimCompletedTurnRow(id: String, token: String, now: Long, until: Long, sourceGeneration: Long, contractVersion: Int): Int
    @Transaction
    suspend fun claimCompletedTurn(token: String, now: Long, until: Long): CompletedTurnOutboxRow? {
        require(token.isNotBlank() && until > now)
        rejectExhaustedSyntheticMarkers(now)
        rejectExhaustedCompletedTurns(now)
        compactRecoverableSyntheticTerminals()
        refillSyntheticOutbox()
        val next = nextClaimableCompletedTurn(now) ?: return null
        if (claimCompletedTurnRow(
                next.userMessageId,
                token,
                now,
                until,
                next.sourceGeneration,
                next.contractVersion,
            ) != 1) return null
        return next.copy(state = "IN_FLIGHT", attempts = next.attempts + 1, leaseToken = token, leaseUntilMs = until)
    }
    @Query("SELECT * FROM completed_turn_outbox WHERE userMessageId = :id")
    suspend fun completedTurn(id: String): CompletedTurnOutboxRow?
    @Query("UPDATE completed_turn_outbox SET state = :state, nextAttemptAtMs = :nextAttemptAtMs, leaseToken = NULL, leaseUntilMs = NULL WHERE userMessageId = :id AND sourceGeneration = :sourceGeneration AND contractVersion = :contractVersion AND state = 'IN_FLIGHT' AND leaseToken = :token AND attempts = :attempt AND leaseUntilMs > :now")
    suspend fun finishCompletedTurnRow(id: String, token: String, attempt: Int, now: Long, state: String, nextAttemptAtMs: Long, sourceGeneration: Long, contractVersion: Int): Int
    @Transaction
    suspend fun finishCompletedTurn(id: String, token: String, attempt: Int, now: Long, outcome: CompletedTurnOutcome): Boolean {
        val row = completedTurn(id) ?: return false
        val retry = outcome == CompletedTurnOutcome.RETRY && row.attempts < 5
        val state = when {
            retry -> "PENDING"
            outcome == CompletedTurnOutcome.SUCCESS -> "COMPLETED"
            else -> "REJECTED"
        }
        val delay = if (retry) 1_000L shl (row.attempts - 1).coerceIn(0, 4) else 0L
        val next = if (now > Long.MAX_VALUE - delay) Long.MAX_VALUE else now + delay
        val updated = finishCompletedTurnRow(
            id,
            token,
            attempt,
            now,
            state,
            next,
            row.sourceGeneration,
            row.contractVersion,
        ) == 1
        if (updated && state != "PENDING") {
            finishSyntheticMemoryMarker(
                id,
                row.conversationId,
                row.assistantMessageId,
                row.sourceGeneration,
                row.contractVersion,
                state,
                row.attempts,
                next,
            )
            compactRecoverableSyntheticTerminals()
        }
        return updated
    }
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMemoryContextDispatchAuthorization(row: MemoryContextDispatchAuthorizationRow): Long
    @Query("SELECT * FROM memory_context_dispatch_authorizations WHERE sendId = :sendId AND memoryId = :memoryId")
    suspend fun memoryContextDispatchAuthorization(sendId: String, memoryId: String): MemoryContextDispatchAuthorizationRow?
    @Query("UPDATE memory_context_dispatch_authorizations SET state = 'ABANDONED' WHERE state = 'AUTHORIZED' AND processSessionId != :currentSessionId")
    suspend fun abandonPriorSessionMemoryDispatchAuthorizations(currentSessionId: String): Int
    @Query("DELETE FROM memory_context_dispatch_authorizations WHERE state IN ('DISPATCHED', 'ABANDONED') AND (createdAtMs < :cutoffMs OR sendId NOT IN (SELECT sendId FROM memory_context_dispatch_authorizations WHERE state IN ('DISPATCHED', 'ABANDONED') ORDER BY createdAtMs DESC LIMIT 128))")
    suspend fun compactTerminalMemoryDispatchAuthorizations(cutoffMs: Long): Int
    @Query("SELECT COUNT(*) FROM memory_context_dispatch_authorizations WHERE state = 'AUTHORIZED' AND processSessionId = :currentSessionId")
    suspend fun activeMemoryDispatchAuthorizationCount(currentSessionId: String): Int
    @Query("UPDATE memory_context_dispatch_authorizations SET state = 'DISPATCHED', dispatchedAtMs = :atMs WHERE sendId = :sendId AND memoryId = :memoryId AND operationId = :operationId AND processSessionId = :sessionId AND identityDigest = :identityDigest AND lineageDigest = :lineageDigest AND state = 'AUTHORIZED'")
    suspend fun consumeMemoryContextDispatchAuthorization(
        sendId: String, memoryId: String, operationId: String, sessionId: String,
        identityDigest: String, lineageDigest: String, atMs: Long,
    ): Int
    @Query("UPDATE memory_context_dispatch_authorizations SET state = 'ABANDONED' WHERE sendId = :sendId AND memoryId = :memoryId AND processSessionId = :sessionId AND state = 'AUTHORIZED'")
    suspend fun cancelMemoryContextDispatchAuthorization(sendId: String, memoryId: String, sessionId: String): Int
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSyntheticMemoryItemDeletion(row: SyntheticMemoryItemDeletionRow): Long
    @Query("SELECT * FROM synthetic_memory_item_deletions WHERE memoryId = :memoryId")
    suspend fun syntheticMemoryItemDeletion(memoryId: String): SyntheticMemoryItemDeletionRow?
    @Query("SELECT EXISTS(SELECT 1 FROM synthetic_memory_item_deletions WHERE memoryId = :memoryId)")
    suspend fun syntheticMemoryItemDeletionExists(memoryId: String): Boolean
    @Query("SELECT EXISTS(SELECT 1 FROM synthetic_memory_item_deletions WHERE state != 'COMPLETE')")
    suspend fun hasUnresolvedSyntheticMemoryItemDeletion(): Boolean
    @Query("SELECT * FROM synthetic_memory_item_deletions WHERE state = 'PENDING' ORDER BY requestedAtMs, memoryId LIMIT 64")
    suspend fun pendingSyntheticMemoryItemDeletions(): List<SyntheticMemoryItemDeletionRow>
    @Query("UPDATE synthetic_memory_item_deletions SET state = 'COMPLETE', completedAtMs = :completedAtMs WHERE memoryId = :memoryId AND operationId = :operationId AND state = 'PENDING'")
    suspend fun completeSyntheticMemoryItemDeletionRow(memoryId: String, operationId: String, completedAtMs: Long): Int
    @Transaction
    suspend fun beginSyntheticMemoryItemDeletion(row: SyntheticMemoryItemDeletionRow): SyntheticMemoryItemDeletionRow {
        require(row.memoryId.matches(Regex("mem-[0-9a-f]{64}")))
        require(row.sourceConversationId.startsWith("synthetic-chat-") && row.operationId.matches(Regex("core-p7-dev-[0-9a-f]{64}")))
        val prior = syntheticMemoryItemDeletion(row.memoryId)
        if (prior != null) {
            check(prior.sourceConversationId == row.sourceConversationId && prior.operationId == row.operationId) {
                "Synthetic Memory item deletion identity conflict"
            }
            return prior
        }
        check(insertSyntheticMemoryItemDeletion(row) >= 0L) { "Synthetic Memory item deletion insert failed" }
        return checkNotNull(syntheticMemoryItemDeletion(row.memoryId))
    }
    @Transaction
    suspend fun completeSyntheticMemoryItemDeletion(memoryId: String, operationId: String, completedAtMs: Long): Boolean {
        if (completeSyntheticMemoryItemDeletionRow(memoryId, operationId, completedAtMs) == 1) return true
        val prior = syntheticMemoryItemDeletion(memoryId)
        return prior?.state == "COMPLETE" && prior.operationId == operationId
    }
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSyntheticDeletion(row: SyntheticMemoryDeletionRow): Long
    @Query("SELECT EXISTS(SELECT 1 FROM synthetic_memory_deletions WHERE conversationId = :conversationId)")
    suspend fun syntheticDeletionExists(conversationId: String): Boolean
    @Query("SELECT * FROM synthetic_memory_deletions WHERE conversationId = :conversationId")
    suspend fun syntheticDeletion(conversationId: String): SyntheticMemoryDeletionRow?
    @Query("UPDATE synthetic_memory_deletions SET operationId = :operationId WHERE conversationId = :conversationId AND operationId IS NULL")
    suspend fun setSyntheticDeletionOperationId(conversationId: String, operationId: String): Int
    @Query("SELECT * FROM synthetic_memory_deletions WHERE state = 'PENDING' ORDER BY requestedAt, conversationId LIMIT 64")
    suspend fun pendingSyntheticDeletions(): List<SyntheticMemoryDeletionRow>
    @Query("SELECT EXISTS(SELECT 1 FROM synthetic_memory_deletions WHERE state != 'COMPLETE')")
    suspend fun hasUnresolvedSyntheticDeletion(): Boolean
    @Query("UPDATE synthetic_memory_deletions SET state = 'COMPLETE' WHERE conversationId = :conversationId AND operationId = :operationId AND state = 'PENDING'")
    suspend fun completeSyntheticDeletionRow(conversationId: String, operationId: String): Int
    @Transaction
    suspend fun completeSyntheticDeletion(conversationId: String, operationId: String): Boolean {
        if (completeSyntheticDeletionRow(conversationId, operationId) == 1) return true
        val row = syntheticDeletion(conversationId)
        return row?.state == "COMPLETE" && row.operationId == operationId
    }
    @Transaction
    suspend fun prepareSyntheticDeletion(conversationId: String): SyntheticMemoryDeletionRow? {
        var row = syntheticDeletion(conversationId) ?: return null
        val expected = syntheticDeletionOperationId(conversationId, row.sourceGeneration, row.tombstoneGeneration)
        if (row.operationId == null) {
            setSyntheticDeletionOperationId(conversationId, expected)
            row = syntheticDeletion(conversationId) ?: return null
        }
        check(row.operationId == expected) { "Synthetic deletion identity mismatch" }
        return row
    }
    @Transaction
    suspend fun beginSyntheticDeletion(conversationId: String, at: Long) {
        require(conversationId.startsWith("synthetic-chat-") && conversationId.length <= 96 && conversationId.all { (it in 'a'..'z') || (it in 'A'..'Z') || (it in '0'..'9') || it == '-' })
        val prior = syntheticDeletion(conversationId)
        if (prior == null) {
            val sourceGeneration = syntheticMemoryGeneration(conversationId) ?: 0L
            val tombstoneGeneration = advanceSyntheticMemoryGeneration(conversationId)
            val operationId = syntheticDeletionOperationId(conversationId, sourceGeneration, tombstoneGeneration)
            check(insertSyntheticDeletion(
                SyntheticMemoryDeletionRow(
                    conversationId = conversationId,
                    requestedAt = at,
                    sourceGeneration = sourceGeneration,
                    tombstoneGeneration = tombstoneGeneration,
                    operationId = operationId,
                ),
            ) >= 0)
        } else {
            val expected = syntheticDeletionOperationId(conversationId, prior.sourceGeneration, prior.tombstoneGeneration)
            check(prior.operationId == null || prior.operationId == expected) { "Synthetic deletion identity mismatch" }
            if (prior.operationId == null) setSyntheticDeletionOperationId(conversationId, expected)
        }
        deleteConversationAndMessages(conversationId, at)
    }
    @Query("DELETE FROM completed_turn_outbox WHERE conversationId = :conversationId")
    suspend fun deleteCompletedTurns(conversationId: String)
    @Query("DELETE FROM completed_turn_outbox")
    suspend fun deleteAllCompletedTurns()
    @Transaction
    suspend fun completePendingTurn(
        userMessageId: String,
        assistant: MessageRow,
        recordCompletion: Boolean = false,
        memoryRuntimeOperation: MemoryRuntimeOutboxRow? = null,
    ) {
        val conversation = conversation(assistant.conversationId)
            ?: throw IllegalArgumentException("Conversation does not exist")
        val userMessage = messages(assistant.conversationId).firstOrNull { it.id == userMessageId }
            ?: throw IllegalArgumentException("Pending user message does not exist")
        require(userMessage.role == MessageRole.USER.name && userMessage.status == "PENDING") {
            "Only a pending user message can be completed"
        }
        require(assistant.role == MessageRole.ASSISTANT.name && assistant.status == "COMPLETED")
        require(assistant.id != userMessageId)
        check(message(assistant.id)?.syntheticMemoryAssistantId == null) { "Message identity already has a synthetic receipt" }
        putMessage(assistant)
        check(transitionPendingMessage(userMessageId, assistant.conversationId, "COMPLETED") == 1) {
            "Pending message state changed before completion"
        }
        putConversation(conversation.copy(updatedAt = maxOf(conversation.updatedAt, assistant.createdAt)))
        if (recordCompletion) {
            check(assistant.conversationId.startsWith("synthetic-")) { "Synthetic completion requires a synthetic conversation" }
            check(completedTurn(userMessageId) == null) { "Synthetic completion already exists" }
            val sourceGeneration = advanceSyntheticMemoryGeneration(assistant.conversationId)
            check(markSyntheticMemoryPending(
                userMessageId,
                assistant.conversationId,
                assistant.id,
                sourceGeneration,
                SYNTHETIC_MEMORY_EXTRACTION_CONTRACT_VERSION,
            ) == 1) {
                "Synthetic completion identity unavailable"
            }
            refillSyntheticOutbox()
        }
        memoryRuntimeOperation?.let { row ->
            check(row.matchesCompletedTurn(
                CompletedTurnIdentity(assistant.conversationId, userMessageId, assistant.id),
                row.sourceGeneration,
            )) { "Memory runtime identity does not match the completed Chat turn" }
            val previous = memoryRuntimeGeneration(assistant.conversationId)
            val nextGeneration = previous?.sourceGeneration?.let { current ->
                check(current < Long.MAX_VALUE) { "Memory runtime source generation exhausted" }
                current + 1L
            } ?: 1L
            check(row.sourceGeneration == nextGeneration) { "Memory runtime source generation changed" }
            putMemoryRuntimeGeneration(
                MemoryRuntimeGenerationRow(
                    assistant.conversationId,
                    nextGeneration,
                    previous?.revokedBeforeGeneration ?: 0L,
                ),
            )
            val inserted = insertMemoryRuntimeOutbox(row)
            check(inserted != -1L || memoryRuntimeOperation(row.operationId) == row) {
                "Memory runtime operation identity conflict"
            }
        }
    }
    @Query("UPDATE conversations SET deletedAt = :at, updatedAt = :at WHERE id = :id") suspend fun deleteConversation(id: String, at: Long)
    @Query("DELETE FROM conversations") suspend fun deleteAllConversations()
    @Query("DELETE FROM messages WHERE conversationId = :id") suspend fun deleteMessages(id: String)
    @Query("DELETE FROM messages") suspend fun deleteAllMessages()
    suspend fun advanceMemoryRuntimeDeletionFence(conversationId: String) {
        val previous = memoryRuntimeGeneration(conversationId)
        val current = previous?.sourceGeneration ?: 0L
        check(current < Long.MAX_VALUE) { "Memory runtime source generation exhausted" }
        val tombstone = current + 1L
        putMemoryRuntimeGeneration(MemoryRuntimeGenerationRow(conversationId, tombstone, tombstone))
        revokeMemoryRuntimeOperationsForConversation(conversationId, tombstone)
    }
    @Transaction suspend fun deleteConversationAndMessages(id: String, at: Long) {
        advanceMemoryRuntimeDeletionFence(id)
        deleteCompletedTurns(id)
        deleteConversation(id, at)
        deleteMessages(id)
    }
    @Transaction suspend fun deleteAllHistory() {
        memoryRuntimeConversationIds().forEach { advanceMemoryRuntimeDeletionFence(it) }
        deleteAllCompletedTurns()
        deleteAllMessages()
        deleteAllConversations()
    }
    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE conversationId = :id AND syntheticMemoryAssistantId IS NOT NULL UNION ALL SELECT 1 FROM completed_turn_outbox WHERE conversationId = :id)")
    suspend fun hasSyntheticMemoryWork(id: String): Boolean
    @Transaction suspend fun deleteHistoryWithSyntheticFence(id: String, at: Long, syntheticOptIn: Boolean) {
        if (id.startsWith("synthetic-chat-") && (syntheticOptIn || hasSyntheticMemoryWork(id))) {
            beginSyntheticDeletion(id, at)
        } else {
            deleteConversationAndMessages(id, at)
        }
    }
    @Transaction suspend fun deleteAllHistoryWithSyntheticFences(at: Long, syntheticOptIn: Boolean) {
        conversations().filter { it.id.startsWith("synthetic-chat-") }
            .forEach { if (syntheticOptIn || hasSyntheticMemoryWork(it.id)) beginSyntheticDeletion(it.id, at) }
        deleteAllHistory()
    }
}

@Database(entities = [ConversationRow::class, MessageRow::class, CompletedTurnOutboxRow::class, MemoryRuntimeOutboxRow::class, MemoryRuntimeGenerationRow::class, MemoryRuntimeDeletionRow::class, SyntheticMemoryGenerationRow::class, SyntheticMemoryDeletionRow::class, MemoryContextDispatchAuthorizationRow::class, SyntheticMemoryItemDeletionRow::class, UsageWindowRow::class, UsageReservationRow::class, UsageSettingsRow::class, ModelUsageLedgerRow::class], version = 15, exportSchema = true)
abstract class SereaHistoryDatabase : RoomDatabase() {
    abstract fun historyDao(): HistoryDao
    abstract fun usageDao(): UsageDao

    companion object {
        @Volatile private var instance: SereaHistoryDatabase? = null
        fun open(context: Context): SereaHistoryDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, SereaHistoryDatabase::class.java, "serea-history.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15)
                .build().also { instance = it }
        }

        internal val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS usage_windows (windowKey TEXT NOT NULL, requests INTEGER NOT NULL, inputTokens INTEGER NOT NULL, outputTokens INTEGER NOT NULL, PRIMARY KEY(windowKey))")
                database.execSQL("CREATE TABLE IF NOT EXISTS usage_reservations (requestId TEXT NOT NULL, dayKey TEXT NOT NULL, monthKey TEXT NOT NULL, inputTokens INTEGER NOT NULL, outputTokens INTEGER NOT NULL, state TEXT NOT NULL, PRIMARY KEY(requestId))")
                database.execSQL("CREATE TABLE IF NOT EXISTS usage_settings (id INTEGER NOT NULL, dailyRequests INTEGER NOT NULL, dailyTokens INTEGER NOT NULL, monthlyRequests INTEGER NOT NULL, monthlyTokens INTEGER NOT NULL, lastObservedAt INTEGER NOT NULL, PRIMARY KEY(id))")
            }
        }
        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE messages ADD COLUMN origin TEXT NOT NULL DEFAULT 'UNKNOWN'")
            }
        }
        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS model_usage_ledger (requestId TEXT NOT NULL, modelId TEXT NOT NULL, providerId TEXT NOT NULL, createdAt INTEGER NOT NULL, dayKey TEXT NOT NULL, monthKey TEXT NOT NULL, estimatedInputTokens INTEGER NOT NULL, reservedOutputTokens INTEGER NOT NULL, providerInputTokens INTEGER, providerOutputTokens INTEGER, usageStatus TEXT NOT NULL, costStatus TEXT NOT NULL, estimatedCost TEXT, currency TEXT, pricingSource TEXT, pricingVerifiedAt TEXT, inputPricePerMillion TEXT, outputPricePerMillion TEXT, pricingEffectiveAt TEXT, pricingRevision TEXT, reservationState TEXT NOT NULL, settledAt INTEGER, uncertainOutcomeReason TEXT, modelAttributionStatus TEXT NOT NULL, PRIMARY KEY(requestId), FOREIGN KEY(requestId) REFERENCES usage_reservations(requestId) ON UPDATE NO ACTION ON DELETE CASCADE)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_model_usage_ledger_dayKey_providerId_modelId ON model_usage_ledger(dayKey, providerId, modelId)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_model_usage_ledger_monthKey_providerId_modelId ON model_usage_ledger(monthKey, providerId, modelId)")
                database.execSQL("INSERT INTO model_usage_ledger (requestId, modelId, providerId, createdAt, dayKey, monthKey, estimatedInputTokens, reservedOutputTokens, providerInputTokens, providerOutputTokens, usageStatus, costStatus, estimatedCost, currency, pricingSource, pricingVerifiedAt, inputPricePerMillion, outputPricePerMillion, pricingEffectiveAt, pricingRevision, reservationState, settledAt, uncertainOutcomeReason, modelAttributionStatus) SELECT requestId, 'UNKNOWN', 'UNKNOWN', 0, dayKey, monthKey, CASE WHEN state = 'SETTLED' THEN 0 ELSE inputTokens END, CASE WHEN state = 'SETTLED' THEN 0 ELSE outputTokens END, CASE WHEN state = 'SETTLED' THEN inputTokens ELSE NULL END, CASE WHEN state = 'SETTLED' THEN outputTokens ELSE NULL END, state, 'UNKNOWN', NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, state, NULL, CASE WHEN state IN ('OUTCOME_UNKNOWN', 'USAGE_UNKNOWN') THEN 'Migrated pre-ledger uncertain reservation.' ELSE NULL END, 'UNKNOWN' FROM usage_reservations")
            }
        }
        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE messages ADD COLUMN syntheticMemoryAssistantId TEXT")
                database.execSQL("ALTER TABLE messages ADD COLUMN syntheticMemoryState TEXT")
                database.execSQL("ALTER TABLE messages ADD COLUMN syntheticMemoryAttempts INTEGER")
                database.execSQL("ALTER TABLE messages ADD COLUMN syntheticMemoryNextAttemptAtMs INTEGER")
                database.execSQL("CREATE TABLE IF NOT EXISTS completed_turn_outbox (userMessageId TEXT NOT NULL, conversationId TEXT NOT NULL, assistantMessageId TEXT NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL, nextAttemptAtMs INTEGER NOT NULL, leaseToken TEXT, leaseUntilMs INTEGER, PRIMARY KEY(userMessageId))")
                database.execSQL("CREATE TABLE IF NOT EXISTS synthetic_memory_deletions (conversationId TEXT NOT NULL, requestedAt INTEGER NOT NULL, state TEXT NOT NULL, PRIMARY KEY(conversationId))")
            }
        }
        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN syntheticMemorySourceGeneration INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN syntheticMemoryContractVersion INTEGER")
                db.execSQL("ALTER TABLE completed_turn_outbox ADD COLUMN sourceGeneration INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE completed_turn_outbox ADD COLUMN contractVersion INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE TABLE IF NOT EXISTS synthetic_memory_generations (conversationId TEXT NOT NULL, generation INTEGER NOT NULL, PRIMARY KEY(conversationId))")
            }
        }
        internal val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE synthetic_memory_deletions ADD COLUMN sourceGeneration INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE synthetic_memory_deletions ADD COLUMN tombstoneGeneration INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE synthetic_memory_deletions ADD COLUMN operationId TEXT")
                val conversations = mutableListOf<String>()
                database.query("SELECT conversationId FROM synthetic_memory_deletions ORDER BY conversationId").use { cursor ->
                    while (cursor.moveToNext()) conversations += cursor.getString(0)
                }
                for (conversationId in conversations) {
                    val sourceGeneration = database.query(
                        "SELECT generation FROM synthetic_memory_generations WHERE conversationId = ?",
                        arrayOf(conversationId),
                    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }
                    check(sourceGeneration >= 0 && sourceGeneration < Long.MAX_VALUE) {
                        "Synthetic Memory generation exhausted during deletion migration"
                    }
                    val tombstoneGeneration = sourceGeneration + 1L
                    val operationId = syntheticDeletionOperationId(conversationId, sourceGeneration, tombstoneGeneration)
                    database.execSQL(
                        "INSERT OR REPLACE INTO synthetic_memory_generations (conversationId, generation) VALUES (?, ?)",
                        arrayOf<Any>(conversationId, tombstoneGeneration),
                    )
                    database.execSQL(
                        "UPDATE synthetic_memory_deletions SET sourceGeneration = ?, tombstoneGeneration = ?, operationId = ? WHERE conversationId = ?",
                        arrayOf<Any>(sourceGeneration, tombstoneGeneration, operationId, conversationId),
                    )
                }
                database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_synthetic_memory_deletions_operationId ON synthetic_memory_deletions(operationId)")
            }
        }
        internal val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS memory_context_dispatch_authorizations (sendId TEXT NOT NULL, memoryId TEXT NOT NULL, operationId TEXT NOT NULL, sourceConversationId TEXT NOT NULL, targetConversationId TEXT NOT NULL, sourceGeneration INTEGER NOT NULL, contractVersion INTEGER NOT NULL, identityDigest TEXT NOT NULL, lineageDigest TEXT NOT NULL, processSessionId TEXT NOT NULL, createdAtMs INTEGER NOT NULL, state TEXT NOT NULL, dispatchedAtMs INTEGER, PRIMARY KEY(sendId, memoryId))")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_memory_context_dispatch_authorizations_state_createdAtMs ON memory_context_dispatch_authorizations(state, createdAtMs)")
            }
        }
        internal val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS synthetic_memory_item_deletions (memoryId TEXT NOT NULL, sourceConversationId TEXT NOT NULL, operationId TEXT NOT NULL, requestedAtMs INTEGER NOT NULL, state TEXT NOT NULL, completedAtMs INTEGER, PRIMARY KEY(memoryId))")
            }
        }
        internal val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS memory_runtime_outbox (operationId TEXT NOT NULL, ownerBinding TEXT NOT NULL, conversationId TEXT NOT NULL, userMessageId TEXT NOT NULL, assistantMessageId TEXT NOT NULL, sourceGeneration INTEGER NOT NULL, contractVersion INTEGER NOT NULL, identityDigest TEXT NOT NULL, lineageDigest TEXT NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL, nextAttemptAtMs INTEGER NOT NULL, leaseToken TEXT, leaseUntilMs INTEGER, PRIMARY KEY(operationId))")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_memory_runtime_outbox_state_nextAttemptAtMs ON memory_runtime_outbox(state, nextAttemptAtMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_memory_runtime_outbox_ownerBinding_sourceGeneration ON memory_runtime_outbox(ownerBinding, sourceGeneration)")
            }
        }
        internal val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS memory_runtime_generations (conversationId TEXT NOT NULL, sourceGeneration INTEGER NOT NULL, revokedBeforeGeneration INTEGER NOT NULL, PRIMARY KEY(conversationId))")
            }
        }
        internal val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE memory_runtime_outbox ADD COLUMN coreOwnerGeneration INTEGER NOT NULL DEFAULT 1")
            }
        }
        internal val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS memory_runtime_deletions (operationId TEXT NOT NULL, conversationId TEXT NOT NULL, sourceGeneration INTEGER NOT NULL, tombstoneGeneration INTEGER NOT NULL, requestedAtMs INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'PENDING', nativeOwnerGeneration INTEGER DEFAULT NULL, completedAtMs INTEGER DEFAULT NULL, PRIMARY KEY(operationId))")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_memory_runtime_deletions_conversationId_tombstoneGeneration ON memory_runtime_deletions(conversationId, tombstoneGeneration)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_memory_runtime_deletions_state_requestedAtMs ON memory_runtime_deletions(state, requestedAtMs)")
            }
        }
        internal val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE memory_runtime_outbox ADD COLUMN leaseBootIdentity TEXT")
                db.execSQL("ALTER TABLE memory_runtime_outbox ADD COLUMN leaseStartedElapsedMs INTEGER")
                db.execSQL("ALTER TABLE memory_runtime_outbox ADD COLUMN leaseUntilElapsedMs INTEGER")
                // A pre-upgrade wall-clock lease cannot be trusted across clock changes. Reclaim it
                // through the native idempotent receipt path, with a fresh Room lease on next wake.
                db.execSQL("UPDATE memory_runtime_outbox SET state = 'RETRY', nextAttemptAtMs = 0, leaseToken = NULL, leaseUntilMs = NULL WHERE state = 'CLAIMED'")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_memory_runtime_outbox_state_leaseBootIdentity_leaseUntilElapsedMs ON memory_runtime_outbox(state, leaseBootIdentity, leaseUntilElapsedMs)")
            }
        }
        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Legacy rows have no authenticated lineage. The sentinel is interpreted through
                // defaultSourceLineage(origin), which treats old MODEL_OUTPUT as UNKNOWN ancestry.
                database.execSQL("ALTER TABLE messages ADD COLUMN encryptedSourceLineage TEXT NOT NULL DEFAULT '$LEGACY_SOURCE_LINEAGE'")
            }
        }
    }
}

data class StoredMessage(
    val id: String, val conversationId: String, val role: MessageRole, val text: String,
    val classification: DataClassification, val createdAt: Long, val status: String,
    val origin: DataOrigin = DataOrigin.UNKNOWN,
    val sourceLineage: Set<DataOrigin> = defaultSourceLineage(origin),
)
data class StoredConversation(val id: String, val title: String, val createdAt: Long, val updatedAt: Long, val modelId: String, val messages: List<StoredMessage>)

internal interface ConversationHistoryPort {
    suspend fun list(): List<StoredConversation>
    suspend fun latest(): StoredConversation? = list().firstOrNull()
    suspend fun get(id: String): StoredConversation?
    suspend fun addMessage(message: StoredMessage)
    suspend fun createWithFirstMessage(id: String, title: String, message: StoredMessage, modelId: String = "demo-local")
    suspend fun completeTurn(userMessageId: String, assistant: StoredMessage)
    suspend fun nextMemoryRuntimeSourceGeneration(conversationId: String): Long? = null
    /** Returns true only when Chat completion and outbox admission commit atomically. */
    suspend fun completeTurnWithMemoryRuntimeOperation(
        userMessageId: String,
        assistant: StoredMessage,
        operation: MemoryRuntimeOutboxRow,
    ): Boolean = false
    suspend fun updateStatus(messageId: String, conversationId: String, status: String): Boolean
    suspend fun delete(id: String, now: Long = System.currentTimeMillis())
    suspend fun deleteAll()
}

internal class ConversationRepository(
    private val dao: HistoryDao,
    private val cipher: KeystoreAesGcm,
    private val recordSyntheticCompletions: Boolean = false,
    private val memoryRuntimeDeletionCoordinator: MemoryRuntimeDeletionCoordinator? = null,
) : ConversationHistoryPort {
    suspend fun create(id: String, title: String, modelId: String = "demo-local", now: Long = System.currentTimeMillis()) {
        dao.createConversation(ConversationRow(id, encrypt(title, "conversation:$id:title"), now, now, modelId))
    }
    override suspend fun list(): List<StoredConversation> = withContext(Dispatchers.IO) {
        dao.conversations().map { load(it) }
    }
    override suspend fun latest(): StoredConversation? = withContext(Dispatchers.IO) {
        dao.latestConversation()?.let { load(it) }
    }
    override suspend fun get(id: String): StoredConversation? = withContext(Dispatchers.IO) {
        dao.conversation(id)?.let { load(it) }
    }
    override suspend fun addMessage(message: StoredMessage) {
        dao.putMessageIfConversationIsActive(MessageRow(message.id, message.conversationId, message.role.name,
            encrypt(message.text, historyMessageBodyAad(message.id)), message.classification.name,
            message.createdAt, message.status, origin = message.origin.name,
            encryptedSourceLineage = encrypt(encodeSourceLineage(message.sourceLineage), "message:${message.id}:lineage")))
    }
    override suspend fun createWithFirstMessage(id: String, title: String, message: StoredMessage, modelId: String) {
        require(message.conversationId == id && message.role == MessageRole.USER && message.status == "PENDING")
        val timestamp = message.createdAt
        dao.createConversationWithFirstMessage(
            ConversationRow(id, encrypt(title, "conversation:$id:title"), timestamp, timestamp, modelId),
            MessageRow(message.id, id, message.role.name, encrypt(message.text, historyMessageBodyAad(message.id)),
                message.classification.name, timestamp, message.status, origin = message.origin.name,
                encryptedSourceLineage = encrypt(encodeSourceLineage(message.sourceLineage), "message:${message.id}:lineage")),
        )
    }
    override suspend fun nextMemoryRuntimeSourceGeneration(conversationId: String): Long? =
        dao.nextMemoryRuntimeSourceGeneration(conversationId)

    override suspend fun completeTurn(userMessageId: String, assistant: StoredMessage) {
        require(assistant.role == MessageRole.ASSISTANT && assistant.status == "COMPLETED")
        dao.completePendingTurn(
            userMessageId,
            encryptedMessageRow(assistant),
            recordCompletion = recordSyntheticCompletions,
        )
    }
    override suspend fun completeTurnWithMemoryRuntimeOperation(
        userMessageId: String,
        assistant: StoredMessage,
        operation: MemoryRuntimeOutboxRow,
    ): Boolean {
        require(assistant.role == MessageRole.ASSISTANT && assistant.status == "COMPLETED")
        dao.completePendingTurn(
            userMessageId,
            encryptedMessageRow(assistant),
            recordCompletion = recordSyntheticCompletions,
            memoryRuntimeOperation = operation,
        )
        return true
    }
    private fun encryptedMessageRow(message: StoredMessage): MessageRow = MessageRow(
        message.id, message.conversationId, message.role.name,
        encrypt(message.text, historyMessageBodyAad(message.id)), message.classification.name,
        message.createdAt, message.status, origin = message.origin.name,
        encryptedSourceLineage = encrypt(encodeSourceLineage(message.sourceLineage), "message:${message.id}:lineage"),
    )
    override suspend fun updateStatus(messageId: String, conversationId: String, status: String): Boolean {
        require(status in setOf("COMPLETED", "FAILED", "OUTCOME_UNKNOWN"))
        val updated = dao.transitionPendingMessage(messageId, conversationId, status)
        return updated == 1 || dao.messageStatus(messageId, conversationId) == status
    }
    override suspend fun delete(id: String, now: Long) {
        val coordinator = memoryRuntimeDeletionCoordinator
        if (coordinator == null) {
            dao.deleteHistoryWithSyntheticFence(id, now, recordSyntheticCompletions)
        } else if (coordinator.begin(id) == null) {
            throw IllegalStateException("Conversation deletion was not authorized.")
        }
    }
    override suspend fun deleteAll() {
        val coordinator = memoryRuntimeDeletionCoordinator
        if (coordinator == null) {
            dao.deleteAllHistoryWithSyntheticFences(System.currentTimeMillis(), recordSyntheticCompletions)
        } else {
            val conversationIds = dao.conversations().map(ConversationRow::id)
            if (coordinator.beginAll(conversationIds) == null) {
                throw IllegalStateException("Conversation history deletion was not authorized.")
            }
        }
    }
    private suspend fun load(row: ConversationRow): StoredConversation = StoredConversation(
        row.id, decrypt(row.encryptedTitle, "conversation:${row.id}:title"), row.createdAt, row.updatedAt, row.modelId,
        dao.messages(row.id).map { message ->
            try {
                val origin = DataOrigin.valueOf(message.origin)
                StoredMessage(message.id, message.conversationId, MessageRole.valueOf(message.role),
                    decrypt(message.encryptedBody, historyMessageBodyAad(message.id)),
                    DataClassification.valueOf(message.classification), message.createdAt, message.status,
                    origin, decryptSourceLineage(message))
            } catch (error: Exception) {
                if (error is HistoryUnavailableException) throw error
                throw HistoryUnavailableException("Saved history contains an invalid record.", error)
            }
        },
    )
    private fun decryptSourceLineage(row: MessageRow): Set<DataOrigin> {
        if (row.encryptedSourceLineage == LEGACY_SOURCE_LINEAGE) return setOf(DataOrigin.UNKNOWN)
        return try {
            decodeSourceLineage(decrypt(row.encryptedSourceLineage, "message:${row.id}:lineage"))
        } catch (_: Exception) {
            // Corrupt/unreadable trust metadata must not be replaced with an allow-capable default.
            setOf(DataOrigin.UNKNOWN)
        }
    }

    private fun encodeSourceLineage(lineage: Set<DataOrigin>): String =
        lineage.toSet().sortedBy { it.ordinal }.joinToString(",") { it.name }.ifBlank { DataOrigin.UNKNOWN.name }

    private fun decodeSourceLineage(encoded: String): Set<DataOrigin> {
        val names = encoded.split(',')
        if (names.isEmpty() || names.any(String::isBlank)) return setOf(DataOrigin.UNKNOWN)
        val values = names.map { name ->
            runCatching { DataOrigin.valueOf(name) }.getOrElse { return setOf(DataOrigin.UNKNOWN) }
        }.toSet()
        return values.takeIf { it.isNotEmpty() } ?: setOf(DataOrigin.UNKNOWN)
    }
    private fun encrypt(value: String, aad: String) = cipher.encrypt(value.toByteArray(Charsets.UTF_8), aad.toByteArray(Charsets.UTF_8))
    private fun decrypt(value: String, aad: String): String = cipher.decrypt(value, aad.toByteArray(Charsets.UTF_8)).toString(Charsets.UTF_8)
}

/** API credential ciphertext stays in app-private SharedPreferences; only opaque handles leave this class. */
internal class CredentialRepository(context: Context) : CredentialPort, CredentialReader {
    private val prefs = context.applicationContext.getSharedPreferences("cloud-credential", Context.MODE_PRIVATE)
    private val cipher = KeystoreAesGcm(CREDENTIAL_KEY_ALIAS)

    override suspend fun store(secret: CharArray): CredentialHandle {
        var encoded: java.nio.ByteBuffer? = null
        var bytes: ByteArray? = null
        try {
            require(secret.isNotEmpty() && secret.size <= 512)
            encoded = Charsets.UTF_8.newEncoder().encode(java.nio.CharBuffer.wrap(secret))
            val clearBytes = ByteArray(encoded.remaining()).also(encoded::get)
            bytes = clearBytes
            requireHardwareBackedKey()
            val encrypted = cipher.encrypt(clearBytes, CREDENTIAL_AAD)
            val handle = CredentialHandle(java.util.UUID.randomUUID().toString())
            check(prefs.edit().putString(KEY, encrypted).putString(HANDLE_KEY, handle.value).commit())
            return handle
        } finally {
            bytes?.fill(0)
            encoded?.takeIf { it.hasArray() }?.array()?.fill(0)
            secret.fill('\u0000')
        }
    }
    override suspend fun delete(handle: CredentialHandle) {
        require(prefs.getString(HANDLE_KEY, null) == handle.value) { "credential reference is stale" }
        check(prefs.edit().remove(KEY).remove(HANDLE_KEY).commit())
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(CREDENTIAL_KEY_ALIAS) }
    }
    fun isConfigured(): Boolean = prefs.contains(KEY) && prefs.contains(HANDLE_KEY)
    fun currentHandle(): CredentialHandle? = prefs.getString(HANDLE_KEY, null)?.let(::CredentialHandle)
    fun securityProfile(): String = cipher.securityProfile()
    fun isHardwareBacked(): Boolean = securityProfile() in setOf(
        "StrongBox", "Hardware-backed TEE", "Hardware-backed Android Keystore",
    )

    override fun readForRequest(): String {
        val encrypted = prefs.getString(KEY, null) ?: throw IllegalStateException("credential missing")
        try { requireHardwareBackedKey() } catch (error: HardwareBackedKeyRequiredException) {
            throw HistoryUnavailableException("Cloud credentials require hardware-backed Android Keystore protection.", error)
        }
        val bytes = cipher.decrypt(encrypted, CREDENTIAL_AAD)
        return try { bytes.toString(Charsets.UTF_8) } finally { bytes.fill(0) }
    }

    private fun requireHardwareBackedKey() {
        if (!isHardwareBacked()) throw HardwareBackedKeyRequiredException()
    }

    companion object {
        private const val KEY = "encrypted_api_key"
        private const val HANDLE_KEY = "credential_handle"
        private const val CREDENTIAL_KEY_ALIAS = "serea-cloud-credential-v1"
        private val CREDENTIAL_AAD = "serea:ollama-cloud:credential:v1".toByteArray()
    }
}

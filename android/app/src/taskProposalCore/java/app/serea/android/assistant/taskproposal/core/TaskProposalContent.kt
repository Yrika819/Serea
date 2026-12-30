package app.serea.android.assistant.taskproposal.core

import app.serea.android.tasks.TaskProposal
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
private const val SALT_BYTES = 32
private const val DOMAIN = "serea.task-proposal.v1"

/**
 * Core's proposal id for a task-book proposal id. Both hold the same 128 bits,
 * so the receipt stored under the task-book id answers for the Core id too.
 */
internal fun coreProposalId(proposalId: String): String {
    val uuid = UUID.fromString(proposalId)
    val value = BigInteger(
        1,
        ByteBuffer.allocate(16).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array(),
    )
    val body = CharArray(26) { index ->
        CROCKFORD[value.shiftRight(5 * (25 - index)).toInt() and 31]
    }
    return "prop_" + String(body)
}

/** The task-book id that [coreProposalId] turns into this one, or null. */
internal fun androidProposalId(coreId: String): String? {
    val body = coreId.removePrefix("prop_")
    if (body == coreId || body.length != 26) return null
    var value = BigInteger.ZERO
    for (character in body) {
        val digit = CROCKFORD.indexOf(character)
        if (digit < 0) return null
        value = value.shiftLeft(5).or(BigInteger.valueOf(digit.toLong()))
    }
    if (value.bitLength() > 128) return null
    return UUID(value.shiftRight(64).toLong(), value.toLong()).toString()
}

/**
 * Digest of everything the confirmation screen shows and the write uses, mixed
 * with a random value per proposal so that a short title cannot be guessed.
 */
internal fun contentDigest(proposal: TaskProposal, salt: ByteArray): String {
    require(salt.size == SALT_BYTES)
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { output ->
        listOf(
            DOMAIN,
            proposal.proposalId,
            proposal.operation.name,
            proposal.title,
            proposal.description,
            proposal.dueDate?.toString(),
            proposal.dueTime?.toString(),
            proposal.timeZoneId,
            proposal.priority?.name,
            proposal.targetTaskId,
            proposal.expectedRevision?.toString(),
        ).forEach { field ->
            output.writeBoolean(field != null)
            if (field != null) {
                val encoded = field.toByteArray(Charsets.UTF_8)
                output.writeInt(encoded.size)
                output.write(encoded)
            }
        }
    }
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(salt)
    digest.update(bytes.toByteArray())
    return "sha256:" + digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

internal fun newSalt(random: (ByteArray) -> Unit): ByteArray = ByteArray(SALT_BYTES).also(random)

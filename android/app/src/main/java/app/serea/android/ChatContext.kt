package app.serea.android

/** A history item retains its original trust classification all the way to an adapter. */
data class ContextMessage(
    val role: MessageRole,
    val text: String,
    val classification: DataClassification,
    val sourceMessageId: String,
    val origin: DataOrigin = DataOrigin.UNKNOWN,
    val status: String = "COMPLETED",
    val conversationId: String? = null,
    /** Immediate and inherited sources; model output without recorded ancestry fails closed. */
    val sourceLineage: Set<DataOrigin> = defaultSourceLineage(origin),
    /** Memory record identity and originating conversation remain available for audit. */
    val memoryId: String? = null,
    val sourceConversationId: String? = null,
    /** Verifiable, content-bound source receipt for a retrieved Memory candidate. */
    val memoryProvenance: MemoryContextProvenance? = null,
)

/** Receipt namespace kept explicit so development fixtures never impersonate formal Memory. */
internal enum class MemoryContextContractFamily {
    P7_DEVELOPMENT_FIXTURE,
    MEMORY_RUNTIME_V1,
}

/** Content-free binding from a retrieved memory record back to its durable source receipt. */
class MemoryContextProvenance internal constructor(
    val ownerId: String,
    val operationId: String,
    val identityDigest: String,
    val lineageDigest: String,
    val sourceConversationId: String,
    val targetConversationId: String,
    val sourceMessageIds: List<String>,
    val sourceGeneration: Long,
    val contractVersion: Int,
    val sourceClassification: DataClassification,
    val sourceOrigin: DataOrigin,
    val expiresAtMillis: Long,
    val contentSha256: String,
    internal val contractFamily: MemoryContextContractFamily = MemoryContextContractFamily.P7_DEVELOPMENT_FIXTURE,
) {
    fun verifies(
        context: ContextMessage,
        targetConversationId: String,
        nowMillis: Long? = null,
    ): Boolean {
        fun validId(value: String): Boolean = value.length in 1..128 &&
            value.all { it.isLetterOrDigit() || it in "._:-" }
        val validDigests = Regex("[0-9a-f]{64}")
        val validContractIds = when (contractFamily) {
            MemoryContextContractFamily.P7_DEVELOPMENT_FIXTURE ->
                operationId.matches(Regex("core-p7-dev-[0-9a-f]{64}")) &&
                    context.memoryId?.matches(Regex("mem-[0-9a-f]{64}")) == true
            MemoryContextContractFamily.MEMORY_RUNTIME_V1 ->
                validId(operationId) && !operationId.startsWith("core-p7-dev-") &&
                    validId(context.memoryId.orEmpty()) && !context.memoryId.orEmpty().startsWith("mem-")
        }
        return validContractIds && ownerId.matches(Regex("own_[0-9a-f]{32}")) &&
            identityDigest.matches(validDigests) && lineageDigest.matches(validDigests) &&
            sourceConversationId == context.conversationId &&
            sourceConversationId == context.sourceConversationId &&
            this.targetConversationId == targetConversationId && validId(targetConversationId) &&
            validId(sourceConversationId) && sourceMessageIds.isNotEmpty() && sourceMessageIds.size <= 64 &&
            sourceMessageIds.distinct().size == sourceMessageIds.size && sourceMessageIds.all(::validId) &&
            context.sourceMessageId in sourceMessageIds &&
            context.memoryId != null &&
            context.origin == DataOrigin.MEMORY && context.role == MessageRole.SYSTEM &&
            context.status == "COMPLETED" && context.text.isNotBlank() &&
            context.classification == sourceClassification &&
            sourceClassification in setOf(DataClassification.PUBLIC, DataClassification.PERSONAL) &&
            sourceOrigin == DataOrigin.USER_AUTHORED &&
            context.sourceLineage == setOf(DataOrigin.MEMORY, sourceOrigin) &&
            contentSha256.matches(validDigests) && contentSha256 == sha256Utf8(context.text) &&
            sourceGeneration > 0 && contractVersion > 0 && expiresAtMillis > 0 &&
            (nowMillis == null || expiresAtMillis > nowMillis)
    }
}

internal fun ContextMessage.carriesMemoryMetadata(): Boolean =
    origin == DataOrigin.MEMORY || memoryId != null || sourceConversationId != null || memoryProvenance != null

internal fun ContextMessage.isVerifiedMemoryFor(targetConversationId: String, nowMillis: Long? = null): Boolean =
    memoryProvenance?.verifies(this, targetConversationId, nowMillis) == true

internal fun defaultSourceLineage(origin: DataOrigin): Set<DataOrigin> = when (origin) {
    DataOrigin.MODEL_OUTPUT -> setOf(DataOrigin.MODEL_OUTPUT, DataOrigin.UNKNOWN)
    else -> setOf(origin)
}

/** Optional local Memory context source. The production default is deliberately empty. */
interface MemoryContextDispatchAuthorization {
    /** Atomically cross the Room deletion/dispatch boundary at the gated provider edge. */
    suspend fun consume(request: ModelChatRequest): Boolean
    /** Mark an unused authorization terminal after a definite pre-dispatch failure or cancellation. */
    suspend fun cancel()
    /** Abandon the capability when model routing cannot carry the Memory context unchanged. */
    suspend fun omitBeforeDispatch() = cancel()
    /** True only after the durable dispatch boundary was crossed. */
    fun crossedBoundary(): Boolean
    /** True when routing safely omitted the Memory context and ordinary Chat continued. */
    fun wasOmitted(): Boolean = false
}

internal fun interface MemoryContextPort {
    suspend fun contextFor(conversationId: String, query: String): List<ContextMessage>

    /** Fail closed by default; a provider must issue a one-use durable authorization. */
    suspend fun authorizeForDispatch(request: ModelChatRequest): MemoryContextDispatchAuthorization? = null
}

internal object DisabledMemoryContextPort : MemoryContextPort {
    override suspend fun contextFor(conversationId: String, query: String): List<ContextMessage> = emptyList()
}

/** Bounded, chronological context construction for the Android-only conversation engine. */
object ChatContextBuilder {
    const val MAX_INPUT_CHARS = 12_000
    const val MAX_CONTEXT_TOKENS = 4_096
    const val MAX_CONTEXT_CHARS = MAX_CONTEXT_TOKENS
    const val MAX_MEMORY_CONTEXT_ITEMS = 16

    /**
     * Includes only completed turns. Newest turns win when the approximate token budget is
     * exhausted; an oldest partial turn may be clipped at a Unicode code point boundary.
     */
    fun build(
        history: List<ChatMessage>,
        currentInput: String = "",
        expectedConversationId: String? = null,
        additionalContext: List<ContextMessage> = emptyList(),
    ): List<ContextMessage> {
        val remaining = (MAX_CONTEXT_CHARS - currentInput.length).coerceAtLeast(0)
        val historyContext = history.map { message ->
            ContextMessage(message.role, message.text, message.classification, message.id, message.origin,
                message.status, message.conversationId, message.sourceLineage.toSet())
        }
        return selectRecent(historyContext + additionalContext, remaining, expectedConversationId)
    }

    /**
     * Builds context for a selected model. The router's conservative estimate charges four
     * estimated tokens per UTF-16 code unit; the result is only a character bound, never an
     * exact tokenizer count. Unknown model limits keep the legacy fixed context cap.
     */
    fun buildForModel(
        history: List<ChatMessage>,
        currentInput: String,
        expectedConversationId: String?,
        model: ModelDescriptor,
        requestedOutputTokens: Int,
        maxInputTokens: Long? = null,
        additionalContext: List<ContextMessage> = emptyList(),
    ): List<ContextMessage> {
        val budget = historyCharacterBudget(model.contextWindow.knownInt(), currentInput, requestedOutputTokens, maxInputTokens)
        return build(history, currentInput, expectedConversationId, budget, additionalContext)
    }

    private fun build(
        history: List<ChatMessage>,
        currentInput: String,
        expectedConversationId: String?,
        historyCharacterBudget: Int,
        additionalContext: List<ContextMessage>,
    ): List<ContextMessage> {
        val historyContext = history.map { message ->
            ContextMessage(message.role, message.text, message.classification, message.id, message.origin,
                message.status, message.conversationId, message.sourceLineage.toSet())
        }
        return selectRecent(historyContext + additionalContext, historyCharacterBudget, expectedConversationId)
    }

    /**
     * The completed question and answer pairs of one conversation that may leave the device. A pair
     * is taken or left as a whole and never clipped: the newest pairs are kept until one no longer
     * fits, and the result is oldest first. Only typed text and model output qualify, so a turn that
     * carries Gmail, Calendar, Memory or unknown ancestry is left out together with its partner.
     */
    internal fun selectSendableTurns(
        history: List<ChatMessage>,
        conversationId: String,
        maxCharacters: Int,
        maxBytes: Long,
    ): List<ContextMessage> {
        fun sendable(message: ChatMessage, role: MessageRole, origin: DataOrigin): Boolean =
            message.role == role && message.origin == origin && message.status == "COMPLETED" &&
                message.conversationId == conversationId && message.text.isNotBlank() &&
                DataOrigin.USER_AUTHORED in message.sourceLineage && origin in message.sourceLineage &&
                message.sourceLineage.all { it == DataOrigin.USER_AUTHORED || it == DataOrigin.MODEL_OUTPUT } &&
                (message.classification == DataClassification.PUBLIC ||
                    message.classification == DataClassification.UNKNOWN)

        var characters = 0L
        var bytes = 0L
        val selected = ArrayDeque<ChatMessage>()
        // An answer belongs to the question directly before it.
        var index = history.lastIndex
        while (index > 0) {
            val question = history[index - 1]
            val answer = history[index]
            if (!sendable(question, MessageRole.USER, DataOrigin.USER_AUTHORED) ||
                !sendable(answer, MessageRole.ASSISTANT, DataOrigin.MODEL_OUTPUT)
            ) {
                index--
                continue
            }
            characters += question.text.length.toLong() + answer.text.length
            bytes += listOf(question, answer).sumOf {
                it.text.toByteArray(Charsets.UTF_8).size + it.role.name.length + 64L
            }
            if (characters > maxCharacters || bytes > maxBytes) break
            selected.addFirst(answer)
            selected.addFirst(question)
            index -= 2
        }
        return selected.map {
            ContextMessage(it.role, it.text, it.classification, it.id, it.origin, it.status,
                it.conversationId, it.sourceLineage.toSet())
        }
    }

    /** Trims an already-built history list after routing while preserving all retained metadata. */
    internal fun fitForModel(
        context: List<ContextMessage>,
        currentInput: String,
        expectedConversationId: String?,
        modelContextWindowTokens: Int?,
        requestedOutputTokens: Int,
        maxInputTokens: Long? = null,
    ): List<ContextMessage> = selectRecent(
        context,
        historyCharacterBudget(modelContextWindowTokens, currentInput, requestedOutputTokens, maxInputTokens),
        expectedConversationId,
    )

    /** Computes a conservative history character allowance without claiming tokenization. */
    internal fun historyCharacterBudget(
        modelContextWindowTokens: Int?,
        currentInput: String,
        requestedOutputTokens: Int,
        maxInputTokens: Long? = null,
    ): Int {
        require(requestedOutputTokens > 0)
        require(maxInputTokens == null || maxInputTokens > 0)
        if (modelContextWindowTokens == null) return (MAX_CONTEXT_CHARS - currentInput.length).coerceAtLeast(0)
        val contextLimit = modelContextWindowTokens
        if (contextLimit <= 0) return 0
        val bodyEstimatedTokens = Math.multiplyExact(currentInput.length.toLong(), ESTIMATED_TOKENS_PER_CHAR)
        val contextInputLimit = (contextLimit.toLong() - requestedOutputTokens).coerceAtLeast(0)
        val inputLimit = minOf(contextInputLimit, maxInputTokens ?: Long.MAX_VALUE)
        val remainingEstimatedTokens = (inputLimit - bodyEstimatedTokens).coerceAtLeast(0)
        val historyChars = (remainingEstimatedTokens / ESTIMATED_TOKENS_PER_CHAR).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return minOf(MAX_CONTEXT_CHARS, historyChars)
    }

    private fun selectRecent(context: List<ContextMessage>, maxCharacters: Int, expectedConversationId: String?): List<ContextMessage> {
        var remaining = maxCharacters.coerceAtLeast(0)
        val selected = ArrayDeque<ContextMessage>()
        for (message in context.asReversed()) {
            if (message.status != "COMPLETED") continue
            val hasMemoryMetadata = message.carriesMemoryMetadata()
            if (hasMemoryMetadata) {
                if (message.origin != DataOrigin.MEMORY || expectedConversationId == null ||
                    !message.isVerifiedMemoryFor(expectedConversationId)) continue
            } else if (expectedConversationId != null && message.conversationId != expectedConversationId) {
                continue
            }
            if (remaining <= 0) break
            if (hasMemoryMetadata && message.text.length > remaining) continue
            val clipped = truncateAtCodePointBoundary(message.text, remaining)
            if (clipped.isNotEmpty()) {
                selected.addFirst(message.copy(text = clipped, sourceLineage = message.sourceLineage.toSet()))
                remaining -= clipped.length
            }
        }
        val chosen = selected.toList()
        // System-role memory belongs before the current conversation turns in the model prompt.
        return chosen.filter { it.origin == DataOrigin.MEMORY } + chosen.filter { it.origin != DataOrigin.MEMORY }
    }

    private fun truncateAtCodePointBoundary(value: String, maxCharacters: Int): String {
        var length = minOf(value.length, maxCharacters)
        if (length in 1 until value.length && value[length - 1].isHighSurrogate() && value[length].isLowSurrogate()) length--
        return value.substring(0, length)
    }

    private const val ESTIMATED_TOKENS_PER_CHAR = 4L
}

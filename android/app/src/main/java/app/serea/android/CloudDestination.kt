package app.serea.android

/**
 * Every Cloud destination the app knows. The egress check accepts these URLs exactly and nothing
 * else, and no screen or setting can add one: registering a destination is a reviewed code change.
 */
internal enum class CloudDestination(
    val id: String,
    val url: String,
    val modelId: String,
    val contextWindowTokens: Int,
    val maxInputBytes: Int,
    val maxOutputTokens: Int,
) {
    /** The existing adapter keeps its own reviewed catalog; these repeat its current values. */
    OLLAMA(
        OllamaGemma4CloudCatalog.PROVIDER_ID,
        OllamaGemma4CloudCatalog.DESTINATION,
        OllamaGemma4CloudCatalog.MODEL_ID,
        contextWindowTokens = 256_000,
        maxInputBytes = 16 * 1024,
        maxOutputTokens = OllamaCloudRequestLimits.OUTPUT_TOKENS,
    ),
    /** Fictional. `.invalid` never resolves; only a server on this device stands in for it. */
    COMPATIBLE_TEST(
        "openai-compatible-test",
        "https://openai-compatible.test.invalid/v1/chat/completions",
        "serea-test/compatible",
        contextWindowTokens = 65_536,
        maxInputBytes = 16 * 1024,
        maxOutputTokens = 1_024,
    ),
    ;

    companion object {
        fun isRegistered(url: String): Boolean = entries.any { it.url == url }
    }
}

/**
 * A key that belongs to exactly one destination. The stored Ollama key is a [CredentialReader] and
 * does not implement this, so it cannot be handed to another destination's adapter.
 */
internal interface DestinationCredential {
    val destination: CloudDestination
    fun readForRequest(): String
}

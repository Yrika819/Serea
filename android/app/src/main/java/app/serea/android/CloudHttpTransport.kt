package app.serea.android

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.InterruptedIOException
import java.io.StringReader
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource

/** What every cloud chat wire format shares: one bounded, non-repeating HTTP attempt. */
internal object CloudHttpTransport {
    const val MAX_RESPONSE_BYTES = 1024 * 1024
    private const val MAX_LINE_BYTES = 64 * 1024
    private const val MAX_JSON_DEPTH = 16
    val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS).build()

    /** Injected clients must not silently replay a POST or forward credentials on redirects. */
    fun singleAttempt(client: OkHttpClient): OkHttpClient = client.newBuilder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** Sends once. Cancelling the caller cancels the call; [consume] runs on the response thread. */
    suspend fun sendOnce(
        client: OkHttpClient,
        request: Request,
        consume: (Response, active: () -> Boolean) -> CloudReply,
    ): CloudReply {
        val requestContext = currentCoroutineContext()[CloudProviderRequestContext]
        return suspendCancellableCoroutine { continuation ->
            val dispatchPossible = AtomicBoolean(false)
            val callClient = client.newBuilder().eventListener(object : EventListener() {
                override fun requestHeadersStart(call: Call) {
                    dispatchPossible.set(true)
                    requestContext?.markDispatchPossible()
                }
            }).build()
            val call = callClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    val failure = if (e is InterruptedIOException) {
                        ProviderFailure(ProviderFailureKind.TIMEOUT, dispatchPossible.get())
                    } else ProviderFailure(ProviderFailureKind.NETWORK, dispatchPossible.get())
                    continuation.resumeWith(Result.failure(failure))
                }

                override fun onResponse(call: Call, response: Response) {
                    if (!continuation.isActive) { response.close(); return }
                    try {
                        val result = consume(response) { continuation.isActive }
                        if (continuation.isActive) continuation.resumeWith(Result.success(result))
                    } catch (error: Exception) {
                        if (continuation.isActive) {
                            val mapped = when (error) {
                                is ProviderFailure, is CancellationException -> error
                                is InterruptedIOException -> ProviderFailure(ProviderFailureKind.TIMEOUT)
                                is IOException -> ProviderFailure(ProviderFailureKind.NETWORK)
                                else -> ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                            }
                            continuation.resumeWith(Result.failure(mapped))
                        }
                    }
                }
            })
        }
    }

    /** Status and declared size only; an error body is never read, so it cannot reach a message. */
    fun checkedBody(response: Response): BufferedSource {
        if (!response.isSuccessful) throw ProviderFailure(when (response.code) {
            401 -> ProviderFailureKind.AUTHENTICATION
            402 -> ProviderFailureKind.USAGE_CREDITS_EXHAUSTED
            403 -> ProviderFailureKind.FORBIDDEN
            404 -> ProviderFailureKind.MODEL_UNAVAILABLE
            429 -> ProviderFailureKind.RATE_LIMITED
            in 500..599 -> ProviderFailureKind.SERVER
            else -> ProviderFailureKind.INVALID_RESPONSE
        })
        val body = response.body ?: throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
        if ((body.contentLength() > MAX_RESPONSE_BYTES) || response.header("Content-Length")?.toLongOrNull()?.let { it > MAX_RESPONSE_BYTES } == true) {
            throw ProviderFailure(ProviderFailureKind.LIMIT_EXCEEDED)
        }
        return body.source()
    }

    /** Calls [onLine] for each line of the response while the caller is active and within the limits. */
    fun forEachLine(source: BufferedSource, active: () -> Boolean, onLine: (String) -> Unit) {
        var total = 0
        while (!source.exhausted()) {
            if (!active()) throw CancellationException("Provider request cancelled")
            val nextLine = readBoundedLine(source) ?: break
            total += nextLine.bytesRead
            if (total > MAX_RESPONSE_BYTES) throw ProviderFailure(ProviderFailureKind.LIMIT_EXCEEDED)
            onLine(nextLine.text)
        }
    }

    private class ProviderLine(val text: String, val bytesRead: Int)

    /** Read exact wire bytes so CRLF and invalid UTF-8 cannot bypass the response limits. */
    private fun readBoundedLine(source: BufferedSource): ProviderLine? {
        val bytes = java.io.ByteArrayOutputStream()
        var consumed = 0
        while (true) {
            if (!source.request(1)) {
                if (consumed == 0) return null
                break
            }
            val next = source.readByte()
            consumed++
            if (consumed > MAX_LINE_BYTES) throw ProviderFailure(ProviderFailureKind.LIMIT_EXCEEDED)
            if (next == '\n'.code.toByte()) break
            bytes.write(next.toInt() and 0xff)
        }
        val lineBytes = bytes.toByteArray()
        val contentLength = if (lineBytes.lastOrNull() == '\r'.code.toByte()) lineBytes.size - 1 else lineBytes.size
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(lineBytes, 0, contentLength)).toString()
        } catch (_: Exception) {
            throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
        }
        return ProviderLine(text, consumed)
    }

    /** Exactly one strict JSON object, or an invalid response. */
    fun strictJsonObject(text: String): JsonObject = try {
        JsonReader(StringReader(text)).also { it.isLenient = false }.let { reader ->
            Gson().getAdapter(JsonObject::class.java).read(reader).also {
                if (reader.peek() != JsonToken.END_DOCUMENT) throw IllegalStateException()
            }
        }
    } catch (_: Exception) {
        throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
    }

    /** Gson keeps the last of two equal keys, which would hide the first. */
    fun hasUniqueKeys(json: String): Boolean {
        val reader = JsonReader(StringReader(json))
        fun value(depth: Int): Boolean {
            if (depth > MAX_JSON_DEPTH) return false
            when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    val seen = HashSet<String>()
                    while (reader.hasNext()) {
                        if (!seen.add(reader.nextName()) || !value(depth + 1)) return false
                    }
                    reader.endObject()
                }
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) if (!value(depth + 1)) return false
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
            return true
        }
        return value(0) && reader.peek() == JsonToken.END_DOCUMENT
    }

    /** Invalid or out-of-range provider telemetry remains unknown; it never wraps or becomes zero. */
    fun tokenCount(value: JsonElement?): Int? {
        if (value == null || value.isJsonNull || !value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return null
        return try {
            val exact = BigDecimal(value.asString).stripTrailingZeros()
            if (exact.signum() < 0 || exact.scale() > 0 || exact > BigDecimal.valueOf(Int.MAX_VALUE.toLong())) null
            else exact.intValueExact()
        } catch (_: Exception) {
            null
        }
    }
}

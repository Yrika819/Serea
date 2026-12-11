package app.serea.android

import android.os.SystemClock

/**
 * Coalesces provider token fragments before publishing Chat state. The first fragment is immediate;
 * subsequent updates are throttled to one per interval, with an explicit final flush on completion.
 */
internal class ChatStreamDeltaBuffer(
    private val nowMillis: () -> Long = { SystemClock.elapsedRealtime() },
    private val minimumPublishIntervalMillis: Long = DEFAULT_MINIMUM_PUBLISH_INTERVAL_MILLIS,
) {
    init {
        require(minimumPublishIntervalMillis > 0) { "minimumPublishIntervalMillis must be positive" }
    }

    private val lock = Any()
    private val pending = StringBuilder()
    private var lastPublishedAtMillis: Long? = null

    fun append(delta: String): String? = synchronized(lock) {
        if (delta.isEmpty()) return@synchronized null
        pending.append(delta)
        val now = nowMillis()
        val previous = lastPublishedAtMillis
        if (previous != null && now - previous < minimumPublishIntervalMillis) return@synchronized null
        publish(now)
    }

    fun flush(): String? = synchronized(lock) {
        if (pending.isEmpty()) return@synchronized null
        publish(nowMillis())
    }

    private fun publish(now: Long): String {
        val value = pending.toString()
        pending.setLength(0)
        lastPublishedAtMillis = now
        return value
    }

    private companion object {
        const val DEFAULT_MINIMUM_PUBLISH_INTERVAL_MILLIS = 50L
    }
}

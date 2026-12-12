package app.serea.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatStreamDeltaBufferTest {
    @Test fun rapidProviderPiecesCoalesceUntilTheNextPublishInterval() {
        var now = 1_000L
        val buffer = ChatStreamDeltaBuffer(nowMillis = { now }, minimumPublishIntervalMillis = 50)

        assertEquals("first", buffer.append("first"))
        assertNull(buffer.append(" "))
        assertNull(buffer.append("small"))
        now = 1_049L
        assertNull(buffer.append(" burst"))
        now = 1_050L
        assertEquals(" small burst!", buffer.append("!"))
    }

    @Test fun completionFlushesTheFinalCoalescedDeltaExactlyOnce() {
        var now = 2_000L
        val buffer = ChatStreamDeltaBuffer(nowMillis = { now }, minimumPublishIntervalMillis = 50)

        assertEquals("A", buffer.append("A"))
        assertNull(buffer.append("B"))
        assertNull(buffer.append("C"))
        now = 2_010L
        assertEquals("BC", buffer.flush())
        assertNull(buffer.flush())
    }
}

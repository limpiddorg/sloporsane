package org.limpidd.sos.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.*

class WireTest {
    @Test
    fun walkthroughEmbedsOnlyEscapedDataInTheLocalViewer() {
        assertTrue("/walkthrough" in nativeCommands)
        val document = obj("id" to 42, "version" to 1, "branch" to "../topic", "files" to obj("file" to "+café"),
            "content" to obj("title" to "</script><script>external()"))
        val file = WalkthroughFile("function renderWalkthrough() {}", document)
        assertEquals("walkthrough-42-v1.html", file.name)
        val html = file.html
        assertTrue("function renderWalkthrough() {}" in html)
        assertTrue("+café" in html)
        assertTrue("default-src 'none'" in html)
        assertFalse("</script><script>external()" in html)
        assertTrue("\\u003c/script>" in html)
    }

    @Test
    fun portalOriginsDefaultToHttpsAndRejectCredentialsOrPaths() {
        assertEquals("https://example.test", normalizedPortal(" Example.Test/ "))
        assertEquals("https://example.test:8443", normalizedPortal("example.test:8443"))
        assertEquals("https://[::1]:8443", normalizedPortal("[::1]:8443"))
        assertEquals("https://example.test", normalizedPortal(" https://Example.Test:443/ "))
        assertEquals("https://[::1]:8443", normalizedPortal("https://[::1]:8443"))
        for (invalid in listOf("", "user@example.test", "example.test/path", "example.test:0", "example.test?test",
            "http://example.test", "wss://example.test", "https://user@example.test", "https://example.test/login",
            "https://example.test?password=redacted", "https://example.test/#other", "https://example.test/%2f", "https://example.test:0")) {
            assertFailsWith<IllegalArgumentException>(invalid) { normalizedPortal(invalid) }
        }
    }

    @Test
    fun normalizesOnlyAuthenticatedWebSocketEndpoints() {
        assertEquals("wss://example.test/sos", normalizedEndpoint(" wss://Example.Test:443/ "))
        assertEquals("wss://[::1]:8765/sos", normalizedEndpoint("wss://[::1]:8765/sos"))
        for (invalid in listOf("ws://example.test/sos", "wss://user@example.test/sos", "wss://example.test/other",
            "wss://example.test/sos?token=redacted", "wss://example.test/sos#fragment", "wss://example.test/%73os")) {
            assertFailsWith<IllegalArgumentException>(invalid) { normalizedEndpoint(invalid) }
        }
        assertTrue(validToken("ab09".repeat(16)))
        assertFalse(validToken("AB09".repeat(16)))
        assertFalse(validToken("0".repeat(63)))
    }

    @Test
    fun assemblesEscapedMessageFragmentsOnlyAtTerminalFrame() = runTest {
        val transfer = HistoryTransfer(header(1))
        val message = textRecord("m1", "user", "Écrire \"bonjour\"\n")
        val json = message.toString()
        val split = json.indexOf("bonjour")
        assertNull(transfer.accept(chunk(0, json.take(split), last = false)))
        assertNull(transfer.accept(chunk(1, json.drop(split))))
        assertEquals(listOf(message), transfer.accept(end(1))?.messages)
        assertEquals(emptyList(), HistoryTransfer(header(0)).accept(end(0))?.messages)
    }

    @Test
    fun largeFragmentsAndSingleFrameMessagesRemainOrderedUntilTheTerminalFrame() = runTest {
        val transfer = HistoryTransfer(header(3))
        val first = textRecord("m1", "user", "Écrire \"bonjour\"\n".repeat(3_000))
        val second = textRecord("m2", "assistant", "A".repeat(32_768))
        val third = textRecord("m3", "user", "Small message")
        val json = first.toString()
        assertNull(transfer.accept(chunk(0, json.take(12_000), last = false)))
        assertNull(transfer.accept(chunk(1, json.substring(12_000, 24_000), last = false)))
        assertNull(transfer.accept(chunk(2, json.substring(24_000))))
        assertNull(transfer.accept(chunk(0, second.toString(), index = 1)))
        assertNull(transfer.accept(chunk(0, third.toString(), index = 2)))
        assertEquals(listOf(first, second, third), transfer.accept(end(3))?.messages)
    }

    @Test
    fun rejectsMissingFragmentsMismatchedCountsAndOtherTransfers() = runTest {
        assertFailsWith<IllegalArgumentException> { HistoryTransfer(header(1)).accept(end(1)) }
        assertFailsWith<IllegalArgumentException> { HistoryTransfer(header(0)).accept(end(1)) }
        val json = textRecord("m1", "user", "Hello").toString()
        assertFailsWith<IllegalArgumentException> { HistoryTransfer(header(1)).accept(chunk(1, json)) }
        assertFailsWith<IllegalArgumentException> {
            HistoryTransfer(header(1)).accept(obj("type" to "session.history_chunk", "requestId" to "other", "sessionId" to "s"))
        }
        val partial = HistoryTransfer(header(1))
        partial.accept(chunk(0, json.take(4), last = false))
        assertFailsWith<IllegalArgumentException> { partial.accept(end(1)) }
    }

    @Test
    fun sessionAndBtwUseDistinctFrameFamilies() = runTest {
        assertFailsWith<IllegalArgumentException> { HistoryTransfer(header(0)).accept(end(0, "btw.finished")) }
        assertFailsWith<IllegalArgumentException> {
            HistoryTransfer(header(1)).accept(chunk(0, textRecord("m", "user", "Hi").toString(), type = "btw.chunk"))
        }
        val side = HistoryTransfer(header(0, "btw.started"))
        assertEquals(emptyList(), side.accept(end(0, "btw.finished"))?.messages)
    }

    private fun header(count: Int, type: String = "session.attach_started") = obj(
        "type" to type, "requestId" to "r", "sessionId" to "s", "session" to obj("id" to "s"), "messageCount" to count,
    )

    private fun chunk(part: Int, data: String, last: Boolean = true, type: String = "session.history_chunk", index: Int = 0) = obj(
        "type" to type, "requestId" to "r", "sessionId" to "s", "messageIndex" to index, "partIndex" to part,
        "last" to last, "data" to data,
    )

    private fun end(count: Int, type: String = "session.attached") = obj(
        "type" to type, "requestId" to "r", "sessionId" to "s", "messageCount" to count,
    )
}

internal fun textRecord(id: String, role: String, text: String) = obj(
    "id" to id, "role" to role, "content" to listOf(obj("type" to "text", "text" to text)),
)

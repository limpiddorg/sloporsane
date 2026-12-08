package org.limpidd.sos.mobile

import kotlin.test.*

class WireTest {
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
    fun assemblesEscapedMessageFragmentsOnlyAtTerminalFrame() {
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
    fun rejectsMissingFragmentsMismatchedCountsAndOtherTransfers() {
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
    fun sessionAndBtwUseDistinctFrameFamilies() {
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

    private fun chunk(part: Int, data: String, last: Boolean = true, type: String = "session.history_chunk") = obj(
        "type" to type, "requestId" to "r", "sessionId" to "s", "messageIndex" to 0, "partIndex" to part,
        "last" to last, "data" to data,
    )

    private fun end(count: Int, type: String = "session.attached") = obj(
        "type" to type, "requestId" to "r", "sessionId" to "s", "messageCount" to count,
    )
}

internal fun textRecord(id: String, role: String, text: String) = obj(
    "id" to id, "role" to role, "content" to listOf(obj("type" to "text", "text" to text)),
)

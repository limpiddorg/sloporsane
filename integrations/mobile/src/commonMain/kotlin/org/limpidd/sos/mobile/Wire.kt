package org.limpidd.sos.mobile

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.url
import io.ktor.http.Url
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

internal typealias Record = JsonObject
internal val emptyRecord = JsonObject(emptyMap())
internal val Record.kind get() = str("type")
internal fun Record.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun Record.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true
internal fun Record.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull
internal fun Record.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
internal fun Record.obj(key: String) = get(key) as? JsonObject ?: emptyRecord
internal fun Record.items(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
internal fun Record.words(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonPrimitive>().mapNotNull { it.contentOrNull }
internal fun Record.text() = items("content").filter { it.kind == "text" }.joinToString("\n") { it.str("text") }
internal fun obj(vararg values: Pair<String, Any?>): Record = JsonObject(values.associate { (k, v) -> k to jsonValue(v) })

private fun jsonValue(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Iterable<*> -> JsonArray(value.map(::jsonValue))
    else -> error("Unsupported request value")
}

internal const val MaxFrameBytes = 16 * 1024 * 1024
internal const val ProtocolVersion = 7

internal fun normalizedEndpoint(value: String): String {
    val input = value.trim()
    require(input.startsWith("wss://", ignoreCase = true) && input.none { it.isWhitespace() || it.isISOControl() || it in "@?#\\%" }) {
        "Use a wss:// daemon URL without credentials, query, or fragment."
    }
    val parsed = runCatching { Url(input) }.getOrNull()
    require(parsed != null && parsed.host.isNotBlank() && parsed.port in 1..65535 &&
        parsed.user == null && parsed.password == null && parsed.encodedPath in listOf("", "/", "/sos")) {
        "Use a wss:// daemon URL ending in /sos."
    }
    val host = parsed.host.lowercase().let { if (":" in it && !it.startsWith("[")) "[$it]" else it }
    return "wss://$host${if (parsed.port != 443) ":${parsed.port}" else ""}/sos"
}

internal fun validToken(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

internal interface WireConnection {
    suspend fun receive(): Record
    suspend fun send(payload: Record)
    suspend fun close(notify: Boolean)
}

internal class ConnectionFailure(message: String, val retryable: Boolean = true) : Exception(message)

internal suspend fun openWire(client: HttpClient, endpoint: String, token: String): WireConnection {
    val session = try {
        withTimeout(5_000) { client.webSocketSession { url(normalizedEndpoint(endpoint)); bearerAuth(token) } }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw ConnectionFailure("The daemon did not respond to the connection request.")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw transportFailure(e)
    }
    return WebSocketWire(session)
}

internal expect fun transportFailure(error: Exception): ConnectionFailure

internal fun upgradeFailure(details: List<String>): ConnectionFailure {
    return when {
        details.any { Regex("\\b(401|403)\\b").containsMatchIn(it) } -> ConnectionFailure("The daemon rejected the bearer token. Check it and try again.", false)
        details.any { Regex("\\b30[1278]\\b").containsMatchIn(it) } -> ConnectionFailure("The daemon redirected the WebSocket request. Enter its final wss:// URL.", false)
        else -> ConnectionFailure("Could not connect to the daemon. Check the URL and that its service is running.")
    }
}

private class WebSocketWire(private val session: DefaultClientWebSocketSession) : WireConnection {
    override suspend fun receive(): Record {
        while (true) {
            val frame = session.incoming.receiveCatching().getOrNull()
                ?: throw ConnectionFailure("The daemon disconnected.")
            if (frame !is Frame.Text || frame.data.size > MaxFrameBytes) {
                throw ConnectionFailure("Invalid WebSocket message from the daemon.", retryable = false)
            }
            val record = runCatching { Json.parseToJsonElement(frame.readText()) as JsonObject }.getOrNull()
                ?: throw ConnectionFailure("Invalid JSON message from the daemon.", retryable = false)
            if (record.kind.isEmpty()) throw ConnectionFailure("Missing daemon message type.", retryable = false)
            if (record.kind == "integration.ping") {
                val id = record.str("pingId")
                if (id.isEmpty()) throw ConnectionFailure("Invalid daemon keepalive.", retryable = false)
                send(obj("type" to "integration.pong", "pingId" to id))
            } else return record
        }
    }

    override suspend fun send(payload: Record) {
        val bytes = payload.toString().encodeToByteArray()
        require(bytes.size <= MaxFrameBytes) { "The request exceeds the daemon’s 16 MiB limit." }
        session.send(Frame.Text(true, bytes))
    }

    override suspend fun close(notify: Boolean) {
        if (notify) runCatching { withTimeout(500) { send(obj("type" to "integration.close")) } }
        runCatching { withTimeout(500) { session.close() } }
        session.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }
}

internal data class HistoryPage(val session: Record, val page: Record, val messages: List<Record>, val terminal: Record)

/** Frames are correlated and assembled before installing a new page or replacing a branch. */
internal class HistoryTransfer(private val header: Record) {
    private val request = header.str("requestId")
    private val session = header.str("sessionId")
    private val count = header.int("messageCount") ?: -1
    private val sideThread = header.kind == "btw.started"
    private val records = mutableListOf<Record>()
    private val parts = StringBuilder()
    private var partIndex = 0
    val branch: Record get() = header.obj("branch")
    val group: String get() = header.str("groupId")
    val purpose: String get() = header.str("purpose")
    val activityIndex: Int? get() = header.int("activityIndex")

    init {
        require(request.isNotEmpty() && session.isNotEmpty() && count in 0..100_000 &&
            (sideThread || (header.kind == "session.attach_started" && header.obj("session").str("id") == session))) {
            "Invalid history header."
        }
    }

    fun accept(event: Record): HistoryPage? {
        require(event.str("requestId") == request && event.str("sessionId") == session) { "Unexpected history transfer." }
        if (event.kind == if (sideThread) "btw.finished" else "session.attached") {
            require(partIndex == 0 && records.size == count && event.int("messageCount") == count) { "Incomplete history transfer." }
            return HistoryPage(header.obj("session"), header.obj("page"), records.toList(), event)
        }
        val chunk = event.str("data")
        require(event.kind == (if (sideThread) "btw.chunk" else "session.history_chunk") && records.size < count &&
            event.int("messageIndex") == records.size && event.int("partIndex") == partIndex &&
            event["last"] in listOf(JsonPrimitive(true), JsonPrimitive(false)) && chunk.isNotEmpty() &&
            parts.length + chunk.length <= 64 * 1024 * 1024) { "Invalid history fragment." }
        parts.append(chunk)
        partIndex++
        if (event.flag("last")) {
            val message = Json.parseToJsonElement(parts.toString()) as? JsonObject ?: error("Invalid history record.")
            require(message.str("role") in listOf("user", "assistant", "system", "tool", "activity") && message["content"] is JsonArray) {
                "Invalid history record."
            }
            records += message
            partIndex = 0
            parts.clear()
        }
        return null
    }
}

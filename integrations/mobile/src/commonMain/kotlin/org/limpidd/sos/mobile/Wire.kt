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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import kotlin.time.TimeSource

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
internal fun Record.hasVisibleText() = (get("content") as? JsonArray)?.any {
    it is JsonObject && it.kind == "text" && it.str("text").isNotBlank()
} == true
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
private const val LargePayload = 16 * 1024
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

internal class ConnectionFailure(message: String, val retryable: Boolean = true, val rejectedToken: Boolean = false) : Exception(message)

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
        details.any { Regex("\\b(401|403)\\b").containsMatchIn(it) } -> ConnectionFailure("The daemon rejected the bearer token. Check it and try again.", false, rejectedToken = true)
        details.any { Regex("\\b30[1278]\\b").containsMatchIn(it) } -> ConnectionFailure("The daemon redirected the WebSocket request. Enter its final wss:// URL.", false)
        else -> ConnectionFailure("Could not connect to the daemon. Check the URL and that its service is running.")
    }
}

internal class WebSocketWire(private val session: DefaultClientWebSocketSession) : WireConnection {
    private val writes = Mutex()

    override suspend fun receive(): Record {
        while (true) {
            val frame = session.incoming.receiveCatching().getOrNull()
                ?: throw ConnectionFailure("The daemon disconnected.")
            if (frame !is Frame.Text || frame.data.size > MaxFrameBytes) {
                throw ConnectionFailure("Invalid WebSocket message from the daemon.", retryable = false)
            }
            fun decode() = runCatching { Json.parseToJsonElement(frame.readText()) as JsonObject }.getOrNull()
                ?: throw ConnectionFailure("Invalid JSON message from the daemon.", retryable = false)
            // Keep small streaming deltas cheap, but parse bulky catalog and history frames off the UI thread.
            val record = if (frame.data.size < LargePayload) decode() else withContext(Dispatchers.Default) { decode() }
            if (record.kind.isEmpty()) throw ConnectionFailure("Missing daemon message type.", retryable = false)
            if (record.kind == "integration.ping") {
                val id = record.str("pingId")
                if (id.isEmpty()) throw ConnectionFailure("Invalid daemon keepalive.", retryable = false)
                send(obj("type" to "integration.pong", "pingId" to id))
            } else return record
        }
    }

    // Keep cancellation and navigation requests behind the message they refer to while it encodes.
    override suspend fun send(payload: Record) = writes.withLock {
        fun encode() = payload.toString().encodeToByteArray()
        val bytes = if ("images" in payload || payload.str("text").length >= LargePayload || payload.str("blueprint").length >= LargePayload) {
            withContext(Dispatchers.Default) { encode() }
        } else encode()
        require(bytes.size <= MaxFrameBytes) { "The request exceeds the daemon’s 16 MiB limit." }
        session.send(Frame.Text(true, bytes))
    }

    override suspend fun close(notify: Boolean) {
        if (notify) runCatching { withTimeout(500) { send(obj("type" to "integration.close")) } }
        runCatching { withTimeout(500) { session.close() } }
        session.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }
}

/** A flow snapshot is either inline or a single JSON document split across ordered frames. */
internal class FlowTransfer {
    private val data = StringBuilder()
    private var parts = 0

    fun append(event: Record) {
        val chunk = event["data"] as? JsonPrimitive
        require(event["partIndex"] == JsonPrimitive(parts) && chunk != null && chunk.isString && chunk.content.isNotEmpty() &&
            data.length + chunk.content.length <= 64 * 1024 * 1024) { "Invalid flow fragment." }
        data.append(chunk.content)
        parts++
    }

    suspend fun finish(event: Record): FlowState {
        require(event.kind == "flow.state") { "Unexpected flow response." }
        if (parts == 0) {
            require("parts" !in event) { "Incomplete flow state." }
            return event.obj("state").flowState()
        }
        require(event["parts"] == JsonPrimitive(parts) && "state" !in event) { "Incomplete flow state." }
        val received = TimeSource.Monotonic.markNow()
        fun decode() = Json.parseToJsonElement(data.toString()).jsonObject.flowState(received)
        return if (data.length < LargePayload) decode() else withContext(Dispatchers.Default) { decode() }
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
    private var parts: StringBuilder? = null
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

    suspend fun accept(event: Record): HistoryPage? {
        require(event.str("requestId") == request && event.str("sessionId") == session) { "Unexpected history transfer." }
        if (event.kind == if (sideThread) "btw.finished" else "session.attached") {
            require(partIndex == 0 && records.size == count && event.int("messageCount") == count) { "Incomplete history transfer." }
            return HistoryPage(header.obj("session"), header.obj("page"), records.toList(), event)
        }
        val chunk = event.str("data")
        val length = (parts?.length ?: 0) + chunk.length
        require(event.kind == (if (sideThread) "btw.chunk" else "session.history_chunk") && records.size < count &&
            event.int("messageIndex") == records.size && event.int("partIndex") == partIndex &&
            (event["last"] == JsonPrimitive(true) || event["last"] == JsonPrimitive(false)) && chunk.isNotEmpty() &&
            length <= 64 * 1024 * 1024) { "Invalid history fragment." }
        // The frame contains a second, escaped JSON document. Consume fragments in wire order,
        // but never copy a single-part record or keep a large assembly buffer for the next one.
        fun assemble(): Record? {
            if (!event.flag("last")) {
                parts = (parts ?: StringBuilder()).append(chunk)
                return null
            }
            val json = parts?.append(chunk)?.toString() ?: chunk
            parts = null
            return Json.parseToJsonElement(json) as? JsonObject ?: error("Invalid history record.")
        }
        val message = if (length < LargePayload) assemble() else withContext(Dispatchers.Default) { assemble() }
        if (message == null) {
            partIndex++
            return null
        }
        require(message.str("role") in listOf("user", "assistant", "system", "tool", "activity") && message["content"] is JsonArray) {
            "Invalid history record."
        }
        records += message
        partIndex = 0
        return null
    }
}

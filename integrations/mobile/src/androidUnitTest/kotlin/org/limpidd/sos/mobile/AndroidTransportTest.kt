package org.limpidd.sos.mobile

import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.url
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class AndroidTransportTest {
    @Test
    fun okHttpReceivesHandshakeAndKeepsLargeSendsAheadOfCancellation() = runBlocking {
        val ready = obj("type" to "daemon.ready", "protocolVersion" to ProtocolVersion).toString()
        MockWebServer().use { server ->
            server.start(InetAddress.getLoopbackAddress(), 0)
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(ready)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            }))
            // Exercise the real engine; TLS and URL validation are outside this loopback upgrade test.
            val endpoint = server.url("/sos").toString().replaceFirst("http:", "ws:")
            daemonHttpClient().use { client ->
                withTimeout(5_000) {
                    val session = client.webSocketSession { url(endpoint) }
                    try {
                        assertEquals(ready, assertIs<Frame.Text>(session.incoming.receive()).readText())
                        val wire = WebSocketWire(session)
                        val message = obj("type" to "message.send", "text" to "Hello",
                            "images" to listOf(obj("data" to "A".repeat(256 * 1024))))
                        val cancel = obj("type" to "execution.cancel")
                        // Enter send() before launching the cancel, but don't wait for encoding to finish.
                        launch(start = CoroutineStart.UNDISPATCHED) { wire.send(message) }
                        wire.send(cancel)
                        assertEquals(message, wire.receive())
                        assertEquals(cancel, wire.receive())
                    } finally { session.close() }
                }
            }
        }
    }
}

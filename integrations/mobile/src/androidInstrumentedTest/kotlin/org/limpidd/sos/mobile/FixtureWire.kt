package org.limpidd.sos.mobile

import kotlinx.coroutines.channels.Channel

internal class FixtureWire(info: Record) : WireConnection {
    private val storage = object : MobileStorage {
        override fun preferences() = null
        override fun savePreferences(value: String) = Unit
        override fun token(endpoint: String) = null
        override fun saveToken(endpoint: String, token: String?) = Unit
    }
    val replies = Channel<Record>(Channel.UNLIMITED)
    var request = emptyRecord
    override suspend fun receive() = replies.receive()
    var respond: (Record) -> Unit = {}
    override suspend fun send(payload: Record) { request = payload; respond(payload) }
    override suspend fun close(notify: Boolean) { replies.close() }
    val controller = MobileController(storage, dial = { _, _ -> this })
    init { replies.trySend(obj("type" to "daemon.ready", "protocolVersion" to 7, "info" to info)) }
}

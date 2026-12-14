package org.limpidd.sos.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.*

class PortalConnectionTest {
    private val origin = "https://portal.example.test"
    private val worker = "wss://worker.example.test/sos"
    private val firstKey = "a".repeat(64)
    private val nextKey = "b".repeat(64)
    private val device = "sosm_" + "d".repeat(64)
    private val cookie = "__Host-sos=test==.signed"

    private fun MockWebServer.login(start: Boolean = false, legacy: Boolean = false) {
        fun dashboard(status: String) = MockResponse().setBody(obj("status" to status, "endpoint" to worker,
            "account" to "alice", "csrf" to "test-csrf").toString())
        enqueue(MockResponse().setBody("""{"password":true}"""))
        enqueue(MockResponse().setResponseCode(204).addHeader("Set-Cookie", "$cookie; Path=/; Secure; HttpOnly"))
        if (start) {
            enqueue(dashboard("Stopped"))
            enqueue(MockResponse().setResponseCode(204))
        }
        enqueue(dashboard("Ready"))
        val issue = if (legacy) obj("token" to firstKey) else obj("token" to firstKey, "device_key" to device)
        enqueue(MockResponse().setResponseCode(201).setBody(issue.toString()))
    }

    private fun fixture(block: suspend MockWebServer.(HttpClient, CoroutineDispatcher) -> Unit) = runBlocking {
        val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        MockWebServer().use { server ->
            server.start(InetAddress.getLoopbackAddress(), 0)
            // Exercise the real form encoding and cookie handling, with no external requests.
            HttpClient(OkHttp) {
                followRedirects = false
                engine { config {
                    followRedirects(false)
                    addInterceptor { chain ->
                        val request = chain.request()
                        check(request.url.host == "portal.example.test" && request.url.isHttps)
                        chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
                    }
                } }
            }.use { client -> withTimeout(12_000) { server.block(client, dispatcher) } }
        }
    }

    @Test
    fun startsPairsAndRenewsWithoutOverwritingADirectProfileOrReplayingThePassword() = fixture { client, dispatcher ->
        login(start = true)
        val storage = MemoryStorage()
        val direct = Endpoint("Alice", worker, setOf("direct-pin"))
        storage.savePreferences(Endpoints(direct.url, listOf(direct)).encode())
        storage.saveToken(direct.url, "0".repeat(64))
        val calls = mutableListOf<String>()
        var expired = false
        val controller = MobileController(storage, client, dispatcher) { url, token ->
            assertEquals(worker, url)
            calls += token
            if (calls.size == 1 || expired && token == firstKey) throw upgradeFailure(listOf("401"))
            TestWire().apply { emit("daemon.ready", "protocolVersion" to ProtocolVersion, "info" to emptyRecord) }
        }
        try {
            val paired = CompletableDeferred<Unit>()
            controller.signIn(" Portal.Example.Test:443/ ", "Alice", "pass&word+") { paired.complete(Unit) }
            controller.state.first { it.connectionLabel == "Starting daemon…" || it.failure.isNotEmpty() }.also { assertEquals("", it.failure) }
            paired.await()
            val profile = Endpoints.load(storage).saved.last()
            assertEquals("Alice", profile.name)
            assertEquals("Alice (portal.example.test)", profile.label)
            assertEquals(PortalAccount(origin, "alice"), profile.portal)
            assertEquals(listOf(firstKey, firstKey), calls)
            assertEquals(direct, Endpoints.load(storage).saved.first())
            assertEquals("0".repeat(64), storage.token(direct.url))
            for (secret in listOf(device, firstKey, cookie, "pass&word+", "test-csrf")) assertFalse(secret in storage.preferences().orEmpty())
            val requests = List(6) { assertNotNull(takeRequest(1, TimeUnit.SECONDS)) }
            assertEquals(listOf("/api/auth", "/api/auth/login", "/api/daemon", "/actions/start", "/api/daemon", "/actions/issue"), requests.map { it.path })
            assertEquals(origin, requests[1].getHeader("Origin"))
            assertContains(requests[1].body.readUtf8(), "password=pass%26word%2B")
            requests.drop(2).forEach { assertEquals(cookie, it.getHeader("Cookie")) }
            assertEquals("csrf=test-csrf", requests[3].body.readUtf8())
            val issue = requests.last().body.readUtf8()
            assertContains(issue, "mobile=1")
            assertContains(issue, "expires_in=30")
            assertContains(issue, "csrf=test-csrf")

            controller.setPinned(profile.id, "portal-pin", true).join()
            controller.disconnect().join()
            val saved = Endpoints.load(storage).saved.last()
            val reconnected = CompletableDeferred<Unit>()
            controller.select(saved.copy(directName = "Work")) { reconnected.complete(Unit) }
            reconnected.await()
            assertEquals(saved, Endpoints.load(storage).saved.last())
            assertEquals(6, requestCount)
            controller.disconnect().join()
            expired = true
            enqueue(MockResponse().setBody(obj("endpoint" to worker, "status" to "Ready", "token" to nextKey).toString()))
            controller.start()
            controller.state.first { it.connected || it.connectionError.isNotEmpty() }.also { assertTrue(it.connected, it.connectionError) }
            val refresh = takeRequest()
            assertEquals("/api/mobile/connect", refresh.path)
            assertEquals("username=alice", refresh.body.readUtf8())
            assertEquals("Bearer $device", refresh.getHeader("Authorization"))
            assertNull(refresh.getHeader("Cookie"))
            assertEquals(nextKey, calls.last())
            assertEquals(nextKey, DaemonAccess.load(storage, profile).token)
            assertEquals(profile.copy(pins = setOf("portal-pin")), Endpoints.load(storage).saved.last())
            enqueue(MockResponse().setResponseCode(204))
            controller.disconnect(remove = profile.id).join()
            assertEquals("/api/mobile/revoke", takeRequest().path)
            assertNull(storage.token(profile.id))
            assertEquals(listOf(direct), Endpoints.load(storage).saved)
        } finally { controller.close() }
    }

    @Test
    fun oldPortalAliasesAreIgnoredWithoutLosingPinsOrChangingTheDeviceIdentity() = fixture { client, dispatcher ->
        val storage = MemoryStorage()
        val saved = Endpoint("Work", worker, setOf("pinned"), PortalAccount(origin, "alice"))
        val oldDevice = "sosm_" + "e".repeat(64)
        storage.savePreferences(Endpoints(saved.id, listOf(saved)).encode())
        storage.saveToken(saved.id, DaemonAccess(nextKey, oldDevice).encode())
        val restored = Endpoints.load(storage).saved.single()
        assertEquals("Alice", restored.name)
        assertEquals(saved.id, restored.id)
        assertEquals(setOf("pinned"), restored.pins)
        login()
        enqueue(MockResponse().setResponseCode(204))
        val controller = MobileController(storage, client, dispatcher) { _, token ->
            assertEquals(firstKey, token)
            assertEquals(oldDevice, DaemonAccess.load(storage, saved).deviceKey)
            TestWire().apply { emit("daemon.ready", "protocolVersion" to ProtocolVersion, "info" to emptyRecord) }
        }
        try {
            controller.signIn(origin, "alice", "private", editing = restored)
            controller.state.first { it.connected || it.failure.isNotEmpty() }.also { assertTrue(it.connected, it.failure) }
            assertEquals(listOf(restored), Endpoints.load(storage).saved)
            assertEquals(device, DaemonAccess.load(storage, saved).deviceKey)
            val revoke = withContext(Dispatchers.IO) { List(5) { assertNotNull(takeRequest(2, TimeUnit.SECONDS)) }.last() }
            assertEquals("/api/mobile/revoke", revoke.path)
            assertEquals("Bearer $oldDevice", revoke.getHeader("Authorization"))
            assertNull(revoke.getHeader("Cookie"))
        } finally { controller.close() }
    }

    @Test
    fun refusedOrRedirectedLoginDoesNotSaveOrRepeatCredentials() = fixture { client, _ ->
        val portal = PortalClient(client)
        for (code in listOf(401, 307)) {
            enqueue(MockResponse().setBody("""{"password":true}"""))
            enqueue(MockResponse().setResponseCode(code).addHeader("Location", "https://other.example.test").setBody("sensitive response"))
            val failure = assertFailsWith<ConnectionFailure> { portal.pair(origin, "alice", "private") {} }
            assertFalse(failure.retryable)
            assertFalse(failure.message.orEmpty().contains("sensitive"))
        }
        enqueue(MockResponse().setBody("""{"password":false,"sso":true}"""))
        assertFailsWith<ConnectionFailure> { portal.pair(origin, "alice", "private") {} }
        assertEquals(5, requestCount)
    }

    @Test
    fun signInWithOnlyADaemonTokenDoesNotShowANotice() = fixture { client, dispatcher ->
        login(legacy = true)
        val storage = MemoryStorage()
        val controller = MobileController(storage, client, dispatcher) { _, _ ->
            TestWire().apply { emit("daemon.ready", "protocolVersion" to ProtocolVersion, "info" to emptyRecord) }
        }
        try {
            controller.signIn(origin, "alice", "private")
            val state = controller.state.first { it.connected || it.failure.isNotEmpty() }
            assertTrue(state.connected, state.failure)
            assertEquals("", state.notice)
            assertEquals(firstKey, storage.token(state.endpoint))
        } finally { controller.close() }
    }

    @Test
    fun revokedDeviceCannotSilentlyReenrollOrSwitchDaemons() = fixture { client, _ ->
        val portal = PortalClient(client)
        val profile = Endpoint("alice", worker, portal = PortalAccount(origin, "alice"))
        enqueue(MockResponse().setResponseCode(401))
        assertFalse(assertFailsWith<ConnectionFailure> { portal.reconnect(profile, device) {} }.retryable)
        enqueue(MockResponse().setBody(obj("endpoint" to "wss://other.test/sos", "status" to "Ready", "token" to nextKey).toString()))
        assertFailsWith<ConnectionFailure> { portal.reconnect(profile, device) {} }
        assertEquals(2, requestCount)
    }

    @Test
    fun cancellingBeforeHandshakeDiscardsTheNewPairing() = fixture { client, dispatcher ->
        login()
        enqueue(MockResponse().setResponseCode(204))
        val storage = MemoryStorage()
        val pending = CompletableDeferred<Unit>()
        val controller = MobileController(storage, client, dispatcher) { _, _ -> pending.complete(Unit); TestWire() }
        try {
            controller.signIn(origin, "alice", "private")
            pending.await()
            controller.cancelConnect()
            controller.disconnect().join()
            assertNull(storage.preferences())
            assertEquals(5, requestCount)
            assertEquals("/api/mobile/revoke", List(5) { takeRequest() }.last().path)
        } finally { controller.close() }
    }
}

package org.limpidd.sos.mobile

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

internal fun normalizedPortal(value: String): String {
    val address = value.trim()
    val input = if ("://" in address) address else "https://$address"
    val message = "Enter the portal’s HTTPS address without a path, credentials or query."
    require(input.startsWith("https://", ignoreCase = true) && input.none { it.isWhitespace() || it.isISOControl() || it in "@?#\\%|" }) { message }
    val parsed = runCatching { Url(input) }.getOrNull()
    require(parsed != null && parsed.host.isNotBlank() && parsed.port in 1..65535 &&
        parsed.user == null && parsed.password == null && parsed.encodedPath in listOf("", "/")) { message }
    val host = parsed.host.lowercase().let { if (":" in it && !it.startsWith("[")) "[$it]" else it }
    // Ktor maps a literal :0 to the default port. Do not silently change where
    // the password will be sent, even when the parsed URL looks valid.
    val authority = input.substring(8).removeSuffix("/").lowercase()
    require(authority == host || authority == "$host:${parsed.port}") { message }
    return "https://$host${if (parsed.port != 443) ":${parsed.port}" else ""}"
}

// A direct profile may point at the same worker but has no known portal.
internal fun MobileState.portalWebApp(): String? {
    val origin = endpoints.saved.find { it.id == endpoint }?.portal?.origin ?: return null
    return runCatching { "${normalizedPortal(origin)}/webapp/" }.getOrNull()
}

private val DeviceKey = Regex("sosm_[0-9a-f]{64}")

// Only the daemon token goes on the WebSocket. The device key is scoped to
// the portal and shares the same encrypted storage entry, not preferences.
internal class DaemonAccess(val token: String, val deviceKey: String = "") {
    init {
        require(validToken(token) && (deviceKey.isEmpty() || DeviceKey.matches(deviceKey))) { "Invalid daemon credentials." }
    }

    fun encode() = if (deviceKey.isEmpty()) token else "$token:$deviceKey"

    companion object {
        fun deviceKey(secret: String?) = secret?.substringAfter(':', "")?.takeIf(DeviceKey::matches).orEmpty()

        fun load(storage: MobileStorage, profile: Endpoint): DaemonAccess {
            val secret = storage.token(profile.id).orEmpty()
            if (profile.portal != null) {
                require(secret.isNotEmpty()) { "Edit this connection and sign in again." }
                return DaemonAccess(secret.substringBefore(':'), deviceKey(secret))
            }
            require(validToken(secret)) { "Enter the 64-character lowercase hexadecimal daemon token." }
            return DaemonAccess(secret)
        }
    }
}

internal class PortalClient(private val client: HttpClient) {
    private class Reply(val body: Record, val cookie: String?)

    // Both platform engines disable redirects. Never use a shared cookie jar,
    // echo an untrusted response, or pass portal headers to a worker.
    private suspend fun call(origin: String, path: String, form: Map<String, String> = emptyMap(),
                             cookie: String? = null, device: String? = null): Reply {
        return withTimeoutOrNull(15_000) {
            try {
                val response = client.request(origin + path) {
                    if (form.isNotEmpty()) {
                        method = HttpMethod.Post
                        setBody(FormDataContent(parameters { form.forEach { (key, value) -> append(key, value) } }))
                    }
                    header(HttpHeaders.Origin, origin)
                    if (cookie != null) header(HttpHeaders.Cookie, cookie)
                    if (device != null) bearerAuth(device)
                }
                val status = response.status.value
                if (status !in 200..299) throw ConnectionFailure(when (status) {
                    in 300..399 -> "Enter the portal’s final HTTPS address. Redirects are not allowed."
                    401, 403 -> when {
                        device != null -> "Device access expired or was revoked. Edit this connection and sign in again."
                        path == "/api/auth/login" -> "Incorrect username or password."
                        else -> "Your portal session expired. Sign in again."
                    }
                    404 -> "Check the portal address and that password sign-in is enabled."
                    409 -> if (path == "/actions/issue") "Could not issue a key. Check your portal’s token limit." else "The daemon is changing. Try again shortly."
                    429 -> "Too many requests. Try again later."
                    else -> "The portal could not complete this request. Try again."
                }, retryable = status >= 500)
                val session = response.headers.getAll(HttpHeaders.SetCookie)?.map { it.substringBefore(';') }
                    ?.singleOrNull { it.startsWith("__Host-sos=") }
                val body = if (status == 204) emptyRecord else Json.parseToJsonElement(response.bodyAsText()).jsonObject
                Reply(body, session)
            } catch (e: CancellationException) { throw e }
            catch (e: ConnectionFailure) { throw e }
            catch (_: Exception) { throw ConnectionFailure("Could not reach the SOS portal. Check its address and TLS certificate.") }
        } ?: throw ConnectionFailure("The portal did not respond in time.")
    }

    private suspend fun awaitReady(progress: (String) -> Unit, poll: suspend () -> Record): Record {
        return withTimeoutOrNull(120_000) {
            var status = poll()
            while (status.str("status") in listOf("Starting", "Stopping")) {
                progress("Starting daemon…")
                delay(2_000)
                status = poll()
            }
            if (status.str("status") != "Ready") throw ConnectionFailure("The daemon could not start. Check the portal.", false)
            status
        } ?: throw ConnectionFailure("The daemon is still starting. Try again shortly.")
    }

    suspend fun pair(rawOrigin: String, username: String, password: String, progress: (String) -> Unit): Pair<Endpoint, DaemonAccess> {
        val origin = normalizedPortal(rawOrigin)
        require(username.isNotBlank() && password.isNotEmpty()) { "Enter your username and password." }
        progress("Signing in…")
        if (!call(origin, "/api/auth").body.flag("password")) throw ConnectionFailure("This portal does not support password sign-in.", false)
        val cookie = call(origin, "/api/auth/login", mapOf("username" to username.trim(), "password" to password)).cookie
            ?: throw ConnectionFailure("The portal did not return a sign-in session.", false)
        var started = false
        val dashboard = awaitReady(progress) {
            val data = call(origin, "/api/daemon", cookie = cookie).body
            if (data.flag("reset_pending") || data.str("volume") == "Deleting") throw ConnectionFailure("The daemon volume is being deleted.", false)
            if (data.str("status") == "Stopped" && !started) {
                started = true
                progress("Starting daemon…")
                call(origin, "/actions/start", mapOf("csrf" to data.str("csrf")), cookie)
                obj("status" to "Starting")
            } else data
        }
        val account = dashboard.str("account")
        if (account.isBlank() || account.any(Char::isISOControl) || dashboard.str("csrf").isBlank())
            throw ConnectionFailure("The portal returned an invalid account.", false)
        val profile = Endpoint("", normalizedEndpoint(dashboard.str("endpoint")), portal = PortalAccount(origin, account))
        progress("Connecting…")
        // Older portals ignore 'mobile' and issue a regular 30-day key.
        val issued = call(origin, "/actions/issue", mapOf("csrf" to dashboard.str("csrf"), "name" to "SOS Mobile · $mobileDeviceName".take(64),
            "expires_in" to "30", "mobile" to "1"), cookie).body
        return profile to DaemonAccess(issued.str("token"), issued.str("device_key"))
    }

    suspend fun reconnect(profile: Endpoint, deviceKey: String, progress: (String) -> Unit): DaemonAccess {
        val account = requireNotNull(profile.portal)
        val reply = awaitReady(progress) {
            call(account.origin, "/api/mobile/connect", mapOf("username" to account.username), device = deviceKey).body
        }
        if (reply.str("endpoint") != profile.url || !validToken(reply.str("token")))
            throw ConnectionFailure("The portal’s daemon changed. Add the connection again.", false)
        return DaemonAccess(reply.str("token"), deviceKey)
    }

    suspend fun revoke(profile: Endpoint, deviceKey: String) {
        val account = profile.portal ?: return
        if (deviceKey.isNotEmpty()) call(account.origin, "/api/mobile/revoke", mapOf("username" to account.username), device = deviceKey)
    }
}

internal expect val mobileDeviceName: String

package org.limpidd.sos.mobile

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val relay by lazy {
    OkHttpClient.Builder().followRedirects(false).callTimeout(8, TimeUnit.SECONDS).build()
}
private fun randomKey() = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

internal class AndroidPush(private val context: Context, private val storage: MobileStorage) : ReplyPush {
    private val routes = context.getSharedPreferences("reply-routes", Context.MODE_PRIVATE)
    private val manager = context.getSystemService(NotificationManager::class.java)
    private fun keys(endpoint: String) = storage.token("push:$endpoint")?.let { Json.parseToJsonElement(it).jsonObject }
    private fun configured() = FirebaseApp.getApps(context).any { it.name == FirebaseApp.DEFAULT_APP_NAME }

    override fun prepare(target: ReplyTarget): Record? {
        val keys = keys(target.endpoint) ?: return null
        if (!configured() || !manager.areNotificationsEnabled()) return null
        val reference = randomKey()
        bind(reference, target)
        return obj("reference" to reference, "delivery" to keys.str("delivery"))
    }

    // First messages get a session ID only once the daemon starts the turn.
    override fun bind(reference: String, target: ReplyTarget) {
        val now = System.currentTimeMillis()
        val editor = routes.edit()
        for (old in routes.all.keys) if (route(old, now) == null) editor.remove(old)
        val route = obj("endpoint" to target.endpoint, "session" to target.session, "expires" to now + 86_400_000L)
        editor.putString(reference, route.toString()).apply()
    }

    private fun route(reference: String, now: Long): Record? {
        val value = routes.getString(reference, null) ?: return null
        return Json.parseToJsonElement(value).jsonObject.takeIf { it.str("expires").toLong() > now }
    }

    fun target(reference: String): ReplyTarget? {
        if (!validToken(reference)) return null
        val route = route(reference, System.currentTimeMillis()) ?: return null
        val endpoint = route.str("endpoint")
        if (keys(endpoint) == null || Endpoints.load(storage).saved.none { it.id == endpoint }) return null
        return ReplyTarget(endpoint, route.str("session"))
    }

    private fun register(bearer: String, keys: Record, token: String) {
        val body = obj("management" to keys.str("management"), "delivery" to keys.str("delivery"), "token" to token)
        request(bearer, body)
    }

    private fun request(bearer: String, body: Record? = null) {
        val request = Request.Builder().url("https://push.limpidd.com/v1/registrations")
            .header("Authorization", "Bearer $bearer")
        if (body == null) request.delete() else request.post(body.toString().toRequestBody("application/json".toMediaType()))
        relay.newCall(request.build()).execute().use { check(it.isSuccessful) }
    }

    private fun currentToken() = Tasks.await(FirebaseMessaging.getInstance().token, 15, TimeUnit.SECONDS)

    fun refresh(token: String? = null) {
        background.launch {
            runCatching {
                val registrations = Endpoints.load(storage).saved.mapNotNull { keys(it.id) }
                if (registrations.isEmpty() || !configured()) return@launch
                val current = token ?: currentToken()
                for (keys in registrations) runCatching { register(keys.str("management"), keys, current) }
            }
        }
    }

    override fun disable(endpoint: String) {
        val keys = keys(endpoint) ?: return
        storage.saveToken("push:$endpoint", null)
        val editor = routes.edit()
        for (ref in routes.all.keys) if (route(ref, System.currentTimeMillis())?.str("endpoint") == endpoint) {
            manager.cancel(ref, 1)
            editor.remove(ref)
        }
        editor.apply()
        background.launch { runCatching { request(keys.str("management")) } }
    }

    @Composable
    fun Settings(endpoint: String) {
        if (!configured()) return
        key(endpoint) {
            var enabled by remember { mutableStateOf(keys(endpoint) != null) }
            var dialog by remember { mutableStateOf(false) }
            var secret by remember { mutableStateOf("") }
            var busy by remember { mutableStateOf(false) }
            var error by remember { mutableStateOf("") }
            val scope = rememberCoroutineScope()
            fun close() { dialog = false; secret = ""; error = "" }
            fun enable() {
                if (!manager.areNotificationsEnabled()) {
                    error = "Allow notifications in Android settings first."
                    return
                }
                busy = true
                scope.launch {
                    val keys = obj("delivery" to randomKey(), "management" to randomKey())
                    val enrollment = secret.trim()
                    try {
                        withContext(Dispatchers.IO) { register(enrollment, keys, currentToken()) }
                        storage.saveToken("push:$endpoint", keys.toString())
                        enabled = true
                        close()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { error = "Could not register. Check your enrollment key and connection." }
                    finally { busy = false }
                }
            }
            val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
                if (allowed) enable() else error = "Notifications were not allowed."
            }
            SettingsGroup {
                SettingsRow("Reply notifications", if (enabled) "On for this daemon" else "Off for this daemon",
                    Modifier.fillMaxWidth().clickable(role = Role.Switch) { dialog = true }) { SettingsSwitch(enabled) }
            }
            if (dialog) SettingsDialog("Reply notifications", { if (!busy) close() }, text = {
                Text(if (enabled) "Stop notifications from this daemon?" else
                    "Notify me when messages sent from this phone finish. Uses Firebase and push.limpidd.com. No conversation text is sent.")
                if (!enabled) OutlinedTextField(secret, { secret = it }, singleLine = true, enabled = !busy,
                    label = { Text("Relay enrollment key") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }, confirmButton = {
                TextButton(enabled = !busy && (enabled || secret.isNotBlank()), onClick = {
                    if (enabled) { disable(endpoint); enabled = false; close() }
                    else if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else enable()
                }) { Text(if (enabled) "Disable" else if (busy) "Connecting…" else "Enable") }
            }, dismissButton = { TextButton(enabled = !busy, onClick = ::close) { Text("Cancel") } })
        }
    }
}

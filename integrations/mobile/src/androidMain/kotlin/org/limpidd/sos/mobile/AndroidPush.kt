package org.limpidd.sos.mobile

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val registrationLock = Mutex()
internal const val ReplyChannel = "replies"
private const val PromptShown = "prompt-shown"
internal enum class ReplyPermission { Ask, On, Off }

internal fun replyPermission(asked: Boolean, runtimePermission: Boolean, appEnabled: Boolean, channelEnabled: Boolean?) = when {
    !asked && channelEnabled == null && !(runtimePermission && appEnabled) -> ReplyPermission.Ask
    appEnabled && channelEnabled != false -> ReplyPermission.On
    else -> ReplyPermission.Off
}

private val relay by lazy {
    OkHttpClient.Builder().followRedirects(false).callTimeout(8, TimeUnit.SECONDS).build()
}
private fun randomKey() = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

// The service and activity have different AndroidStorage instances.
// Listen before POST: FCM can beat the HTTP response back to the phone.
internal object PushVerification {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()

    fun receive(nonce: String, challenge: String) {
        if (validToken(challenge)) pending[nonce]?.complete(challenge)
    }

    suspend fun sync(existing: Record?, token: String, post: (Record) -> Int): Record? {
        if (existing != null && register(existing, token, false, post)) return null
        val fresh = obj("delivery" to randomKey(), "management" to randomKey())
        register(fresh, token, true, post)
        return fresh
    }

    // Only a missing registration can trigger a fresh enrollment. Never reuse a revoked grant.
    suspend fun register(keys: Record, token: String, create: Boolean, post: (Record) -> Int): Boolean {
        val nonce = randomKey()
        val body = JsonObject(keys + obj("token" to token, "nonce" to nonce, "create" to create))
        val reply = CompletableDeferred<String>()
        pending[nonce] = reply
        try {
            val status = post(body)
            if (!create && status == 204) return true
            if (!create && status == 401) return false
            check(status == 202)
            val proof = withTimeoutOrNull(30_000) { reply.await() } ?: error("Verification timed out")
            check(post(JsonObject(body + obj("proof" to proof))) == 204)
            return true
        } finally {
            pending.remove(nonce)
        }
    }
}

internal class AndroidPush(private val context: Context, private val storage: MobileStorage) : ReplyPush {
    var onFlowRegistration: (String) -> Unit = { ReplyMessagingService.active?.flowPushRegistered(it) }
    private val routes = context.getSharedPreferences("reply-routes", Context.MODE_PRIVATE)
    private val prompt = context.getSharedPreferences("reply-permission", Context.MODE_PRIVATE)
    private val manager = context.getSystemService(NotificationManager::class.java)
    private fun keys(endpoint: String) = storage.token("push:$endpoint")?.let { Json.parseToJsonElement(it).jsonObject }
    private fun configured() = FirebaseApp.getApps(context).any { it.name == FirebaseApp.DEFAULT_APP_NAME }

    private fun permission() = replyPermission(prompt.getBoolean(PromptShown, false), Build.VERSION.SDK_INT >= 33,
        manager.areNotificationsEnabled(), manager.getNotificationChannel(ReplyChannel)?.let { it.importance != NotificationManager.IMPORTANCE_NONE })

    fun allowed() = configured() && permission() == ReplyPermission.On

    // Re-evaluate the open discussion when enrollment completes or Android permissions change.
    private var registered by mutableStateOf(emptySet<String>())

    override fun canWatch(target: ReplyTarget, turn: String): Boolean {
        if (target.endpoint !in registered) return false
        val now = System.currentTimeMillis()
        return routes.all.keys.none { ref ->
            val item = route(ref, now)
            item?.str("turn") == turn && item.str("endpoint") == target.endpoint && item.str("session") == target.session
        }
    }

    override fun watched(reference: String, turn: String) {
        val item = route(reference, System.currentTimeMillis()) ?: return
        routes.edit().putString(reference, JsonObject(item + obj("turn" to turn)).toString()).apply()
    }

    override fun prepare(target: ReplyTarget): Record? {
        if (!allowed()) return null
        val keys = keys(target.endpoint) ?: return null
        val reference = randomKey()
        bind(reference, target)
        return obj("reference" to reference, "delivery" to keys.str("delivery"))
    }

    override fun prepareFlows(endpoint: String): Record? {
        if (!allowed()) return null
        val keys = keys(endpoint) ?: return null
        val references = List(FlowPushBatchSize) { randomKey() }
        bindRoutes(references, ReplyTarget(endpoint, "", flows = true))
        return obj("delivery" to keys.str("delivery"), "references" to references)
    }

    override fun clearFlowNotification(endpoint: String) =
        ReplyNotifications.clear(context, ReplyTarget(endpoint, "", flows = true))

    // First messages get a session ID only once the daemon starts the turn.
    override fun bind(reference: String, target: ReplyTarget) = bindRoutes(listOf(reference), target)

    private fun bindRoutes(references: List<String>, target: ReplyTarget) {
        val now = System.currentTimeMillis()
        val editor = routes.edit()
        for (old in routes.all.keys) if (route(old, now) == null) editor.remove(old)
        val route = obj("endpoint" to target.endpoint, "session" to target.session, "flows" to target.flows,
            "expires" to now + 86_400_000L).toString()
        for (reference in references) editor.putString(reference, route)
        editor.apply()
    }

    private fun route(reference: String, now: Long): Record? {
        val value = routes.getString(reference, null) ?: return null
        return Json.parseToJsonElement(value).jsonObject.takeIf { it.str("expires").toLong() > now }
    }

    override fun observe(target: ReplyTarget, title: String, visible: Boolean) {
        val now = System.currentTimeMillis()
        val editor = routes.edit()
        var tracked = false
        for (ref in routes.all.keys) {
            val item = route(ref, now)
            if (item == null) { editor.remove(ref); continue }
            if (item.str("endpoint") != target.endpoint || item.str("session") != target.session) continue
            tracked = true
            if (title.isNotBlank() && item.str("title") != title) {
                editor.putString(ref, JsonObject(item + obj("title" to title.take(200))).toString())
            }
        }
        editor.apply()
        if (tracked && visible) ReplyNotifications.clear(context, target)
    }

    fun receive(reference: String, controller: MobileController?) {
        if (!allowed()) return
        val target = target(reference) ?: return
        val item = route(reference, System.currentTimeMillis()) ?: return
        if (item.flag("received")) return
        routes.edit().putString(reference, JsonObject(item + obj("received" to true)).toString()).apply()
        if (controller?.viewing(target) == true) return
        ReplyNotifications.show(context, target, reference, item.str("title"), item.long("expires") ?: return)
    }

    fun target(reference: String): ReplyTarget? {
        if (!validToken(reference)) return null
        val route = route(reference, System.currentTimeMillis()) ?: return null
        val endpoint = route.str("endpoint")
        if (keys(endpoint) == null || Endpoints.load(storage).saved.none { it.id == endpoint }) return null
        return if (route.flag("flows")) ReplyTarget(endpoint, "", flows = true, flowReference = reference)
            else ReplyTarget(endpoint, route.str("session"))
    }

    private fun request(bearer: String, body: Record? = null): Int {
        val request = Request.Builder().url("https://push.limpidd.com/v1/registrations")
            .header("Authorization", "Bearer $bearer")
        if (body == null) request.delete() else request.post(body.toString().toRequestBody("application/json".toMediaType()))
        return relay.newCall(request.build()).execute().use { it.code }
    }

    private fun currentToken() = Tasks.await(FirebaseMessaging.getInstance().token, 15, TimeUnit.SECONDS)

    override fun profileAdded() = refresh()

    fun refresh(token: String? = null) {
        if (!configured() || !prompt.getBoolean(PromptShown, false)) return
        background.launch {
            // Permission callbacks, resume, pairing and FCM token rotation can overlap.
            registrationLock.withLock {
                val profiles = Endpoints.load(storage).saved
                registered = if (allowed()) profiles.mapNotNull { profile ->
                    profile.id.takeIf { keys(it) != null }
                }.toSet() else emptySet()
                if (profiles.isEmpty()) return@launch
                if (!allowed()) {
                    withContext(Dispatchers.Main) {
                        if (!allowed()) profiles.forEach { runCatching { disable(it.id) } }
                    }
                    return@launch
                }
                val current = token ?: runCatching { currentToken() }.getOrNull() ?: return@launch
                for (profile in profiles) runCatching { sync(profile.id, current) }
            }
        }
    }

    private suspend fun sync(endpoint: String, token: String) {
        if (!allowed()) return
        val fresh = PushVerification.sync(keys(endpoint), token) { request(it.str("management"), it) } ?: return
        // A profile may have been removed while the silent challenge was in flight.
        withContext(Dispatchers.Main) {
            if (allowed() && Endpoints.load(storage).saved.any { it.id == endpoint }) {
                storage.saveToken("push:$endpoint", fresh.toString())
                registered = registered + endpoint
                onFlowRegistration(endpoint)
            } else background.launch { runCatching { request(fresh.str("management")) } }
        }
    }

    override fun disable(endpoint: String) {
        registered = registered - endpoint
        val keys = keys(endpoint) ?: return
        storage.saveToken("push:$endpoint", null)
        val editor = routes.edit()
        for (ref in routes.all.keys) {
            val item = route(ref, System.currentTimeMillis())
            if (item == null) editor.remove(ref)
            else if (item.str("endpoint") == endpoint) {
                if (!item.flag("flows")) {
                    manager.cancel(ref, 1) // Legacy per-reference notification.
                    ReplyNotifications.clear(context, ReplyTarget(endpoint, item.str("session")), ref)
                }
                editor.remove(ref)
            }
        }
        editor.apply()
        clearFlowNotification(endpoint)
        background.launch { runCatching { request(keys.str("management")) } }
    }

    @Composable
    fun FirstLaunch() {
        if (!configured()) return
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }
        var first by remember { mutableStateOf(!prompt.getBoolean(PromptShown, false)) }
        if (!first) return
        val runtimePermission = Build.VERSION.SDK_INT >= 33
        fun finish(accept: Boolean) {
            // Android 8–12 have no runtime permission. A refusal starts the channel
            // muted; only Android settings control its importance thereafter.
            val importance = if (!runtimePermission && !accept) NotificationManager.IMPORTANCE_NONE
                else NotificationManager.IMPORTANCE_HIGH
            if (manager.getNotificationChannel(ReplyChannel) == null) {
                manager.createNotificationChannel(NotificationChannel(ReplyChannel, "Replies", importance))
            }
            prompt.edit().putBoolean(PromptShown, true).apply()
            first = false
            if (accept && runtimePermission && !manager.areNotificationsEnabled()) {
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else refresh()
        }
        // Preserve the system choice on upgrades from the per-profile UI.
        if (permission() != ReplyPermission.Ask) {
            LaunchedEffect(Unit) { finish(false) }
            return
        }
        SosTheme {
            SettingsDialog("Reply notifications", { finish(false) }, text = {
                Text("Notify you about replies to messages sent from this phone and flow updates you’ve requested?")
            }, confirmButton = {
                TextButton(onClick = { finish(true) }) { Text("Yes") }
            }, dismissButton = { TextButton(onClick = { finish(false) }) { Text("No") } })
        }
    }
}

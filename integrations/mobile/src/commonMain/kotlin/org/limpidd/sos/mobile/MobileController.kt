package org.limpidd.sos.mobile

import io.ktor.client.HttpClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val MaxFlowStringBytes = 512 * 1024

internal class MobileController(
    private val storage: MobileStorage,
    private val client: HttpClient = daemonHttpClient(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val dial: suspend (String, String) -> WireConnection = { url, token -> openWire(client, url, token) },
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val portal = PortalClient(client)
    private val mutable = MutableStateFlow(MobileState(Endpoints.load(storage)))
    val state = mutable.asStateFlow()
    private val s get() = mutable.value
    private fun update(change: (MobileState) -> MobileState) { mutable.value = change(s) }
    private var connection: WireConnection? = null
    private var worker: Job? = null
    private var connectionCandidate: Job? = null
    private var retryCandidate: (() -> Unit)? = null
    private var reconnectWait: CompletableDeferred<Unit>? = null
    // Turn and queue revisions must also be unique across devices and app restarts.
    private val requestPrefix = "mobile-${Random.nextLong().toULong().toString(16)}-"
    private var serial = 0L
    private val replies = mutableMapOf<String, Reply>()
    private var legacyCrewmates = false
    private var crewmateRefresh: Job? = null
    private var crewmateRefreshPending = false
    private var unseenSessions = emptySet<String>()
    private var flowRevision = -1L
    private var watchedFlowRevision = -1L
    private var flowPushEnabled = false
    private var flowPushRenewal: TimeMark? = null
    private var flowPushRevision = -1L
    private val historyRequests = mutableMapOf<String, HistoryRequest>()
    private val transfers = mutableMapOf<String, HistoryTransfer>()
    private var pageRequest: String? = null
    private val laterMessages = mutableListOf<Record>()
    private var sendId: String? = null
    private var sentReference = ""
    // Keep one live turn per daemon profile and conversation, never in UI or saved state.
    private class Steering(val turn: String, val token: String)
    private val steering = mutableMapOf<ReplyTarget, Steering>()
    val notificationTap = MutableStateFlow<ReplyTarget?>(null)
    private var openingFlow: Job? = null

    fun viewing(target: ReplyTarget) = foreground && discussionVisible && s.sessionReady && s.latest &&
        target.session.isNotBlank() && s.endpoint == target.endpoint && s.sessionId == target.session

    private fun observeReplies() {
        if (s.sessionId.isBlank()) return
        val target = ReplyTarget(s.endpoint, s.sessionId)
        runCatching { storage.push?.observe(target, s.session.str("title"), viewing(target)) }
        acknowledgeVisibleRun()
    }

    private fun acknowledgeVisibleRun() {
        // Android can restore the notified job before we know the tap should open Inbox.
        if (notificationTap.value?.flows == true || openingFlow?.isActive == true) return
        if (s.restoring || !viewing(ReplyTarget(s.endpoint, s.sessionId))) return
        s.flowRun?.takeIf { it.unreadResult }?.let(::readFlow)
    }

    fun canWatchReply(target: ReplyTarget, turn: String) = storage.push?.canWatch(target, turn) == true

    fun watchReply(target: ReplyTarget, turn: String) = task {
        fun current() = s.endpoint == target.endpoint && s.sessionId == target.session &&
            s.work == Work.RUNNING && turn.isNotBlank() && s.replyWatchId == turn
        if (!current() || !s.sessionReady || s.requestingWatch || !canWatchReply(target, turn)) return@task
        val push = storage.push ?: return@task
        val route = push.prepare(target) ?: throw IllegalStateException("Reply notifications are unavailable on this phone.")
        observeReplies()
        update { it.copy(requestingWatch = true) }
        try {
            val ack = ask("message.watch", "sessionId" to target.session, "replyWatchId" to turn, "replyPush" to route)
            check(ack.kind == "message.watched") { "The daemon did not confirm the notification." }
            push.watched(route.str("reference"), turn)
            if (current()) update { it.copy(replyWatchId = "", requestingWatch = false) }
        } finally {
            if (current()) update { it.copy(requestingWatch = false) }
        }
    }

    fun openReply(target: ReplyTarget, openDiscussion: () -> Unit = {}, openInbox: () -> Unit = {}) = task {
        // A cold start may already be restoring a different saved profile.
        connectionCandidate?.join()
        val profile = s.endpoints.saved.find { it.id == target.endpoint } ?: return@task
        fun inbox() {
            discussionVisible(false)
            openInbox()
        }
        suspend fun discussion(id: String) {
            require(id.isNotBlank()) { "The connection closed before the conversation was identified. Open it from the drawer." }
            if (s.sessionId != id) attach(id)
            else if (!s.latest) loadPage("latest", clean = true)
            openDiscussion()
        }
        fun navigate() = task {
            if (target.flows) openingFlow = currentCoroutineContext().job
            val ready = withTimeoutOrNull(30_000) {
                state.first { it.endpoint == target.endpoint && it.connected && !it.historyBusy && !it.restoring }
            }
            require(ready != null) { "Could not open the reply. Try reconnecting." }
            if (!target.flows) discussion(target.session)
            else if (!s.agentFlows || !flowPushEnabled || target.flowReference.isEmpty()) inbox()
            else flowOperation("flow.list", waitIfBusy = true, onFailure = { message ->
                inbox()
                update { it.copy(flowError = message) }
            }) { source ->
                // Resolve the event, not the latest unread job or the agent's current settings.
                val reply = requestFlowState(source, "flow.list", "flowPushReference" to target.flowReference)
                    ?: return@flowOperation
                val runId = reply.str("flowPushRunId")
                val run = s.flowState.runs.find { it.id == runId && !it.humanValidation }
                if (runId.isBlank() || run == null || run.sessionId.isBlank()) inbox()
                else discussion(run.sessionId)
            }?.join()
        }
        if (s.endpoint == target.endpoint && (s.connected || s.connecting)) navigate()
        else select(profile) { navigate() }
    }
    private var preparingSession = ""
    private var auxiliaryId: String? = null
    private var foreground = true
    private var discussionVisible = true
    private var idleSince = TimeSource.Monotonic.markNow()
    private var didRecap = false
    private val parkedInput = mutableMapOf<DraftTarget, UnsentInput>()
    private var dictation: Job? = null
    private val reviewInput = MutableStateFlow<Map<ReviewDraftTarget, Draft>>(emptyMap())
    val reviewDrafts = reviewInput.asStateFlow()

    private data class Reply(val kind: String, val result: CompletableDeferred<Record>, val flow: FlowTransfer?)
    private data class DraftTarget(val endpoint: String, val session: String, val workspace: String, val crewmate: CrewmateChat? = null)
    private data class UnsentInput(val draft: Draft = Draft(), val uncertain: Boolean = false)

    private class HistoryRejected(message: String) : IllegalStateException(message)

    private data class HistoryRequest(
        val result: CompletableDeferred<HistoryPage>, val session: String,
        val install: ((HistoryPage) -> Unit)? = null,
        val purpose: String = "page", val group: String = "", val item: Int? = null,
        val allowImplementationChild: Boolean = false,
    )

    init {
        scope.launch {
            var previous: MobileState? = null
            state.collect { current ->
                val old = previous
                if (old == null || old.endpoint != current.endpoint || old.session != current.session ||
                    old.sessionReady != current.sessionReady || old.latest != current.latest) observeReplies()
                else if (old.flowState !== current.flowState || old.restoring != current.restoring) acknowledgeVisibleRun()
                previous = current
            }
        }
        scope.launch {
            while (isActive) {
                delay(1_000)
                if (!foreground || !discussionVisible || s.busy || s.explainingTurn.isNotEmpty() || !s.canCompose || s.completedDive || s.sessionId.isEmpty() || s.implementationView) {
                    idleSince = TimeSource.Monotonic.markNow()
                } else if (!didRecap && s.latest && !s.info.flag("last_history_is_recap") &&
                    s.records.lastOrNull { it.str("role") != "system" }?.flag("recap") != true &&
                    idleSince.elapsedNow().inWholeMinutes >= 5) {
                    summarize(recap = true)
                }
            }
        }
    }

    fun start() { s.endpoints.saved.firstOrNull { it.id == s.endpoints.selected }?.let { select(it) } }
    fun foreground(value: Boolean) {
        val resumed = value && !foreground
        foreground = value
        if (resumed) {
            observeReplies()
            if (flowPushEnabled && flowPushRenewal?.hasPassedNow() == true) listFlows()
        }
        if (!value) dictation?.cancel()
        idleSince = TimeSource.Monotonic.markNow()
        if (!resumed || s.connected || s.endpoints.selected.isEmpty() || connectionCandidate?.isActive == true) return
        // Wake a pending retry instead of racing the existing connection worker.
        reconnectWait?.let { it.complete(Unit); return }
        if (!s.connecting && worker?.isActive != true) start()
    }
    fun discussionVisible(value: Boolean) {
        discussionVisible = value
        if (value) observeReplies()
        idleSince = TimeSource.Monotonic.markNow()
    }

    fun close() {
        retryCandidate = null
        steering.clear()
        val current = connection
        connection = null
        scope.cancel()
        if (current == null) client.close()
        else CoroutineScope(Dispatchers.Default).launch { try { current.close(true) } finally { client.close() } }
    }

    fun error(message: String) = update { it.copy(failure = message) }
    fun clearError() = update { it.copy(failure = "", notice = "") }
    fun task(block: suspend () -> Unit): Job = scope.launch {
        try { block() } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error(e.message ?: "The request could not be completed.") }
    }

    private class Target(val profile: Endpoint, var access: DaemonAccess, var changed: Boolean = false)

    fun connect(name: String, rawUrl: String, providedToken: String, onConnected: () -> Unit = {}) =
        select(Endpoint(name, rawUrl), providedToken, onConnected = onConnected)

    fun select(endpoint: Endpoint, providedToken: String = "", inEditor: Boolean = false, onConnected: () -> Unit = {}) {
        attempt(inEditor, onConnected) {
            val url = normalizedEndpoint(endpoint.url)
            val name = if (endpoint.portal == null) checkedDirectName(endpoint.directName, url) else ""
            val profile = endpoint.copy(directName = name, url = url)
            val token = providedToken.trim()
            val access = if (token.isEmpty()) DaemonAccess.load(storage, profile) else {
                require(profile.portal == null && validToken(token)) { "Enter the 64-character lowercase hexadecimal daemon token." }
                DaemonAccess(token)
            }
            Target(profile, access, changed = token.isNotEmpty())
        }
    }

    fun signIn(origin: String, username: String, password: String, editing: Endpoint? = null, onConnected: () -> Unit = {}) {
        attempt(inEditor = true, onConnected, pairing = true) {
            val (profile, access) = portal.pair(origin, username, password, ::progress)
            if (editing != null && editing.id != profile.id) {
                revokeDevice(profile, access.deviceKey)
                throw ConnectionFailure("The portal account or daemon changed. Add a new connection instead.", false)
            }
            Target(profile, access, changed = true)
        }
    }

    private fun checkedDirectName(name: String, url: String): String {
        val label = name.trim()
        require(label.length in 1..80 && label.none(Char::isISOControl) &&
            s.endpoints.saved.none { it.portal == null && it.url != url && it.name.equals(label, ignoreCase = true) }) { "Choose a unique connection name (1–80 characters)." }
        return label
    }

    private fun progress(label: String) = update { it.copy(connectionLabel = label) }

    private fun attempt(inEditor: Boolean, onConnected: () -> Unit, pairing: Boolean = false, prepare: suspend () -> Target) {
        if (connectionCandidate?.isActive == true) return
        connectionCandidate = task {
            dismissConnectionError()
            update { it.copy(connecting = true, connectingInEditor = inEditor, failure = "", connectionLabel = "Connecting…") }
            var pending: Target? = null
            try {
                val target = prepare()
                if (pairing) pending = target
                val profile = target.profile
                val id = profile.id
                val (candidate, info) = try {
                    open(target, pairing)
                } catch (e: ConnectionFailure) {
                    if (inEditor) throw e
                    // A failed profile switch must retry the candidate, not the still-active daemon.
                    retryCandidate = { attempt(false, onConnected) { target } }
                    update { it.copy(connectionError = e.message ?: "We couldn’t reach your daemon.") }
                    return@task
                }
                var accepted = false
                try {
                    val previous = s.endpoints.saved.find { it.id == id }
                    val saved = profile.copy(pins = previous?.pins.orEmpty(), lastSession = previous?.lastSession.orEmpty(),
                        legacyTags = previous?.legacyTags.orEmpty())
                    val config = s.endpoints.copy(selected = id, saved = s.endpoints.saved.filterNot { it.id == id } + saved)
                    val original = if (target.changed) storage.token(id) else null
                    if (target.changed) storage.saveToken(id, target.access.encode())
                    try { storage.savePreferences(config.encode()) }
                    catch (e: Exception) {
                        if (target.changed) storage.saveToken(id, original)
                        throw e
                    }
                    pending = null
                    target.changed = false
                    val same = s.endpoint == id
                    withContext(NonCancellable) {
                        val old = connection
                        connection = null
                        worker?.cancelAndJoin()
                        restoreUnconfirmed(disconnected = true)
                        failInFlight()
                        update { it.copy(connected = false, permission = emptyRecord, question = emptyRecord, answering = false, work = Work.IDLE) }
                        old?.close(notify = true)
                    }
                    if (!same) {
                        if (s.unavailableSession.isEmpty()) parkInput()
                        preparingSession = ""
                        val input = if (saved.lastSession.isEmpty()) parkedInput.remove(DraftTarget(id, "", info.str("workspace"))) ?: UnsentInput()
                            else UnsentInput()
                        mutable.value = MobileState(config, endpoint = id, draft = input.draft, uncertainSend = input.uncertain)
                    } else update { it.copy(endpoints = config) }
                    accepted = true
                    if (original != null && original != target.access.encode()) steering.keys.removeAll { it.endpoint == id }
                    worker = scope.launch { runConnection(target, candidate, info) }
                    if (previous == null) storage.push?.profileAdded()
                    if (pairing && original != null) scope.launch { revokeDevice(profile, DaemonAccess.deviceKey(original)) }
                    onConnected()
                } finally {
                    if (!accepted) withContext(NonCancellable) { candidate.close(notify = true) }
                }
            } finally {
                update { it.copy(connecting = false, connectingInEditor = false, connected = connection != null, connectionLabel = if (connection != null) "Connected" else "Not connected") }
                pending?.let { revokeDevice(it.profile, it.access.deviceKey) }
            }
        }
    }

    private suspend fun revokeDevice(profile: Endpoint, key: String) {
        if (key.isEmpty()) return
        val revoked = withContext(NonCancellable) {
            withTimeoutOrNull(3_000) { runCatching { portal.revoke(profile, key) }.isSuccess }
        }
        if (revoked != true) update { it.copy(notice = "Could not confirm device removal. Check the SOS Mobile keys in the portal.") }
    }

    suspend fun setPinned(endpoint: String, id: String, pinned: Boolean, ifUnset: Boolean = false) {
        check(s.endpoint == endpoint) { "Daemon changed. Try again." }
        ask("session.set_pinned", "sessionId" to id, "pinned" to pinned, "ifUnset" to ifUnset)
        if (s.endpoints.saved.any { it.id == endpoint && id in it.pins }) {
            updateProfile(endpoint) { it.copy(pins = it.pins - id) }.join()
        }
    }

    suspend fun setTags(endpoint: String, id: String, tags: Set<String>) {
        check(s.endpoint == endpoint) { "Daemon changed. Try again." }
        ask("session.set_tags", "sessionId" to id, "tags" to tags)
        if (s.endpoints.saved.any { it.id == endpoint && id in it.legacyTags }) {
            updateProfile(endpoint) { it.copy(legacyTags = it.legacyTags - id) }
        }
    }

    suspend fun addTags(endpoint: String, id: String, tags: Set<String>) {
        check(s.endpoint == endpoint) { "Daemon changed. Try again." }
        // Unlike an individual Save this does not accept or discard local drafts.
        ask("session.add_tags", "sessionId" to id, "tags" to tags)
    }

    fun forgetConversation(endpoint: String, id: String) = updateProfile(endpoint) {
        steering.remove(ReplyTarget(endpoint, id))
        it.copy(pins = it.pins - id, legacyTags = it.legacyTags - id)
    }

    private fun updateProfile(endpoint: String, change: (Endpoint) -> Endpoint) = task {
        val config = s.endpoints.copy(saved = s.endpoints.saved.map { if (it.id == endpoint) change(it) else it })
        storage.savePreferences(config.encode())
        update { it.copy(endpoints = config) }
    }

    // Persist only confirmed view changes, never an in-flight attach or a draft.
    private fun updateSession(change: (MobileState) -> MobileState) {
        val next = change(s)
        val profile = next.endpoints.saved.find { it.id == next.endpoint }
        if (profile == null || next.unavailableSession.isNotEmpty() || profile.lastSession == next.sessionId) {
            mutable.value = next
            return
        }
        val config = next.endpoints.copy(saved = next.endpoints.saved.map {
            if (it.id == profile.id) it.copy(lastSession = next.sessionId) else it
        })
        mutable.value = try {
            storage.savePreferences(config.encode())
            next.copy(endpoints = config)
        } catch (_: Exception) {
            next.copy(notice = "Could not remember this conversation on this device.")
        }
    }

    fun stopWatchingSessions() {
        if (s.catalogUpdate != null) update { it.copy(catalogUpdate = null) }
        // Flows and Crewmates share the session watch, including while the drawer is closed.
        if (s.agentFlows || s.crewmates) return
        val socket = connection ?: return
        task { if (connection === socket) transmit(requestId(), "session.unwatch", emptyArray()) }
    }

    fun clearCrewmateError() = update { it.copy(crewmateError = null) }

    fun listCrewmates() = crewmateRequest("crewmate.list")

    fun deleteCrewmate(owner: Crewmate) = crewmateRequest("crewmate.delete", "crewmateId" to owner.id,
        "revision" to owner.revision, "permanent" to true)

    private fun refreshCrewmates() {
        if (!s.crewmates) return
        if (s.crewmateBusy || crewmateRefresh?.isActive == true) crewmateRefreshPending = true
        else requestCrewmate("crewmate.list", emptyArray(), background = true) {}
    }

    fun crewmateRequest(kind: String, vararg fields: Pair<String, Any?>, onSuccess: (String) -> Unit = {}) =
        requestCrewmate(kind, fields, background = false, onSuccess = onSuccess)

    private fun requestCrewmate(kind: String, fields: Array<out Pair<String, Any?>>, background: Boolean, onSuccess: (String) -> Unit) {
        val source = connection ?: return
        if (!s.crewmates || s.crewmateBusy || !kind.startsWith("crewmate.")) return
        // A watch refresh must not disable text fields or take focus away from an edit.
        // An explicit request returns a full snapshot too, so it can supersede an in-flight read.
        if (!background) {
            crewmateRefresh?.cancel()
            crewmateRefresh = null
            update { it.copy(crewmateBusy = true, crewmateError = null) }
        }
        val operation = task {
            if (source !== connection) return@task
            try {
                val request = obj(*fields)
                if (kind == "crewmate.mcps") {
                    val owner = s.crewmateCatalog.crewmates.find { it.id == request.str("crewmateId") }
                    require(!legacyCrewmates && owner?.disabledMcps != null) { "Crewmate MCP controls are unavailable." }
                }
                val reply = ask(kind, *fields)
                if (source !== connection) return@task
                val snapshot = reply.obj("state")
                require(snapshot[snapshot.crewmatesKey] is JsonArray && snapshot["flows"] is JsonArray) { "Incomplete Crewmate catalog." }
                val id = reply.crewmateId()
                val before = reply.str("before")
                require(before == request.str("before") && (before.isEmpty() || id == request.str("crewmateId"))) {
                    "Unexpected Logbook page."
                }
                val catalog = s.crewmateCatalog.merge(CrewmateCatalog.parse(snapshot), id, before)
                if (kind == "crewmate.save") require(id.isNotBlank() && catalog.crewmates.any { it.id == id } &&
                    ("crewmateId" !in request || id == request.str("crewmateId"))) { "Crewmate save was not confirmed." }
                if (kind == "crewmate.delete") require(snapshot["crewmates"] is JsonArray &&
                    snapshot.items("crewmates").none { it.str("id") == request.str("crewmateId") }) {
                    "Permanent deletion was not confirmed."
                }
                installCrewmates(catalog)
                onSuccess(id)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (source === connection && (!background || s.crewmateError == null))
                    update { it.copy(crewmateError = e.message ?: "Could not load Crewmates.") }
            } finally {
                if (source === connection && currentCoroutineContext().isActive) {
                    if (background) crewmateRefresh = null else update { it.copy(crewmateBusy = false) }
                    // Coalesce watched changes, including those concurrent with a rejected edit. Never replay the edit.
                    if (crewmateRefreshPending) {
                        crewmateRefreshPending = false
                        refreshCrewmates()
                    }
                }
            }
        }
        if (background) crewmateRefresh = operation
    }

    private fun installCrewmates(catalog: CrewmateCatalog) {
        val owners = catalog.crewmates.mapTo(mutableSetOf()) { it.id }
        val previous = s.crewmateCatalog
        if (previous.crewmates.any { it.id !in owners }) {
            val removed = previous.conversationIds - catalog.conversationIds
            parkedInput.keys.removeAll { target ->
                target.endpoint == s.endpoint && (target.session in removed ||
                    target.workspace == s.crewmateWorkspace && target.crewmate != null && target.crewmate.crewmateId !in owners)
            }
        }
        // The catalog can arrive before session.reset. A new, unsent chat has no attachment to reset at all.
        if (s.crewmateChat != null && s.crewmateId !in owners && !s.restoring) resetConversation(s.info)
        update { it.copy(crewmateCatalog = catalog, crewmateChat = catalog.chat(it.discussionId) ?: it.crewmateChat)
            .withCrewmateSignals() }
    }

    private fun MobileState.withCrewmateSignals(): MobileState {
        if (!crewmates) return this
        val unread = mutableSetOf<String>()
        val waiting = mutableSetOf<String>()
        for (crewmate in crewmateCatalog.crewmates) for (chat in crewmate.dives + crewmate.sessions) {
            if (chat.sessionId in unseenSessions) unread += chat.sessionId
            if (chat.awaitingInput ||
                sessionActivity.obj(chat.sessionId).str("waitingFor").isNotBlank() ||
                sessionActivity.obj(chat.navigationSessionId).str("waitingFor").isNotBlank()) waiting += chat.sessionId
        }
        return copy(unreadDives = unread, waitingDives = waiting)
    }

    suspend fun openCrewmate(crewmateId: String, direct: Boolean, sessionId: String = "") {
        val source = connection ?: return
        if (!s.crewmates) return
        val target = CrewmateChat(crewmateId, direct)
        require(crewmateId.isNotBlank() && s.crewmateCatalog.crewmates.any { it.id == crewmateId }) { "Crewmate unavailable." }
        if (sessionId.isNotEmpty()) {
            require(s.crewmateCatalog.chat(sessionId) == target) { "Conversation unavailable for this Crewmate." }
            if (sessionId != s.sessionId) attach(sessionId)
            return
        }
        freshSession()
        check(connection === source && s.crewmates && s.sessionId.isEmpty() && !s.info.flag("ephemeral") &&
            s.crewmateCatalog.crewmates.any { it.id == crewmateId }) {
            "Could not start a persistent Crewmate conversation."
        }
        val input = parkedInput.remove(DraftTarget(s.endpoint, "", s.crewmateWorkspace, target)) ?: UnsentInput()
        update { it.copy(crewmateChat = target, draft = input.draft, uncertainSend = input.uncertain) }
    }

    suspend fun leaveCrewmate() {
        if (s.crewmateId.isNotEmpty()) restoreEmptyChat(temporary = false)
    }

    fun listFlows() = flowRequest("flow.list")
    fun flowPushRegistered(endpoint: String) = task {
        if (!flowPushEnabled || s.endpoint != endpoint) return@task
        val source = connection
        state.first { !it.flowBusy }
        if (source !== connection || s.endpoint != endpoint) return@task
        flowPushRenewal = null
        listFlows()
    }

    // Refresh one-use routes before they run out, without sending a delivery key on every list.
    private fun flowPush(): Record? {
        if (!flowPushEnabled || (flowPushRenewal?.hasNotPassedNow() == true && flowRevision - flowPushRevision < FlowPushBatchSize / 2)) return null
        return runCatching { storage.push?.prepareFlows(s.endpoint) }.getOrNull()
    }

    fun saveFlow(flow: Flow, onSaved: (String) -> Unit = {}) {
        if (!s.flowSwitch && flow.switchSupport) {
            update { it.copy(flowError = "Update the daemon to save Switch nodes.") }
            return
        }
        if (!s.flowCrewmateCheck && flow.crewmateCheckSupport) {
            update { it.copy(flowError = "Update the daemon to save Crewmate Check nodes.") }
            return
        }
        if (!s.flowHumanValidation && flow.stages.any { stage -> stage.any { it.humanValidation } }) {
            update { it.copy(flowError = "Update the daemon to save human validation nodes.") }
            return
        }
        if (!s.flowTriggers && flow.stages.any { stage -> stage.any { it.trigger != null } }) {
            update { it.copy(flowError = "Update the daemon to save trigger conditions.") }
            return
        }
        if (!s.flowTimers && flow.stages.any { stage -> stage.any { it.trigger?.hasTimers == true } }) {
            update { it.copy(flowError = "Update the daemon to save trigger timers.") }
            return
        }
        if (!s.flowModelSelection && flow.stages.any { stage -> stage.any { it.selection != null } }) {
            update { it.copy(flowError = "Update the daemon to save agent model settings.") }
            return
        }
        val memorySupport = s.flowState.defaultMemoryMode != null
        if (!memorySupport && flow.stages.any { stage -> stage.any { it.memoryMode != null } }) {
            update { it.copy(flowError = "Update the daemon to save agent memory settings.") }
            return
        }
        flowRequest("flow.save", "flow" to flow.payload(memorySupport), onSuccess = onSaved)
    }

    fun exportFlow(flowId: String, onFailure: (String) -> Unit, onExported: (String) -> Unit) {
        if (!s.flowSharing || flowId.isBlank()) return
        flowOperation("flow.export", onFailure = onFailure) { source ->
            val reply = requestFlowState(source, "flow.export", "flowId" to flowId) ?: return@flowOperation
            val blueprint = reply["blueprint"] as? JsonPrimitive
            check(blueprint != null && blueprint.isString && blueprint.content.isNotBlank()) { "Missing flow string." }
            onExported(blueprint.content)
        }
    }

    fun importFlow(text: String, onFailure: (String) -> Unit, onImported: (String) -> Unit) {
        if (!s.flowSharing) return
        flowOperation("flow.import", onFailure = onFailure) { source ->
            val blueprint = text.trim()
            require(blueprint.isNotEmpty()) { "Paste a flow string." }
            require(blueprint.length <= MaxFlowStringBytes && blueprint.encodeToByteArray().size <= MaxFlowStringBytes) {
                "The flow string exceeds 512 KiB."
            }
            val reply = requestFlowState(source, "flow.import", "blueprint" to blueprint) ?: return@flowOperation
            val id = reply.str("flowId")
            check(id.isNotBlank() && s.flowState.flows.any { it.id == id }) { "The daemon did not confirm the imported flow." }
            onImported(id)
        }
    }

    fun triggerFlow(batch: FlowBatch) {
        if (!s.flowTriggers || s.flowBusy || !batch.canTrigger || batch.runIds.isEmpty() || batch !in s.flowState.batches) return
        flowRequest("flow.trigger", "flowId" to batch.flowId, "agentId" to batch.agentId, "runIds" to batch.runIds)
    }
    fun submitFlow(flowId: String, request: String, onSubmitted: () -> Unit = {}) =
        flowRequest("flow.submit", "flowId" to flowId, "request" to request.trim()) { onSubmitted() }
    fun readFlow(job: FlowRun) = flowRequest("flow.read", "runId" to job.id, "status" to job.status)
    fun clearFlowNotifications(jobs: List<FlowRun>) {
        if (s.flowBusy || jobs.isEmpty()) return
        flowOperation("flow.read") { source ->
            // Recheck each displayed result against the latest reply without adding newer arrivals.
            for (job in jobs) {
                if (job !in s.flowState.clearableNotifications) continue
                if (requestFlowState(source, "flow.read", "runId" to job.id, "status" to job.status) == null) break
            }
        }
    }

    fun removeFlow(flow: Flow) {
        if (s.flowBusy || !flow.canDelete || flow !in s.flowState.flows) return
        flowRequest("flow.remove", "flowId" to flow.id)
    }

    fun saveFlowRetention(policy: FlowRetention, onSaved: () -> Unit) {
        if (!s.flowRetention || s.flowBusy || s.flowState.retention == null || !policy.age.valid) return
        flowRequest("flow.retention", "amount" to policy.age.amount, "unit" to policy.age.unit, "automatic" to policy.automatic) { onSaved() }
    }

    fun purgeFlowConversations(age: JobAge, onDeleted: (Int) -> Unit) {
        if (!s.flowRetention || s.flowBusy || s.flowState.retention == null || !age.valid) return
        flowOperation("flow.purge") { source ->
            val reply = requestFlowState(source, "flow.purge", "amount" to age.amount, "unit" to age.unit, "confirmed" to true)
                ?: return@flowOperation
            val deleted = reply.int("deleted")
            require(deleted != null && deleted >= 0 && reply["deleted"] == JsonPrimitive(deleted)) { "Missing deletion count." }
            onDeleted(deleted)
        }
    }

    fun deleteFlowRun(runId: String) = deleteFlowRuns(setOf(runId))

    fun deleteFlowRuns(runIds: Set<String>, visible: (FlowState) -> List<FlowRun> = { it.runs }, onDeleted: () -> Unit = {}) {
        if (s.flowBusy || runIds.isEmpty()) return
        val eligible = visible(s.flowState).filter { it.canDelete }.mapTo(mutableSetOf()) { it.id }
        if (!eligible.containsAll(runIds)) return
        flowOperation("flow.delete") { source ->
            // Each reply replaces the dashboard, including eligibility for the next job.
            for (id in runIds) {
                check(visible(s.flowState).any { it.id == id && it.canDelete }) {
                    "The selected jobs changed. Review the remaining selection."
                }
                requestFlowState(source, "flow.delete", "runId" to id) ?: return@flowOperation
            }
            onDeleted()
        }
    }

    fun queueFlow(run: FlowRun) {
        if (s.flowRun?.id != run.id || s.sessionId != run.sessionId || !s.canQueue || s.sendDeadline?.hasNotPassedNow() == true) return
        val draft = s.draft.copy(commands = false)
        if (draft.text.isBlank() || draft.attachments.isNotEmpty() || !s.queued?.attachments.isNullOrEmpty()) return
        changeQueue(s.queued?.followedBy(draft) ?: draft)
    }

    fun decideFlow(run: FlowRun, approved: Boolean, fromInbox: Boolean = false, onDecided: () -> Unit = {}) {
        fun eligible() = if (fromInbox) s.canDecideFromInbox(run) && run in s.flowState.runs else s.waitingValidation == run
        if (s.flowBusy || !eligible()) return
        val draft = if (fromInbox) null else s.decisionDraft()
        val target = currentDraftTarget()
        flowOperation("flow.decide") { source ->
            if (!eligible()) return@flowOperation
            if (!fromInbox) clearError()
            val extra: Array<Pair<String, Any?>> = when {
                fromInbox -> arrayOf("inbox" to true)
                draft != null -> arrayOf("text" to draft.text)
                else -> emptyArray()
            }
            val reply = requestFlowState(source, "flow.decide", "runId" to run.id, "sessionId" to run.sessionId,
                "approved" to approved, *extra)
            val expected = if (approved) "success" else "failure"
            check(reply != null && s.flowState.runs.any {
                it.id == run.id && it.sessionId == run.sessionId && !it.awaitingDecision && it.status == expected
                    && (draft == null || it.decisionText == draft.text)
            }) { "The daemon did not confirm the decision." }
            if (draft != null) {
                // The composer may have changed or been parked while awaiting the decision.
                if (currentDraftTarget() == target && s.draft == draft) update { it.copy(draft = Draft(), uncertainSend = false) }
                else if (parkedInput[target]?.draft == draft) parkedInput.remove(target)
            }
            if (s.sessionReady && s.sessionId == run.sessionId) onDecided()
        }
    }

    fun chatFlow(run: FlowRun) = sendFlowTurn(run, chat = true, quick = false)
    fun resumeFlow(run: FlowRun, quick: Boolean = false) = sendFlowTurn(run, chat = false, quick = quick)

    // Follow-ups use message.accepted, not a dashboard snapshot.
    private fun sendFlowTurn(run: FlowRun, chat: Boolean, quick: Boolean) = task {
        val attached = (if (chat) s.waitingValidation?.takeUnless { s.flowBusy } else s.resumableFlowRun) ?: return@task
        if (attached.id != run.id || attached.sessionId != run.sessionId ||
            !s.sessionReady || s.restoring || s.sendingChange || s.sendDeadline?.hasNotPassedNow() == true) return@task
        if (attached.switchNode && attached.switchActivation != run.switchActivation) return@task
        if (quick && (attached.switchNode || attached.status != "error" || s.uncertainSend)) return@task
        // The shortcut never consumes a draft or restores its own label on rejection.
        val draft = s.draft.takeUnless { quick }
        if (draft != null && (draft.text.isBlank() || draft.attachments.isNotEmpty())) return@task
        val fields = mutableListOf("runId" to run.id, "sessionId" to run.sessionId, "text" to (draft?.text ?: "Resume"))
        if (attached.switchNode) {
            fields += "switchActivation" to attached.switchActivation
            update { it.copy(submittedSwitch = attached.id to attached.switchActivation) }
        }
        sendTurn(draft, consumeDraft = !quick) { request ->
            transmit(request, if (chat) "flow.chat" else "flow.resume", fields.toTypedArray())
        }
    }

    private fun flowRequest(kind: String, vararg fields: Pair<String, Any?>, onSuccess: (String) -> Unit = {}) {
        flowOperation(kind, waitIfBusy = kind == "flow.read") { source ->
            requestFlowState(source, kind, *fields)?.let { onSuccess(it.str("flowId")) }
        }
    }

    private fun flowOperation(kind: String, waitIfBusy: Boolean = false, onFailure: ((String) -> Unit)? = null,
                              perform: suspend (WireConnection) -> Unit): Job? {
        val source = connection ?: return null
        if (!s.agentFlows) return null
        return task {
            // Opening an unread result may coincide with a background refresh. Never queue a second submission.
            if (waitIfBusy && s.flowBusy) state.first { !it.flowBusy }
            if (source !== connection || s.flowBusy) return@task
            watchedFlowRevision = -1L
            update { it.copy(flowOperation = kind, flowError = null) }
            try {
                perform(source)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (source !== connection) return@task
                val message = e.message ?: "Could not load flows."
                if (onFailure != null) onFailure(message) else update { it.copy(flowError = message) }
                // Another viewer may have decided first. Refresh without replaying the human action or hiding its error.
                if (kind == "flow.decide") requestFlowState(source, "flow.list")
            } finally {
                if (source === connection) {
                    update { it.copy(flowOperation = "") }
                    if (watchedFlowRevision > flowRevision) {
                        val error = s.flowError
                        if (error == null) listFlows()
                        // Refresh concurrent changes even when our edit failed, without replaying it.
                        else if (kind == "flow.remove" || kind == "flow.retention" || kind == "flow.purge")
                            flowRequest("flow.list") { update { it.copy(flowError = error) } }
                    }
                }
            }
        }
    }

    private suspend fun requestFlowState(source: WireConnection, kind: String, vararg fields: Pair<String, Any?>): Record? {
        if (source !== connection) return null
        val transfer = FlowTransfer()
        val push = if (kind == "flow.list") flowPush() else null
        val reply = if (push == null) ask(kind, *fields, flow = transfer)
            else ask(kind, *fields, "flowPush" to push, flow = transfer)
        val revision = requireNotNull(reply.long("flowRevision")) { "Missing flow revision." }
        val snapshot = transfer.finish(reply)
        if (source !== connection) return null
        if (push != null) {
            flowPushRevision = revision
            flowPushRenewal = TimeSource.Monotonic.markNow() + 12.hours
        }
        if (revision < flowRevision) return null
        flowRevision = revision
        update { it.copy(flowState = snapshot) }
        // One Android notification covers all unread results for this profile, including validation arrivals.
        if (kind == "flow.read" && snapshot.runs.none { it.unreadResult }) {
            runCatching { storage.push?.clearFlowNotification(s.endpoint) }
        }
        return reply
    }

    fun cancelConnect() {
        dismissConnectionError()
        connectionCandidate?.cancel()
        if (connection == null) worker?.cancel()
        update { it.copy(connecting = false, connectionLabel = if (it.connected) "Connected" else "Not connected") }
    }

    fun disconnect(remove: String? = null, deselect: Boolean = false) = task {
        dismissConnectionError()
        if (remove == null || remove == s.endpoint) {
            connectionCandidate?.cancelAndJoin()
            val old = connection
            connection = null
            worker?.cancelAndJoin()
            failInFlight()
            restoreUnconfirmed(disconnected = true)
            old?.close(notify = true)
            update { it.copy(connected = false, connecting = false, restoring = false, connectionLabel = "Not connected", permission = emptyRecord, question = emptyRecord,
                answering = false, historyBusy = false, work = Work.IDLE, retry = emptyRecord, automaticCompaction = false, compactionAttempt = "") }
        }
        if (deselect) {
            val config = s.endpoints.copy(selected = "")
            storage.savePreferences(config.encode())
            if (s.unavailableSession.isEmpty()) parkInput()
            preparingSession = ""
            mutable.value = MobileState(config)
        } else if (remove != null) {
            val profile = s.endpoints.saved.find { it.id == remove } ?: return@task
            val device = if (profile.portal != null) DaemonAccess.deviceKey(storage.token(remove)) else ""
            val config = s.endpoints.copy(selected = s.endpoints.selected.takeUnless { it == remove }.orEmpty(), saved = s.endpoints.saved.filterNot { it.id == remove })
            storage.saveToken(remove, null)
            storage.savePreferences(config.encode())
            parkedInput.keys.removeAll { it.endpoint == remove }
            steering.keys.removeAll { it.endpoint == remove }
            reviewInput.value = reviewInput.value.filterKeys { it.endpoint != remove }
            if (s.endpoint == remove) {
                preparingSession = ""
                mutable.value = MobileState(config)
            } else update { it.copy(endpoints = config) }
            storage.push?.disable(remove)
            revokeDevice(profile, device)
        }
    }

    fun dismissConnectionError() {
        retryCandidate = null
        if (s.waitingToReconnect) worker?.cancel()
        update { it.copy(connectionError = "") }
    }

    fun retry() {
        reconnectWait?.let { it.complete(Unit); return }
        retryCandidate?.let { it(); return }
        val endpoint = s.endpoint.ifEmpty { s.endpoints.selected }
        s.endpoints.saved.firstOrNull { it.id == endpoint }?.let { select(it) }
    }

    private suspend fun open(target: Target, pairing: Boolean = false): Pair<WireConnection, Record> {
        val profile = target.profile
        if (!pairing) {
            // A healthy daemon never needs a portal round-trip, even after app restart.
            try { return handshake(profile.url, target.access.token) }
            catch (e: ConnectionFailure) {
                if (profile.portal == null || (!e.retryable && !e.rejectedToken)) throw e
                if (target.access.deviceKey.isEmpty()) {
                    if (e.rejectedToken) throw ConnectionFailure("Edit the portal connection and sign in again.", false)
                    throw e
                }
                val refreshed = portal.reconnect(profile, target.access.deviceKey, ::progress)
                val renewed = refreshed.token != target.access.token
                if (renewed) target.changed = true
                target.access = refreshed
                if (!renewed) return handshake(profile.url, refreshed.token)
            }
        }
        // A newly issued digest takes time to reach a running worker. Retry the
        // exact same key, never the password or issuance request.
        progress("Connecting…")
        var retries = 0
        while (true) {
            try { return handshake(profile.url, target.access.token) }
            catch (e: ConnectionFailure) {
                if (!e.rejectedToken && !e.retryable) throw e
                if (++retries >= 24) throw ConnectionFailure("The daemon did not accept the new key in time. Try again.")
                delay(minOf(5_000L, retries * 1_000L))
            }
        }
    }

    private suspend fun handshake(url: String, token: String): Pair<WireConnection, Record> {
        val wire = dial(url, token)
        try {
            val ready = withTimeoutOrNull(5_000) { wire.receive() }
                ?: throw ConnectionFailure("The daemon did not send its handshake.")
            if (ready.kind != "daemon.ready" || ready.int("protocolVersion") != ProtocolVersion)
                throw ConnectionFailure("Unsupported daemon handshake. SOS Mobile requires protocol 7.", retryable = false)
            return wire to ready.obj("info")
        } catch (e: Exception) {
            withContext(NonCancellable) { wire.close(notify = false) }
            throw e
        }
    }

    private fun Record.executionMode() = if (str("mode") == "slop") "slop" else "sane"

    private suspend fun runConnection(target: Target, first: WireConnection, firstInfo: Record) {
        fun resumeId() = s.sessionId.ifEmpty { preparingSession }.ifEmpty { s.unavailableSession }.ifEmpty {
            s.endpoints.saved.find { it.id == s.endpoint }?.lastSession.orEmpty()
        }
        var wire = first
        var info = firstInfo
        var retryCeilingMs = 1_000L
        while (currentCoroutineContext().isActive) {
            val connectedAt = TimeSource.Monotonic.markNow()
            val source = wire
            connection = wire
            flowPushEnabled = info.flag("flow_push")
            // Negotiate once per connection. Attached session info can omit capabilities.
            val canonicalCrewmates = info["crewmates"] == JsonPrimitive(true)
            legacyCrewmates = !canonicalCrewmates && info["navigators"] == JsonPrimitive(true)
            val crewmates = canonicalCrewmates || legacyCrewmates
            // Catalogs belong to the launch workspace, not a restored chat or the default worktree.
            val workspace = info.str("configuration_workspace").ifBlank { info.str("workspace") }
            val sameCatalog = crewmates && s.crewmateWorkspace == workspace
            if (s.crewmateChat != null && !sameCatalog) {
                // A reconnect may reach a different launch workspace on the same endpoint.
                // Do not attach the previous dive there or turn its draft into an ordinary send.
                parkInput()
                resetConversation(info)
            }
            val resume = resumeId()
            update { it.copy(connected = true, connecting = false, connectionLabel = "Connected", info = if (resume.isEmpty()) info else it.info,
                mode = if (resume.isEmpty()) info.executionMode() else it.mode,
                crewmates = crewmates, crewmateWorkspace = workspace,
                crewmatePermanentDelete = canonicalCrewmates && info["crewmate_permanent_delete"] == JsonPrimitive(true),
                agentFlows = info.flag("agent_flows"), flowTriggers = info.flag("agent_flows") && info.flag("flow_triggers"),
                flowTimers = info.flag("agent_flows") && info.flag("flow_triggers") && info.flag("flow_timers"),
                flowModelSelection = info.flag("agent_flows") && info["flow_model_selection"] == JsonPrimitive(true),
                flowHumanValidation = info.flag("agent_flows") && info["flow_human_validation"] == JsonPrimitive(true),
                flowCrewmateCheck = info.flag("agent_flows") && info["flow_crewmate_check"] == JsonPrimitive(true),
                flowDecisionText = info.flag("agent_flows") && info["flow_decision_text"] == JsonPrimitive(true),
                flowSwitch = info.flag("agent_flows") && info["flow_switch"] == JsonPrimitive(true),
                flowRetention = info.flag("agent_flows") && info["flow_retention"] == JsonPrimitive(true),
                flowSharing = info.flag("agent_flows") && info["flow_sharing"] == JsonPrimitive(true),
                flowWorkspace = info.str("workspace"),
                historyBusy = resume.isNotEmpty(), restoring = resume.isNotEmpty(), failure = "", connectionError = "") }
            val watch = info.flag("session_watch")
            if ((s.agentFlows && watch) || s.crewmates) {
                val fields = if (watch) arrayOf("watch" to true) else emptyArray()
                task { if (connection === source) transmit(requestId(), "session.list", fields) }
            }
            if (s.agentFlows) listFlows()
            if (s.crewmates) listCrewmates()
            val restore = if (resume.isNotEmpty()) scope.launch {
                try {
                    attach(resume, alreadyLoading = true)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (connection !== source || !s.restoring || resumeId() != resume) return@launch
                    if (e is HistoryRejected && e.message == "Session not found") {
                        // This fresh connection is still unattached. Use the daemon.ready defaults.
                        parkedInput.remove(DraftTarget(s.endpoint, resume, ""))
                        val chat = s.newCrewmateChat
                        val input = if (chat == null) UnsentInput() else unsentInput(uncertain = true)
                        resetConversation(info, input = input, crewmateChat = chat)
                    } else {
                        if (s.unavailableSession.isEmpty()) parkInput()
                        resetConversation(info, unavailable = resume)
                        update { it.copy(connectionError = "Could not restore your conversation. ${e.message.orEmpty()}") }
                    }
                } finally {
                    if (connection === source) update { it.copy(restoring = false) }
                }
            } else null
            val failure = try {
                var burst = 0
                while (true) {
                    dispatch(wire.receive())
                    // A buffered history can deliver many small frames without ever suspending.
                    if (++burst == 16) { burst = 0; yield() }
                }
                @Suppress("UNREACHABLE_CODE")
                ConnectionFailure("The daemon disconnected.")
            } catch (e: CancellationException) { throw e }
            catch (e: ConnectionFailure) { e }
            catch (_: IllegalArgumentException) { ConnectionFailure("Invalid response from the daemon.", retryable = false) }
            catch (_: Exception) { ConnectionFailure("The daemon disconnected.") }
            finally {
                if (connection === wire) {
                    connection = null
                    restore?.cancel()
                    failInFlight()
                    restoreUnconfirmed(disconnected = true)
                    update { it.copy(connected = false, historyBusy = false, restoring = false, permission = emptyRecord, question = emptyRecord,
                        answering = false, retry = emptyRecord, work = Work.IDLE, automaticCompaction = false, compactionAttempt = "") }
                    withContext(NonCancellable) { wire.close(notify = false) }
                } else restore?.cancel()
            }
            if (!failure.retryable) { connectionStopped(failure.message.orEmpty()); return }
            // Match web recovery: keep backing off across short-lived connections.
            if (connectedAt.elapsedNow().inWholeSeconds >= 10) retryCeilingMs = 1_000L
            val label = if (resumeId().isEmpty()) "Connecting to your daemon" else "Restoring your conversation"
            update { it.copy(connecting = true, connectionLabel = label) }
            var next: Pair<WireConnection, Record>? = null
            while (next == null) {
                val wait = CompletableDeferred<Unit>()
                reconnectWait = wait
                val delayMs = Random.nextLong(retryCeilingMs / 2, retryCeilingMs)
                retryCeilingMs = minOf(30_000L, retryCeilingMs * 2)
                try { withTimeoutOrNull(delayMs) { wait.await() } }
                finally {
                    reconnectWait = null
                    update { it.copy(waitingToReconnect = false) }
                }
                currentCoroutineContext().ensureActive()
                update { it.copy(connecting = true, connectionError = "", connectionLabel = label) }
                try { next = open(target) }
                catch (e: ConnectionFailure) {
                    connectionStopped(e.message.orEmpty())
                    if (!e.retryable) return
                    update { it.copy(waitingToReconnect = true) }
                }
            }
            if (target.changed) {
                try { storage.saveToken(target.profile.id, target.access.encode()); target.changed = false }
                catch (_: Exception) {
                    next.first.close(true)
                    connectionStopped("Could not save renewed daemon credentials.")
                    return
                }
            }
            wire = next.first
            info = next.second
        }
    }

    private fun connectionStopped(message: String) = update {
        it.copy(connected = false, connecting = false, connectionLabel = "Disconnected", connectionError = message.ifBlank { "We couldn’t reach your daemon." })
    }

    private fun failInFlight() {
        dictation?.cancel()
        if (s.pendingSessionId != null) update { it.copy(pendingSessionId = null, historyBusy = false) }
        crewmateRefresh?.cancel()
        crewmateRefresh = null
        crewmateRefreshPending = false
        unseenSessions = emptySet()
        if (s.crewmates) update { it.copy(crewmates = false, crewmatePermanentDelete = false, crewmateCatalog = CrewmateCatalog(), crewmateBusy = false,
            crewmateError = null, unreadDives = emptySet(), waitingDives = emptySet(), sessionActivity = emptyRecord) }
        flowRevision = -1L
        watchedFlowRevision = -1L
        flowPushEnabled = false
        flowPushRenewal = null
        if (s.agentFlows) update { it.copy(agentFlows = false, flowTriggers = false, flowTimers = false, flowModelSelection = false,
            flowHumanValidation = false, flowDecisionText = false, flowSwitch = false, flowRetention = false, flowSharing = false,
            flowCrewmateCheck = false,
            flowState = FlowState(), flowOperation = "", flowError = null, submittedSwitch = null) }
        val error = ConnectionFailure("Disconnected before the daemon confirmed the request. Check the current state before retrying.")
        replies.values.toList().forEach { it.result.completeExceptionally(error) }
        historyRequests.values.toList().forEach { it.result.completeExceptionally(error) }
        replies.clear(); historyRequests.clear(); transfers.clear(); laterMessages.clear(); pageRequest = null
    }

    private fun requestId() = "$requestPrefix${++serial}"

    private suspend fun transmit(id: String, kind: String, fields: Array<out Pair<String, Any?>>) {
        val socket = connection ?: throw ConnectionFailure("Not connected to a daemon.")
        try {
            val request = obj("type" to kind, "requestId" to id, *fields)
            socket.send(if (legacyCrewmates) request.legacyCrewmateRequest() else request)
        } catch (e: IllegalArgumentException) { throw e }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            // A failed write does not prove that the daemon didn't receive the request.
            withContext(NonCancellable) { socket.close(notify = false) }
            throw ConnectionFailure("The request could not be confirmed. Check the daemon before trying again.")
        }
    }

    suspend fun ask(kind: String, vararg fields: Pair<String, Any?>, flow: FlowTransfer? = null): Record {
        require(s.crewmates || !kind.startsWith("crewmate.")) { "This daemon does not support Crewmates." }
        require(kind != "crewmate.delete" || s.crewmatePermanentDelete) { "Update the daemon to permanently delete Crewmates." }
        // A catalog update can complete the Dive while a dialog is still open.
        require(!s.completedDive || kind !in setOf("btw.send", "permission.manual", "memory.set", "model.select",
            "reasoning.set", "worktree.switch", "worktree.create", "workspace.switch")) {
            "This action is unavailable on a completed dive."
        }
        require(s.newCrewmateChat == null || kind !in setOf("worktree.switch", "worktree.create", "workspace.switch")) {
            "Send the first message before switching workspaces."
        }
        val id = requestId()
        val deferred = CompletableDeferred<Record>()
        replies[id] = Reply(kind, deferred, flow)
        try {
            transmit(id, kind, fields)
            // An explanation returns only after generation, which can run for the provider's full ten-minute timeout.
            return withTimeoutOrNull(if (kind == "changes.explain") 610_000L else 120_000L) { deferred.await() }
                ?: throw ConnectionFailure("The daemon did not confirm the request. Check the current state before retrying.")
        } finally { replies.remove(id) }
    }

    fun workspaceFiles(target: WorkspaceTarget): ConversationFiles {
        val source = connection
        fun checkTarget() = check(source != null && source === connection && s.workspaceTarget == target) {
            "The workspace changed."
        }
        return ConversationFiles(workspace = { path, offset ->
            // Native video reads come from decoder threads. Keep request IDs and replies on our dispatcher.
            withContext(dispatcher) {
                checkTarget()
                ask("workspace.file", "sessionId" to target.session, "path" to path, "offset" to offset).also { checkTarget() }
            }
        }, attachment = { reference ->
            checkTarget()
            val reply = ask("message.image", "sessionId" to target.session, "messageId" to reference.message, "id" to reference.id)
            withContext(Dispatchers.Default) { reference.bytes(target.session, reply) }.also { checkTarget() }
        })
    }

    suspend fun dictate(target: MobileState, draft: Draft, review: ReviewDraftTarget?, localTranscription: suspend () -> String): String = coroutineScope {
        val source = connection
        fun checkTarget() {
            ensureActive()
            check(foreground && source != null && source === connection && s.sessionReady && !s.archive &&
                s.endpoint == target.endpoint && s.sessionId == target.sessionId && s.info.str("workspace") == target.info.str("workspace") &&
                (if (review == null) s.canCompose && s.newCrewmateChat == target.newCrewmateChat && s.draft == draft else review.endpoint == s.endpoint &&
                    review.session == s.sessionId && (reviewInput.value[review] ?: Draft()) == draft)) {
                "The draft changed. Dictation discarded."
            }
        }
        checkTarget()
        check(dictation == null) { "A dictation is already in progress." }
        dictation = coroutineContext.job
        try {
            val text = localTranscription().trim()
            checkTarget()
            check(text.isNotEmpty()) { "No speech detected." }
            text
        } finally { dictation = null }
    }

    private fun requireModelTarget(target: MobileState) {
        require(s.sessionReady && !s.archive && s.endpoint == target.endpoint && s.sessionId == target.sessionId &&
            s.newCrewmateChat == target.newCrewmateChat) {
            "This conversation is no longer available for model changes."
        }
    }

    suspend fun reasoningLevels(selection: ModelSelection, forFlow: Boolean): List<String> {
        val result = if (forFlow) {
            check(s.flowModelSelection) { "Update the daemon to load agent reasoning levels." }
            ask("reasoning.list", "provider" to selection.provider, "model" to selection.model)
        } else ask("reasoning.list")
        check(result.kind == "reasoning.listed" && selection.matches(result)) { "Could not load reasoning levels for this model." }
        return result.words("levels")
    }

    suspend fun selectReasoning(target: MobileState, level: String): Record {
        requireModelTarget(target)
        val provider = target.info.str("provider")
        val model = target.info.str("model")
        require(s.info.str("provider") == provider && s.info.str("model") == model) {
            "The selected model changed. Choose a reasoning level again."
        }
        return ask("reasoning.set", "provider" to provider, "model" to model, "reasoning" to level).also {
            check(it.kind == "reasoning.updated" && it.obj("info").str("reasoning") == level) { "The daemon did not confirm the reasoning level." }
        }
    }

    suspend fun selectModel(target: MobileState, model: Record, tokens: Long?): Record {
        requireModelTarget(target)
        val fields = mutableListOf<Pair<String, Any?>>("provider" to model.str("provider"), "model" to model.str("model"))
        if (tokens != null) fields += "context_limit" to tokens
        return ask("model.select", *fields.toTypedArray()).also {
            check(it.kind == "model.selected") { "Unexpected model selection response." }
        }
    }

    private suspend fun history(
        kind: String, id: String, vararg fields: Pair<String, Any?>, purpose: String = "page",
        group: String = "", item: Int? = null, pageChange: Boolean = false, install: ((HistoryPage) -> Unit)? = null,
    ): HistoryPage {
        val request = requestId()
        val result = CompletableDeferred<HistoryPage>()
        val source = connection
        var terminal = false
        historyRequests[request] = HistoryRequest(result, id, install, purpose, group, item, allowImplementationChild = kind == "session.attach")
        if (pageChange) { pageRequest = request; laterMessages.clear() }
        try {
            transmit(request, kind, arrayOf("sessionId" to id, *fields))
            val page = withTimeoutOrNull(90_000) { result.await() }
                ?: throw ConnectionFailure("History transfer timed out.")
            terminal = true
            return page
        } catch (e: IllegalStateException) {
            // A correlated request.failed is sent before a transfer starts.
            terminal = transfers[request] == null && result.isCompleted
            throw e
        } finally {
            historyRequests.remove(request)
            transfers.remove(request)
            if (pageRequest == request) { pageRequest = null; laterMessages.clear() }
            if (!terminal && install != null && !pageChange && source != null && source === connection) {
                // Attach/navigation can already have switched the server's view. Do not send to it from stale UI.
                withContext(NonCancellable) { source.close(notify = false) }
            }
        }
    }

    private suspend fun consumeHistory(event: Record, pending: HistoryRequest) {
        val id = event.str("requestId")
        when (event.kind) {
            "request.failed" -> {
                require(id !in transfers) { "A history transfer failed after it started." }
                pending.result.completeExceptionally(HistoryRejected(event.str("error")))
            }
            "session.attach_started" -> {
                val actual = event.str("sessionId")
                val target = event.obj("session")
                val matches = if (pending.purpose == "fork") {
                    actual.isNotBlank() && actual != pending.session && target.str("discussion_id").isEmpty() && s.sessionId == pending.session
                } else actual == pending.session || ((pending.allowImplementationChild || pending.purpose == "branch") &&
                    target.str("discussion_id") == pending.session)
                val purpose = if (pending.purpose == "branch" || pending.purpose == "fork") "page" else pending.purpose
                require(id !in transfers && matches && event.str("purpose") == purpose) { "Unexpected history snapshot." }
                val transfer = HistoryTransfer(event)
                require(transfer.group == pending.group && transfer.activityIndex == pending.item) { "Unexpected activity snapshot." }
                transfers[id] = transfer
                if (pageRequest == id) laterMessages.clear()
            }
            "session.history_chunk", "session.attached" -> {
                val page = requireNotNull(transfers[id]) { "Missing history transfer header." }.accept(event)
                if (page != null) {
                    transfers.remove(id)
                    if (pageRequest == id) pageRequest = null
                    pending.install?.invoke(page)
                    pending.result.complete(page)
                }
            }
        }
    }

    private suspend fun dispatch(event: Record) {
        val kind = event.kind
        val id = event.str("requestId")
        // The catalog belongs to its request, not the currently attached Discussion.
        if (kind == "crewmate.state" || kind == "navigator.state" || replies[id]?.kind?.startsWith("crewmate.") == true) {
            val reply = replies[id]?.takeIf { it.kind.startsWith("crewmate.") } ?: return
            when (kind) {
                "crewmate.state", "navigator.state" -> reply.result.complete(event)
                "request.failed" -> {
                    // The deletion committed. Keep the warning and refresh only the catalog.
                    if (reply.kind == "crewmate.delete" && event.str("code") == "crewmate_cleanup_pending")
                        crewmateRefreshPending = true
                    reply.result.completeExceptionally(IllegalStateException(event.str("error")))
                }
            }
            return
        }
        if (kind == "flow.chunk" || kind == "flow.state") {
            val reply = replies[id] ?: return
            val transfer = reply.flow ?: return
            if (reply.result.isCompleted) return
            if (kind == "flow.chunk") {
                try { transfer.append(event) }
                catch (e: IllegalArgumentException) { reply.result.completeExceptionally(e) }
                return
            }
        }
        if (s.crewmates && kind == "sessions.changed") {
            refreshCrewmates()
            if (event.flag("catalogChanged") && event["sessions"] !is JsonArray) {
                val socket = connection
                task { if (connection === socket) transmit(requestId(), "session.list", emptyArray()) }
            }
        }
        if (s.agentFlows && (kind == "session.listed" || kind == "sessions.changed")) {
            event.long("flowRevision")?.let { revision ->
                if (revision > flowRevision) {
                    watchedFlowRevision = maxOf(watchedFlowRevision, revision)
                    listFlows()
                }
            }
        }
        historyRequests[id]?.let { consumeHistory(event, it); return }
        if (kind in setOf("session.attach_started", "session.history_chunk", "session.attached")) return
        val session = event.str("sessionId")
        if (session.isNotEmpty() && session != s.sessionId && id != sendId && kind in setOf(
                "message.queue_changed", "message.queued", "message.unqueued", "harness.message_arrived", "provider.message_arrived",
                "execution.completed", "execution.failed", "execution.cancelled")) return
        val wait = if (event.str("code") == "send_cooldown") event.long("retryAfterMs") else event.obj("info").long("send_wait_ms")
        if (wait != null) update { it.copy(sendDeadline = sendDeadline(wait)) }
        if (kind !in setOf("session.reset", "provider.selected") && event.obj("info").isNotEmpty())
            update { it.copy(info = JsonObject(it.info + event.obj("info"))) }
        if (kind.startsWith("btw.") && consumeSideThread(event)) return
        when (kind) {
            "session.listed", "sessions.changed" -> update {
                val activity = event.obj("activity")
                // A detached turn may end without sending this client a terminal event.
                if ("activity" in event) steering.keys.removeAll { target ->
                    target.endpoint == it.endpoint && target.session != it.sessionId && !activity.obj(target.session).flag("working")
                }
                val received = TimeSource.Monotonic.markNow()
                val expiries = activity.keys.mapNotNull { id ->
                    activity.obj(id).long("expiresInMs")?.let { id to (received + it.milliseconds) }
                }.toMap()
                if (it.crewmates && event["sessions"] is JsonArray) {
                    unseenSessions = event.items("sessions").mapNotNullTo(mutableSetOf()) { item ->
                        item.str("id").takeIf { id -> id.isNotBlank() && id != it.discussionId && item.flag("unseenCompletion") }
                    }
                }
                val latest = it.copy(sessionActivity = activity, sessionExpiries = expiries).withCrewmateSignals()
                if (kind == "sessions.changed" && event.flag("catalogChanged")) {
                    latest.copy(catalogRevision = it.catalogRevision + 1, catalogUpdate = event.takeIf { it["sessions"] is JsonArray })
                } else latest
            }
            "session.renamed" -> if (event.str("sessionId") == s.sessionId) update {
                it.copy(session = JsonObject(it.session + obj("title" to event.str("title"))))
            }
            "session.created", "message.accepted" -> if (id == sendId || replies[id]?.kind == "implementation.auto_plan") {
                if (id == sendId) bindReply(event.obj("session").str("id"))
                val turn = event.str("replyWatchId")
                if (id == sendId && sentReference.isNotBlank() && turn.isNotBlank()) {
                    runCatching { storage.push?.watched(sentReference, turn) }
                }
                sentReference = ""
                val undo = if (id == sendId && !s.implementationView) acceptedUndo(id, event) else null
                if (id == sendId && s.unconfirmed != null) rememberSteering(event, id, event.obj("session").str("id"))
                sendId = null
                preparingSession = ""
                updateSession { it.copy(session = event.obj("session"), unconfirmed = null, work = Work.RUNNING,
                    turnRequestId = id, retractable = undo, replyWatchId = "", requestingWatch = false) }
                if (kind == "session.created") refreshCrewmates()
            } else if (kind == "message.accepted" && (event.str("turnRequestId").isNotEmpty() || event.str("replyWatchId").isNotEmpty())) {
                // An observer's event must not acknowledge or clear this device's draft.
                steering.remove(ReplyTarget(s.endpoint, s.sessionId))
                update { it.copy(work = Work.RUNNING, turnRequestId = event.str("turnRequestId"), retractable = null,
                    replyWatchId = event.str("replyWatchId"), requestingWatch = false) }
            }
            "message.retracted" -> retracted(event)
            "message.queued", "message.unqueued" -> if (id == s.queueEdit?.requestId && event.str("sessionId") == s.sessionId) queueReply(event)
            "message.queue_changed" -> if (event.str("sessionId") == s.sessionId) {
                val pending = event.obj("queued")
                update { state ->
                    // Clearing the slot can also mean another device recalled it. Only a steer event confirms consumption.
                    state.copy(queueId = pending.str("requestId"), queued = pending.queueDraft(),
                        retractable = state.retractable?.copy(cleared = state.queued.takeIf { pending.isEmpty() }))
                }
                if (event.str("continued").isNotEmpty()) continueTurn(event)
            }
            "execution.preparing" -> {
                // A first turn can have a session ID before its input is accepted.
                if (id == sendId && s.sessionId.isEmpty()) {
                    preparingSession = event.str("sessionId")
                    bindReply(preparingSession)
                }
                update { it.copy(work = Work.PREPARING) }
            }
            "harness.message_arrived", "provider.message_arrived" -> append(event.items("messages"))
            "subsessions.updated" -> if (event.str("sessionId") == s.sessionId) update { state ->
                val summary = event.obj("subsessions")
                state.copy(records = state.records.map { record ->
                    if (record.obj("subsessions").str("turn") == summary.str("turn") ||
                        record.str("role") == "user" && record.str("id") == summary.str("turn"))
                        JsonObject(record + ("subsessions" to summary)) else record
                })
            }
            "execution.command_slow" -> update { state ->
                state.copy(liveShells = state.liveShells.mapValues { (id, shell) ->
                    if (id == event.str("callId")) shell.copy(slow = true) else shell
                })
            }
            "execution.retry" -> update { it.copy(retry = event.activeRetry()) }
            "execution.completed", "execution.failed", "execution.cancelled" -> finishWork(event, kind == "execution.completed")
            "recap.started" -> update { it.copy(work = Work.RECAP) }
            "compaction.started", "compaction.progress" -> {
                val automatic = event.flag("automatic")
                val attempt = event.int("attempt") ?: 1
                val limit = event.int("limit") ?: 3
                update { it.copy(automaticCompaction = automatic,
                    work = if (automatic || it.work == Work.CANCELLING) it.work else Work.COMPACT,
                    compactionAttempt = if (attempt in 2..limit) "$attempt / $limit" else "") }
            }
            "compaction.completed", "compaction.cancelled", "compaction.failed" -> if (event.flag("automatic")) {
                append(event.items("messages")); update { it.copy(automaticCompaction = false, compactionAttempt = "") }
            } else if (id == auxiliaryId) finishWork(event, kind == "compaction.completed")
            "recap.completed", "recap.cancelled" -> if (id == auxiliaryId) finishWork(event, kind == "recap.completed")
            "mode.updated" -> if (replies[id]?.kind == "mode.set" && event.str("mode") == s.pendingMode)
                update { it.copy(mode = event.str("mode")) }
            "session.reset", "provider.selected" -> {
                // Park the draft against the workspace shown before this event, not the new daemon default.
                if (s.unavailableSession.isEmpty()) parkInput()
                // A legacy reset without a mode means Sane, never the previous conversation's mode.
                val info = JsonObject((s.info - "mode") + event.obj("info"))
                val keepDraft = kind == "provider.selected" && s.sessionId.isEmpty() && s.unavailableSession.isEmpty()
                val chat = s.newCrewmateChat.takeIf { keepDraft }
                val workspace = if (chat == null) info.str("workspace") else s.crewmateWorkspace
                val input = if (keepDraft) parkedInput.remove(DraftTarget(s.endpoint, "", workspace, chat)) else null
                resetConversation(info, input = input ?: UnsentInput(), crewmateChat = chat)
            }
            "session.updated" -> if (event.obj("session").isNotEmpty()) updateSession { it.copy(session = event.obj("session")) }
            "worktree.switched" -> {
                val session = s.session.toMutableMap()
                if (event.str("sessionId").isNotEmpty()) session["id"] = JsonPrimitive(event.str("sessionId"))
                if (event.str("workspace").isNotEmpty()) session["workspace"] = JsonPrimitive(event.str("workspace"))
                updateSession { it.copy(session = JsonObject(session), notice = event.str("notice")) }
            }
            "permission.requested" -> update { it.copy(permission = event, answering = false) }
            "permission.resolved", "permission.dismissed" -> {
                val call = event.str("callId")
                update {
                    val matches = it.permission.str("permissionId") == event.str("permissionId")
                    it.copy(permission = if (matches) emptyRecord else it.permission, answering = if (matches) false else it.answering,
                        decisions = if (kind == "permission.resolved" && call.isNotEmpty()) it.decisions + (call to (it.decisions[call].orEmpty() + event)) else it.decisions)
                }
            }
            "permission.manual_updated" -> if (event.str("sessionId") == s.sessionId) update {
                it.copy(manualApprovals = event.obj("states").mapValues { (_, v) -> (v as? JsonPrimitive)?.content == "true" })
            }
            "question.requested", "bash_prompt.requested" -> if (event.str("sessionId") == s.sessionId) update { it.copy(question = event, answering = false) }
            "question.answered", "bash_prompt.answered" -> if (event.str("questionId").isNotEmpty() && event.str("questionId") == s.question.str("questionId")) {
                update { it.copy(question = emptyRecord, answering = false) }
            }
            "permissions.selected" -> update { it.copy(info = JsonObject(it.info + obj("permission_mode" to event.str("mode"),
                "permission_model" to event.obj("model_config"), "permission_confidence" to event.int("confidence")))) }
            "implementation.updated" -> if (event.str("sessionId") == s.sessionId) update {
                it.copy(implementation = event.obj("implementation"), implementationObservedAt = TimeSource.Monotonic.markNow())
            }
            "mcp.restored" -> if (event.words("errors").isNotEmpty()) error(event.words("errors").joinToString("\n"))
            "request.failed" -> {
                if (id == s.queueEdit?.requestId) queueFailed(id, event.str("error"))
                if (id.isNotEmpty() && id == s.retractable?.undoId) update { it.copy(retractable = null, failure = event.str("error")) }
                if (id == sendId || id == auxiliaryId || replies[id]?.kind == "implementation.auto_plan") {
                    restoreUnconfirmed(); update { it.copy(work = Work.IDLE, retry = emptyRecord) }
                    error(event.str("error"))
                }
            }
        }
        replies[id]?.let { reply ->
            if (kind == "request.failed") reply.result.completeExceptionally(IllegalStateException(event.str("error")))
            else if (reply.kind != "implementation.auto_plan" || kind in setOf("message.accepted", "implementation.updated", "execution.cancelled")) reply.result.complete(event)
        }
    }

    // The daemon sends attempt zero to resume normal progress after recovery.
    private fun Record.activeRetry() = obj("retry").takeIf { (it.int("attempt") ?: 0) > 0 } ?: emptyRecord

    private suspend fun consumeSideThread(event: Record): Boolean {
        val request = event.str("requestId")
        if (event.kind in listOf("btw.accepted", "btw.listed")) return false
        if (s.sessionId != event.str("sessionId")) return true
        when (event.kind) {
            "btw.started" -> {
                require(request !in transfers && event.obj("branch").str("id").isNotEmpty()) { "Unexpected side conversation transfer." }
                transfers[request] = HistoryTransfer(event)
            }
            "btw.chunk", "btw.finished" -> {
                val transfer = transfers[request] ?: return true
                transfer.accept(event)?.let { page ->
                    transfers.remove(request)
                    val thread = SideThread(transfer.branch, page.messages)
                    update { it.copy(threads = it.threads + (thread.branch.str("id") to thread)) }
                }
            }
            "btw.retry" -> {
                val branch = event.str("branchId")
                s.threads[branch]?.let { thread -> update { it.copy(threads = it.threads + (branch to thread.copy(retry = event.activeRetry()))) } }
            }
        }
        return true
    }

    fun editDraft(text: String, commands: Boolean = true) = update { it.copy(draft = it.draft.copy(text = text, commands = commands)) }
    fun editReviewDraft(target: ReviewDraftTarget, draft: Draft) {
        reviewInput.update { if (draft.text.isEmpty()) it - target else it + (target to draft) }
    }
    fun addAttachment(asset: DraftAttachment) {
        val draft = s.draft.copy(attachments = s.draft.attachments + asset)
        try { draft.checkedMessageText(); update { it.copy(draft = draft) } }
        catch (e: IllegalArgumentException) { error(e.message.orEmpty()) }
    }
    fun removeAttachment(index: Int) = update {
        it.copy(draft = it.draft.copy(attachments = it.draft.attachments.filterIndexed { i, _ -> i != index }))
    }

    fun saveAnnotation(target: WorkspaceTarget, source: AnnotationSource, png: ByteArray, replacing: IndexedValue<ImageAsset>?): String? {
        if (target != s.annotationTarget) return "This conversation is no longer available for annotation."
        val draft = s.draft
        val attachments = draft.attachments.toMutableList()
        if (replacing != null && attachments.getOrNull(replacing.index) !== replacing.value) {
            return "The attachment changed. Open it again to annotate it."
        }
        return try {
            val image = source.flattened(png)
            if (replacing == null) attachments.add(image) else attachments[replacing.index] = image
            val edited = draft.copy(attachments = attachments)
            edited.checkedMessageText()
            update { it.copy(draft = edited) }
            null
        } catch (e: IllegalArgumentException) {
            e.message ?: "Could not add the annotated image."
        }
    }

    private fun acceptedUndo(requestId: String, event: Record): RetractableSend? {
        val draft = s.unconfirmed ?: return null
        val remaining = event.long("retractMs")?.coerceAtMost(5_000) ?: return null
        val deadline = sendDeadline(remaining) ?: return null
        scope.launch {
            delay(remaining)
            val current = s.retractable
            if (current?.requestId == requestId && current.undoId.isEmpty()) update { it.copy(retractable = null) }
        }
        return RetractableSend(requestId, deadline, draft, event.str("messageId"))
    }

    fun retract(messageId: String) = task {
        val undo = s.retractable ?: return@task
        if (!s.sessionReady || undo.undoId.isNotEmpty() || undo.messageId != messageId || messageId.isBlank() || undo.deadline.hasPassedNow()) return@task
        val id = requestId()
        update { it.copy(retractable = undo.copy(undoId = id)) }
        try {
            transmit(id, "message.retract", arrayOf("sessionId" to s.sessionId, "afterRequestId" to undo.requestId))
        } catch (e: Exception) {
            if (s.retractable?.undoId == id) update { it.copy(retractable = null) }
            throw e
        }
    }

    private fun retracted(event: Record) {
        val session = event.str("sessionId")
        val message = event.str("messageId")
        if (session != s.sessionId || session.isEmpty() || message.isEmpty()) return
        val id = event.str("requestId")
        val undo = if (id.isEmpty()) null else s.retractable?.takeIf { it.undoId == id && it.messageId == message } ?: return
        steering.remove(ReplyTarget(s.endpoint, session))
        val before = HistoryWindow(s.records, s.page).beforeTurn(message)
        val reload = before == null && s.latest || before?.let { it.records.isEmpty() && it.page.flag("hasOlder") } == true
        val draft = if (undo == null) s.draft else listOfNotNull(undo.draft, s.pending, s.draft).reduce(Draft::followedBy)
        laterMessages.clear()
        update { state ->
            val retained = if (before == null) state else state.withHistory(before)
            retained.copy(work = Work.IDLE, turnRequestId = "", retractable = null, replyWatchId = "", requestingWatch = false,
                queued = null, queueId = "", queueEdit = null, draft = draft, retry = emptyRecord,
                automaticCompaction = false, compactionAttempt = "", permission = emptyRecord, question = emptyRecord,
                answering = false, liveShells = emptyMap(), detailsEpoch = state.detailsEpoch + 1)
        }
        if (reload || pageRequest != null) task {
            state.first { !it.historyBusy }
            if (s.sessionReady && s.sessionId == session) loadPage("latest", clean = true)
        }
    }

    fun unqueue(revision: String) {
        if (s.flowRun != null && !s.canQueue) return
        if (s.sessionReady && !s.sendingChange && s.queued != null && revision.isNotEmpty() && s.queueId == revision) changeQueue()
    }

    private fun changeQueue(replacement: Draft? = null) {
        val id = requestId()
        val fields = mutableListOf<Pair<String, Any?>>("sessionId" to s.sessionId, "previousQueueId" to s.queueId)
        if (s.turnRequestId.isNotBlank()) fields += "afterRequestId" to s.turnRequestId
        if (replacement != null) {
            try { fields += messageFields(replacement) }
            catch (e: IllegalArgumentException) { error(e.message.orEmpty()); return }
            fields += "interpretCommands" to replacement.commands
            if (s.flowRun == null && s.sessionId.isNotEmpty()) runCatching { storage.push?.prepare(ReplyTarget(s.endpoint, s.sessionId)) }.getOrNull()?.let {
                fields += "replyPush" to it
            }
        }
        update { it.copy(queueEdit = QueueEdit(id, it.draft.takeIf { replacement != null }, replacement),
            draft = if (replacement == null) it.draft else Draft()) }
        val source = connection
        task {
            if (connection !== source || s.queueEdit?.requestId != id) return@task
            // A transport failure closes the socket. Reconcile with the live revision on reattach.
            try { transmit(id, if (replacement == null) "message.unqueue" else "message.queue", fields.toTypedArray()) }
            catch (e: IllegalArgumentException) { queueFailed(id, e.message.orEmpty()) }
        }
    }

    private fun queueFailed(id: String, reason: String) {
        val edit = s.queueEdit?.takeIf { it.requestId == id } ?: return
        update { it.copy(queueEdit = null, draft = edit.addition?.followedBy(it.draft) ?: it.draft, failure = reason) }
    }

    private fun queueReply(event: Record) {
        val edit = s.queueEdit ?: return
        val continued = event.str("continued")
        when {
            continued.isNotEmpty() -> continueTurn(event)
            "queueError" in event -> queueFailed(edit.requestId, event.str("queueError"))
            event.kind == "message.unqueued" -> update { it.copy(queueEdit = null, queueId = "", queued = null,
                draft = it.queued?.followedBy(it.draft) ?: it.draft) }
            else -> update { it.copy(queueEdit = null, queueId = edit.requestId, queued = edit.replacement) }
        }
    }

    private fun rememberSteering(event: Record, turn: String, session: String = s.sessionId) {
        val target = ReplyTarget(s.endpoint, session)
        val token = event["steeringToken"] as? JsonPrimitive
        if (session.isNotBlank() && turn.startsWith(requestPrefix) && !s.implementationView && s.flowRun == null &&
            token?.isString == true && validToken(token.content)) {
            steering[target] = Steering(turn, token.content)
        } else steering.remove(target)
    }

    private fun continueTurn(event: Record) = update {
        val id = event.str("continued")
        rememberSteering(event, id)
        it.copy(work = Work.RUNNING, turnRequestId = id, queued = null, queueId = "", retractable = null,
            queueEdit = it.queueEdit?.takeUnless { edit -> edit.requestId == id })
    }

    fun submit() {
        val draft = s.draft
        if (!s.canCompose || draft.blank || s.sendingChange || s.explainingTurn.isNotEmpty()) return
        if (s.sendDeadline?.hasNotPassedNow() == true) return
        if (s.busy) {
            if (s.uncertainSend) { error("Review the unconfirmed draft before submitting it on an idle conversation."); return }
            if (!s.canQueue) { error("This turn does not support pending messages."); return }
            changeQueue(s.queued?.followedBy(draft) ?: draft)
            return
        }
        val target = currentDraftTarget()
        task { if (currentDraftTarget() == target) sendDraft(draft, consumeDraft = true) }
    }

    fun decideDive(dive: CrewmateConversation, accepted: Boolean) = task {
        val pending = s.pendingDiveValidation ?: return@task
        val draft = s.draft
        if (pending.sessionId != dive.sessionId || pending.validationId != dive.validationId ||
            s.sendingChange || s.explainingTurn.isNotEmpty() || s.sendDeadline?.hasNotPassedNow() == true ||
            draft.attachments.isNotEmpty()) return@task
        val fields = mutableListOf("sessionId" to dive.sessionId, "validationId" to dive.validationId,
            "verdict" to if (accepted) "accepted" else "refused", "mode" to s.mode)
        if (draft.text.isNotBlank()) fields += "text" to draft.checkedMessageText()
        sendTurn(draft, consumeDraft = true, validationId = dive.validationId) { request ->
            transmit(request, "dive.decide", fields.toTypedArray())
        }
    }

    private fun bindReply(session: String) {
        if (sentReference.isNotEmpty() && session.isNotBlank() && s.sessionId.isEmpty()) {
            runCatching { storage.push?.bind(sentReference, ReplyTarget(s.endpoint, session)) }
        }
    }

    private fun messageFields(draft: Draft): MutableList<Pair<String, Any?>> {
        val text = draft.checkedMessageText()
        val skills = if (draft.commands) skillChain(draft.text, s.info.items("skills")) else emptyList()
        require(!draft.commands || !draft.text.trimStart().startsWith('/') || skills.isNotEmpty()) { "Unknown command or skill. Type / to see suggestions." }
        val fields = mutableListOf<Pair<String, Any?>>("text" to text)
        if (skills.isNotEmpty()) fields += "skills" to skills
        val images = draft.images
        if (images.isNotEmpty()) fields += "images" to images.map { it.payload() }
        return fields
    }

    private suspend fun sendDraft(draft: Draft, consumeDraft: Boolean = false, plan: Boolean = false) {
        require(s.canCompose && !s.busy && s.pendingMode == null) { "Wait for the current work to finish." }
        val fields = messageFields(draft)
        if (s.sessionId.isNotBlank() && (s.crewmateChat != null || s.session.flag("dive") || s.session.flag("voyage")))
            fields += "expectedSessionId" to s.sessionId
        s.newCrewmateChat?.let { target ->
            require(!plan && !s.implementationView && !s.info.flag("ephemeral") && s.sessionId.isEmpty() &&
                s.crewmates && s.crewmateCatalog.crewmates.any { it.id == target.crewmateId }) {
                "Start a Crewmate conversation in a new, persistent Discussion."
            }
            fields += "crewmateId" to target.crewmateId
            if (target.direct) fields += "crewmateSession" to true
        }
        sendTurn(draft.takeUnless { plan }, consumeDraft) { request ->
            fields += "mode" to if (plan) "sane" else s.mode
            if (plan) fields += "implementation_request" to true
            else if (!s.implementationView) fields += "retractable" to true
            if (!plan && s.crewmateChat == null) runCatching { storage.push?.prepare(ReplyTarget(s.endpoint, s.sessionId)) }.getOrNull()?.let {
                fields += "replyPush" to it
                sentReference = it.str("reference")
                observeReplies()
            }
            transmit(request, "message.send", fields.toTypedArray())
        }
    }

    private suspend fun sendTurn(draft: Draft?, consumeDraft: Boolean, validationId: String? = null, send: suspend (String) -> Unit) {
        val request = requestId()
        sendId = request
        sentReference = ""
        didRecap = false
        idleSince = TimeSource.Monotonic.markNow()
        update { it.copy(work = Work.SENDING, unconfirmed = draft, uncertainSend = false,
            turnRequestId = request, retractable = null, submittedDiveValidation = validationId,
            draft = if (consumeDraft) Draft() else it.draft, failure = "", retry = emptyRecord,
            groupDetails = emptyMap(), itemDetails = emptyMap(), decisions = emptyMap(), detailsEpoch = it.detailsEpoch + 1,
            records = it.records.map { record -> if (record.str("role") == "activity") JsonObject(record - "activities") else record }) }
        try {
            if (!s.latest) loadPage("latest", clean = true)
            if (sendId != request) return
            send(request)
        } catch (e: Exception) {
            if (sendId == request) {
                restoreUnconfirmed(disconnected = e is ConnectionFailure)
                update { it.copy(work = Work.IDLE) }
            }
            throw e
        }
    }

    fun setMode(mode: String) = task { if (!s.implementationView && s.sessionReady && s.pendingMode == null) awaitMode(mode) }

    suspend fun awaitMode(mode: String) {
        check(!s.implementationView && s.sessionReady && s.pendingMode == null) { "Mode change unavailable." }
        // Don't send a draft in the previous mode while the daemon is confirming the switch.
        update { it.copy(pendingMode = mode) }
        try {
            val result = ask("mode.set", "mode" to mode)
            check(result.kind == "mode.updated" && result.str("mode") == mode && s.mode == mode) { "Mode change was not confirmed." }
        } finally { update { it.copy(pendingMode = null) } }
    }

    fun summarize(recap: Boolean) = task {
        if (s.completedDive) return@task
        require(s.canCompose && !s.busy && s.sessionId.isNotBlank()) { "Open an idle conversation first." }
        val id = requestId()
        auxiliaryId = id
        didRecap = didRecap || recap
        update { it.copy(work = if (recap) Work.RECAP else Work.COMPACT, compactionAttempt = "", failure = "") }
        try { transmit(id, if (recap) "session.recap" else "session.compact", emptyArray()) }
        catch (e: Exception) { auxiliaryId = null; update { it.copy(work = Work.IDLE) }; throw e }
    }

    fun cancel() = task {
        if (s.work == Work.CANCELLING || !s.busy) return@task
        val before = s.work
        update { it.copy(work = Work.CANCELLING) }
        try {
            val reply = ask("execution.cancel")
            if (s.work == Work.CANCELLING && (reply.kind == "execution.cancel_ignored" || (s.constructing && before == Work.IDLE)))
                update { it.copy(work = before) }
        }
        catch (e: Exception) { if (s.work == Work.CANCELLING) update { it.copy(work = before) }; throw e }
    }

    fun replyPermission(id: String, choice: String) = task {
        val source = connection
        if (id.isEmpty() || s.answering || s.historyBusy || s.permission.str("permissionId") != id || source == null) return@task
        update { it.copy(answering = true) }
        try { ask("permission.reply", "permissionId" to id, "decision" to choice) }
        catch (e: Exception) {
            if (connection === source && s.permission.str("permissionId") == id) update { it.copy(answering = false) }
            throw e
        }
    }

    fun replyQuestion(id: String, choice: Int? = null, values: Record? = null) = task {
        val question = s.question
        val source = connection
        if (id.isEmpty() || question.str("questionId") != id || s.answering || s.historyBusy || source == null) return@task
        val bash = question.kind == "bash_prompt.requested"
        val reply = choice != null || values != null
        val kind = (if (bash) "bash_prompt" else "question") + (if (reply) ".reply" else ".reject")
        val fields = mutableListOf<Pair<String, Any?>>("questionId" to id)
        if (reply) fields += if (bash) "values" to values else "choice" to choice
        update { it.copy(answering = true) }
        try {
            ask(kind, *fields.toTypedArray())
            if (connection === source && s.question == question) update { it.copy(question = emptyRecord, answering = false) }
        } finally {
            if (connection === source && s.question == question) update { it.copy(answering = false) }
        }
    }

    private fun append(messages: List<Record>) {
        if (messages.isEmpty()) return
        if (pageRequest != null) laterMessages += messages
        update { state ->
            val undo = state.retractable
            val user = if (undo != null && undo.messageId.isEmpty()) messages.firstOrNull {
                it.str("role") == "user" && !it.str("id").startsWith("steer_")
            } else null
            val live = state.copy(unseenReply = null, liveShells = state.liveShells.withShellEvents(messages), retractable = when {
                undo?.cleared != null && messages.any { it.str("role") == "user" && it.str("id").startsWith("steer_") } ->
                    undo.copy(draft = undo.draft.followedBy(undo.cleared), cleared = null)
                user != null -> undo?.copy(messageId = user.str("id"))
                else -> undo
            })
            if (!state.latest || state.implementationView && state.constructing) live
            else live.withHistory(HistoryWindow(state.records, state.page).append(messages)).copy(retry = emptyRecord)
        }
    }

    private fun MobileState.withHistory(window: HistoryWindow): MobileState {
        if (groupDetails.isEmpty() && itemDetails.isEmpty()) return copy(records = window.records, page = window.page)
        val groups = window.records.filter { it.str("role") == "activity" }.mapTo(mutableSetOf()) { it.str("id") }
        return copy(records = window.records, page = window.page, groupDetails = groupDetails.filterKeys { it in groups },
            itemDetails = itemDetails.filterKeys { it.first in groups })
    }

    private fun finishWork(event: Record, success: Boolean) {
        append(event.items("messages"))
        if (sendId != null) restoreUnconfirmed()
        auxiliaryId = null
        val continued = if (event.kind == "execution.completed") event.str("continued") else ""
        rememberSteering(event, continued)
        update { it.copy(work = if (continued.isEmpty()) Work.IDLE else Work.RUNNING,
            turnRequestId = continued, replyWatchId = "", requestingWatch = false,
            retractable = it.retractable.takeIf { continued.isEmpty() },
            liveShells = emptyMap(),
            permission = emptyRecord, question = emptyRecord, answering = false,
            retry = emptyRecord, automaticCompaction = false, compactionAttempt = "", queued = null, queueId = "",
            queueEdit = it.queueEdit?.takeUnless { edit -> edit.requestId == continued },
            draft = if ("queueError" in event) it.queued?.followedBy(it.draft) ?: it.draft else it.draft,
            notice = when { success || it.currentDive != null -> ""; event.kind.endsWith("cancelled") -> "Execution cancelled."; else -> it.notice }) }
        val errors = listOf(event.str("queueError"), if (success) "" else event.str("error")).filter(String::isNotBlank)
        if (errors.isNotEmpty()) error(errors.joinToString("\n"))
        idleSince = TimeSource.Monotonic.markNow()
    }

    private fun unsentInput(uncertain: Boolean = false, live: Record = emptyRecord): UnsentInput {
        // An acknowledgement may have been lost even though the revision is live or already running.
        val addition = s.queueEdit?.takeUnless {
            it.requestId == live.obj("queued").str("requestId") || it.requestId == live.str("turnRequestId")
        }?.addition
        return UnsentInput(listOfNotNull(s.unconfirmed, addition, s.draft).reduce(Draft::followedBy),
            s.uncertainSend || (uncertain && (s.unconfirmed != null || addition != null)))
    }

    private fun currentDraftTarget(): DraftTarget {
        val session = s.sessionId.ifEmpty { preparingSession }
        if (session.isNotEmpty()) return DraftTarget(s.endpoint, session, "")
        val workspace = if (s.newCrewmateChat == null) s.info.str("workspace") else s.crewmateWorkspace
        return DraftTarget(s.endpoint, "", workspace, s.newCrewmateChat)
    }

    private fun parkInput(target: DraftTarget = currentDraftTarget()) {
        val input = unsentInput(uncertain = true)
        // Keep only unsent input, never a queue that could auto-send on return.
        if (!input.draft.blank) parkedInput[target] = input
    }

    private fun restoreUnconfirmed(disconnected: Boolean = false) {
        val reconcile = disconnected && s.unconfirmed == null && s.sessionId.isNotEmpty() && s.queueEdit?.addition != null
        val input = if (reconcile) UnsentInput(s.draft, s.uncertainSend) else unsentInput(uncertain = disconnected)
        update { it.copy(draft = input.draft, unconfirmed = null, queued = null, queueId = "", queueEdit = it.queueEdit.takeIf { reconcile },
            submittedDiveValidation = null,
            submittedSwitch = it.submittedSwitch.takeUnless { _ -> it.unconfirmed != null && it.flowRun?.switchNode == true },
            turnRequestId = "", retractable = it.retractable.takeUnless { disconnected },
            liveShells = if (disconnected) emptyMap() else it.liveShells, uncertainSend = input.uncertain) }
        sendId = null; auxiliaryId = null
        if (!disconnected) preparingSession = ""
    }

    private fun resetConversation(info: Record, unavailable: String = "", input: UnsentInput = UnsentInput(), crewmateChat: CrewmateChat? = null) {
        sendId = null; auxiliaryId = null
        preparingSession = ""
        didRecap = false; idleSince = TimeSource.Monotonic.markNow()
        updateSession { MobileState(it.endpoints, it.endpoint, it.connected, it.connecting, it.connectionLabel, info,
            crewmates = it.crewmates, crewmateWorkspace = it.crewmateWorkspace, crewmateChat = crewmateChat,
            crewmatePermanentDelete = it.crewmatePermanentDelete,
            crewmateCatalog = it.crewmateCatalog, crewmateBusy = it.crewmateBusy,
            crewmateError = it.crewmateError, unreadDives = it.unreadDives, waitingDives = it.waitingDives,
            sessionActivity = it.sessionActivity, sessionExpiries = it.sessionExpiries,
            agentFlows = it.agentFlows, flowTriggers = it.flowTriggers, flowTimers = it.flowTimers, flowModelSelection = it.flowModelSelection,
            flowHumanValidation = it.flowHumanValidation, flowDecisionText = it.flowDecisionText, flowSwitch = it.flowSwitch,
            flowCrewmateCheck = it.flowCrewmateCheck,
            flowRetention = it.flowRetention, flowSharing = it.flowSharing, flowWorkspace = it.flowWorkspace,
            flowState = it.flowState, flowOperation = it.flowOperation, flowError = it.flowError, submittedSwitch = it.submittedSwitch,
            mode = info.executionMode(), draft = input.draft, detailsEpoch = it.detailsEpoch + 1, notice = it.notice,
            uncertainSend = input.uncertain, unavailableSession = unavailable) }
    }

    private fun installSession(result: HistoryPage, records: List<Record> = result.messages, input: UnsentInput = unsentInput(uncertain = true),
                               unseenReply: UnseenReply? = null) {
        val live = result.terminal.obj("live")
        val pending = live.obj("queued")
        val recovered = live.obj("draft")
        val info = result.terminal.obj("info")
        didRecap = false; idleSince = TimeSource.Monotonic.markNow()
        preparingSession = ""
        val discussion = result.session.str("discussion_id").ifEmpty { result.session.str("id") }
        unseenSessions = unseenSessions - discussion
        updateSession { it.copy(info = info, session = result.session, records = records, page = result.page,
            crewmateChat = it.crewmateCatalog.chat(discussion), unreadDives = it.unreadDives - discussion,
            unseenReply = unseenReply,
            replyWatchId = live.str("replyWatchId"), requestingWatch = false,
            explainingTurn = "", changeExplanations = emptyMap(),
            sendDeadline = sendDeadline(info.long("send_wait_ms")),
            mode = result.session.executionMode(), pendingMode = null, work = if (live.flag("executing")) Work.RUNNING else Work.IDLE,
            implementation = live.obj("implementation"), implementationObservedAt = TimeSource.Monotonic.markNow(),
            threads = emptyMap(), permission = live.obj("permission"), question = live.obj("question"),
            answering = false, retry = emptyRecord, automaticCompaction = false, compactionAttempt = "", unconfirmed = null,
            queued = pending.queueDraft(), queueId = pending.str("requestId"), queueEdit = null, submittedDiveValidation = null,
            turnRequestId = live.str("turnRequestId"), retractable = null, liveShells = emptyMap(),
            draft = recovered.queueDraft()?.followedBy(input.draft) ?: input.draft, failure = recovered.str("error"),
            groupDetails = emptyMap(), itemDetails = emptyMap(), detailsEpoch = it.detailsEpoch + 1,
            decisions = emptyMap(), manualApprovals = emptyMap(), uncertainSend = input.uncertain, unavailableSession = "") }
    }

    private fun installAttachment(page: HistoryPage, previous: DraftTarget, unseenReply: UnseenReply? = null) {
        val target = DraftTarget(previous.endpoint, page.session.str("id"), "")
        val input = if (s.unavailableSession.isEmpty() && previous == target) unsentInput(uncertain = true, live = page.terminal.obj("live")) else {
            if (s.unavailableSession.isEmpty()) parkInput(previous)
            parkedInput.remove(target) ?: UnsentInput()
        }
        installSession(page, input = input, unseenReply = unseenReply)
        sendId = null; auxiliaryId = null
    }

    suspend fun attach(id: String, alreadyLoading: Boolean = false) {
        require(alreadyLoading || !s.historyBusy) { "A conversation is already loading." }
        require(s.connected && id.isNotBlank()) { "Choose a session on a connected daemon." }
        val previous = currentDraftTarget()
        val target = ReplyTarget(previous.endpoint, id)
        val source = connection
        // Selection is immediate, but the draft and restore target still belong to the confirmed session.
        val pending = id.takeUnless { alreadyLoading || it == s.discussionId || it == s.sessionId }
        update { it.copy(historyBusy = true, pendingSessionId = pending) }
        try {
            val saved = steering[target]
            val fields = saved?.let { arrayOf("steeringToken" to it.token) } ?: emptyArray()
            history("session.attach", id, *fields, install = { page ->
                val live = page.terminal.obj("live")
                if (page.session.str("id") != id || !live.flag("executing") || live.str("turnRequestId") != saved?.turn)
                    steering.remove(target)
                installAttachment(page, previous, page.unseenReply())
            })
        } catch (e: HistoryRejected) {
            if (e.message == "Session not found") steering.remove(target)
            throw e
        } finally {
            if (connection === source) update { it.copy(historyBusy = false, pendingSessionId = null) }
        }
        refreshAttached()
        refreshCrewmates()
    }

    private fun refreshAttached() {
        val id = s.sessionId
        val socket = connection ?: return
        val request = when {
            id.isEmpty() -> return
            s.constructing && !s.info.flag("auto_plan_pending") -> "implementation.state"
            !s.implementationView -> "btw.list"
            else -> return
        }
        fun currentView() = s.sessionReady && s.sessionId == id && connection === socket
        task {
            if (!currentView()) return@task
            try { ask(request, "sessionId" to id) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // A background refresh must not report an error in the next conversation.
                if (currentView()) throw e
            }
        }
    }

    suspend fun freshSession(temporary: Boolean = false) {
        require(s.canStartNew) { "Cannot start a new chat in the current state." }
        require(!temporary || s.info.flag("temporary_chats")) { "This daemon does not support temporary chats." }
        resetSession(temporary)
    }

    suspend fun restoreInboxOrigin(sessionId: String, crewmate: CrewmateChat?, temporary: Boolean) {
        // A removed Crewmate can no longer be the return destination, even for an unsent chat.
        if (crewmate != null && s.crewmateCatalog.crewmates.none { it.id == crewmate.crewmateId }) {
            if (s.sessionId.isNotEmpty()) restoreEmptyChat(temporary = false)
            return
        }
        if (sessionId.isEmpty()) {
            if (crewmate != null) openCrewmate(crewmate.crewmateId, crewmate.direct) else restoreEmptyChat(temporary)
            return
        }
        val source = connection
        try {
            attach(sessionId)
        } catch (e: HistoryRejected) {
            // Deletion can win the race with Back before the catalog refresh arrives.
            if (e.message != "Session not found" || source !== connection) throw e
            restoreEmptyChat(temporary = false)
        }
    }

    suspend fun restoreEmptyChat(temporary: Boolean) {
        freshSession(temporary)
        val input = parkedInput.remove(currentDraftTarget()) ?: return
        update { it.copy(draft = input.draft, uncertainSend = input.uncertain) }
    }

    private suspend fun resetSession(temporary: Boolean = false) {
        update { it.copy(historyBusy = true) }
        try {
            val reply = if (temporary) ask("session.new", "ephemeral" to true) else ask("session.new")
            check(reply.kind == "session.reset") { "New conversation was not confirmed." }
        } finally { update { it.copy(historyBusy = false) } }
    }

    suspend fun deleteSession(endpoint: String, id: String): Record {
        val source = connection
        check(source != null && s.endpoint == endpoint && !s.historyBusy && id.isNotBlank()) { "Conversation unavailable. Try again." }
        if (s.discussionId == id) resetSession()
        check(connection === source) { "Daemon changed. Try again." }
        val result = ask("session.delete", "sessionId" to id, "stopRunning" to true)
        check(result.kind == "session.deleted" && result.str("sessionId") == id) { "Conversation deletion was not confirmed." }
        forgetConversation(endpoint, id)
        return result
    }

    suspend fun loadPage(direction: String, anchor: String? = null, clean: Boolean = false) {
        if (s.historyBusy || s.sessionId.isEmpty()) return
        val cursor = anchor ?: s.page.str(if (direction == "before") "first" else "last").takeIf { direction != "latest" }.orEmpty()
        update { it.copy(historyBusy = true) }
        try {
            history("session.history", s.sessionId, "direction" to direction, "anchor" to cursor, "clean" to clean,
                pageChange = true, install = { page ->
                    val window = HistoryWindow(page.messages, page.page).append(laterMessages)
                    laterMessages.clear()
                    // Paging away before the reply is visible must not spend its highlight.
                    update { it.withHistory(window).copy(detailsEpoch = it.detailsEpoch + 1,
                        unseenReply = it.unseenReply?.takeUnless { reply -> reply.started }) }
                })
        } finally { update { it.copy(historyBusy = false) } }
    }

    suspend fun subsession(session: String, turn: String, id: String, offset: Int) = history("session.subsession", session,
        "anchor" to turn, "groupId" to id, "offset" to offset, purpose = "subsession", group = id).messages

    suspend fun activity(group: String, index: Int? = null): Record {
        val epoch = s.detailsEpoch
        if (index != null) s.itemDetails[group to index]?.let { return it }
        else s.groupDetails[group]?.let { return it }
        val detail = activityFor(s.sessionId, group, index)
        if (epoch != s.detailsEpoch) throw CancellationException("History page changed")
        if (index != null) update { it.copy(itemDetails = it.itemDetails + ((group to index) to detail)) }
        else update { it.copy(groupDetails = it.groupDetails + (group to detail)) }
        return detail
    }

    private suspend fun activityFor(session: String, group: String, index: Int?): Record {
        val item = index != null
        val fields = if (item) arrayOf("groupId" to group, "activityIndex" to index) else arrayOf("groupId" to group)
        val page = history(if (item) "session.activity_detail" else "session.activities", session, *fields,
            purpose = if (item) "activity-detail" else "activities", group = group, item = index)
        val row = page.messages.singleOrNull()
        require(row != null && row.str("id") == group && row.str("role") == "activity") { "Unexpected activity group." }
        if (index != null) {
            val detail = row.items("activities").singleOrNull()
            require(detail != null && detail.int("activityIndex") == index) { "Unexpected activity detail." }
            return detail
        }
        return row
    }

    suspend fun parentHistory(direction: String = "latest", anchor: String = "") =
        history("session.history", s.discussionId, "direction" to direction, "anchor" to anchor)

    suspend fun parentActivity(group: String, index: Int?) = activityFor(s.discussionId, group, index)

    suspend fun forkTurn(anchor: String) {
        require(s.canNavigateTurn && anchor.isNotBlank()) { "Fork requires an idle discussion." }
        fork(anchor)
    }

    suspend fun forkFlow(run: FlowRun) {
        val attached = s.flowRun
        require(s.sessionReady && attached != null && run.anchor.isNotBlank() && run.id == attached.id && run.sessionId == s.sessionId &&
            run.anchor == attached.anchor) { "Open the agent job before forking it." }
        fork(run.anchor)
    }

    private suspend fun fork(anchor: String) {
        val previous = currentDraftTarget()
        update { it.copy(historyBusy = true) }
        try {
            history("session.fork", s.sessionId, "anchor" to anchor, purpose = "fork", install = { installAttachment(it, previous) })
        } finally { update { it.copy(historyBusy = false) } }
        refreshAttached()
    }

    suspend fun navigateTurn(redo: Boolean, anchor: String? = null) {
        require(s.canNavigateTurn && (!redo || anchor == null)) { "Undo and redo require an idle discussion." }
        val fields = if (anchor == null) emptyArray() else arrayOf("anchor" to anchor)
        val previous = s.draft
        update { it.copy(historyBusy = true) }
        try {
            history(if (redo) "session.redo" else "session.undo", s.sessionId, *fields, purpose = "navigation", install = { page ->
                val restored = requireNotNull(page.messages.firstOrNull()) { "Missing undo draft." }
                val draft = when {
                    previous != s.draft -> s.draft
                    redo -> Draft()
                    anchor != null -> restored.toDraft().copy(commands = false)
                    else -> restored.toDraft().followedBy(s.draft)
                }
                installSession(page, page.messages.drop(1), UnsentInput(draft, s.uncertainSend && !redo && anchor == null))
                page.terminal.str("navigationWarning").takeIf { it.isNotBlank() }?.let { error(it) }
            })
        } finally { update { it.copy(historyBusy = false) } }
        refreshAttached()
    }

    fun explainChanges(turn: String) = task {
        if (!s.canNavigateTurn || turn.isBlank() || turn in s.changeExplanations || s.records.none {
                it.str("role") == "assistant" && it.obj("metadata").str("explain_changes") == turn
            }) return@task
        val session = s.sessionId
        val endpoint = s.endpoint
        fun current() = s.endpoint == endpoint && s.sessionId == session && s.explainingTurn == turn
        update { it.copy(explainingTurn = turn, failure = "") }
        try {
            val reply = ask("changes.explain", "sessionId" to session, "turnId" to turn)
            if (!current()) return@task
            val text = (reply["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            check(reply.kind == "changes.explained" && reply.str("sessionId") == session &&
                reply.str("turnId") == turn && !text.isNullOrBlank()) { "Unexpected explanation response." }
            update { it.copy(changeExplanations = it.changeExplanations + (turn to text)) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (current()) throw e }
        finally { if (current()) update { it.copy(explainingTurn = "") } }
    }

    fun saveImplementationDefaults(defaults: ImplementationDefaults) {
        val config = s.endpoints.copy(implementation = defaults)
        storage.savePreferences(config.encode())
        update { it.copy(endpoints = config) }
    }

    fun openImplementation(objective: String, branch: String = "") = task {
        val defaults = s.endpoints.implementation
        switchImplementation(if (branch.isEmpty()) "implementation.open" else "implementation.view", branch, objective)
        if (branch.isEmpty()) {
            if (defaults.reviewFirst) sendDraft(Draft("Implementation plan request", commands = false), plan = true)
            else implementation("implementation.auto_plan", "pace" to defaults.pace)
        }
    }

    suspend fun acceptPlan() = implementation("implementation.start", "pace" to s.endpoints.implementation.pace)

    suspend fun switchImplementation(kind: String = "implementation.view", branch: String = "", objective: String = "") {
        require(!s.completedDive || kind == "implementation.view") { "This action is unavailable on a completed dive." }
        require(s.sessionReady && !s.busy) { "Wait for the current work to finish." }
        val previous = currentDraftTarget()
        val parent = s.discussionId
        update { it.copy(historyBusy = true) }
        try {
            history(kind, parent, "branchId" to branch, "objectiveId" to objective, purpose = "branch", install = { page ->
                val id = page.session.str("id")
                require(when {
                    kind == "implementation.open" -> page.session.str("discussion_id") == parent
                    branch.isNotEmpty() -> id == branch && page.session.str("discussion_id") == parent
                    else -> id == parent
                }) { "Unexpected implementation session." }
                installAttachment(page, previous)
            })
        } finally { update { it.copy(historyBusy = false) } }
        refreshAttached()
    }

    fun requestPlan() = task { sendDraft(Draft("Implementation plan request", commands = false), plan = true) }

    suspend fun implementation(kind: String, vararg fields: Pair<String, Any?>): Record {
        require(!s.completedDive || kind == "implementation.history") { "This action is unavailable on a completed dive." }
        if (kind != "implementation.auto_plan") return ask(kind, "sessionId" to s.sessionId, *fields)
        require(s.connected && !s.historyBusy && s.implementationView && !s.archive && !s.busy) { "Open an idle implementation before starting auto plan." }
        update { it.copy(work = Work.SENDING) }
        try { return ask(kind, "sessionId" to s.sessionId, *fields) }
        finally {
            if (s.work in setOf(Work.SENDING, Work.PREPARING)) update { it.copy(work = Work.IDLE) }
        }
    }
}

private fun Record.queueDraft() = takeIf { it.isNotEmpty() }?.toDraft()?.copy(text = str("text"),
    commands = "interpretCommands" !in this || flag("interpretCommands"))

@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
private fun Record.toDraft(): Draft {
    val images = items("images").mapNotNull { image ->
        val data = image.str("data"); val mime = image.str("mime")
        if (data.isEmpty()) null else ImageAsset(image.str("name"), mime, data, kotlin.io.encoding.Base64.decode(data).size)
    }
    return Draft(text(), images)
}

package org.limpidd.sos.mobile

import io.ktor.client.HttpClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.TimeSource

internal class MobileController(
    private val storage: MobileStorage,
    private val client: HttpClient = daemonHttpClient(),
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val dial: suspend (String, String) -> WireConnection = { url, token -> openWire(client, url, token) },
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutable = MutableStateFlow(MobileState(Endpoints.load(storage)))
    val state = mutable.asStateFlow()
    private val s get() = mutable.value
    private fun update(change: (MobileState) -> MobileState) { mutable.value = change(s) }
    private var connection: WireConnection? = null
    private var worker: Job? = null
    private var connectionCandidate: Job? = null
    private var serial = 0L
    private val replies = mutableMapOf<String, Reply>()
    private val historyRequests = mutableMapOf<String, HistoryRequest>()
    private val transfers = mutableMapOf<String, HistoryTransfer>()
    private var pageRequest: String? = null
    private val laterMessages = mutableListOf<Record>()
    private var sendId: String? = null
    private var preparingSession = ""
    private var auxiliaryId: String? = null
    private var foreground = true
    private var discussionVisible = true
    private var idleSince = TimeSource.Monotonic.markNow()
    private var didRecap = false
    private val parkedInput = mutableMapOf<DraftTarget, UnsentInput>()
    private val reviewInput = MutableStateFlow<Map<ReviewDraftTarget, String>>(emptyMap())
    val reviewDrafts = reviewInput.asStateFlow()
    private val delays = listOf(0L, 2L, 5L, 10L, 15L, 15L, 15L, 15L, 15L, 15L)

    private data class Reply(val kind: String, val result: CompletableDeferred<Record>)
    private data class DraftTarget(val endpoint: String, val session: String, val workspace: String)
    private data class UnsentInput(val draft: Draft = Draft(), val uncertain: Boolean = false)

    private data class HistoryRequest(
        val result: CompletableDeferred<HistoryPage>, val session: String,
        val install: ((HistoryPage) -> Unit)? = null,
        val purpose: String = "page", val group: String = "", val item: Int? = null,
        val allowImplementationChild: Boolean = false,
    )

    init {
        scope.launch {
            while (isActive) {
                delay(1_000)
                if (!foreground || !discussionVisible || s.busy || !s.canCompose || s.sessionId.isEmpty() || s.implementationView) {
                    idleSince = TimeSource.Monotonic.markNow()
                } else if (!didRecap && s.latest && !s.info.flag("last_history_is_recap") &&
                    s.records.lastOrNull { it.str("role") != "system" }?.flag("recap") != true &&
                    idleSince.elapsedNow().inWholeMinutes >= 5) {
                    summarize(recap = true)
                }
            }
        }
    }

    fun start() { s.endpoints.saved.firstOrNull { it.url == s.endpoints.selected }?.let { connect(it.name, it.url, "") } }
    fun foreground(value: Boolean) { foreground = value; idleSince = TimeSource.Monotonic.markNow() }
    fun discussionVisible(value: Boolean) { discussionVisible = value; idleSince = TimeSource.Monotonic.markNow() }

    fun close() {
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

    fun connect(name: String, rawUrl: String, providedToken: String, onConnected: () -> Unit = {}) {
        if (s.connecting && connectionCandidate?.isActive == true) return
        connectionCandidate = task {
            val url = normalizedEndpoint(rawUrl)
            val label = name.trim()
            require(label.length in 1..80 && label.none(Char::isISOControl) &&
                s.endpoints.saved.none { it.url != url && it.name.equals(label, ignoreCase = true) }) { "Choose a unique connection name (1–80 characters)." }
            val token = providedToken.trim().ifEmpty { storage.token(url).orEmpty() }
            require(validToken(token)) { "Enter the 64-character lowercase hexadecimal daemon token." }
            update { it.copy(connecting = true, failure = "", connectionLabel = "Connecting to $label…") }
            try {
                val (candidate, info) = handshake(url, token)
                var accepted = false
                try {
                    val config = Endpoints(url, s.endpoints.saved.filterNot { it.url == url } + Endpoint(label, url))
                    if (providedToken.isNotBlank()) storage.saveToken(url, token)
                    storage.savePreferences(config.encode())
                    val same = s.endpoint == url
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
                        val input = parkedInput.remove(DraftTarget(url, "", info.str("workspace"))) ?: UnsentInput()
                        mutable.value = MobileState(config, endpoint = url, draft = input.draft, uncertainSend = input.uncertain)
                    } else update { it.copy(endpoints = config) }
                    accepted = true
                    worker = scope.launch { runConnection(url, token, candidate, info) }
                    onConnected()
                } finally {
                    if (!accepted) withContext(NonCancellable) { candidate.close(notify = true) }
                }
            } finally {
                update { it.copy(connecting = false, connected = connection != null, connectionLabel = if (connection != null) "Connected" else "Not connected") }
            }
        }
    }

    fun cancelConnect() {
        connectionCandidate?.cancel()
        if (connection == null) worker?.cancel()
        update { it.copy(connecting = false, connectionLabel = if (it.connected) "Connected" else "Not connected") }
    }

    fun disconnect(remove: String? = null) = task {
        if (remove == null || remove == s.endpoint) {
            connectionCandidate?.cancelAndJoin()
            val old = connection
            connection = null
            worker?.cancelAndJoin()
            failInFlight()
            restoreUnconfirmed(disconnected = true)
            old?.close(notify = true)
            update { it.copy(connected = false, connecting = false, connectionLabel = "Not connected", permission = emptyRecord, question = emptyRecord, answering = false, historyBusy = false, work = Work.IDLE, retry = emptyRecord) }
        }
        if (remove != null) {
            val config = s.endpoints.copy(selected = s.endpoints.selected.takeUnless { it == remove }.orEmpty(), saved = s.endpoints.saved.filterNot { it.url == remove })
            storage.saveToken(remove, null)
            storage.savePreferences(config.encode())
            parkedInput.keys.removeAll { it.endpoint == remove }
            reviewInput.value = reviewInput.value.filterKeys { it.endpoint != remove }
            if (s.endpoint == remove) {
                preparingSession = ""
                mutable.value = MobileState(config)
            } else update { it.copy(endpoints = config) }
        }
    }

    fun retry() {
        val endpoint = s.endpoint.ifEmpty { s.endpoints.selected }
        s.endpoints.saved.firstOrNull { it.url == endpoint }?.let { connect(it.name, it.url, "") }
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

    private suspend fun runConnection(url: String, token: String, first: WireConnection, firstInfo: Record) {
        var wire = first
        var info = firstInfo
        while (currentCoroutineContext().isActive) {
            val resume = s.sessionId.ifEmpty { preparingSession }.ifEmpty { s.unavailableSession }
            connection = wire
            update { it.copy(connected = true, connecting = false, connectionLabel = "Connected", info = if (resume.isEmpty()) info else it.info, historyBusy = resume.isNotEmpty(), failure = "") }
            val restore = if (resume.isNotEmpty()) scope.launch {
                try {
                    attach(resume, alreadyLoading = true)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (connection === wire) {
                        if (s.unavailableSession.isEmpty()) parkInput()
                        resetConversation(info, unavailable = resume)
                        error("Could not reattach: ${e.message.orEmpty()}")
                    }
                }
            } else null
            val failure = try {
                while (true) dispatch(wire.receive())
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
                    update { it.copy(connected = false, historyBusy = false, permission = emptyRecord, question = emptyRecord,
                        answering = false, retry = emptyRecord, work = Work.IDLE, automaticCompaction = false) }
                    withContext(NonCancellable) { wire.close(notify = false) }
                } else restore?.cancel()
            }
            if (!failure.retryable) { connectionStopped(failure.message.orEmpty()); return }
            var next: Pair<WireConnection, Record>? = null
            var lastError = failure.message.orEmpty()
            for ((index, seconds) in delays.withIndex()) {
                update { it.copy(connecting = true, connectionLabel = "Reconnecting · ${index + 1}/${delays.size}") }
                delay(seconds * 1_000)
                try { next = handshake(url, token); break }
                catch (e: CancellationException) { throw e }
                catch (e: ConnectionFailure) { lastError = e.message.orEmpty(); if (!e.retryable) break }
            }
            if (next == null) { connectionStopped(lastError); return }
            wire = next.first
            info = next.second
        }
    }

    private fun connectionStopped(message: String) = update {
        it.copy(connected = false, connecting = false, connectionLabel = "Disconnected", failure = message)
    }

    private fun failInFlight() {
        val error = ConnectionFailure("Disconnected before the daemon confirmed the request. Check the current state before retrying.")
        replies.values.toList().forEach { it.result.completeExceptionally(error) }
        historyRequests.values.toList().forEach { it.result.completeExceptionally(error) }
        replies.clear(); historyRequests.clear(); transfers.clear(); laterMessages.clear(); pageRequest = null
    }

    private fun requestId() = "mobile-${++serial}"

    private suspend fun transmit(id: String, kind: String, fields: Array<out Pair<String, Any?>>) {
        val socket = connection ?: throw ConnectionFailure("Not connected to a daemon.")
        try { socket.send(obj("type" to kind, "requestId" to id, *fields)) }
        catch (e: IllegalArgumentException) { throw e }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            // A failed write does not prove that the daemon didn't receive the request.
            withContext(NonCancellable) { socket.close(notify = false) }
            throw ConnectionFailure("The request could not be confirmed. Check the daemon before trying again.")
        }
    }

    suspend fun ask(kind: String, vararg fields: Pair<String, Any?>): Record {
        val id = requestId()
        val deferred = CompletableDeferred<Record>()
        replies[id] = Reply(kind, deferred)
        try {
            transmit(id, kind, fields)
            return withTimeoutOrNull(120_000) { deferred.await() }
                ?: throw ConnectionFailure("The daemon did not confirm the request. Check the current state before retrying.")
        } finally { replies.remove(id) }
    }

    suspend fun selectModel(target: MobileState, model: Record, tokens: Long?): Record {
        require(s.sessionReady && !s.archive && s.endpoint == target.endpoint && s.sessionId == target.sessionId) {
            "This conversation is no longer available for model changes."
        }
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

    private fun consumeHistory(event: Record, pending: HistoryRequest) {
        val id = event.str("requestId")
        when (event.kind) {
            "request.failed" -> {
                require(id !in transfers) { "A history transfer failed after it started." }
                pending.result.completeExceptionally(IllegalStateException(event.str("error")))
            }
            "session.attach_started" -> {
                val actual = event.str("sessionId")
                require(id !in transfers && (actual == pending.session ||
                    ((pending.allowImplementationChild || pending.purpose == "branch") &&
                        event.obj("session").str("discussion_id") == pending.session)) &&
                    event.str("purpose") == if (pending.purpose == "branch") "page" else pending.purpose) { "Unexpected history snapshot." }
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

    private fun dispatch(event: Record) {
        val kind = event.kind
        val id = event.str("requestId")
        historyRequests[id]?.let { consumeHistory(event, it); return }
        if (kind in setOf("session.attach_started", "session.history_chunk", "session.attached")) return
        if (kind !in setOf("session.reset", "provider.selected") && event.obj("info").isNotEmpty())
            update { it.copy(info = JsonObject(it.info + event.obj("info"))) }
        if (kind.startsWith("btw.") && consumeSideThread(event)) return
        when (kind) {
            "session.created", "message.accepted" -> if (id == sendId || replies[id]?.kind == "implementation.auto_plan") {
                sendId = null
                preparingSession = ""
                update { it.copy(session = event.obj("session"), unconfirmed = null, work = Work.RUNNING) }
            }
            "execution.preparing" -> {
                // A first turn can have a session ID before its input is accepted.
                if (id == sendId && s.sessionId.isEmpty()) preparingSession = event.str("sessionId")
                update { it.copy(work = Work.PREPARING) }
            }
            "harness.message_arrived", "provider.message_arrived" -> append(event.items("messages"))
            "execution.retry" -> update { it.copy(retry = event.obj("retry")) }
            "execution.completed", "execution.failed", "execution.cancelled" -> finishWork(event, kind == "execution.completed")
            "recap.started" -> update { it.copy(work = Work.RECAP) }
            "compaction.started" -> update { it.copy(automaticCompaction = event.flag("automatic"),
                work = if (event.flag("automatic")) it.work else Work.COMPACT, compactionAttempt = "") }
            "compaction.progress" -> update { it.copy(compactionAttempt = if ((event.int("attempt") ?: 0) > 1) "${event.int("attempt")} / ${event.int("limit")}" else "") }
            "compaction.completed", "compaction.cancelled", "compaction.failed" -> if (event.flag("automatic")) {
                append(event.items("messages")); update { it.copy(automaticCompaction = false, compactionAttempt = "") }
            } else if (id == auxiliaryId) finishWork(event, kind == "compaction.completed")
            "recap.completed", "recap.cancelled" -> if (id == auxiliaryId) finishWork(event, kind == "recap.completed")
            "mode.updated" -> update { it.copy(mode = event.str("mode")) }
            "session.reset", "provider.selected" -> {
                // Park the draft against the workspace shown before this event, not the new daemon default.
                if (s.unavailableSession.isEmpty()) parkInput()
                val info = JsonObject(s.info + event.obj("info"))
                val input = if (kind == "provider.selected" && s.sessionId.isEmpty() && s.unavailableSession.isEmpty())
                    parkedInput.remove(DraftTarget(s.endpoint, "", info.str("workspace"))) else null
                resetConversation(info, input = input ?: UnsentInput())
            }
            "session.updated" -> if (event.obj("session").isNotEmpty()) update { it.copy(session = event.obj("session")) }
            "worktree.switched" -> {
                val session = s.session.toMutableMap()
                if (event.str("sessionId").isNotEmpty()) session["id"] = JsonPrimitive(event.str("sessionId"))
                if (event.str("workspace").isNotEmpty()) session["workspace"] = JsonPrimitive(event.str("workspace"))
                update { it.copy(session = JsonObject(session), notice = event.str("notice")) }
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
            "permissions.selected" -> update { it.copy(info = JsonObject(it.info + obj("permission_mode" to event.str("mode"),
                "permission_model" to event.obj("model_config"), "permission_confidence" to event.int("confidence")))) }
            "implementation.updated" -> if (event.str("sessionId") == s.sessionId) update {
                it.copy(implementation = event.obj("implementation"), implementationObservedAt = TimeSource.Monotonic.markNow())
            }
            "mcp.restored" -> if (event.words("errors").isNotEmpty()) error(event.words("errors").joinToString("\n"))
            "request.failed" -> {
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

    private fun consumeSideThread(event: Record): Boolean {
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
                s.threads[branch]?.let { thread -> update { it.copy(threads = it.threads + (branch to thread.copy(retry = event.obj("retry")))) } }
            }
        }
        return true
    }

    fun editDraft(text: String, commands: Boolean = true) = update { it.copy(draft = it.draft.copy(text = text, commands = commands)) }
    fun editReviewDraft(target: ReviewDraftTarget, text: String) {
        reviewInput.update { if (text.isEmpty()) it - target else it + (target to text) }
    }
    fun addImage(asset: ImageAsset) {
        val draft = s.draft.copy(images = s.draft.images + asset)
        try { draft.checkBudget(); update { it.copy(draft = draft) } }
        catch (e: IllegalArgumentException) { error(e.message.orEmpty()) }
    }
    fun removeImage(index: Int) = update { it.copy(draft = it.draft.copy(images = it.draft.images.filterIndexed { i, _ -> i != index })) }
    fun unqueue() = update { it.copy(draft = it.queued?.followedBy(it.draft) ?: it.draft, queued = null) }

    fun submit() {
        val draft = s.draft
        if (!s.canCompose || draft.blank) return
        if (s.busy) {
            if (s.uncertainSend) { error("Review the unconfirmed draft before submitting it on an idle conversation."); return }
            val queued = s.queued?.followedBy(draft) ?: draft
            try { queued.checkBudget() } catch (e: IllegalArgumentException) { error(e.message.orEmpty()); return }
            update { it.copy(queued = queued, draft = Draft()) }
            return
        }
        task { sendDraft(draft, consumeDraft = true) }
    }

    private suspend fun sendDraft(draft: Draft, consumeDraft: Boolean = false, plan: Boolean = false, fromQueue: Boolean = false) {
        val skills = try {
            require(s.canCompose && !s.busy) { "Wait for the current work to finish." }
            draft.checkBudget()
            (if (draft.commands) skillChain(draft.text, s.info.items("skills")) else emptyList()).also {
                require(plan || !draft.commands || !draft.text.trimStart().startsWith('/') || it.isNotEmpty()) { "Unknown command or skill. Choose an action or send it as literal text." }
            }
        } catch (e: IllegalArgumentException) {
            if (fromQueue) update { it.copy(draft = draft.followedBy(it.draft)) }
            throw e
        }
        val request = requestId()
        sendId = request
        didRecap = false
        idleSince = TimeSource.Monotonic.markNow()
        update { it.copy(work = Work.SENDING, unconfirmed = draft.takeUnless { plan }, uncertainSend = false,
            draft = if (consumeDraft) Draft() else it.draft, failure = "", retry = emptyRecord,
            groupDetails = emptyMap(), itemDetails = emptyMap(), decisions = emptyMap(), detailsEpoch = it.detailsEpoch + 1,
            records = it.records.map { record -> if (record.str("role") == "activity") JsonObject(record - "activities") else record }) }
        try {
            if (!s.latest) loadPage("latest", clean = true)
            if (sendId != request) return
            val fields = mutableListOf<Pair<String, Any?>>("text" to draft.text, "mode" to if (plan) "sane" else s.mode)
            if (plan) fields += "implementation_request" to true
            if (skills.isNotEmpty()) fields += "skills" to skills
            if (draft.images.isNotEmpty()) fields += "images" to draft.images.map { it.payload() }
            transmit(request, "message.send", fields.toTypedArray())
        } catch (e: Exception) {
            if (sendId == request) {
                restoreUnconfirmed(disconnected = e is ConnectionFailure)
                update { it.copy(work = Work.IDLE) }
            }
            throw e
        }
    }

    fun setMode(mode: String) = task { if (!s.implementationView && s.sessionReady) ask("mode.set", "mode" to mode) }

    fun summarize(recap: Boolean) = task {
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
        if (s.latest && !(s.implementationView && s.constructing)) update {
            it.withHistory(HistoryWindow(it.records, it.page).append(messages)).copy(retry = emptyRecord)
        }
    }

    private fun MobileState.withHistory(window: HistoryWindow): MobileState {
        val groups = window.records.filter { it.str("role") == "activity" }.mapTo(mutableSetOf()) { it.str("id") }
        return copy(records = window.records, page = window.page, groupDetails = groupDetails.filterKeys { it in groups },
            itemDetails = itemDetails.filterKeys { it.first in groups })
    }

    private fun finishWork(event: Record, success: Boolean) {
        append(event.items("messages"))
        val queued = s.queued.takeIf { success && sendId == null }
        if (!success || sendId != null) restoreUnconfirmed()
        auxiliaryId = null
        update { it.copy(work = Work.IDLE, permission = emptyRecord, question = emptyRecord, answering = false,
            retry = emptyRecord, automaticCompaction = false, compactionAttempt = "", queued = null,
            notice = when { success -> ""; event.kind.endsWith("cancelled") -> "Execution cancelled."; else -> it.notice }) }
        if (!success && event.str("error").isNotBlank()) error(event.str("error"))
        idleSince = TimeSource.Monotonic.markNow()
        if (success && queued != null) {
            if (s.canCompose && !s.constructing) task { sendDraft(queued, fromQueue = true) }
            else update { it.copy(draft = queued.followedBy(it.draft)) }
        }
    }

    private fun unsentInput(uncertain: Boolean = false) = UnsentInput(
        listOfNotNull(s.unconfirmed, s.queued, s.draft).reduce(Draft::followedBy),
        s.uncertainSend || (uncertain && s.unconfirmed != null))

    private fun currentDraftTarget(): DraftTarget {
        val session = s.sessionId.ifEmpty { preparingSession }
        return DraftTarget(s.endpoint, session, if (session.isEmpty()) s.info.str("workspace") else "")
    }

    private fun parkInput(target: DraftTarget = currentDraftTarget()) {
        val input = unsentInput(uncertain = true)
        // Keep only unsent input, never a queue that could auto-send on return.
        if (!input.draft.blank) parkedInput[target] = input
    }

    private fun restoreUnconfirmed(disconnected: Boolean = false) {
        val input = unsentInput(uncertain = disconnected)
        update { it.copy(draft = input.draft, unconfirmed = null, queued = null, uncertainSend = input.uncertain) }
        sendId = null; auxiliaryId = null
        if (!disconnected) preparingSession = ""
    }

    private fun resetConversation(info: Record, unavailable: String = "", input: UnsentInput = UnsentInput()) {
        sendId = null; auxiliaryId = null
        preparingSession = ""
        didRecap = false; idleSince = TimeSource.Monotonic.markNow()
        update { MobileState(it.endpoints, it.endpoint, it.connected, it.connecting, it.connectionLabel, info,
            draft = input.draft, detailsEpoch = it.detailsEpoch + 1, notice = it.notice,
            uncertainSend = input.uncertain, unavailableSession = unavailable) }
    }

    private fun installSession(result: HistoryPage, records: List<Record> = result.messages, input: UnsentInput = unsentInput(uncertain = true)) {
        val live = result.terminal.obj("live")
        val info = result.terminal.obj("info")
        didRecap = false; idleSince = TimeSource.Monotonic.markNow()
        preparingSession = ""
        update { it.copy(info = info, session = result.session, records = records, page = result.page,
            mode = result.session.str("mode").ifEmpty { "sane" }, work = if (live.flag("executing")) Work.RUNNING else Work.IDLE,
            implementation = live.obj("implementation"), implementationObservedAt = TimeSource.Monotonic.markNow(),
            threads = emptyMap(), permission = live.obj("permission"), question = live.obj("question"),
            answering = false, retry = emptyRecord, automaticCompaction = false, queued = null, unconfirmed = null,
            draft = input.draft, groupDetails = emptyMap(), itemDetails = emptyMap(), detailsEpoch = it.detailsEpoch + 1,
            decisions = emptyMap(), manualApprovals = emptyMap(), uncertainSend = input.uncertain, unavailableSession = "") }
    }

    private fun installAttachment(page: HistoryPage, previous: DraftTarget) {
        val target = DraftTarget(previous.endpoint, page.session.str("id"), "")
        val input = if (s.unavailableSession.isEmpty() && previous == target) unsentInput(uncertain = true) else {
            if (s.unavailableSession.isEmpty()) parkInput(previous)
            parkedInput.remove(target) ?: UnsentInput()
        }
        installSession(page, input = input)
        sendId = null; auxiliaryId = null
    }

    suspend fun attach(id: String, alreadyLoading: Boolean = false) {
        require(alreadyLoading || !s.historyBusy) { "A conversation is already loading." }
        require(s.connected && id.isNotBlank()) { "Choose a session on a connected daemon." }
        val previous = currentDraftTarget()
        update { it.copy(historyBusy = true) }
        try {
            history("session.attach", id, install = { installAttachment(it, previous) })
        } finally { update { it.copy(historyBusy = false) } }
        refreshAttached()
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

    suspend fun freshSession() {
        require((s.canCompose || (s.connected && !s.historyBusy && s.unavailableSession.isNotEmpty())) && !s.busy) {
            "Wait for an idle Discussion before starting a new session."
        }
        update { it.copy(historyBusy = true) }
        try { ask("session.new") } finally { update { it.copy(historyBusy = false) } }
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
                    update { it.withHistory(window).copy(detailsEpoch = it.detailsEpoch + 1) }
                })
        } finally { update { it.copy(historyBusy = false) } }
    }

    suspend fun latestBounds(): Record {
        val id = s.sessionId
        require(s.sessionReady && id.isNotEmpty()) { "Open a conversation first." }
        val result = history("session.history", id, "direction" to "latest")
        if (s.sessionId != id || !s.sessionReady) throw CancellationException("History session changed")
        return result.page
    }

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

    suspend fun navigateTurn(redo: Boolean) {
        require(s.canCompose && !s.busy && s.sessionId.isNotEmpty()) { "Undo and redo require an idle session." }
        update { it.copy(historyBusy = true) }
        try {
            history(if (redo) "session.redo" else "session.undo", s.sessionId, purpose = "navigation", install = { page ->
                val restored = requireNotNull(page.messages.firstOrNull()) { "Missing undo draft." }
                val draft = if (redo) Draft() else restored.toDraft().followedBy(s.draft)
                installSession(page, page.messages.drop(1), UnsentInput(draft, s.uncertainSend && !redo))
            })
        } finally { update { it.copy(historyBusy = false) } }
        refreshAttached()
    }

    fun openImplementation(objective: String, branch: String = "", pace: String? = null) = task {
        switchImplementation(if (branch.isEmpty()) "implementation.open" else "implementation.view", branch, objective)
        if (branch.isEmpty()) {
            if (pace == null) sendDraft(Draft("Implementation plan request", commands = false), plan = true)
            else implementation("implementation.auto_plan", "pace" to pace)
        }
    }

    suspend fun switchImplementation(kind: String = "implementation.view", branch: String = "", objective: String = "") {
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
        if (kind != "implementation.auto_plan") return ask(kind, "sessionId" to s.sessionId, *fields)
        require(s.connected && !s.historyBusy && s.implementationView && !s.archive && !s.busy) { "Open an idle implementation before starting auto plan." }
        update { it.copy(work = Work.SENDING) }
        try { return ask(kind, "sessionId" to s.sessionId, *fields) }
        finally {
            if (s.work in setOf(Work.SENDING, Work.PREPARING)) update { it.copy(work = Work.IDLE) }
        }
    }
}

@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
private fun Record.toDraft(): Draft {
    val images = items("images").mapNotNull { image ->
        val data = image.str("data"); val mime = image.str("mime")
        if (data.isEmpty()) null else ImageAsset(image.str("name"), mime, data, kotlin.io.encoding.Base64.decode(data).size)
    }
    return Draft(text(), images)
}

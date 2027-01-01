package org.limpidd.sos.mobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.milliseconds

internal interface MobileStorage {
    val push: ReplyPush? get() = null
    fun preferences(): String?
    fun savePreferences(value: String)
    fun token(endpoint: String): String?
    fun saveToken(endpoint: String, token: String?)
}

internal data class ReplyTarget(val endpoint: String, val session: String, val flows: Boolean = false, val flowReference: String = "")
internal const val FlowPushBatchSize = 32

internal interface ReplyPush {
    fun profileAdded() {}
    fun canWatch(target: ReplyTarget, turn: String): Boolean = false
    fun watched(reference: String, turn: String) {}
    fun observe(target: ReplyTarget, title: String, visible: Boolean) {}
    fun prepare(target: ReplyTarget): Record?
    fun prepareFlows(endpoint: String): Record? = null
    fun clearFlowNotification(endpoint: String) {}
    fun bind(reference: String, target: ReplyTarget)
    fun disable(endpoint: String)
}

internal expect fun daemonHttpClient(): HttpClient
@Composable internal expect fun PlatformBack(enabled: Boolean, action: () -> Unit)
@Composable internal expect fun rememberAttachments(result: (Result<DraftAttachment>) -> Unit): AttachmentActions
@Composable internal expect fun thumbnailDecoder(): (ByteArray, Int) -> ImageBitmap?

@OptIn(ExperimentalEncodingApi::class)
@Composable
internal fun attachmentPreview(asset: ImageAsset, limit: Int = PreviewPixels): ImageBitmap? {
    val decode = thumbnailDecoder()
    return produceState<ImageBitmap?>(null, asset, limit) {
        value = withContext(Dispatchers.Default) { runCatching { decode(Base64.decode(asset.base64), limit) }.getOrNull() }
    }.value
}

internal data class AttachmentActions(val pickImage: () -> Unit, val pickFile: () -> Unit)
internal data class PortalAccount(val origin: String, val username: String) {
    val address = origin.removePrefix("https://")
}

// Device-only pins and tags from earlier clients are retained until migrated.
internal data class Endpoint(val directName: String, val url: String, val pins: Set<String> = emptySet(), val portal: PortalAccount? = null,
                            val lastSession: String = "", val legacyTags: Map<String, Set<String>> = emptyMap()) {
    val name = portal?.username?.replaceFirstChar { it.uppercase() } ?: directName
    val label = portal?.let { "$name (${it.address})" } ?: name

    // A portal login and a manually issued key may target the same worker. Never
    // overwrite the original profile, or send a device credential to another origin.
    val id = portal?.let { "${it.origin}|$url|${it.username}" } ?: url
}
internal data class ImplementationDefaults(val reviewFirst: Boolean = false, val stepByStep: Boolean = false) {
    val pace get() = if (stepByStep) "step_by_step" else "everything"
}

internal data class Endpoints(val selected: String = "", val saved: List<Endpoint> = emptyList(),
                              val implementation: ImplementationDefaults = ImplementationDefaults()) {
    fun encode() = obj("selected" to selected, "implementation" to obj(
        "reviewFirst" to implementation.reviewFirst, "stepByStep" to implementation.stepByStep), "saved" to saved.map {
        obj("name" to it.directName, "url" to it.url, "pins" to it.pins.toList(),
            "portal" to it.portal?.origin, "username" to it.portal?.username, "lastSession" to it.lastSession,
            "tags" to Json.encodeToJsonElement(it.legacyTags))
    }).toString()

    companion object {
        fun load(storage: MobileStorage): Endpoints = runCatching {
            val stored = storage.preferences()?.let { Json.parseToJsonElement(it) as? JsonObject } ?: return Endpoints()
            val saved = stored.items("saved").mapNotNull { item ->
                runCatching {
                    val portal = item.str("portal").takeIf { it.isNotEmpty() }?.let {
                        PortalAccount(normalizedPortal(it), item.str("username").also { name -> require(name.isNotBlank()) })
                    }
                    val directName = if (portal == null) item.str("name") else ""
                    val tags = item.obj("tags")
                    Endpoint(directName, normalizedEndpoint(item.str("url")), item.words("pins").toSet(), portal, item.str("lastSession"),
                        tags.keys.associateWith { tags.words(it).toSet() })
                }.getOrNull()
            }
            val defaults = stored.obj("implementation")
            Endpoints(stored.str("selected"), saved, ImplementationDefaults(defaults.flag("reviewFirst"), defaults.flag("stepByStep")))
        }.getOrDefault(Endpoints())
    }
}

internal const val ImageLimit = 5 * 1024 * 1024
internal const val PreviewPixels = 1024
internal const val DocumentLimit = 80_000

internal sealed interface DraftAttachment {
    val name: String
    val size: Int
}

internal data class ImageAsset(override val name: String, val mime: String, val base64: String, override val size: Int,
                               val annotation: AnnotationSource? = null) : DraftAttachment {
    fun annotationSource() = annotation ?: AnnotationSource(name, Base64.decode(base64))
    fun payload() = obj("name" to name, "origin" to name, "mime" to mime, "data" to base64)
}

@OptIn(ExperimentalEncodingApi::class)
internal fun imageAsset(name: String, bytes: ByteArray, width: Int, height: Int): ImageAsset {
    require(bytes.size in 1..ImageLimit) { "Images must be at most 5 MiB each." }
    val mime = when {
        bytes.size >= 24 && bytes[0] == 0x89.toByte() && bytes.decodeToString(1, 4) == "PNG" -> "image/png"
        bytes.size >= 4 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() -> "image/jpeg"
        bytes.size >= 16 && bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP" -> "image/webp"
        else -> throw IllegalArgumentException("Choose a PNG, JPEG, or WebP image.")
    }
    require(width in 1..16_384 && height in 1..16_384 && width.toLong() * height <= 40_000_000) { "Image dimensions exceed the daemon’s limits." }
    return ImageAsset(name.take(250), mime, Base64.encode(bytes), bytes.size)
}

internal data class DocumentAsset(override val name: String, val text: String, override val size: Int) : DraftAttachment

// Match the web client's readAttachments, including files with a generic provider MIME type.
private val documentName = Regex("""\.(txt|md|markdown|csv|json|ya?ml|log|py|[jt]sx?|html?|css|xml|toml)$""", RegexOption.IGNORE_CASE)

internal fun documentAsset(name: String, mime: String, bytes: ByteArray): DocumentAsset {
    require(mime.startsWith("text/") || documentName.containsMatchIn(name)) {
        "Use text documents or PNG, JPEG and WebP images. PDF and Office files are not supported."
    }
    require(bytes.size <= DocumentLimit) { "Text documents must be no larger than 80 kB." }
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("$name: use a UTF-8 text document.")
    }
    require(text.none { it < ' ' && it != '\t' && it != '\n' && it != '\r' }) { "$name: binary documents are not supported." }
    return DocumentAsset(name, text, bytes.size)
}

internal data class Draft(val text: String = "", val attachments: List<DraftAttachment> = emptyList(), val commands: Boolean = true) {
    val blank get() = text.isBlank() && attachments.isEmpty()
    val images get() = attachments.filterIsInstance<ImageAsset>()
    fun followedBy(next: Draft) = Draft(listOf(text, next.text).filter(String::isNotEmpty).joinToString("\n\n"),
        attachments + next.attachments, commands && next.commands)

    // Keep documents removable until send, including after a rejected or withdrawn message.
    fun messageText(): String = buildString {
        append(text)
        for (asset in attachments) if (asset is DocumentAsset) {
            if (isNotEmpty()) append("\n\n")
            append("Attached document ${JsonPrimitive(asset.name)}:\n${asset.text}")
        }
    }

    fun checkedMessageText(): String {
        require(attachments.size <= 8) { "Attach at most 8 files." }
        val photos = images
        require(photos.all { it.size <= ImageLimit }) { "Images must be no larger than 5 MiB." }
        require(photos.sumOf { it.size } <= 10 * 1024 * 1024) { "Images must total no more than 10 MiB." }
        require(attachments.filterIsInstance<DocumentAsset>().sumOf { it.size } <= DocumentLimit) {
            "Text documents must total no more than 80 kB."
        }
        val message = messageText()
        require(message.encodeToByteArray().size <= 100_000) {
            "The message and documents exceed 100 kB. Shorten the message or remove a document."
        }
        return message
    }
}

internal data class SideThread(val branch: Record, val messages: List<Record>, val retry: Record = emptyRecord)
internal data class ReviewDraftTarget(val endpoint: String, val session: String, val version: Int, val context: String)

internal fun SideThread.frozenReview(step: Record): SideThread? {
    if (!branch.flag("review") || branch.flag("revision_planning") || branch.str("id") != step.str("review_branch")) return null
    val boundary = step.str("review_end")
    val prefix = if (boundary.isNotEmpty()) {
        val index = messages.indexOfFirst { it.str("id") == boundary }
        if (index < 0) return null
        messages.take(index + 1)
    } else {
        // A step already validated at the time of this version cannot have acquired later review messages.
        if (!step.obj("whole").flag("reviewed")) return null
        messages
    }
    return SideThread(obj("id" to branch.str("id"), "status" to "archived"), prefix)
}
internal enum class Work(val label: String) {
    IDLE("Ready"), SENDING("Sending…"), PREPARING("Preparing conversation…"), RUNNING("Working…"),
    RECAP("Writing recap…"), COMPACT("Compacting…"), CANCELLING("Cancelling…")
}

internal fun sendDeadline(ms: Long?) = ms?.takeIf { it > 0 }?.let { TimeSource.Monotonic.markNow() + it.milliseconds }

internal data class RetractableSend(val requestId: String, val deadline: TimeMark, val draft: Draft,
                                    val messageId: String = "", val undoId: String = "", val cleared: Draft? = null)

// Only the addition belongs back in the draft if replacing a pending message fails.
internal data class QueueEdit(val requestId: String, val addition: Draft? = null, val replacement: Draft? = null)

internal data class LiveShell(val label: String, val job: String = "", val slow: Boolean = false, val waiting: Boolean = false)

internal fun Record.waitLabel() = obj("arguments").str("status").trim().split(Regex("\\s+")).take(5).joinToString(" ")
    .trimEnd(' ', '.', '…').ifBlank { "Waiting for process completion" }

internal fun Map<String, LiveShell>.withShellEvents(messages: List<Record>): Map<String, LiveShell> {
    val shells = toMutableMap()
    for (message in messages) {
        if (message.str("role") == "system" && message.str("id").startsWith("background_")) {
            val job = message.str("id").removePrefix("background_")
            shells.entries.removeAll { it.value.job.isNotEmpty() && it.value.job == job }
            continue
        }
        for (part in message.items("content")) {
            val call = part.str("callId")
            if (call.isBlank()) continue
            when (part.kind) {
                "tool_call" -> if (part.str("toolName") == "wait" || part.str("toolName") == "bash") {
                    val args = part.obj("arguments")
                    val waiting = part.str("toolName") == "wait"
                    val command = args.str("mainCommand").trim().ifBlank { part.str("toolName") }
                    shells[call] = LiveShell(if (waiting) part.waitLabel() else "Running $command...", waiting = waiting)
                }
                "tool_result" -> {
                    val shell = shells[call] ?: continue
                    val job = part.obj("metadata").str("background_job")
                    // A provisional result changes the job ID, not the command's position.
                    if (job.isNotBlank()) shells[call] = shell.copy(job = job) else shells.remove(call)
                }
            }
        }
    }
    return shells
}

internal data class CrewmateChat(val crewmateId: String, val direct: Boolean)

internal fun CrewmateCatalog.chat(sessionId: String): CrewmateChat? {
    if (sessionId.isBlank()) return null
    for (crewmate in crewmates) {
        if (crewmate.sessions.any { it.sessionId == sessionId }) return CrewmateChat(crewmate.id, true)
        if (crewmate.dives.any { it.sessionId == sessionId || it.navigationSessionId == sessionId }) return CrewmateChat(crewmate.id, false)
    }
    return null
}

internal data class MobileState(
    val endpoints: Endpoints,
    val endpoint: String = "",
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val connectionLabel: String = "Not connected",
    val info: Record = emptyRecord,
    val sessionActivity: Record = emptyRecord,
    val sessionExpiries: Map<String, TimeMark> = emptyMap(),
    val catalogRevision: Long = 0,
    val catalogUpdate: Record? = null,
    val crewmates: Boolean = false,
    val crewmatePermanentDelete: Boolean = false,
    val crewmateWorkspace: String = "",
    val crewmateCatalog: CrewmateCatalog = CrewmateCatalog(),
    val crewmateBusy: Boolean = false,
    val crewmateError: String? = null,
    val crewmateChat: CrewmateChat? = null,
    val unreadDives: Set<String> = emptySet(),
    val waitingDives: Set<String> = emptySet(),
    val agentFlows: Boolean = false,
    val flowTriggers: Boolean = false,
    val flowTimers: Boolean = false,
    val flowModelSelection: Boolean = false,
    val flowHumanValidation: Boolean = false,
    val flowCrewmateCheck: Boolean = false,
    val flowDecisionText: Boolean = false,
    val flowSwitch: Boolean = false,
    val flowRetention: Boolean = false,
    val flowSharing: Boolean = false,
    val flowWorkspace: String = "",
    val flowState: FlowState = FlowState(),
    val flowOperation: String = "",
    val flowError: String? = null,
    // execution.completed can precede the flow snapshot with the new activation.
    val submittedSwitch: Pair<String, String>? = null,
    val submittedDiveValidation: String? = null,
    val sendDeadline: TimeMark? = null,
    val session: Record = emptyRecord,
    val mode: String = "sane",
    val pendingMode: String? = null,
    val work: Work = Work.IDLE,
    val draft: Draft = Draft(),
    val queued: Draft? = null,
    val queueId: String = "",
    val queueEdit: QueueEdit? = null,
    val turnRequestId: String = "",
    val retractable: RetractableSend? = null,
    val liveShells: Map<String, LiveShell> = emptyMap(),
    val unconfirmed: Draft? = null,
    val uncertainSend: Boolean = false,
    val unavailableSession: String = "",
    val records: List<Record> = emptyList(),
    val page: Record = emptyRecord,
    val unseenReply: UnseenReply? = null,
    val historyBusy: Boolean = false,
    val pendingSessionId: String? = null,
    val groupDetails: Map<String, Record> = emptyMap(),
    val itemDetails: Map<Pair<String, Int>, Record> = emptyMap(),
    val detailsEpoch: Int = 0,
    val decisions: Map<String, List<Record>> = emptyMap(),
    val manualApprovals: Map<String, Boolean> = emptyMap(),
    val permission: Record = emptyRecord,
    val question: Record = emptyRecord,
    val answering: Boolean = false,
    val retry: Record = emptyRecord,
    val automaticCompaction: Boolean = false,
    val compactionAttempt: String = "",
    val threads: Map<String, SideThread> = emptyMap(),
    val implementation: Record = emptyRecord,
    val implementationObservedAt: TimeMark? = null,
    val notice: String = "",
    val failure: String = "",
    val connectionError: String = "",
    val restoring: Boolean = false,
    val waitingToReconnect: Boolean = false,
    val connectingInEditor: Boolean = false,
    val replyWatchId: String = "",
    val requestingWatch: Boolean = false,
    val explainingTurn: String = "",
    val changeExplanations: Map<String, String> = emptyMap(),
) {
    val sessionId get() = session.str("id")
    val crewmateId get() = if (crewmates) crewmateChat?.crewmateId.orEmpty() else ""
    val crewmateSession get() = crewmates && crewmateChat?.direct == true
    val crewmateOwner get() = crewmateChat?.let { chat -> crewmateCatalog.crewmates.find { it.id == chat.crewmateId } }
    val currentDive get() = if (crewmateChat?.direct == false && discussionId.isNotBlank())
        crewmateOwner?.dives?.find { it.sessionId == discussionId } else null
    val completedDive get() = currentDive?.completed == true
    val discussionCommands get() = if (completedDive) followUpCommands else nativeCommands
    val pendingDiveValidation get() = currentDive?.takeIf {
        it.sessionId == sessionId && it.status == "paused" && it.validationId.isNotBlank() &&
            it.validationId != submittedDiveValidation && canCompose && !implementationView && !busy && !restoring &&
            question.isEmpty() && permission.isEmpty() && !answering
    }
    val newCrewmateChat get() = crewmateChat?.takeIf { sessionId.isEmpty() }
    val flowBusy get() = flowOperation.isNotEmpty()
    val updatingFlow get() = flowBusy && flowOperation != "flow.list"
    val flowRun get() = if (sessionId.isBlank()) null else flowState.runs.firstOrNull { it.sessionId == sessionId }
    // A local chat starts before flow.state catches up. Keep the daemon snapshot intact for acknowledgements.
    val flowDashboard: FlowState get() {
        if (!busy) return flowState
        val chatting = flowRun?.takeIf { it.waitingForDecision } ?: return flowState
        return flowState.copy(runs = flowState.runs.map { if (it === chatting) it.copy(status = "running") else it })
    }
    val pendingTitle get() = pendingSessionId == null && sessionId.isEmpty() && unconfirmed != null && newCrewmateChat == null
    val discussionId get() = info.str("discussion_id").ifEmpty { session.str("discussion_id") }.ifEmpty { sessionId }
    val selectedDiscussionId get() = pendingSessionId ?: discussionId
    val implementationView get() = info.flag("implementation_view")
    val archive get() = info.flag("implementation_archive")
    val constructing get() = info.flag("implementation_execution") || info.flag("auto_plan_pending")
    val busy get() = work != Work.IDLE || implementation.str("status").let { it == "running" || it == "revising" } || info.flag("auto_plan_running")
    val pending get() = queueEdit?.replacement ?: queued
    val sendingChange get() = pendingMode != null || queueEdit != null || !retractable?.undoId.isNullOrEmpty()
    val needsSwitchConfirmation get() = busy && (!draft.blank || queueEdit?.addition != null || unconfirmed != null)
    val resumableFlowRun get() = flowRun?.takeIf {
        if (it.humanValidation || archive || busy || question.isNotEmpty() || permission.isNotEmpty() || answering) return@takeIf false
        if (it.switchNode) it.canReevaluate && it.switchActivation.isNotBlank() && it.anchor.isNotBlank() &&
            it.status in setOf("success", "error", "cancelled") && submittedSwitch != (it.id to it.switchActivation)
        else it.canResume && (it.status == "failure" || it.status == "error")
    }
    val waitingValidation get() = flowRun?.takeIf {
        flowHumanValidation && it.waitingForDecision &&
            sessionReady && !restoring && !archive && !busy && !sendingChange &&
            question.isEmpty() && permission.isEmpty() && !answering
    }
    fun decisionDraft(input: Draft = draft) = input.takeIf { flowDecisionText && it.text.isNotBlank() && it.attachments.isEmpty() }
    fun canDecideFromInbox(run: FlowRun) = connected && !restoring && !historyBusy && flowHumanValidation &&
        run.id.isNotBlank() && run.waitingForDecision && run.sessionId.isNotBlank() &&
        (run.sessionId != sessionId || waitingValidation == run)
    val flowQueueActive get() = flowRun?.let { !it.humanValidation && !it.switchNode && it.status == "running" } == true && work == Work.RUNNING &&
        info.flag("flow_message_queue") && question.isEmpty() && permission.isEmpty() && !answering
    val canQueue get() = when {
        sendingChange || uncertainSend -> false
        flowRun != null -> flowQueueActive && sessionReady && !restoring
        else -> canCompose && info.flag("message_queue") && turnRequestId.isNotBlank() &&
            work in setOf(Work.RUNNING, Work.SENDING, Work.PREPARING)
    }
    val compacting get() = automaticCompaction || work == Work.COMPACT
    val sessionReady get() = connected && !historyBusy && unavailableSession.isEmpty()
    val codexRemainingPercent: Int? get() {
        if (info.str("provider") != "openai" || info.str("model").isBlank()) return null
        return (info["codex_remaining_percent"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.intOrNull?.takeIf { it in 0..100 }
    }
    val bashPrompt get() = question.takeIf { it.kind == "bash_prompt.requested" }
    val canCompose get() = sessionReady && flowRun == null && !archive && !constructing &&
        (if (implementationView) !completedDive else info.str("active_implementation_id").isEmpty())
    val canStartNew get() = canCompose || (connected && !historyBusy && (flowRun != null || unavailableSession.isNotEmpty()))
    val latest get() = !page.flag("hasNewer")
    val canNavigateTurn get() = canCompose && !completedDive && !implementationView && sessionId.isNotBlank() && !busy && !sendingChange && explainingTurn.isEmpty() && queued == null &&
        unconfirmed == null && threads.values.none { it.branch.str("status") == "running" }
}

internal val nativeCommands = setOf("/daemon", "/new", "/resume", "/connect", "/model", "/permissions", "/mcps", "/worktree", "/walkthrough", "/btw", "/recap", "/compact", "/undo", "/redo", "/about")
private val followUpCommands = nativeCommands - setOf("/model", "/worktree", "/btw", "/recap", "/compact", "/undo", "/redo")

internal fun skillChain(text: String, catalog: List<Record>): List<Record> {
    val leading = leadingSkills(text, catalog)
    val input = text.dropSkillPrefix(leading)
    return leading.map { obj("name" to it.removePrefix("/"), "input" to input) }
}

internal fun leadingSkills(text: String, catalog: List<Record>): List<String> {
    val names = catalog.map { "/${it.str("name")}" }.toSet() - nativeCommands
    var tail = text.trimStart()
    val chain = mutableListOf<String>()
    while (chain.size < 6) {
        val name = tail.takeWhile { !it.isWhitespace() }
        if (name !in names) break
        chain += name
        tail = tail.drop(name.length).trimStart()
    }
    return chain
}

internal fun String.dropSkillPrefix(commands: List<String>): String =
    commands.fold(trimStart()) { rest, command -> rest.removePrefix(command).trimStart() }

internal data class HistoryWindow(val records: List<Record>, val page: Record) {
    fun beforeTurn(id: String): HistoryWindow? {
        val index = records.indexOfFirst { it.str("role") == "user" && it.str("id") == id }
        if (index < 0) return null
        val retained = records.take(index)
        val anchors = retained.mapNotNull { it.historyAnchor() }
        return HistoryWindow(retained, obj("first" to anchors.firstOrNull().orEmpty(), "last" to anchors.lastOrNull().orEmpty(),
            "hasOlder" to page.flag("hasOlder"), "hasNewer" to false))
    }

    fun append(incoming: List<Record>): HistoryWindow {
        if (incoming.isEmpty() || page.flag("hasNewer")) return this
        val additions = if (incoming.size == 1) {
            val id = incoming.first().str("id")
            if (id.isNotEmpty() && records.any { it.str("id") == id }) return this
            incoming
        } else {
            val unseen = incoming.mapTo(mutableSetOf()) { it.str("id") }
            records.forEach { unseen.remove(it.str("id")) }
            incoming.filter { it.str("id").isEmpty() || unseen.remove(it.str("id")) }
        }
        if (additions.isEmpty()) return this
        val combined = records + additions
        // Tool-only updates can't move a live window. Drop snapshot offsets on the first update.
        if ("first" in page && "last" in page && additions.none { it.historyAnchor() != null }) {
            val bounds = if ("start" in page || "end" in page || "total" in page) JsonObject(page - setOf("start", "end", "total")) else page
            return HistoryWindow(combined, bounds)
        }
        // The daemon counts each visible message once, even with multiple text parts or no text on an image-only user message.
        val anchors = combined.mapNotNullTo(linkedSetOf()) { it.historyAnchor() }
        val first = if (anchors.size > 20) anchors.elementAt(anchors.size - 20) else anchors.firstOrNull()
        val trim = if (anchors.size > 20) combined.indexOfFirst { it.historyAnchor() == first } else 0
        // Raw live events do not have a one-to-one mapping to display record offsets.
        // Keep stable message IDs for paging; fetch a server extent for absolute jumps.
        val bounds = JsonObject(page - setOf("start", "end", "total") + obj(
            "first" to first.orEmpty(), "last" to anchors.lastOrNull().orEmpty(),
            "hasOlder" to (page.flag("hasOlder") || trim > 0), "hasNewer" to false))
        if (trim == 0) return HistoryWindow(combined, bounds)
        val retained = combined.drop(trim).toMutableList()
        if (!retained.first().startsTurn) {
            val parent = combined.subList(0, trim).lastOrNull { it.startsTurn || "subsessions" in it }
            parent?.get("subsessions")?.let { retained[0] = JsonObject(retained.first() + ("subsessions" to it)) }
        }
        return HistoryWindow(retained, bounds)
    }
}

private fun Record.historyAnchor(): String? = str("id").takeIf { id -> id.isNotEmpty() && when (str("role")) {
    "user" -> true
    "assistant" -> flag("recap") || (obj("compaction").isEmpty() && hasVisibleText())
    else -> false
} }

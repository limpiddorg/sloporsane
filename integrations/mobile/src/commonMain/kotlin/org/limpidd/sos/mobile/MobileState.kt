package org.limpidd.sos.mobile

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import io.ktor.client.HttpClient
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.TimeMark

internal interface MobileStorage {
    fun preferences(): String?
    fun savePreferences(value: String)
    fun token(endpoint: String): String?
    fun saveToken(endpoint: String, token: String?)
}

internal expect fun daemonHttpClient(): HttpClient
@Composable internal expect fun PlatformBack(enabled: Boolean, action: () -> Unit)
@Composable internal expect fun rememberAttachments(result: (Result<ImageAsset>) -> Unit): AttachmentActions
@Composable internal expect fun attachmentPreview(asset: ImageAsset): ImageBitmap?

internal data class AttachmentActions(val pick: () -> Unit, val paste: () -> Unit)
internal data class Endpoint(val name: String, val url: String)
internal data class Endpoints(val selected: String = "", val saved: List<Endpoint> = emptyList()) {
    fun encode() = obj("selected" to selected, "saved" to saved.map { obj("name" to it.name, "url" to it.url) }).toString()

    companion object {
        fun load(storage: MobileStorage): Endpoints = runCatching {
            val stored = storage.preferences()?.let { Json.parseToJsonElement(it) as? JsonObject } ?: return Endpoints()
            Endpoints(stored.str("selected"), stored.items("saved").map { Endpoint(it.str("name"), normalizedEndpoint(it.str("url"))) })
        }.getOrDefault(Endpoints())
    }
}

internal const val ImageLimit = 5 * 1024 * 1024
internal const val PreviewPixels = 1024
internal data class ImageAsset(val name: String, val mime: String, val base64: String, val size: Int) {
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

internal data class Draft(val text: String = "", val images: List<ImageAsset> = emptyList(), val commands: Boolean = true) {
    val blank get() = text.isBlank() && images.isEmpty()
    fun followedBy(next: Draft) = Draft(listOf(text, next.text).filter(String::isNotEmpty).joinToString("\n\n"), images + next.images, commands && next.commands)
    fun checkBudget() {
        require(images.size <= 8 && images.sumOf { it.size } <= 10 * 1024 * 1024) { "Use at most 8 images and 10 MiB per message." }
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

internal data class MobileState(
    val endpoints: Endpoints,
    val endpoint: String = "",
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val connectionLabel: String = "Not connected",
    val info: Record = emptyRecord,
    val session: Record = emptyRecord,
    val mode: String = "sane",
    val work: Work = Work.IDLE,
    val draft: Draft = Draft(),
    val queued: Draft? = null,
    val unconfirmed: Draft? = null,
    val uncertainSend: Boolean = false,
    val unavailableSession: String = "",
    val records: List<Record> = emptyList(),
    val page: Record = emptyRecord,
    val historyBusy: Boolean = false,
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
) {
    val sessionId get() = session.str("id")
    val discussionId get() = info.str("discussion_id").ifEmpty { session.str("discussion_id") }.ifEmpty { sessionId }
    val implementationView get() = info.flag("implementation_view")
    val archive get() = info.flag("implementation_archive")
    val constructing get() = info.flag("implementation_execution") || info.flag("auto_plan_pending")
    val busy get() = work != Work.IDLE || implementation.str("status") in setOf("running", "revising") || info.flag("auto_plan_running")
    val sessionReady get() = connected && !historyBusy && unavailableSession.isEmpty()
    val canCompose get() = sessionReady && !archive && !constructing &&
        (implementationView || info.str("active_implementation_id").isEmpty())
    val latest get() = !page.flag("hasNewer")
}

internal val nativeCommands = setOf("/daemon", "/new", "/resume", "/connect", "/model", "/permissions", "/mcps", "/worktree", "/btw", "/recap", "/compact", "/undo", "/redo", "/about")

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
    fun append(incoming: List<Record>): HistoryWindow {
        if (incoming.isEmpty() || page.flag("hasNewer")) return this
        val known = records.mapTo(mutableSetOf()) { it.str("id") }
        val additions = incoming.filter { it.str("id").isEmpty() || known.add(it.str("id")) }
        if (additions.isEmpty()) return this
        val combined = records + additions
        // The daemon counts each visible message once, even with multiple text parts or no text on an image-only user message.
        val anchors = combined.mapNotNull { it.historyAnchor() }.distinct()
        val first = anchors.takeLast(20).firstOrNull()
        val trim = if (anchors.size > 20) combined.indexOfFirst { it.historyAnchor() == first } else 0
        // Raw live events do not have a one-to-one mapping to display record offsets.
        // Keep stable message IDs for paging; fetch a server extent for absolute jumps.
        val bounds = JsonObject(page - setOf("start", "end", "total") + obj(
            "first" to first.orEmpty(), "last" to anchors.lastOrNull().orEmpty(),
            "hasOlder" to (page.flag("hasOlder") || trim > 0), "hasNewer" to false))
        return HistoryWindow(combined.drop(trim), bounds)
    }
}

private fun Record.historyAnchor(): String? = str("id").takeIf { id -> id.isNotEmpty() && when (str("role")) {
    "user" -> true
    "assistant" -> flag("recap") || (obj("compaction").isEmpty() && text().isNotBlank())
    else -> false
} }

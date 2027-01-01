package org.limpidd.sos.mobile

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.ZeroCornerSize
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import kotlin.math.roundToInt
import kotlin.time.TimeSource

internal sealed interface TimelineRow { val key: String; val mode: String }
internal data class MessageRow(override val key: String, val text: String, val record: Record, val lastPart: Boolean = true,
                               override val mode: String = "") : TimelineRow
internal data class ActivityRow(override val key: String, val summary: Record = emptyRecord, val items: List<Record> = emptyList(),
                                val imported: Boolean = false, override val mode: String = "") : TimelineRow

// A resumed activity can have both saved references and live results. Never infer sharing from attachments.
internal fun ActivityRow.desktopImages(exports: MutableSet<String>? = null, unavailable: Set<String> = emptySet()) = buildSet<String> {
    fun include(id: JsonElement?, path: JsonElement?) {
        if (id !is JsonPrimitive || !id.isString || id.content.isBlank()) return
        add(id.content)
        if (exports != null && id.content !in unavailable && path is JsonPrimitive && path.isString && path.content.endsWith(".png")) {
            workspacePath(path.content)?.let(exports::add)
        }
    }
    val paths = summary["desktopSavePaths"] as? JsonArray
    (summary["desktopImages"] as? JsonArray)?.forEachIndexed { index, id ->
        include(id, paths?.getOrNull(index))
    }
    for (item in items) {
        val result = item.obj("result")
        if (result.flag("isError")) continue
        val metadata = result.obj("metadata")
        include(metadata["desktop_image"], metadata["desktop_save_path"])
    }
}

internal val Record.startsTurn get() = str("role") == "user" && !str("id").startsWith("steer_")
internal val TimelineRow.startsTurn get() = this is MessageRow && record.startsTurn
internal val TimelineRow?.checkpoint get() = this is MessageRow && record["compaction"] is JsonObject
internal val TimelineRow?.compactionStarted get() = this is MessageRow && key.startsWith("compaction-status-") && text.substringBefore('\n') == "started"
private val TimelineRow.drawer get() = when (this) {
    // The empty placeholder after a user message has no visible header once the reply arrives.
    is ActivityRow -> items.isNotEmpty() || (summary.int("count") ?: 0) > 0
    is MessageRow -> checkpoint || key.startsWith("compaction-status-")
}

internal fun List<TimelineRow>.lastVisibleActivityIndex() = indexOfLast { it is ActivityRow && it.drawer }

// Keep the anchor for steering, but don't show an empty Activity between the message and live waits.
internal fun List<TimelineRow>.activeActivity(hasWaits: Boolean) =
    (lastOrNull() as? ActivityRow)?.takeIf { !hasWaits || it.drawer }

@Composable
internal fun TimelineGap(previous: TimelineRow?, row: TimelineRow) {
    // The drawer headers already include their own vertical padding.
    if (previous != null && row is MessageRow && !row.drawer && (!previous.drawer || row.record.str("role") == "user")) {
        Spacer(Modifier.height(12.dp))
    }
}

internal fun project(records: List<Record>, offset: Int = 0) = TimelineProjection(offset).update(records)

/** A discussion owns one projection. Only an unchanged prefix of immutable records can be reused. */
internal class TimelineProjection(private val offset: Int = 0, private val splitAfter: Set<Int> = emptySet()) {
    private val anchors = mutableMapOf<Int, String>()
    fun flowTarget(flow: DiscussionFlow) = anchors[flow.afterOffset] ?: snapshot.lastOrNull()?.key.orEmpty()

    private var source = emptyList<Record>()
    private var snapshot = emptyList<TimelineRow>()
    private var group = -1
    private var mode = ""
    private val calls = mutableMapOf<String, Pair<Int, Int>>()
    private val textKeys = mutableSetOf<String>()
    private val lastTextRow = mutableMapOf<String, Int>()

    fun update(records: List<Record>): List<TimelineRow> {
        if (source === records) return snapshot
        if (records.size < source.size || source.indices.any { source[it] !== records[it] }) {
            // A page replacement, a trimmed window or an activity purge invalidates all positions.
            source = emptyList()
            snapshot = emptyList()
            group = -1
            mode = ""
            anchors.clear()
            calls.clear()
            textKeys.clear()
            lastTextRow.clear()
        }
        if (source.size == records.size) return snapshot

        val rows = snapshot.toMutableList()
        // A late result can target any earlier group. Copy only touched lists, once per batch.
        val edits = mutableMapOf<Int, MutableList<Record>>()
        fun edit(index: Int) = edits.getOrPut(index) { (rows[index] as ActivityRow).items.toMutableList() }
        fun activity(id: String, summary: Record? = null) {
            if (group >= 0 && summary == null) return
            group = rows.size
            val items = summary?.items("activities").orEmpty()
            rows += ActivityRow(id, summary ?: emptyRecord, items, imported = summary != null, mode = mode)
            items.forEachIndexed { index, item ->
                val call = item.str("callId")
                if (call.isNotEmpty()) calls[call] = group to index
            }
        }
        fun add(id: String, item: Record, callId: String? = null) {
            activity(id)
            val items = edit(group)
            items.add(item)
            if (callId != null) calls[callId] = group to items.lastIndex
        }

        for (index in source.size until records.size) {
            // Child offsets count raw records. Split before the next record, retaining late tool-result links.
            if (index in splitAfter) {
                rows.lastOrNull()?.let { anchors[index] = it.key }
                group = -1
            }
            val record = records[index]
            val rawId = record.str("id")
            val id = rawId.ifEmpty { "message-${offset + index}" }
            val role = record.str("role")
            if (record["compaction"] is JsonObject || (role == "system" && id.startsWith("compaction-status-"))) {
                // Construction and review journals keep the start marker as well as the outcome.
                if (rows.lastOrNull().compactionStarted) rows.removeAt(rows.lastIndex)
                rows += MessageRow(id, record.text(), record, mode = mode)
                group = -1
                continue
            }
            when (role) {
                "activity" -> {
                    // A summary immediately following a user replaces its empty live placeholder.
                    if (records.getOrNull(index - 1)?.str("role") == "user") rows.removeAt(rows.lastIndex)
                    activity(id, record)
                }
                "system" -> when {
                    // End the Activity without displaying the model-only report.
                    id.startsWith("subsession_reply_flow_end_") -> group = -1
                    id.startsWith("background_") -> {
                        // The daemon supplies opaque model context, not a transcript for display.
                        rows += MessageRow(id, "Background command finished", record, mode = mode)
                        group = -1
                    }
                    id.startsWith("review-integrated-") -> {
                        rows += MessageRow(id, record.text(), record); group = -1
                    }
                }
                "user" -> {
                    mode = record.obj("metadata").str("mode").ifEmpty { if (id.startsWith("steer_")) mode else "" }
                    rows += MessageRow(id, record.text(), record, mode = mode); group = -1
                    activity("$id/activity/0")
                }
                else -> {
                    if (role == "assistant" && record.hasVisibleText()) {
                        lastTextRow.remove(rawId)?.let { previous ->
                            rows[previous] = (rows[previous] as MessageRow).copy(lastPart = false)
                        }
                    }
                    if (record.flag("recap")) {
                        rows += MessageRow(id, record.text(), record); group = -1
                        continue
                    }
                    if (record["objective_plan"] != null && record["objective_plan"] != JsonNull) continue
                    val parts = record.items("content")
                    val lastText = parts.indexOfLast { it.kind == "text" && it.str("text").isNotBlank() }
                    parts.forEachIndexed { partIndex, part ->
                        val groupId = "$id/activity/$partIndex"
                        when (part.kind) {
                            "text" -> if (part.str("text").isNotBlank()) {
                                val base = "$id:${record.int("textPart") ?: partIndex}"
                                // Older daemons omit textPart on each projected fragment.
                                val key = if (textKeys.add(base)) base else "$base:fragment-${offset + index}"
                                val last = role == "assistant" && partIndex == lastText
                                if (last) lastTextRow[rawId] = rows.size
                                rows += MessageRow(key, part.str("text"), record, last, mode)
                                group = -1
                            }
                            "reasoning" -> if (part.str("text").isNotBlank()) add(groupId, obj("kind" to "reasoning", "text" to part.str("text")))
                            "tool_call" -> add(groupId, JsonObject(part + obj("kind" to "tool", "skill_name" to record.obj("user_skill").str("name"))), part.str("callId"))
                            "tool_result" -> {
                                val location = calls[part.str("callId")]
                                if (location == null) add(groupId, obj("kind" to "tool", "callId" to part.str("callId"), "toolName" to "Tool", "result" to part))
                                else {
                                    val (rowIndex, itemIndex) = location
                                    val items = edit(rowIndex)
                                    items[itemIndex] = JsonObject(items[itemIndex] + ("result" to part))
                                    if (items[itemIndex].str("toolName") == "stop_flow" && part.obj("metadata").flag("flow_stopped")) group = -1
                                }
                            }
                        }
                    }
                    val model = record.obj("model_call")
                    if (group >= 0 && model.isNotEmpty()) {
                        val item = rows[group] as ActivityRow
                        val old = item.summary.obj("model_call")
                        val duration = (old.long("duration_ms") ?: 0) + (model.long("duration_ms") ?: 0)
                        val tokens = model.long("output_tokens")?.let { it + (old.long("output_tokens") ?: 0) }
                        rows[group] = item.copy(summary = JsonObject(item.summary + obj("model_call" to obj("duration_ms" to duration, "output_tokens" to tokens))))
                    }
                }
            }
        }
        for ((index, items) in edits) rows[index] = (rows[index] as ActivityRow).copy(items = items)
        source = records
        snapshot = rows
        return rows
    }
}

@Composable
internal fun CompactionDrawer(mode: String, row: MessageRow? = null, attempt: String = "", markdown: MarkdownCache? = null) {
    var expanded by remember(row?.key) { mutableStateOf(false) }
    val active = row == null
    TimelineHeader(mode, active, expanded, SlopModeColor, { expanded = !expanded }) {
        Text("Compaction", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = SlopModeColor)
        if (active) {
            LoadingBuoy(SlopModeColor)
            if (attempt.isNotBlank()) Text(attempt, style = MaterialTheme.typography.bodySmall, color = SlopModeColor)
        }
    }
    if (expanded) Column(Modifier.fillMaxWidth().padding(start = timelineIndent(mode) + 18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (row == null) Muted("Summarizing earlier messages…")
        else {
            Markdown(row.text, markdown)
            val metadata = row.record.obj("metadata")
            if (metadata.str("model").isNotBlank()) MessageFooter(metadata)
        }
    }
}

internal class ChangeExplanation(val turn: String, val loading: Boolean, val text: String?, val enabled: Boolean, val request: () -> Unit)

internal fun MobileState.changeExplanation(row: MessageRow, request: (String) -> Unit): ChangeExplanation? {
    // A page may start after the user message, so the daemon's saved handle is authoritative.
    if (implementationView || archive || row.mode == "sane" || !row.lastPart || row.checkpoint ||
        row.record.flag("recap") || row.record.str("role") != "assistant") return null
    val turn = (row.record.obj("metadata")["explain_changes"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (turn.isNullOrBlank()) return null
    return ChangeExplanation(turn, explainingTurn == turn, changeExplanations[turn], canNavigateTurn) { request(turn) }
}

@Composable
private fun MessageFooter(metadata: Record, explanation: ChangeExplanation? = null) {
    val info = listOf(metadata.str("model"), reasoningLabel(metadata.str("reasoning")), duration(metadata.long("duration_ms")))
        .filter(String::isNotBlank).joinToString(" · ")
    val color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
    val style = MaterialTheme.typography.labelSmall
    if (explanation == null) {
        if (info.isNotBlank()) Text(info, Modifier.fillMaxWidth().padding(top = 4.dp), textAlign = TextAlign.End, color = color, style = style)
        return
    }
    var expanded by remember(explanation.turn, explanation.text) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.semantics {
            if (explanation.loading) stateDescription = "Loading"
            else if (explanation.text != null) stateDescription = if (expanded) "Expanded" else "Collapsed"
        }.clickable(enabled = !explanation.loading && (explanation.enabled || explanation.text != null), role = Role.Button) {
            if (explanation.text == null) explanation.request() else expanded = !expanded
        }.heightIn(min = 48.dp).padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (explanation.loading || explanation.text != null) Chevron(color, if (expanded) 0f else -90f)
            Text("Explain changes", color = color, style = style, fontWeight = FontWeight.Normal, textDecoration = TextDecoration.Underline)
            if (explanation.loading) LoadingBuoy(color, Modifier.size(24.dp))
        }
        Text(info, Modifier.weight(1f), textAlign = TextAlign.End, color = color, style = style)
    }
    if (expanded && explanation.text != null) Column(Modifier.padding(start = 18.dp)) { Markdown(explanation.text) }
}

internal val MessageRow.rendersWorkspaceLinks get() = record.str("role") == "assistant" && !record.flag("recap") &&
    !drawer && !key.startsWith("review-integrated-")

// Automation starts a turn like user input but has no human author or turn actions.
internal val MessageRow.crewmateFlowLabel: String?
    get() = if (record.str("role") != "user") null else when (record.str("crewmateFlowEvent")) {
        "check" -> FlowNodeKind.CREWMATE_CHECK.title
        "update" -> "Flow update"
        else -> null
    }

@Composable
private fun DiveDecision(accepted: Boolean, comment: String) {
    val tone = if (accepted) Mint else Color(0xFFFF8093)
    val icon = if (accepted) ChatIcon.CheckCircle else ChatIcon.CloseCircle
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().background(tone.copy(alpha = .07f), CompactShape.copy(topStart = ZeroCornerSize, bottomStart = ZeroCornerSize))
        .drawBehind { drawRect(tone, size = Size(3.dp.toPx(), size.height)) }
        .padding(start = 17.dp, end = 14.dp, top = 11.dp, bottom = 11.dp)) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.padding(end = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                icon.Draw(tone, Modifier.size(22.dp))
                Text(if (accepted) "Accepted" else "Refused", color = tone, style = MaterialTheme.typography.titleMedium)
                Text("by you", color = muted, style = MaterialTheme.typography.bodyMedium)
            }
            Text("Human validation", color = muted, style = MaterialTheme.typography.bodySmall)
        }
        if (comment.isNotBlank()) SelectionContainer {
            Text(comment, Modifier.padding(start = 30.dp, top = 5.dp), style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
internal fun MessageCard(row: MessageRow, markdown: MarkdownCache? = null, openFile: WorkspaceLinks? = null,
                         child: Boolean = false, explanation: ChangeExplanation? = null, flow: FlowRunDiscussion? = null,
                         files: ConversationFiles? = null, openImage: ((Int) -> Unit)? = null,
                         highlight: UnseenReply? = null, crewmateName: String? = null, pausedCheck: FlowRun? = null,
                         actions: @Composable () -> Unit = {}, objective: @Composable () -> Unit = {}) {
    val record = row.record
    when {
        record.flag("recap") -> Surface(
            shape = CompactShape, color = Slate, contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, Lagoon.copy(alpha = 0.25f)),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Conversation Recap", color = Lagoon, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Markdown(row.text, markdown)
            }
        }
        row.drawer -> CompactionDrawer(row.mode, row, markdown = markdown)
        record.str("role") == "system" && row.key.startsWith("background_") -> Muted(row.text)
        row.key.startsWith("review-integrated-") -> Muted("Previous review incorporated")
        record.str("role") == "user" -> {
            val verdict = record.str("diveDecision")
            if (verdict == "accepted" || verdict == "refused") {
                DiveDecision(verdict == "accepted", row.text)
                return
            }
            val event = row.crewmateFlowLabel
            if (event != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        ChatIcon.Compass.Draw(Lagoon, Modifier.size(16.dp))
                        Text(event, style = MaterialTheme.typography.titleSmall)
                        if (pausedCheck != null) {
                            Spacer(Modifier.weight(1f))
                            FlowStatus(pausedCheck)
                        }
                    }
                    Muted(row.text)
                }
                return
            }
            val work = flow?.takeIf { it.source.validationContext == null && it.source.anchor.isNotBlank() && it.source.anchor == row.key }
            if (work != null && work.previousContext.isNotEmpty()) key(work.source.id, work.attached) {
                PreviousContext(work.previousContext, markdown)
            }
            Column(Modifier.fillMaxWidth().background(Slate, CompactShape).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    MessageAuthor(if (child) "Parent" else if (work != null) "SOS · New work" else "You", row.mode)
                    Spacer(Modifier.weight(1f))
                    actions()
                }
                if (work != null) FlowWorkMessage(work, if (work.source.humanValidation) row.text else work.request ?: row.text)
                else if (row.text.isNotEmpty()) SelectionContainer {
                    Text(remember(row) { row.userText() }, style = MaterialTheme.typography.bodyLarge)
                }
                val attachments = remember(row) { row.userImages() }
                if (files != null && openImage != null && attachments.isNotEmpty()) {
                    ImageStack(attachments.size) { number ->
                        val reference = attachments[number]
                        ConversationThumbnail(files, reference, reference.name, load = { files.image(reference) }) { openImage(number) }
                    }
                } else record.items("images").forEach { image -> ImageEvidence(image) }
            }
        }
        else -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val result = flow?.results?.get(row.key)
            if (result != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ModeGlyph(row.mode)
                FlowVerdict(result.status, if (flow.source.humanValidation) flow.source.sourceName else flow.source.agentName)
            } else if (record["implementation_plan"] is JsonObject) Muted("Implementation plan")
            else MessageAuthor(when {
                crewmateName != null -> crewmateName
                flow?.attached != true || !flow.source.humanValidation -> "Assistant"
                flow.source.legacyValidation -> flow.source.sourceName
                else -> "Validator"
            }, row.mode)
            CompositionLocalProvider(LocalConversationFiles provides files) {
                Box(Modifier.fillMaxWidth().replyHighlight(highlight)) {
                    Markdown(result?.output ?: row.text, markdown, openFile.takeIf { row.rendersWorkspaceLinks })
                }
            }
            if (row.lastPart && flow?.attached != true && result == null) {
                MessageFooter(record.obj("metadata"), explanation)
                objective()
            }
        }
    }
}

@Composable
private fun MessageAuthor(name: String, mode: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        ModeGlyph(mode)
        Muted(name)
    }
}

@Composable
internal fun SharedScreenshot(number: Int, enabled: Boolean, load: suspend () -> ImageAsset,
                              onAvailability: (Boolean) -> Unit = {}, open: (ImageAsset) -> Unit) {
    val image = remember { LoadState<ImageAsset>() }
    val scope = rememberCoroutineScope()
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(enabled, visible) {
        if (enabled && visible && image.value == null) image.run(load)
        if (!enabled || !visible) image.value = null
    }
    val asset = image.value
    LaunchedEffect(asset, image.error) {
        if (asset != null || image.error.isNotEmpty()) onAvailability(asset != null)
    }
    Box(Modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }) {
        val label = when {
            !enabled -> "Shared screenshot $number"
            image.error.isNotEmpty() -> "Retry screenshot $number"
            else -> "Open screenshot $number"
        }
        val action: (() -> Unit)? = when {
            !enabled -> null
            asset != null -> { { open(asset) } }
            image.error.isNotEmpty() -> { { scope.launch { image.run(load) } } }
            else -> null
        }
        ImageCard(label, action) {
            when {
                enabled && asset != null -> attachmentPreview(asset, 512)?.let { Image(it, null, Modifier.fillMaxSize()) }
                image.error.isNotEmpty() -> Muted("Shared screenshot unavailable.")
                visible && enabled -> LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun ImageEvidence(image: Record) {
    val label = image.str("name").ifEmpty { image.str("origin").ifEmpty { "Image" } }
    Folding(label, caption = "Attachment", color = Sky) {
        Text(listOf(image.str("mime"), if (image.int("width") != null) "${image.int("width")} × ${image.int("height")}" else "", image.str("id")).filter(String::isNotBlank).joinToString(" · "))
        if (image.str("origin").isNotBlank()) Muted(image.str("origin"))
    }
}

@Composable
internal fun ActivityCard(row: ActivityRow, state: MobileState, controller: MobileController, mutable: Boolean = true,
                          active: Boolean = false, details: (suspend (String, Int?) -> Record)? = null,
                          turnStart: kotlin.time.TimeMark? = null, showWaits: Boolean = true) {
    val loader = details ?: if (mutable) controller::activity else null
    val detail = state.groupDetails[row.key]
    val group = detail ?: row.summary
    val loaded = remember(detail, row.items) { detail?.items("activities").orEmpty().ifEmpty { row.items } }
    val count = maxOf(group.int("count") ?: 0, loaded.size)
    if (count == 0 && !active) return
    val kinds = remember(group, loaded) { activityKinds(group, loaded) }
    key(state.detailsEpoch.takeIf { row.imported } ?: 0) {
        var expanded by remember(row.key) { mutableStateOf(false) }
        ActivityHeader(active, expanded, count, kinds, group, turnStart, row.mode) { expanded = !expanded }
        if (expanded) Column(Modifier.fillMaxWidth().activityBody(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val load = remember(row.key) { LoadState<Record>() }
            val scope = rememberCoroutineScope()
            if (row.imported && group["activities"] == null && count > 0 && loader != null) {
                LaunchedEffect(row.key) { load.run { loader(row.key, null) } }
                if (load.busy) Progress("Loading activity…")
                Failure(load.error)
                if (load.error.isNotEmpty()) TextButton(onClick = { scope.launch { load.run { loader(row.key, null) } } }) { Text("Retry") }
            }
            val items = remember(load.value, loaded) { load.value?.items("activities") ?: loaded }
            // Unchanged tools need no new inputs when another result updates this group.
            val importedGroup = row.key.takeIf { row.imported }
            val refused = remember(items) {
                items.filter { it.obj("result").obj("metadata").items("permissions").any { p -> p.str("decision") == "ai_refused" } }
            }
            if (refused.isNotEmpty()) {
                Text("Refused tools", Modifier.verdictContrast(SlopModeColor), color = SlopModeColor, style = MaterialTheme.typography.labelLarge)
                refused.forEachIndexed { index, item -> key(item.str("callId"), index) { RefusalCard(importedGroup, item, state, controller, loader, mutable) } }
                HorizontalDivider()
                Muted("History")
            }
            items.forEachIndexed { index, item -> key(item.str("callId"), index) { ToolItem(importedGroup, item, state, loader) } }
        }
        if (active && showWaits) {
            val waits = remember(row, detail) { waitStatuses(listOf(row), details = state.groupDetails) }
            for ((id, label) in waits) key(id) { WaitStatus(label, row.mode) }
        }
    }
}

internal fun waitStatuses(rows: List<TimelineRow>, shells: Map<String, LiveShell> = emptyMap(),
                          details: Map<String, Record> = emptyMap()): Map<String, String> = buildMap {
    // A cached group can predate a live result, or supply calls absent from a collapsed summary.
    val completed = mutableSetOf<String>()
    fun collect(items: List<Record>) {
        for (item in items) {
            val id = item.str("callId")
            if (id.isBlank() || id in shells || id in completed) continue
            if (item.obj("result").isNotEmpty()) {
                remove(id)
                completed.add(id)
            } else if (item.str("toolName") == "wait") getOrPut(id) { item.waitLabel() }
        }
    }
    for (index in (rows.indexOfLast { it.startsTurn } + 1) until rows.size) {
        val row = rows[index] as? ActivityRow ?: continue
        details[row.key]?.let { collect(it.items("activities")) }
        collect(row.items)
    }
    // Restored-only calls predate the live command stream, which retains its launch order.
    for ((id, shell) in shells) {
        if (shell.waiting || shell.job.isNotEmpty() || shell.slow) put(id, shell.label.trimEnd(' ', '.', '…'))
    }
}

@Composable
private fun Modifier.waitHighlight(): Modifier {
    if (LocalReducedMotion.current) return this
    val phase = rememberInfiniteTransition(label = "Wait").animateFloat(-0.25f, 1.25f,
        infiniteRepeatable(tween(3500, easing = LinearEasing)), label = "Wait highlight")
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        if (size.width > 0f) {
            val middle = Offset(size.width * phase.value, center.y)
            val spread = Offset(size.width * .25f, 0f)
            val edge = Color.White.copy(alpha = 0f)
            drawRect(Brush.linearGradient(listOf(edge, Color.White, edge), middle - spread, middle + spread), blendMode = BlendMode.SrcAtop)
        }
    }
}

@Composable
internal fun WaitStatus(label: String, mode: String) {
    val reduced = LocalReducedMotion.current
    var dots by remember(label, reduced) { mutableIntStateOf(if (reduced) 3 else 1) }
    if (!reduced) LaunchedEffect(label) {
        while (true) { delay(500); dots = dots % 3 + 1 }
    }
    // Align with Activity, reserving all three dots outside the highlight.
    Row(Modifier.padding(start = timelineIndent(mode) + 18.dp)) {
        Muted(label, Modifier.weight(1f, fill = false).alignByBaseline().waitHighlight())
        Text(buildAnnotatedString {
            append("...")
            if (dots < 3) addStyle(SpanStyle(color = Color.Transparent), dots, 3)
        }, Modifier.alignByBaseline().clearAndSetSemantics { }, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RefusalCard(importedGroup: String?, item: Record, state: MobileState, controller: MobileController,
                        loader: (suspend (String, Int?) -> Record)?, canApprove: Boolean) {
    val meta = item.obj("result").obj("metadata")
    val id = meta.str("refused_message_id")
    val approved = state.manualApprovals[id] ?: meta.flag("manually_approved")
    val score = meta.items("permissions").lastOrNull { it.str("decision") == "ai_refused" }?.let(::confidence)
    Folding("${toolName(item)} · ${score?.let { "Confidence $it" } ?: "Confidence unavailable"}${if (approved) " · Manually approved" else ""}", color = decisionColor(approved), compact = true) {
        val detail = toolDetail(importedGroup, item, state, loader)
        val action = detail?.obj("result")?.obj("metadata")?.obj("refused_action") ?: emptyRecord
        if (detail != null) {
            val arguments = detail.obj("arguments")
            if (item.str("toolName") == "edit" && arguments.isBatchEdit()) {
                val files = editFiles(arguments, detail.obj("result").obj("metadata"), proposed = true)
                if (files.isEmpty()) Muted("No recorded file paths.") else EditPreview(files)
            } else CodeBlock(pretty(arguments), "Exact arguments")
            if (action.isNotEmpty()) Muted("Working directory: ${action.str("working_directory")}\nPermission workspace: ${action.str("workspace")}")
        }
        if (id.isEmpty()) Muted("This older refusal has no saved authorization target.")
        if (canApprove) {
            val scope = rememberCoroutineScope()
            val update = remember(id) { LoadState<Record>() }
            var confirm by remember(id) { mutableStateOf(false) }
            if (confirm) Confirm("Approve this exact action?", "This does not run it. The permission can be used on a later turn in this session and never bypasses Sane.",
                "Approve", { confirm = false }, approval = true) {
                scope.launch { update.run { controller.ask("permission.manual", "sessionId" to state.sessionId, "refusedMessageId" to id, "approved" to true) } }
            }
            TextButton(onClick = {
                if (approved) scope.launch { update.run { controller.ask("permission.manual", "sessionId" to state.sessionId, "refusedMessageId" to id, "approved" to false) } }
                else confirm = true
            }, enabled = state.connected && id.isNotEmpty() && detail != null && !update.busy,
                colors = ButtonDefaults.textButtonColors(contentColor = decisionColor(!approved))) {
                Text(if (approved) "Revoke approval" else "Approve")
            }
            Failure(update.error)
        }
    }
}

internal fun memoryDiffs(tool: String, result: Record): List<String> {
    if (tool !in memoryUpdateTools || result.flag("isError")) return emptyList()
    val metadata = result.obj("metadata")
    if (metadata.flag("cancelled")) return emptyList()
    return metadata.items("memory_diffs").mapNotNull { field ->
        val title = field["title"] as? JsonPrimitive ?: return@mapNotNull null
        val diff = field["diff"] as? JsonPrimitive ?: return@mapNotNull null
        if (!title.isString || title.content.isBlank() || !diff.isString) return@mapNotNull null
        diff.content.takeIf { it.lineSequence().any(hunkHeader::containsMatchIn) }
    }
}

@Composable
private fun ToolItem(importedGroup: String?, item: Record, state: MobileState, loader: (suspend (String, Int?) -> Record)?) {
    if (item.str("kind") == "reasoning") {
        Folding("Reasoning", color = Lagoon, compact = true) { toolDetail(importedGroup, item, state, loader)?.str("text")?.let { Markdown(it) } }
        return
    }
    val metadata = item.obj("result").obj("metadata")
    val trace = state.decisions[item.str("callId")].orEmpty()
    val replay = metadata.obj("approved_action").takeIf { it.isNotEmpty() }
        ?: trace.firstOrNull { item.str("toolName") == "rerun_approved_action" && it.str("decision") == "manually_approved" }
        ?: emptyRecord
    val tool = replay.str("tool").ifEmpty { item.str("toolName") }
    val arguments = replay.obj("arguments").takeIf { it.isNotEmpty() }
        ?: replay.obj("details").obj("arguments").takeIf { it.isNotEmpty() } ?: item.obj("arguments")
    val votes = metadata.items("permissions").ifEmpty { item.items("permissions").ifEmpty { trace } }
    val result = item.obj("result")
    if (tool == "read" && !arguments.flag("outline") && !rangedRead(arguments, result)) {
        ToolHeading(toolTitle(tool, item, arguments, votes), Sand, Modifier.heightIn(min = ActivityEntryHeight).padding(horizontal = 8.dp))
        if (result.flag("isError")) Failure(renderValue(result["output"]))
        return
    }
    val color = when {
        tool == "read" -> Sand
        metadata.str("refused_message_id").isNotEmpty() -> SlopModeColor
        tool in memoryTools -> Depth
        item.isSkillActivity(tool) -> Mint
        else -> Coral
    }
    // Per-file drawers keep the same call ID, permission and lazy activity index.
    val files = if (tool == "edit" || tool == "apply_patch") editFiles(arguments, metadata) else emptyList()
    repeat(maxOf(1, files.size)) { index ->
        val file = files.getOrNull(index)
        val title = toolTitle(tool, item, arguments, votes, file)
        Folding(title.prefix.text, color = color, compact = true, header = { ToolHeading(title, color, Modifier.weight(1f)) }) {
            val detail = toolDetail(importedGroup, item, state, loader) ?: return@Folding
            val args = if (replay.isEmpty()) detail.obj("arguments") else arguments
            val recorded = detail.obj("result")
            val meta = recorded.obj("metadata")
            val display = meta.obj("display")
            val change = if (file == null || detail === item) file else editFiles(args, meta).getOrNull(index) ?: file
            val patches = memoryDiffs(tool, recorded)
            if (change != null) Muted(change.description)
            else if (patches.isEmpty() && tool != "read" && !(tool == "edit" && args.isBatchEdit())) CodeBlock(pretty(args), "Arguments")
            when {
                recorded.flag("isError") -> Failure(if (meta.items("permissions").any { it.str("decision") == "ai_refused" }) "Action not executed: AI Check refused or was unavailable." else renderValue(recorded["output"]))
                patches.isNotEmpty() -> patches.forEach { CodeBlock(it, diff = true) }
                tool == "read" && "sections" in display -> ReadSections(recorded)
                tool == "read" && display.str("type") == "file" -> {
                    display.str("notice").takeIf { it.isNotEmpty() }?.let { Muted(it) }
                    CodeBlock(display.str("text"), display.str("path"), plain = display.flag("outline"))
                    if (!display.flag("outline")) {
                        Muted("Lines ${display.str("lineStart")}–${display.str("lineEnd")} · ${display.str("totalLines")} total")
                        if (meta.flag("truncated")) Muted("Output truncated")
                    }
                }
                tool == "grep" -> CodeBlock(grepOutput(renderValue(recorded["output"])), "Result")
                change != null && change.patch.isNotEmpty() -> CodeBlock(change.patch, diff = true)
                change != null -> if (recorded.isNotEmpty()) Muted("No textual changes")
                tool == "write" && args.str("content").isNotEmpty() -> CodeBlock(args.str("content"), args.str("filePath"))
                tool !in memoryTools && meta.items("files").isNotEmpty() -> EditPreview(editFiles(args, meta))
                tool !in memoryTools && meta.str("diff").isNotEmpty() -> CodeBlock(meta.str("diff"), "Diff", diff = true)
                tool == "webfetch" && args.str("format") == "markdown" -> Markdown(renderValue(recorded["output"]))
                else -> CodeBlock(renderValue(recorded["output"]).substringBefore("\n\n<shell_metadata>"), "Result")
            }
            recorded.items("images").forEach { ImageEvidence(it) }
            detail.items("images").forEach { ImageEvidence(it) }
        }
    }
}

@Composable
private fun toolDetail(importedGroup: String?, item: Record, state: MobileState, load: (suspend (String, Int?) -> Record)?): Record? {
    val index = item.int("activityIndex")
    // A reattached pending call can receive a full live result after a detail was cached.
    if (importedGroup == null || index == null || load == null || item.obj("result").kind == "tool_result") return item
    state.itemDetails[importedGroup to index]?.let { return it }
    val detail = remember(importedGroup, index) { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    LaunchedEffect(importedGroup, index) { detail.run { load(importedGroup, index) } }
    if (detail.busy) Progress("Loading details…")
    Failure(detail.error)
    if (detail.error.isNotEmpty()) TextButton(onClick = { scope.launch { detail.run { load(importedGroup, index) } } }) { Text("Retry details") }
    return detail.value
}

private val shells = setOf("bash", "bash_prompt", "wait")
internal data class ToolTitle(val prefix: androidx.compose.ui.text.AnnotatedString, val label: String, val exit: Int?)

internal fun toolTitle(tool: String, item: Record, args: Record, votes: List<Record>, file: EditFile? = null): ToolTitle {
    val result = item.obj("result")
    val meta = result.obj("metadata")
    val shell = tool in shells
    val exit = meta.int("exit")?.takeIf { shell && !meta.flag("cancelled") && !meta.flag("timedOut") }
    val status = when {
        tool == "read" -> if (result.flag("isError")) "Failed" else ""
        result.isEmpty() -> "Pending"
        meta.str("background_job").isNotBlank() -> "Moved to background"
        meta.flag("cancelled") -> if (meta.flag("started")) "Cancelled" else "Not run"
        (result.flag("isError") && exit == null) || (shell && meta.flag("timedOut")) -> "Failed"
        else -> "Completed"
    }
    val label = when {
        file != null -> file.label
        shell -> args.str("mainCommand")
        tool == "grep" || tool == "glob" -> args.str("pattern")
        else -> meta.str("filepath").ifEmpty { args.str("filePath") }.ifEmpty { meta.items("files").singleOrNull()?.str("filePath").orEmpty() }
    }.replace('\n', ' ').replace('\r', ' ').trim()
    val permissions = votes.mapNotNull { vote ->
        val decision = vote.str("decision")
        val score = (vote["confidence"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it in 0.0..1.0 }?.let {
            (kotlin.math.round(it * 1e11) / 1e9).toString().removeSuffix(".0") + "%"
        }
        val text = when (decision) {
            "ai_accepted", "ai_refused" -> "AI" + score?.let { " $it" }.orEmpty()
            "yes", "no", "always", "manually_approved" -> (if (decision == "no") "Human Refused" else "Human") + score?.let { " (AI $it)" }.orEmpty()
            else -> return@mapNotNull null
        }
        text to decisionColor(decision != "no" && decision != "ai_refused")
    }.distinct()
    val prefix = buildAnnotatedString {
        val server = meta.str("mcp_server").ifEmpty { item.str("mcp_server") }
        val name = meta.str("mcp_tool").ifEmpty { item.str("mcp_tool") }
        append(when {
            server.isNotEmpty() && name.isNotEmpty() -> "mcp • $server • $name"
            tool.startsWith("mcp_") -> "mcp"
            else -> tool
        })
        if (tool == "skill") args.str("name").ifEmpty { item.str("skill_name") }.takeIf { it.isNotBlank() }?.let { append(" · $it") }
        if (tool == "read" && args.flag("outline")) append(" · Outline")
        for ((text, color) in permissions) {
            append(" • ")
            withStyle(SpanStyle(color = color, background = Ink)) { append(text) }
        }
        if (status.isNotEmpty()) {
            append(if (permissions.isEmpty()) " · " else " • ")
            val color = when (status) { "Completed" -> SaneModeColor; "Failed" -> SlopModeColor; else -> Color.Unspecified }
            withStyle(SpanStyle(color = color, background = if (color == Color.Unspecified) Color.Unspecified else Ink)) { append(status) }
        }
    }
    val separator = if (tool in listOf("read", "write", "edit", "apply_patch")) " · " else " • "
    return ToolTitle(prefix, if (label.isEmpty()) "" else separator + label, exit)
}

@Composable
private fun ToolHeading(title: ToolTitle, color: Color, modifier: Modifier) {
    ProvideTextStyle(MaterialTheme.typography.bodySmall) {
        Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f, fill = false), verticalAlignment = Alignment.CenterVertically) {
                Text(title.prefix, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (title.label.isNotEmpty()) Text(title.label, color = SosColors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            title.exit?.let { exit ->
                Text(" · ", color = color)
                val tint = decisionColor(exit == 0)
                Text("Exit code $exit", Modifier.verdictContrast(tint), color = tint, maxLines = 1)
            }
        }
    }
}

private fun confidence(value: Record) = (value["confidence"] as? JsonPrimitive)?.doubleOrNull?.let { "${(it * 100).roundToInt()}%" }
private fun toolName(item: Record): String {
    val result = item.obj("result").obj("metadata")
    val tool = item.str("toolName")
    val server = result.str("mcp_server").ifEmpty { item.str("mcp_server") }
    if (server.isNotEmpty()) return "$server · ${result.str("mcp_tool").ifEmpty { item.str("mcp_tool") }.ifEmpty { tool }}"
    if (item.str("skill_script").isNotEmpty()) return "${item.str("skill_script")} script · ${item.str("skill_script_path")}"
    return tool.ifEmpty { "Tool" }
}

internal fun renderValue(value: JsonElement?): String = when (value) {
    null, JsonNull -> ""
    is JsonPrimitive -> value.content
    else -> Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), value)
}
internal fun pretty(value: Record) = renderValue(value)
internal fun reasoningLabel(level: String) = if (level == "none") "No reasoning" else level.replaceFirstChar { it.uppercase() }
internal fun duration(ms: Long?): String {
    if (ms == null) return ""
    val sec = ms / 1_000
    return when { sec >= 3_600 -> "${sec / 3_600}h ${(sec / 60) % 60}m"; sec >= 60 -> "${sec / 60}m ${sec % 60}s"; else -> "${sec}s" }
}
internal fun throughput(model: Record): String {
    val tokens = model.long("output_tokens") ?: return ""
    val ms = model.long("duration_ms")?.takeIf { it > 0 } ?: return ""
    val tenths = (tokens * 10_000.0 / ms).roundToInt()
    return "${tenths / 10}.${tenths % 10} tok/s"
}

internal fun retryStatus(retry: Record, elapsedSeconds: Long): String {
    val attempt = retry.int("attempt")?.takeIf { it > 0 } ?: return ""
    val limit = retry.int("limit")?.let { "/$it" }.orEmpty()
    val reason = retry.str("error").ifBlank { retry.str("reason") }
    val seconds = (retry.long("seconds") ?: 0) - elapsedSeconds
    val status = if (seconds > 0) "Retrying in ${seconds}s" else "Reconnecting…"
    return "$reason\nRetry $attempt$limit · $status".trimStart()
}

@Composable
internal fun RetryNotice(retry: Record) {
    var elapsed by remember(retry) { mutableLongStateOf(0L) }
    LaunchedEffect(retry) {
        val start = TimeSource.Monotonic.markNow()
        while (elapsed < (retry.long("seconds") ?: 0)) {
            delay(1_000)
            elapsed = start.elapsedNow().inWholeSeconds
        }
    }
    val status = retryStatus(retry, elapsed)
    if (status.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LoadingBuoy(SlopModeColor)
        Text(status, style = MaterialTheme.typography.bodySmall, color = SlopModeColor, fontWeight = FontWeight.Bold)
    }
}

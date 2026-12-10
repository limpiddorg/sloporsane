package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import kotlin.math.roundToInt

internal sealed interface TimelineRow { val key: String }
internal data class MessageRow(override val key: String, val text: String, val record: Record, val lastPart: Boolean = true,
                               val mode: String = "") : TimelineRow
internal data class ActivityRow(override val key: String, val summary: Record = emptyRecord, val items: List<Record> = emptyList(),
                                val imported: Boolean = false) : TimelineRow

/** Use the daemon's group IDs for both live and projected records. Results resolve by call ID. */
internal fun project(records: List<Record>): List<TimelineRow> {
    val rows = mutableListOf<TimelineRow>()
    var group = -1
    var mode = ""
    val calls = mutableMapOf<String, Pair<Int, Int>>()
    val textKeys = mutableSetOf<String>()
    val lastTextRecord = records.withIndex().filter { it.value.str("role") == "assistant" && it.value.text().isNotBlank() }
        .associate { it.value.str("id") to it.index }
    fun activity(id: String): Int {
        if (group < 0) { group = rows.size; rows += ActivityRow(id) }
        return group
    }
    fun add(id: String, item: Record): Pair<Int, Int> {
        val index = activity(id)
        val row = rows[index] as ActivityRow
        rows[index] = row.copy(items = row.items + item)
        return index to row.items.size
    }
    records.forEachIndexed { index, record ->
        val id = record.str("id").ifEmpty { "message-$index" }
        when (record.str("role")) {
            "activity" -> {
                group = rows.size
                val items = record.items("activities")
                rows += ActivityRow(id, record, items, imported = true)
                items.forEachIndexed { itemIndex, item -> if (item.str("callId").isNotEmpty()) calls[item.str("callId")] = group to itemIndex }
            }
            "system" -> if (id.startsWith("compaction-status-") || id.startsWith("review-integrated-")) {
                rows += MessageRow(id, record.text(), record); group = -1
            }
                "user" -> {
                mode = record.obj("metadata").str("mode")
                rows += MessageRow(id, record.text(), record, mode = mode); group = -1
                if (records.getOrNull(index + 1)?.str("role") != "activity") activity("$id/activity/0")
            }
            else -> {
                if (record.flag("recap") || record["compaction"] is JsonObject) {
                    rows += MessageRow(id, record.text(), record); group = -1
                    return@forEachIndexed
                }
                if (record["objective_plan"] != null && record["objective_plan"] != JsonNull) return@forEachIndexed
                val parts = record.items("content")
                val lastText = parts.indexOfLast { it.kind == "text" && it.str("text").isNotBlank() }
                parts.forEachIndexed { partIndex, part ->
                    val groupId = "$id/activity/$partIndex"
                    when (part.kind) {
                        "text" -> if (part.str("text").isNotBlank()) {
                            val base = "$id:${record.int("textPart") ?: partIndex}"
                            // Older daemons omit textPart on each projected fragment.
                            val key = if (textKeys.add(base)) base else "$base:fragment-$index"
                            rows += MessageRow(key, part.str("text"), record,
                                partIndex == lastText && lastTextRecord[record.str("id")] == index, mode)
                            group = -1
                        }
                        "reasoning" -> if (part.str("text").isNotBlank()) add(groupId, obj("kind" to "reasoning", "text" to part.str("text")))
                        "tool_call" -> calls[part.str("callId")] = add(groupId, JsonObject(part + obj("kind" to "tool", "skill_name" to record.obj("user_skill").str("name"))))
                        "tool_result" -> {
                            val location = calls[part.str("callId")]
                            if (location == null) add(groupId, obj("kind" to "tool", "callId" to part.str("callId"), "toolName" to "Tool", "result" to part))
                            else {
                                val (rowIndex, itemIndex) = location
                                val row = rows[rowIndex] as ActivityRow
                                rows[rowIndex] = row.copy(items = row.items.toMutableList().apply {
                                    this[itemIndex] = JsonObject(this[itemIndex] + ("result" to part))
                                })
                            }
                        }
                    }
                }
                if (group >= 0) {
                    val item = rows[group] as ActivityRow
                    val model = record.obj("model_call")
                    if (model.isNotEmpty()) {
                        val old = item.summary.obj("model_call")
                        val duration = (old.long("duration_ms") ?: 0) + (model.long("duration_ms") ?: 0)
                        val tokens = model.long("output_tokens")?.let { it + (old.long("output_tokens") ?: 0) }
                        rows[group] = item.copy(summary = JsonObject(item.summary + obj("model_call" to obj("duration_ms" to duration, "output_tokens" to tokens))))
                    }
                }
            }
        }
    }
    return rows
}

@Composable
internal fun MessageCard(row: MessageRow, objective: @Composable () -> Unit = {}) {
    val record = row.record
    when {
        record.flag("recap") -> Panel { Text("Conversation Recap", color = Lagoon); Markdown(row.text) }
        record["compaction"] is JsonObject || row.key.startsWith("compaction-status-") ->
            Panel(color = Ink) { Folding("Compaction", color = Rose) { Markdown(row.text) } }
        row.key.startsWith("review-integrated-") -> Muted("Previous review incorporated")
        record.str("role") == "user" -> {
            val metadata = record.obj("metadata")
            Panel {
                MessageAuthor("You", row.mode)
                if (row.text.isNotEmpty()) SelectionContainer {
                    val skills = metadata.words("invoked_skills")
                    Text(buildAnnotatedString {
                        row.text.lines().forEachIndexed { i, line ->
                            if (i > 0) append('\n')
                            when {
                                line.startsWith('>') -> withStyle(SpanStyle(color = Sand, background = Ink)) { append("▌ ${line.removePrefix(">").trimStart()}") }
                                i == 0 && skills.isNotEmpty() -> {
                                    var rest = line
                                    for (skill in skills) {
                                        val prefix = rest.takeWhile(Char::isWhitespace)
                                        val token = "/$skill"
                                        if (!rest.drop(prefix.length).startsWith(token)) break
                                        append(prefix); withStyle(SpanStyle(color = Mint)) { append(token) }
                                        rest = rest.drop(prefix.length + token.length)
                                    }
                                    append(rest)
                                }
                                else -> append(line)
                            }
                        }
                    }, style = MaterialTheme.typography.bodyLarge)
                }
                record.items("images").forEach { image -> ImageEvidence(image) }
            }
        }
        else -> Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (record["implementation_plan"] is JsonObject) Muted("Implementation plan")
            else MessageAuthor("Assistant", row.mode)
            Markdown(row.text)
            if (row.lastPart) {
                val metadata = record.obj("metadata")
                val info = listOf(metadata.str("model"), reasoningLabel(metadata.str("reasoning")), duration(metadata.long("duration_ms")))
                    .filter(String::isNotBlank).joinToString(" · ")
                if (info.isNotBlank()) Muted(info)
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
internal fun ImageEvidence(image: Record) {
    val label = image.str("name").ifEmpty { image.str("origin").ifEmpty { "Image" } }
    Folding(label, caption = "Attachment", color = Sky) {
        Text(listOf(image.str("mime"), if (image.int("width") != null) "${image.int("width")} × ${image.int("height")}" else "", image.str("id")).filter(String::isNotBlank).joinToString(" · "))
        if (image.str("origin").isNotBlank()) Muted(image.str("origin"))
    }
}

@Composable
internal fun ActivityCard(row: ActivityRow, state: MobileState, controller: MobileController, mutable: Boolean = true,
                          active: Boolean = false, details: (suspend (String, Int?) -> Record)? = null) {
    val loader = details ?: if (mutable) controller::activity else null
    val group = state.groupDetails[row.key] ?: row.summary
    val loaded = group.items("activities").ifEmpty { row.items }
    val count = maxOf(group.int("count") ?: 0, loaded.size)
    val waiting = active && loaded.any { it.str("toolName") == "wait" && it.obj("result").isEmpty() }
    if (count == 0 && !active) return
    val metrics = listOf(duration(group.long("duration_ms") ?: group.obj("metadata").long("duration_ms")), throughput(group.obj("model_call")))
        .filter(String::isNotBlank).joinToString(" · ")
    val kind = when { "refused" in group.words("kinds") -> Rose; "reasoning" in group.words("kinds") -> Lagoon; else -> Coral }
    key(state.detailsEpoch.takeIf { row.imported } ?: 0) {
        Folding(if (active) "Activity · working" else "Activity · $count ${if (count == 1) "entry" else "entries"}", caption = metrics, color = kind) {
            val load = remember(row.key) { LoadState<Record>() }
            val scope = rememberCoroutineScope()
            if (row.imported && group["activities"] == null && count > 0 && loader != null) {
                LaunchedEffect(row.key) { load.run { loader(row.key, null) } }
                if (load.busy) Progress("Loading activity…")
                Failure(load.error)
                if (load.error.isNotEmpty()) TextButton(onClick = { scope.launch { load.run { loader(row.key, null) } } }) { Text("Retry") }
            }
            val items = load.value?.items("activities") ?: loaded
            val refused = items.filter { it.obj("result").obj("metadata").items("permissions").any { p -> p.str("decision") == "ai_refused" } }
            if (refused.isNotEmpty()) {
                Text("Refused tools", color = Rose, style = MaterialTheme.typography.labelLarge)
                refused.forEachIndexed { index, item -> key(item.str("callId"), index) { RefusalCard(row, item, state, controller, loader, mutable) } }
                HorizontalDivider()
                Muted("History")
            }
            items.forEachIndexed { index, item -> key(item.str("callId"), index) { ToolItem(row, item, state, loader) } }
        }
        if (waiting) {
            val status = loaded.lastOrNull { it.str("toolName") == "wait" && it.obj("result").isEmpty() }?.obj("arguments")?.str("status").orEmpty().trimEnd('.')
            if (status.isNotBlank()) Progress(status)
        }
    }
}

@Composable
private fun RefusalCard(row: ActivityRow, item: Record, state: MobileState, controller: MobileController,
                        loader: (suspend (String, Int?) -> Record)?, canApprove: Boolean) {
    val meta = item.obj("result").obj("metadata")
    val id = meta.str("refused_message_id")
    val approved = state.manualApprovals[id] ?: meta.flag("manually_approved")
    val score = meta.items("permissions").lastOrNull { it.str("decision") == "ai_refused" }?.let(::confidence)
    Folding("${toolName(item)} · ${score?.let { "Confidence $it" } ?: "Confidence unavailable"}${if (approved) " · Manually approved" else ""}", color = if (approved) Mint else Rose) {
        val detail = toolDetail(row, item, state, loader)
        val action = detail?.obj("result")?.obj("metadata")?.obj("refused_action") ?: emptyRecord
        if (detail != null) {
            CodeBlock(pretty(detail.obj("arguments")), "Exact arguments")
            if (action.isNotEmpty()) Muted("Working directory: ${action.str("working_directory")}\nPermission workspace: ${action.str("workspace")}")
        }
        if (id.isEmpty()) Muted("This older refusal has no saved authorization target.")
        if (canApprove) {
            val scope = rememberCoroutineScope()
            val update = remember(id) { LoadState<Record>() }
            var confirm by remember(id) { mutableStateOf(false) }
            if (confirm) Confirm("Approve this exact action?", "This does not run it. The permission can be used on a later turn in this session and never bypasses Sane.", "Approve", { confirm = false }) {
                scope.launch { update.run { controller.ask("permission.manual", "sessionId" to state.sessionId, "refusedMessageId" to id, "approved" to true) } }
            }
            TextButton(onClick = {
                if (approved) scope.launch { update.run { controller.ask("permission.manual", "sessionId" to state.sessionId, "refusedMessageId" to id, "approved" to false) } }
                else confirm = true
            }, enabled = state.connected && id.isNotEmpty() && detail != null && !update.busy) { Text(if (approved) "Revoke approval" else "Approve") }
            Failure(update.error)
        }
    }
}

@Composable
private fun ToolItem(row: ActivityRow, item: Record, state: MobileState, loader: (suspend (String, Int?) -> Record)?) {
    if (item.str("kind") == "reasoning") {
        Folding("Reasoning", color = Lagoon) { toolDetail(row, item, state, loader)?.str("text")?.let { Markdown(it) } }
        return
    }
    val tool = item.str("toolName")
    val metadata = item.obj("result").obj("metadata")
    val arguments = item.obj("arguments")
    val title = toolName(item)
    val votes = (metadata.items("permissions") + state.decisions[item.str("callId")].orEmpty()).map(::permissionLabel).filter(String::isNotBlank).distinct()
    val label = listOf(title, when (tool) {
        "read", "write", "edit" -> arguments.str("filePath")
        "glob", "grep" -> arguments.str("pattern")
        "bash", "bash_prompt", "wait" -> arguments.str("mainCommand")
        "skill" -> arguments.str("name")
        else -> arguments.words("filePaths").joinToString()
    }, when {
        item.obj("result").isEmpty() -> "Pending"
        metadata.flag("timedOut") -> "Timed out"
        metadata.flag("cancelled") -> "Cancelled"
        item.obj("result").flag("isError") -> "Failed"
        metadata.int("exit") != null -> "Exit ${metadata.int("exit")}"
        else -> "Completed"
    }).filter(String::isNotBlank).joinToString(" · ")
    if (tool == "read") {
        Text(label, color = Sand, style = MaterialTheme.typography.bodySmall)
        if (item.obj("result").flag("isError")) Failure(renderValue(item.obj("result")["output"]))
        return
    }
    Folding(label, caption = votes.joinToString(" · "), color = Coral) {
        val detail = toolDetail(row, item, state, loader) ?: return@Folding
        val args = detail.obj("arguments")
        val result = detail.obj("result")
        val meta = result.obj("metadata")
        CodeBlock(pretty(args), "Arguments")
        when {
            result.flag("isError") -> Failure(if (meta.items("permissions").any { it.str("decision") == "ai_refused" }) "Action not executed: AI Check refused or was unavailable." else renderValue(result["output"]))
            tool == "write" && args.str("content").isNotEmpty() -> CodeBlock(args.str("content"), args.str("filePath"))
            meta.items("files").isNotEmpty() -> meta.items("files").forEach { file ->
                Folding(file.str("filePath").ifEmpty { file.str("filepath") }, caption = file.kind.ifEmpty { file.str("type") }) {
                    CodeBlock(file.str("patch"), "Diff", diff = true)
                }
            }
            meta.str("diff").isNotEmpty() -> CodeBlock(meta.str("diff"), "Diff", diff = true)
            tool == "webfetch" && args.str("format") == "markdown" -> Markdown(renderValue(result["output"]))
            else -> CodeBlock(renderValue(result["output"]).substringBefore("\n\n<shell_metadata>"), "Result")
        }
        result.items("images").forEach { ImageEvidence(it) }
        detail.items("images").forEach { ImageEvidence(it) }
    }
}

@Composable
private fun toolDetail(row: ActivityRow, item: Record, state: MobileState, load: (suspend (String, Int?) -> Record)?): Record? {
    val index = item.int("activityIndex")
    if (!row.imported || index == null || load == null) return item
    state.itemDetails[row.key to index]?.let { return it }
    val detail = remember(row.key, index) { LoadState<Record>() }
    val scope = rememberCoroutineScope()
    LaunchedEffect(row.key, index) { detail.run { load(row.key, index) } }
    if (detail.busy) Progress("Loading details…")
    Failure(detail.error)
    if (detail.error.isNotEmpty()) TextButton(onClick = { scope.launch { detail.run { load(row.key, index) } } }) { Text("Retry details") }
    return detail.value
}

private fun permissionLabel(entry: Record): String {
    val confidence = confidence(entry)
    return when (entry.str("decision")) {
        "yes" -> "Allowed"
        "no" -> "Denied"
        "always" -> "Always yes"
        "ai_accepted" -> "Accepted by AI${confidence?.let { " · $it" }.orEmpty()}"
        "ai_refused" -> "Refused by AI${confidence?.let { " · $it" }.orEmpty()}"
        "manually_approved" -> "Manually approved"
        else -> entry.str("decision")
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
internal fun reasoningLabel(level: String) = if (level == "none") "No reasoning" else level
internal fun duration(ms: Long?): String {
    if (ms == null) return ""
    val sec = ms / 1_000
    return when { sec >= 3_600 -> "${sec / 3_600}h ${(sec / 60) % 60}m"; sec >= 60 -> "${sec / 60}m ${sec % 60}s"; else -> "${sec}s" }
}
internal fun throughput(model: Record): String {
    val tokens = model.long("output_tokens") ?: return ""
    val ms = model.long("duration_ms")?.takeIf { it > 0 } ?: return ""
    return "${(tokens * 1_000.0 / ms).roundToInt()} tok/s"
}

@Composable
internal fun RetryNotice(retry: Record) {
    var seconds by remember(retry) { mutableStateOf((retry.long("delay_ms") ?: 0) / 1000) }
    LaunchedEffect(retry) { while (seconds > 0) { delay(1_000); seconds-- } }
    if (retry.isNotEmpty()) Progress("Connection problem · Retry ${retry.int("attempt") ?: "?"}/${retry.int("limit") ?: 10} · ${if (seconds > 0) "Retrying in ${seconds}s" else "Reconnecting…"}")
}

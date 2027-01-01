package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

internal val hunkHeader = Regex("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@")
internal data class DiffHunk(val path: String, val index: Int, val patch: String, val source: Record, val explanation: String, val order: Long?)

internal fun diffHunks(diff: Record): List<DiffHunk> {
    val path = diff.str("path")
    if (path.isEmpty()) return emptyList()
    val explanations = diff.words("hunk_explanations")
    val ordering = diff.words("hunk_order").map(String::toLongOrNull)
    val lines = diff.str("patch").lineSequence().toList()
    val starts = lines.indices.filter { hunkHeader.containsMatchIn(lines[it]) }
    if (starts.isEmpty()) return listOf(DiffHunk(path, 0, lines.joinToString("\n"), diff, explanations.joinToString("\n"), ordering.filterNotNull().minOrNull()))
    return starts.mapIndexed { fileIndex, start ->
        val patch = lines.subList(start, starts.getOrNull(fileIndex + 1) ?: lines.size).joinToString("\n")
        DiffHunk(path, fileIndex, patch, diff, explanations.getOrNull(fileIndex).orEmpty(), ordering.getOrNull(fileIndex))
    }
}

internal fun Record.orderedHunks() = items("diffs").flatMap(::diffHunks)
    .sortedWith(compareBy({ it.order == null }, { it.order ?: 0 }))

internal fun Record.inspectablePart(path: String? = null): Int = items("substeps").indexOfFirst { part ->
    part.flag("complete") && !part.skipped() && part.items("diffs").any { path == null || it.str("path") == path }
}

internal data class DiffLine(val number: Int?, val sign: Char, val text: String)
internal data class HistoricalFile(val lines: List<DiffLine>, val positions: List<Int>) {
    fun changedHunk(line: Int): Int? {
        if (lines[line].sign == ' ') return null
        // The file uses patch order, not the global review order.
        return positions.indexOfLast { it <= line }.takeIf { it >= 0 }
    }
}

internal fun historicalFile(file: Record): HistoricalFile? {
    val hunks = diffHunks(file)
    val snapshot = (file["after"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val after = snapshot.split('\n').let { if (it.lastOrNull() == "") it.dropLast(1) else it }
    if (hunks.isEmpty()) return null
    val output = mutableListOf<DiffLine>()
    val positions = mutableListOf<Int>()
    var cursor = 0
    for (hunk in hunks) {
        val range = hunkHeader.find(hunk.patch.lineSequence().firstOrNull().orEmpty()) ?: return null
        val size = range.groupValues[4].ifEmpty { "1" }.toIntOrNull() ?: return null
        val start = (range.groupValues[3].toIntOrNull() ?: return null) - if (size == 0) 0 else 1
        if (start !in cursor..after.size || size > after.size - start) return null
        while (cursor < start) { output += DiffLine(cursor + 1, ' ', after[cursor]); cursor++ }
        positions += output.size
        var old = range.groupValues[1].toIntOrNull() ?: return null
        for (line in hunk.patch.lineSequence().drop(1)) when (line.firstOrNull()) {
            '-' -> output += DiffLine(old++, '-', line.drop(1))
            '+', ' ' -> {
                if (cursor >= start + size) return null
                if (line[0] == ' ') old++
                output += DiffLine(cursor + 1, line[0], after[cursor]); cursor++
            }
        }
        if (cursor != start + size) return null
    }
    while (cursor < after.size) { output += DiffLine(cursor + 1, ' ', after[cursor]); cursor++ }
    return HistoricalFile(output, positions)
}

@Composable
internal fun DiffInspection(zone: DiffHunk, index: Int, count: Int, explain: Boolean, toggleExplanation: () -> Unit,
                            reviewing: Boolean = false, mark: (@Composable () -> Unit)? = null,
                            selectLocal: (Int) -> Unit = {}, select: (Int) -> Unit) {
    var full by remember(zone.path) { mutableStateOf(true) }
    val document by key(zone.source) {
        produceState<HistoricalFile?>(null) { value = withContext(Dispatchers.Default) { historicalFile(zone.source) } }
    }
    val file = document
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.background(Slate, CompactShape), verticalAlignment = Alignment.CenterVertically) {
                ImplementIcon(ChatIcon.Right, "Previous hunk", index > 0, 180f) { select(index - 1) }
                Text("${index + 1} / $count", style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
                ImplementIcon(ChatIcon.Right, "Next hunk", index + 1 < count) { select(index + 1) }
            }
            Text(zone.path, Modifier.weight(1f).padding(horizontal = 9.dp), color = Sand, maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleSmall, fontFamily = FontFamily.Monospace)
            if (reviewing) mark?.invoke()
            else if (file != null) ImplementIcon(if (full) ChatIcon.Code else ChatIcon.File,
                if (full) "Show patch" else "Show full file") { full = !full }
        }
        HorizontalDivider(color = ImplementationLine)
        if (!reviewing) {
            val explanation = zone.explanation.ifBlank { "No explanation is available for this saved diff." }
            Row(Modifier.fillMaxWidth().background(Color(0xFF1E2429)).padding(start = 13.dp, end = 5.dp, top = 7.dp, bottom = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChatIcon.Info.Draw(Lagoon, Modifier.padding(top = 9.dp).size(16.dp))
                Column(Modifier.weight(1f).heightIn(max = 146.dp).verticalScrollCompat().padding(vertical = 7.dp)) {
                    if (explain) Markdown(explanation)
                    else Text(explanation, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                ImplementIcon(ChatIcon.Right, if (explain) "Collapse explanation" else "Expand explanation", rotation = if (explain) -90f else 90f,
                    click = toggleExplanation)
            }
            HorizontalDivider(color = ImplementationLine)
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF131619))) {
            if (file != null && full && file.lines.isNotEmpty()) {
                HistoricalCode(file, zone.index, reviewing, selectLocal)
            } else Column(Modifier.fillMaxSize().verticalScrollCompat()) {
                CodeBlock(zone.patch.ifBlank { "No text patch is available for this change." }, "Historical diff", diff = true)
            }
        }
        if (!reviewing && mark != null) Box(Modifier.fillMaxWidth().padding(12.dp)) { mark() }
    }
}

@Composable
private fun HistoricalCode(file: HistoricalFile, hunk: Int, reviewing: Boolean, selectLocal: (Int) -> Unit) {
    val center = remember(file, hunk) {
        val start = file.positions[hunk]
        (start until file.lines.size).firstOrNull { file.lines[it].sign != ' ' } ?: start
    }
    val list = key(file, hunk, reviewing) { rememberLazyListState(center) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = maxWidth
        // Only re-anchor when the selected hunk or available code area changes, not on live messages.
        LaunchedEffect(list, constraints.maxHeight) { list.scrollToItem(center, -constraints.maxHeight / 3) }
        SelectionContainer {
            CodeViewport(null, list) {
                itemsIndexed(file.lines) { lineIndex, line ->
                    val target = file.changedHunk(lineIndex)
                    val current = target == hunk
                    val fill = when (line.sign) {
                        '+' -> if (current) Color(0xFF194335) else Color(0xFF153129)
                        '-' -> if (current) Color(0xFF46212F) else Color(0xFF351E27)
                        else -> Color.Transparent
                    }
                    val tap = if (target != null && !current) Modifier.clickable(role = Role.Button, onClickLabel = "Select hunk ${target + 1}") {
                        selectLocal(target)
                    } else Modifier
                    Row(Modifier.widthIn(min = width).background(fill).then(tap)) {
                        val muted = Color(0xFF8998A8)
                        val gutter = if (current) Modifier.background(ImplementationGutter).leadingRule(Lagoon) else Modifier.background(Color(0xFF131619))
                        val style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, lineHeight = 24.sp)
                        val padding = Modifier.padding(vertical = 5.dp)
                        Text(line.number?.toString().orEmpty().padStart(3), gutter.padding(5.dp), color = if (current) Lagoon else muted, style = style)
                        Text("${line.sign}  ", padding, style = style, color = if (line.sign == '+') Mint else Rose)
                        Text(remember(line) { codeLine(line.text, diff = false) }, padding, style = style, softWrap = false)
                    }
                }
            }
        }
    }
}

internal data class SnapshotEntry(val path: String, val directory: Boolean, val changed: Boolean = false)
private fun String.safeRepositoryPath() = isNotEmpty() && !startsWith('/') && split('/').none { it in setOf("", ".", "..") || it.any(Char::isISOControl) }
private fun String.directoryName() = substringBeforeLast('/', "")
private fun String.relativeTo(root: String) = if (root.isNotBlank()) removePrefix(root.trimEnd('/') + "/") else this

internal suspend fun MobileController.snapshotEntries(session: String, step: Int, tree: String, path: String): List<SnapshotEntry> {
    require(tree.isNotBlank() && (path.isEmpty() || path.safeRepositoryPath())) { "No snapshot directory is available." }
    val reply = ask("implementation.directory", "sessionId" to session, "step" to step, "tree" to tree, "path" to path)
    require(reply.kind == "implementation.directory" && reply.str("sessionId") == session && reply.str("tree") == tree && reply.str("path") == path) {
        "Unexpected snapshot directory."
    }
    return reply.items("entries").mapNotNull { item ->
        val name = item.str("name")
        if ('/' !in name && name.safeRepositoryPath()) SnapshotEntry(if (path.isEmpty()) name else "$path/$name", item.flag("directory")) else null
    }
}

@Composable
internal fun SnapshotChanges(state: MobileState, controller: MobileController, step: Int, version: Int, base: Record,
                             changes: List<Record>, selected: String?, visible: Boolean, open: (String) -> Unit) {
    val tree = base.str("repository_tree")
    val root = base.str("repository_root")
    val actual = remember(changes, root) { changes.associateBy { it.str("path").relativeTo(root) } }
    val repository = remember(actual) { actual.keys.filter(String::safeRepositoryPath).toSet() }
    val finalDirectories = remember(repository) { repository.map(String::directoryName).toSet() }
    val ancestors = remember(repository) { repository.flatMap { path -> generateSequence(path.directoryName()) { it.takeIf(String::isNotEmpty)?.directoryName() }.toList() }.toSet() }
    val cached = remember(state.sessionId, tree, root) { mutableStateMapOf<String, List<SnapshotEntry>>() }
    val failures = remember(state.sessionId, tree, root) { mutableStateMapOf<String, String>() }
    val loading = remember(state.sessionId, tree, root) { mutableStateListOf<String>() }
    val expanded = remember(state.sessionId, step, version, tree) { mutableStateMapOf<String, Boolean>() }
    var showAll by remember(state.sessionId, step, version, tree) { mutableStateOf(false) }
    var showing by remember(state.sessionId, step, version, tree) { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    val online = state.connected && !state.historyBusy && tree.isNotBlank()
    suspend fun read(path: String, retry: Boolean = false) {
        if (!online || path in cached || path in loading || (!retry && path in failures)) return
        loading.add(path); failures.remove(path)
        try {
            cached[path] = controller.snapshotEntries(state.sessionId, step, tree, path)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { failures[path] = e.message ?: "Snapshot directory unavailable." }
        finally { loading.remove(path) }
    }
    LaunchedEffect(visible, online, tree, step, finalDirectories, showAll, showing) {
        if (visible && showing && online && actual.isNotEmpty()) for (path in setOf("") + (if (showAll) ancestors else finalDirectories)) read(path)
    }
    fun children(path: String): List<SnapshotEntry> {
        val entries = cached[path].orEmpty().associateBy { it.path }.toMutableMap()
        for (directory in ancestors) if (directory.isNotEmpty() && directory.directoryName() == path) entries[directory] = SnapshotEntry(directory, true, true)
        for (file in repository) if (file.directoryName() == path) entries[file] = SnapshotEntry(file, false, true)
        return entries.values.sortedBy { it.path }
    }
    fun compactEnd(entry: SnapshotEntry): SnapshotEntry {
        if (showAll || !entry.directory || !entry.changed) return entry
        var last = entry
        while (last.path !in finalDirectories && last.path !in expanded) {
            val next = children(last.path).singleOrNull() ?: break
            if (!next.directory || !next.changed) break
            last = next
        }
        return last
    }
    val extra = actual.keys - repository
    Column(Modifier.padding(horizontal = 15.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable(role = Role.Button) { showing = !showing },
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Chevron(SosColors.onSurfaceVariant, if (showing) 0f else -90f)
            Text("Changes", style = MaterialTheme.typography.titleSmall, color = SosColors.onSurfaceVariant, letterSpacing = 1.sp)
        }
        if (showing) {
            if (actual.isEmpty()) Muted("No changes yet.")
            else if (tree.isEmpty()) Muted("No repository baseline is available. Preserved changes are still shown.")
            @Composable fun Directory(path: String, depth: Int) {
                val content = children(path)
                val required = content.filter { it.changed }.toSet()
                val neighbors = if (!showAll && path in finalDirectories) content.filterNot { it.changed }.take((5 - required.size).coerceAtLeast(0)).toSet() else content.toSet()
                val visible = content.filter { it in required || it in neighbors }
                failures[path]?.let { issue ->
                    Failure(issue)
                    TextButton(onClick = { scope.launch { read(path, retry = true) } }, enabled = online) { Text("Retry directory") }
                }
                if (path in loading) Progress("Loading directory…")
                for (entry in visible) key(entry.path) {
                    val end = compactEnd(entry)
                    val label = end.path.removePrefix(if (path.isEmpty()) "" else "$path/")
                    val inset = Modifier.padding(start = (depth.coerceAtMost(7) * 10).dp)
                    if (entry.directory) {
                        val opened = expanded[end.path] ?: entry.changed
                        Row(inset.fillMaxWidth().clickable(role = Role.Button) {
                            expanded[end.path] = !opened
                            if (!opened) scope.launch { read(end.path, retry = true) }
                        }.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Chevron(SosColors.onSurfaceVariant, if (opened) 0f else -90f)
                            ChatIcon.Folder.Draw(Sky, Modifier.size(15.dp))
                            Text(label, color = SosColors.onSurfaceVariant, maxLines = if (showAll) Int.MAX_VALUE else 1,
                                overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleSmall)
                        }
                        if (opened) Directory(end.path, depth + 1)
                    } else if (entry.changed) {
                        val file = actual.getValue(entry.path)
                        val patch = file.str("patch")
                        val added = remember(patch) { patch.lineSequence().any { it.startsWith('+') && !it.startsWith("+++") } }
                        val removed = remember(patch) { patch.lineSequence().any { it.startsWith('-') && !it.startsWith("---") } }
                        val fill = if (file.str("path") == selected) SosColors.onSurface.copy(alpha = .08f) else Color.Transparent
                        Row(inset.fillMaxWidth().background(fill, CompactShape).clickable(role = Role.Button) { open(file.str("path")) }
                            .padding(start = 18.dp, end = 6.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ChatIcon.File.Draw(SosColors.onSurfaceVariant, Modifier.size(15.dp))
                            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            if (added) Text("+", color = Mint)
                            if (removed) Text("−", color = Rose)
                        }
                    } else Muted(label, inset.padding(vertical = 4.dp))
                }
                if (visible.size < content.size) Muted("…")
            }
            Directory("", 0)
            for (file in extra) TextButton(onClick = { open(actual.getValue(file).str("path")) }) { Text(file, color = Mint) }
            if (tree.isNotEmpty() && actual.isNotEmpty()) TextButton(onClick = { showAll = !showAll; expanded.clear() },
                shape = CompactShape, colors = ButtonDefaults.textButtonColors(containerColor = ButtonSurface)) { Text(if (showAll) "Compact" else "Show all") }
        }
    }
}

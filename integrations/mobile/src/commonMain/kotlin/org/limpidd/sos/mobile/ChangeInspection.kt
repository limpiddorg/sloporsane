package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

private val hunkHeader = Regex("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@")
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

internal data class DiffLine(val number: Int?, val sign: Char, val text: String)
internal data class HistoricalFile(val lines: List<DiffLine>, val positions: List<Int>)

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
        for (line in hunk.patch.lineSequence().drop(1)) when (line.firstOrNull()) {
            '-' -> output += DiffLine(null, '-', line.drop(1))
            '+', ' ' -> {
                if (cursor >= start + size) return null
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
                            ask: (() -> Unit)? = null, select: (Int) -> Unit) {
    var full by remember(zone.path) { mutableStateOf(true) }
    val document by key(zone.source) {
        produceState<HistoricalFile?>(null) { value = withContext(Dispatchers.Default) { historicalFile(zone.source) } }
    }
    Panel {
        Text(zone.path, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleMedium)
        FlowActions {
            OutlinedButton(onClick = { select(index - 1) }, enabled = index > 0) { Text("Previous hunk") }
            OutlinedButton(onClick = { select(index + 1) }, enabled = index + 1 < count) { Text("Next hunk") }
            TextButton(onClick = toggleExplanation) { Text(if (explain) "Hide explanation" else "Show explanation") }
            if (ask != null) Button(onClick = ask) { Text("Ask about this hunk") }
        }
        Muted("Change ${index + 1} of $count · Frozen evidence")
        if (explain) Panel(color = Ink) { Markdown(zone.explanation.ifBlank { "No explanation is available for this saved diff." }) }
        val file = document
        if (file != null) Row(verticalAlignment = Alignment.CenterVertically) {
            FilterChip(full, onClick = { full = true }, label = { Text("Full file") })
            Spacer(Modifier.width(6.dp))
            FilterChip(!full, onClick = { full = false }, label = { Text("Patch") })
        }
        if (file != null && full && file.lines.isNotEmpty()) {
            val center = (file.positions.getOrNull(zone.index) ?: 0).coerceIn(0, file.lines.lastIndex)
            val end = file.positions.getOrNull(zone.index + 1) ?: file.lines.size
            val list = key(zone.path) { rememberLazyListState(center) }
            LaunchedEffect(file, zone.index) { list.scrollToItem(center) }
            Surface(color = Ink) {
                // A bounded lazy viewport exposes the complete stored file without reading the daemon's checkout.
                CodeViewport(340.dp, list) {
                    itemsIndexed(file.lines) { lineIndex, line ->
                        val changed = line.sign != ' '
                        Row {
                            val gutter = if (changed && lineIndex in center until end) Color(0xFF3A4655) else Ink
                            Text((line.number?.toString()?.padStart(4) ?: "    ") + " ${line.sign}",
                                Modifier.background(gutter).padding(horizontal = 4.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            val code = remember(line) { codeLine(line.sign + line.text, diff = true).subSequence(1, line.text.length + 1) }
                            Text(code, Modifier.padding(horizontal = 5.dp), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), softWrap = false)
                        }
                    }
                }
            }
        } else CodeBlock(zone.patch.ifBlank { "No text patch is available for this change." }, "Historical diff", diff = true)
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
                             changes: List<Record>, selected: String?, open: (String) -> Unit) {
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
    var showing by remember(state.sessionId, step, version, tree) { mutableStateOf(false) }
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
    LaunchedEffect(online, tree, step, finalDirectories, showAll, showing) {
        if (showing && online) for (path in setOf("") + (if (showAll) ancestors else finalDirectories)) read(path)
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
    Panel {
        FlowActions {
            TextButton(onClick = { showing = !showing }) { Text("${if (showing) "Hide" else "Show"} changes · ${actual.size}") }
            if (showing && tree.isNotEmpty()) TextButton(onClick = { showAll = !showAll; expanded.clear() }) { Text(if (showAll) "Compact" else "Show all") }
        }
        if (showing) {
            if (tree.isEmpty()) Muted("No repository baseline is available. Preserved changes are still shown.")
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
                        Text("${if (opened) "▾" else "▸"} $label", inset.fillMaxWidth().clickable {
                            expanded[end.path] = !opened
                            if (!opened) scope.launch { read(end.path, retry = true) }
                        }.padding(vertical = 8.dp), color = if (entry.changed) Sky else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        if (opened) Directory(end.path, depth + 1)
                    } else if (entry.changed) {
                        val file = actual.getValue(entry.path)
                        TextButton(onClick = { open(file.str("path")) }, modifier = inset) {
                            Text("${if (file.str("path") == selected) "›" else "•"} $label", color = Mint)
                        }
                    } else Muted(label, inset.padding(vertical = 4.dp))
                }
                if (visible.size < content.size) Muted("…")
            }
            Directory("", 0)
            for (file in extra) TextButton(onClick = { open(actual.getValue(file).str("path")) }) { Text(file, color = Mint) }
        }
    }
}

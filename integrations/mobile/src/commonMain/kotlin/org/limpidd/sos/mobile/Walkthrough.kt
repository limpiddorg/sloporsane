package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.limpidd.sos.mobile.resources.Res

@Composable internal expect fun WalkthroughReader(html: String)

internal class WalkthroughFile(viewer: String, document: Record) {
    val name = "walkthrough-${document.long("id")}-v${document.long("version")}.html"
    val html = """<!doctype html><html lang="en"><meta charset="utf-8">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'">
    <meta name="viewport" content="width=device-width, initial-scale=1"><title>Walkthrough</title><body style="margin:0"><div id="viewer"></div>
    <script type="application/json" id="doc">${document.toString().replace("<", "\\u003c")}</script>
    <script type="module">$viewer
    renderWalkthrough(document.getElementById('viewer'), JSON.parse(document.getElementById('doc').textContent));
    </script></body></html>"""
}

@Composable
internal fun WalkthroughScreen(state: MobileState, controller: MobileController) {
    val scope = rememberCoroutineScope()
    val result = remember { LoadState<Record>() }
    var listing by remember { mutableStateOf(emptyRecord) }
    val resume = listing.obj("resume")
    var preview by remember { mutableStateOf(emptyRecord) }
    var commits by remember { mutableStateOf(listOf<Record>()) }
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var head by remember { mutableStateOf("") }
    var more by remember { mutableStateOf(false) }
    val scroll = rememberLazyListState()
    var mode by remember { mutableStateOf("") }
    var base by remember { mutableStateOf("") }
    var file by remember { mutableStateOf<WalkthroughFile?>(null) }
    val available = state.connected && !state.busy && !state.historyBusy && !state.constructing && !state.archive
    val enabled = available && !result.busy
    suspend fun list() = result.run { controller.ask("walkthrough", "action" to "list").also { listing = it } }
    LaunchedEffect(available) { if (available && file == null) list() }
    fun history(older: Boolean = false) {
        scope.launch {
            result.run {
                if (!older) search = query.trim()
                val reply = controller.ask("walkthrough", "action" to "history", "query" to search,
                    "offset" to (if (older) commits.size else 0), "base" to (if (older) head else ""))
                head = reply.str("head")
                more = reply.flag("more")
                commits = if (older) commits + reply.items("commits") else reply.items("commits")
                if (!older) scroll.scrollToItem(0)
                reply
            }
        }
    }
    fun request(action: String, entry: Record = emptyRecord) {
        scope.launch {
            result.run {
                val reply = controller.ask("walkthrough", "action" to action, "scope" to mode, "base" to base.trim(),
                    "id" to (entry.long("id") ?: 0L), "version" to (entry.long("version") ?: 0L),
                    "confirmation" to preview.str("confirmation"))
                if (action == "preview") preview = reply.obj("preview")
                else file = WalkthroughFile(Res.readBytes("files/viewer.js").decodeToString(), reply.obj("document"))
                reply
            }
        }
    }
    file?.let { current ->
        val save = remember(current) { LoadState<Unit>() }
        val bytes = remember(current) { current.html.encodeToByteArray() }
        val download = rememberDownload(current.name, "text/html", bytes, save)
        Column {
            FlowActions {
                TextButton(onClick = {
                    file = null; mode = "existing"; base = ""; preview = emptyRecord
                    if (available) scope.launch { list() }
                }) { Text("Versions") }
                TextButton(enabled = !save.busy, onClick = download) { Text("Download HTML") }
                if (result.value?.flag("unchanged") == true) Muted("No new changes.")
            }
            Failure(save.error) { save.error = "" }
            WalkthroughReader(current.html)
        }
        return
    }
    ScreenColumn {
        if (!available) Muted("Open an idle discussion to use Walkthrough.")
        if (result.busy) Progress("Preparing walkthrough…")
        Failure(result.error)
        if (preview.isNotEmpty()) {
            Section("Since ${preview.str("base").take(8)}", preview.str("subject"))
            Text("Commits: ${preview.str("commits")} · Changed files: ${preview.str("files")}")
            Text("+${preview.str("added")} −${preview.str("removed")}")
            Muted("Includes uncommitted changes.")
            if (preview.flag("unchanged")) Muted("No new changes.")
            FlowActions {
                TextButton(enabled = !result.busy, onClick = {
                    preview = emptyRecord; result.error = ""
                    if (mode == "resume") mode = ""
                }) { Text("Back") }
                Button(enabled = enabled, onClick = {
                    if (mode == "resume") request("update", resume) else request("generate")
                }) { Text(if (preview.flag("unchanged")) "Open saved version" else if (mode == "resume") "Update" else "Generate") }
            }
        } else if (mode.isEmpty()) {
            Section("Changes to explain", "Branch and commit comparisons include local changes.")
            if (resume.isNotEmpty()) {
                TextButton(enabled = enabled, onClick = { mode = "resume"; base = ""; request("preview", resume) }) {
                    Text("Continue · ${resume.str("title")} · v${resume.str("version")}\n${listing.str("branch")} · Since ${resume.str("base").take(8)}")
                }
            }
            for ((key, label) in listOf("branch" to "Current branch", "since" to "Since commit",
                "local" to "Uncommitted changes", "existing" to "Existing walkthrough")) {
                TextButton(enabled = enabled, onClick = {
                    mode = key
                    base = if (key == "branch") listing.str("target") else ""
                    if (key == "since") { query = ""; commits = emptyList(); more = false; history() }
                }) { Text(label) }
            }
        } else {
            TextButton(enabled = !result.busy, onClick = { mode = ""; result.error = "" }) { Text("Back") }
            if (mode == "existing") {
                val entries = listing.items("entries")
                if (entries.isEmpty() && !result.busy) Muted("No saved walkthroughs yet.")
                else if (entries.any { !it.flag("readOnly") }) Field("Starting commit for update (optional)", base, { base = it })
                val seen = mutableSetOf<Long?>()
                for (entry in entries) {
                    val latest = seen.add(entry.long("id"))
                    Panel {
                        Text("${entry.str("title")} · v${entry.str("version")}")
                        FlowActions {
                            TextButton(enabled = enabled, onClick = { request("open", entry) }) { Text("Open") }
                            if (latest && !entry.flag("readOnly")) TextButton(enabled = enabled, onClick = { request("update", entry) }) { Text("Update") }
                        }
                    }
                }
            } else if (mode == "since") {
                Section("Since commit", listing.str("branch").ifBlank { "Detached HEAD" })
                Field("Search messages or paste a commit hash", query, { query = it }, search = true, enabled = enabled)
                TextButton(enabled = enabled, onClick = { history() }) { Text("Search") }
                if (commits.isEmpty() && !result.busy && result.error.isEmpty()) Muted("No matching commits.")
                LazyColumn(Modifier.heightIn(max = 360.dp), state = scroll) {
                    items(commits) { commit ->
                        TextButton(enabled = enabled, onClick = { base = commit.str("hash"); request("preview") }) {
                            Column(Modifier.fillMaxWidth()) {
                                Muted("${commit.str("hash").take(8)} · ${commit.str("date")}")
                                Text(commit.str("subject"))
                            }
                        }
                    }
                    if (more) item { TextButton(enabled = enabled, onClick = { history(true) }) { Text("Load older commits") } }
                }
            } else if (mode == "resume" && !result.busy) {
                Field("Confirm starting commit", base, { base = it })
                Button(enabled = enabled, onClick = { request("preview", resume) }) { Text("Preview") }
            } else if (mode == "local" || mode == "branch") {
                if (mode == "branch") Field("Target branch", base, { base = it })
                Button(enabled = enabled && (mode == "local" || base.isNotBlank()), onClick = { request("generate") }) { Text("Generate") }
            }
        }
    }
}

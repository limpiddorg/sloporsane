package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.serialization.json.JsonArray

@Composable
internal fun CrewmateSelect(label: String, value: String, options: Map<String, String>, enabled: Boolean = true,
                             select: (String) -> Unit) {
    var expanded by remember(enabled) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Muted(label)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = maxWidth
            Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(CompactShape).background(Slate)
                .border(1.dp, SosColors.outline.copy(alpha = .5f), CompactShape)
                .clickable(enabled, role = Role.Button) { expanded = true }.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(options[value] ?: value, Modifier.weight(1f))
                Chevron(SosColors.onSurfaceVariant, if (expanded) 180f else 0f)
            }
            DropdownMenu(expanded, { expanded = false }, Modifier.width(width), containerColor = WorkspaceBottom, shape = CompactShape) {
                for ((id, title) in options) DropdownMenuItem({ Text(title) }, { expanded = false; select(id) },
                    Modifier.choiceBackground(value == id), trailingIcon = { if (id == value) ChatIcon.Check.Draw(LocalContentColor.current) })
            }
        }
    }
}

@Composable
internal fun CrewmateLink(label: String, enabled: Boolean = true, open: () -> Unit) {
    TextButton(onClick = open, enabled = enabled, shape = CompactShape, contentPadding = PaddingValues(vertical = 8.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = Sky)) { Text(label) }
}

@Composable
internal fun CrewmateFormActions(state: MobileState, action: String, valid: Boolean, cancel: () -> Unit, submit: () -> Unit) {
    val error = state.crewmateError.orEmpty()
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
        itemVerticalAlignment = Alignment.CenterVertically) {
        SecondaryButton("Cancel", !state.crewmateBusy, onClick = cancel)
        if (state.crewmateBusy) Progress("Saving…")
        else Button(onClick = submit, enabled = valid && state.connected, shape = CompactShape,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(if (error.isEmpty()) action else "Retry") }
    }
}

private data class CrewmateDraft(val revision: Int, val name: String, val prompt: String,
                                  val flows: List<String>, val peers: List<String>) {
    constructor(crewmate: Crewmate?) : this(crewmate?.revision ?: 0, crewmate?.name.orEmpty(), crewmate?.prompt.orEmpty(),
        crewmate?.flowIds.orEmpty(), crewmate?.cocrewmateIds.orEmpty())
}

// Keep the revision and link lists the user edited, even if a refresh arrives while away.
private val crewmateDraftSaver = listSaver<CrewmateDraft?, String>(
    save = { draft ->
        if (draft == null) emptyList() else listOf(draft.revision.toString(), draft.name, draft.prompt,
            draft.flows.size.toString()) + draft.flows + draft.peers
    },
    restore = { fields ->
        val links = fields.drop(4)
        val count = fields[3].toInt()
        CrewmateDraft(fields[0].toInt(), fields[1], fields[2], links.take(count), links.drop(count))
    },
)

@Composable
private fun ProfileEditor(state: MobileState, controller: MobileController, crewmate: Crewmate?, cancel: () -> Unit,
                          saved: (String) -> Unit, fields: @Composable (CrewmateDraft, (CrewmateDraft) -> Unit) -> Unit) {
    val current = CrewmateDraft(crewmate)
    var changed by rememberSaveable(crewmate?.id, stateSaver = crewmateDraftSaver) { mutableStateOf<CrewmateDraft?>(null) }
    val draft = changed ?: current
    fields(draft) { next -> changed = next.takeIf { it != current } }
    if (current.revision != draft.revision || draft.peers.any { peer -> state.crewmateCatalog.crewmates.none { it.id == peer } }) {
        Text("The saved revision changed. Reload it before editing again.", color = Coral)
        SecondaryButton("Reload revision", !state.crewmateBusy) { controller.clearCrewmateError(); changed = null }
        return
    }
    val valid = draft.name.isNotBlank() && draft.prompt.isNotBlank() && draft != current
    CrewmateFormActions(state, if (crewmate == null) "Create Crewmate" else "Save changes", valid, {
        changed = null
        controller.clearCrewmateError()
        cancel()
    }) {
        val identity = if (crewmate == null) emptyArray() else arrayOf("crewmateId" to crewmate.id, "revision" to draft.revision)
        controller.crewmateRequest("crewmate.save", *identity, "name" to draft.name.trim(), "prompt" to draft.prompt,
            "flowIds" to draft.flows, "cocrewmateIds" to draft.peers) { saved(it) }
    }
}

@Composable
private fun LinkChoices(options: Map<String, String>, original: List<String>, selected: List<String>, enabled: Boolean,
                        change: (List<String>) -> Unit) {
    val missing = original.filterNot { it in options }.associateWith { "Unavailable · $it" }
    Column {
        HorizontalDivider()
        for ((id, name) in options + missing) {
            val checked = id in selected
            Row(Modifier.fillMaxWidth().toggleable(checked, enabled, role = Role.Checkbox) {
                val next = if (it) selected + id else selected - id
                change(if (next.toSet() == original.toSet()) original else next)
            }.heightIn(min = 58.dp).padding(horizontal = 4.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked, null, Modifier.size(20.dp), enabled = enabled,
                    colors = CheckboxDefaults.colors(checkedColor = Lagoon, checkmarkColor = Ink))
                Text(name, Modifier.weight(1f))
            }
            HorizontalDivider()
        }
    }
}

@Composable
internal fun CrewmateFlows(state: MobileState, controller: MobileController, crewmate: Crewmate,
                            back: () -> Unit, openFlow: (String) -> Unit) {
    val flows = state.crewmateCatalog.flows
    val owned = flows.filter { it.crewmateId == crewmate.id }
    val available = flows.filter { it.crewmateId.isEmpty() }.associate { it.id to it.name }
    ScreenColumn {
        Text("Owned by this Crewmate", style = MaterialTheme.typography.titleMedium)
        Muted("Available in every dive of this Crewmate, separate from your own flows.")
        if (owned.isEmpty()) Muted("This Crewmate doesn’t own any flows yet.") else Column {
            HorizontalDivider()
            for (flow in owned) {
                val count = flow.humanValidationCount
                SettingsRow(flow.name, "$count human validation" + if (count == 1) "" else "s",
                    Modifier.fillMaxWidth().clickable(state.agentFlows && !state.crewmateBusy, role = Role.Button) { openFlow(flow.id) },
                    leading = { ChatIcon.Flows.Draw(SosColors.onSurfaceVariant) })
                HorizontalDivider()
            }
        }
        Text("Your flows", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
        Muted("Link a flow without changing who owns it.")
        ProfileEditor(state, controller, crewmate, back, { back() }) { draft, change ->
            if (available.isEmpty()) Muted("Create a flow in Flows to link it here.")
            LinkChoices(available, crewmate.flowIds, draft.flows, !state.crewmateBusy) { change(draft.copy(flows = it)) }
        }
    }
}

@Composable
internal fun CoCrewmateLinks(state: MobileState, controller: MobileController, crewmate: Crewmate, back: () -> Unit) {
    val choices = state.crewmateCatalog.crewmates.filter { it.id != crewmate.id }.associate { it.id to it.name }
    Muted("Choose which Crewmates to link to ${crewmate.name}.")
    ProfileEditor(state, controller, crewmate, back, { back() }) { draft, change ->
        if (choices.isEmpty()) Muted("Create another Crewmate to link it here.")
        LinkChoices(choices, crewmate.cocrewmateIds.filter { it in choices }, draft.peers, !state.crewmateBusy) { change(draft.copy(peers = it)) }
    }
}

@Composable
internal fun CrewmatePanel(parent: String, title: String, state: MobileState, controller: MobileController,
                            close: () -> Unit, content: @Composable () -> Unit) {
    fun dismiss() {
        if (state.crewmateBusy) return
        controller.clearCrewmateError()
        close()
    }
    Dialog(::dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 600.dp).fillMaxSize()) {
            Column(Modifier.imePadding()) {
                CrewmateHeader(parent, title, ::dismiss)
                state.crewmateError?.let { Failure(it, controller::clearCrewmateError) }
                content()
            }
        }
    }
}

@Composable
private fun CrewmateMcps(state: MobileState, controller: MobileController, crewmate: Crewmate) {
    val disabled = crewmate.disabledMcps ?: return
    val listing = remember(state.endpoint, state.crewmateWorkspace, crewmate.id) { LoadState<List<Record>>() }
    val online = state.connected && !state.historyBusy && !state.crewmateBusy
    // Refresh on entry and after an explicit Crewmate refresh, not while a change is pending.
    LaunchedEffect(listing, online) {
        if (online) listing.run {
            val result = controller.ask("mcp.list", "crewmateId" to crewmate.id)
            require(result.kind == "mcp.listed" && result["servers"] is JsonArray) { "Unexpected MCP response." }
            result.items("servers")
        }
    }
    Text("MCPs", style = MaterialTheme.typography.titleMedium)
    Muted("Choose which tools ${crewmate.name} can use. Other Crewmates are unaffected.")
    Column {
        HorizontalDivider()
        SettingsRow("Slack", "Receive @mentions and optionally reply in the same thread.", Modifier.fillMaxWidth(),
            leading = { ChatIcon.Chat.Draw(Lagoon) }, trailing = {})
        HorizontalDivider()
        if (listing.busy && listing.value == null) Progress("Loading servers…")
        Failure(listing.error)
        for (server in listing.value.orEmpty()) {
            val name = server.str("name")
            if (name.isBlank()) continue
            val connected = server.str("state") == "connected"
            val globallyEnabled = server.obj("config").flag("enabled")
            val status = when {
                !globallyEnabled -> "Disabled globally"
                !connected -> "Disconnected"
                else -> "Connected"
            }
            val available = connected && globallyEnabled
            val checked = available && name !in disabled
            val interactive = available && online && !listing.busy && listing.error.isEmpty()
            SettingsRow(name, status, Modifier.fillMaxWidth().toggleable(checked, interactive, role = Role.Switch) { enabled ->
                controller.crewmateRequest("crewmate.mcps", "crewmateId" to crewmate.id, "server" to name, "enabled" to enabled)
            }, leading = { ChatIcon.Branch.Draw(Lagoon) }, trailing = { SettingsSwitch(checked, interactive) })
            HorizontalDivider()
        }
    }
    Text("Webhooks", style = MaterialTheme.typography.titleMedium)
    Muted("One URL for all custom sources. Slack connects automatically.")
    SettingsRow("Custom", "Receive signed JSON from another service.", Modifier.fillMaxWidth(),
        leading = { ChatIcon.Code.Draw(Lagoon) }, trailing = {})
    Muted("Sign in to the portal in your browser to manage Slack and custom webhooks. Mobile pairing doesn’t grant access.")
    state.portalWebApp()?.let { OpenLink(it, "Open portal") }
}

private enum class ProfileSection(val label: String, val detail: String) {
    MEMORY("Memory", "Notes for this Crewmate and its dives"),
    PEERS("Co-Crewmates", "Manage links and shared messages"),
    FLOWS("Flows", "Owned and linked flows"),
    HISTORY("Revision history", ""),
}

@Composable
internal fun CrewmateProfile(state: MobileState, controller: MobileController, crewmate: Crewmate?,
                              onSaved: (String) -> Unit, onFlow: (String) -> Unit, back: () -> Unit,
                              actions: CrewmateActions) {
    var section by rememberSaveable(crewmate?.id) { mutableStateOf<ProfileSection?>(null) }
    fun close() { section = null }
    ScreenColumn {
        ProfileEditor(state, controller, crewmate, back, onSaved) { draft, change ->
            Field("Name", draft.name, { change(draft.copy(name = it)) }, enabled = !state.crewmateBusy)
            Field("Description", draft.prompt, { change(draft.copy(prompt = it)) }, lines = 5, enabled = !state.crewmateBusy)
        }
        if (crewmate != null) CrewmateMcps(state, controller, crewmate)
        if (crewmate != null) Column(Modifier.padding(top = 16.dp)) {
            HorizontalDivider()
            for (page in ProfileSection.entries) {
                val detail = if (page == ProfileSection.HISTORY) "Revision ${crewmate.revision}" else page.detail
                SettingsRow(page.label, detail, Modifier.fillMaxWidth().clickable(!state.crewmateBusy, role = Role.Button) {
                    controller.clearCrewmateError()
                    section = page
                })
                HorizontalDivider()
            }
        }
    }
    val page = section ?: return
    if (crewmate == null) return
    CrewmatePanel(crewmate.name, page.label, state, controller, ::close) {
        when (page) {
            ProfileSection.MEMORY -> CrewmateNotes(state, controller, crewmate)
            ProfileSection.FLOWS -> CrewmateFlows(state, controller, crewmate, ::close, onFlow)
            ProfileSection.PEERS -> CrewmateExchanges(state, controller, crewmate, null, ::close) { owner, dive ->
                actions.chat(owner, false, dive)
            }
            ProfileSection.HISTORY -> CrewmateHistory(crewmate, state.connected && !state.historyBusy) { id ->
                actions.chat(crewmate.id, crewmate.sessions.any { it.sessionId == id }, id)
            }
        }
    }
}

private data class EditNote(val note: CrewmateNote? = null, val delete: Boolean = false)

@Composable
internal fun CrewmateNotes(state: MobileState, controller: MobileController, crewmate: Crewmate,
                            dive: CrewmateConversation? = null) {
    var scope by rememberSaveable(crewmate.id, dive?.sessionId) { mutableStateOf(dive?.sessionId.orEmpty()) }
    var editing by remember(scope) { mutableStateOf<EditNote?>(null) }
    val choices = mapOf("" to "All dives") + crewmate.dives.associate { it.sessionId to it.displayTitle }
    val notes = if (scope.isEmpty()) crewmate.memories else crewmate.dives.find { it.sessionId == scope }?.memories
    val enabled = state.connected && !state.crewmateBusy
    ScreenColumn {
        CrewmateSelect("Memory scope", scope, choices, editing == null) { scope = it }
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (scope.isEmpty()) "Crewmate notes" else "Dive notes", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Button({ editing = EditNote() }, enabled = enabled && notes != null, shape = CompactShape) {
                ChatIcon.Plus.Draw(LocalContentColor.current)
                Spacer(Modifier.width(8.dp))
                Text("Add note")
            }
        }
        HorizontalDivider()
        if (notes.isNullOrEmpty()) Muted(if (notes == null) "Dive unavailable." else "No notes yet.")
        for (note in notes.orEmpty()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(note.text, Modifier.weight(1f))
                IconButton({ editing = EditNote(note) }, Modifier.semantics { contentDescription = "Edit note" }, enabled) {
                    ChatIcon.Pencil.Draw(LocalContentColor.current)
                }
                DeleteButton("Delete note", enabled) { editing = EditNote(note, delete = true) }
            }
            HorizontalDivider()
        }
        Muted("Each conversation’s Memory setting controls the Crewmate’s access.")
    }
    val edit = editing ?: return
    val note = edit.note
    var text by rememberSaveable(edit) { mutableStateOf(note?.text.orEmpty()) }
    val title = if (edit.delete) "Delete note?" else if (note == null) "Add note" else "Edit note"
    val stale = notes == null || note != null && note !in notes
    fun cancel() { if (!state.crewmateBusy) { controller.clearCrewmateError(); editing = null } }
    fun save() {
        val target = buildList {
            if (scope.isNotEmpty()) add("sessionId" to scope)
            if (note != null) add("id" to note.id)
        }
        controller.crewmateRequest("crewmate.note", "crewmateId" to crewmate.id, *target.toTypedArray(),
            "text" to if (edit.delete) "" else text) { editing = null }
    }
    SettingsDialog(title, ::cancel, text = {
        if (edit.delete) {
            Muted("This removes the note from ${if (scope.isEmpty()) crewmate.name else "this dive"}.")
            Text(text)
        } else {
            Muted(if (scope.isEmpty()) "For ${crewmate.name} and all its dives. Never store secrets." else "For this dive only. Never store secrets.")
            Field("Note", text, { text = it }, lines = 5, enabled = !state.crewmateBusy)
        }
        if (stale) Text("This note or its dive changed. Reopen it before saving.", color = Coral)
    }, confirmButton = {
        if (state.crewmateBusy) Progress("Saving…")
        else if (edit.delete) DeleteButton("Confirm deletion", enabled && !stale, ::save)
        else Button(::save, enabled = enabled && !stale && text.isNotBlank(), shape = CompactShape) {
            Text(if (state.crewmateError == null) "Save note" else "Retry")
        }
    }, dismissButton = { TextButton(::cancel, enabled = !state.crewmateBusy) { Text("Cancel") } })
}

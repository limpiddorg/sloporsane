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

@Composable
internal fun NavigatorSelect(label: String, value: String, options: Map<String, String>, enabled: Boolean = true,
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
internal fun NavigatorLink(label: String, enabled: Boolean = true, open: () -> Unit) {
    TextButton(onClick = open, enabled = enabled, shape = CompactShape, contentPadding = PaddingValues(vertical = 8.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = Sky)) { Text(label) }
}

@Composable
internal fun NavigatorFormActions(state: MobileState, action: String, valid: Boolean, cancel: () -> Unit, submit: () -> Unit) {
    val error = state.navigatorError.orEmpty()
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
        itemVerticalAlignment = Alignment.CenterVertically) {
        SecondaryButton("Cancel", !state.navigatorBusy, onClick = cancel)
        if (state.navigatorBusy) Progress("Saving…")
        else Button(onClick = submit, enabled = valid && state.connected, shape = CompactShape,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(if (error.isEmpty()) action else "Retry") }
    }
}

private data class NavigatorDraft(val revision: Int, val name: String, val prompt: String,
                                  val flows: List<String>, val peers: List<String>) {
    constructor(nav: Navigator?) : this(nav?.revision ?: 0, nav?.name.orEmpty(), nav?.prompt.orEmpty(),
        nav?.flowIds.orEmpty(), nav?.conavigatorIds.orEmpty())
}

// Keep the revision and link lists the user edited, even if a refresh arrives while away.
private val navigatorDraftSaver = listSaver<NavigatorDraft?, String>(
    save = { draft ->
        if (draft == null) emptyList() else listOf(draft.revision.toString(), draft.name, draft.prompt,
            draft.flows.size.toString()) + draft.flows + draft.peers
    },
    restore = { fields ->
        val links = fields.drop(4)
        val count = fields[3].toInt()
        NavigatorDraft(fields[0].toInt(), fields[1], fields[2], links.take(count), links.drop(count))
    },
)

@Composable
private fun ProfileEditor(state: MobileState, controller: MobileController, nav: Navigator?, cancel: () -> Unit,
                          saved: (String) -> Unit, fields: @Composable (NavigatorDraft, (NavigatorDraft) -> Unit) -> Unit) {
    val current = NavigatorDraft(nav)
    var changed by rememberSaveable(nav?.id, stateSaver = navigatorDraftSaver) { mutableStateOf<NavigatorDraft?>(null) }
    val draft = changed ?: current
    fields(draft) { next -> changed = next.takeIf { it != current } }
    if (current.revision != draft.revision || state.navigatorCatalog.navigators.any { it.deleted && it.id in draft.peers }) {
        Text("The saved revision changed. Reload it before editing again.", color = Coral)
        SecondaryButton("Reload revision", !state.navigatorBusy) { controller.clearNavigatorError(); changed = null }
        return
    }
    val valid = draft.name.isNotBlank() && draft.prompt.isNotBlank() && draft != current
    NavigatorFormActions(state, if (nav == null) "Create Navigator" else "Save changes", valid, {
        changed = null
        controller.clearNavigatorError()
        cancel()
    }) {
        val identity = if (nav == null) emptyArray() else arrayOf("navigatorId" to nav.id, "revision" to draft.revision)
        controller.navigatorRequest("navigator.save", *identity, "name" to draft.name.trim(), "prompt" to draft.prompt,
            "flowIds" to draft.flows, "conavigatorIds" to draft.peers) { saved(it) }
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
internal fun NavigatorFlows(state: MobileState, controller: MobileController, navigator: Navigator,
                            back: () -> Unit, openFlow: (String) -> Unit) {
    if (navigator.deleted) {
        val saved = navigator.revisions.lastOrNull()?.flows.orEmpty()
        ScreenColumn {
            if (saved.isEmpty()) Muted("No links.")
            for (flow in saved) SettingsRow(flow.name, flow.id, Modifier.fillMaxWidth(), trailing = {})
        }
        return
    }
    val flows = state.navigatorCatalog.flows
    val owned = flows.filter { it.navigatorId == navigator.id }
    val available = flows.filter { it.navigatorId.isEmpty() }.associate { it.id to it.name }
    ScreenColumn {
        Text("Owned by this Navigator", style = MaterialTheme.typography.titleMedium)
        Muted("Available in every voyage of this Navigator, separate from your own flows.")
        if (owned.isEmpty()) Muted("This Navigator doesn’t own any flows yet.") else Column {
            HorizontalDivider()
            for (flow in owned) {
                val count = flow.humanValidationCount
                SettingsRow(flow.name, "$count human validation" + if (count == 1) "" else "s",
                    Modifier.fillMaxWidth().clickable(state.agentFlows && !state.navigatorBusy, role = Role.Button) { openFlow(flow.id) },
                    leading = { ChatIcon.Flows.Draw(SosColors.onSurfaceVariant) })
                HorizontalDivider()
            }
        }
        Text("Your flows", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
        Muted("Link a flow without changing who owns it.")
        ProfileEditor(state, controller, navigator, back, { back() }) { draft, change ->
            if (available.isEmpty()) Muted("Create a flow in Flows to link it here.")
            LinkChoices(available, navigator.flowIds, draft.flows, !state.navigatorBusy) { change(draft.copy(flows = it)) }
        }
    }
}

@Composable
internal fun CoNavigatorLinks(state: MobileState, controller: MobileController, navigator: Navigator, back: () -> Unit) {
    if (navigator.deleted) return
    val choices = state.navigatorCatalog.navigators.filter { !it.deleted && it.id != navigator.id }.associate { it.id to it.name }
    Muted("Choose which Navigators to link to ${navigator.name}.")
    ProfileEditor(state, controller, navigator, back, { back() }) { draft, change ->
        if (choices.isEmpty()) Muted("Create another Navigator to link it here.")
        LinkChoices(choices, navigator.conavigatorIds.filter { it in choices }, draft.peers, !state.navigatorBusy) { change(draft.copy(peers = it)) }
    }
}

@Composable
internal fun NavigatorPanel(parent: String, title: String, state: MobileState, controller: MobileController,
                            close: () -> Unit, content: @Composable () -> Unit) {
    fun dismiss() {
        if (state.navigatorBusy) return
        controller.clearNavigatorError()
        close()
    }
    Dialog(::dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 600.dp).fillMaxSize()) {
            Column(Modifier.imePadding()) {
                NavigatorHeader(parent, title, ::dismiss)
                state.navigatorError?.let { Failure(it, controller::clearNavigatorError) }
                content()
            }
        }
    }
}

private enum class ProfileSection(val label: String, val detail: String) {
    MEMORY("Memory", "Notes for this Navigator and its voyages"),
    PEERS("Co-Navigators", "Manage links and shared messages"),
    FLOWS("Flows", "Owned and linked flows"),
    HISTORY("Revision history", ""),
}

@Composable
internal fun NavigatorProfile(state: MobileState, controller: MobileController, navigator: Navigator?,
                              onSaved: (String) -> Unit, onFlow: (String) -> Unit, back: () -> Unit,
                              actions: NavigatorActions) {
    var section by rememberSaveable(navigator?.id) { mutableStateOf<ProfileSection?>(null) }
    fun close() { section = null }
    ScreenColumn {
        if (navigator?.deleted == true) {
            Text(navigator.name, style = MaterialTheme.typography.titleMedium)
            Text(navigator.prompt)
        } else ProfileEditor(state, controller, navigator, back, onSaved) { draft, change ->
            Field("Name", draft.name, { change(draft.copy(name = it)) }, enabled = !state.navigatorBusy)
            Field("Description", draft.prompt, { change(draft.copy(prompt = it)) }, lines = 5, enabled = !state.navigatorBusy)
        }
        if (navigator != null) Column(Modifier.padding(top = 16.dp)) {
            HorizontalDivider()
            for (page in ProfileSection.entries) {
                val detail = when {
                    page == ProfileSection.HISTORY -> "Revision ${navigator.revision}"
                    page == ProfileSection.PEERS && navigator.deleted -> "Shared messages"
                    else -> page.detail
                }
                SettingsRow(page.label, detail, Modifier.fillMaxWidth().clickable(!state.navigatorBusy, role = Role.Button) {
                    controller.clearNavigatorError()
                    section = page
                })
                HorizontalDivider()
            }
        }
    }
    val page = section ?: return
    if (navigator == null) return
    NavigatorPanel(navigator.name, page.label, state, controller, ::close) {
        when (page) {
            ProfileSection.MEMORY -> NavigatorNotes(state, controller, navigator)
            ProfileSection.FLOWS -> NavigatorFlows(state, controller, navigator, ::close, onFlow)
            ProfileSection.PEERS -> NavigatorExchanges(state, controller, navigator, null, ::close) { owner, voyage ->
                actions.chat(owner, false, voyage)
            }
            ProfileSection.HISTORY -> NavigatorHistory(navigator, state.connected && !state.historyBusy) { id ->
                actions.chat(navigator.id, navigator.sessions.any { it.sessionId == id }, id)
            }
        }
    }
}

private data class EditNote(val note: NavigatorNote? = null, val delete: Boolean = false)

@Composable
internal fun NavigatorNotes(state: MobileState, controller: MobileController, navigator: Navigator,
                            voyage: NavigatorConversation? = null) {
    var scope by rememberSaveable(navigator.id, voyage?.sessionId) { mutableStateOf(voyage?.sessionId.orEmpty()) }
    var editing by remember(scope, navigator.deleted) { mutableStateOf<EditNote?>(null) }
    val choices = mapOf("" to "All voyages") + navigator.voyages.associate { it.sessionId to it.displayTitle }
    val notes = if (scope.isEmpty()) navigator.memories else navigator.voyages.find { it.sessionId == scope }?.memories
    val enabled = state.connected && !state.navigatorBusy
    ScreenColumn {
        NavigatorSelect("Memory scope", scope, choices, editing == null) { scope = it }
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (scope.isEmpty()) "Navigator notes" else "Voyage notes", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (!navigator.deleted) Button({ editing = EditNote() }, enabled = enabled && notes != null, shape = CompactShape) {
                ChatIcon.Plus.Draw(LocalContentColor.current)
                Spacer(Modifier.width(8.dp))
                Text("Add note")
            }
        }
        HorizontalDivider()
        if (notes.isNullOrEmpty()) Muted(if (notes == null) "Voyage unavailable." else "No notes yet.")
        for (note in notes.orEmpty()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(note.text, Modifier.weight(1f))
                if (navigator.deleted) return@Row
                IconButton({ editing = EditNote(note) }, Modifier.semantics { contentDescription = "Edit note" }, enabled) {
                    ChatIcon.Pencil.Draw(LocalContentColor.current)
                }
                DeleteButton("Delete note", enabled) { editing = EditNote(note, delete = true) }
            }
            HorizontalDivider()
        }
        Muted("Each conversation’s Memory setting controls the Navigator’s access.")
    }
    val edit = editing ?: return
    val note = edit.note
    var text by rememberSaveable(edit) { mutableStateOf(note?.text.orEmpty()) }
    val title = if (edit.delete) "Delete note?" else if (note == null) "Add note" else "Edit note"
    val stale = notes == null || note != null && note !in notes
    fun cancel() { if (!state.navigatorBusy) { controller.clearNavigatorError(); editing = null } }
    fun save() {
        val target = buildList {
            if (scope.isNotEmpty()) add("sessionId" to scope)
            if (note != null) add("id" to note.id)
        }
        controller.navigatorRequest("navigator.note", "navigatorId" to navigator.id, *target.toTypedArray(),
            "text" to if (edit.delete) "" else text) { editing = null }
    }
    SettingsDialog(title, ::cancel, text = {
        if (edit.delete) {
            Muted("This removes the note from ${if (scope.isEmpty()) navigator.name else "this voyage"}.")
            Text(text)
        } else {
            Muted(if (scope.isEmpty()) "For ${navigator.name} and all its voyages. Never store secrets." else "For this voyage only. Never store secrets.")
            Field("Note", text, { text = it }, lines = 5, enabled = !state.navigatorBusy)
        }
        if (stale) Text("This note or its voyage changed. Reopen it before saving.", color = Coral)
    }, confirmButton = {
        if (state.navigatorBusy) Progress("Saving…")
        else if (edit.delete) DeleteButton("Confirm deletion", enabled && !stale, ::save)
        else Button(::save, enabled = enabled && !stale && text.isNotBlank(), shape = CompactShape) {
            Text(if (state.navigatorError == null) "Save note" else "Retry")
        }
    }, dismissButton = { TextButton(::cancel, enabled = !state.navigatorBusy) { Text("Cancel") } })
}

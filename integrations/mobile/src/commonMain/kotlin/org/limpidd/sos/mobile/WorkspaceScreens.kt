package org.limpidd.sos.mobile

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import org.limpidd.sos.mobile.resources.Res
import org.limpidd.sos.mobile.resources.logomark_white

@Composable
private fun ConnectionMode(portal: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().background(WorkspaceBottom, CompactShape).padding(3.dp).selectableGroup()) {
        for (mode in listOf(true, false)) {
            val selected = mode == portal
            Box(Modifier.weight(1f).clip(CompactShape)
                .then(if (selected) Modifier.background(SelectedSurface) else Modifier)
                .selectable(selected, enabled = enabled, role = Role.Tab) { if (!selected) change(mode) }
                .heightIn(min = 42.dp), contentAlignment = Alignment.Center) {
                Text(if (mode) "Via portal" else "Direct", style = MaterialTheme.typography.labelLarge,
                    color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun ConnectionEditor(endpoint: Endpoint, state: MobileState, controller: MobileController,
                              close: () -> Unit, connected: () -> Unit) {
    val existing = endpoint.url.isNotEmpty()
    val busy = state.connecting
    var viaPortal by remember(endpoint) { mutableStateOf(!existing || endpoint.portal != null) }
    var name by remember(endpoint) { mutableStateOf(endpoint.directName) }
    var daemon by remember(endpoint) { mutableStateOf(endpoint.url) }
    var portal by remember(endpoint) { mutableStateOf(endpoint.portal?.origin.orEmpty()) }
    var username by remember(endpoint) { mutableStateOf(endpoint.portal?.username.orEmpty()) }
    var secret by remember(endpoint) { mutableStateOf("") }
    val addressKeyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false)
    val complete = if (viaPortal) portal.isNotBlank() && username.isNotBlank() && secret.isNotEmpty()
        else name.isNotBlank() && daemon.isNotBlank() && (existing || secret.isNotBlank())
    fun submit() {
        val entered = secret
        secret = ""
        if (viaPortal) controller.signIn(portal, username, entered, endpoint.takeIf { existing }, connected)
        else controller.select(endpoint.copy(directName = name, url = daemon), entered, inEditor = true, onConnected = connected)
    }
    AlertDialog(onDismissRequest = { if (!busy) close() }, containerColor = MaterialTheme.colorScheme.background,
        title = { Text(when {
            !existing -> "Add daemon"
            viaPortal -> "Portal connection"
            else -> "Edit connection"
        }) }, text = {
            val resize = if (LocalReducedMotion.current) Modifier else Modifier.animateContentSize()
            Column(Modifier.heightIn(max = 410.dp).verticalScrollCompat().then(resize), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!existing) ConnectionMode(viaPortal, !busy) { viaPortal = it; secret = ""; controller.clearError() }
                if (viaPortal) {
                    if (existing) {
                        Text(endpoint.name, style = MaterialTheme.typography.titleMedium)
                        Muted(portal)
                    } else {
                        Field("Portal URL", portal, { portal = it }, enabled = !busy, keyboardOptions = addressKeyboard)
                        Field("Username", username, { username = it }, enabled = !busy, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                    }
                    Field(if (existing) "Password (to sign in again)" else "Password", secret, { secret = it }, secret = true, enabled = !busy)
                } else {
                    Field("Connection name", name, { name = it }, enabled = !busy)
                    if (existing) Muted(daemon) else Field("Daemon URL", daemon, { daemon = it }, enabled = !busy, keyboardOptions = addressKeyboard)
                    Field(if (existing) "New token (optional)" else "Daemon token", secret, { secret = it }, secret = true, enabled = !busy)
                }
                if (existing && state.connected && state.endpoint == endpoint.id) {
                    TextButton(onClick = { close(); controller.disconnect(deselect = true) }, enabled = !busy) { Text("Disconnect") }
                }
                Failure(state.failure)
            }
        }, confirmButton = {
            Button(onClick = ::submit, enabled = !busy && complete,
                colors = ButtonDefaults.buttonColors(containerColor = Coral, contentColor = Ink)) {
                if (busy) {
                    LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(when {
                    busy -> state.connectionLabel
                    viaPortal -> "Sign in"
                    existing -> "Save and connect"
                    else -> "Connect"
                })
            }
        }, dismissButton = {
            TextButton(onClick = { if (busy) controller.cancelConnect() else close() }) { Text("Cancel") }
        })
}

internal data class AndroidRelease(val installed: String, val available: String? = null)
internal val LocalAndroidRelease = compositionLocalOf<AndroidRelease?> { null }

@Composable
private fun DrawerVersion(release: AndroidRelease) {
    val style = MaterialTheme.typography.bodySmall
    Row(Modifier.padding(start = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(release.installed, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        release.available?.let { version ->
            var confirming by remember(version) { mutableStateOf(false) }
            val uri = LocalUriHandler.current
            Text("[$version available]", Modifier.clickable(role = Role.Button) { confirming = true },
                style = style, color = Sand, maxLines = 1)
            if (confirming) Confirm("Download SOS $version?",
                "Open the official APK download from GitHub? SOS won’t install it for you.",
                "Download APK", { confirming = false }) {
                runCatching { uri.openUri("https://github.com/limpiddorg/sloporsane/releases/latest/download/sos-android.apk") }
            }
        }
    }
}

@Composable
private fun ConnectionLabel(name: String, subtitle: String?, modifier: Modifier) {
    Column(modifier) {
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (subtitle != null) Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun DaemonSelector(state: MobileState, controller: MobileController, expanded: Boolean,
                           expand: (Boolean) -> Unit, connected: () -> Unit) {
    var editing by remember { mutableStateOf<Endpoint?>(null) }
    var removing by remember { mutableStateOf<Endpoint?>(null) }
    LaunchedEffect(expanded) { if (expanded) editing = null }
    val selected = state.endpoints.saved.find { it.id == state.endpoint }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth
        Button(onClick = { expand(true) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .semantics { stateDescription = state.connectionLabel }, shape = CompactShape,
            colors = ButtonDefaults.buttonColors(containerColor = WorkspaceBottom, contentColor = MaterialTheme.colorScheme.onSurface),
            contentPadding = PaddingValues(horizontal = 12.dp)) {
            DaemonIcon()
            Spacer(Modifier.width(10.dp))
            ConnectionLabel(selected?.name ?: if (state.endpoints.saved.isEmpty()) "Daemon" else "None",
                selected?.portal?.address, Modifier.weight(1f))
            Chevron(MaterialTheme.colorScheme.onSurfaceVariant, if (expanded) 180f else 0f)
        }
        DropdownMenu(expanded, { expand(false) }, modifier = Modifier.width(width).heightIn(max = 320.dp),
            shape = CompactShape, containerColor = WorkspaceBottom) {
            DropdownMenuItem(text = { Text("Add daemon") }, leadingIcon = { Text("+") }, enabled = !state.connecting,
                onClick = { expand(false); controller.clearError(); editing = Endpoint("", "") })
            if (state.endpoints.saved.isNotEmpty()) HorizontalDivider()
            // Successful connections move their profile to the end of the saved list.
            for (endpoint in state.endpoints.saved.asReversed()) key(endpoint.id) {
                val active = state.connected && endpoint.id == state.endpoint
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).heightIn(min = 48.dp).combinedClickable(
                        enabled = !state.connecting, onLongClickLabel = if (endpoint.portal == null) "Edit connection" else "Portal connection",
                        onLongClick = { expand(false); controller.clearError(); editing = endpoint },
                        onClick = {
                            expand(false)
                            if (active) controller.disconnect(deselect = true)
                            else controller.select(endpoint, onConnected = connected)
                        }).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        ConnectionLabel(endpoint.name, endpoint.portal?.address ?: "Direct connection",
                            Modifier.weight(1f).padding(vertical = 6.dp))
                        if (active) Text("✓")
                    }
                    IconButton(onClick = { expand(false); removing = endpoint }, enabled = !state.connecting,
                        modifier = Modifier.semantics { contentDescription = "Remove daemon: ${endpoint.label}" }) { TrashIcon() }
                }
            }
        }
    }
    editing?.let { endpoint ->
        ConnectionEditor(endpoint, state, controller, { editing = null; controller.clearError() }) { editing = null; connected() }
    }
    removing?.let { endpoint ->
        val message = if (endpoint.portal == null) "Remove this profile and its token from this device?"
            else "Remove this profile and request revocation of this device’s portal access?"
        Confirm("Remove ${endpoint.label}?", "$message Remote conversations and running tasks will be kept.",
            "Remove", { removing = null }) {
            controller.disconnect(remove = endpoint.id)
        }
    }
}

@OptIn(kotlin.time.ExperimentalTime::class)
internal fun sessionTime() = kotlin.time.Clock.System.now().toEpochMilliseconds()

@Composable
internal fun ConversationsDrawer(visible: Boolean, open: Boolean, state: MobileState, controller: MobileController,
                                 showDaemons: Boolean, expandDaemons: (Boolean) -> Unit, connected: () -> Unit,
                                 fresh: (Boolean) -> Unit, select: (Record) -> Unit, navigator: (String) -> Unit = {},
                                 settings: (Screen) -> Unit = {}) {
    // Reuse the current daemon's index on reopen. A fresh list may be queued behind the attach.
    val navigatorIds = state.navigatorCatalog.conversationIds
    val listing = remember(state.endpoint, state.connected, navigatorIds) { LoadState<ConversationIndex>() }
    val endpoint = state.endpoints.saved.find { it.id == state.endpoint }
    val watch = state.info.flag("session_watch")
    var showAll by remember(listing, open) { mutableStateOf(false) }
    val supportsPins = state.info.flag("session_pins")
    val legacyPins = endpoint?.pins.orEmpty()
    val availableTags = listing.value?.availableTags.orEmpty()
    var tagFilter by remember(state.endpoint, state.connected) { mutableStateOf(emptySet<String>()) }
    if (listing.value != null) LaunchedEffect(availableTags) { tagFilter = tagFilter.intersect(availableTags) }
    var selecting by remember(listing, open) { mutableStateOf(false) }
    var checked by remember(listing, open) { mutableStateOf(emptySet<String>()) }
    var confirmDelete by remember(listing, open) { mutableStateOf(false) }
    var notice by remember(listing, open) { mutableStateOf("") }
    val count = "${checked.size} conversation${if (checked.size == 1) "" else "s"}"
    LaunchedEffect(notice) { if (notice.isNotEmpty()) { delay(3000); notice = "" } }
    var revision by remember { mutableIntStateOf(0) }
    var editing by remember(listing, open) { mutableStateOf<Record?>(null) }
    var tagging by remember(listing, open) { mutableStateOf<String?>(null) }
    var deleting by remember(listing, open) { mutableStateOf<Record?>(null) }
    val cleanup = remember(listing, open) { WorktreeCleanup(controller) }
    var saving by remember(listing) { mutableStateOf(false) }
    LaunchedEffect(listing.value, saving) {
        if (checked.isNotEmpty() && !saving) {
            checked = checked.intersect(listing.value?.sessions.orEmpty().map { it.str("id") })
            if (checked.isEmpty()) { confirmDelete = false; tagging = null }
        }
    }
    // Overlap the request and indexing with the slide, but don't lay out new rows until it settles.
    if (visible && state.connected) {
        val revisionAtOpen = remember(listing, watch, revision) { state.catalogRevision }
        DisposableEffect(listing, watch) { onDispose { if (watch) controller.stopWatchingSessions() } }
        LaunchedEffect(listing, watch, revision, state.catalogRevision) {
            // A superseded index build may still be unwinding on the worker.
            if (listing.busy) snapshotFlow { listing.busy }.first { !it }
            listing.run {
                // Subscribe on open, then reuse pushed catalogs instead of downloading them twice.
                val pushed = state.catalogUpdate.takeIf { state.catalogRevision != revisionAtOpen }
                val response = pushed ?: if (watch) controller.ask("session.list", "watch" to true) else controller.ask("session.list")
                val previous = listing.value
                withContext(Dispatchers.Default) {
                    val sessions = response.items("sessions")
                    if (previous != null && previous.catalog == sessions) previous else ConversationIndex(sessions, navigatorIds)
                }
            }
        }
    }
    listing.value?.let { index ->
        if (open && supportsPins && legacyPins.isNotEmpty()) {
            val attempted = remember(listing) { mutableSetOf<String>() }
            LaunchedEffect(index, state.sessionActivity, legacyPins) {
                for (session in index.sessions) {
                    val id = session.str("id")
                    if (id !in legacyPins || id in attempted) continue
                    if (id != state.discussionId && state.sessionActivity.obj(id).str("openedBy").isNotEmpty()) continue
                    attempted.add(id)
                    controller.task { controller.setPinned(state.endpoint, id, true, ifUnset = true) }.join()
                }
            }
        }
    }
    fun change(action: suspend () -> Unit) {
        saving = true
        controller.task {
            try { action() } finally { if (!watch) revision++; saving = false }
        }
    }
    fun applySelection(message: String, edit: suspend (String) -> Unit) {
        val ids = checked
        if (ids.isEmpty() || saving) return
        controller.clearError()
        change {
            for (id in ids) {
                edit(id)
                checked -= id
            }
            tagging = null
            selecting = false
            notice = message
        }
    }
    val offlineHome = !state.connected && !state.busy && !state.historyBusy &&
        state.sessionId.isEmpty() && state.unavailableSession.isEmpty()
    val changing = saving || state.historyBusy || cleanup.current != null
    @Composable fun SelectionHeader() {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${checked.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { selecting = false; checked = emptySet() }, enabled = !saving) { Text("Cancel") }
        }
    }
    @Composable fun ColumnScope.Sessions(all: Boolean) {
        var query by remember { mutableStateOf("") }
        var filtering by remember(listing, open, showAll) { mutableStateOf(false) }
        var limit by remember(listing, query, tagFilter) { mutableIntStateOf(ConversationBatchSize) }
        var page by remember(listing, query, tagFilter) { mutableStateOf<ConversationPage?>(null) }
        var dissolving by remember(listing, open) { mutableStateOf(emptySet<String>()) }
        val observedSails = remember(listing, open) { mutableSetOf<String>() }
        if (open) SideEffect { observedSails.addAll(state.sessionExpiries.keys) }
        val reduced = LocalReducedMotion.current
        val activity = state.sessionActivity
        val pins = if (supportsPins) listing.value?.pins.orEmpty() else legacyPins
        val selectedId = state.selectedDiscussionId
        val attachedId = state.discussionId
        val workingId = attachedId.takeIf { state.busy }
        if (open) listing.value?.let { index ->
            val selection = remember(index, query, pins, tagFilter) { index.Selection(query, pins, tagFilter) }
            val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
            LaunchedEffect(selection, limit, reduced, lifecycle, if (all) null else activity, if (all) null else workingId, selectedId) {
                val count = limit
                val previous = page
                if (previous != null && !reduced && !selecting && !saving && observedSails.isNotEmpty()) {
                    // Only a missing catalog entry is a deletion, never a filter, pin or page change.
                    val missing = (previous.pinned + previous.rows).map { it.str("id") }.intersect(observedSails).toMutableSet()
                    if (missing.isNotEmpty()) withContext(Dispatchers.Default) {
                        for (session in index.sessions) missing.remove(session.str("id"))
                    }
                    if (missing.isNotEmpty()) {
                        dissolving = missing
                        delay(880)
                        observedSails.removeAll(missing)
                    }
                }
                dissolving = emptySet()
                while (true) {
                    val prior = page
                    val next = withContext(Dispatchers.Default) {
                        if (all) selection.page(count) else selection.compact(activity, sessionTime(), workingId,
                            if (reduced) emptyList() else prior?.displayedRows.orEmpty(), selectedId)
                    }
                    // A row may have finished collapsing while the worker was filtering the catalog.
                    if (page !== prior) continue
                    page = next
                    val deadline = next.refreshAt ?: break
                    delay(deadline - sessionTime())
                }
            }
        }
        val listState = rememberLazyListState()
        @Composable fun Actions() {
            if (!selecting) ConversationActions(!changing, {
                filtering = true
                if (all) listState.requestScrollToItem(0)
            }) {
                notice = ""; filtering = false; selecting = true
            }
        }
        if (all) {
            if (selecting) SelectionHeader()
            Row(verticalAlignment = Alignment.CenterVertically) {
                SessionSearch(query, { query = it; listState.requestScrollToItem(0) }, Modifier.weight(1f))
                Actions()
            }
            Failure(state.failure, controller::clearError)
        }
        val pinned = page?.pinned.orEmpty()
        val rows = page?.displayedRows.orEmpty()
        val exits = page?.exiting.orEmpty().associateWith { id ->
            key(id) {
                compactExit {
                    val current = page ?: return@compactExit
                    if (id in current.exiting) page = current.copy(displayedRows = current.displayedRows.filterNot { it.str("id") == id })
                }
            }
        }
        val shared = state.info.flag("shared_sessions")
        val endpointUrl = state.endpoint
        val expiries = state.sessionExpiries
        val animate = open && state.connected && showAll == all
        val hasFilters = query.isNotBlank() || tagFilter.isNotEmpty()
        val pendingTitle = state.pendingTitle && !hasFilters && !selecting
        val empty = !pendingTitle && page != null && pinned.isEmpty() && rows.isEmpty()
        if (all && page?.hasMore == true && limit == rows.size) LaunchedEffect(rows.size) {
            // Extend the window before a fling reaches the last row.
            snapshotFlow { listState.layoutInfo }.first { layout ->
                val last = layout.visibleItemsInfo.lastOrNull() ?: return@first false
                last.index >= layout.totalItemsCount - 5
            }
            limit += ConversationBatchSize
        }
        LazyColumn(Modifier.weight(1f, fill = all), state = listState) {
            fun androidx.compose.foundation.lazy.LazyListScope.conversations(records: List<Record>) {
                items(records, key = { it.str("id") }, contentType = { "conversation" }) { item ->
                    val id = item.str("id")
                    if (id in dissolving) {
                        ExpiredConversation(item.str("title"))
                        return@items
                    }
                    val pinned = id in pins
                    val exit = exits[id]
                    ConversationRow(item, activity.obj(id), id == selectedId, id == attachedId, id == workingId, shared, pinned,
                        changing, animate, {
                            if (selecting) checked = if (id in checked) checked - id else checked + id
                            else { showAll = false; select(item) }
                        },
                        if (supportsPins) ({ change { controller.setPinned(endpointUrl, id, !pinned) } }) else null,
                        { editing = item }, { controller.clearError(); tagging = id }, { deleting = item },
                        checked = if (selecting) id in checked else null, expiry = expiries[id], exit = exit)
                }
            }
            if (!all) {
                if (visible && !selecting && !hasFilters && state.connected && state.navigators) {
                    navigatorRows(state, controller, !changing, navigator)
                }
                if (pinned.isNotEmpty()) {
                    item { Muted("Pinned sessions", Modifier.padding(12.dp)) }
                    conversations(pinned)
                }
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Muted("Sessions", Modifier.weight(1f).padding(12.dp))
                        if (state.connected) Actions()
                    }
                }
            }
            if (!all && !selecting) item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { fresh(false) }, modifier = Modifier.weight(1f), enabled = (state.canStartNew || offlineHome) && !changing,
                        shape = CompactShape, contentPadding = PaddingValues(12.dp)) {
                        NewChatIcon()
                        Text("New session", Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                    if (state.info.flag("temporary_chats")) IconButton(onClick = { fresh(true) }, enabled = state.canStartNew && !changing,
                        modifier = Modifier.semantics { contentDescription = "New temporary chat" }) {
                        ChatIcon.TemporaryChat.Draw(LocalContentColor.current, Modifier.size(19.dp))
                    }
                }
            }
            if (!state.connected) item { Muted("Connect a daemon to see conversations.") }
            else {
                if (filtering || tagFilter.isNotEmpty()) item(key = "filters") {
                    Column {
                        if (filtering) TagFilter(availableTags, tagFilter) { updated -> tagFilter = updated; filtering = false }
                        TagChips(tagFilter, "Remove filter") { tagFilter -= it }
                    }
                }
                if (pendingTitle) item(key = "pending-title") {
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .08f), CompactShape)
                        .semantics { contentDescription = "Generating title" }, contentAlignment = Alignment.Center) {
                        LoadingBuoy(MaterialTheme.colorScheme.onSurfaceVariant, active = animate)
                    }
                }
                conversations(rows)
                if (empty) item {
                    Muted(if (hasFilters) "No matching sessions" else "No saved sessions", Modifier.padding(12.dp))
                }
            }
        }
        if (selecting && showAll == all) {
            val enabled = checked.isNotEmpty() && !changing
            HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .1f))
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterHorizontally)) {
                FilledIconButton({ controller.clearError(); tagging = "" }, enabled = enabled && state.info.flag("session_tags"),
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Tag selected conversations" }, shape = CompactShape,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Depth.copy(alpha = .1f), contentColor = Depth)) {
                    ChatIcon.Tag.Draw(LocalContentColor.current, Modifier.size(24.dp))
                }
                FilledIconButton({ confirmDelete = true }, enabled = enabled,
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Delete selected conversations" }, shape = CompactShape,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = SlopModeColor.copy(alpha = .1f), contentColor = SlopModeColor)) {
                    TrashIcon()
                }
            }
        }
        if (showAll == all && notice.isNotEmpty()) Snackbar(containerColor = Slate, contentColor = MaterialTheme.colorScheme.onSurface) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChatIcon.Check.Draw(Depth)
                Text(notice, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Image(painterResource(Res.drawable.logomark_white), contentDescription = "SOS",
                modifier = Modifier.padding(start = 12.dp).size(52.dp, 24.dp))
            var showing by remember(open) { mutableStateOf(false) }
            var memory by remember(showing) { mutableStateOf(false) }
            IconButton(onClick = { showing = true }, modifier = Modifier.semantics { contentDescription = "Settings" }) {
                ChatIcon.Settings.Draw(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(21.dp))
            }
            if (memory) MemoryManager(state, controller) { memory = false }
            else if (showing) SettingsSheet(state, { showing = false }, settings, { memory = true }) { field, value ->
                controller.ask("subsessions.configure", field to value)
            }
        }
        LocalAndroidRelease.current?.let { DrawerVersion(it) }
        DaemonSelector(state, controller, open && showDaemons, expandDaemons, connected)
        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
        if (selecting) SelectionHeader()
        if (!selecting && state.connected && state.agentFlows) {
            Muted("Flows", Modifier.padding(12.dp))
            val dashboard = state.flowDashboard
            if (visible) {
                TextButton(onClick = { settings(Screen.INBOX) }, modifier = Modifier.fillMaxWidth(), enabled = !saving,
                    shape = CompactShape, contentPadding = PaddingValues(12.dp)) {
                    ChatIcon.Inbox.Draw(LocalContentColor.current, Modifier.size(28.dp).padding(4.dp))
                    Text(Screen.INBOX.title, Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium)
                    InboxSignals(dashboard)
                }
            }
            TextButton(onClick = { settings(Screen.FLOWS) }, modifier = Modifier.fillMaxWidth(), enabled = !saving,
                shape = CompactShape, contentPadding = PaddingValues(12.dp)) {
                val indicators = remember(visible, dashboard) { if (visible) dashboard.menuIndicators() else null }
                FlowMenuIcon(indicators != null && indicators.running > 0)
                Text("Flows", Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (open) Failure(state.failure, controller::clearError)
        if (open && !saving && !cleanup.requiresSlop && cleanup.current != null && cleanup.plan == null) Progress("Updating worktrees…")
        if (open && listing.busy && listing.value == null) Progress("Loading conversations…")
        if (state.connected && listing.error.isNotEmpty()) {
            Failure(listing.error)
            TextButton(onClick = { revision++ }, enabled = !listing.busy) { Text("Retry") }
        }
        Sessions(all = false)
        if (state.connected) TextButton(onClick = { showAll = true }, modifier = Modifier.fillMaxWidth(), enabled = listing.value != null,
            shape = CompactShape, colors = ButtonDefaults.textButtonColors(containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f))) {
            Text("More")
        }
    }
    if (showAll) Dialog({ showAll = false }, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 540.dp).fillMaxWidth(.92f).fillMaxHeight(.8f), shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("All sessions", Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.titleLarge)
                    IconButton({ showAll = false }, Modifier.semantics { contentDescription = "Close all sessions" }) {
                        ChatIcon.Close.Draw(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(22.dp))
                    }
                }
                Sessions(all = true)
            }
        }
    }
    if (confirmDelete) AlertDialog(onDismissRequest = { confirmDelete = false }, title = { Text("Delete $count?") },
        text = { Text("Any running work will stop. The selected conversations and their implementation history will be permanently deleted. Project files will be kept.") },
        dismissButton = { TextButton({ confirmDelete = false }) { Text("Cancel") } },
        confirmButton = {
            Button({
                confirmDelete = false
                applySelection("Deleted $count") { cleanup.deleteSession(state.endpoint, it) }
            }, enabled = checked.isNotEmpty() && !saving && !state.historyBusy,
                colors = ButtonDefaults.buttonColors(containerColor = SlopModeColor, contentColor = Ink)) { Text("Delete") }
        })
    tagging?.let { id ->
        val initial = listing.value?.tags?.get(id).orEmpty()
        val legacy = endpoint?.legacyTags?.get(id).orEmpty() - initial
        TagEditor(initial, availableTags, legacy, state.info.flag("session_tags"), saving, state.failure,
            if (selecting) count else null, { tagging = null }) { tags ->
            if (selecting) {
                applySelection("Added ${tags.joinToString { "“$it”" }} to $count") { controller.addTags(state.endpoint, it, tags) }
            } else change {
                controller.setTags(state.endpoint, id, tags)
                tagging = null
            }
        }
    }
    editing?.let { item ->
        var title by remember(item) { mutableStateOf(item.str("title")) }
        AlertDialog(onDismissRequest = { editing = null }, title = { Text("Rename conversation") },
            text = { Field("Title", title, { title = it }) }, dismissButton = { TextButton({ editing = null }) { Text("Cancel") } },
            confirmButton = { Button(onClick = {
                editing = null
                change { controller.ask("session.rename", "sessionId" to item.str("id"), "title" to title.trim()) }
            }, enabled = title.isNotBlank()) { Text("Rename") } })
    }
    deleting?.let { item ->
        Confirm("Delete ${item.str("title").ifBlank { "this conversation" }}?",
            "Any running work in this conversation will stop. The conversation and its implementation history will be permanently deleted.",
            "Delete", { deleting = null }) {
            change { cleanup.deleteSession(state.endpoint, item.str("id")) }
        }
    }
    if (!saving) WorktreeCleanupSheet(cleanup, controller)
}

@Composable
internal fun SessionSearch(query: String, change: (String) -> Unit, modifier: Modifier, label: String = "Search sessions") {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    var focused by remember { mutableStateOf(false) }
    TextField(query, change, modifier.semantics { contentDescription = label }.onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(1.dp, secondary, CompactShape) else Modifier),
        singleLine = true, placeholder = { Muted(label) }, shape = CompactShape,
        colors = fieldColors().copy(focusedContainerColor = Slate, unfocusedContainerColor = Slate),
        leadingIcon = { ChatIcon.Search.Draw(secondary) },
        trailingIcon = if (query.isEmpty()) null else ({
            IconButton({ change("") }, Modifier.semantics { contentDescription = "Clear search" }) { ChatIcon.Close.Draw(secondary) }
        }))
}

@Composable
private fun ConversationActions(enabled: Boolean, filter: () -> Unit, select: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton({ expanded = true }, Modifier.semantics { contentDescription = "Conversation actions" }, enabled = enabled) {
            ConversationEllipsis()
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = WorkspaceBottom, shape = CompactShape) {
            DropdownMenuItem({ Text("Filter by tag") }, { expanded = false; filter() }, leadingIcon = { ChatIcon.Tag.Draw(Depth) })
            DropdownMenuItem({ Text("Select") }, { expanded = false; select() }, leadingIcon = { ChatIcon.Select.Draw(LocalContentColor.current) })
        }
    }
}

@Composable
private fun TagFilter(available: List<String>, active: Set<String>, apply: (Set<String>) -> Unit) {
    var pending by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    fun submit() {
        val words = splitTags(pending)
        if (words.isEmpty()) return
        val matches = words.map { word -> available.find { it.equals(word, ignoreCase = true) } ?: return }
        apply(active + matches)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Field("Filter by tag", pending, { value ->
            pending = value
            if (value.lastOrNull()?.isWhitespace() == true) submit()
        }, search = true, modifier = Modifier.weight(1f).focusRequester(focus).border(1.dp, Depth, CircleShape),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }), colors = fieldColors().copy(cursorColor = Depth))
        IconButton({ apply(emptySet()) }, Modifier.semantics { contentDescription = "Clear tag filter" }) {
            ChatIcon.Close.Draw(LocalContentColor.current)
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    TagSuggestions(available, active, pending, filtering = true) { apply(active + it) }
}

@Composable
private fun TagChip(tag: String, action: String, selected: Boolean, enabled: Boolean = true, click: () -> Unit) {
    val background = MaterialTheme.colorScheme.background
    val text = MaterialTheme.colorScheme.onSurface
    InputChip(selected = selected, onClick = click, enabled = enabled,
        modifier = Modifier.semantics { contentDescription = "$action: $tag" },
        colors = InputChipDefaults.inputChipColors(
            containerColor = Depth.copy(alpha = .09f).compositeOver(background), labelColor = text,
            selectedContainerColor = Depth.copy(alpha = .24f).compositeOver(background), selectedLabelColor = text),
        border = BorderStroke(1.dp, if (selected) Depth else Depth.copy(alpha = .45f).compositeOver(background)),
        label = { Text(tag, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = { if (selected) ChatIcon.Close.Draw(text) else ChatIcon.Plus.Draw(Depth) })
}

@Composable
private fun TagChips(tags: Set<String>, label: String, remove: (String) -> Unit) {
    if (tags.isNotEmpty()) FlowActions {
        for (tag in tags) TagChip(tag, label, selected = true) { remove(tag) }
    }
}

@Composable
private fun TagSuggestions(available: List<String>, tags: Set<String>, pending: String, enabled: Boolean = true,
                           filtering: Boolean = false, add: (String) -> Unit) {
    val matches = available.filter { it !in tags && it.startsWith(pending, ignoreCase = true) }
    if (filtering && matches.isEmpty()) Muted("No matching tags")
    FlowActions {
        for (tag in matches) TagChip(tag, "Add tag", selected = false, enabled = enabled) { add(tag) }
    }
}

@Composable
private fun TagEditor(initial: Set<String>, available: List<String>, legacy: Set<String>, supported: Boolean,
                      saving: Boolean, failure: String, selection: String?, close: () -> Unit, save: (Set<String>) -> Unit) {
    var tags by remember { mutableStateOf(initial + legacy) }
    var pending by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { if (!saving) close() }, title = { Text(if (selection == null) "Tags" else "Tag $selection") }, text = {
        Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Field("Add tags", pending, { value ->
                val start = value.indexOfLast(Char::isWhitespace) + 1
                if (start > 0) tags += splitTags(value.take(start))
                pending = value.drop(start)
            }, enabled = !saving, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                modifier = Modifier.onFocusChanged { focused = it.isFocused }
                    .then(if (focused) Modifier.border(1.dp, Depth, CircleShape) else Modifier),
                colors = fieldColors().copy(cursorColor = Depth))
            Muted(if (selection == null) "Press Space after each tag." else "Press Space after each tag. Existing tags will be kept.")
            TagChips(tags, "Remove tag") { if (!saving) tags -= it }
            if (legacy.isNotEmpty()) Muted("Includes tags from this device. Save to share them on this daemon.")
            TagSuggestions(available, tags, pending, !saving) { tags += it; pending = "" }
            Failure(if (supported) failure else "Update the daemon to save tags.")
        }
    }, dismissButton = { TextButton(close, enabled = !saving) { Text("Cancel") } },
        confirmButton = {
            Button({ save(tags + splitTags(pending)) },
                enabled = supported && !saving && (selection == null || tags.isNotEmpty() || pending.isNotBlank()),
                colors = ButtonDefaults.buttonColors(containerColor = Depth, contentColor = Color.White)) {
                Text(if (selection == null) "Save" else "Apply")
            }
        })
}

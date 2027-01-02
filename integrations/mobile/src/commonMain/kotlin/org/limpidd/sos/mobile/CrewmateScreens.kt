package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.limpidd.sos.mobile.resources.Res
import org.limpidd.sos.mobile.resources.session_anchor
import org.limpidd.sos.mobile.resources.session_hand

internal enum class CrewmatePage(val title: String) {
    OVERVIEW("Crewmate"), CREATE("New Crewmate"), DIVES("Dives"), SESSIONS("Sessions"), TRIGGERS("Triggers"),
    PROFILE("Profile"), LOGBOOK("Logbook"), NOTES("Memory"), MEMORY("Dive memory"), EXCHANGES("Co-Crewmates"),
}

internal data class CrewmateRoute(
    val owner: String, val page: CrewmatePage = CrewmatePage.OVERVIEW, val context: String = "", val fromChat: Boolean = false,
)

internal class CrewmateActions(
    val back: () -> Unit, val show: (CrewmatePage) -> Unit, val chat: (owner: String, direct: Boolean, id: String) -> Unit,
)

@Composable
internal fun CrewmateDivider() = HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .1f))

@Composable
internal fun CrewmateHeader(parent: String, title: String, back: () -> Unit, select: (() -> Unit)? = null,
                             actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back, modifier = Modifier.semantics { contentDescription = "Back" }) {
            ChatIcon.Back.Draw(LocalContentColor.current, Modifier.size(22.dp))
        }
        val secondary = MaterialTheme.colorScheme.onSurfaceVariant
        Column(Modifier.weight(1f).then(if (select != null) Modifier.clickable(role = Role.Button, onClickLabel = "Select session",
            onClick = select) else Modifier).padding(horizontal = 8.dp, vertical = 4.dp)) {
            Text(parent, style = MaterialTheme.typography.bodySmall, color = secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (select != null) Chevron(secondary)
            }
        }
        actions()
    }
    CrewmateDivider()
}

@Composable
private fun CrewmateSignals(waiting: Boolean, unread: Boolean, running: Boolean = false, icon: Modifier = Modifier.size(26.dp)) {
    if (waiting) AnimatedSignal(Res.drawable.session_hand, Coral, icon.semantics { contentDescription = "Waiting for you" }, true)
    if (unread) AnimatedSignal(Res.drawable.session_anchor, Sand, icon.semantics { contentDescription = "Unread completion" }, true)
    if (running && !waiting && !unread) LoadingBuoy(MaterialTheme.colorScheme.onSurface, icon.semantics { contentDescription = "Running" })
}

@Composable
private fun CrewmateIcon(working: Boolean, idle: ChatIcon, modifier: Modifier) {
    if (working) FlowBuoy(modifier) else idle.Draw(SosColors.onSurface, modifier.padding(4.dp))
}

private val crewmateSections = listOf(CrewmatePage.DIVES, CrewmatePage.SESSIONS, CrewmatePage.TRIGGERS,
    CrewmatePage.PROFILE, CrewmatePage.LOGBOOK)

@Composable
private fun CrewmateSections(owner: Crewmate, state: MobileState, page: CrewmatePage, actions: CrewmateActions) {
    val working = owner.hasWorkingDive(state.waitingDives)
    FlowRow(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (section in crewmateSections) {
            val selected = section == page
            FlowTab(selected, { actions.show(section) }, horizontalPadding = 8.dp) {
                val color = if (selected) SosColors.onSurface else SosColors.onSurfaceVariant
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (section == CrewmatePage.DIVES) CrewmateIcon(working, ChatIcon.Sailboat, Modifier.size(24.dp))
                    Text(section.title, color = color, style = MaterialTheme.typography.labelLarge)
                    val chats = when (section) {
                        CrewmatePage.DIVES -> owner.dives
                        CrewmatePage.SESSIONS -> owner.sessions
                        else -> emptyList()
                    }
                    CrewmateSignals(chats.any { it.sessionId in state.waitingDives }, chats.any { it.sessionId in state.unreadDives },
                        icon = Modifier.size(22.dp))
                }
            }
        }
    }
}

@Composable
private fun DiveRoute() {
    val waves = remember {
        (0..6).map { i -> PathParser().parsePathString(
            "M2 ${74 + i * 5} C80 ${76 + i * 5} 125 ${8 + i * 6} 195 ${27 + i * 6} S330 ${97 + i * 5} 447 ${35 + i * 8}"
        ).toPath() }
    }
    val route = remember { PathParser().parsePathString("M74 72 C136 68 148 7 222 33 S319 83 384 24").toPath() }
    val boat = remember { PathParser().parsePathString("M384 13 V23 H375 Z M388 16 V23 H393 Z M373 27 H395 L391 32 H377 Z").toPath() }
    val surface = MaterialTheme.colorScheme.background
    Canvas(Modifier.widthIn(max = 450.dp).fillMaxWidth().aspectRatio(450f / 110f)) {
        scale(size.width / 450f, pivot = Offset.Zero) {
            for (wave in waves) drawPath(wave, Lagoon, style = Stroke(1f), alpha = .13f)
            drawPath(route, Lagoon, style = Stroke(1.5f), alpha = .65f)
            for (point in listOf(Offset(74f, 72f), Offset(222f, 33f))) {
                drawCircle(surface, 5f, point)
                drawCircle(Lagoon, 5f, point, style = Stroke(1.5f))
            }
            drawCircle(Lagoon, 23f, Offset(384f, 24f), alpha = .12f)
            drawPath(boat, Lagoon, style = Stroke(1.5f))
        }
    }
}

internal fun LazyListScope.crewmateRows(state: MobileState, controller: MobileController, enabled: Boolean, open: (String) -> Unit) {
    val catalog = state.crewmateCatalog.crewmates
    val waiting = state.waitingDives
    val unread = state.unreadDives
    item {
        CrewmateDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Muted("Crewmates", Modifier.weight(1f).padding(12.dp))
            IconButton({ open("") }, enabled = enabled, modifier = Modifier.semantics { contentDescription = "New Crewmate" }) {
                ChatIcon.Plus.Draw(LocalContentColor.current, Modifier.size(22.dp))
            }
        }
        when {
            state.crewmateError != null -> {
                Failure(state.crewmateError, controller::clearCrewmateError)
                TextButton({ controller.listCrewmates() }, enabled = !state.crewmateBusy) { Text("Refresh Crewmates") }
            }
            catalog.isEmpty() && state.crewmateBusy -> Progress("Loading Crewmates…")
            catalog.isEmpty() -> Muted("No Crewmates yet.", Modifier.padding(12.dp))
        }
    }
    items(catalog, key = { "crewmate:${it.id}" }) { owner ->
        var removing by remember { mutableStateOf<Crewmate?>(null) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clip(CompactShape).choiceBackground(owner.id == state.crewmateId)
                .clickable(enabled, role = Role.Button) { open(owner.id) }
                .heightIn(min = 52.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CrewmateIcon(owner.hasWorkingDive(waiting), ChatIcon.Compass, Modifier.size(28.dp))
                Text(owner.name, Modifier.weight(1f).padding(start = 4.dp), color = SosColors.onSurface, style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                val conversations = owner.sessions + owner.dives
                CrewmateSignals(conversations.any { it.sessionId in waiting }, conversations.any { it.sessionId in unread })
                ChatIcon.Right.Draw(SosColors.onSurfaceVariant)
            }
            if (state.crewmatePermanentDelete) DeleteButton("Delete Crewmate ${owner.name}", enabled && !state.crewmateBusy) {
                controller.clearCrewmateError()
                removing = owner
            }
        }
        removing?.let { target ->
            DeleteCrewmateDialog(state, controller, target, owner.revision != target.revision) { removing = null }
        }
    }
    item { CrewmateDivider() }
}

@Composable
private fun DeleteCrewmateDialog(state: MobileState, controller: MobileController, target: Crewmate, stale: Boolean, close: () -> Unit) {
    fun cancel() {
        if (state.crewmateBusy) return
        controller.clearCrewmateError()
        close()
    }
    SettingsDialog("Delete ${target.name} permanently?", ::cancel, text = {
        Text("This will permanently delete this Crewmate, its dives, sessions, memories, logbook, triggers, and the flows and jobs it owns.")
        Text("Linked user flows and project files will be kept.")
        Text("This cannot be undone.")
        if (stale) Failure("The saved revision changed. Close and reopen to review it.")
        state.crewmateError?.let { Failure(it) }
    }, confirmButton = {
        if (state.crewmateBusy) Progress("Deleting Crewmate…")
        else DeleteButton("Confirm permanent deletion of Crewmate ${target.name}", !stale && state.crewmateError == null) {
            controller.deleteCrewmate(target)
        }
    }, dismissButton = {
        val focus = remember { FocusRequester() }
        TextButton(::cancel, Modifier.focusRequester(focus).focusProperties { canFocus = true },
            enabled = !state.crewmateBusy) { Text("Cancel") }
        LaunchedEffect(Unit) { focus.requestFocus() }
    })
}

@Composable
internal fun CrewmateScreen(state: MobileState, controller: MobileController, route: CrewmateRoute, actions: CrewmateActions,
                             onSaved: (String) -> Unit, onFlow: (String) -> Unit) {
    val owner = state.crewmateCatalog.crewmates.find { it.id == route.owner }
    val section = route.page in crewmateSections
    Column(Modifier.widthIn(max = 600.dp).fillMaxSize()) {
        @Composable fun refresh() {
            if (route.page != CrewmatePage.CREATE) {
                IconButton({ controller.listCrewmates() }, enabled = !state.crewmateBusy && state.connected,
                    modifier = Modifier.semantics { contentDescription = "Refresh Crewmates" }) {
                    ChatIcon.Refresh.Draw(SosColors.onSurfaceVariant, Modifier.size(22.dp))
                }
            }
        }
        if (owner != null && (section || route.page == CrewmatePage.OVERVIEW)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowBack(actions.back)
                CrewmateIcon(owner.hasWorkingDive(state.waitingDives), ChatIcon.Compass, Modifier.size(28.dp))
                Text(owner.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                refresh()
            }
            if (section) CrewmateSections(owner, state, route.page, actions)
            CrewmateDivider()
        } else CrewmateHeader(owner?.name ?: "Crewmates", route.page.title, actions.back) {
            if (owner == null) refresh()
        }
        state.crewmateError?.let { Failure(it, controller::clearCrewmateError) }
        if (state.historyBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (route.page == CrewmatePage.CREATE) {
            CrewmateProfile(state, controller, null, onSaved, onFlow, actions.back, actions)
            return@Column
        }
        if (owner == null) {
            if (state.crewmateBusy) Progress("Loading Crewmate…") else Muted("Crewmate unavailable.", Modifier.padding(16.dp))
            return@Column
        }
        when (route.page) {
            CrewmatePage.OVERVIEW -> CrewmateOverview(owner, state, actions)
            CrewmatePage.SESSIONS, CrewmatePage.DIVES -> CrewmatePicker(owner, state, route.page == CrewmatePage.SESSIONS, actions)
            CrewmatePage.TRIGGERS -> Muted("No triggers yet.", Modifier.padding(16.dp))
            CrewmatePage.PROFILE -> CrewmateProfile(state, controller, owner, onSaved, onFlow, actions.back, actions)
            CrewmatePage.LOGBOOK -> CrewmateLogbook(state, controller, owner, { direct, id -> actions.chat(owner.id, direct, id) },
                route.context) { actions.show(CrewmatePage.TRIGGERS) }
            CrewmatePage.NOTES -> CrewmateNotes(state, controller, owner)
            CrewmatePage.MEMORY, CrewmatePage.EXCHANGES -> {
                val dive = owner.dives.find { it.sessionId == route.context }
                if (dive == null) Muted("Dive unavailable.", Modifier.padding(16.dp))
                else if (route.page == CrewmatePage.MEMORY) CrewmateNotes(state, controller, owner, dive)
                else CrewmateExchanges(state, controller, owner, dive, close = actions.back) { id, session -> actions.chat(id, false, session) }
            }
            CrewmatePage.CREATE -> Unit
        }
    }
}

@Composable
private fun activityTime(at: Long): String {
    if (at <= 0) return ""
    val minutes = (sessionTime() - at) / 60_000
    if (minutes < 60) return if (minutes <= 0) "Now" else "$minutes min ago"
    val date = remember(at) { crewmateDate(at) }
    return if (date.day == "Today") date.time else date.day
}

@Composable
private fun launchTime(at: Long?): String {
    if (at == null) return "Launch time unknown"
    val date = remember(at) { crewmateDate(at) }
    return if (date.day == "Today") "Launched ${date.time}" else "Launched ${date.day} ${date.time}"
}

@Composable
private fun CrewmateOverview(owner: Crewmate, state: MobileState, actions: CrewmateActions) {
    val recent by produceState(owner.recentSession(sessionTime()), owner.sessions) {
        val latest = owner.recentSession(sessionTime())
        value = latest
        if (latest != null) {
            // Opening the picker must not extend the ten-minute lifetime of the shortcut.
            delay(latest.updatedAt + 600_001L - sessionTime())
            value = null
        }
    }
    val waiting = state.waitingDives
    val unread = state.unreadDives
    @Composable fun section(page: CrewmatePage, icon: ChatIcon? = null, conversations: List<CrewmateConversation> = emptyList()) {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { actions.show(page) }.heightIn(min = 56.dp).padding(start = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (icon != null) CrewmateIcon(page == CrewmatePage.DIVES && owner.hasWorkingDive(waiting), icon, Modifier.size(28.dp))
            Text(page.title, Modifier.weight(1f).padding(start = if (icon != null) 4.dp else 0.dp), style = MaterialTheme.typography.bodyMedium)
            CrewmateSignals(conversations.any { it.sessionId in waiting }, conversations.any { it.sessionId in unread })
            ChatIcon.Right.Draw(SosColors.onSurfaceVariant)
        }
        CrewmateDivider()
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val showRoute = maxWidth >= 360.dp && maxHeight >= 580.dp
        Column(Modifier.verticalScrollCompat().padding(horizontal = 16.dp)) {
            Text(owner.prompt, Modifier.padding(horizontal = 4.dp, vertical = 16.dp), color = SosColors.onSurfaceVariant,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (showRoute) DiveRoute()
            CrewmateDivider()
            section(CrewmatePage.DIVES, ChatIcon.Sailboat, owner.dives)
            section(CrewmatePage.SESSIONS, ChatIcon.Chat, owner.sessions)
            recent?.let { chat ->
                Row(Modifier.fillMaxWidth().clickable(enabled = state.sessionReady, role = Role.Button) {
                    actions.chat(owner.id, true, chat.sessionId)
                }.heightIn(min = 50.dp).padding(start = 42.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(chat.displayTitle, Modifier.weight(1f), color = Sky, style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    CrewmateSignals(chat.sessionId in waiting, chat.sessionId in unread, chat.running)
                    Muted(activityTime(chat.updatedAt))
                }
                CrewmateDivider()
            }
            section(CrewmatePage.TRIGGERS)
            section(CrewmatePage.PROFILE)
            section(CrewmatePage.LOGBOOK)
        }
    }
}

internal fun Crewmate.origin(dive: CrewmateConversation): CrewmateConversation? {
    val id = logbook.firstOrNull { it.diveId == dive.sessionId && it.displayAction == "Created dive" }?.sessionId
        ?.takeIf { it.isNotBlank() } ?: dive.sessionIds.singleOrNull()?.takeIf { dive.source == "Session" }
    return sessions.find { it.sessionId == id }
}

@Composable
private fun DiveStatus(status: String) {
    val color = when (status) {
        "completed" -> Mint
        "paused" -> Sand
        else -> Lagoon
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        when (status) {
            "completed" -> ChatIcon.CheckCircle.Draw(color, Modifier.size(16.dp))
            "paused" -> ChatIcon.PauseCircle.Draw(color, Modifier.size(16.dp))
        }
        Text(status.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.labelLarge, color = color)
    }
}

@Composable
internal fun PausedDiveNotice() {
    FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
        itemVerticalAlignment = Alignment.CenterVertically) {
        DiveStatus("paused")
        Muted("Reply to resume this dive.")
    }
}

@Composable
private fun CrewmatePicker(owner: Crewmate, state: MobileState, direct: Boolean, actions: CrewmateActions) {
    val chats = if (direct) owner.sessions else owner.dives
    val label = if (direct) "sessions" else "dives"
    var query by rememberSaveable { mutableStateOf("") }
    val results = remember(chats, direct, query) {
        if (direct) {
            val filter = sessionTitleFilter(query)
            chats.filter { filter(it.displayTitle) }.sortedByDescending { it.updatedAt }
        } else {
            // The daemon supplies launch order, including ties and dives without a known launch time.
            chats.filter { it.displayTitle.contains(query.trim(), ignoreCase = true) }
        }
    }
    val list = rememberLazyListState()
    val waiting = state.waitingDives
    val unread = state.unreadDives
    Column(Modifier.padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SessionSearch(query, { query = it; list.requestScrollToItem(0) }, Modifier.weight(1f), "Search $label")
            Button({ actions.chat(owner.id, direct, "") }, enabled = state.canStartNew, shape = CompactShape,
                modifier = if (direct) Modifier.heightIn(min = 48.dp) else Modifier,
                contentPadding = PaddingValues(horizontal = if (direct) 10.dp else 14.dp)) {
                if (direct) {
                    ChatIcon.Plus.Draw(LocalContentColor.current)
                    Spacer(Modifier.width(4.dp))
                }
                Text(if (direct) "New" else "New dive")
            }
        }
        if (!direct) CrewmateDivider()
        if (results.isEmpty()) Muted(if (query.isBlank()) "No $label yet." else "No matching $label.")
        LazyColumn(state = list) {
            items(results, key = { it.sessionId }) { chat ->
                val pending = chat.sessionId in waiting
                val unseen = chat.sessionId in unread
                val status = chat.diveStatus(pending)
                val running = if (direct) chat.running || chat.navigationRunning else chat.diveRunning(pending)
                Row(Modifier.fillMaxWidth().clickable(enabled = state.connected && !state.historyBusy, role = Role.Button) {
                    actions.chat(owner.id, direct, chat.sessionId)
                }.heightIn(min = 56.dp).padding(vertical = if (direct) 10.dp else 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(if (direct) 10.dp else 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (direct) {
                        Row(Modifier.widthIn(min = 26.dp), horizontalArrangement = Arrangement.Center) {
                            if (!pending && !unseen && !running) ChatIcon.Chat.Draw(SosColors.onSurfaceVariant)
                            else CrewmateSignals(pending, unseen, running)
                        }
                        Text(chat.displayTitle, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Muted(activityTime(chat.updatedAt))
                    } else {
                        val icon = Modifier.size(24.dp)
                        if (!pending && (running || !unseen)) CrewmateIcon(running, ChatIcon.Sailboat, icon)
                        CrewmateSignals(pending, unseen, icon = icon)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(chat.displayTitle, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                DiveStatus(status)
                            }
                            val origin = owner.origin(chat)?.displayTitle ?: chat.source.ifBlank { owner.name }
                            Row {
                                Text(origin, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
                                    color = SosColors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Muted(" · ${launchTime(chat.launchedAt)}")
                            }
                        }
                    }
                    ChatIcon.Right.Draw(SosColors.onSurfaceVariant)
                }
                CrewmateDivider()
            }
        }
    }
}

@Composable
internal fun CrewmateChatBar(state: MobileState, controller: MobileController, owner: Crewmate, chat: CrewmateConversation?,
                              actions: CrewmateActions, watch: @Composable () -> Unit) {
    val title = chat?.displayTitle ?: state.session.str("title").ifBlank { if (state.crewmateSession) "New session" else "New dive" }
    val picker = if (state.crewmateSession) ({ actions.show(CrewmatePage.SESSIONS) }) else null
    CrewmateHeader(owner.name, title, actions.back, picker) {
        watch()
        if (!state.completedDive) MemoryButton(state, controller)
        if (chat != null) CrewmateLink("Logbook") { actions.show(CrewmatePage.LOGBOOK) }
    }
    state.crewmateError?.let { Failure(it, controller::clearCrewmateError) }
}

// A check outside the loaded history page still needs a visible pause indicator.
internal class DiveChecks(runs: List<FlowRun>, diveId: String, rows: List<TimelineRow>) {
    val header: List<FlowRun>
    val byMessage: Map<String, FlowRun>

    init {
        val pending = runs.filter { it.taskPaused && it.diveId == diveId }.associateByTo(mutableMapOf()) { "flow_event_check-${it.id}" }
        byMessage = buildMap {
            for (row in rows) {
                if (pending.isEmpty()) break
                if (row is MessageRow && row.record.str("role") == "user" && row.record.str("crewmateFlowEvent") == "check") {
                    pending.remove(row.key)?.let { put(row.key, it) }
                }
            }
        }
        header = pending.values.toList()
    }
}

@Composable
internal fun DiveDetails(state: MobileState, owner: Crewmate, dive: CrewmateConversation,
                           actions: CrewmateActions, checks: List<FlowRun>) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        DiveStatus(dive.diveStatus(dive.sessionId in state.waitingDives || state.question.isNotEmpty() || state.permission.isNotEmpty()))
        CrewmateLink("Dive memory") { actions.show(CrewmatePage.MEMORY) }
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        if (dive.navigationSessionId.isNotBlank()) CrewmateLink("Navigation history", state.sessionReady) {
            actions.chat(owner.id, false, dive.navigationSessionId)
        }
        CrewmateLink("Co-Crewmates") { actions.show(CrewmatePage.EXCHANGES) }
    }
    CrewmateDivider()
    if (dive.objective.isNotBlank()) Text(dive.objective, Modifier.padding(vertical = 8.dp))
    val links = remember(owner, dive) {
        val ids = owner.logbook.filter { it.diveId == dive.sessionId }.mapTo(dive.sessionIds.toMutableSet()) { it.sessionId }
        owner.sessions.filter { it.sessionId in ids }
    }
    if (owner.origin(dive) == null) Muted("Origin: ${dive.source.ifBlank { owner.name }}", Modifier.padding(vertical = 12.dp))
    for (linked in links) CrewmateLink("Session: ${linked.displayTitle}", state.sessionReady) {
        actions.chat(owner.id, true, linked.sessionId)
    }
    for (check in checks) {
        val flow = state.flowState.flows.find { it.id == check.flowId } ?: continue
        CrewmateDivider()
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChatIcon.Compass.Draw(Lagoon)
            Text(FlowNodeKind.CREWMATE_CHECK.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            FlowStatus(check)
        }
        val task = state.flowState.tasks.find { it.flowId == check.flowId && it.id == check.taskId }
        Muted("${flow.name} / #${task?.taskNumber ?: check.taskId} / ${check.agentName}", Modifier.padding(vertical = 6.dp))
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
internal fun NavigationJournal(state: MobileState, controller: MobileController, owner: Crewmate, dive: CrewmateConversation,
                                rows: List<TimelineRow>, actions: CrewmateActions) {
    // Historical Navigation workers have no composer, mutable approvals or links into the current checkout.
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))) {
        CrewmateHeader(dive.displayTitle, "Navigation history", actions.back)
        LazyColumn(contentPadding = PaddingValues(16.dp)) {
            item {
                CrewmateLink("Back to dive", state.sessionReady, actions.back)
                if (state.page.flag("hasOlder")) CrewmateLink("Earlier messages", state.sessionReady) {
                    controller.task { controller.loadPage("before") }
                }
            }
            items(rows, key = { it.key }) { row ->
                when (row) {
                    is MessageRow -> MessageCard(row, crewmateName = owner.name)
                    is ActivityRow -> ActivityCard(row, state, controller, mutable = false, details = controller::activity)
                }
            }
            if (!state.latest) item {
                CrewmateLink("Later messages", state.sessionReady) { controller.task { controller.loadPage("after") } }
            }
        }
    }
}

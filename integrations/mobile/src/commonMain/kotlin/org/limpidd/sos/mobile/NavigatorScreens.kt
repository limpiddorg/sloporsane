package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

internal enum class NavigatorPage(val title: String) {
    OVERVIEW("Navigator"), CREATE("New Navigator"), VOYAGES("Voyages"), SESSIONS("Sessions"), TRIGGERS("Triggers"),
    PROFILE("Profile"), LOGBOOK("Logbook"), NOTES("Memory"), MEMORY("Voyage memory"), EXCHANGES("Co-Navigators"),
}

internal data class NavigatorRoute(
    val owner: String, val page: NavigatorPage = NavigatorPage.OVERVIEW, val context: String = "", val fromChat: Boolean = false,
)

internal class NavigatorActions(
    val back: () -> Unit, val show: (NavigatorPage) -> Unit, val chat: (owner: String, direct: Boolean, id: String) -> Unit,
)

@Composable
private fun NavigatorDivider() = HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .1f))

@Composable
internal fun NavigatorHeader(parent: String, title: String, back: () -> Unit, select: (() -> Unit)? = null,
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
    NavigatorDivider()
}

@Composable
private fun NavigatorSignals(waiting: Boolean, unread: Boolean, running: Boolean = false) {
    val icon = Modifier.size(26.dp)
    if (waiting) AnimatedSignal(Res.drawable.session_hand, Coral, icon.semantics { contentDescription = "Waiting for you" }, true)
    if (unread) AnimatedSignal(Res.drawable.session_anchor, Sand, icon.semantics { contentDescription = "Unread completion" }, true)
    if (running && !waiting && !unread) LoadingBuoy(MaterialTheme.colorScheme.onSurface, icon.semantics { contentDescription = "Running" })
}

@Composable
private fun VoyageRoute() {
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

internal fun LazyListScope.navigatorRows(state: MobileState, controller: MobileController, enabled: Boolean, open: (String) -> Unit) {
    val catalog = state.navigatorCatalog.navigators
    val waiting = state.waitingVoyages
    val unread = state.unreadVoyages
    item {
        NavigatorDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Muted("Navigators", Modifier.weight(1f).padding(12.dp))
            IconButton({ open("") }, enabled = enabled, modifier = Modifier.semantics { contentDescription = "New Navigator" }) {
                ChatIcon.Plus.Draw(LocalContentColor.current, Modifier.size(22.dp))
            }
        }
        when {
            state.navigatorError != null -> {
                Failure(state.navigatorError, controller::clearNavigatorError)
                TextButton({ controller.listNavigators() }, enabled = !state.navigatorBusy) { Text("Retry") }
            }
            catalog.isEmpty() && state.navigatorBusy -> Progress("Loading Navigators…")
            catalog.isEmpty() -> Muted("No Navigators yet.", Modifier.padding(12.dp))
        }
    }
    fun rows(owners: List<Navigator>) = items(owners, key = { "navigator:${it.id}" }) { owner ->
        Row(Modifier.fillMaxWidth().clickable(enabled, role = Role.Button) { open(owner.id) }
            .heightIn(min = 50.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChatIcon.Compass.Draw(Lagoon, Modifier.size(20.dp))
            Text(owner.name, Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val conversations = owner.sessions + owner.voyages
            NavigatorSignals(conversations.any { it.sessionId in waiting }, conversations.any { it.sessionId in unread })
            ChatIcon.Right.Draw(SosColors.onSurfaceVariant)
        }
    }
    val (deleted, active) = catalog.partition { it.deleted }
    rows(active)
    if (deleted.isNotEmpty()) {
        item { Muted("Deleted", Modifier.padding(12.dp)) }
        rows(deleted)
    }
    item { NavigatorDivider() }
}

@Composable
internal fun NavigatorScreen(state: MobileState, controller: MobileController, route: NavigatorRoute, actions: NavigatorActions,
                             onSaved: (String) -> Unit, onFlow: (String) -> Unit) {
    val owner = state.navigatorCatalog.navigators.find { it.id == route.owner }
    val overview = route.page == NavigatorPage.OVERVIEW
    val parent = if (overview) "Navigator" else owner?.name ?: "Navigators"
    val title = if (overview && owner != null) owner.name else route.page.title
    Column(Modifier.widthIn(max = 600.dp).fillMaxSize()) {
        NavigatorHeader(parent, title, actions.back) {
            if (overview || owner == null && route.page != NavigatorPage.CREATE) {
                IconButton({ controller.listNavigators() }, enabled = !state.navigatorBusy && state.connected,
                    modifier = Modifier.semantics { contentDescription = "Refresh Navigators" }) {
                    ChatIcon.Refresh.Draw(SosColors.onSurfaceVariant, Modifier.size(22.dp))
                }
            }
        }
        state.navigatorError?.let { Failure(it, controller::clearNavigatorError) }
        if (state.historyBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (route.page == NavigatorPage.CREATE) {
            NavigatorProfile(state, controller, null, onSaved, onFlow, actions.back, actions)
            return@Column
        }
        if (owner == null) {
            if (state.navigatorBusy) Progress("Loading Navigator…") else Muted("Navigator unavailable.", Modifier.padding(16.dp))
            return@Column
        }
        if (owner.deleted) DeletedNavigatorNotice()
        when (route.page) {
            NavigatorPage.OVERVIEW -> NavigatorOverview(owner, state, actions)
            NavigatorPage.SESSIONS, NavigatorPage.VOYAGES -> NavigatorPicker(owner, state, route.page == NavigatorPage.SESSIONS, actions)
            NavigatorPage.TRIGGERS -> Muted("No triggers yet.", Modifier.padding(16.dp))
            NavigatorPage.PROFILE -> NavigatorProfile(state, controller, owner, onSaved, onFlow, actions.back, actions)
            NavigatorPage.LOGBOOK -> NavigatorLogbook(state, controller, owner, { direct, id -> actions.chat(owner.id, direct, id) },
                route.context) { actions.show(NavigatorPage.TRIGGERS) }
            NavigatorPage.NOTES -> NavigatorNotes(state, controller, owner)
            NavigatorPage.MEMORY, NavigatorPage.EXCHANGES -> {
                val voyage = owner.voyages.find { it.sessionId == route.context }
                if (voyage == null) Muted("Voyage unavailable.", Modifier.padding(16.dp))
                else if (route.page == NavigatorPage.MEMORY) NavigatorNotes(state, controller, owner, voyage)
                else NavigatorExchanges(state, controller, owner, voyage, close = actions.back) { id, session -> actions.chat(id, false, session) }
            }
            NavigatorPage.CREATE -> Unit
        }
    }
}

@Composable
internal fun DeletedNavigatorNotice() {
    Muted("Deleted Navigator · Read-only", Modifier.padding(16.dp))
}

@Composable
private fun activityTime(at: Long, direct: Boolean): String {
    if (at <= 0) return ""
    val minutes = (sessionTime() - at) / 60_000
    if (direct && minutes < 60) return if (minutes <= 0) "Now" else "$minutes min ago"
    val date = remember(at) { navigatorDate(at) }
    return if (date.day == "Today") date.time else date.day
}

@Composable
private fun NavigatorOverview(owner: Navigator, state: MobileState, actions: NavigatorActions) {
    val recent by produceState(owner.recentSession(sessionTime()), owner.sessions) {
        val latest = owner.recentSession(sessionTime())
        value = latest
        if (latest != null) {
            // Opening the picker must not extend the ten-minute lifetime of the shortcut.
            delay(latest.updatedAt + 600_001L - sessionTime())
            value = null
        }
    }
    val waiting = state.waitingVoyages
    val unread = state.unreadVoyages
    @Composable fun section(page: NavigatorPage, icon: ChatIcon? = null, conversations: List<NavigatorConversation> = emptyList()) {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { actions.show(page) }.heightIn(min = 56.dp).padding(start = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (icon != null) icon.Draw(if (icon == ChatIcon.Sailboat) Lagoon else SosColors.onSurfaceVariant, Modifier.size(20.dp))
            Text(page.title, Modifier.weight(1f).padding(start = if (icon != null) 12.dp else 0.dp), style = MaterialTheme.typography.bodyMedium)
            NavigatorSignals(conversations.any { it.sessionId in waiting }, conversations.any { it.sessionId in unread })
            ChatIcon.Right.Draw(SosColors.onSurfaceVariant)
        }
        NavigatorDivider()
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val showRoute = maxWidth >= 360.dp && maxHeight >= 580.dp
        Column(Modifier.verticalScrollCompat().padding(horizontal = 16.dp)) {
            Text(owner.prompt, Modifier.padding(horizontal = 4.dp, vertical = 16.dp), color = SosColors.onSurfaceVariant,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (showRoute) VoyageRoute()
            NavigatorDivider()
            section(NavigatorPage.VOYAGES, ChatIcon.Sailboat, owner.voyages)
            section(NavigatorPage.SESSIONS, ChatIcon.Chat, owner.sessions)
            recent?.let { chat ->
                Row(Modifier.fillMaxWidth().clickable(enabled = state.sessionReady, role = Role.Button) {
                    actions.chat(owner.id, true, chat.sessionId)
                }.heightIn(min = 50.dp).padding(start = 42.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(chat.displayTitle, Modifier.weight(1f), color = Sky, style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    NavigatorSignals(chat.sessionId in waiting, chat.sessionId in unread, chat.running)
                    Muted(activityTime(chat.updatedAt, true))
                }
                NavigatorDivider()
            }
            section(NavigatorPage.TRIGGERS)
            section(NavigatorPage.PROFILE)
            section(NavigatorPage.LOGBOOK)
        }
    }
}

private fun Navigator.origin(voyage: NavigatorConversation): NavigatorConversation? {
    val id = logbook.firstOrNull { it.voyageId == voyage.sessionId && it.action == "Created voyage" }?.sessionId
        ?.takeIf { it.isNotBlank() } ?: voyage.sessionIds.singleOrNull()?.takeIf { voyage.source == "Session" }
    return sessions.find { it.sessionId == id }
}

@Composable
private fun VoyageStatus(chat: NavigatorConversation, waiting: Boolean) {
    val status = when {
        waiting -> "Waiting for you"
        chat.running || chat.navigationRunning -> "Running"
        else -> chat.status.replaceFirstChar { it.uppercase() }
    }
    if (status.isEmpty()) return
    val color = when (status) {
        "Waiting for you" -> Coral
        "Running" -> Lagoon
        "Failed" -> SlopModeColor
        else -> SosColors.onSurfaceVariant
    }
    Text(status, style = MaterialTheme.typography.labelLarge, color = color)
}

@Composable
private fun NavigatorPicker(owner: Navigator, state: MobileState, direct: Boolean, actions: NavigatorActions) {
    val chats = if (direct) owner.sessions else owner.voyages
    val label = if (direct) "sessions" else "voyages"
    var query by rememberSaveable { mutableStateOf("") }
    val results = remember(chats, direct, query) {
        val filter = sessionTitleFilter(query)
        chats.filter { if (direct) filter(it.displayTitle) else it.displayTitle.contains(query.trim(), ignoreCase = true) }
            .sortedByDescending { it.updatedAt }
    }
    val list = rememberLazyListState()
    val waiting = state.waitingVoyages
    val unread = state.unreadVoyages
    Column(Modifier.padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SessionSearch(query, { query = it; list.requestScrollToItem(0) }, Modifier.weight(1f), "Search $label")
            if (!owner.deleted) Button({ actions.chat(owner.id, direct, "") }, enabled = state.canStartNew, shape = CompactShape,
                modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 10.dp)) {
                ChatIcon.Plus.Draw(LocalContentColor.current)
                Spacer(Modifier.width(4.dp))
                Text(if (direct) "New" else "New voyage")
            }
        }
        if (results.isEmpty()) Muted(if (query.isBlank()) "No $label yet." else "No matching $label.")
        LazyColumn(state = list) {
            items(results, key = { it.sessionId }) { chat ->
                val pending = chat.sessionId in waiting
                val unseen = chat.sessionId in unread
                val running = chat.running || chat.navigationRunning
                Row(Modifier.fillMaxWidth().clickable(enabled = state.connected && !state.historyBusy, role = Role.Button) {
                    actions.chat(owner.id, direct, chat.sessionId)
                }.heightIn(min = 56.dp).padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.widthIn(min = 26.dp), horizontalArrangement = Arrangement.Center) {
                        if (direct && !pending && !unseen && !running) ChatIcon.Chat.Draw(SosColors.onSurfaceVariant)
                        else NavigatorSignals(pending, unseen, running)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(chat.displayTitle, style = if (direct) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (!direct) {
                            val origin = owner.origin(chat)?.displayTitle ?: chat.source.ifBlank { owner.name }
                            Text(origin, style = MaterialTheme.typography.bodySmall, color = SosColors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            VoyageStatus(chat, pending)
                        }
                    }
                    Muted(activityTime(chat.updatedAt, direct))
                    ChatIcon.Right.Draw(SosColors.onSurfaceVariant)
                }
                NavigatorDivider()
            }
        }
    }
}

@Composable
internal fun NavigatorChatBar(state: MobileState, controller: MobileController, owner: Navigator, chat: NavigatorConversation?,
                              actions: NavigatorActions, watch: @Composable () -> Unit) {
    val title = chat?.displayTitle ?: state.session.str("title").ifBlank { if (state.navigatorSession) "New session" else "New voyage" }
    val picker = if (state.navigatorSession) ({ actions.show(NavigatorPage.SESSIONS) }) else null
    NavigatorHeader(owner.name, title, actions.back, picker) {
        if (!owner.deleted) {
            watch()
            MemoryButton(state, controller)
        }
        if (chat != null) NavigatorLink("Logbook") { actions.show(NavigatorPage.LOGBOOK) }
    }
    state.navigatorError?.let { Failure(it, controller::clearNavigatorError) }
}

@Composable
internal fun VoyageDetails(state: MobileState, owner: Navigator, voyage: NavigatorConversation,
                           actions: NavigatorActions, activity: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        VoyageStatus(voyage, voyage.sessionId in state.waitingVoyages)
        NavigatorLink("Voyage memory") { actions.show(NavigatorPage.MEMORY) }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        NavigatorLink("Activity", open = activity)
        NavigatorLink("Co-Navigators") { actions.show(NavigatorPage.EXCHANGES) }
    }
    NavigatorDivider()
    if (voyage.objective.isNotBlank()) Text(voyage.objective, Modifier.padding(vertical = 8.dp))
    val links = remember(owner, voyage) {
        val ids = owner.logbook.filter { it.voyageId == voyage.sessionId }.mapTo(voyage.sessionIds.toMutableSet()) { it.sessionId }
        owner.sessions.filter { it.sessionId in ids }
    }
    if (owner.origin(voyage) == null) Muted("Origin: ${voyage.source.ifBlank { owner.name }}", Modifier.padding(vertical = 12.dp))
    for (linked in links) NavigatorLink("Session: ${linked.displayTitle}", state.sessionReady) {
        actions.chat(owner.id, true, linked.sessionId)
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
internal fun SessionVoyages(state: MobileState, owner: Navigator, actions: NavigatorActions) {
    val links = remember(owner, state.sessionId) {
        val ids = owner.logbook.filter { it.sessionId == state.sessionId }.mapTo(mutableSetOf()) { it.voyageId }
        owner.voyages.filter { state.sessionId in it.sessionIds || it.sessionId in ids }
    }
    for (linked in links) {
        NavigatorDivider()
        Row(Modifier.fillMaxWidth().clickable(enabled = state.sessionReady, role = Role.Button) {
            actions.chat(owner.id, false, linked.sessionId)
        }.heightIn(min = 52.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            val waiting = linked.sessionId in state.waitingVoyages
            ChatIcon.Sailboat.Draw(Lagoon)
            Text(linked.displayTitle, Modifier.weight(1f), color = Sky, maxLines = 2, overflow = TextOverflow.Ellipsis)
            VoyageStatus(linked, waiting)
            NavigatorSignals(waiting, linked.sessionId in state.unreadVoyages, linked.running || linked.navigationRunning)
        }
    }
    NavigatorLink("View memory") { actions.show(NavigatorPage.NOTES) }
}

@Composable
internal fun NavigationJournal(state: MobileState, controller: MobileController, owner: Navigator, voyage: NavigatorConversation,
                                rows: List<TimelineRow>, actions: NavigatorActions) {
    // Historical Navigation workers have no composer, mutable approvals or links into the current checkout.
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))) {
        NavigatorHeader(voyage.displayTitle, "Navigation history", actions.back)
        LazyColumn(contentPadding = PaddingValues(16.dp)) {
            item {
                NavigatorLink("Back to voyage", state.sessionReady, actions.back)
                if (state.page.flag("hasOlder")) NavigatorLink("Earlier messages", state.sessionReady) {
                    controller.task { controller.loadPage("before") }
                }
            }
            items(rows, key = { it.key }) { row ->
                when (row) {
                    is MessageRow -> MessageCard(row, navigatorName = owner.name)
                    is ActivityRow -> ActivityCard(row, state, controller, mutable = false, details = controller::activity)
                }
            }
            if (!state.latest) item {
                NavigatorLink("Later messages", state.sessionReady) { controller.task { controller.loadPage("after") } }
            }
        }
    }
}

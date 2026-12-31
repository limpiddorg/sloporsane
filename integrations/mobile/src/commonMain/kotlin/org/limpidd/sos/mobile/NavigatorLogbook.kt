package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal data class NavigatorDate(val day: String, val time: String)
internal expect fun navigatorDate(at: Long): NavigatorDate

internal fun Navigator.filteredLogbook(source: String, context: String) = logbook.filter { event ->
    (source.isEmpty() || source == event.source) &&
        (context.isEmpty() || context == event.sessionId || context == event.voyageId)
}

@Composable
internal fun NavigatorLogbook(state: MobileState, controller: MobileController, navigator: Navigator,
                               open: (Boolean, String) -> Unit, context: String, triggers: () -> Unit) {
    var source by rememberSaveable(navigator.id) { mutableStateOf("") }
    var conversation by rememberSaveable(navigator.id, context) { mutableStateOf(context) }
    var selected by remember(navigator.id) { mutableStateOf("") }
    val links = LogbookLinks(navigator, state.connected && !state.historyBusy, open, triggers)
    val entries = remember(navigator.logbook, source, conversation) { navigator.filteredLogbook(source, conversation) }
    val sources = mapOf("" to "All sources") + navigator.logbook.associate { it.source to it.source }
    val conversations = mapOf("" to "All voyages") + links.voyages + links.sessions
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(.85f)) { NavigatorSelect("Source", source, sources) { source = it } }
                Box(Modifier.weight(1.15f)) { NavigatorSelect("Voyage or session", conversation, conversations) { conversation = it } }
            }
            if (entries.isEmpty()) Muted(if (navigator.logbook.isEmpty()) "No events yet." else "No matching events.", Modifier.padding(top = 16.dp))
        }
        itemsIndexed(entries, key = { _, entry -> entry.id }) { index, event ->
            val date = remember(event.at) { navigatorDate(event.at) }
            if (index == 0 || navigatorDate(entries[index - 1].at).day != date.day) {
                Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(date.day, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    if (index == 0) Muted("Local time")
                }
                NavigatorDivider()
            }
            LogbookRow(event, date, links) { selected = event.id }
        }
        val oldest = navigator.logbook.lastOrNull()
        if (oldest != null && navigator.hasOlder) item {
            if (state.navigatorBusy) Progress("Loading older entries…")
            else NavigatorLink(if (state.navigatorError == null) "Older entries" else "Retry", state.connected) {
                controller.navigatorRequest("navigator.list", "navigatorId" to navigator.id, "before" to oldest.id)
            }
        }
    }
    navigator.logbook.find { it.id == selected }?.let { detail ->
        key(detail.id) { DecisionDetails(navigator, detail, links, { selected = it }, { selected = "" }) }
    }
}

private class LogbookLinks(navigator: Navigator, val enabled: Boolean, val open: (Boolean, String) -> Unit, val triggers: () -> Unit) {
    val sessions = navigator.sessions.associate { it.sessionId to "Session: ${it.displayTitle}" }
    val voyages = navigator.voyages.associate { it.sessionId to "Voyage: ${it.displayTitle}" }

    @Composable
    fun Origin(event: NavigatorLogEntry) {
        when {
            event.triggerId.isNotBlank() -> NavigatorLink("Trigger: ${event.source}", open = triggers)
            event.routingId.isNotBlank() -> Text(event.source)
            event.sessionId.isNotBlank() -> Conversation(event.sessionId, direct = true)
            event.voyageId.isNotBlank() -> Conversation(event.voyageId, direct = false)
            else -> Text(event.source)
        }
    }

    @Composable
    fun Outcome(event: NavigatorLogEntry) {
        Muted(event.action)
        Destination(event)
    }

    @Composable
    fun Destination(event: NavigatorLogEntry) {
        if (event.voyageId.isNotBlank() && (event.sessionId.isNotBlank() || event.routingId.isNotBlank()))
            Conversation(event.voyageId, direct = false)
        if (event.sessionId.isNotBlank() && event.routingId.isNotBlank()) Conversation(event.sessionId, direct = true)
    }

    @Composable
    private fun Conversation(id: String, direct: Boolean) {
        val titles = if (direct) sessions else voyages
        NavigatorLink(titles[id] ?: "Unavailable · $id", enabled && id in titles) { open(direct, id) }
    }
}

@Composable
private fun LogbookRow(event: NavigatorLogEntry, date: NavigatorDate, links: LogbookLinks, details: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val icon = when {
            event.routingId.isNotBlank() -> ChatIcon.Compass
            event.sessionId.isNotBlank() -> ChatIcon.Chat
            event.voyageId.isNotBlank() -> ChatIcon.Sailboat
            else -> ChatIcon.Compass
        }
        icon.Draw(SosColors.onSurfaceVariant, Modifier.padding(top = 2.dp).size(18.dp))
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(event.action, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Muted(date.time)
            }
            if (event.text.isNotBlank()) Text(event.text, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodySmall,
                color = SosColors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            links.Destination(event)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.padding(end = 10.dp)) { links.Origin(event) }
                NavigatorLink(if (event.routingId.isBlank()) "Decision details" else "Routing session", open = details)
            }
        }
    }
    NavigatorDivider()
}

@Composable
private fun DecisionDetails(navigator: Navigator, event: NavigatorLogEntry, links: LogbookLinks,
                            parent: (String) -> Unit, close: () -> Unit) {
    // Routing IDs group public events only. They are never chat destinations.
    val routing = event.routingId.isNotBlank()
    val related = navigator.logbook.asReversed().filter {
        if (routing) it.routingId == event.routingId else it.parentId == event.id
    }
    val origin = if (routing) related.first() else event
    val title = if (routing) "Routing session" else "Decision details"
    SettingsDialog("$title / ${navigatorDate(origin.at).time}", close, text = {
        Muted("Source")
        links.Origin(origin)
        Muted("Event")
        SelectionContainer { Text(origin.text) }
        Muted("Navigator")
        Text(navigator.name)
        if (!routing && event.parentId.isNotBlank()) {
            Muted("In response to")
            val cause = navigator.logbook.find { it.id == event.parentId }
            if (cause == null) Muted("Earlier event not loaded.") else {
                val date = navigatorDate(cause.at)
                NavigatorLink("${cause.action} · ${date.day} ${date.time}") { parent(cause.id) }
                Text(cause.text)
            }
        }
        val decisions = if (routing && related.size > 1) related.drop(1) else listOf(event)
        for (decision in decisions) {
            Muted("Decision")
            links.Outcome(decision)
            if (decision.id != origin.id) Text(decision.text)
        }
        if (!routing) for (effect in related) {
            Muted("Outcome")
            links.Outcome(effect)
            Text(effect.text)
        }
        Muted("Read-only")
    }, confirmButton = { SecondaryButton("Back to Logbook", true, ChatIcon.Back, close) })
}
